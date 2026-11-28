package app.mjolnir.client.voice.clarity

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/** Test audio for the clarity chain: 48 kHz mono, 20 ms frames of 960 samples. */
object ClarityTestAudio {
    const val FRAME = 960
    const val RATE = 48_000

    /** One of Task 1's clips (3 s, s16le) from test resources. */
    fun clip(name: String): ShortArray {
        val bytes = checkNotNull(javaClass.getResourceAsStream("/voice/clips/$name.pcm")) { "missing clip $name" }
            .use { it.readBytes() }
        val shorts = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return ShortArray(shorts.remaining()) { shorts.get(it) }
    }

    fun loop(x: ShortArray, times: Int): ShortArray = ShortArray(x.size * times) { x[it % x.size] }

    /** Uniform white noise at [dbfs] RMS. */
    fun whiteNoise(seconds: Double, dbfs: Double, seed: Int): ShortArray {
        val rnd = Random(seed)
        val amplitude = 32768 * 10.0.pow(dbfs / 20) * sqrt(3.0)
        return ShortArray((seconds * RATE).toInt()) { (amplitude * (2 * rnd.nextDouble() - 1)).roundToInt().toShort() }
    }

    fun tone(seconds: Double, hz: Double, amplitude: Double): FloatArray =
        FloatArray((seconds * RATE).toInt()) { (amplitude * sin(2 * PI * hz * it / RATE)).toFloat() }

    /**
     * Speech-like test voice: harmonic syllables (pitch 100–200 Hz) of 80–250 ms with 15 ms raised-cosine edges,
     * 40–150 ms gaps and a 300 ms pause every few syllables. Syllable bodies have an RMS near [levelDb] dBFS (±3 dB).
     */
    fun speech(seconds: Double, seed: Int, levelDb: Double = -20.0): FloatArray {
        val rnd = Random(seed)
        val out = FloatArray((seconds * RATE).toInt())
        val harmonics = 6
        val norm = sqrt((1..harmonics).sumOf { 1.0 / (it * it) } / 2) // RMS of the unit-amplitude harmonic stack
        val edge = (0.015 * RATE).toInt()
        var t = (0.05 * RATE).toInt()
        var n = 0
        while (t < out.size) {
            val len = ((0.08 + 0.17 * rnd.nextDouble()) * RATE).toInt()
            val f0 = 100 + 100 * rnd.nextDouble()
            val gain = 32768 * 10.0.pow((levelDb + 6 * rnd.nextDouble() - 3) / 20) / norm
            for (i in 0 until len) {
                if (t + i >= out.size) break
                val env = when {
                    i < edge -> 0.5 - 0.5 * cos(PI * i / edge)
                    i >= len - edge -> 0.5 - 0.5 * cos(PI * (len - i) / edge)
                    else -> 1.0
                }
                var v = 0.0
                for (k in 1..harmonics) v += sin(2 * PI * k * f0 * i / RATE) / k
                out[t + i] = (gain * env * v).toFloat()
            }
            t += len + ((0.04 + 0.11 * rnd.nextDouble()) * RATE).toInt()
            if (++n % 6 == 0) t += (0.3 * RATE).toInt()
        }
        return out
    }

    fun toShorts(x: FloatArray): ShortArray = ShortArray(x.size) { x[it].roundToInt().coerceIn(-32768, 32767).toShort() }

    fun energy(x: ShortArray, from: Int = 0, to: Int = x.size): Double {
        var e = 0.0
        for (i in from until to) e += x[i].toDouble() * x[i]
        return e
    }

    fun energy(x: FloatArray, from: Int = 0, to: Int = x.size): Double {
        var e = 0.0
        for (i in from until to) e += x[i].toDouble() * x[i]
        return e
    }

    fun rmsDbfs(x: ShortArray, from: Int = 0, to: Int = x.size): Double =
        dbfs(sqrt(energy(x, from, to) / (to - from).coerceAtLeast(1)))

    fun rmsDbfs(x: FloatArray, from: Int = 0, to: Int = x.size): Double =
        dbfs(sqrt(energy(x, from, to) / (to - from).coerceAtLeast(1)))

    fun dbfs(rms: Double): Double = if (rms <= 0) -100.0 else (20 * log10(rms / 32768)).coerceAtLeast(-100.0)

    fun ratioDb(numerator: Double, denominator: Double): Double = 10 * log10(numerator / denominator)
}
