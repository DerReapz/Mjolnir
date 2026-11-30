@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package app.mjolnir.desktop.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import app.mjolnir.client.FakeRelayApi
import app.mjolnir.client.Messages
import app.mjolnir.client.RelayMode
import app.mjolnir.client.voice.IncomingCall
import app.mjolnir.client.voice.OutgoingCall
import app.mjolnir.desktop.AppController
import app.mjolnir.desktop.offlineUpdater
import app.mjolnir.desktop.voice.DesktopAudioFactory
import app.mjolnir.protocol.Account
import app.mjolnir.protocol.CallEndReason
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.RelayEvent
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir

class CallUiTest {
    @TempDir lateinit var dir: File

    private val ann = Peer("ann", "Ann", DeviceKind.PC)

    @Test fun ringingCardAcceptDecline() = runComposeUiTest {
        var calls by mutableStateOf(listOf(IncomingCall("dm-1", "room-1", ann)))
        val accepted = mutableListOf<String>(); val declined = mutableListOf<String>()
        setContent {
            MjolnirTheme {
                for (call in calls) RingingCard(call, name = "Ann", onAccept = { accepted += call.chatId; calls = emptyList() }, onDecline = { declined += call.chatId })
            }
        }
        onNodeWithText("Ann is calling").assertExists()
        onNodeWithText(Messages.DECLINE).performClick()
        assertEquals(listOf("dm-1"), declined)
        onNodeWithText(Messages.ACCEPT).performClick()
        assertEquals(listOf("dm-1"), accepted)
        onNodeWithText("Ann is calling").assertDoesNotExist()
    }

    @Test fun outgoingCallShowsCallingWithHangUp() = runComposeUiTest {
        var hungUp = 0
        setContent { MjolnirTheme { OutgoingCallStrip(OutgoingCall("dm-1", "room-1", "Bo"), onHangUp = { hungUp++ }) } }
        onNodeWithText("Calling Bo…").assertExists()
        onNodeWithText(Messages.HANG_UP).performClick()
        assertEquals(1, hungUp)
    }

    @Test fun ringNotifiesAndGoesWhenAnsweredOrEnded() = runTest {
        val sam = Account("acct-1", "sam", "Sam")
        val api = FakeRelayApi().apply { relayMode = RelayMode.FRIENDS; account = sam; me = Peer("acct-1", "Sam", DeviceKind.PC) }
        File(dir, "config.json").writeText(
            """{"relayUrl":"https://a.example","deviceId":"dev-9","token":"tok","deviceName":"PC","session":{"mode":"FRIENDS","account":{"id":"acct-1","username":"sam","displayName":"Sam"}}}""",
        )
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val c = AppController(dir, scope, newUpdater = { offlineUpdater(dir, it) }, newVoiceAudio = { s, f -> DesktopAudioFactory(s, f) }) { _, _ -> api }
        val notes = mutableListOf<String>()
        val collecting = scope.launch { c.notifications.collect { notes += it } }
        advanceUntilIdle()

        // (runCurrent, not advanceUntilIdle: a card also goes by itself 35 s after it began.)
        // A ring: the window's card and a tray notification.
        c.onCallEvent(RelayEvent.CallRinging("dm-1", "room-1", ann)); runCurrent()
        assertEquals(listOf("dm-1"), c.calls.ringing.value.map { it.chatId })
        assertEquals(listOf("Ann is calling"), notes)
        // Answered on the phone: the card goes.
        c.onCallEvent(RelayEvent.CallAnswered("dm-1")); runCurrent()
        assertTrue(c.calls.ringing.value.isEmpty())
        // Another ring, declined here: the relay is told and the card goes.
        c.onCallEvent(RelayEvent.CallRinging("dm-1", "room-2", ann)); runCurrent()
        c.declineCall(c.calls.ringing.value.single()); runCurrent()
        assertTrue(c.calls.ringing.value.isEmpty())
        assertEquals(listOf("decline" to "dm-1"), api.callActions)
        // A ring that ends (missed) goes too.
        c.onCallEvent(RelayEvent.CallRinging("dm-1", "room-3", ann)); runCurrent()
        c.onCallEvent(RelayEvent.CallEnded("dm-1", CallEndReason.MISSED)); runCurrent()
        assertTrue(c.calls.ringing.value.isEmpty())
        collecting.cancel()
        scope.cancel()
    }

    @Test fun groupCallNotifiesAndReconnectClearsCallState() = runTest {
        val sam = Account("acct-1", "sam", "Sam")
        val api = FakeRelayApi().apply { relayMode = RelayMode.FRIENDS; account = sam; me = Peer("acct-1", "Sam", DeviceKind.PC) }
        File(dir, "config.json").writeText(
            """{"relayUrl":"https://a.example","deviceId":"dev-9","token":"tok","deviceName":"PC","session":{"mode":"FRIENDS","account":{"id":"acct-1","username":"sam","displayName":"Sam"}}}""",
        )
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val c = AppController(dir, scope, newUpdater = { offlineUpdater(dir, it) }, newVoiceAudio = { s, f -> DesktopAudioFactory(s, f) }) { _, _ -> api }
        val notes = mutableListOf<String>()
        val collecting = scope.launch { c.notifications.collect { notes += it } }
        advanceUntilIdle()
        val group = api.chatState.addGroupDm(listOf(ann), "Climbing")
        c.chats.refresh(); runCurrent()

        // Ann starts a call in a group DM: a tray notification, no ringing card.
        c.onCallEvent(RelayEvent.CallInProgress(group, "room-1", emptyList(), startedBy = "ann")); runCurrent()
        assertEquals(listOf(Messages.groupCallNotification("Climbing")), notes)
        assertTrue(c.calls.ringing.value.isEmpty())
        // Someone joining is the same call: no second notification.
        c.onCallEvent(RelayEvent.CallInProgress(group, "room-1", listOf(ann), startedBy = "ann")); runCurrent()
        assertEquals(1, notes.size)

        // The relay restarted: the reconnect (the event loop's Connected reaches the calls) replays nothing, so the
        // "Call in progress · Join" goes.
        c.start(); runCurrent()
        api.events.emit(RelayEvent.Connected); runCurrent()
        testScheduler.advanceTimeBy(5_000); runCurrent()
        assertTrue(c.calls.groupCalls.value.isEmpty())
        collecting.cancel()
        scope.cancel()
    }
}
