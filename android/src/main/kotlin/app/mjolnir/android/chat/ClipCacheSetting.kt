package app.mjolnir.android.chat

import app.mjolnir.android.data.PhoneConfig
import app.mjolnir.client.ChatMediaCache
import app.mjolnir.client.JsonFileStore
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Settings → *Keep recent clips*: the chat media cache's cap, kept in the phone's [config] and applied to [cache] at
 * start-up ([apply]) and on each change ([set]). Blocking file work: call off the main thread.
 */
class ClipCacheSetting(private val config: JsonFileStore<PhoneConfig>, private val cache: ChatMediaCache) {
    private val _bytes = MutableStateFlow(cache.capBytes)
    /** The cap in force. */
    val bytes: StateFlow<Long> = _bytes.asStateFlow()

    /** Reads the saved choice and applies it (an unreadable config keeps the default). */
    fun apply() {
        val saved = try { config.read().clipCacheBytes } catch (_: IOException) { return }
        cache.setCapBytes(saved)
        _bytes.value = saved
    }

    /** A pick in Settings: applied at once (lowering it evicts the oldest clips), then saved. */
    fun set(bytes: Long) {
        cache.setCapBytes(bytes)
        _bytes.value = bytes
        try { config.update { it.copy(clipCacheBytes = bytes) } } catch (_: IOException) { }
    }

    /** What the cache holds now ("Using 300 MB"). */
    fun usedBytes(): Long = cache.totalBytes()

    /** *Clear clips*: empties the cache except what is playing or on screen (sign-out wipes that too). */
    fun clear() = cache.clearUnused()
}
