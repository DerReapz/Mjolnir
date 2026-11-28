package app.mjolnir.client.voice.denoise

import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Samples in one RNNoise half: 10 ms at 48 kHz. Two halves make one 20 ms voice frame. */
const val RNNOISE_FRAME = 480

/**
 * RNNoise 0.1 noise removal, a pure-Kotlin port of xiph/rnnoise's `denoise.c` at tools/rnnoise-ref/COMMIT
 * (BSD-3-Clause, see voice/LICENSE-rnnoise.txt). It is matched to the C reference build on the clips in the tests.
 *
 * Feed consecutive 10 ms halves of 48 kHz mono audio as floats in short scale (−32768..32767). The output lags the
 * input by one half, which is RNNoise's look-behind. One instance holds one stream's state and is not thread-safe.
 * [processHalf] allocates nothing.
 */
class RnNoise(weights: RnnWeights = RnnWeights.bundled()) {
    private val rnn = RnnState(weights)
    private val fft = KissFft.forWindow()
    private val pitch = PitchAnalyzer()

    // State (DenoiseState in C).
    private val analysisMem = FloatArray(FRAME_SIZE)
    private val rawAnalysisMem = FloatArray(FRAME_SIZE)
    private val cepstralMem = Array(CEPS_MEM) { FloatArray(NB_BANDS) }
    private var memId = 0
    private val synthesisMem = FloatArray(FRAME_SIZE)
    private val pitchBuf = FloatArray(PITCH_BUF_SIZE)
    private var lastGain = 0f
    private var lastPeriod = 0
    private val memHpX = FloatArray(2)
    private val lastG = FloatArray(NB_BANDS)

    // Per-call scratch, kept here so processing allocates nothing.
    private val x = FloatArray(FRAME_SIZE)
    private val win = FloatArray(WINDOW_SIZE)
    private val zeros = FloatArray(WINDOW_SIZE)
    private val fftRe = FloatArray(WINDOW_SIZE)
    private val fftIm = FloatArray(WINDOW_SIZE)
    private val xr = FloatArray(FREQ_SIZE)
    private val xi = FloatArray(FREQ_SIZE)
    private val pr = FloatArray(FREQ_SIZE)
    private val pi = FloatArray(FREQ_SIZE)
    private val rawR = FloatArray(FREQ_SIZE)
    private val rawI = FloatArray(FREQ_SIZE)
    private val ex = FloatArray(NB_BANDS)
    private val ep = FloatArray(NB_BANDS)
    private val exp = FloatArray(NB_BANDS)
    private val bandSum = FloatArray(NB_BANDS)
    private val tmp = FloatArray(NB_BANDS)
    private val ly = FloatArray(NB_BANDS)
    private val features = FloatArray(NB_FEATURES)
    private val g = FloatArray(NB_BANDS)
    private val gFloored = FloatArray(NB_BANDS)
    private val gf = FloatArray(FREQ_SIZE)
    private val r = FloatArray(NB_BANDS)
    private val rf = FloatArray(FREQ_SIZE)
    private val norm = FloatArray(NB_BANDS)
    private val pitchLp = FloatArray(PITCH_BUF_SIZE shr 1)
    private val p = FloatArray(WINDOW_SIZE)
    private val synth = FloatArray(WINDOW_SIZE)

    /**
     * Processes one 10 ms half: [RNNOISE_FRAME] samples of [input] in short scale; writes the same count to [output]
     * (which may be [input]) and returns the voice probability from 0 to 1.
     *
     * [gainFloor] is a linear minimum band gain: 0 is RNNoise's normal output, 1 passes the input through (delayed by
     * the look-behind). Each band gain is clamped to at least the floor before interpolation, and the floor's share of
     * whatever RNNoise's high-pass and pitch filter took away from the input is put back, so a floor of 1 reproduces
     * the input. A NaN floor counts as 0.
     */
    fun processHalf(input: FloatArray, output: FloatArray, gainFloor: Float = 0f): Float {
        require(input.size >= FRAME_SIZE && output.size >= FRAME_SIZE) { "a half is $FRAME_SIZE samples" }
        val floor = if (gainFloor.isNaN()) 0f else gainFloor.coerceIn(0f, 1f)
        biquad(input)
        if (floor > 0f) {
            System.arraycopy(rawAnalysisMem, 0, win, 0, FRAME_SIZE)
            System.arraycopy(input, 0, win, FRAME_SIZE, FRAME_SIZE)
            applyWindow(win)
            forwardTransform(rawR, rawI, win)
        }
        System.arraycopy(input, 0, rawAnalysisMem, 0, FRAME_SIZE)

        val silence = computeFrameFeatures()
        var vadProb = 0f
        if (!silence) {
            vadProb = rnn.compute(g, features)
            pitchFilter()
            for (i in 0 until NB_BANDS) {
                val alpha = .6f
                g[i] = max(g[i], alpha * lastG[i])
                lastG[i] = g[i]
                gFloored[i] = max(g[i], floor)
            }
            interpBandGain(gf, gFloored)
            if (floor > 0f) {
                for (i in 0 until FREQ_SIZE) {
                    xr[i] = xr[i] * gf[i] + floor * (rawR[i] - xr[i])
                    xi[i] = xi[i] * gf[i] + floor * (rawI[i] - xi[i])
                }
            } else {
                for (i in 0 until FREQ_SIZE) {
                    xr[i] *= gf[i]
                    xi[i] *= gf[i]
                }
            }
        } else if (floor > 0f) {
            for (i in 0 until FREQ_SIZE) {
                xr[i] += floor * (rawR[i] - xr[i])
                xi[i] += floor * (rawI[i] - xi[i])
            }
        }
        frameSynthesis(output)
        return vadProb
    }

