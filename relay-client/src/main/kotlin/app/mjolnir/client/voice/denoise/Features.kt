package app.mjolnir.client.voice.denoise

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

// Port of the signal-processing half of RNNoise 0.1 (xiph/rnnoise at tools/rnnoise-ref/COMMIT, BSD-3-Clause,
// see voice/LICENSE-rnnoise.txt): kiss_fft.c (float, as RNNoise configures it), the band helpers from
// denoise.c, pitch.c and celt_lpc.c. Float/double promotions follow the C code so results match the reference.

internal const val FRAME_SIZE = 480
internal const val WINDOW_SIZE = 2 * FRAME_SIZE
internal const val FREQ_SIZE = FRAME_SIZE + 1
internal const val NB_BANDS = 22
internal const val NB_DELTA_CEPS = 6
internal const val NB_FEATURES = NB_BANDS + 3 * NB_DELTA_CEPS + 2
internal const val PITCH_MIN_PERIOD = 60
internal const val PITCH_MAX_PERIOD = 768
internal const val PITCH_FRAME_SIZE = 960
internal const val PITCH_BUF_SIZE = PITCH_MAX_PERIOD + PITCH_FRAME_SIZE

/** Band edges in units of 4 FFT bins (200 Hz at 48 kHz with a 960-point FFT). */
private val EBAND_5MS = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 10, 12, 14, 16, 20, 24, 28, 34, 40, 48, 60, 78, 100)

/** First bin above the last band edge (20 kHz); the C `interp_band_gain` never writes bins from here up. */
internal const val INTERP_END = 100 shl 2

/**
 * The opus/kiss mixed-radix complex FFT, forward only, with the 1/n scaling `opus_fft` applies. A faithful port,
 * so the rounding is the same as the C reference. Not thread-safe: keep one per [RnNoise]; the tables are shared.
 */
internal class KissFft private constructor(private val tables: Tables) {
    private val nfft get() = tables.nfft

    /** Twiddles, factors and bit-reverse table for one size, shared and immutable. */
    class Tables(val nfft: Int) {
        val twRe = FloatArray(nfft)
        val twIm = FloatArray(nfft)
        val factors = IntArray(2 * MAX_FACTORS)
        val bitrev = IntArray(nfft)
        val scale = 1f / nfft
        var stages = 0
            private set

        init {
            val pi = 3.14159265358979323846264338327
            for (i in 0 until nfft) {
                val phase = (-2 * pi / nfft) * i
                twRe[i] = cos(phase).toFloat()
                twIm[i] = sin(phase).toFloat()
            }
            factor()
            computeBitrev(0, 0, 1, 0)
        }

        private fun factor() {
            var n = nfft
            var p = 4
            do {
                while (n % p != 0) {
                    p = when (p) { 4 -> 2; 2 -> 3; else -> p + 2 }
                    if (p > 32000 || p.toLong() * p > n) p = n
                }
                n /= p
                require(p == 3 || p == 4 || p == 5) { "FFT size $nfft needs radix $p, which is not ported" }
                factors[2 * stages] = p
                stages++
            } while (n > 1)
            for (i in 0 until stages / 2) {
                val tmp = factors[2 * i]
                factors[2 * i] = factors[2 * (stages - i - 1)]
                factors[2 * (stages - i - 1)] = tmp
            }
            n = nfft
            for (i in 0 until stages) {
                n /= factors[2 * i]
                factors[2 * i + 1] = n
            }
        }

        private fun computeBitrev(fout0: Int, f0: Int, fstride: Int, factorIndex: Int) {
            val p = factors[factorIndex]
            val m = factors[factorIndex + 1]
            var f = f0
            var fout = fout0
            if (m == 1) {
                for (j in 0 until p) {
                    bitrev[f] = fout + j
                    f += fstride
                }
            } else {
                for (j in 0 until p) {
                    computeBitrev(fout, f, fstride * p, factorIndex + 2)
                    f += fstride
                    fout += m
                }
            }
        }
    }

