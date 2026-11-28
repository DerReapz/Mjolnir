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

    @Test fun aNamedDeviceThatFailsToOpenFallsBackToTheDefaultAndReportsTheName() {
        // a line that is listed but busy: opening it throws
        class FakeLine(val failOpen: Boolean) { fun open(): FakeLine { if (failOpen) throw javax.sound.sampled.LineUnavailableException("busy"); return this } }
        val reported = mutableListOf<String>()
        val line = openLine("USB Mic", { FakeLine(true).open() }, { FakeLine(false).open() }, { reported += it })
        assertEquals(false, line.failOpen)
        assertEquals(listOf("USB Mic"), reported)
    }

    private fun info(name: String) = object : javax.sound.sampled.Mixer.Info(name, "", "", "") {}

    @Test fun oneMixerThatThrowsDoesNotEmptyTheList() {
        val infos = listOf(info("Mic A"), info("Broken"), info("Primary Sound Capture Driver"), info("Mic B"), info("Mic A"))
        val names = deviceNames(infos) { if (it.name == "Broken") error("driver fault") else true }
        assertEquals(listOf("Mic A", "Mic B"), names)
    }
}
