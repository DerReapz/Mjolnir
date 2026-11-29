package app.mjolnir.server

import app.mjolnir.protocol.*
import io.ktor.client.call.body
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.*
import io.ktor.http.HttpStatusCode
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.*

/** Long enough for a reconnect under CI load; the "nothing yet" windows stay well inside it. */
private const val GRACE = 800L

/** A voice seat belongs to a person: one seat whichever device holds it, and the room limit counts people. */
class PeopleVoiceTest {
    private fun RelayTestScope.spaceOf(admin: RegisterResponse, vararg members: RegisterResponse): String {
        val s = store.createSpace(accountOf(admin), "Friends", clock.now)
        members.forEach { store.addMember(s.id, accountOf(it), clock.now) }
        return s.id
    }

    private fun RelayTestScope.lounge(spaceId: String): String = store.voiceRoomsIn(spaceId).single { it.name == "Lounge" }.id

    private suspend fun RelayTestScope.voice(d: RegisterResponse, roomId: String): DefaultClientWebSocketSession =
        client.webSocketSession("/v1/voice/$roomId") { bearerAuth(d.token) }

    /** Reads text frames until a roster of exactly the people [ids] arrives. */
    private suspend fun DefaultClientWebSocketSession.awaitRoster(vararg ids: String) {
        withTimeout(5_000) {
            while (true) {
                val f = incoming.receive() as? Frame.Text ?: continue
                if (MjolnirJson.decodeFromString(VoiceRoster.serializer(), f.readText()).participants == ids.toList()) return@withTimeout
            }
        }
    }

    private suspend fun DefaultClientWebSocketSession.nextFrameOrNull(ms: Long): Frame? = withTimeoutOrNull(ms) { incoming.receive() }

    private suspend fun DefaultClientWebSocketSession.nextBinary(): ByteArray = withTimeout(5_000) {
        var got: ByteArray? = null
        while (got == null) (incoming.receive() as? Frame.Binary)?.let { got = it.readBytes() }
        got!!
    }

    private suspend fun DefaultClientWebSocketSession.closedWith(): CloseReason? = withTimeout(5_000) { closeReason.await() }

    private fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

    private suspend fun EventReader.nextPresence(): RelayEvent.PresenceChanged {
        while (true) (next() as? RelayEvent.PresenceChanged)?.let { return it }
    }

    @Test fun secondDeviceMovesTheSeat() = relayTest(voiceGraceMs = GRACE) {
        val a = register("A")
        val pc = register("Sam", DeviceKind.PC); val phone = secondDevice(pc, "Sam's phone", DeviceKind.PHONE)
        val sid = spaceOf(a, pc)
        val lounge = lounge(sid)
        val pa = accountOf(a); val sam = accountOf(pc)
        val sa = voice(a, lounge); sa.awaitRoster(pa)
        val spc = voice(pc, lounge); spc.awaitRoster(pa, sam)
        sa.awaitRoster(pa, sam)
        val sphone = voice(phone, lounge); sphone.awaitRoster(pa, sam)
        assertEquals(CloseReason(4000, "moved"), spc.closedWith())
        assertEquals(listOf(pa, sam), deps.voice.participants(lounge))
        assertNull(sa.nextFrameOrNull(300)) // nothing changed for the others
        // The phone now speaks for the person, under the person's index.
        sphone.send(Frame.Binary(true, bytes(0, 1, 0x01)))
        assertContentEquals(bytes(1, 0, 1, 0x01), sa.nextBinary())
        // The PC's closed link starts no grace: the person is still seated after it.
        delay(GRACE + 400)
        assertEquals(listOf(pa, sam), deps.voice.participants(lounge))
        val room = client.get("/v1/spaces/$sid/voice-rooms") { bearerAuth(a.token) }.body<List<VoiceRoom>>().single { it.id == lounge }
        assertEquals(listOf(pa, sam), room.participants.map { it.deviceId })
        assertEquals(listOf("A", "Sam"), room.participants.map { it.name })
        sa.close(); sphone.close()
    }