    private val fstride = IntArray(MAX_FACTORS + 1)

    /** Forward FFT of ([inRe], [inIm]) into ([outRe], [outIm]), scaled by 1/n like `opus_fft`. */
    fun forward(inRe: FloatArray, inIm: FloatArray, outRe: FloatArray, outIm: FloatArray) {
        val scale = tables.scale
        val bitrev = tables.bitrev
        for (i in 0 until nfft) {
            outRe[bitrev[i]] = scale * inRe[i]
            outIm[bitrev[i]] = scale * inIm[i]
        }
        impl(outRe, outIm)
    }

    private fun impl(re: FloatArray, im: FloatArray) {
        val factors = tables.factors
        fstride[0] = 1
        var l = 0
        var m: Int
        do {
            val p = factors[2 * l]
            m = factors[2 * l + 1]
            fstride[l + 1] = fstride[l] * p
            l++
        } while (m != 1)
        m = factors[2 * l - 1]
        for (i in l - 1 downTo 0) {
            val m2 = if (i != 0) factors[2 * i - 1] else 1
            when (factors[2 * i]) {
                4 -> bfly4(re, im, fstride[i], m, fstride[i], m2)
                3 -> bfly3(re, im, fstride[i], m, fstride[i], m2)
                5 -> bfly5(re, im, fstride[i], m, fstride[i], m2)
            }
            m = m2
        }
    }

    private fun bfly4(re: FloatArray, im: FloatArray, fstride: Int, m: Int, n: Int, mm: Int) {
        if (m == 1) {
            var f = 0
            for (i in 0 until n) {
                val s0r = re[f] - re[f + 2]
                val s0i = im[f] - im[f + 2]
                re[f] += re[f + 2]; im[f] += im[f + 2]
                var s1r = re[f + 1] + re[f + 3]
                var s1i = im[f + 1] + im[f + 3]
                re[f + 2] = re[f] - s1r; im[f + 2] = im[f] - s1i
                re[f] += s1r; im[f] += s1i
                s1r = re[f + 1] - re[f + 3]
                s1i = im[f + 1] - im[f + 3]
                re[f + 1] = s0r + s1i; im[f + 1] = s0i - s1r
                re[f + 3] = s0r - s1i; im[f + 3] = s0i + s1r
                f += 4
            }
            return
        }
        val twRe = tables.twRe
        val twIm = tables.twIm
        val m2 = 2 * m
        val m3 = 3 * m
        for (i in 0 until n) {
            var f = i * mm
            var tw1 = 0
            var tw2 = 0
            var tw3 = 0
            for (j in 0 until m) {
                val a0r = re[f + m]; val a0i = im[f + m]
                val s0r = a0r * twRe[tw1] - a0i * twIm[tw1]
                val s0i = a0r * twIm[tw1] + a0i * twRe[tw1]
                val a1r = re[f + m2]; val a1i = im[f + m2]
                val s1r = a1r * twRe[tw2] - a1i * twIm[tw2]
                val s1i = a1r * twIm[tw2] + a1i * twRe[tw2]
                val a2r = re[f + m3]; val a2i = im[f + m3]
                val s2r = a2r * twRe[tw3] - a2i * twIm[tw3]
                val s2i = a2r * twIm[tw3] + a2i * twRe[tw3]
                val s5r = re[f] - s1r
                val s5i = im[f] - s1i
                re[f] += s1r; im[f] += s1i
                val s3r = s0r + s2r
                val s3i = s0i + s2i
                val s4r = s0r - s2r
                val s4i = s0i - s2i
                re[f + m2] = re[f] - s3r; im[f + m2] = im[f] - s3i
                tw1 += fstride; tw2 += fstride * 2; tw3 += fstride * 3
                re[f] += s3r; im[f] += s3i
                re[f + m] = s5r + s4i; im[f + m] = s5i - s4r
                re[f + m3] = s5r - s4i; im[f + m3] = s5i + s4r
                f++
            }
        }
    }

