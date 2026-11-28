package app.mjolnir.android.voice

import android.media.AudioDeviceInfo
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class AudioRoutingTest {
    private val speaker = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
    private val earpiece = AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
    private val wired = AudioDeviceInfo.TYPE_WIRED_HEADSET
    private val headphones = AudioDeviceInfo.TYPE_WIRED_HEADPHONES
    private val usb = AudioDeviceInfo.TYPE_USB_HEADSET
    private val sco = AudioDeviceInfo.TYPE_BLUETOOTH_SCO
    private val ble = 26 // TYPE_BLE_HEADSET

    @Test fun headsetsWinInOrderThenTheLoudspeaker() {
        assertEquals(ble, chooseCommunicationType(listOf(speaker, earpiece, wired, usb, sco, ble)))
        assertEquals(sco, chooseCommunicationType(listOf(speaker, earpiece, wired, usb, sco)))
        assertEquals(usb, chooseCommunicationType(listOf(speaker, wired, usb)))
        assertEquals(wired, chooseCommunicationType(listOf(earpiece, speaker, wired)))
        assertEquals(headphones, chooseCommunicationType(listOf(speaker, headphones)))
        // No headset: the loudspeaker, never the earpiece.
        assertEquals(speaker, chooseCommunicationType(listOf(earpiece, speaker)))
        assertNull(chooseCommunicationType(listOf(earpiece)), "nothing better than the default route")
    }

    @Test fun belowAndroid12TheLoudspeakerIsOnOnlyWithoutAHeadset() {
        assertTrue(speakerphoneFor(listOf(speaker, earpiece)))
        assertFalse(speakerphoneFor(listOf(speaker, wired)))
        assertFalse(speakerphoneFor(listOf(speaker, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)))
        assertFalse(speakerphoneFor(listOf(speaker, sco)))
        assertFalse(speakerphoneFor(listOf(speaker, usb)))
    }
}