    /**
     * Copies into [out] ([RNNOISE_FRAME] samples) the processed output still owed to the next half: the last frame's
     * second half, already faded out by the synthesis window. Mixed with the next half of some other signal faded in
     * by the window's rising half, it crossfades out of the model without running it again.
     */
    internal fun pendingOutput(out: FloatArray) {
        System.arraycopy(synthesisMem, 0, out, 0, FRAME_SIZE)
    }

    /** Clears all stream state, as if newly created. */
    fun reset() {
        analysisMem.fill(0f); rawAnalysisMem.fill(0f); synthesisMem.fill(0f)
        cepstralMem.forEach { it.fill(0f) }
        memId = 0
        pitchBuf.fill(0f)
        lastGain = 0f; lastPeriod = 0
        memHpX.fill(0f); lastG.fill(0f)
        rnn.reset()
    }

    /** The DC-blocking high-pass, `input` -> [x]; the feedback uses double precision as in the C code. */
    private fun biquad(input: FloatArray) {
        for (i in 0 until FRAME_SIZE) {
            val xIn = input[i]
            val yi = input[i] + memHpX[0]
            memHpX[0] = (memHpX[1] + (B_HP0 * xIn.toDouble() - A_HP0 * yi.toDouble())).toFloat()
            memHpX[1] = (B_HP1 * xIn.toDouble() - A_HP1 * yi.toDouble()).toFloat()
            x[i] = yi
        }
    }

    /** Real-input FFT of the 960-sample [input]; keeps the first [FREQ_SIZE] bins. */
    private fun forwardTransform(outR: FloatArray, outI: FloatArray, input: FloatArray) {
        fft.forward(input, zeros, fftRe, fftIm)
        System.arraycopy(fftRe, 0, outR, 0, FREQ_SIZE)
        System.arraycopy(fftIm, 0, outI, 0, FREQ_SIZE)
    }

    private fun inverseTransform(out: FloatArray, inR: FloatArray, inI: FloatArray) {
        // Rebuild the Hermitian spectrum in `win` (real) and `p` (imaginary), both free at this point.
        for (i in 0 until FREQ_SIZE) {
            win[i] = inR[i]; p[i] = inI[i]
        }
        for (i in FREQ_SIZE until WINDOW_SIZE) {
            win[i] = win[WINDOW_SIZE - i]
            p[i] = -p[WINDOW_SIZE - i]
        }
        fft.forward(win, p, fftRe, fftIm)
        // Output in reverse order for the inverse.
        out[0] = WINDOW_SIZE * fftRe[0]
        for (i in 1 until WINDOW_SIZE) out[i] = WINDOW_SIZE * fftRe[WINDOW_SIZE - i]
    }

    private fun frameAnalysis() {
        System.arraycopy(analysisMem, 0, win, 0, FRAME_SIZE)
        System.arraycopy(x, 0, win, FRAME_SIZE, FRAME_SIZE)
        System.arraycopy(x, 0, analysisMem, 0, FRAME_SIZE)
        applyWindow(win)
        forwardTransform(xr, xi, win)
        computeBandEnergy(ex, xr, xi, bandSum)
    }