    @Test fun secondDeviceJoiningAnotherRoomMovesTheSeat() = relayTest(voiceGraceMs = GRACE) {
        val a = register("A")
        val pc = register("PC", DeviceKind.PC); val phone = secondDevice(pc, "Phone", DeviceKind.PHONE)
        val sid = spaceOf(a, pc)
        val lounge = lounge(sid)
        val games = store.createVoiceRoom(sid, accountOf(a), "Games", clock.now)!!.id
        val pa = accountOf(a); val person = accountOf(pc)
        val sa = voice(a, lounge); sa.awaitRoster(pa)
        val spc = voice(pc, lounge); spc.awaitRoster(pa, person)
        sa.awaitRoster(pa, person)
        val sphone = voice(phone, games); sphone.awaitRoster(person)
        assertEquals(CloseReason(4000, "moved"), spc.closedWith())
        sa.awaitRoster(pa) // at once, not after the grace
        assertEquals(games, deps.voice.roomOf(person))
        assertEquals(listOf(pa), deps.voice.participants(lounge))
        assertEquals(listOf(person), deps.voice.participants(games))
        sa.close(); sphone.close()
    }

    @Test fun sameDeviceRejoinStillReplaced() = relayTest(voiceGraceMs = GRACE) {
        val pc = register("PC", DeviceKind.PC)
        val lounge = lounge(spaceOf(pc))
        val person = accountOf(pc)
        val first = voice(pc, lounge); first.awaitRoster(person)
        val second = voice(pc, lounge); second.awaitRoster(person)
        assertEquals(CloseReason(4000, "replaced"), first.closedWith())
        assertEquals(listOf(person), deps.voice.participants(lounge))
        second.close()
    }

    @Test fun roomLimitCountsPeople() = relayTest(voiceGraceMs = GRACE, limits = RelayLimits(registrationsPerHourPerIp = 20)) {
        val people = (1..8).map { register("P$it") }
        val ninth = register("P9")
        val phone = secondDevice(people[0], "Phone", DeviceKind.PHONE)
        val lounge = lounge(spaceOf(people[0], *people.drop(1).toTypedArray(), ninth))
        val ids = people.map { accountOf(it) }
        val sockets = people.mapIndexed { i, p -> voice(p, lounge).also { it.awaitRoster(*ids.take(i + 1).toTypedArray()) } }
        // A second device of a seated person may still move in: the room counts people.
        val sphone = voice(phone, lounge); sphone.awaitRoster(*ids.toTypedArray())
        assertEquals(CloseReason(4000, "moved"), sockets[0].closedWith())
        assertEquals(ids, deps.voice.participants(lounge))
        // A ninth person may not.
        assertEquals(CloseReason(4000, "room_full"), voice(ninth, lounge).closedWith())
        assertEquals(ids, deps.voice.participants(lounge))
        (sockets.drop(1) + sphone).forEach { it.close() }
    }

    @Test fun signOutDeviceFreesSeatAndUpdatesPresence() = relayTest(voiceGraceMs = 60_000, presenceGraceMs = 60_000) {
        val a = register("A")
        val pc = register("PC", DeviceKind.PC); val phone = secondDevice(pc, "Phone", DeviceKind.PHONE)
        val tablet = secondDevice(pc, "Tablet", DeviceKind.PHONE)
        val sid = spaceOf(a, pc)
        val lounge = lounge(sid)
        val pa = accountOf(a); val person = accountOf(pc)
        withEvents(a, presence = true) {
            val sa = voice(a, lounge); sa.awaitRoster(pa)
            // The PC is in voice and has no event socket: the voice link alone keeps the person online.
            val spc = voice(pc, lounge); spc.awaitRoster(pa, person)
            assertEquals(RelayEvent.PresenceChanged(person, true, null, lounge), nextPresence())
            val r = client.delete("/v1/accounts/me/devices/${pc.deviceId}") { bearerAuth(phone.token) }
            assertEquals(HttpStatusCode.NoContent, r.status)
            assertEquals(CloseReason(4000, "removed"), spc.closedWith())
            sa.awaitRoster(pa) // at once, though the voice grace is a minute
            assertNull(deps.voice.roomOf(person))
            val off = nextPresence()
            assertEquals(person, off.deviceId); assertFalse(off.online); assertNull(off.voiceRoomId)

            // A seat held through its grace (the link dropped) is freed too.
            val st = voice(tablet, lounge); st.awaitRoster(pa, person)
            sa.awaitRoster(pa, person)
            st.cancel()
            withTimeout(5_000) { while (deps.voice.linkOf(person) != null) delay(10) }
            assertEquals(lounge, deps.voice.roomOf(person)) // in its grace now
            assertEquals(HttpStatusCode.NoContent, client.delete("/v1/accounts/me/devices/${tablet.deviceId}") { bearerAuth(phone.token) }.status)
            sa.awaitRoster(pa)
            assertNull(deps.voice.roomOf(person))
            sa.close()
        }
    }

