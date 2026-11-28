package app.mjolnir.client.voice.clarity

import app.mjolnir.client.voice.denoise.DenoiseTables
import app.mjolnir.client.voice.denoise.RNNOISE_FRAME
import app.mjolnir.client.voice.denoise.RnNoise
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Noise removal for one microphone stream: RNNoise with a strength (a gain floor from 0 dB at 0% to −40 dB at 100%),
 * Auto, and a fallback for devices that can't keep up. Call [process] once per captured frame on the capture thread;
 * the status properties may be read from any thread.
 *
 * **Delay.** While the model runs, the output lags the input by RNNoise's look-behind of one half (480 samples,
 * 10 ms). At 0% the model is not run and the audio is untouched, with no delay.
 *
 * **Transitions never click.** Turning the model on or off moves the output by 10 ms, so the change is crossfaded over
 * 10 ms with RNNoise's own power-complementary window:
 * - out of the model: the model's already-windowed pending output ([RnNoise.pendingOutput]) fades out while the new
 *   signal fades in, so leaving costs no extra model run;
 * - into the model: the model is primed with the last 480 input samples, so its first output is already the delayed
 *   signal, and it fades in over the old one.
 *
 * Strength changes ramp: at most 1 dB of floor per 10 ms half for the slider, 1 dB per 100 ms for Auto. Setting the
 * strength to 0 ramps the floor up to 0 dB (an exact delayed copy) before the model stops.
 *
 * **Falling behind.** Each [process] call is timed with [clock] (nanoseconds, read exactly twice per call), and only
 * frames that ran the model count: skipped frames are nearly free and would hide a device that can't keep up. If the
 * average of the last 50 model frames (each counted as at most 40 ms, so one long stall isn't "too slow") is above
 * 12 ms, or the last one took over 20 ms, the device is behind and the
 * next frame skips the model: it passes the input through still delayed by 10 ms, so the output timing stays put.
 * The frame after that tries the model again, and only a model frame within budget ends "behind". After more than
 * 1 s of audio behind (skipped frames included), noise removal is [paused] for the rest of the call, until
 * [onCallStart]. So a single slow frame costs one skipped frame, and a device too slow for the model pauses.
 */
class NoiseRemover(
    private val model: RnNoise = RnNoise(),
    private val clock: () -> Long = System::nanoTime,
) {
    private enum class Mode { NONE, DRY, DELAYED, WET }

    private var mode = Mode.NONE

    /** The strength in effect, in percent; NaN before the first frame of a call. */
    @Volatile private var level = Float.NaN

    /** The strength in effect (what Auto chose, while Auto is on), 0–100. */
    val effectiveStrength: Int get() = strength.roundToInt()

    /** [effectiveStrength] unrounded. */
    internal val strength: Float get() = level.let { if (it.isNaN()) 0f else it }

    /** How many halves the model has processed, for tests that charge time per model run. */
    internal var modelHalves = 0
        private set

    /** True once this call fell behind for more than 1 s; noise removal stays off until [onCallStart]. */
    @Volatile var paused = false
        private set

    // Timing.
    private val frameNanos = LongArray(TIMING_FRAMES)
    private var timedFrames = 0
    private var timingIndex = 0
    private var timingSum = 0L
    private var behind = false // updated by frames that ran the model
    private var skipNext = false
    private var behindMs = 0.0

    // Auto: the noise power over non-speech halves (short scale squared), NaN until the first one.
    private var noisePower = Double.NaN

    // Buffers. `pending` holds model output not yet written out (only after short frames); `prevPad` is how much of
    // the last half fed to the model was zero padding, whose output is dropped when it comes out.
    private var input = FloatArray(VOICE_FRAME)
    private var wet = FloatArray(VOICE_FRAME)
    private var alt = FloatArray(VOICE_FRAME)
    private var mix = FloatArray(VOICE_FRAME)
    private var pending = FloatArray(VOICE_FRAME + 2 * HALF)
    private var pendingLen = 0
    private var prevPad = 0
    private val history = FloatArray(HALF) // the last 480 input samples
    private val inHalf = FloatArray(HALF)
    private val outHalf = FloatArray(HALF)
    private val tail = FloatArray(HALF)

    /**
     * Cleans [frame]`[0 until count]` in place. Returns the 20 ms voice probability (the larger of the two halves'),
     * or null when the model didn't run: strength 0, paused, or skipped to catch up.
     */
    fun process(frame: ShortArray, count: Int, settings: VoiceClaritySettings): Float? {
        if (count <= 0) return null
        val start = clock()
        ensureCapacity(count)
        for (i in 0 until count) input[i] = frame[i].toFloat()
        val s = settings.clamped()
        val target = if (s.noiseAuto) autoTarget() else s.noiseStrength.toFloat()
        if (mode == Mode.NONE) level = target
        val wantModel = !paused && (target > 0f || level > 0f)
        val next = when {
            !wantModel -> Mode.DRY
            skipNext && mode != Mode.NONE -> if (mode == Mode.DRY) Mode.DRY else Mode.DELAYED
            else -> Mode.WET
        }

        var prob: Float? = null
        when (next) {
            Mode.DRY -> when (mode) {
                Mode.WET -> { fadeOutOfModel(input, count); write(frame, mix, count) }
                Mode.DELAYED -> { delayed(count); crossfade(alt, input, count); write(frame, mix, count) }
                else -> Unit // untouched: bit-identical
            }
            Mode.DELAYED -> {
                delayed(count)
                if (mode == Mode.WET) { fadeOutOfModel(alt, count); write(frame, mix, count) }
                else write(frame, alt, count)
            }
            Mode.WET -> {
                if (mode != Mode.WET) {
                    if (mode != Mode.DELAYED) model.reset()
                    prime()
                }
                prob = runModel(count, s)
                when (mode) {
                    Mode.DRY -> { crossfade(input, wet, count); write(frame, mix, count) }
                    Mode.DELAYED -> { delayed(count); crossfade(alt, wet, count); write(frame, mix, count) }
                    else -> write(frame, wet, count)
                }
            }
            Mode.NONE -> error("unreachable")
        }
        mode = next
        remember(count)
        record(clock() - start, count, ranModel = next == Mode.WET)
        return prob
    }

    /** Starts a new call: clears the model, the pause, the timing and Auto's noise estimate. */
    fun onCallStart() {
        model.reset()
        mode = Mode.NONE
        level = Float.NaN
        paused = false
        frameNanos.fill(0); timedFrames = 0; timingIndex = 0; timingSum = 0
        behind = false; skipNext = false; behindMs = 0.0
        noisePower = Double.NaN
        history.fill(0f)
        pendingLen = 0; prevPad = 0
    }

    /** Auto's strength for the current noise estimate: 30% at −60 dBFS or below, rising to 100% at −35 dBFS. */
    private fun autoTarget(): Float {
        val p = noisePower
        if (p.isNaN()) return AUTO_START
        val db = 10 * log10(p.coerceAtLeast(1e-10) / (32768.0 * 32768.0))
        val t = ((db - AUTO_QUIET_DB) / (AUTO_LOUD_DB - AUTO_QUIET_DB)).coerceIn(0.0, 1.0)
        return (AUTO_MIN + (AUTO_MAX - AUTO_MIN) * t).toFloat()
    }

    /** Feeds the last 480 input samples, so the model's next output is the delayed signal; its own output is dropped. */
    private fun prime() {
        System.arraycopy(history, 0, inHalf, 0, HALF)
        model.processHalf(inHalf, outHalf, floorFor(level))
        modelHalves++
        pendingLen = 0
        prevPad = 0
    }

    /** Runs the model over `input[0 until count]` into `wet[0 until count]`; returns the larger voice probability. */
    private fun runModel(count: Int, s: VoiceClaritySettings): Float {
        var prob = 0f
        var pos = 0
        while (pos < count) {
            val n = min(HALF, count - pos)
            System.arraycopy(input, pos, inHalf, 0, n)
            if (n < HALF) inHalf.fill(0f, n, HALF)
            val target = if (s.noiseAuto) autoTarget() else s.noiseStrength.toFloat()
            val step = if (s.noiseAuto) AUTO_STEP else FIXED_STEP
            level += (target - level).coerceIn(-step, step)
            val v = model.processHalf(inHalf, outHalf, floorFor(level))
            modelHalves++
            // This output is the previous half fed in; drop the part that was padding.
            val keep = HALF - prevPad
            System.arraycopy(outHalf, 0, pending, pendingLen, keep)
            pendingLen += keep
            prevPad = HALF - n
            if (v < NOISE_VAD) {
                var e = 0.0
                for (i in 0 until n) e += inHalf[i].toDouble() * inHalf[i]
                val power = e / n
                noisePower = if (noisePower.isNaN()) power else noisePower + NOISE_ALPHA * (power - noisePower)
            }
            prob = max(prob, v)
            pos += n
        }
        System.arraycopy(pending, 0, wet, 0, count)
        pendingLen -= count
        System.arraycopy(pending, count, pending, 0, pendingLen)
        return prob
    }

    /** `alt[0 until count]` = the input delayed by one half, unprocessed: in step with the model's output. */
    private fun delayed(count: Int) {
        val fromHistory = min(HALF, count)
        System.arraycopy(history, 0, alt, 0, fromHistory)
        if (count > HALF) System.arraycopy(input, 0, alt, HALF, count - HALF)
    }

    /** `mix` = [from] fading out and [to] fading in over the first half, with the window's power-complementary halves. */
    private fun crossfade(from: FloatArray, to: FloatArray, count: Int) {
        for (i in 0 until count) {
            mix[i] = if (i < HALF) {
                val w = WINDOW_SQ[i]
                (1 - w) * from[i] + w * to[i]
            } else {
                to[i]
            }
        }
    }

    /** `mix` = the model's output still owed (any pending samples, then its windowed tail) fading into [to]. */
    private fun fadeOutOfModel(to: FloatArray, count: Int) {
        model.pendingOutput(tail)
        val tailLen = HALF - prevPad
        for (i in 0 until count) {
            val j = i - pendingLen
            mix[i] = when {
                j < 0 -> pending[i]
                j < tailLen -> tail[j] + WINDOW_SQ[j] * to[i]
                else -> to[i]
            }
        }
        pendingLen = 0
        prevPad = 0
    }

    private fun write(frame: ShortArray, src: FloatArray, count: Int) {
        for (i in 0 until count) frame[i] = src[i].roundToInt().coerceIn(-32768, 32767).toShort()
    }

    /** Keeps the last 480 input samples in [history]. */
    private fun remember(count: Int) {
        if (count >= HALF) {
            System.arraycopy(input, count - HALF, history, 0, HALF)
        } else {
            System.arraycopy(history, count, history, 0, HALF - count)
            System.arraycopy(input, 0, history, HALF - count, count)
        }
    }

    private fun record(nanos: Long, count: Int, ranModel: Boolean) {
        skipNext = false
        if (ranModel) {
            // In the average each frame counts as at most 40 ms, so one long stall (a GC pause, the machine
            // suspending) can't hold it over budget for the next second; a consistently slow device still is.
            val counted = min(nanos, AVERAGE_CAP_NANOS)
            timingSum += counted - frameNanos[timingIndex]
            frameNanos[timingIndex] = counted
            timingIndex = (timingIndex + 1) % TIMING_FRAMES
            if (timedFrames < TIMING_FRAMES) timedFrames++
            behind = timingSum / timedFrames > BEHIND_AVERAGE_NANOS || nanos > BEHIND_FRAME_NANOS
            skipNext = behind
        } else if (mode == Mode.DRY) {
            behind = false // the model is off (strength 0), so there is nothing to fall behind on
        }
        if (!behind) {
            behindMs = 0.0
        } else {
            behindMs += count / 48.0
            if (behindMs > PAUSE_AFTER_MS) paused = true
        }
    }

    private fun ensureCapacity(count: Int) {
        if (input.size >= count) return
        input = FloatArray(count); wet = FloatArray(count); alt = FloatArray(count); mix = FloatArray(count)
        pending = pending.copyOf(count + 2 * HALF)
    }

    private companion object {
        const val HALF = RNNOISE_FRAME
        const val VOICE_FRAME = 2 * HALF

        /** The rising half of RNNoise's window, squared: w² here and (1 − w²) on the other signal sum to 1. */
        val WINDOW_SQ = FloatArray(HALF) { DenoiseTables.halfWindow[it].let { w -> w * w } }

        const val AUTO_START = 60f
        const val AUTO_MIN = 30.0
        const val AUTO_MAX = 100.0
        const val AUTO_QUIET_DB = -60.0
        const val AUTO_LOUD_DB = -35.0

        /** Percent per 10 ms half: 0.4 dB of floor per percent, so 1 dB per 10 ms (slider) and 1 dB per 100 ms (Auto). */
        const val FIXED_STEP = 2.5f
        const val AUTO_STEP = 0.25f

        /** Halves with a lower voice probability count as noise; the estimate averages over about 2 s. */
        const val NOISE_VAD = 0.3f
        val NOISE_ALPHA = 1 - exp(-10.0 / 2000.0)

        const val TIMING_FRAMES = 50 // 1 s of 20 ms frames
        const val BEHIND_AVERAGE_NANOS = 12_000_000L
        const val BEHIND_FRAME_NANOS = 20_000_000L
        const val AVERAGE_CAP_NANOS = 40_000_000L
        const val PAUSE_AFTER_MS = 1000.0

        /** The linear gain floor for a strength: 10^(−0.4·strength/20), so 0% = 1 (no cut) and 100% = 0.01 (−40 dB). */
        fun floorFor(strength: Float): Float = 10.0.pow(-0.4 * strength / 20).toFloat()
    }
}
