package app.mjolnir.server

import app.mjolnir.protocol.*
import io.ktor.client.call.body
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.*
import io.ktor.client.statement.HttpResponse
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.delay
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import io.ktor.http.HttpStatusCode
import kotlin.test.*

/** A [CallTimer] the test drives: nothing runs until [fireAll]. */
class ManualCallTimer : CallTimer {
    class Task(val delayMs: Long, val action: () -> Unit) {
        @Volatile var cancelled = false
        @Volatile var fired = false
    }

    val tasks = CopyOnWriteArrayList<Task>()

    override fun schedule(delayMs: Long, action: () -> Unit): () -> Unit {
        val t = Task(delayMs, action)
        tasks += t
        return { t.cancelled = true }
    }

    /** The timers scheduled and neither cancelled nor fired. */
    fun pending(): List<Task> = tasks.filter { !it.cancelled && !it.fired }

    /** Fires every pending timer, as if its time had come. */
    fun fireAll() = pending().forEach { it.fired = true; it.action() }
}

private fun RelayEvent.isCall() =
    this is RelayEvent.CallRinging || this is RelayEvent.CallAnswered || this is RelayEvent.CallEnded || this is RelayEvent.CallInProgress

class CallsTest {
    /** These tests make more accounts than one IP may by default. */
    private val many = RelayLimits(registrationsPerHourPerIp = 100)

    /** An open event socket and its reader; presence events are skipped. */
    private class Listener(val ws: DefaultClientWebSocketSession) {
        val reader = EventReader(ws.incoming)

        /** The next call event (chat changes in between are skipped). */
        suspend fun nextCall(): RelayEvent {
            while (true) {
                val e = reader.next()
                if (e.isCall()) return e
            }
        }

        /** Every call event that arrives within [ms]. */
        suspend fun callsWithin(ms: Long = 300): List<RelayEvent> = buildList {
            while (true) {
                val e = reader.nextOrNull(ms) ?: break
                if (e.isCall()) add(e)
            }
        }
    }

    private suspend fun RelayTestScope.listen(d: RegisterResponse): Listener {
        val ws = client.webSocketSession("/v1/ws") { bearerAuth(d.token) }
        withTimeout(5_000) { while (!deps.hub.isConnected(d.deviceId)) delay(10) }
        return Listener(ws)
    }

    private suspend fun RelayTestScope.voice(d: RegisterResponse, roomId: String): DefaultClientWebSocketSession =
        client.webSocketSession("/v1/voice/$roomId") { bearerAuth(d.token) }

    /** Reads voice text frames until a roster with exactly [expected] arrives. */
    private suspend fun DefaultClientWebSocketSession.awaitRoster(vararg expected: String) {
        val seen = mutableListOf<List<String>>()
        try {
            withTimeout(SOCKET_WAIT_MS) {
                while (true) {
                    val f = incoming.receive() as? Frame.Text ?: continue
                    val got = MjolnirJson.decodeFromString(VoiceRoster.serializer(), f.readText()).participants
                    seen += got
                    if (got == expected.toList()) return@withTimeout
                }
            }
        } catch (e: TimeoutCancellationException) {
            throw AssertionError("no roster ${expected.toList()} within ${SOCKET_WAIT_MS} ms; saw $seen", e)
        }
    }

    private suspend fun DefaultClientWebSocketSession.closedWith(): CloseReason? = try {
        withTimeout(SOCKET_WAIT_MS) { closeReason.await() }
    } catch (e: TimeoutCancellationException) {
        throw AssertionError("socket not closed within ${SOCKET_WAIT_MS} ms", e)
    }

    private suspend fun RelayTestScope.call(d: RegisterResponse, chatId: String): HttpResponse = client.post("/v1/chats/$chatId/call") { bearerAuth(d.token) }
    private suspend fun RelayTestScope.accept(d: RegisterResponse, chatId: String): HttpResponse = client.post("/v1/chats/$chatId/call/accept") { bearerAuth(d.token) }
    private suspend fun RelayTestScope.decline(d: RegisterResponse, chatId: String): HttpResponse = client.post("/v1/chats/$chatId/call/decline") { bearerAuth(d.token) }