    /** The usual reset case: the person's only device has both an event socket and the seat. One offline, after the grace. */
    @Test fun signOutOfSocketAndSeatSendsOneOffline() = relayTest(voiceGraceMs = 60_000, presenceGraceMs = 1_000) {
        val a = register("A"); val pc = register("PC", DeviceKind.PC)
        val sid = spaceOf(a, pc)
        val lounge = lounge(sid)
        val person = accountOf(pc)
        withEvents(a, presence = true) { val ea = this
            withEvents(pc) {
                val spc = voice(pc, lounge); spc.awaitRoster(person)
                // Drain the online and in-voice reports.
                while (ea.nextOrNull(300) != null) Unit
                assertEquals(HttpStatusCode.NoContent, client.delete("/v1/accounts/me/devices/${pc.deviceId}") { bearerAuth(pc.token) }.status)
                assertEquals(CloseReason(4000, "removed"), spc.closedWith())
                assertNull(deps.voice.roomOf(person))
                // Within the grace the person is still shown online.
                val member = client.get("/v1/spaces") { bearerAuth(a.token) }.body<List<Space>>().single { it.id == sid }.members.single { it.deviceId == person }
                assertTrue(member.online)
            }
            val seen = mutableListOf<RelayEvent.PresenceChanged>()
            val until = System.currentTimeMillis() + 3_000
            while (System.currentTimeMillis() < until) {
                val e = ea.nextOrNull(until - System.currentTimeMillis()) ?: break
                if (e is RelayEvent.PresenceChanged) seen += e
            }
            val offline = seen.filter { !it.online }
            assertEquals(1, offline.size, "$seen")
            assertEquals(person, offline.single().deviceId)
            assertEquals(offline.single(), seen.last(), "nothing after the offline: $seen")
            assertTrue(seen.dropLast(1).all { it.online && it.voiceRoomId == null }, "$seen")
        }
    }

    /** A voice socket let in just before its device was signed out keeps no seat. */
    @Test fun signOutDuringVoiceJoinKeepsNoSeat() = relayTest(voiceGraceMs = 60_000) {
        val a = register("A")
        val pc = register("PC", DeviceKind.PC); val phone = secondDevice(pc, "Phone", DeviceKind.PHONE)
        val sid = spaceOf(a, pc)
        val lounge = lounge(sid)
        val pa = accountOf(a); val person = accountOf(pc)
        val sa = voice(a, lounge); sa.awaitRoster(pa)
        // The sign-out commits after the socket was authenticated and after its join.
        deps.voice.afterJoin = { _, device -> if (device == pc.deviceId) store.removeDevice(device) }
        val spc = voice(pc, lounge)
        assertEquals(CloseReason(4000, "removed"), spc.closedWith())
        assertNull(deps.voice.roomOf(person))
        assertEquals(listOf(pa), deps.voice.participants(lounge))
        // The person's other device still joins normally.
        val sphone = voice(phone, lounge); sphone.awaitRoster(pa, person)
        sa.close(); sphone.close()
    }

    @Test fun leavingSpaceKicksThePersonsSeat() = relayTest(voiceGraceMs = 60_000) {
        val a = register("A")
        val pc = register("PC", DeviceKind.PC); val phone = secondDevice(pc, "Phone", DeviceKind.PHONE)
        val sid = spaceOf(a, pc)
        val lounge = lounge(sid)
        val pa = accountOf(a); val person = accountOf(pc)
        val sa = voice(a, lounge); sa.awaitRoster(pa)
        // The seat is on the phone; the admin removes the person.
        val sphone = voice(phone, lounge); sphone.awaitRoster(pa, person)
        sa.awaitRoster(pa, person)
        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/spaces/$sid/members/$person") { bearerAuth(a.token) }.status)
        assertEquals(CloseReason(4000, "removed"), sphone.closedWith())
        sa.awaitRoster(pa)
        assertNull(deps.voice.roomOf(person))
        // Back in, seated on the phone; leaving from the PC frees the seat the same way.
        store.addMember(sid, person, clock.now)
        val again = voice(phone, lounge); again.awaitRoster(pa, person)
        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/spaces/$sid/members/$person") { bearerAuth(pc.token) }.status)
        assertEquals(CloseReason(4000, "removed"), again.closedWith())
        sa.awaitRoster(pa)
        assertEquals(listOf(pa), deps.voice.participants(lounge))
        sa.close()
    }
}
