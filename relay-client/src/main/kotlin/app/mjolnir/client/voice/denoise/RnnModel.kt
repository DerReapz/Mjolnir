package app.mjolnir.client.voice.denoise

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor

// Port of RNNoise 0.1's rnn.c (xiph/rnnoise at tools/rnnoise-ref/COMMIT, BSD-3-Clause, see
// voice/LICENSE-rnnoise.txt): the GRU model, its int8 weights and the table-based activations.
// The arithmetic follows the C float code step by step so results match the reference build.

internal const val ACTIVATION_TANH = 0
internal const val ACTIVATION_SIGMOID = 1
internal const val ACTIVATION_RELU = 2
private const val WEIGHTS_SCALE = 1f / 256

/**
 * A dense layer. Weights are stored transposed from the C layout (`weights[i * nbInputs + j]` is the C
 * `input_weights[j * nbNeurons + i]`) so each neuron reads a contiguous row; the summation order is unchanged.
 */
internal class DenseLayer(
    val nbInputs: Int,
    val nbNeurons: Int,
    val activation: Int,
    val bias: FloatArray,
    val weights: FloatArray,
) {
    fun compute(output: FloatArray, input: FloatArray) {
        for (i in 0 until nbNeurons) {
            var sum = bias[i]
            val row = i * nbInputs
            for (j in 0 until nbInputs) sum += weights[row + j] * input[j]
            output[i] = WEIGHTS_SCALE * sum
        }
        for (i in 0 until nbNeurons) output[i] = activate(activation, output[i])
    }
}

/**
 * A GRU layer. Gate g (0 update, 1 reset, 2 output) of neuron i reads row `g * nbNeurons + i` of [inputWeights]
 * (length [nbInputs]) and of [recurrentWeights] (length [nbNeurons]), again transposed from the C layout.
 */
internal class GruLayer(
    val nbInputs: Int,
    val nbNeurons: Int,
    val activation: Int,
    val bias: FloatArray,
    val inputWeights: FloatArray,
    val recurrentWeights: FloatArray,
) {
    /** Updates [state] in place from [input]; [z], [r] and [h] are caller-owned scratch of at least nbNeurons. */
    fun compute(state: FloatArray, input: FloatArray, z: FloatArray, r: FloatArray, h: FloatArray) {
        val n = nbNeurons
        val m = nbInputs
        for (i in 0 until n) {
            var sum = bias[i]
            val inRow = i * m
            val recRow = i * n
            for (j in 0 until m) sum += inputWeights[inRow + j] * input[j]
            for (j in 0 until n) sum += recurrentWeights[recRow + j] * state[j]
            z[i] = sigmoidApprox(WEIGHTS_SCALE * sum)
        }
        for (i in 0 until n) {
            var sum = bias[n + i]
            val inRow = (n + i) * m
            val recRow = (n + i) * n
            for (j in 0 until m) sum += inputWeights[inRow + j] * input[j]
            for (j in 0 until n) sum += recurrentWeights[recRow + j] * state[j]
            r[i] = sigmoidApprox(WEIGHTS_SCALE * sum)
        }
        for (i in 0 until n) {
            var sum = bias[2 * n + i]
            val inRow = (2 * n + i) * m
            val recRow = (2 * n + i) * n
            for (j in 0 until m) sum += inputWeights[inRow + j] * input[j]
            for (j in 0 until n) sum += recurrentWeights[recRow + j] * state[j] * r[j]
            sum = activate(activation, WEIGHTS_SCALE * sum)
            h[i] = z[i] * state[i] + (1 - z[i]) * sum
        }
        System.arraycopy(h, 0, state, 0, n)
    }
}