    private fun bfly3(re: FloatArray, im: FloatArray, fstride: Int, m: Int, n: Int, mm: Int) {
        val twRe = tables.twRe
        val twIm = tables.twIm
        val m2 = 2 * m
        val epi3i = twIm[fstride * m]
        for (i in 0 until n) {
            var f = i * mm
            var tw1 = 0
            var tw2 = 0
            for (k in 0 until m) {
                val a1r = re[f + m]; val a1i = im[f + m]
                val s1r = a1r * twRe[tw1] - a1i * twIm[tw1]
                val s1i = a1r * twIm[tw1] + a1i * twRe[tw1]
                val a2r = re[f + m2]; val a2i = im[f + m2]
                val s2r = a2r * twRe[tw2] - a2i * twIm[tw2]
                val s2i = a2r * twIm[tw2] + a2i * twRe[tw2]
                val s3r = s1r + s2r
                val s3i = s1i + s2i
                var s0r = s1r - s2r
                var s0i = s1i - s2i
                tw1 += fstride; tw2 += fstride * 2
                re[f + m] = re[f] - s3r * .5f
                im[f + m] = im[f] - s3i * .5f
                s0r *= epi3i; s0i *= epi3i
                re[f] += s3r; im[f] += s3i
                re[f + m2] = re[f + m] + s0i
                im[f + m2] = im[f + m] - s0r
                re[f + m] = re[f + m] - s0i
                im[f + m] = im[f + m] + s0r
                f++
            }
        }
    }

    private fun bfly5(re: FloatArray, im: FloatArray, fstride: Int, m: Int, n: Int, mm: Int) {
        val twRe = tables.twRe
        val twIm = tables.twIm
        val yar = twRe[fstride * m]; val yai = twIm[fstride * m]
        val ybr = twRe[fstride * 2 * m]; val ybi = twIm[fstride * 2 * m]
        for (i in 0 until n) {
            val f0 = i * mm
            for (u in 0 until m) {
                val p0 = f0 + u
                val p1 = p0 + m
                val p2 = p0 + 2 * m
                val p3 = p0 + 3 * m
                val p4 = p0 + 4 * m
                val s0r = re[p0]; val s0i = im[p0]
                var t = u * fstride
                val s1r = re[p1] * twRe[t] - im[p1] * twIm[t]
                val s1i = re[p1] * twIm[t] + im[p1] * twRe[t]
                t = 2 * u * fstride
                val s2r = re[p2] * twRe[t] - im[p2] * twIm[t]
                val s2i = re[p2] * twIm[t] + im[p2] * twRe[t]
                t = 3 * u * fstride
                val s3r = re[p3] * twRe[t] - im[p3] * twIm[t]
                val s3i = re[p3] * twIm[t] + im[p3] * twRe[t]
                t = 4 * u * fstride
                val s4r = re[p4] * twRe[t] - im[p4] * twIm[t]
                val s4i = re[p4] * twIm[t] + im[p4] * twRe[t]
                val s7r = s1r + s4r; val s7i = s1i + s4i
                val s10r = s1r - s4r; val s10i = s1i - s4i
                val s8r = s2r + s3r; val s8i = s2i + s3i
                val s9r = s2r - s3r; val s9i = s2i - s3i
                re[p0] = re[p0] + (s7r + s8r)
                im[p0] = im[p0] + (s7i + s8i)
                val s5r = s0r + (s7r * yar + s8r * ybr)
                val s5i = s0i + (s7i * yar + s8i * ybr)
                val s6r = s10i * yai + s9i * ybi
                val s6i = -(s10r * yai + s9r * ybi)
                re[p1] = s5r - s6r; im[p1] = s5i - s6i
                re[p4] = s5r + s6r; im[p4] = s5i + s6i
                val s11r = s0r + (s7r * ybr + s8r * yar)
                val s11i = s0i + (s7i * ybr + s8i * yar)
                val s12r = s9i * yai - s10i * ybi
                val s12i = s10r * ybi - s9r * yai
                re[p2] = s11r + s12r; im[p2] = s11i + s12i
                re[p3] = s11r - s12r; im[p3] = s11i - s12i
            }
        }
    }