    private suspend fun RelayTestScope.roomOf(d: RegisterResponse, chatId: String): String {
        val r = call(d, chatId)
        assertEquals(HttpStatusCode.OK, r.status)
        return r.body<CallResponse>().roomId
    }

    /** The call entries of [chatId] as [d] syncs them, oldest first. */
    private suspend fun RelayTestScope.callLines(d: RegisterResponse, chatId: String): List<Pair<String, ChatEvent.Call>> =
        syncIn(d, chatId).body<ChatSync>().messages.mapNotNull { m -> (m.event as? ChatEvent.Call)?.let { m.author.deviceId to it } }

    /** Two friends and their DM. */
    private suspend fun RelayTestScope.friendsWithDm(a: RegisterResponse, b: RegisterResponse): ChatSummary {
        befriend(a, b)
        return dmWith(a, b)
    }

    @Test fun dmCallRingsAllCalleeDevices() = relayTest(limits = many, callTimer = ManualCallTimer()) {
        val timer = deps.callTimer as ManualCallTimer
        val a = register("Ann"); val b = register("Bo")
        val a2 = secondDevice(a); val b2 = secondDevice(b)
        val dm = friendsWithDm(a, b)
        val la = listen(a); val la2 = listen(a2); val lb = listen(b); val lb2 = listen(b2)
        val room = roomOf(a, dm.id)
        for (l in listOf(lb, lb2)) {
            val ring = assertIs<RelayEvent.CallRinging>(l.nextCall())
            assertEquals(dm.id, ring.chatId)
            assertEquals(room, ring.roomId)
            assertEquals(accountOf(a), ring.from.accountId)
            assertEquals("Ann", ring.from.name)
        }
        // The caller's own devices don't ring.
        assertEquals(emptyList(), la.callsWithin())
        assertEquals(emptyList(), la2.callsWithin())
        // One ringing timer, of 30 s.
        assertEquals(listOf(Limits.CALL_RING_MS), timer.pending().map { it.delayMs })
        assertEquals(30_000L, Limits.CALL_RING_MS)
        // Calling again while it rings is the same call: no second ring.
        assertEquals(room, roomOf(a, dm.id))
        assertEquals(emptyList(), lb.callsWithin())
        // A device that connects while it rings is told.
        val b3 = secondDevice(b, "Tablet")
        val lb3 = listen(b3)
        assertEquals(RelayEvent.CallRinging(dm.id, room, store.person(accountOf(a))!!.toPeer()), lb3.nextCall())
        // Only DMs and group DMs have calls.
        val space = store.createSpace(accountOf(a), "Club", clock.now)
        val general = store.openChatsIn(space.id).single()
        assertError(call(a, general.id), HttpStatusCode.Conflict, "not_for_calls")
        listOf(la, la2, lb, lb2, lb3).forEach { it.ws.close() }
    }

    @Test fun answerElsewhereStopsRinging() = relayTest(limits = many, callTimer = ManualCallTimer()) {
        val timer = deps.callTimer as ManualCallTimer
        val a = register("Ann"); val phone = register("Bo")
        val pc = secondDevice(phone, "Bo's PC")
        val dm = friendsWithDm(a, phone)
        val la = listen(a); val lphone = listen(phone); val lpc = listen(pc)
        val room = roomOf(a, dm.id)
        assertIs<RelayEvent.CallRinging>(lphone.nextCall())
        assertIs<RelayEvent.CallRinging>(lpc.nextCall())
        // Accepting on the phone.
        val ok = accept(phone, dm.id)
        assertEquals(HttpStatusCode.OK, ok.status)
        assertEquals(room, ok.body<CallResponse>().roomId)
        // The PC stops ringing; the caller learns it was answered; the phone that answered hears nothing more.
        assertEquals(
            listOf(RelayEvent.CallAnswered(dm.id), RelayEvent.CallEnded(dm.id, CallEndReason.ANSWERED_ELSEWHERE)),
            listOf(lpc.nextCall(), lpc.nextCall()),
        )
        assertEquals(RelayEvent.CallAnswered(dm.id), la.nextCall())
        assertEquals(emptyList(), lphone.callsWithin())
        assertEquals(emptyList(), lpc.callsWithin())
        // The ringing timer is gone: no missed call, ever (even should it fire late).
        assertTrue(timer.tasks.first().cancelled)
        timer.tasks.first().action()
        assertEquals(emptyList(), la.callsWithin())
        assertTrue(callLines(a, dm.id).none { it.second.outcome == CallOutcome.MISSED })
        // It can't be answered twice, and the caller can't answer it.
        assertError(accept(pc, dm.id), HttpStatusCode.NotFound, "no_call")
        assertError(accept(a, dm.id), HttpStatusCode.NotFound, "no_call")
        assertError(decline(pc, dm.id), HttpStatusCode.NotFound, "no_call")
        listOf(la, lphone, lpc).forEach { it.ws.close() }
    }