/** The RNNoise 0.1 model weights. Immutable, so one instance is shared by every [RnNoise]. */
class RnnWeights internal constructor(
    internal val inputDense: DenseLayer,
    internal val vadGru: GruLayer,
    internal val noiseGru: GruLayer,
    internal val denoiseGru: GruLayer,
    internal val denoiseOutput: DenseLayer,
    internal val vadOutput: DenseLayer,
) {
    init {
        require(inputDense.nbInputs == NB_FEATURES) { "input layer takes ${inputDense.nbInputs} features" }
        require(vadGru.nbInputs == inputDense.nbNeurons)
        require(noiseGru.nbInputs == inputDense.nbNeurons + vadGru.nbNeurons + NB_FEATURES)
        require(denoiseGru.nbInputs == vadGru.nbNeurons + noiseGru.nbNeurons + NB_FEATURES)
        require(denoiseOutput.nbInputs == denoiseGru.nbNeurons && denoiseOutput.nbNeurons == NB_BANDS)
        require(vadOutput.nbInputs == vadGru.nbNeurons && vadOutput.nbNeurons == 1)
    }

    companion object {
        private const val RESOURCE = "/voice/rnnoise-weights.bin"
        private val bundled: RnnWeights by lazy {
            val bytes = checkNotNull(RnnWeights::class.java.getResourceAsStream(RESOURCE)) { "missing $RESOURCE" }
                .use { it.readBytes() }
            load(bytes)
        }

        /** The model bundled with the app (classic RNNoise 0.1), loaded once and shared. */
        fun bundled(): RnnWeights = bundled

        /** Parses the binary written by `tools/rnnoise-ref/convert_weights.c`. */
        internal fun load(bytes: ByteArray): RnnWeights {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val magic = ByteArray(4).also { buf.get(it) }.decodeToString()
            require(magic == "RNNW") { "not an RNNoise weights file" }
            require(buf.int == 1) { "unsupported weights version" }
            require(buf.int == 6) { "expected 6 layers" }
            fun ints(count: Int) = FloatArray(count) { buf.get().toFloat() }
            fun transpose(c: FloatArray, inputs: Int, rows: Int) =
                FloatArray(inputs * rows) { k -> c[(k % inputs) * rows + k / inputs] }
            fun header(kind: Int): IntArray {
                require(buf.get().toInt() == kind) { "unexpected layer kind" }
                val activation = buf.get().toInt()
                val inputs = buf.short.toInt()
                val neurons = buf.short.toInt()
                require(neurons in 1..MAX_NEURONS && inputs > 0) { "bad layer size" }
                return intArrayOf(activation, inputs, neurons)
            }
            fun dense(): DenseLayer {
                val (activation, inputs, neurons) = header(0)
                val bias = ints(neurons)
                val weights = transpose(ints(inputs * neurons), inputs, neurons)
                return DenseLayer(inputs, neurons, activation, bias, weights)
            }
            fun gru(): GruLayer {
                val (activation, inputs, neurons) = header(1)
                val bias = ints(3 * neurons)
                val input = transpose(ints(inputs * 3 * neurons), inputs, 3 * neurons)
                val recurrent = transpose(ints(neurons * 3 * neurons), neurons, 3 * neurons)
                return GruLayer(inputs, neurons, activation, bias, input, recurrent)
            }
            val weights = RnnWeights(dense(), gru(), gru(), gru(), dense(), dense())
            require(!buf.hasRemaining()) { "trailing bytes in weights file" }
            return weights
        }
    }
}

internal const val MAX_NEURONS = 128

/** Per-stream recurrent state and scratch for [RnnWeights]; port of `compute_rnn`. */
internal class RnnState(private val model: RnnWeights) {
    private val vadGruState = FloatArray(model.vadGru.nbNeurons)
    private val noiseGruState = FloatArray(model.noiseGru.nbNeurons)
    private val denoiseGruState = FloatArray(model.denoiseGru.nbNeurons)
    private val denseOut = FloatArray(model.inputDense.nbNeurons)
    private val noiseInput = FloatArray(model.noiseGru.nbInputs)
    private val denoiseInput = FloatArray(model.denoiseGru.nbInputs)
    private val vadOut = FloatArray(1)
    private val z = FloatArray(MAX_NEURONS)
    private val r = FloatArray(MAX_NEURONS)
    private val h = FloatArray(MAX_NEURONS)

    fun reset() {
        vadGruState.fill(0f); noiseGruState.fill(0f); denoiseGruState.fill(0f)
    }

    /** Runs one frame of [features] (42 values); writes 22 band gains and returns the voice probability. */
    fun compute(gains: FloatArray, features: FloatArray): Float {
        val dense = model.inputDense.nbNeurons
        val vad = model.vadGru.nbNeurons
        val noise = model.noiseGru.nbNeurons
        model.inputDense.compute(denseOut, features)
        model.vadGru.compute(vadGruState, denseOut, z, r, h)
        model.vadOutput.compute(vadOut, vadGruState)
        System.arraycopy(denseOut, 0, noiseInput, 0, dense)
        System.arraycopy(vadGruState, 0, noiseInput, dense, vad)
        System.arraycopy(features, 0, noiseInput, dense + vad, NB_FEATURES)
        model.noiseGru.compute(noiseGruState, noiseInput, z, r, h)
        System.arraycopy(vadGruState, 0, denoiseInput, 0, vad)
        System.arraycopy(noiseGruState, 0, denoiseInput, vad, noise)
        System.arraycopy(features, 0, denoiseInput, vad + noise, NB_FEATURES)
        model.denoiseGru.compute(denoiseGruState, denoiseInput, z, r, h)
        model.denoiseOutput.compute(gains, denoiseGruState)
        return vadOut[0]
    }
}

