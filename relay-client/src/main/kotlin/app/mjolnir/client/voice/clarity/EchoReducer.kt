package app.mjolnir.client.voice.clarity

import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Where the echo reducer remembers each speaker's learned leak; the apps keep it in their config store. */
interface EchoMemory {
    /** The leak (mic level minus speaker level, dB) last learned for [speakerKey], or null if none. */
    fun leakDb(speakerKey: String): Float?

    fun remember(speakerKey: String, leakDb: Float)
}

/** An [EchoMemory] that lasts as long as the object: for tests, and for apps that don't persist it. */
class InMemoryEchoMemory : EchoMemory {
    private val leaks = ConcurrentHashMap<String, Float>()

    override fun leakDb(speakerKey: String): Float? = leaks[speakerKey]

    override fun remember(speakerKey: String, leakDb: Float) {
        leaks[speakerKey] = leakDb
    }
}

/**
 * Echo reduction by auto-attenuation: while the others' voices play from the speaker, the microphone is turned down
 * so they aren't sent back. It is not an echo canceller; when both sides talk at once the cut relaxes to a third.
 *
 * How it decides, per 10 ms block of the mic:
 * - **Far-end-only moments** (when it learns): playout above −40 dBFS, and either the voice probability below 0.3
 *   or, when the voice probability is high or missing, the mic level not more than 6 dB above the predicted echo
 *   (the level double-talk test). The voice probability alone isn't enough: the noise remover runs after this stage,
 *   so it hears the echo itself as speech; and with noise removal off there is none. The level test uses only this
 *   call's own measurements of the leak (−8 dB until there are some), never the remembered one: a remembered low
 *   leak (headphones last time, speakers now under the same name) would otherwise shut out every real echo block and
 *   never recover. The remembered leak is only the starting estimate.
 * - **Delay:** for each speaker-to-mic delay from 0 to 300 ms in 10 ms steps, it tracks the correlation of the mic's
 *   level (dB) with what [far] says played that long ago, over far-end-only moments. The best delay wins, with a
 *   little hysteresis.
 * - **Room noise:** the mic's noise floor is tracked while the far end is silent and taken off the mic's power (twice
 *   over, for margin) before the leak is measured, so a noisy room doesn't read as a leak.
 * - **Leak:** the median of (mic − noise − far) dB at that delay over far-end-only moments where the far level is
 *   steady, for the whole call, starting from what [memory] holds for the speaker. The median ignores the near-end
 *   talk that gets past the gate. Until the delay is clear it uses the loudest far level of the last 300 ms instead
 *   (after 3 s), so headphones with no echo still read as no leak.
 * - **Auto amount** = clamp(leak + 45 dB, 0, 30), so 0 below a −45 dB leak; 12 dB before anything is known. Until
 *   then the double-talk test assumes a loud −8 dB leak, so the near end isn't mistaken for echo-free talk too early.
 * - **Gain:** the predicted echo (the far level around the best delay plus the leak) sets the cut. Far-end only: the
 *   full amount. Double talk (the mic more than 6 dB above the predicted echo): a third. The gain moves sample by
 *   sample in dB, attack 10 ms (a straight ramp in dB) and release about 150 ms (exponential; relaxing for double
 *   talk ramps as fast as the attack, so the near end can interrupt). It adds no delay; at 0 dB the audio is untouched.
 *
 * One instance per capture stream; [process] runs on the capture thread, [effectiveAmountDb] may be read anywhere.
 * [far] is written by the playout loop.
 */
class EchoReducer(private val memory: EchoMemory, val far: FarEndReference) {
    private var speakerKey: String? = null
    private var prior: Float? = null

    // Delay search: exponentially weighted statistics of (far at each candidate delay, mic), in dB.
    private var gated = 0
    private var meanY = 0.0
    private var varY = 0.0
    private val meanX = DoubleArray(CANDIDATES)
    private val varX = DoubleArray(CANDIDATES)
    private val cov = DoubleArray(CANDIDATES)
    private var best = -1