    companion object {
        private const val MAX_FACTORS = 8
        private val tables960 by lazy { Tables(WINDOW_SIZE) }

        /** A 960-point FFT, the size RNNoise uses; the tables are built once and shared. */
        fun forWindow(): KissFft = KissFft(tables960)
    }
}

/** Shared constant tables from `check_init`: the analysis/synthesis window and the band DCT. */
internal object DenoiseTables {
    val halfWindow = FloatArray(FRAME_SIZE) { i ->
        val s = sin(.5 * PI * (i + .5) / FRAME_SIZE)
        sin(.5 * PI * s * s).toFloat()
    }
    val dctTable = FloatArray(NB_BANDS * NB_BANDS).also { t ->
        for (i in 0 until NB_BANDS) for (j in 0 until NB_BANDS) {
            val c = cos((i + .5) * j * PI / NB_BANDS)
            t[i * NB_BANDS + j] = if (j == 0) (c.toFloat() * sqrt(.5)).toFloat() else c.toFloat()
        }
    }
}

internal fun computeBandEnergy(bandE: FloatArray, xr: FloatArray, xi: FloatArray, sum: FloatArray) {
    sum.fill(0f, 0, NB_BANDS)
    for (i in 0 until NB_BANDS - 1) {
        val bandSize = (EBAND_5MS[i + 1] - EBAND_5MS[i]) shl 2
        val base = EBAND_5MS[i] shl 2
        for (j in 0 until bandSize) {
            val frac = j.toFloat() / bandSize
            var tmp = xr[base + j] * xr[base + j]
            tmp += xi[base + j] * xi[base + j]
            sum[i] += (1 - frac) * tmp
            sum[i + 1] += frac * tmp
        }
    }
    sum[0] *= 2
    sum[NB_BANDS - 1] *= 2
    System.arraycopy(sum, 0, bandE, 0, NB_BANDS)
}

internal fun computeBandCorr(
    bandE: FloatArray, xr: FloatArray, xi: FloatArray, pr: FloatArray, pi: FloatArray, sum: FloatArray,
) {
    sum.fill(0f, 0, NB_BANDS)
    for (i in 0 until NB_BANDS - 1) {
        val bandSize = (EBAND_5MS[i + 1] - EBAND_5MS[i]) shl 2
        val base = EBAND_5MS[i] shl 2
        for (j in 0 until bandSize) {
            val frac = j.toFloat() / bandSize
            var tmp = xr[base + j] * pr[base + j]
            tmp += xi[base + j] * pi[base + j]
            sum[i] += (1 - frac) * tmp
            sum[i + 1] += frac * tmp
        }
    }
    sum[0] *= 2
    sum[NB_BANDS - 1] *= 2
    System.arraycopy(sum, 0, bandE, 0, NB_BANDS)
}

/**
 * Interpolates band values to bins `0 until INTERP_END`, and zeroes the bins above, which is what the C version
 * leaves there (its memset clears too few bytes to matter, and the arrays it fills start out zero).
 */
internal fun interpBandGain(g: FloatArray, bandE: FloatArray) {
    for (i in 0 until NB_BANDS - 1) {
        val bandSize = (EBAND_5MS[i + 1] - EBAND_5MS[i]) shl 2
        val base = EBAND_5MS[i] shl 2
        for (j in 0 until bandSize) {
            val frac = j.toFloat() / bandSize
            g[base + j] = (1 - frac) * bandE[i] + frac * bandE[i + 1]
        }
    }
    g.fill(0f, INTERP_END, FREQ_SIZE)
}

