package app.mjolnir.desktop.voice

import kotlin.test.Test
import kotlin.test.assertEquals

class DesktopAudioTest {
    @Test fun aMissingNamedDeviceFallsBackToTheDefaultAndReportsTheNameOnce() {
        val reported = mutableListOf<String>()
        val line = openLine("USB Mic", { null }, { "default line" }, { reported += it })
        assertEquals("default line", line)
        assertEquals(listOf("USB Mic"), reported)
    }

    @Test fun aPresentNamedDeviceIsUsedAndNothingIsReported() {
        val reported = mutableListOf<String>()
        val line = openLine("USB Mic", { "line of $it" }, { "default line" }, { reported += it })
        assertEquals("line of USB Mic", line)
        assertEquals(emptyList(), reported)
    }

    @Test fun nullMeansTheDefault() {
        val reported = mutableListOf<String>()
        var looked = false
        val line = openLine(null, { looked = true; "x" }, { "default line" }, { reported += it })
        assertEquals("default line", line)
        assertEquals(false, looked)
        assertEquals(emptyList(), reported)
    }

    @Test fun theSpeakerKeyIsTheConfiguredNameOrDefault() {
        var speaker: String? = null
        val factory = DesktopAudioFactory({ app.mjolnir.client.voice.clarity.VoiceClaritySettings(speaker = speaker) })
        assertEquals("default", factory.deviceKey())
        speaker = "Speakers (Realtek)"
        assertEquals("Speakers (Realtek)", factory.deviceKey())
    }
}
