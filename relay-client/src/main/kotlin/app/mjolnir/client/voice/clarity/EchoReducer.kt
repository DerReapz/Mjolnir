package app.mjolnir.client.voice.clarity

import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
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
 * - **Delay:** for each speaker-to-mic delay from 0 to 200 ms in 10 ms steps, it tracks the correlation of the mic's
 *   level (dB) with what [far] says played that long ago, over far-end-only moments (playout above −40 dBFS and the
 *   voice probability below 0.3). The best delay wins, with a little hysteresis.
 * - **Leak:** the average of (mic − far) dB at that delay over far-end-only moments where the far level is steady,
 *   for the whole call, starting from what [memory] holds for the speaker. Until the delay is clear it uses the
 *   loudest far level of the last 200 ms instead (after 3 s), so headphones with no echo still read as no leak.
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
    private var located = 0
    private var locatedSum = 0.0
    private var fallback = 0
    private var fallbackSum = 0.0
    private var sinceRemembered = 0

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

    /** Starts a new call on the speaker named [speakerKey] ("Windows default" counts as one): starts from its leak. */
    fun onCallStart(speakerKey: String) {
        this.speakerKey = speakerKey
        prior = memory.leakDb(speakerKey)
        gated = 0; meanY = 0.0; varY = 0.0
        meanX.fill(0.0); varX.fill(0.0); cov.fill(0.0)
        best = -1
        located = 0; locatedSum = 0.0; fallback = 0; fallbackSum = 0.0; sinceRemembered = 0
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
        val micDb = rmsDbfs(frame, from, from + n)
        // farAt[i] is the far level at delay (i − AHEAD) × 10 ms: from 40 ms ahead of the delays searched to 230 ms.
        for (i in 0 until WINDOW) farAt[i] = far.levelAt(atMs - (i - AHEAD) * STEP_MS)
        var farMax = FarEndReference.UNKNOWN_DB
        for (c in 0 until CANDIDATES) farMax = max(farMax, farAt[AHEAD + c])

        if (farMax > ACTIVE_DB && (voiceProb == null || voiceProb < LEARN_VAD)) learn(micDb, farMax)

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

    private fun learn(micDb: Float, farMax: Float) {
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

        // Leak.
        if (confident()) {
            val b = AHEAD + best
            val f = farAt[b]
            if (f > ACTIVE_DB && abs(farAt[b - 1] - f) < STEADY_DB && abs(farAt[b + 1] - f) < STEADY_DB) {
                located++
                locatedSum += micDb - f
            }
        } else {
            fallback++
            fallbackSum += micDb - farMax
        }
        val learned = when {
            located >= MIN_LOCATED -> blend(locatedSum, located)
            fallback >= MIN_FALLBACK -> blend(fallbackSum, fallback)
            else -> null
        }
        if (learned != null) {
            leak = learned
            leakKnown = true
            val key = speakerKey
            // Remembered once there is a second of located learning (or the fallback's 3 s), then every 2.5 s.
            val settled = located >= REMEMBER_AFTER || fallback >= MIN_FALLBACK
            if (key != null && settled && sinceRemembered++ % REMEMBER_EVERY == 0) memory.remember(key, learned)
        }
    }

    /** The call's average, with the remembered leak counting as [PRIOR_WEIGHT] blocks. */
    private fun blend(sum: Double, n: Int): Float {
        val p = prior ?: return (sum / n).toFloat()
        return ((p * PRIOR_WEIGHT + sum) / (PRIOR_WEIGHT + n)).toFloat()
    }

    private fun corr(c: Int): Double = cov[c] / sqrt(varX[c] * varY + 1e-9)

    private fun confident(): Boolean = best >= 0 && gated >= MIN_GATED && corr(best) >= MIN_CORR

    private companion object {
        const val SAMPLES_PER_MS = 48
        const val BLOCK = 480 // 10 ms
        const val STEP_MS = 10
        const val CANDIDATES = 21 // 0..200 ms
        const val AHEAD = 4 // window positions before 0 ms
        const val BEHIND = 3 // and past 200 ms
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
        const val STEADY_DB = 3f

        const val STATS_ALPHA = 1.0 / 500 // about 5 s of far-end-only blocks
        const val MIN_GATED = 50
        const val MIN_CORR = 0.5
        const val HYSTERESIS = 0.02
        const val MIN_LOCATED = 20
        const val MIN_FALLBACK = 300
        const val PRIOR_WEIGHT = 50.0
        const val REMEMBER_AFTER = 100
        const val REMEMBER_EVERY = 250

        const val ATTACK_SAMPLES = 0.010f * 48_000
        val RELEASE = exp(-1.0 / (0.150 * 48_000)).toFloat()
        const val SNAP_DB = 0.01f
        val DB_TO_LN = (ln(10.0) / 20).toFloat()

        fun autoAmount(leak: Float): Int =
            if (leak < NO_LEAK_BELOW_DB) 0
            else (leak + AUTO_OFFSET_DB).roundToInt().coerceIn(0, VoiceClaritySettings.MAX_ECHO_DB)
    }
}