internal fun dct(out: FloatArray, input: FloatArray) {
    val table = DenoiseTables.dctTable
    for (i in 0 until NB_BANDS) {
        var sum = 0f
        for (j in 0 until NB_BANDS) sum += input[j] * table[j * NB_BANDS + i]
        out[i] = (sum * sqrt(2.0 / 22)).toFloat()
    }
}

internal fun applyWindow(x: FloatArray) {
    val w = DenoiseTables.halfWindow
    for (i in 0 until FRAME_SIZE) {
        x[i] *= w[i]
        x[WINDOW_SIZE - 1 - i] *= w[i]
    }
}

/** Pitch analysis from pitch.c and celt_lpc.c with preallocated scratch. Not thread-safe. */
internal class PitchAnalyzer {
    private val ac = FloatArray(5)
    private val lpc = FloatArray(4)
    private val lpc2 = FloatArray(5)
    private val xLp4 = FloatArray(PITCH_FRAME_SIZE shr 2)
    private val yLp4 = FloatArray((PITCH_FRAME_SIZE + PITCH_MAX_PERIOD - 3 * PITCH_MIN_PERIOD) shr 2)
    private val xcorr = FloatArray((PITCH_MAX_PERIOD - 3 * PITCH_MIN_PERIOD) shr 1)
    private val bestPitch = IntArray(2)
    private val bestNum = FloatArray(2)
    private val bestDen = FloatArray(2)
    private val yyLookup = FloatArray((PITCH_MAX_PERIOD shr 1) + 1)
    private val xcorr3 = FloatArray(3)

    /** `pitch_downsample` for one channel: [x] (length [len]) to [xLp] (length len/2). */
    fun downsample(x: FloatArray, xLp: FloatArray, len: Int) {
        val half = len shr 1
        for (i in 1 until half) xLp[i] = .5f * (.5f * (x[2 * i - 1] + x[2 * i + 1]) + x[2 * i])
        xLp[0] = .5f * (.5f * x[1] + x[0])
        autocorr(xLp, ac, 4, half)
        ac[0] *= 1.0001f
        for (i in 1..4) ac[i] -= ac[i] * (.008f * i) * (.008f * i)
        lpc(lpc, ac, 4)
        var tmp = 1f
        for (i in 0 until 4) {
            tmp *= .9f
            lpc[i] = lpc[i] * tmp
        }
        val c1 = .8f
        lpc2[0] = lpc[0] + .8f
        lpc2[1] = lpc[1] + c1 * lpc[0]
        lpc2[2] = lpc[2] + c1 * lpc[1]
        lpc2[3] = lpc[3] + c1 * lpc[2]
        lpc2[4] = c1 * lpc[3]
        fir5(xLp, lpc2, half)
    }

    private fun fir5(x: FloatArray, num: FloatArray, n: Int) {
        val num0 = num[0]; val num1 = num[1]; val num2 = num[2]; val num3 = num[3]; val num4 = num[4]
        var mem0 = 0f; var mem1 = 0f; var mem2 = 0f; var mem3 = 0f; var mem4 = 0f
        for (i in 0 until n) {
            var sum = x[i]
            sum += num0 * mem0
            sum += num1 * mem1
            sum += num2 * mem2
            sum += num3 * mem3
            sum += num4 * mem4
            mem4 = mem3; mem3 = mem2; mem2 = mem1; mem1 = mem0
            mem0 = x[i]
            x[i] = sum
        }
    }

    /** `_celt_autocorr` without a window: [ac] gets lags 0..[lag] of the first [n] samples of [x]. */
    private fun autocorr(x: FloatArray, ac: FloatArray, lag: Int, n: Int) {
        val fastN = n - lag
        for (k in 0..lag) ac[k] = innerProd(x, 0, x, k, fastN)
        for (k in 0..lag) {
            var d = 0f
            for (i in k + fastN until n) d += x[i] * x[i - k]
            ac[k] += d
        }
    }

