package app.mjolnir.android.voice

import app.mjolnir.android.data.PhoneConfig
import app.mjolnir.client.JsonFileStore
import app.mjolnir.client.voice.clarity.EchoMemory
import app.mjolnir.client.voice.clarity.VoiceClaritySettings
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The phone's voice settings and learned echo leaks, held in memory and kept in [config] (the `voice` and `echoLeaks`
 * fields only).
 *
 * The memory is the truth while the app runs: [update] applies a change at once through [onApply] (the call too) and
 * saves it [persistDelayMs] after the last change (a slider drag is many changes); [flush] saves now. Every write
 * puts the in-memory values over whatever the file holds, and a read of the file never replaces a setting changed
 * meanwhile, so a pending change is never reverted by another write or a late load. Until the file has been read
 * (or a setting changed) a write leaves the file's `voice` alone. The file is read off the main thread by [start], so
 * the defaults apply for the first moments only.
 */
class VoiceSettingsStore(
    private val config: JsonFileStore<PhoneConfig>,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val persistDelayMs: Long = 300,
    /** Called with each new setting (and with the stored one once loaded); the container passes it to the controller. */
    private val onApply: (VoiceClaritySettings) -> Unit = {},
) {
    private val _settings = MutableStateFlow(VoiceClaritySettings())
    val settings: StateFlow<VoiceClaritySettings> = _settings.asStateFlow()

    private val leaks = ConcurrentHashMap<String, Float>()
    private val lock = Any()
    private val writeLock = Any()
    private var pending: Job? = null
    /** True once [_settings] is the user's or the file's, so a write may save it. */
    @Volatile private var known = false

    /** Reads the file (off the calling thread); call it once, after [onApply]'s target exists. */
    fun start() {
        scope.launch(io) { load() }
    }

    private fun load() {
        val stored = try { config.read() } catch (e: IOException) { return }
        stored.echoLeaks.forEach { (key, leak) -> leaks.putIfAbsent(key, leak) }
        val loaded = synchronized(lock) {
            if (known) return@synchronized null
            known = true
            stored.voice.clamped().also { _settings.value = it }
        }
        loaded?.let(onApply)
    }

    /** Applies [transform] to the settings now and saves them soon. */
    fun update(transform: (VoiceClaritySettings) -> VoiceClaritySettings) {
        val next = synchronized(lock) {
            val n = transform(_settings.value).clamped()
            if (known && n == _settings.value) return
            known = true
            _settings.value = n
            n
        }
        onApply(next)
        schedulePersist()
    }

    /** The leak learned for [key]; answered from memory (the capture thread asks). */
    fun leakDb(key: String): Float? = leaks[key]

    fun rememberLeak(key: String, leakDb: Float) {
        leaks[key] = leakDb
        schedulePersist()
    }

    private fun schedulePersist() = synchronized(lock) {
        pending?.cancel()
        pending = scope.launch(io) { delay(persistDelayMs); writeNow() }
    }

    /** Saves now, a pending write included. Safe from any thread. */
    fun flush() {
        synchronized(lock) { pending?.cancel(); pending = null }
        scope.launch(io) { writeNow() }
    }

    private fun writeNow() = synchronized(writeLock) {
        val voice = if (known) _settings.value else null
        val learned = leaks.toMap()
        try {
            config.update { it.copy(voice = voice ?: it.voice, echoLeaks = it.echoLeaks + learned) }
        } catch (e: IOException) {
            // Kept in memory; the next change tries again.
        }
    }

    /** The [EchoMemory] for the voice controller: reads from memory, writes go to the file off the audio thread. */
    val echoMemory: EchoMemory = object : EchoMemory {
        override fun leakDb(speakerKey: String): Float? = this@VoiceSettingsStore.leakDb(speakerKey)
        override fun remember(speakerKey: String, leakDb: Float) = rememberLeak(speakerKey, leakDb)
    }
}
