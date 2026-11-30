package app.mjolnir.server

import app.mjolnir.protocol.*
import io.ktor.client.call.body
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.websocket.close
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.test.*

/**
 * Away: a person is away when every device with an open event socket has said it is idle and they are in no voice room.
 * `activeAtMs` is when the last of those devices became idle.
 */
class AwayTest {
    private suspend fun RelayTestScope.idle(d: RegisterResponse, idle: Boolean) {
        val r = jsonCall(d, "POST", "/v1/presence/idle", """{"idle":$idle}""")
        assertEquals(HttpStatusCode.NoContent, r.status, "idle=$idle")
    }

    private suspend fun RelayTestScope.connect(d: RegisterResponse): DefaultClientWebSocketSession {
        val ws = client.webSocketSession("/v1/ws") { bearerAuth(d.token) }
        withTimeout(5_000) { while (!deps.hub.isConnected(d.deviceId)) delay(10) }
        return ws
    }

    private suspend fun RelayTestScope.disconnect(d: RegisterResponse, ws: DefaultClientWebSocketSession) {
        ws.close()
        withTimeout(5_000) { while (deps.hub.isConnected(d.deviceId)) delay(10) }
    }

    /** The next presence event about [personId]. */
    private suspend fun EventReader.presenceOf(personId: String): RelayEvent.PresenceChanged {
        while (true) {
            val e = next()
            if (e is RelayEvent.PresenceChanged && e.deviceId == personId) return e
        }
    }

    /** Null when no presence event about [personId] comes within [ms]. */
    private suspend fun EventReader.presenceOfOrNull(personId: String, ms: Long = 400): RelayEvent.PresenceChanged? {
        val until = System.currentTimeMillis() + ms
        while (true) {
            val left = until - System.currentTimeMillis()
            if (left <= 0) return null
            val e = nextOrNull(left) ?: return null
            if (e is RelayEvent.PresenceChanged && e.deviceId == personId) return e
        }
    }

    private suspend fun RelayTestScope.memberView(viewer: RegisterResponse, spaceId: String, personId: String): Peer =
        client.get("/v1/spaces") { bearerAuth(viewer.token) }.body<List<Space>>().single { it.id == spaceId }.members.single { it.deviceId == personId }

    private fun away(person: String, activeAt: Long, room: String? = null) = RelayEvent.PresenceChanged(person, true, null, room, away = true, activeAtMs = activeAt)
    private fun back(person: String, room: String? = null) = RelayEvent.PresenceChanged(person, true, null, room)

    /** Review Focus 5: a phone in the background while the PC is in use is not away; any active device means not away. */
    @Test fun awayOnlyWhenAllDevicesIdle() = relayTest {
        val y = register("Y")
        val pc = register("PC", DeviceKind.PC); val phone = secondDevice(pc, "Phone", DeviceKind.PHONE)
        val sid = spaceOf(y, pc)
        val x = accountOf(pc)
        withEvents(y, presence = true) {
            val pcWs = connect(pc)
            assertEquals(RelayEvent.PresenceChanged(x, true), presenceOf(x))
            val phoneWs = connect(phone)
            idle(phone, true)
            assertNull(presenceOfOrNull(x), "the phone is idle but the PC is not")
            assertFalse(memberView(y, sid, x).away)
            idle(pc, true)
            assertEquals(away(x, clock.now), presenceOf(x))
            assertTrue(memberView(y, sid, x).away)
            idle(phone, false)
            assertEquals(back(x), presenceOf(x))
            assertFalse(memberView(y, sid, x).away)
            idle(phone, true)
            assertEquals(away(x, clock.now), presenceOf(x))
            // A device that connects is in use until it says otherwise.
            val laptop = secondDevice(pc, "Laptop", DeviceKind.PC)
            val laptopWs = connect(laptop)
            assertEquals(back(x), presenceOf(x))
            // It goes away again: everyone left is idle.
            disconnect(laptop, laptopWs)
            assertEquals(away(x, clock.now), presenceOf(x))
            // An idle device dropping changes nothing; the last one dropping is offline, never away.
            disconnect(pc, pcWs)
            assertNull(presenceOfOrNull(x))
            disconnect(phone, phoneWs)
            withTimeout(5_000) { while (deps.isAway(x)) delay(10) } // settled just after the socket's removal
            // Saying idle without a socket counts for nothing.
            idle(phone, true)
            assertFalse(deps.isAway(x))
        }
    }