    @Test fun timeoutGivesOneMissedCall() = relayTest(limits = many, callTimer = ManualCallTimer()) {
        val timer = deps.callTimer as ManualCallTimer
        val a = register("Ann"); val b = register("Bo")
        val b2 = secondDevice(b)
        val dm = friendsWithDm(a, b)
        val la = listen(a); val lb = listen(b); val lb2 = listen(b2)
        val room = roomOf(a, dm.id)
        val sa = voice(a, room); sa.awaitRoster(accountOf(a))
        assertIs<RelayEvent.CallRinging>(lb.nextCall())
        assertIs<RelayEvent.CallRinging>(lb2.nextCall())
        // 30 s pass.
        timer.fireAll()
        for (l in listOf(la, lb, lb2)) assertEquals(listOf<RelayEvent>(RelayEvent.CallEnded(dm.id, CallEndReason.MISSED)), l.callsWithin())
        // The caller is out of the room, which is gone.
        assertEquals(CloseReason(VOICE_CLOSE_CODE, "call_ended"), sa.closedWith())
        assertTrue(deps.voice.participants(room).isEmpty())
        assertNull(deps.calls.callOfRoom(room))
        // Exactly one call line: a missed call, from the caller (each side renders it: "Missed call" / "No answer").
        assertEquals(listOf(accountOf(a) to ChatEvent.Call(CallOutcome.MISSED)), callLines(b, dm.id))
        // Nothing more happens: the timer again, a late answer, the room.
        timer.tasks.forEach { if (!it.cancelled) it.action() }
        assertError(accept(b, dm.id), HttpStatusCode.NotFound, "no_call")
        assertEquals(CloseReason(VOICE_CLOSE_CODE, "not_found"), voice(b, room).closedWith())
        assertEquals(1, callLines(a, dm.id).size)
        for (l in listOf(la, lb, lb2)) assertEquals(emptyList(), l.callsWithin())
        listOf(la, lb, lb2).forEach { it.ws.close() }
    }

    @Test fun declineGivesDeclined() = relayTest(limits = many, callTimer = ManualCallTimer()) {
        val timer = deps.callTimer as ManualCallTimer
        val a = register("Ann"); val b = register("Bo")
        val b2 = secondDevice(b)
        val dm = friendsWithDm(a, b)
        val la = listen(a); val lb = listen(b); val lb2 = listen(b2)
        val room = roomOf(a, dm.id)
        val sa = voice(a, room); sa.awaitRoster(accountOf(a))
        assertIs<RelayEvent.CallRinging>(lb.nextCall()); assertIs<RelayEvent.CallRinging>(lb2.nextCall())
        // The caller can't decline their own call.
        assertError(decline(a, dm.id), HttpStatusCode.NotFound, "no_call")
        assertEquals(HttpStatusCode.NoContent, decline(b2, dm.id).status)
        for (l in listOf(la, lb, lb2)) assertEquals(listOf<RelayEvent>(RelayEvent.CallEnded(dm.id, CallEndReason.DECLINED)), l.callsWithin())
        assertEquals(CloseReason(VOICE_CLOSE_CODE, "call_ended"), sa.closedWith())
        assertEquals(listOf(accountOf(a) to ChatEvent.Call(CallOutcome.DECLINED)), callLines(a, dm.id))
        assertTrue(timer.pending().isEmpty())
        assertError(accept(b, dm.id), HttpStatusCode.NotFound, "no_call")
        // A new call after it rings again.
        val again = roomOf(a, dm.id)
        assertNotEquals(room, again)
        assertIs<RelayEvent.CallRinging>(lb.nextCall())
        listOf(la, lb, lb2).forEach { it.ws.close() }
    }

