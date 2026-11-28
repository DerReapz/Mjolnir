package app.mjolnir.client.voice.clarity

import app.mjolnir.client.voice.clarity.ClarityTestAudio.FRAME
import app.mjolnir.client.voice.clarity.ClarityTestAudio.clip
import app.mjolnir.client.voice.clarity.ClarityTestAudio.energy
import app.mjolnir.client.voice.clarity.ClarityTestAudio.loop
import app.mjolnir.client.voice.clarity.ClarityTestAudio.ratioDb
import app.mjolnir.client.voice.clarity.ClarityTestAudio.toShorts
import app.mjolnir.client.voice.clarity.ClarityTestAudio.tone
import app.mjolnir.client.voice.clarity.ClarityTestAudio.whiteNoise
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NoiseRemoverTest {
    private fun fixed(strength: Int) = VoiceClaritySettings(noiseAuto = false, noiseStrength = strength)
    private val auto = VoiceClaritySettings(noiseAuto = true)

    /** Runs [input] through [nr] in whole frames; returns the output and each frame's probability. */
    private fun run(
        nr: NoiseRemover,
        input: ShortArray,
        settings: (frame: Int) -> VoiceClaritySettings,
        onFrame: (frame: Int) -> Unit = {},
    ): Pair<ShortArray, List<Float?>> {
        val out = ShortArray(input.size / FRAME * FRAME)
        val probs = ArrayList<Float?>()
        val frame = ShortArray(FRAME)
        for (k in 0 until input.size / FRAME) {
            System.arraycopy(input, k * FRAME, frame, 0, FRAME)
            probs += nr.process(frame, FRAME, settings(k))
            System.arraycopy(frame, 0, out, k * FRAME, FRAME)
            onFrame(k)
        }
        return out to probs
    }

    @Test fun strengthZeroIsBitIdenticalAndRunsNoModel() {
        val input = clip("speech_fan")
        val (out, probs) = run(NoiseRemover(), input, { fixed(0) })
        assertContentEquals(input, out)
        assertTrue(probs.all { it == null }, "no probability when the model doesn't run")
    }

    @Test fun fullStrengthCutsNoiseByAtLeast20Db() {
        val input = loop(clip("noise_only"), 2)
        val (out, probs) = run(NoiseRemover(), input, { fixed(100) })
        assertTrue(probs.all { it != null })
        val from = RATE_HALF_SECOND // let the model settle
        val cut = ratioDb(energy(input, from), energy(out, from))
        println("NoiseRemoverTest 100% on noise_only: ${"%.1f".format(cut)} dB lower")
        assertTrue(cut >= 20, "noise only $cut dB lower")
    }

    @Test fun fullStrengthIsQuieterThanThirtyPercent() {
        val input = loop(clip("noise_only"), 2)
        val (out30, _) = run(NoiseRemover(), input, { fixed(30) })
        val (out100, _) = run(NoiseRemover(), input, { fixed(100) })
        val from = RATE_HALF_SECOND
        val gap = ratioDb(energy(out30, from), energy(out100, from))
        println("NoiseRemoverTest 30% vs 100% on noise_only: 100% is ${"%.1f".format(gap)} dB quieter")
        assertTrue(gap >= 3, "100% only $gap dB quieter than 30%")
    }

    @Test fun autoSettlesLowInAQuietRoom() {
        val nr = NoiseRemover()
        val strengths = ArrayList<Float>()
        run(nr, whiteNoise(5.0, -60.0, seed = 7), { auto }) { strengths += nr.strength }
        println("NoiseRemoverTest Auto, quiet room: ${nr.effectiveStrength}%")
        assertTrue(nr.effectiveStrength <= 40, "Auto chose ${nr.effectiveStrength}% in a quiet room")
        assertSlowSlew(strengths)
    }

    @Test fun autoSettlesHighWithAFan() {
        val nr = NoiseRemover()
        val strengths = ArrayList<Float>()
        run(nr, loop(clip("speech_fan"), 2), { auto }) { strengths += nr.strength }
        println("NoiseRemoverTest Auto, speech with fan: ${nr.effectiveStrength}%")
        assertTrue(nr.effectiveStrength >= 80, "Auto chose ${nr.effectiveStrength}% with a fan")
        assertSlowSlew(strengths)
    }

    /** Auto moves the floor (0.4 dB per percent) at most 1 dB per 100 ms, i.e. 2.5 percent per 5 frames. */
    private fun assertSlowSlew(strengths: List<Float>) {
        for (i in 5 until strengths.size) {
            val db = 0.4f * abs(strengths[i] - strengths[i - 5])
            assertTrue(db <= 1.0f + 1e-4f, "floor moved $db dB in 100 ms at frame $i")
        }
    }

    @Test fun fixedStrengthChangesRampAtMostOneDbPer10Ms() {
        val nr = NoiseRemover()
        val strengths = ArrayList<Float>()
        val input = loop(clip("speech_fan"), 2)
        run(nr, input, { if (it < 50) fixed(10) else fixed(100) }) { strengths += nr.strength }
        for (i in 1 until strengths.size) {
            // Two halves per frame, so at most 2 dB per frame.
            assertTrue(0.4f * abs(strengths[i] - strengths[i - 1]) <= 2.0f + 1e-4f, "floor jumped at frame $i")
        }
        assertEquals(100, nr.effectiveStrength)
    }

    @Test fun shortFramesKeepWorkingAndKeepTheSampleCount() {
        val input = loop(clip("speech_fan"), 2)
        val nr = NoiseRemover()
        val out = ShortArray(input.size)
        val frame = ShortArray(FRAME)
        var pos = 0
        var calls = 0
        while (pos < input.size) {
            val count = minOf(if (calls % 2 == 0) 700 else 960, input.size - pos)
            frame.fill(SENTINEL)
            System.arraycopy(input, pos, frame, 0, count)
            assertNotNull(nr.process(frame, count, fixed(10)), "call $calls: the model ran")
            for (i in count until FRAME) assertEquals(SENTINEL, frame[i], "call $calls: sample $i past count untouched")
            System.arraycopy(frame, 0, out, pos, count)
            pos += count
            calls++
        }
        assertEquals(input.size, pos, "total samples out equal the total in")
        // At 10% the output is mostly the input, delayed by the model's one half (480 samples).
        val lag = 480
        var xy = 0.0; var xx = 0.0; var yy = 0.0
        for (i in 4800 until input.size) {
            val x = input[i - lag].toDouble(); val y = out[i].toDouble()
            xy += x * y; xx += x * x; yy += y * y
        }
        val corr = xy / sqrt(xx * yy)
        println("NoiseRemoverTest short frames: correlation with the input delayed 10 ms ${"%.3f".format(corr)}")
        assertTrue(corr >= 0.9, "correlation $corr with the delayed input")
    }

    @Test fun switchingStrengthToZeroAndBackDoesNotClick() {
        val amplitude = 6000.0
        val input = toShorts(tone(3.0, 440.0, amplitude))
        val nr = NoiseRemover()
        val (out, probs) = run(nr, input, { if (it in 50 until 100) fixed(0) else fixed(60) })
        // A 440 Hz sine moves at most 0.058 × amplitude per sample; a click is a jump far bigger than that.
        var worst = 0.0
        for (i in 2400 + 1 until out.size) worst = maxOf(worst, abs(out[i] - out[i - 1]).toDouble())
        println("NoiseRemoverTest 60% -> 0% -> 60%: largest sample step ${"%.3f".format(worst / amplitude)} × amplitude")
        assertTrue(worst <= 0.15 * amplitude, "largest step ${worst / amplitude} × amplitude")
        // Once the ramp down has finished, 0% is bit-identical and the model is off.
        val from = 80 * FRAME; val to = 100 * FRAME
        assertContentEquals(input.copyOfRange(from, to), out.copyOfRange(from, to))
        assertTrue(probs.subList(80, 100).all { it == null })
        assertTrue(probs.subList(110, probs.size).all { it != null })
    }

    /**
     * A remover whose clock charges [halfMs] for each half the model actually processes (and [extraMs] once at the
     * frame index [spikeFrame]), so skipped and paused frames are free, as on a real device.
     */
    private class SlowDevice(halfMs: Double, extraMs: Double = 0.0, spikeFrame: Int = -1) {
        var frameIndex = 0
        private var now = 0L
        private var seen = 0
        private var reads = 0
        val nr: NoiseRemover = NoiseRemover(clock = {
            val halves = nr.modelHalves
            now += ((halves - seen) * halfMs * 1e6).toLong()
            seen = halves
            // The second read of a frame is its end: add the spike there.
            if (reads++ % 2 == 1 && frameIndex == spikeFrame) now += (extraMs * 1e6).toLong()
            now
        })
    }

    private fun assertPausesOnASlowDevice(frameMs: Double) {
        val device = SlowDevice(halfMs = frameMs / 2)
        val nr = device.nr
        val input = loop(clip("speech_fan"), 3)
        val frame = ShortArray(FRAME)
        var pausedAt = -1
        for (k in 0 until 150) {
            device.frameIndex = k
            System.arraycopy(input, k * FRAME, frame, 0, FRAME)
            val prob = nr.process(frame, FRAME, fixed(60))
            if (nr.paused && pausedAt < 0) pausedAt = k
            if (pausedAt >= 0 && k > pausedAt) {
                assertTrue(nr.paused, "$frameMs ms: stays paused")
                assertNull(prob, "$frameMs ms: no probability while paused")
                // The first paused frame crossfades out of the model; after that the audio is untouched.
                if (k > pausedAt + 1) {
                    assertContentEquals(input.copyOfRange(k * FRAME, (k + 1) * FRAME), frame, "frame $k passes through")
                }
            }
        }
        println("NoiseRemoverTest $frameMs ms per frame: paused at frame $pausedAt")
        assertTrue(pausedAt in 45..100, "$frameMs ms per frame: paused at frame $pausedAt, not within 1–2 s")
        nr.onCallStart()
        assertFalse(nr.paused, "a new call clears the pause")
    }

    @Test fun aDeviceTooSlowForTheModelPauses() {
        assertPausesOnASlowDevice(30.0)
        assertPausesOnASlowDevice(100.0)
    }

    @Test fun oneLongStallDoesNotPause() {
        // A fast device (1 ms per frame) with one 800 ms stall (a GC pause or the machine suspending).
        val device = SlowDevice(halfMs = 0.5, extraMs = 800.0, spikeFrame = 40)
        val input = loop(clip("speech_fan"), 3)
        val frame = ShortArray(FRAME)
        val probs = ArrayList<Float?>()
        for (k in 0 until 150) {
            device.frameIndex = k
            System.arraycopy(input, k * FRAME, frame, 0, FRAME)
            probs += device.nr.process(frame, FRAME, fixed(60))
            assertFalse(device.nr.paused, "frame $k: one stall doesn't pause the call")
        }
        assertEquals(listOf(41), probs.indices.filter { probs[it] == null }, "only the frame after the stall is skipped")
    }

    @Test fun aSingleSlowFrameSkipsOneFrameAndDoesNotPause() {
        val device = SlowDevice(halfMs = 0.5, extraMs = 25.0, spikeFrame = 40)
        val input = loop(clip("speech_fan"), 3)
        val frame = ShortArray(FRAME)
        val probs = ArrayList<Float?>()
        for (k in 0 until 150) {
            device.frameIndex = k
            System.arraycopy(input, k * FRAME, frame, 0, FRAME)
            probs += device.nr.process(frame, FRAME, fixed(60))
            assertFalse(device.nr.paused, "frame $k: a single slow frame doesn't pause")
        }
        assertEquals(listOf(41), probs.indices.filter { probs[it] == null }, "only the frame after the slow one is skipped")
    }

    private companion object {
        const val RATE_HALF_SECOND = 24_000
        const val SENTINEL: Short = 12_345
    }
}