    /** `_celt_lpc` (float build). */
    private fun lpc(lpc: FloatArray, ac: FloatArray, p: Int) {
        var error = ac[0]
        lpc.fill(0f, 0, p)
        if (ac[0] == 0f) return
        for (i in 0 until p) {
            var rr = 0f
            for (j in 0 until i) rr += lpc[j] * ac[i - j]
            rr += ac[i + 1]
            val r = -rr / error
            lpc[i] = r
            for (j in 0 until ((i + 1) shr 1)) {
                val tmp1 = lpc[j]
                val tmp2 = lpc[i - 1 - j]
                lpc[j] = tmp1 + r * tmp2
                lpc[i - 1 - j] = tmp2 + r * tmp1
            }
            error -= r * r * error
            if (error < .001f * ac[0]) break
        }
    }

    /** `pitch_search`: returns the pitch lag of [x] (starting at [xOff] in [buf]) against [y] = buf. */
    fun search(buf: FloatArray, xOff: Int, len: Int, maxPitch: Int): Int {
        val lag = len + maxPitch
        for (j in 0 until (len shr 2)) xLp4[j] = buf[xOff + 2 * j]
        for (j in 0 until (lag shr 2)) yLp4[j] = buf[2 * j]
        for (i in 0 until (maxPitch shr 2)) xcorr[i] = innerProd(xLp4, 0, yLp4, i, len shr 2)
        findBestPitch(xcorr, yLp4, len shr 2, maxPitch shr 2)
        for (i in 0 until (maxPitch shr 1)) {
            xcorr[i] = 0f
            if (abs(i - 2 * bestPitch[0]) > 2 && abs(i - 2 * bestPitch[1]) > 2) continue
            val sum = innerProd(buf, xOff, buf, i, len shr 1)
            xcorr[i] = maxOf(-1f, sum)
        }
        findBestPitch(xcorr, buf, len shr 1, maxPitch shr 1)
        val b = bestPitch[0]
        val offset = if (b > 0 && b < (maxPitch shr 1) - 1) {
            val a = xcorr[b - 1]
            val bb = xcorr[b]
            val c = xcorr[b + 1]
            when {
                (c - a) > .7f * (bb - a) -> 1
                (a - c) > .7f * (bb - c) -> -1
                else -> 0
            }
        } else 0
        return 2 * b - offset
    }

    private fun findBestPitch(xcorr: FloatArray, y: FloatArray, len: Int, maxPitch: Int) {
        var syy = 1f
        bestNum[0] = -1f; bestNum[1] = -1f
        bestDen[0] = 0f; bestDen[1] = 0f
        bestPitch[0] = 0; bestPitch[1] = 1
        for (j in 0 until len) syy += y[j] * y[j]
        for (i in 0 until maxPitch) {
            if (xcorr[i] > 0) {
                val xcorr16 = xcorr[i] * 1e-12f
                val num = xcorr16 * xcorr16
                if (num * bestDen[1] > bestNum[1] * syy) {
                    if (num * bestDen[0] > bestNum[0] * syy) {
                        bestNum[1] = bestNum[0]
                        bestDen[1] = bestDen[0]
                        bestPitch[1] = bestPitch[0]
                        bestNum[0] = num
                        bestDen[0] = syy
                        bestPitch[0] = i
                    } else {
                        bestNum[1] = num
                        bestDen[1] = syy
                        bestPitch[1] = i
                    }
                }
            }
            syy += y[i + len] * y[i + len] - y[i] * y[i]
            syy = maxOf(1f, syy)
        }
    }

    private var t0Out = 0

