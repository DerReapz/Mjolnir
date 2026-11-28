package app.mjolnir.client.voice.clarity

import kotlin.math.log10
import kotlin.math.sqrt

/**
 * The capture-side clarity chain: echo reduction (if [echoEnabled]), then noise removal, in place on each frame.
 * The echo stage gets the previous frame's voice probability, since this frame's isn't known until after it.
 *
 * [echo] must read [far], which the playout loop feeds. [inputLevelDb] and [outputLevelDb] are the last frame's RMS
 * before and after, in dBFS (−100 for silence), for the microphone check's meters.
 */
class ClarityChain(
    val far: FarEndReference,
    val echo: EchoReducer,
    val noise: NoiseRemover,
    val echoEnabled: Boolean,
) {
    init {
        require(echo.far === far) { "the echo reducer must read this chain's far-end reference" }
    }

    @Volatile var inputLevelDb = SILENT_DB
        private set

    @Volatile var outputLevelDb = SILENT_DB
        private set

    private var lastProb: Float? = null

    /** Cleans [frame]`[0 until count]` captured at [nowMs]; returns the voice probability, or null if the model didn't run. */
    fun process(frame: ShortArray, count: Int, nowMs: Long, settings: VoiceClaritySettings): Float? {
        inputLevelDb = rmsDbfs(frame, 0, count)
        if (echoEnabled) echo.process(frame, count, nowMs, settings, lastProb)
        val prob = noise.process(frame, count, settings)
        lastProb = prob
        outputLevelDb = rmsDbfs(frame, 0, count)
        return prob
    }

    /** Starts a new call on the speaker named [speakerKey]. */
    fun onCallStart(speakerKey: String) {
        lastProb = null
        echo.onCallStart(speakerKey)
        noise.onCallStart()
    }

    private companion object {
        const val SILENT_DB = -100f
    }
}

/** The RMS of `pcm[from until to]` in dBFS, at least −100. */
internal fun rmsDbfs(pcm: ShortArray, from: Int, to: Int): Float {
    if (to <= from) return -100f
    var e = 0.0
    for (i in from until to) e += pcm[i].toDouble() * pcm[i]
    val rms = sqrt(e / (to - from))
    return if (rms <= 0) -100f else (20 * log10(rms / 32768)).toFloat().coerceAtLeast(-100f)
}
