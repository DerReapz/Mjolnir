package app.mjolnir.client

import app.mjolnir.client.voice.CallController
import app.mjolnir.client.voice.IncomingCall
import app.mjolnir.protocol.CallEndReason
import app.mjolnir.protocol.CallOutcome
import app.mjolnir.protocol.ChatEvent
import app.mjolnir.protocol.ChatKind
import app.mjolnir.protocol.ChatMessage
import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.VoiceRoom
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class CallsClientTest {
    /** Two friends with a DM: Ann (a PC) and Bo (a PC and a phone). */
    private suspend fun ClientTestScope.friendsWithDm(): Triple<TestDevice, Pair<TestDevice, TestDevice>, ChatSummary> {
        val ann = newDevice("Ann", DeviceKind.PC)
        val boPc = newDevice("Bo", DeviceKind.PC)
        val boPhone = secondDevice(boPc, "Bo's phone", DeviceKind.PHONE)
        ann.api.sendFriendRequest(boPc.username)
        boPc.api.acceptFriendRequest(boPc.api.friends().incoming.single().id)
        return Triple(ann, boPc to boPhone, ann.api.openDm(boPc.accountId))
    }

    private class Joined {
        val rooms: MutableList<VoiceRoom> = Collections.synchronizedList(mutableListOf())
        @Volatile var left = 0
    }

    private fun calls(api: RelayApi, scope: CoroutineScope, self: String, joined: Joined = Joined()) =
        CallController({ api }, scope, joinRoom = { joined.rooms += it }, leaveRoom = { joined.left++ }, selfId = { self })

    @Test fun ringingStopsOnAnsweredElsewhere() = clientTest {
        val (ann, bo, dm) = friendsWithDm()
        val (boPc, boPhone) = bo
        val scope = CoroutineScope(SupervisorJob())
        try {
            val annJoined = Joined()
            val annCalls = calls(ann.api, scope, ann.accountId, annJoined)
            val pcCalls = calls(boPc.api, scope, boPc.accountId)
            val rang = Collections.synchronizedList(mutableListOf<IncomingCall>())
            scope.launch { pcCalls.rings.collect { rang += it } }
            scope.launch { ann.api.events().collect(annCalls::onEvent) }
            scope.launch { boPc.api.events().collect(pcCalls::onEvent) }
            awaitHubConnected(ann.id); awaitHubConnected(boPc.id)

            // Ann calls: she joins the call room at once and sees "Calling Bo…"; Bo's PC rings.
            annCalls.call(dm, "Bo")
            val room = annJoined.rooms.single()
            assertEquals(2, room.maxParticipants)
            assertEquals("Calling Bo…", annCalls.outgoing.value?.let { Messages.calling(it.name) })
            withTimeoutOrFail { pcCalls.ringing.value.isNotEmpty() }
            val ring = pcCalls.ringing.value.single()
            assertEquals(dm.id, ring.chatId)
            assertEquals(room.id, ring.roomId)
            assertEquals("Ann is calling", Messages.isCalling(ring.from.name))
            withTimeoutOrFail { rang.size == 1 }

            // Bo answers on his phone: the PC stops ringing, Ann's "Calling…" goes.
            boPhone.api.acceptCall(dm.id)
            withTimeoutOrFail { pcCalls.ringing.value.isEmpty() }
            withTimeoutOrFail { annCalls.outgoing.value == null }

            // The late events are harmless: answered elsewhere again changes nothing.
            pcCalls.onEvent(RelayEvent.CallEnded(dm.id, CallEndReason.ANSWERED_ELSEWHERE))
            pcCalls.onEvent(RelayEvent.CallAnswered(dm.id))
            assertTrue(pcCalls.ringing.value.isEmpty())
            annCalls.hangUp()
            assertEquals(1, annJoined.left)
        } finally {
            scope.cancel()
        }
    }

    @Test fun acceptAndDeclineFromThisDevice() = clientTest {
        val (ann, bo, dm) = friendsWithDm()
        val boPc = bo.first
        val scope = CoroutineScope(SupervisorJob())
        try {
            val annCalls = calls(ann.api, scope, ann.accountId)
            val pcJoined = Joined()
            val pcCalls = calls(boPc.api, scope, boPc.accountId, pcJoined)
            scope.launch { ann.api.events().collect(annCalls::onEvent) }
            scope.launch { boPc.api.events().collect(pcCalls::onEvent) }
            awaitHubConnected(ann.id); awaitHubConnected(boPc.id)

            // Decline: the ringing card goes here, and Ann's "Calling…" too.
            annCalls.call(dm, "Bo")
            withTimeoutOrFail { pcCalls.ringing.value.isNotEmpty() }
            pcCalls.decline(pcCalls.ringing.value.single())
            assertTrue(pcCalls.ringing.value.isEmpty())
            withTimeoutOrFail { annCalls.outgoing.value == null }
            assertTrue(pcJoined.rooms.isEmpty())

            // Accept: this device joins the call's room.
            annCalls.call(dm, "Bo")
            withTimeoutOrFail { pcCalls.ringing.value.isNotEmpty() }
            val ring = pcCalls.ringing.value.single()
            pcCalls.accept(ring, "Ann")
            assertTrue(pcCalls.ringing.value.isEmpty())
            assertEquals(ring.roomId, pcJoined.rooms.single().id)
            assertEquals("Ann", pcJoined.rooms.single().name)
        } finally {
            scope.cancel()
        }
    }

    @Test fun ringingEndsOnItsOwnWhenTheEndIsMissed() = runTest {
        // Offline when the relay's 30 s ran out: the card still goes, a little later.
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        val c = CallController({ null }, scope, joinRoom = {}, leaveRoom = {}, selfId = { "me" })
        c.onEvent(RelayEvent.CallRinging("dm-1", "room-1", Peer("ann", "Ann", DeviceKind.PC)))
        c.onEvent(RelayEvent.CallRinging("dm-1", "room-1", Peer("ann", "Ann", DeviceKind.PC))) // replayed on connect
        assertEquals(1, c.ringing.value.size)
        scope.advanceTimeBy(30_000)
        assertEquals(1, c.ringing.value.size)
        scope.advanceTimeBy(10_000)
        assertTrue(c.ringing.value.isEmpty())
        // Group calls: "Call in progress · Join" while one is going, gone when it ends.
        c.onEvent(RelayEvent.CallInProgress("g-1", "room-2", listOf(Peer("ann", "Ann", DeviceKind.PC))))
        assertEquals("room-2", c.groupCalls.value["g-1"]?.roomId)
        assertEquals("Call in progress · Join", Messages.CALL_IN_PROGRESS_JOIN)
        c.onEvent(RelayEvent.CallEnded("g-1", CallEndReason.ENDED))
        assertNull(c.groupCalls.value["g-1"])
        scope.advanceUntilIdle()
    }

    @Test fun reconnectForgetsCallsTheRelayNoLongerHas() = runTest {
        // A relay restart (or a CallEnded missed while offline): what the relay doesn't replay on connect goes.
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        val api = FakeRelayApi()
        val c = CallController({ api }, scope, joinRoom = {}, leaveRoom = {}, selfId = { "me" })
        val announced = mutableListOf<String>()
        val rang = mutableListOf<String>()
        scope.launch { c.groupCallsStarted.collect { announced += it.chatId } }
        scope.launch { c.rings.collect { rang += it.chatId } }
        scope.runCurrent()
        val ann = Peer("ann", "Ann", DeviceKind.PC)
        c.onEvent(RelayEvent.Connected)
        c.onEvent(RelayEvent.CallInProgress("g-1", "room-g1", emptyList(), startedBy = "ann"))
        c.onEvent(RelayEvent.CallInProgress("g-2", "room-g2", listOf(ann), startedBy = "ann"))
        c.onEvent(RelayEvent.CallRinging("dm-1", "room-d1", ann))
        c.call(ChatSummary("dm-2", "", "", "Bo", "", 0, 0, true, null, kind = ChatKind.DM), "Bo")
        scope.runCurrent()
        assertEquals("dm-2", c.outgoing.value?.chatId)

        // Reconnected: the relay replays g-1 and the ring only (g-2 ended while the socket was down).
        c.onEvent(RelayEvent.Disconnected)
        c.onEvent(RelayEvent.Connected)
        c.onEvent(RelayEvent.CallInProgress("g-1", "room-g1", listOf(ann), startedBy = "ann"))
        c.onEvent(RelayEvent.CallRinging("dm-1", "room-d1", ann))
        scope.advanceTimeBy(5_000)
        assertEquals(setOf("g-1"), c.groupCalls.value.keys)
        assertEquals(listOf("dm-1"), c.ringing.value.map { it.chatId })
        assertNull(c.outgoing.value) // nothing replays "Calling…"
        // The replays are not new: no second notification or ring.
        assertEquals(listOf("g-1", "g-2"), announced)
        assertEquals(listOf("dm-1"), rang)

        // A relay restart: nothing is replayed, so every call goes.
        c.onEvent(RelayEvent.Disconnected)
        c.onEvent(RelayEvent.Connected)
        scope.advanceTimeBy(5_000)
        assertTrue(c.groupCalls.value.isEmpty())
        assertTrue(c.ringing.value.isEmpty())
        scope.cancel()
    }

    @Test fun outgoingGoesWithItsVoiceSession() = runTest {
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        val api = FakeRelayApi()
        val c = CallController({ api }, scope, joinRoom = {}, leaveRoom = {}, selfId = { "me" })
        val dm = ChatSummary("dm-2", "", "", "Bo", "", 0, 0, true, null, kind = ChatKind.DM)
        c.call(dm, "Bo")
        val room = c.outgoing.value!!.roomId
        c.onVoiceRoom(room) // the voice session is in the call's room
        assertEquals("dm-2", c.outgoing.value?.chatId)
        c.onVoiceRoom(null) // it ended (the room went with the relay, or the connection failed)
        assertNull(c.outgoing.value)
        scope.cancel()
    }

    @Test fun groupCallStartIsAnnouncedToOthersOnce() = runTest {
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        val c = CallController({ null }, scope, joinRoom = {}, leaveRoom = {}, selfId = { "me" })
        val announced = mutableListOf<String>()
        scope.launch { c.groupCallsStarted.collect { announced += it.chatId } }
        scope.runCurrent()
        val ann = Peer("ann", "Ann", DeviceKind.PC)
        val me = Peer("me", "Me", DeviceKind.PC)
        c.onEvent(RelayEvent.CallInProgress("g-1", "room-1", emptyList(), startedBy = "ann"))
        c.onEvent(RelayEvent.CallInProgress("g-1", "room-1", listOf(ann), startedBy = "ann")) // someone joined: same call
        c.onEvent(RelayEvent.CallInProgress("g-2", "room-2", emptyList(), startedBy = "me")) // started by this person
        c.onEvent(RelayEvent.CallInProgress("g-3", "room-3", listOf(me), startedBy = "ann")) // already in it
        scope.runCurrent()
        assertEquals(listOf("g-1"), announced)
        // A new call in the same chat later is announced again.
        c.onEvent(RelayEvent.CallEnded("g-1", CallEndReason.ENDED))
        c.onEvent(RelayEvent.CallInProgress("g-1", "room-4", emptyList(), startedBy = "ann"))
        scope.runCurrent()
        assertEquals(listOf("g-1", "g-1"), announced)
        scope.cancel()
    }

    @Test fun callEventsHearTheRingWithoutComingOnline() = clientTest {
        val (ann, bo, dm) = friendsWithDm()
        val boPhone = bo.second
        val scope = CoroutineScope(SupervisorJob())
        try {
            ann.api.startCall(dm.id)
            val heard = Collections.synchronizedList(mutableListOf<RelayEvent>())
            scope.launch { boPhone.api.callEvents().collect { heard += it } }
            withTimeoutOrFail { heard.any { it is RelayEvent.CallRinging } }
            assertTrue(deps.hub.hasCallListener(boPhone.id))
            assertTrue(!deps.hub.isConnected(boPhone.id))
        } finally {
            scope.cancel()
        }
    }

    @Test fun missedCallLineCopy() {
        val ann = Peer("ann", "Ann", DeviceKind.PC)
        fun line(outcome: CallOutcome, durationMs: Long? = null) =
            ChatMessage("m1", "dm-1", ann, 3, 0, event = ChatEvent.Call(outcome, durationMs))
        val nameOf = { id: String -> if (id == "ann") "Ann" else "Bo" }
        // The caller (the line's author) and the callee read it differently.
        assertEquals("No answer", Messages.systemLine(line(CallOutcome.MISSED), selfId = "ann", nameOf = nameOf))
        assertEquals("Missed call", Messages.systemLine(line(CallOutcome.MISSED), selfId = "bo", nameOf = nameOf))
        assertEquals("No answer", Messages.systemLine(line(CallOutcome.DECLINED), selfId = "ann", nameOf = nameOf))
        assertEquals("Missed call", Messages.systemLine(line(CallOutcome.DECLINED), selfId = "bo", nameOf = nameOf))
        assertEquals("Call ended · 1:05", Messages.systemLine(line(CallOutcome.ENDED, 65_000), selfId = "ann", nameOf = nameOf))
        assertEquals("Call ended · 1:05", Messages.systemLine(line(CallOutcome.ENDED, 65_000), selfId = "bo", nameOf = nameOf))
        assertEquals("Call ended · 0:00", Messages.callLine(ChatEvent.Call(CallOutcome.ENDED), mine = false))
        // Other system lines read as before.
        assertEquals("Bo joined", Messages.systemLine(line(CallOutcome.MISSED).copy(event = ChatEvent.MemberJoined("bo")), selfId = "ann", nameOf = nameOf))
        assertEquals("Missed call", Messages.MISSED_CALL)
        assertEquals("No answer", Messages.NO_ANSWER)
        assertEquals("Call ended · 12:00", Messages.callEnded(720_000))
        // A DM's list shows the other person, a group DM its name or members.
        val dm = ChatSummary("dm-1", "", "", "", "", 3, 0, true, line(CallOutcome.MISSED), kind = ChatKind.DM)
        assertEquals("Ann", chatDisplayName(dm, listOf(Peer("bo", "Bo", DeviceKind.PC), ann), "bo"))
    }
}
