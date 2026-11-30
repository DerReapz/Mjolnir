package app.mjolnir.android.calls

import android.app.Notification
import androidx.lifecycle.SavedStateHandle
import app.mjolnir.android.CHANNEL_CHAT
import app.mjolnir.android.MainDispatcherRule
import app.mjolnir.android.chatNotificationSpec
import app.mjolnir.android.ui.ChatViewModel
import app.mjolnir.client.ChatController
import app.mjolnir.client.ChatStore
import app.mjolnir.client.FakeRelayApi
import app.mjolnir.client.IncomingMessage
import app.mjolnir.client.JsonFileStore
import app.mjolnir.client.Messages
import app.mjolnir.client.Nicknames
import app.mjolnir.client.voice.CallController
import app.mjolnir.protocol.CallEndReason
import app.mjolnir.protocol.CallOutcome
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.VoiceRoom
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class CallNotificationTest {
    @get:Rule val main = MainDispatcherRule()
    @get:Rule val tmp = TemporaryFolder()

    private val api = FakeRelayApi()
    private val ann = Peer("ann", "Ann", DeviceKind.PC)
    private val joined = mutableListOf<VoiceRoom>()

    /** What the phone's notification manager was asked to do. */
    private class RecordingAlerts : CallAlerts {
        val shown = mutableListOf<IncomingCallSpec>()
        val cancelled = mutableListOf<String>()
        val groupShown = mutableListOf<GroupCallSpec>()
        val groupCancelled = mutableListOf<String>()
        override fun show(spec: IncomingCallSpec) { shown += spec }
        override fun cancel(chatId: String) { cancelled += chatId }
        override fun showGroupCall(spec: GroupCallSpec) { groupShown += spec }
        override fun cancelGroupCall(chatId: String) { groupCancelled += chatId }
    }

    private fun TestScope.phoneCalls(alerts: CallAlerts, fullScreen: Boolean = true): PhoneCalls {
        val scope = CoroutineScope(main.dispatcher)
        val controller = CallController({ api }, scope, joinRoom = { joined += it }, leaveRoom = {}, selfId = { api.me.deviceId })
        return PhoneCalls(controller, scope, alerts, fullScreen = { fullScreen }, groupName = { if (it == "g-1") "Climbing" else null }).also { runCurrent() }
    }

    private fun ring(calls: PhoneCalls, chatId: String = "dm-1") =
        calls.controller.onEvent(RelayEvent.CallRinging(chatId, "call-$chatId", ann))

    @Test fun incomingCallShowsFullScreenNotification() = runTest {
        val alerts = RecordingAlerts()
        val calls = phoneCalls(alerts)
        ring(calls); runCurrent()
        val spec = alerts.shown.single()
        assertEquals("dm-1", spec.chatId)
        assertEquals(CHANNEL_CALLS, spec.channel)
        assertEquals(Notification.CATEGORY_CALL, spec.category)
        assertEquals("Ann is calling", spec.title)
        assertTrue(spec.fullScreen)
        assertEquals(listOf(Messages.ACCEPT to ACTION_CALL_ACCEPT, Messages.DECLINE to ACTION_CALL_DECLINE), spec.actions)
        assertEquals("ann", spec.callerId)
        // It goes by itself a little after the relay's ring time, in case the end never arrives.
        assertTrue(spec.timeoutMs > Limits.CALL_RING_MS)
        // A replay of the same ring (a reconnect) does not ring twice.
        ring(calls); runCurrent()
        assertEquals(1, alerts.shown.size)

        // Android 14+ without the full-screen permission: a heads-up notification instead; below 14 it is always allowed.
        assertFalse(fullScreenAllowed(34) { false })
        assertTrue(fullScreenAllowed(34) { true })
        assertTrue(fullScreenAllowed(33) { false })
        val headsUp = RecordingAlerts()
        ring(phoneCalls(headsUp, fullScreen = false), "dm-2"); runCurrent()
        assertFalse(headsUp.shown.single().fullScreen)
        assertEquals(Notification.CATEGORY_CALL, headsUp.shown.single().category)

        // The notification's actions map back to what they do.
        assertEquals(CallAction.ACCEPT, callAction(ACTION_CALL_ACCEPT))
        assertEquals(CallAction.DECLINE, callAction(ACTION_CALL_DECLINE))
        assertEquals(null, callAction("something.else"))
        assertEquals(null, callAction(null))
    }

    @Test fun acceptJoinsAndStopsNotification() = runTest {
        val alerts = RecordingAlerts()
        val calls = phoneCalls(alerts)
        ring(calls); runCurrent()
        calls.accept("dm-1", fallbackName = "Ann"); runCurrent()
        assertEquals(listOf("accept" to "dm-1"), api.callActions)
        val room = joined.single()
        assertEquals("call-dm-1", room.id)
        assertEquals("Ann", room.name)
        assertEquals(Limits.MAX_DM_CALL_PEOPLE, room.maxParticipants)
        assertTrue("dm-1" in alerts.cancelled)
        assertTrue(calls.controller.ringing.value.isEmpty())

        // Accept from the notification after the process was restarted: nothing rings in memory, it still answers and joins.
        calls.accept("dm-9", fallbackName = "Bo"); runCurrent()
        assertEquals("accept" to "dm-9", api.callActions.last())
        assertEquals("Bo", joined.last().name)
        assertTrue("dm-9" in alerts.cancelled)

        // Decline: the relay is told and the notification goes.
        ring(calls, "dm-3"); runCurrent()
        calls.decline("dm-3"); runCurrent()
        assertEquals("decline" to "dm-3", api.callActions.last())
        assertTrue("dm-3" in alerts.cancelled)
    }

    @Test fun answeredElsewhereCancelsNotification() = runTest {
        val alerts = RecordingAlerts()
        val calls = phoneCalls(alerts)
        ring(calls); runCurrent()
        // Answered on the PC: CallAnswered then CallEnded(answered_elsewhere) reach this phone.
        calls.controller.onEvent(RelayEvent.CallAnswered("dm-1")); runCurrent()
        calls.controller.onEvent(RelayEvent.CallEnded("dm-1", CallEndReason.ANSWERED_ELSEWHERE)); runCurrent()
        assertEquals(listOf("dm-1"), alerts.cancelled.distinct())
        assertTrue(joined.isEmpty())
        // Missed (the caller gave up, or 30 s passed): the notification goes too.
        ring(calls, "dm-2"); runCurrent()
        calls.controller.onEvent(RelayEvent.CallEnded("dm-2", CallEndReason.MISSED)); runCurrent()
        assertTrue("dm-2" in alerts.cancelled)
        // And if the end never arrives, it goes by itself once the ring time is over.
        ring(calls, "dm-4"); runCurrent()
        advanceUntilIdle()
        assertTrue("dm-4" in alerts.cancelled)
    }

    @Test fun aDoorbellListensForTheRing() = runTest {
        val alerts = RecordingAlerts()
        val calls = phoneCalls(alerts)
        var opened = 0
        var closed = 0
        val events = {
            opened++
            kotlinx.coroutines.flow.flow {
                try {
                    emit(RelayEvent.Connected)
                    emit(RelayEvent.CallRinging("dm-1", "call-dm-1", ann)) // the relay replays a ring to a device that connects
                    kotlinx.coroutines.awaitCancellation()
                } finally { closed++ }
            }
        }
        var enabled = false
        val listener = RingListener(events, calls.controller, CoroutineScope(main.dispatcher), enabled = { enabled })
        listener.check(); runCurrent()
        assertEquals(0, opened) // in the foreground (or no friends) the app's own socket has it
        enabled = true
        listener.check(); listener.check(); runCurrent()
        assertEquals(1, opened) // one socket at a time
        assertEquals("dm-1", alerts.shown.single().chatId)
        // It stays while the call rings, so its end takes the notification down; then the socket closes.
        advanceTimeBy(10_000); runCurrent()
        assertEquals(0, closed)
        calls.controller.onEvent(RelayEvent.CallEnded("dm-1", CallEndReason.MISSED)); runCurrent()
        assertTrue("dm-1" in alerts.cancelled)
        assertEquals(1, closed)
    }

    @Test fun groupCallShowsPlainNotificationWithJoin() = runTest {
        val alerts = RecordingAlerts()
        val calls = phoneCalls(alerts)
        // Ann starts a call in a group DM: a normal notification with Join; nothing rings full screen.
        calls.controller.onEvent(RelayEvent.CallInProgress("g-1", "room-g1", emptyList(), startedBy = "ann")); runCurrent()
        val spec = alerts.groupShown.single()
        assertEquals("g-1", spec.chatId)
        assertEquals("Climbing: Call in progress · Join", spec.title)
        assertEquals(CHANNEL_CHAT, spec.channel)
        assertEquals(listOf(Messages.JOIN to ACTION_CALL_JOIN), spec.actions)
        assertTrue(alerts.shown.isEmpty())
        // Someone joining is the same call: no second notification. An unknown group reads as just the line.
        calls.controller.onEvent(RelayEvent.CallInProgress("g-1", "room-g1", listOf(ann), startedBy = "ann")); runCurrent()
        assertEquals(1, alerts.groupShown.size)
        calls.controller.onEvent(RelayEvent.CallInProgress("g-2", "room-g2", emptyList(), startedBy = "ann")); runCurrent()
        assertEquals(Messages.CALL_IN_PROGRESS_JOIN, alerts.groupShown.last().title)
        // The call ends: its notification goes.
        calls.controller.onEvent(RelayEvent.CallEnded("g-1", CallEndReason.ENDED)); runCurrent()
        assertEquals(listOf("g-1"), alerts.groupCancelled)
        assertEquals(CallAction.JOIN, callAction(ACTION_CALL_JOIN))
    }

    @Test fun onlyACallPushListensForCalls() {
        var drained = 0
        var listened = 0
        val doorbell = app.mjolnir.android.receive.PushDoorbell(drainInbox = { drained++ }, listenForCalls = { listened++ })
        // A chat message or an inbox item: the inbox is fetched, no socket opens.
        doorbell.onPush(mapOf("type" to "inbox"))
        assertEquals(1, drained); assertEquals(0, listened)
        // A DM call ringing, or a group call that started: the ring listener, and nothing else.
        doorbell.onPush(mapOf("type" to "call"))
        doorbell.onPush(mapOf("type" to "call", "group" to "true"))
        assertEquals(1, drained); assertEquals(2, listened)
        doorbell.onPush(mapOf("type" to "other"))
        doorbell.onPush(emptyMap())
        assertEquals(1, drained); assertEquals(2, listened)
    }

    @Test fun missedCallLine() = runTest {
        val nicknames = Nicknames(JsonFileStore(File(tmp.root, "nicknames.json"), MapSerializer(String.serializer(), String.serializer())) { emptyMap() })
        val controller = ChatController({ api }, ChatStore(tmp.newFolder("chats")), CoroutineScope(main.dispatcher), friendFeatures = { true }) { api.me.deviceId }
        api.addFriend(ann)
        val dm = api.chatState.addDm(ann)
        val vm = ChatViewModel(
            controller, api, nicknames, { api.me.deviceId }, MutableStateFlow(true), MutableStateFlow(false), SavedStateHandle(),
            friendFeatures = MutableStateFlow(true),
        )
        // Ann called this person and nobody answered: "Missed call" here (the callee).
        api.chatState.recordCall(dm, "ann", CallOutcome.MISSED)
        controller.refresh(); advanceUntilIdle()
        val row = vm.list.value.direct.single()
        assertEquals("Ann", row.title)
        assertEquals(Messages.MISSED_CALL, row.preview)
        assertTrue(vm.list.value.groups.isEmpty()) // a DM is in no space
        vm.open(dm); advanceUntilIdle()
        assertEquals(Messages.MISSED_CALL, vm.lineOf(vm.messages.value.last()))
        // This person called Ann and got no answer: "No answer" (the caller); an answered call shows its length.
        api.chatState.recordCall(dm, api.me.deviceId, CallOutcome.DECLINED)
        controller.refresh(); advanceUntilIdle()
        assertEquals(Messages.NO_ANSWER, vm.list.value.direct.single().preview)
        api.chatState.recordCall(dm, "ann", CallOutcome.ENDED, 65_000)
        controller.refresh(); advanceUntilIdle()
        assertEquals("Call ended · 1:05", vm.list.value.direct.single().preview)
        // A DM's message notifies as "{name}: {text}".
        val spec = chatNotificationSpec(IncomingMessage(dm, "Ann", "ann", "Ann", "hi", direct = true), "Ann")
        assertEquals("Ann: hi", spec.text)
        assertEquals(CHANNEL_CHAT, spec.channel)
    }
}
