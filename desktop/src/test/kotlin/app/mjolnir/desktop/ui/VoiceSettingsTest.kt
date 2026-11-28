@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package app.mjolnir.desktop.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import app.mjolnir.client.Messages
import app.mjolnir.client.voice.ClarityStatus
import app.mjolnir.client.voice.clarity.VoiceClaritySettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VoiceSettingsTest {
    private fun status(noise: Int = 60, paused: Boolean = false, echo: Int? = 12) = ClarityStatus(noise, paused, echo, -30f, -40f)

    private fun androidx.compose.ui.test.ComposeUiTest.card(
        settings: VoiceClaritySettings = VoiceClaritySettings(),
        status: ClarityStatus? = null,
        mics: List<String> = listOf("USB Mic", "Headset"),
        speakers: List<String> = listOf("Speakers"),
        micCheck: Pair<Float, Float>? = null,
        onChange: (VoiceClaritySettings) -> Unit = {},
        onTestMic: () -> Unit = {},
    ) = setContent { MjolnirTheme { VoiceSettingsCard(settings, status, mics, speakers, micCheck, onChange, onTestMic) } }

    @Test fun noiseRemovalShowsAutoWithTheStatusPercent() = runComposeUiTest {
        card(status = status(noise = 60))
        onNodeWithText(Messages.NOISE_REMOVAL).assertExists()
        onNodeWithText(Messages.autoPercent(60)).assertExists()
        onNodeWithText(Messages.autoDb(12)).assertExists()
    }

    @Test fun turningAutoOffEnablesTheStrengthSlider() = runComposeUiTest {
        val changes = mutableListOf<VoiceClaritySettings>()
        var s by mutableStateOf(VoiceClaritySettings())
        setContent { MjolnirTheme { VoiceSettingsCard(s, null, emptyList(), emptyList(), null, { changes += it; s = it }, {}) } }
        onNodeWithTag("noise-strength").assertIsNotEnabled()
        onNodeWithTag("noise-auto").performClick()
        assertEquals(false, changes.last().noiseAuto)
        onNodeWithTag("noise-strength").assertIsEnabled()
        onNodeWithTag("noise-strength").performSemanticsAction(SemanticsActions.SetProgress) { it(40f) }
        assertEquals(VoiceClaritySettings(noiseAuto = false, noiseStrength = 40), changes.last())
        onNodeWithText("40%").assertExists()
    }

    @Test fun echoReductionIsTheSameInDecibels() = runComposeUiTest {
        val changes = mutableListOf<VoiceClaritySettings>()
        var s by mutableStateOf(VoiceClaritySettings())
        setContent { MjolnirTheme { VoiceSettingsCard(s, null, emptyList(), emptyList(), null, { changes += it; s = it }, {}) } }
        onNodeWithTag("echo-strength").assertIsNotEnabled()
        onNodeWithTag("echo-auto").performClick()
        onNodeWithTag("echo-strength").assertIsEnabled()
        onNodeWithTag("echo-strength").performSemanticsAction(SemanticsActions.SetProgress) { it(20f) }
        assertEquals(VoiceClaritySettings(echoAuto = false, echoAmountDb = 20), changes.last())
        onNodeWithText("20 dB").assertExists()
    }

    @Test fun microphoneListsWindowsDefaultFirstThenTheDevices() = runComposeUiTest {
        val changes = mutableListOf<VoiceClaritySettings>()
        card(onChange = { changes += it })
        onNodeWithTag("microphone").performClick()
        onNodeWithTag("microphone-option-default").assertExists()
        onNodeWithText("USB Mic").assertExists()
        onNodeWithText("Headset").assertExists()
        val tops = listOf("default", "USB Mic", "Headset").map { onNodeWithTag("microphone-option-$it").fetchSemanticsNode().boundsInRoot.top }
        assertEquals(tops.sorted(), tops, "Windows default, then the devices in the given order")
        onNodeWithText("Headset").performClick()
        assertEquals(VoiceClaritySettings(microphone = "Headset"), changes.single())
    }

    @Test fun pickingWindowsDefaultClearsTheDevice() = runComposeUiTest {
        val changes = mutableListOf<VoiceClaritySettings>()
        card(settings = VoiceClaritySettings(speaker = "Speakers"), onChange = { changes += it })
        onNodeWithTag("speaker").performClick()
        onNodeWithTag("speaker-option-default").performClick()
        assertEquals(VoiceClaritySettings(speaker = null), changes.single())
    }

    @Test fun theNvidiaHintIsExact() = runComposeUiTest {
        card()
        onNodeWithText("Using NVIDIA Broadcast or Krisp? Pick it here, and you can turn Mjolnir's noise removal off.").assertExists()
    }

    @Test fun testMicrophoneCallsBackAndTheMetersFollowTheCheck() = runComposeUiTest {
        var tests = 0
        var levels by mutableStateOf<Pair<Float, Float>?>(null)
        setContent { MjolnirTheme { VoiceSettingsCard(VoiceClaritySettings(), null, emptyList(), emptyList(), levels, {}, { tests++ }) } }
        onAllNodesWithText(Messages.YOUR_MICROPHONE).assertCountEquals(0)
        onNodeWithText(Messages.TEST_MICROPHONE).performClick()
        assertEquals(1, tests)
        levels = -30f to -45f
        onNodeWithText(Messages.YOUR_MICROPHONE).assertExists()
        onNodeWithText(Messages.WHAT_OTHERS_HEAR).assertExists()
        val mic = onNodeWithTag("meter-mic").fetchSemanticsNode().size.width
        assertTrue(mic > 0)
        assertEquals(0.5f, meterFraction(-30f))
        assertEquals(0f, meterFraction(-100f))
        assertEquals(1f, meterFraction(5f))
    }

    @Test fun aPausedStatusSaysSo() = runComposeUiTest {
        card(status = status(paused = true))
        onNodeWithText(Messages.PAUSED_FOR_THIS_CALL).assertExists()
    }
}