    // Leak learning.
    private val locatedHist = LeakHistogram()
    private val fallbackHist = LeakHistogram()
    private var sinceRemembered = 0
    private var lastRemembered: Float? = null // what [memory] holds for the speaker, as far as this reducer knows
    private var noisePower = 0.0 // the mic's power while the far end is silent (short scale squared)
    private var noiseKnown = false
    private var gateLeak = START_LEAK // the leak for the learning gate: this call's own median, never the remembered one

    @Volatile private var leak = START_LEAK
    @Volatile private var leakKnown = false
    @Volatile private var auto = true
    @Volatile private var fixedDb = 0

    private var gainDb = 0f
    private val farAt = FloatArray(WINDOW)

    /** The cut in force while far-end voices play: what Auto chose, or the fixed amount. */
    val effectiveAmountDb: Int get() = if (!auto) fixedDb else if (leakKnown) autoAmount(leak) else START_AMOUNT_DB

    /** The speaker-to-mic delay found, in ms, or −1 while unknown. */
    internal val delayMs: Int get() = if (best < 0) -1 else best * STEP_MS

    /** The leak in use (learned, remembered, or the −8 dB start), in dB. */
    internal val leakDb: Float get() = leak

    /** Starts a new call on the speaker named [speakerKey] ("Windows default" counts as one): starts from its leak. */
    fun onCallStart(speakerKey: String) {
        this.speakerKey = speakerKey
        prior = memory.leakDb(speakerKey)
        gated = 0; meanY = 0.0; varY = 0.0
        meanX.fill(0.0); varX.fill(0.0); cov.fill(0.0)
        best = -1
        locatedHist.clear(); fallbackHist.clear(); sinceRemembered = 0
        lastRemembered = prior
        noisePower = 0.0; noiseKnown = false
        gateLeak = START_LEAK
        leak = prior ?: START_LEAK
        leakKnown = prior != null
        gainDb = 0f
    }

    /**
     * Turns down [frame]`[0 until count]` in place where it holds the speaker's echo. [nowMs] is when the frame was
     * captured, on the same clock as [FarEndReference.push]. [voiceProb] is the noise remover's voice probability for
     * the previous frame, or null when it isn't running.
     */
    fun process(frame: ShortArray, count: Int, nowMs: Long, settings: VoiceClaritySettings, voiceProb: Float?) {
        val s = settings.clamped()
        auto = s.echoAuto
        fixedDb = s.echoAmountDb
        var o = 0
        while (o < count) {
            val n = min(BLOCK, count - o)
            block(frame, o, n, nowMs + o / SAMPLES_PER_MS, voiceProb)
            o += n
        }
    }

    private fun block(frame: ShortArray, from: Int, n: Int, atMs: Long, voiceProb: Float?) {
        var e = 0.0
        for (i in from until from + n) e += frame[i].toDouble() * frame[i]
        val micPower = e / n
        val micDb = powerDb(micPower)
        // farAt[i] is the far level at delay (i − AHEAD) × 10 ms: from 40 ms ahead of the delays searched to 330 ms.
        for (i in 0 until WINDOW) farAt[i] = far.levelAt(atMs - (i - AHEAD) * STEP_MS)
        var farMax = FarEndReference.UNKNOWN_DB
        for (c in 0 until CANDIDATES) farMax = max(farMax, farAt[AHEAD + c])

        var farAll = FarEndReference.UNKNOWN_DB
        for (i in 0 until WINDOW) farAll = max(farAll, farAt[i])
        if (farAll < SILENT_DB) {
            noisePower = if (noiseKnown) noisePower + NOISE_ALPHA * (micPower - noisePower) else micPower
            noiseKnown = true
        }
        if (farMax > ACTIVE_DB) {
            val vadQuiet = voiceProb != null && voiceProb < LEARN_VAD
            val reference = if (confident()) farAt[AHEAD + best] else farMax
            if (vadQuiet || micDb <= reference + gateLeak + DOUBLE_TALK_DB) learn(micDb, micPower, farMax)
        }

        val amount = effectiveAmountDb
        var target = 0f
        var doubleTalk = false
        if (amount > 0) {
            val farW = if (confident()) {
                // Around the best delay: starting 40 ms early lets the 10 ms attack be complete when the echo
                // arrives, and holding 30 ms late covers its end before the release takes over.
                val b = AHEAD + best
                var m = FarEndReference.UNKNOWN_DB
                for (i in b - AHEAD..b + BEHIND) m = max(m, farAt[i])
                m
            } else {
                var m = FarEndReference.UNKNOWN_DB
                for (i in AHEAD until WINDOW) m = max(m, farAt[i])
                m
            }
            val presence = ((farW - PRESENT_FROM_DB) / (ACTIVE_DB - PRESENT_FROM_DB)).coerceIn(0f, 1f)
            doubleTalk = micDb > farW + leak + DOUBLE_TALK_DB
            target = -amount * presence * (if (doubleTalk) 1f / 3 else 1f)
        }
        // Attack: a straight ramp in dB that covers the whole amount in 10 ms, so the cut is complete by the time the
        // echo arrives (the window above starts 40 ms early). Release: exponential, about 150 ms, except when relaxing
        // for double talk, which ramps as fast as the attack.
        val attackStep = max(amount, 1) / ATTACK_SAMPLES
        var g = gainDb
        for (i in from until from + n) {
            g = when {
                target < g -> max(target, g - attackStep)
                doubleTalk -> min(target, g + attackStep)
                else -> target + (g - target) * RELEASE
            }
            if (target == 0f && g > -SNAP_DB) g = 0f
            if (g != 0f) {
                val v = frame[i] * exp(g * DB_TO_LN)
                frame[i] = v.roundToInt().coerceIn(-32768, 32767).toShort()
            }
        }
        gainDb = g
    }