    @Test fun voiceCountsAsActive() = relayTest {
        val y = register("Y"); val pc = register("PC", DeviceKind.PC)
        val sid = spaceOf(y, pc)
        val x = accountOf(pc)
        val lounge = store.voiceRoomsIn(sid).single().id
        withEvents(y, presence = true) {
            val ws = connect(pc)
            assertEquals(RelayEvent.PresenceChanged(x, true), presenceOf(x))
            idle(pc, true)
            val since = clock.now
            assertEquals(away(x, since), presenceOf(x))
            clock.now += 1_000
            val voice = voiceSocket(pc, lounge)
            awaitSeated(x, lounge)
            assertEquals(back(x, lounge), presenceOf(x))
            assertFalse(memberView(y, sid, x).away)
            voice.close(VOICE_LEAVE)
            assertEquals(away(x, since), presenceOf(x)) // still idle since then
            disconnect(pc, ws)
        }
    }

    @Test fun awayReachesCoMembersOnly() = relayTest {
        val y = register("Y"); val z = register("Z"); val pc = register("PC", DeviceKind.PC)
        spaceOf(y, pc); spaceOf(z) // Z shares no space with X
        val x = accountOf(pc)
        withEvents(z, presence = true) { val ez = this
            withEvents(y, presence = true) {
                val ws = connect(pc)
                assertEquals(RelayEvent.PresenceChanged(x, true), presenceOf(x))
                idle(pc, true)
                assertEquals(away(x, clock.now), presenceOf(x))
                idle(pc, false)
                assertEquals(back(x), presenceOf(x))
                disconnect(pc, ws)
            }
            assertNull(ez.presenceOfOrNull(x))
        }
    }

    @Test fun activeAtIsWhenLastBecameIdle() = relayTest {
        val y = register("Y")
        val pc = register("PC", DeviceKind.PC); val phone = secondDevice(pc, "Phone", DeviceKind.PHONE)
        val sid = spaceOf(y, pc)
        val x = accountOf(pc)
        withEvents(y, presence = true) {
            val pcWs = connect(pc); presenceOf(x)
            val phoneWs = connect(phone)
            idle(pc, true)
            clock.now += 5_000
            val t2 = clock.now
            idle(phone, true)
            assertEquals(away(x, t2), presenceOf(x))
            // Saying idle again moves nothing.
            clock.now += 5_000
            idle(pc, true)
            assertNull(presenceOfOrNull(x))
            val view = memberView(y, sid, x)
            assertTrue(view.away); assertEquals(t2, view.activeAtMs)
            // Back, then idle again later: the new time.
            idle(pc, false)
            assertEquals(back(x), presenceOf(x))
            assertNull(memberView(y, sid, x).activeAtMs)
            clock.now += 5_000
            idle(pc, true)
            assertEquals(away(x, clock.now), presenceOf(x))
            disconnect(pc, pcWs); disconnect(phone, phoneWs)
        }
    }

    /** Ruling R-SR2: `activeAtMs` is the person's last input, which each device sends with its report. */
    @Test fun activeAtIsTheLastInputAcrossDevices() = relayTest {
        val y = register("Y")
        val pc = register("PC", DeviceKind.PC); val phone = secondDevice(pc, "Phone", DeviceKind.PHONE)
        val sid = spaceOf(y, pc)
        val x = accountOf(pc)
        suspend fun idleSince(d: RegisterResponse, lastActiveAtMs: Long, sentAtMs: Long = clock.now) {
            val r = jsonCall(d, "POST", "/v1/presence/idle", """{"idle":true,"lastActiveAtMs":$lastActiveAtMs,"sentAtMs":$sentAtMs}""")
            assertEquals(HttpStatusCode.NoContent, r.status)
        }
        withEvents(y, presence = true) {
            val pcWs = connect(pc); presenceOf(x)
            val phoneWs = connect(phone)
            // The PC reports idle 10 minutes after its last input; the phone went to the background 3 minutes ago.
            idleSince(pc, clock.now - 10 * 60_000)
            idleSince(phone, clock.now - 3 * 60_000)
            assertEquals(away(x, clock.now - 3 * 60_000), presenceOf(x), "the latest input across the devices")
            assertEquals(clock.now - 3 * 60_000, memberView(y, sid, x).activeAtMs)
            idle(phone, false); presenceOf(x)
            // A device whose clock is an hour behind: what counts is how long ago, by its own clock.
            idleSince(phone, clock.now - 60 * 60_000 - 2 * 60_000, sentAtMs = clock.now - 60 * 60_000)
            assertEquals(away(x, clock.now - 2 * 60_000), presenceOf(x))
            idle(phone, false); presenceOf(x)
            // Never in the future, whatever a device says.
            idleSince(phone, clock.now + 60_000, sentAtMs = clock.now)
            assertEquals(away(x, clock.now), presenceOf(x))
            disconnect(pc, pcWs); disconnect(phone, phoneWs)
        }
    }
}