    /**
     * `remove_doubling` on the downsampled buffer [x]. [t0] is the candidate period at full rate; returns the
     * pitch gain, and the corrected period through [period].
     */
    fun removeDoubling(x: FloatArray, maxPeriod0: Int, minPeriod0: Int, n0: Int, t0: Int, prevPeriod0: Int, prevGain: Float): Float {
        val maxPeriod = maxPeriod0 / 2
        val minPeriod = minPeriod0 / 2
        var t0h = t0 / 2
        val prevPeriod = prevPeriod0 / 2
        val n = n0 / 2
        val xo = maxPeriod // x += maxperiod
        if (t0h >= maxPeriod) t0h = maxPeriod - 1
        var t = t0h
        val bigT0 = t0h
        var xx = 0f
        var xy = 0f
        for (i in 0 until n) {
            xx += x[xo + i] * x[xo + i]
            xy += x[xo + i] * x[xo - bigT0 + i]
        }
        yyLookup[0] = xx
        var yy = xx
        for (i in 1..maxPeriod) {
            yy = yy + x[xo - i] * x[xo - i] - x[xo + n - i] * x[xo + n - i]
            yyLookup[i] = maxOf(0f, yy)
        }
        yy = yyLookup[bigT0]
        var bestXy = xy
        var bestYy = yy
        val g0 = pitchGain(xy, xx, yy)
        var g = g0
        for (k in 2..15) {
            val t1 = (2 * bigT0 + k) / (2 * k)
            if (t1 < minPeriod) break
            val t1b = if (k == 2) {
                if (t1 + bigT0 > maxPeriod) bigT0 else bigT0 + t1
            } else {
                (2 * SECOND_CHECK[k] * bigT0 + k) / (2 * k)
            }
            var xy1 = 0f
            var xy2 = 0f
            for (i in 0 until n) {
                xy1 += x[xo + i] * x[xo - t1 + i]
                xy2 += x[xo + i] * x[xo - t1b + i]
            }
            xy = .5f * (xy1 + xy2)
            yy = .5f * (yyLookup[t1] + yyLookup[t1b])
            val g1 = pitchGain(xy, xx, yy)
            val cont = when {
                abs(t1 - prevPeriod) <= 1 -> prevGain
                abs(t1 - prevPeriod) <= 2 && 5 * k * k < bigT0 -> .5f * prevGain
                else -> 0f
            }
            var thresh = maxOf(.3f, .7f * g0 - cont)
            if (t1 < 3 * minPeriod) {
                thresh = maxOf(.4f, .85f * g0 - cont)
            } else if (t1 < 2 * minPeriod) {
                thresh = maxOf(.5f, .9f * g0 - cont)
            }
            if (g1 > thresh) {
                bestXy = xy
                bestYy = yy
                t = t1
                g = g1
            }
        }
        bestXy = maxOf(0f, bestXy)
        var pg = if (bestYy <= bestXy) 1f else bestXy / (bestYy + 1)
        for (k in 0 until 3) xcorr3[k] = innerProd(x, xo, x, xo - (t + k - 1), n)
        val offset = when {
            (xcorr3[2] - xcorr3[0]) > .7f * (xcorr3[1] - xcorr3[0]) -> 1
            (xcorr3[0] - xcorr3[2]) > .7f * (xcorr3[1] - xcorr3[2]) -> -1
            else -> 0
        }
        if (pg > g) pg = g
        t0Out = maxOf(minPeriod0, 2 * t + offset)
        return pg
    }

    /** The period chosen by the last [removeDoubling]. */
    val period: Int get() = t0Out

    private fun pitchGain(xy: Float, xx: Float, yy: Float): Float = (xy / sqrt((1 + xx * yy).toDouble())).toFloat()

    private companion object {
        val SECOND_CHECK = intArrayOf(0, 0, 3, 2, 3, 2, 5, 2, 3, 2, 3, 2, 5, 2, 3, 2)
    }
}

/** Dot product of `x[xOff until xOff+n]` and `y[yOff until yOff+n]`, summed in order like `celt_inner_prod`. */
internal fun innerProd(x: FloatArray, xOff: Int, y: FloatArray, yOff: Int, n: Int): Float {
    var s = 0f
    for (i in 0 until n) s += x[xOff + i] * y[yOff + i]
    return s
}