    private fun learn(micDb: Float, micPower: Double, farMax: Float) {
        // Delay search.
        gated++
        val a = max(1.0 / gated, STATS_ALPHA)
        val y = max(micDb, FLOOR_DB).toDouble()
        val dy = y - meanY
        meanY += a * dy
        varY = (1 - a) * (varY + a * dy * dy)
        for (c in 0 until CANDIDATES) {
            val dx = max(farAt[AHEAD + c], FLOOR_DB) - meanX[c]
            meanX[c] += a * dx
            varX[c] = (1 - a) * (varX[c] + a * dx * dx)
            cov[c] = (1 - a) * (cov[c] + a * dx * dy)
        }
        if (gated >= MIN_GATED) {
            var top = 0
            for (c in 1 until CANDIDATES) if (corr(c) > corr(top)) top = c
            if (best < 0 || corr(top) > corr(best) + HYSTERESIS) best = top
        }

        // Leak, from the echo's power: the mic's less twice the room noise (3 dB of over-subtraction, so an estimate
        // a little low or a noisy block doesn't read as echo; it costs under 0.5 dB on an echo 10 dB above the
        // noise), but at least 30 dB below the mic, so noise alone reads as a very low leak.
        val echoDb = powerDb(max(micPower - (if (noiseKnown) NOISE_OVERSUBTRACT * noisePower else 0.0), micPower * 1e-3))
        if (confident()) {
            val b = AHEAD + best
            val f = farAt[b]
            if (f > ACTIVE_DB && abs(farAt[b - 1] - f) < STEADY_DB && abs(farAt[b + 1] - f) < STEADY_DB) {
                locatedHist.add(echoDb - f)
            }
        } else {
            fallbackHist.add(echoDb - farMax)
        }
        val learned = when {
            locatedHist.count >= MIN_LOCATED -> { gateLeak = locatedHist.median(null); locatedHist.median(prior) }
            fallbackHist.count >= MIN_FALLBACK -> { gateLeak = fallbackHist.median(null); fallbackHist.median(prior) }
            else -> null
        }
        if (learned != null) {
            leak = learned
            leakKnown = true
            val key = speakerKey
            // Remembered once there is a second of located learning (or the fallback's 3 s), then every 2.5 s, but only
            // when it moved by 0.5 dB or more (the PC's memory rewrites config.json).
            val settled = locatedHist.count >= REMEMBER_AFTER || fallbackHist.count >= MIN_FALLBACK
            if (key != null && settled && sinceRemembered++ % REMEMBER_EVERY == 0) {
                val last = lastRemembered
                if (last == null || abs(learned - last) >= REMEMBER_CHANGE_DB) {
                    memory.remember(key, learned)
                    lastRemembered = learned
                }
            }
        }
    }

