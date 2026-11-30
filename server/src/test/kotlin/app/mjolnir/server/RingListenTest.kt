package app.mjolnir.server

import app.mjolnir.protocol.*
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.*
import io.ktor.http.HttpStatusCode
import io.ktor.websocket.close
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.test.*

/**
 * The phone's background ring listener (ruling R-S2a): only a call push opens it, and its socket (`/v1/ws?mode=ring`)
 * hears call events only. It never counts for presence or last seen, and it leaves stored notices for the app's own socket.
 */
class RingListenTest {
    private val many = RelayLimits(registrationsPerHourPerIp = 100)

    private suspend fun RelayTestScope.ringSocket(d: RegisterResponse): EventReader {
        val ws = client.webSocketSession("/v1/ws?mode=ring") { bearerAuth(d.token) }
        withTimeout(5_000) { while (!deps.hub.hasCallListener(d.deviceId)) delay(10) }
        sockets += ws
        return EventReader(ws.incoming, presence = true)
    }

    /** The presence events that arrive within [ms] (anything else is skipped). */
    private suspend fun EventReader.presenceWithin(ms: Long = 300): List<RelayEvent> = buildList {
        while (true) {
            val e = nextOrNull(ms) ?: break
            if (e is RelayEvent.PresenceChanged) add(e)
        }
    }

    private val sockets = mutableListOf<io.ktor.client.plugins.websocket.DefaultClientWebSocketSession>()

    @Test fun ringSocketIsNotPresence() = relayTest(limits = many, callTimer = ManualCallTimer()) {
        val a = register("Ann"); val b = register("Bo")
        val dm = run { befriend(a, b); dmWith(a, b) }
        val la = client.webSocketSession("/v1/ws") { bearerAuth(a.token) }
        withTimeout(5_000) { while (!deps.hub.isConnected(a.deviceId)) delay(10) }
        val annHears = EventReader(la.incoming, presence = true)
        // A one-time notice waits for Bo's phone, and Bo was last seen a while ago.
        store.addNotice(b.deviceId, RelayEvent.LinkRemoved("Old PC"), clock.now)
        val seenBefore = store.lastSeen(b.deviceId)
        clock.now += 300_000

        // Ann calls; Bo's phone, woken by the call push, listens in ring mode: the ringing is replayed to it.
        assertEquals(HttpStatusCode.OK, client.post("/v1/chats/${dm.id}/call") { bearerAuth(a.token) }.status)
        val ring = ringSocket(b)
        val replayed = assertIs<RelayEvent.CallRinging>(ring.next())
        assertEquals(dm.id, replayed.chatId)
        // Not online: Ann hears no presence change for Bo, and the relay doesn't count him as present.
        assertFalse(deps.presentNow(accountOf(b)))
        assertFalse(deps.hub.isConnected(b.deviceId))
        assertEquals(emptyList(), annHears.presenceWithin())
        // Only call events reach it: a chat message doesn't.
        assertEquals(HttpStatusCode.Created, postIn(a, dm.id, "hi").status)
        (deps.callTimer as ManualCallTimer).fireAll() // nobody answers
        assertEquals(RelayEvent.CallEnded(dm.id, CallEndReason.MISSED), ring.next())

        // Closing it leaves last seen and presence alone.
        sockets.forEach { it.close() }
        withTimeout(5_000) { while (deps.hub.hasCallListener(b.deviceId)) delay(10) }
        delay(100)
        assertEquals(seenBefore, store.lastSeen(b.deviceId))
        assertEquals(emptyList(), annHears.presenceWithin())

        // The notice is still there: the app's own socket gets it.
        val app = client.webSocketSession("/v1/ws") { bearerAuth(b.token) }
        val appHears = EventReader(app.incoming)
        assertEquals(RelayEvent.LinkRemoved("Old PC"), appHears.next())
        app.close(); la.close()
    }

    @Test fun callsPushTheirOwnKind() { val push = RecordingPush(); relayTest(limits = many, push = push, callTimer = ManualCallTimer()) {
        val a = register("Ann"); val b = register("Bo"); val c = register("Cy")
        befriend(a, b); befriend(a, c)
        setPushToken(a, "fcm-ann"); setPushToken(b, "fcm-bo"); setPushToken(c, "fcm-cy")
        val dm = dmWith(a, b)
        // A chat message is an inbox doorbell: it opens no ring listener.
        assertEquals(HttpStatusCode.Created, postIn(a, dm.id, "hi").status)
        withTimeout(5_000) { while (push.kinds.isEmpty()) delay(10) }
        assertEquals(listOf("fcm-bo" to PushKind.INBOX), push.kinds.toList())
        push.kinds.clear()
        // A DM call rings the callee's phone with a call push.
        assertEquals(HttpStatusCode.OK, client.post("/v1/chats/${dm.id}/call") { bearerAuth(a.token) }.status)
        withTimeout(5_000) { while (push.kinds.isEmpty()) delay(10) }
        delay(100)
        assertEquals(listOf("fcm-bo" to PushKind.CALL), push.kinds.toList())
        push.kinds.clear()
        // A group call tells the other members' phones (marked group: no full-screen ringing); not the starter's.
        val group = newGroupDm(a, b, c)
        assertEquals(HttpStatusCode.OK, client.post("/v1/chats/${group.id}/call") { bearerAuth(a.token) }.status)
        withTimeout(5_000) { while (push.kinds.size < 2) delay(10) }
        delay(100)
        assertEquals(setOf("fcm-bo" to PushKind.GROUP_CALL, "fcm-cy" to PushKind.GROUP_CALL), push.kinds.toSet())
        assertEquals(2, push.kinds.size)
    } }

    @Test fun groupCallSaysWhoStartedIt() = relayTest(limits = many, callTimer = ManualCallTimer()) {
        val a = register("Ann"); val b = register("Bo"); val c = register("Cy")
        befriend(a, b); befriend(a, c)
        val group = newGroupDm(a, b, c)
        val ring = ringSocket(b)
        assertEquals(HttpStatusCode.OK, client.post("/v1/chats/${group.id}/call") { bearerAuth(a.token) }.status)
        val started = assertIs<RelayEvent.CallInProgress>(ring.next())
        assertEquals(accountOf(a), started.startedBy)
        sockets.forEach { it.close() }
    }
}
