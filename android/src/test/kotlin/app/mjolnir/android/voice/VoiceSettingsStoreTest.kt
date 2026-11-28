package app.mjolnir.android.voice

import app.mjolnir.android.data.PhoneConfig
import app.mjolnir.client.JsonFileStore
import app.mjolnir.client.voice.clarity.VoiceClaritySettings
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.serializer
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceSettingsStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun file() = JsonFileStore(File(tmp.root, "config.json"), serializer<PhoneConfig>()) { PhoneConfig("https://relay.example", deviceName = "Pixel") }

    private fun TestScope.store(f: JsonFileStore<PhoneConfig>, applied: MutableList<VoiceClaritySettings> = mutableListOf()) =
        VoiceSettingsStore(f, backgroundScope, StandardTestDispatcher(testScheduler), persistDelayMs = 300, onApply = { applied += it })

    @Test fun savedSettingsAreLoadedAndAppliedToTheCall() = runTest {
        val f = file()
        f.update { it.copy(voice = VoiceClaritySettings(noiseAuto = false, noiseStrength = 90), echoLeaks = mapOf("3:Pixel" to -20f)) }
        val applied = mutableListOf<VoiceClaritySettings>()
        val s = store(f, applied)
        s.start(); runCurrent()
        assertEquals(90, s.settings.value.noiseStrength)
        assertEquals(listOf(s.settings.value), applied)
        assertEquals(-20f, s.leakDb("3:Pixel"))
    }

    @Test fun aChangeIsSavedOnlyOnceItStopsChanging() = runTest {
        val f = file()
        val s = store(f); s.start(); runCurrent()
        for (n in 10..50 step 10) { s.update { it.copy(noiseAuto = false, noiseStrength = n) }; advanceTimeBy(100) }
        assertEquals(60, f.read().voice.noiseStrength) // nothing written yet: still the default
        advanceTimeBy(400); runCurrent()
        assertEquals(50, f.read().voice.noiseStrength)
    }

    @Test fun aChangeBeforeTheFileIsReadSurvivesTheLateLoad() = runTest {
        val f = file()
        f.update { it.copy(voice = VoiceClaritySettings(noiseStrength = 90)) }
        val s = store(f)
        s.start() // the read is queued, not run
        s.update { it.copy(noiseAuto = false, noiseStrength = 20) }
        runCurrent(); advanceTimeBy(1000); runCurrent()
        assertEquals(20, s.settings.value.noiseStrength)
        assertEquals(20, f.read().voice.noiseStrength)
    }

    @Test fun aWriteBeforeTheFileIsReadLeavesTheSavedVoiceSettingsAlone() = runTest {
        val f = file()
        f.update { it.copy(voice = VoiceClaritySettings(noiseStrength = 90)) }
        val s = store(f)
        s.rememberLeak("3:Pixel", -25f) // before start: the memory holds defaults, not the user's settings
        advanceTimeBy(1000); runCurrent()
        assertEquals(90, f.read().voice.noiseStrength)
        assertEquals(-25f, f.read().echoLeaks["3:Pixel"])
    }

    @Test fun otherConfigWritesKeepTheirFieldsAndFlushWritesTheMemory() = runTest {
        val f = file()
        val s = store(f); s.start(); runCurrent()
        s.update { it.copy(echoAuto = false, echoAmountDb = 25) }
        f.update { it.copy(deviceName = "Renamed") } // a write from elsewhere, before ours
        s.flush(); runCurrent()
        val saved = f.read()
        assertEquals("Renamed", saved.deviceName)
        assertEquals(25, saved.voice.echoAmountDb)
    }

    @Test fun leaksAreServedFromMemoryAndSaved() = runTest {
        val f = file()
        val s = store(f); s.start(); runCurrent()
        assertNull(s.echoMemory.leakDb("3:Pixel"))
        s.echoMemory.remember("3:Pixel", -30f)
        assertEquals(-30f, s.echoMemory.leakDb("3:Pixel")) // before anything is written
        advanceTimeBy(400); runCurrent()
        assertEquals(-30f, f.read().echoLeaks["3:Pixel"])
    }
}