    @Test fun endedCarriesDuration() = relayTest(limits = many, callTimer = ManualCallTimer()) {
        val a = register("Ann"); val b = register("Bo")
        val dm = friendsWithDm(a, b)
        val la = listen(a); val lb = listen(b)
        val room = roomOf(a, dm.id)
        val sa = voice(a, room); sa.awaitRoster(accountOf(a))
        assertIs<RelayEvent.CallRinging>(lb.nextCall())
        assertEquals(HttpStatusCode.OK, accept(b, dm.id).status)
        assertEquals(RelayEvent.CallAnswered(dm.id), la.nextCall())
        val sb = voice(b, room); sb.awaitRoster(accountOf(a), accountOf(b))
        sa.awaitRoster(accountOf(a), accountOf(b))
        assertEquals(2, deps.calls.callOfRoom(room)!!.maxParticipants)
        // A minute and five seconds later, the caller hangs up: the call is over for both.
        clock.now += 65_000
        sa.close(VOICE_LEAVE)
        assertEquals(CloseReason(VOICE_CLOSE_CODE, "call_ended"), sb.closedWith())
        for (l in listOf(la, lb)) assertEquals(listOf<RelayEvent>(RelayEvent.CallEnded(dm.id, CallEndReason.ENDED)), l.callsWithin())
        assertEquals(listOf(accountOf(a) to ChatEvent.Call(CallOutcome.ENDED, 65_000)), callLines(b, dm.id))
        assertNull(deps.calls.callOfRoom(room))
        listOf(la, lb).forEach { it.ws.close() }
    }

    /** The caller goes after the callee took their seat, but before the relay looked at who is in the room. */
    @Test fun hangUpWhileTheOtherJoinsEndsTheCall() = relayTest(limits = many, callTimer = ManualCallTimer()) {
        val a = register("Ann"); val b = register("Bo")
        val dm = friendsWithDm(a, b)
        val la = listen(a); val lb = listen(b)
        val room = roomOf(a, dm.id)
        val sa = voice(a, room); sa.awaitRoster(accountOf(a))
        assertIs<RelayEvent.CallRinging>(lb.nextCall())
        assertEquals(HttpStatusCode.OK, accept(b, dm.id).status)
        assertEquals(RelayEvent.CallAnswered(dm.id), la.nextCall())
        deps.voice.afterJoin = { _, device -> if (device == b.deviceId) deps.leaveCallOf(dm.id, accountOf(a)) }
        val sb = voice(b, room)
        assertEquals(CloseReason(VOICE_CLOSE_CODE, "call_ended"), sb.closedWith())
        for (l in listOf(la, lb)) assertEquals(listOf<RelayEvent>(RelayEvent.CallEnded(dm.id, CallEndReason.ENDED)), l.callsWithin())
        assertNull(deps.calls.callOfRoom(room))
        listOf(la, lb).forEach { it.ws.close() }
    }