    /** Port of `compute_frame_features`; returns true for silence (the model is then not run). */
    private fun computeFrameFeatures(): Boolean {
        frameAnalysis()
        System.arraycopy(pitchBuf, FRAME_SIZE, pitchBuf, 0, PITCH_BUF_SIZE - FRAME_SIZE)
        System.arraycopy(x, 0, pitchBuf, PITCH_BUF_SIZE - FRAME_SIZE, FRAME_SIZE)
        pitch.downsample(pitchBuf, pitchLp, PITCH_BUF_SIZE)
        var pitchIndex = pitch.search(
            pitchLp, PITCH_MAX_PERIOD shr 1, PITCH_FRAME_SIZE, PITCH_MAX_PERIOD - 3 * PITCH_MIN_PERIOD,
        )
        pitchIndex = PITCH_MAX_PERIOD - pitchIndex
        val gain = pitch.removeDoubling(
            pitchLp, PITCH_MAX_PERIOD, PITCH_MIN_PERIOD, PITCH_FRAME_SIZE, pitchIndex, lastPeriod, lastGain,
        )
        pitchIndex = pitch.period
        lastPeriod = pitchIndex
        lastGain = gain
        System.arraycopy(pitchBuf, PITCH_BUF_SIZE - WINDOW_SIZE - pitchIndex, p, 0, WINDOW_SIZE)
        applyWindow(p)
        forwardTransform(pr, pi, p)
        computeBandEnergy(ep, pr, pi, bandSum)
        computeBandCorr(exp, xr, xi, pr, pi, bandSum)
        for (i in 0 until NB_BANDS) exp[i] = (exp[i] / sqrt(.001 + ex[i] * ep[i])).toFloat()
        dct(tmp, exp)
        for (i in 0 until NB_DELTA_CEPS) features[NB_BANDS + 2 * NB_DELTA_CEPS + i] = tmp[i]
        features[NB_BANDS + 2 * NB_DELTA_CEPS] = (features[NB_BANDS + 2 * NB_DELTA_CEPS] - 1.3).toFloat()
        features[NB_BANDS + 2 * NB_DELTA_CEPS + 1] = (features[NB_BANDS + 2 * NB_DELTA_CEPS + 1] - 0.9).toFloat()
        features[NB_BANDS + 3 * NB_DELTA_CEPS] = (.01 * (pitchIndex - 300)).toFloat()
        var logMax = -2f
        var follow = -2f
        var e = 0f
        for (i in 0 until NB_BANDS) {
            var l = log10(1e-2 + ex[i]).toFloat()
            l = max((logMax - 7).toDouble(), max(follow - 1.5, l.toDouble())).toFloat()
            ly[i] = l
            logMax = max(logMax, l)
            follow = max(follow - 1.5, l.toDouble()).toFloat()
            e += ex[i]
        }
        if (e < 0.04) {
            // No audio: avoid messing up the state.
            features.fill(0f)
            return true
        }
        dct(features, ly)
        features[0] -= 12
        features[1] -= 4
        val ceps0 = cepstralMem[memId]
        val ceps1 = cepstralMem[if (memId < 1) CEPS_MEM + memId - 1 else memId - 1]
        val ceps2 = cepstralMem[if (memId < 2) CEPS_MEM + memId - 2 else memId - 2]
        System.arraycopy(features, 0, ceps0, 0, NB_BANDS)
        memId++
        for (i in 0 until NB_DELTA_CEPS) {
            features[i] = ceps0[i] + ceps1[i] + ceps2[i]
            features[NB_BANDS + i] = ceps0[i] - ceps2[i]
            features[NB_BANDS + NB_DELTA_CEPS + i] = ceps0[i] - 2 * ceps1[i] + ceps2[i]
        }
        // Spectral variability features.
        if (memId == CEPS_MEM) memId = 0
        var specVariability = 0f
        for (i in 0 until CEPS_MEM) {
            var minDist = 1e15f
            for (j in 0 until CEPS_MEM) {
                var dist = 0f
                val a = cepstralMem[i]
                val b = cepstralMem[j]
                for (k in 0 until NB_BANDS) {
                    val t = a[k] - b[k]
                    dist += t * t
                }
                if (j != i) minDist = min(minDist, dist)
            }
            specVariability += minDist
        }
        features[NB_BANDS + 3 * NB_DELTA_CEPS + 1] = (specVariability / CEPS_MEM - 2.1).toFloat()
        return false
    }

    /** Port of `pitch_filter`: mixes in the pitch-delayed spectrum, then renormalises each band. */
    private fun pitchFilter() {
        for (i in 0 until NB_BANDS) {
            var ri: Float = if (exp[i] > g[i]) {
                1f
            } else {
                val e2 = exp[i] * exp[i]
                val g2 = g[i] * g[i]
                (e2 * (1 - g2) / (.001 + g2 * (1 - e2))).toFloat()
            }
            ri = sqrt(min(1f, max(0f, ri)).toDouble()).toFloat()
            ri = (ri * sqrt(ex[i] / (1e-8 + ep[i]))).toFloat()
            r[i] = ri
        }
        interpBandGain(rf, r)
        for (i in 0 until FREQ_SIZE) {
            xr[i] += rf[i] * pr[i]
            xi[i] += rf[i] * pi[i]
        }
        computeBandEnergy(tmp, xr, xi, bandSum)
        for (i in 0 until NB_BANDS) norm[i] = sqrt(ex[i] / (1e-8 + tmp[i])).toFloat()
        interpBandGain(rf, norm)
        for (i in 0 until FREQ_SIZE) {
            xr[i] *= rf[i]
            xi[i] *= rf[i]
        }
    }

    private fun frameSynthesis(out: FloatArray) {
        inverseTransform(synth, xr, xi)
        applyWindow(synth)
        for (i in 0 until FRAME_SIZE) out[i] = synth[i] + synthesisMem[i]
        System.arraycopy(synth, FRAME_SIZE, synthesisMem, 0, FRAME_SIZE)
    }

    private companion object {
        const val CEPS_MEM = 8
        const val A_HP0 = -1.99599f
        const val A_HP1 = 0.99600f
        const val B_HP0 = -2f
        const val B_HP1 = 1f
    }
}
