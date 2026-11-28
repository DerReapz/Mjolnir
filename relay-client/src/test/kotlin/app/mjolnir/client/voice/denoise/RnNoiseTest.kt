package app.mjolnir.client.voice.denoise

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RnNoiseTest {
    private val clips = listOf("speech_fan", "speech_keyboard", "noise_only")

    @Test fun matchesReferenceOnClips() {
        for (clip in clips) {
            val input = readPcm("$clip.pcm")
            val expected = readPcm("$clip.expected.pcm")
            val expectedVad = readVad("$clip.vad.txt")
            val halves = input.size / RNNOISE_FRAME
            assertEquals(halves, expectedVad.size, "$clip: one VAD line per half")
            assertEquals(input.size, expected.size, "$clip: expected output length")

            val rn = RnNoise()
            val (output, vad) = run(rn, input)
            var sumSq = 0.0
            for (i in output.indices) {
                // The C driver clamps to short range and truncates, so compare the same way.
                val d = (toShortLikeC(output[i]) - expected[i]) / 32768.0
                sumSq += d * d
            }
            val rms = sqrt(sumSq / output.size)
            val worstVad = vad.indices.maxOf { abs(vad[it] - expectedVad[it]) }
            println("RnNoiseTest $clip: output RMS error ${"%.2e".format(rms)} of full scale, worst VAD error ${"%.4f".format(worstVad)}")
            assertTrue(rms <= 1e-3, "$clip: RMS error $rms of full scale")
            for (h in vad.indices) {
                assertTrue(abs(vad[h] - expectedVad[h]) <= 0.02f, "$clip half $h: VAD ${vad[h]} vs ${expectedVad[h]}")
            }
        }
    }

    @Test fun fullFloorPassesThroughAfterTheLookBehind() {
        val input = readPcm("speech_fan.pcm")
        val rn = RnNoise()
        val (output, _) = run(rn, input, gainFloor = 1f)
        var worst = 0.0
        for (i in output.indices) {
            val delayed = if (i >= RNNOISE_FRAME) input[i - RNNOISE_FRAME] else 0f
            worst = maxOf(worst, abs(output[i] - delayed) / 32768.0)
        }
        assertTrue(worst <= 1e-4, "worst deviation from the delayed input: $worst of full scale")
    }

    @Test fun resetClearsState() {
        val input = readPcm("speech_keyboard.pcm")
        val rn = RnNoise()
        val (first, firstVad) = run(rn, input)
        rn.reset()
        val (second, secondVad) = run(rn, input)
        assertContentEquals(first, second)
        assertContentEquals(firstVad, secondVad)
    }

    @Test fun processingBudget() {
        val input = readPcm("speech_fan.pcm")
        val halves = input.size / RNNOISE_FRAME
        val rn = RnNoise()
        val inHalf = FloatArray(RNNOISE_FRAME)
        val outHalf = FloatArray(RNNOISE_FRAME)
        fun half(h: Int) {
            System.arraycopy(input, (h % halves) * RNNOISE_FRAME, inHalf, 0, RNNOISE_FRAME)
            rn.processHalf(inHalf, outHalf, gainFloor = 0.1f)
        }
        repeat(2000) { half(it) } // warm-up, lets the JIT compile the hot paths
        // Best of 5 timed batches, so one batch slowed by CI load or a GC pause doesn't fail the build.
        val count = 500
        val perHalfMs = (0 until 5).minOf {
            val start = System.nanoTime()
            repeat(count) { half(it) }
            (System.nanoTime() - start) / 1e6 / count
        }
        println("RnNoiseTest processingBudget: ${"%.3f".format(perHalfMs)} ms per 10 ms half, ${"%.3f".format(2 * perHalfMs)} ms per 20 ms frame (best of 5)")
        assertTrue(perHalfMs <= 1.0, "average $perHalfMs ms per half")
    }

    @Test fun nanFloorCountsAsZero() {
        val input = readPcm("speech_fan.pcm")
        val (expected, expectedVad) = run(RnNoise(), input, gainFloor = 0f)
        val (actual, actualVad) = run(RnNoise(), input, gainFloor = Float.NaN)
        assertTrue(actual.none { it.isNaN() }, "no NaN in the output")
        assertContentEquals(expected, actual)
        assertContentEquals(expectedVad, actualVad)
    }

    private fun run(rn: RnNoise, input: FloatArray, gainFloor: Float = 0f): Pair<FloatArray, FloatArray> {
        val halves = input.size / RNNOISE_FRAME
        val output = FloatArray(halves * RNNOISE_FRAME)
        val vad = FloatArray(halves)
        val inHalf = FloatArray(RNNOISE_FRAME)
        val outHalf = FloatArray(RNNOISE_FRAME)
        for (h in 0 until halves) {
            System.arraycopy(input, h * RNNOISE_FRAME, inHalf, 0, RNNOISE_FRAME)
            vad[h] = rn.processHalf(inHalf, outHalf, gainFloor)
            System.arraycopy(outHalf, 0, output, h * RNNOISE_FRAME, RNNOISE_FRAME)
        }
        return output to vad
    }

    private fun toShortLikeC(v: Float): Int = v.coerceIn(-32768f, 32767f).toInt()

    private fun resource(name: String): ByteArray =
        checkNotNull(javaClass.getResourceAsStream("/voice/clips/$name")) { "missing clip $name" }.use { it.readBytes() }

    /** s16le samples as short-scale floats, as the RNNoise demo converts them. */
    private fun readPcm(name: String): FloatArray {
        val shorts = ByteBuffer.wrap(resource(name)).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return FloatArray(shorts.remaining()) { shorts.get(it).toFloat() }
    }

    private fun readVad(name: String): FloatArray =
        resource(name).decodeToString().lines().filter { it.isNotBlank() }.map { it.trim().toFloat() }.toFloatArray()
}