    @Test fun blockedCallerNeverRings() = relayTest(limits = many, callTimer = ManualCallTimer()) {
        val timer = deps.callTimer as ManualCallTimer
        val a = register("Ann"); val b = register("Bo"); val c = register("Cy")
        val b2 = secondDevice(b)
        val dm = friendsWithDm(a, b)
        val lb = listen(b); val lb2 = listen(b2)
        // Bo blocks Ann: her call is refused as for anyone who isn't a friend, and nothing rings.
        block(b, accountOf(a))
        assertError(call(a, dm.id), HttpStatusCode.Forbidden, "not_friends")
        assertError(call(b, dm.id), HttpStatusCode.Forbidden, "not_friends")
        for (l in listOf(lb, lb2)) assertEquals(emptyList(), l.callsWithin())
        assertTrue(timer.tasks.isEmpty())
        // A stranger can't call into a DM they're not in.
        assertError(call(c, dm.id), HttpStatusCode.NotFound, "not_found")
        // Friends again; then a block while it rings stops the ringing for good.
        unblock(b, accountOf(a))
        befriend(a, b)
        val room = roomOf(a, dm.id)
        assertIs<RelayEvent.CallRinging>(lb.nextCall()); assertIs<RelayEvent.CallRinging>(lb2.nextCall())
        block(b, accountOf(a))
        for (l in listOf(lb, lb2)) assertEquals(listOf<RelayEvent>(RelayEvent.CallEnded(dm.id, CallEndReason.ENDED)), l.callsWithin())
        assertNull(deps.calls.callOfRoom(room))
        timer.fireAll()
        assertEquals(emptyList(), lb.callsWithin())
        assertError(accept(b, dm.id), HttpStatusCode.NotFound, "no_call")
        assertEquals(CloseReason(VOICE_CLOSE_CODE, "not_found"), voice(a, room).closedWith())
        // An unfriended pair can't call either.
        unblock(b, accountOf(a)); befriend(a, b); unfriend(a, accountOf(b))
        assertError(call(a, dm.id), HttpStatusCode.Forbidden, "not_friends")
        assertEquals(emptyList(), lb.callsWithin())
        listOf(lb, lb2).forEach { it.ws.close() }
    }

    @Test fun groupCallInProgressAndJoin() = relayTest(limits = many, callTimer = ManualCallTimer()) {
        val timer = deps.callTimer as ManualCallTimer
        val a = register("Ann"); val b = register("Bo"); val c = register("Cy")
        befriend(a, b); befriend(a, c)
        val group = newGroupDm(a, b, c)
        val lb = listen(b); val lc = listen(c)
        val room = roomOf(a, group.id)
        // No ringing: everyone hears a call is in progress (nobody in it yet).
        for (l in listOf(lb, lc)) assertEquals(RelayEvent.CallInProgress(group.id, room, emptyList(), startedBy = accountOf(a)), l.nextCall())
        assertEquals(10, deps.calls.callOfRoom(room)!!.maxParticipants)
        val sa = voice(a, room); sa.awaitRoster(accountOf(a))
        val withAnn = assertIs<RelayEvent.CallInProgress>(lc.nextCall())
        assertEquals(listOf(accountOf(a)), withAnn.participants.map { it.accountId })
        // Bo starting a call joins the same one.
        assertEquals(room, roomOf(b, group.id))
        val sb = voice(b, room); sb.awaitRoster(accountOf(a), accountOf(b))
        assertEquals(listOf(accountOf(a), accountOf(b)), assertIs<RelayEvent.CallInProgress>(lc.nextCall()).participants.map { it.accountId })
        // Members accept nothing in a group: there is no ringing to answer.
        assertError(accept(c, group.id), HttpStatusCode.NotFound, "no_call")
        // Someone joining in time keeps the call; the 30 s timer ends nothing.
        timer.fireAll()
        assertNotNull(deps.calls.callOfRoom(room))
        clock.now += 125_000
        sa.close(VOICE_LEAVE)
        assertEquals(listOf(accountOf(b)), assertIs<RelayEvent.CallInProgress>(lc.nextCall()).participants.map { it.accountId })
        sb.close(VOICE_LEAVE)
        assertEquals(RelayEvent.CallEnded(group.id, CallEndReason.ENDED), lc.nextCall())
        assertNull(deps.calls.callOfRoom(room))
        assertEquals(listOf(accountOf(a) to ChatEvent.Call(CallOutcome.ENDED, 125_000)), callLines(c, group.id))
        // A group call nobody joins goes away after 30 s, with no call line.
        val idle = roomOf(c, group.id)
        assertEquals(RelayEvent.CallInProgress(group.id, idle, emptyList(), startedBy = accountOf(c)), lb.callsWithin().last())
        timer.fireAll()
        assertEquals(listOf<RelayEvent>(RelayEvent.CallEnded(group.id, CallEndReason.ENDED)), lb.callsWithin())
        assertNull(deps.calls.callOfRoom(idle))
        assertEquals(1, callLines(c, group.id).size)
        listOf(lb, lc).forEach { it.ws.close() }
    }

