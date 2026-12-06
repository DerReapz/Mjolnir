package app.mjolnir.android.chat

import app.mjolnir.android.data.PhoneConfig
import app.mjolnir.client.ChatMediaCache
import app.mjolnir.client.JsonFileStore
import java.io.File
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.serializer
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Item 2: Settings → Keep recent clips is saved in the phone's config and applied to the media cache. */
class ClipCacheSettingTest {
    @get:Rule val tmp = TemporaryFolder()

    private val gb = 1L shl 30
    private fun config() = JsonFileStore(File(tmp.root, "config.json"), serializer<PhoneConfig>()) { PhoneConfig(relayUrl = "https://r.example", deviceName = "Pixel") }

    @Test fun defaultIs1Gb() = runTest {
        val cache = ChatMediaCache(tmp.newFolder("media"))
        val setting = ClipCacheSetting(config(), cache)
        setting.apply()
        assertEquals(gb, setting.bytes.value)
        assertEquals(gb, cache.capBytes)
    }

    @Test fun savedChoiceAppliedAtStartAndOnChange() = runTest {
        val store = config()
        store.update { it.copy(clipCacheBytes = 2 * gb) }
        val cache = ChatMediaCache(tmp.newFolder("media"))
        val setting = ClipCacheSetting(store, cache)
        setting.apply() // at start-up
        assertEquals(2 * gb, cache.capBytes)
        setting.set(512L shl 20) // a pick in Settings
        assertEquals(512L shl 20, cache.capBytes)
        assertEquals(512L shl 20, setting.bytes.value)
        assertEquals(512L shl 20, store.read().clipCacheBytes)
        // Another start reads it back.
        val again = ChatMediaCache(tmp.newFolder("media2"))
        ClipCacheSetting(config(), again).apply()
        assertEquals(512L shl 20, again.capBytes)
    }

    @Test fun clearClipsKeepsWhatIsPlayingOrShown() = runTest {
        val api = app.mjolnir.client.FakeRelayApi()
        api.blobs["playing"] = ByteArray(10); api.blobs["old"] = ByteArray(10)
        val cache = ChatMediaCache(tmp.newFolder("media"))
        fun att(id: String) = app.mjolnir.protocol.Attachment(id, app.mjolnir.protocol.AttachmentKind.VIDEO, "$id.mp4", 10, "video/mp4")
        cache.get(att("playing"), api); cache.get(att("old"), api)
        cache.pin("playing")
        ClipCacheSetting(config(), cache).clear()
        assertEquals(true, cache.isCached("playing"))
        assertEquals(false, cache.isCached("old"))
        assertEquals(10L, cache.totalBytes())
    }
}