private fun activate(activation: Int, x: Float): Float = when (activation) {
    ACTIVATION_SIGMOID -> sigmoidApprox(x)
    ACTIVATION_TANH -> tansigApprox(x)
    ACTIVATION_RELU -> if (x < 0) 0f else x
    else -> error("unknown activation $activation")
}

internal fun tansigApprox(x0: Float): Float {
    var x = x0
    // Tests are reversed to catch NaNs, as in the C code.
    if (!(x < 8)) return 1f
    if (!(x > -8)) return -1f
    if (x.isNaN()) return 0f
    var sign = 1f
    if (x < 0) {
        x = -x; sign = -1f
    }
    val i = floor((.5f + 25 * x).toDouble()).toInt()
    x -= .04f * i
    var y = TANSIG_TABLE[i]
    val dy = 1 - y * y
    y += x * dy * (1 - y * x)
    return sign * y
}

internal fun sigmoidApprox(x: Float): Float = (.5 + .5 * tansigApprox((.5 * x).toFloat())).toFloat()

private val TANSIG_TABLE = floatArrayOf(
    0.000000f, 0.039979f, 0.079830f, 0.119427f, 0.158649f, 0.197375f, 0.235496f, 0.272905f, 0.309507f, 0.345214f,
    0.379949f, 0.413644f, 0.446244f, 0.477700f, 0.507977f, 0.537050f, 0.564900f, 0.591519f, 0.616909f, 0.641077f,
    0.664037f, 0.685809f, 0.706419f, 0.725897f, 0.744277f, 0.761594f, 0.777888f, 0.793199f, 0.807569f, 0.821040f,
    0.833655f, 0.845456f, 0.856485f, 0.866784f, 0.876393f, 0.885352f, 0.893698f, 0.901468f, 0.908698f, 0.915420f,
    0.921669f, 0.927473f, 0.932862f, 0.937863f, 0.942503f, 0.946806f, 0.950795f, 0.954492f, 0.957917f, 0.961090f,
    0.964028f, 0.966747f, 0.969265f, 0.971594f, 0.973749f, 0.975743f, 0.977587f, 0.979293f, 0.980869f, 0.982327f,
    0.983675f, 0.984921f, 0.986072f, 0.987136f, 0.988119f, 0.989027f, 0.989867f, 0.990642f, 0.991359f, 0.992020f,
    0.992631f, 0.993196f, 0.993718f, 0.994199f, 0.994644f, 0.995055f, 0.995434f, 0.995784f, 0.996108f, 0.996407f,
    0.996682f, 0.996937f, 0.997172f, 0.997389f, 0.997590f, 0.997775f, 0.997946f, 0.998104f, 0.998249f, 0.998384f,
    0.998508f, 0.998623f, 0.998728f, 0.998826f, 0.998916f, 0.999000f, 0.999076f, 0.999147f, 0.999213f, 0.999273f,
    0.999329f, 0.999381f, 0.999428f, 0.999472f, 0.999513f, 0.999550f, 0.999585f, 0.999617f, 0.999646f, 0.999673f,
    0.999699f, 0.999722f, 0.999743f, 0.999763f, 0.999781f, 0.999798f, 0.999813f, 0.999828f, 0.999841f, 0.999853f,
    0.999865f, 0.999875f, 0.999885f, 0.999893f, 0.999902f, 0.999909f, 0.999916f, 0.999923f, 0.999929f, 0.999934f,
    0.999939f, 0.999944f, 0.999948f, 0.999952f, 0.999956f, 0.999959f, 0.999962f, 0.999965f, 0.999968f, 0.999970f,
    0.999973f, 0.999975f, 0.999977f, 0.999978f, 0.999980f, 0.999982f, 0.999983f, 0.999984f, 0.999986f, 0.999987f,
    0.999988f, 0.999989f, 0.999990f, 0.999990f, 0.999991f, 0.999992f, 0.999992f, 0.999993f, 0.999994f, 0.999994f,
    0.999994f, 0.999995f, 0.999995f, 0.999996f, 0.999996f, 0.999996f, 0.999997f, 0.999997f, 0.999997f, 0.999997f,
    0.999997f, 0.999998f, 0.999998f, 0.999998f, 0.999998f, 0.999998f, 0.999998f, 0.999999f, 0.999999f, 0.999999f,
    0.999999f, 0.999999f, 0.999999f, 0.999999f, 0.999999f, 0.999999f, 0.999999f, 0.999999f, 0.999999f, 0.999999f,
    1.000000f, 1.000000f, 1.000000f, 1.000000f, 1.000000f, 1.000000f, 1.000000f, 1.000000f, 1.000000f, 1.000000f,
    1.000000f
)
