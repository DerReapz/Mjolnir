package app.mjolnir.android.ui

import app.mjolnir.android.MainDispatcherRule
import app.mjolnir.android.data.PhoneConfig
import app.mjolnir.android.voice.VoiceSettingsStore
import app.mjolnir.client.JsonFileStore
import app.mjolnir.client.Messages
import app.mjolnir.client.voice.AudioInput
import app.mjolnir.client.voice.AudioOutput
import app.mjolnir.client.voice.ClarityStatus
import app.mjolnir.client.voice.VoiceAudioFactory
import app.mjolnir.client.voice.clarity.MicCheck
import app.mjolnir.client.voice.clarity.VoiceClaritySettings
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.serializer
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A microphone of constant tone, one 20 ms frame per read; [platformEcho] says whether the phone cancels echo itself. */
private class ToneAudio(private val platformEcho: Boolean = false) : VoiceAudioFactory {
    override fun hasPlatformEchoCanceller() = platformEcho
    override fun input(): AudioInput = object : AudioInput {
        @Volatile var stopped = false
        override fun start() {}
        override fun read(into: ShortArray): Int {
            if (stopped) return -1
            Thread.sleep(5)
            for (i in into.indices) into[i] = if (i % 2 == 0) 8000 else -8000
            return into.size
        }
        override fun stop() { stopped = true }
    }
    override fun output(): AudioOutput = object : AudioOutput {
        override fun start() {}
        override fun write(pcm: ShortArray) {}
        override fun stop() {}
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceSettingsViewModelTest {
    @get:Rule val main = MainDispatcherRule(UnconfinedTestDispatcher())
    @get:Rule val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val applied = mutableListOf<VoiceClaritySettings>()
    private val status = MutableStateFlow<ClarityStatus?>(null)
    private val inCall = MutableStateFlow(false)
    private var micPermission = true
    private lateinit var file: JsonFileStore<PhoneConfig>
    private lateinit var settings: VoiceSettingsStore

    @After fun tearDown() { scope.cancel() }

    private fun newVm(audio: VoiceAudioFactory = ToneAudio()): VoiceSettingsViewModel {
        file = JsonFileStore(File(tmp.root, "config.json"), serializer<PhoneConfig>()) { PhoneConfig("https://relay.example", deviceName = "Pixel") }
        settings = VoiceSettingsStore(file, scope, Dispatchers.Unconfined, persistDelayMs = 0, onApply = { applied += it })
        settings.start()
        val check = MicCheck(audio, { settings.settings.value }, scope, durationMs = 60_000, audioDispatcher = Dispatchers.IO)
        return VoiceSettingsViewModel(settings, status, inCall, audio, check, hasMicPermission = { micPermission })
    }

    private fun waitFor(what: String, cond: () -> Boolean) = runBlocking {
        withTimeout(10_000) { while (!cond()) kotlinx.coroutines.delay(10) }
    }

    @Test fun noiseAutoAndSliderPersistAndReachTheCall() {
        val vm = newVm()
        assertTrue(vm.ui.value.settings.noiseAuto)
        vm.setNoiseStrength(80)
        assertEquals(VoiceClaritySettings(noiseAuto = false, noiseStrength = 80), applied.last())
        waitFor("saved") { file.read().voice.noiseStrength == 80 }
        assertFalse(file.read().voice.noiseAuto)
        vm.setNoiseAuto(true)
        assertTrue(applied.last().noiseAuto)
        assertEquals(80, applied.last().noiseStrength) // the slider keeps its place while Auto is on
        waitFor("saved") { file.read().voice.noiseAuto }
    }

    @Test fun echoAutoAndAmountPersistAndReachTheCall() {
        val vm = newVm()
        vm.setEchoAmount(20)
        assertEquals(VoiceClaritySettings(echoAuto = false, echoAmountDb = 20), applied.last())
        vm.setEchoAuto(true)
        assertTrue(applied.last().echoAuto)
        waitFor("saved") { file.read().voice.echoAuto && file.read().voice.echoAmountDb == 20 }
    }

    @Test fun savedSettingsAreLoadedAndStayAheadOfALateWrite() {
        val vm = newVm()
        waitFor("started") { true }
        vm.setNoiseStrength(30)
        // Another writer touching the config in between must not bring the old voice settings back.
        file.update { it.copy(deviceName = "Renamed") }
        settings.flush()
        waitFor("saved") { file.read().voice.noiseStrength == 30 }
        assertEquals("Renamed", file.read().deviceName)
    }

    @Test fun theEchoSectionIsHiddenWhenThePhoneCancelsEchoItself() {
        assertFalse(newVm(ToneAudio(platformEcho = true)).ui.value.showEcho)
    }

    @Test fun theEchoSectionIsShownWithAutoWhenItDoesNot() {
        val ui = newVm(ToneAudio(platformEcho = false)).ui.value
        assertTrue(ui.showEcho)
        assertTrue(ui.settings.echoAuto)
        assertEquals(Messages.AUTO, ui.echoLabel)
    }

    @Test fun autoShowsWhatItChoseDuringACall() {
        val vm = newVm()
        status.value = ClarityStatus(noiseStrength = 45, noisePaused = false, echoAmountDb = 9, inputLevelDb = -30f, outputLevelDb = -35f)
        assertEquals(Messages.autoPercent(45), vm.ui.value.noiseLabel)
        assertEquals(Messages.autoDb(9), vm.ui.value.echoLabel)
        vm.setNoiseStrength(70)
        assertEquals("70%", vm.ui.value.noiseLabel)
    }

    @Test fun aPausedStatusShowsPausedForThisCall() {
        val vm = newVm()
        assertNull(vm.ui.value.noisePausedText)
        status.value = ClarityStatus(noiseStrength = 0, noisePaused = true, echoAmountDb = null, inputLevelDb = -30f, outputLevelDb = -30f)
        assertEquals(Messages.PAUSED_FOR_THIS_CALL, vm.ui.value.noisePausedText)
    }

    @Test fun theMicCheckExposesTheTwoLevelsAndStops() {
        val vm = newVm()
        assertNull(vm.ui.value.micLevels)
        vm.testMicrophone()
        waitFor("levels") { vm.ui.value.micLevels != null }
        val (mine, others) = vm.ui.value.micLevels!!
        assertTrue(mine > -100f && others > -100f)
        vm.stopMicrophoneCheck()
        waitFor("stopped") { vm.ui.value.micLevels == null }
    }

    @Test fun theMicCheckIsRefusedInACallAndStopsWhenOneStarts() {
        val vm = newVm()
        inCall.value = true
        vm.testMicrophone()
        Thread.sleep(200)
        assertNull(vm.ui.value.micLevels)
        assertFalse(vm.ui.value.canTestMicrophone)
        inCall.value = false
        vm.testMicrophone()
        waitFor("levels") { vm.ui.value.micLevels != null }
        inCall.value = true
        waitFor("stopped") { vm.ui.value.micLevels == null }
    }

    @Test fun withoutTheMicrophonePermissionTheCheckAsksForIt() = runBlocking {
        micPermission = false
        val vm = newVm()
        vm.testMicrophone()
        withTimeout(5_000) { vm.permissionRequests.first() }
        assertNull(vm.ui.value.micLevels)
        micPermission = true
        vm.onMicPermission(true)
        waitFor("levels") { vm.ui.value.micLevels != null }
        vm.stopMicrophoneCheck()
    }
}