    private fun corr(c: Int): Double = cov[c] / sqrt(varX[c] * varY + 1e-9)

    private fun confident(): Boolean = best >= 0 && gated >= MIN_GATED && corr(best) >= MIN_CORR

    private companion object {
        const val SAMPLES_PER_MS = 48
        const val BLOCK = 480 // 10 ms
        const val STEP_MS = 10
        const val CANDIDATES = 31 // 0..300 ms: the far-end time is taken before the device's queue (DirectSound adds more)
        const val AHEAD = 4 // window positions before 0 ms
        const val BEHIND = 3 // and past 300 ms
        const val WINDOW = AHEAD + CANDIDATES + BEHIND

        /** Auto's amount before anything is measured. */
        const val START_AMOUNT_DB = 12

        /** The leak the double-talk test assumes before anything is measured: loud, so it errs towards cutting. */
        const val START_LEAK = -8f
        const val AUTO_OFFSET_DB = 45f
        const val NO_LEAK_BELOW_DB = -45f

        const val ACTIVE_DB = -40f // far-end playout counts as active above this
        const val PRESENT_FROM_DB = -50f // the cut fades in between −50 and −40 dBFS of predicted far level
        const val LEARN_VAD = 0.3f
        const val DOUBLE_TALK_DB = 6f
        const val FLOOR_DB = -90f
        const val SILENT_DB = -60f // the far end counts as silent when everything in the window is below this
        const val NOISE_ALPHA = 1.0 / 100 // about 1 s of far-silent blocks
        const val NOISE_OVERSUBTRACT = 2.0
        const val STEADY_DB = 3f

        const val STATS_ALPHA = 1.0 / 500 // about 5 s of far-end-only blocks
        const val MIN_GATED = 50
        const val MIN_CORR = 0.5
        const val HYSTERESIS = 0.02
        const val MIN_LOCATED = 20
        const val MIN_FALLBACK = 300
        const val REMEMBER_AFTER = 100
        const val REMEMBER_EVERY = 250
        const val REMEMBER_CHANGE_DB = 0.5f

        const val ATTACK_SAMPLES = 0.010f * 48_000
        val RELEASE = exp(-1.0 / (0.150 * 48_000)).toFloat()
        const val SNAP_DB = 0.01f
        val DB_TO_LN = (ln(10.0) / 20).toFloat()

        fun autoAmount(leak: Float): Int =
            if (leak < NO_LEAK_BELOW_DB) 0
            else (leak + AUTO_OFFSET_DB).roundToInt().coerceIn(0, VoiceClaritySettings.MAX_ECHO_DB)
    }
}

/** dBFS of a mean square in short scale, at least −100. */
private fun powerDb(power: Double): Float =
    if (power <= 0) -100f else (10 * log10(power / (32768.0 * 32768.0))).toFloat().coerceAtLeast(-100f)

/** Counts of leak measurements in 0.1 dB bins from −100 to +30 dB, for a running median that allocates nothing. */
private class LeakHistogram {
    private val bins = IntArray(BINS)
    var count = 0
        private set

    fun add(db: Float) {
        bins[bin(db)]++
        count++
    }

    fun clear() {
        bins.fill(0)
        count = 0
    }

    /** The median, with [prior] (if any) counting as [PRIOR_WEIGHT] measurements. */
    fun median(prior: Float?): Float {
        val priorBin = prior?.let { bin(it) } ?: -1
        val priorWeight = if (prior != null) PRIOR_WEIGHT else 0
        val half = (count + priorWeight + 1) / 2
        var seen = 0
        for (i in 0 until BINS) {
            seen += bins[i] + (if (i == priorBin) priorWeight else 0)
            if (seen >= half) return LOW + (i + 0.5f) * STEP
        }
        return LOW + (BINS - 0.5f) * STEP
    }

    private fun bin(db: Float): Int = ((db - LOW) / STEP).toInt().coerceIn(0, BINS - 1)

    private companion object {
        const val LOW = -100f
        const val STEP = 0.1f
        const val BINS = 1300
        const val PRIOR_WEIGHT = 50 // a remembered leak counts as half a second of measurements
    }
}
