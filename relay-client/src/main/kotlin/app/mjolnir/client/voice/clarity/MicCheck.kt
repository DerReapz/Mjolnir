package app.mjolnir.client.voice.clarity

import app.mjolnir.client.voice.AudioInput
import app.mjolnir.client.voice.OpusCodec
import app.mjolnir.client.voice.VoiceAudioFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The microphone check in settings: for [durationMs] of audio it captures the microphone from [audio] and runs it through a
 * clarity chain with [settings] (read every frame, so slider changes show at once), and publishes [levels]. There is
 * no network, and nothing is recorded or played back: each frame is measured and dropped. Echo reduction is off, as
 * nothing plays.
 *
 * The check opens its own microphone, so the apps offer it outside a call. [start] while running starts afresh;
 * [stop] ends it at once. Either may be called from any thread. A microphone that can't be opened just ends the check.
 */
class MicCheck(
    private val audio: VoiceAudioFactory,
    private val settings: () -> VoiceClaritySettings,
    private val scope: CoroutineScope,
    private val durationMs: Long = 10_000,
    /** Where the capture loop runs (it blocks on the microphone). */
    private val audioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val _levels = MutableStateFlow<Pair<Float, Float>?>(null)

    /** (your microphone, what others hear) in dBFS for the last 20 ms frame (−100 for silence); null when not running. */
    val levels: StateFlow<Pair<Float, Float>?> = _levels.asStateFlow()

    private val lock = Any()
    private var job: Job? = null
    private var input: AudioInput? = null

    /** Starts the check (again, if it is running). */
    fun start() {
        synchronized(lock) {
            stopLocked()
            val mic = try {
                audio.input()
            } catch (e: Exception) {
                return
            }
            input = mic
            job = launchCapture(mic)
        }
    }

    /** Ends the check now; [levels] goes back to null. */
    fun stop() = synchronized(lock) { stopLocked() }

    private fun stopLocked() {
        job?.cancel()
        input?.let { runCatching { it.stop() } } // unblocks a pending read
        job = null
        input = null
        _levels.value = null
    }

    /** Atomic: cancelled before it ran, it still runs (and returns at once), so the microphone is always stopped. */
    @OptIn(DelicateCoroutinesApi::class)
    private fun launchCapture(mic: AudioInput): Job = scope.launch(audioDispatcher, start = CoroutineStart.ATOMIC) { capture(mic) }

    private suspend fun capture(mic: AudioInput) {
        val far = FarEndReference()
        val chain = ClarityChain(far, EchoReducer(InMemoryEchoMemory(), far), NoiseRemover(), echoEnabled = false)
        val frame = ShortArray(OpusCodec.FRAME_SAMPLES)
        var started = false
        try {
            if (!current(mic)) return
            chain.onCallStart(KEY) // on this thread, before the first frame
            mic.start()
            started = true
            // Counted in frames of audio, which a real microphone delivers in real time.
            var left = durationMs / OpusCodec.FRAME_MS
            while (currentCoroutineContext().isActive && left-- > 0) {
                val n = mic.read(frame)
                if (n < 0 || !currentCoroutineContext().isActive) break
                if (n < frame.size) frame.fill(0, n.coerceAtLeast(0))
                chain.process(frame, frame.size, nowMs(), settings())
                val level = chain.inputLevelDb to chain.outputLevelDb
                synchronized(lock) { if (input === mic) _levels.value = level }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The microphone failed: the check just ends.
        } finally {
            if (started) runCatching { mic.stop() }
            synchronized(lock) {
                if (input === mic) {
                    input = null
                    job = null
                    _levels.value = null
                }
            }
        }
    }

    private fun current(mic: AudioInput) = synchronized(lock) { input === mic }

    private companion object {
        const val KEY = "mic-check"
    }
}