    @Test fun onlyMembersJoinCallRoom() = relayTest(limits = many, callTimer = ManualCallTimer()) {
        val a = register("Ann"); val b = register("Bo"); val c = register("Cy"); val d = register("Di")
        befriend(a, b); befriend(a, c); befriend(a, d)
        val dm = dmWith(a, b)
        val dmRoom = roomOf(a, dm.id)
        val group = newGroupDm(a, b, c)
        val groupRoom = roomOf(a, group.id)
        // Di is Ann's friend but in neither chat; Cy is not in the DM.
        assertEquals(CloseReason(VOICE_CLOSE_CODE, "not_found"), voice(d, dmRoom).closedWith())
        assertEquals(CloseReason(VOICE_CLOSE_CODE, "not_found"), voice(d, groupRoom).closedWith())
        assertEquals(CloseReason(VOICE_CLOSE_CODE, "not_found"), voice(c, dmRoom).closedWith())
        assertEquals(CloseReason(VOICE_CLOSE_CODE, "not_found"), voice(a, "no-such-room").closedWith())
        // A guest never joins a call (the guest guard refuses the socket).
        val (_, guest) = guestOf(a)
        assertFails { voice(guest, groupRoom) }
        assertTrue(deps.voice.participants(dmRoom).isEmpty())
        assertTrue(deps.voice.participants(groupRoom).isEmpty())
        // Members join.
        val sc = voice(c, groupRoom); sc.awaitRoster(accountOf(c))
        // A member who leaves the group DM leaves its call too.
        assertEquals(HttpStatusCode.NoContent, leave(c, group.id).status)
        assertEquals(CloseReason(VOICE_CLOSE_CODE, "removed"), sc.closedWith())
        assertTrue(deps.voice.participants(groupRoom).isEmpty())
        assertEquals(CloseReason(VOICE_CLOSE_CODE, "not_found"), voice(c, groupRoom).closedWith())
    }

    @Test fun joiningCallLeavesOtherRoom() = relayTest(limits = many, callTimer = ManualCallTimer()) {
        val a = register("Ann"); val b = register("Bo")
        val space = store.createSpace(accountOf(a), "Club", clock.now)
        store.addMember(space.id, accountOf(b), clock.now)
        val lounge = store.voiceRoomsIn(space.id).single().id
        val dm = friendsWithDm(a, b)
        val sl = voice(a, lounge); sl.awaitRoster(accountOf(a))
        val bl = voice(b, lounge); bl.awaitRoster(accountOf(a), accountOf(b))
        val room = roomOf(a, dm.id)
        // Ann's seat moves to the call: her lounge socket goes, the lounge keeps Bo only.
        val sa = voice(a, room); sa.awaitRoster(accountOf(a))
        assertEquals(CloseReason(VOICE_CLOSE_CODE, "replaced"), sl.closedWith())
        bl.awaitRoster(accountOf(b))
        assertEquals(listOf(accountOf(b)), deps.voice.participants(lounge))
        // Bo answers from his phone and joins from his PC: one voice per person, so the lounge loses him too.
        val bpc = secondDevice(b)
        assertEquals(HttpStatusCode.OK, accept(b, dm.id).status)
        val sb = voice(bpc, room); sb.awaitRoster(accountOf(a), accountOf(b))
        assertEquals(CloseReason(VOICE_CLOSE_CODE, "moved"), bl.closedWith())
        assertTrue(deps.voice.participants(lounge).isEmpty())
        assertEquals(room, deps.voice.roomOf(accountOf(b)))
        // Back to the lounge: the call ends (a DM call needs both).
        val back = voice(a, lounge); back.awaitRoster(accountOf(a))
        assertEquals(CloseReason(VOICE_CLOSE_CODE, "replaced"), sa.closedWith())
        assertEquals(CloseReason(VOICE_CLOSE_CODE, "call_ended"), sb.closedWith())
        assertNull(deps.calls.callOfRoom(room))
        back.close(VOICE_LEAVE)
    }
}

/** Socket waits allow for a loaded CI runner; a timeout says which roster or close never came. */
private const val SOCKET_WAIT_MS = 15_000L
