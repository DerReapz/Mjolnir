package app.mjolnir.server

import app.mjolnir.protocol.*
import io.ktor.client.call.body
import io.ktor.client.request.*
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.*

/** Item 3: personal pins. A person pins channels and voice channels of a server to its top, only for themselves. */
class SpacePinsTest {
    /** Admin A, members B and C of a space with channel `clips` and voice room `Table` (plus the defaults). */
    private class World(val a: RegisterResponse, val b: RegisterResponse, val c: RegisterResponse, val sid: String, val chat: ChatSummary, val room: VoiceRoom, val general: ChatSummary)

    private suspend fun RelayTestScope.world(): World {
        val a = register("A"); val b = register("B"); val c = register("C")
        val sid = spaceOf(a, b, c)
        val chat = newChannelIn(a, sid, "clips")
        val room = newRoomIn(a, sid, "Table")
        val general = chatsAs(a, sid).single { it.name == "general" }
        return World(a, b, c, sid, chat, room, general)
    }

    private suspend fun RelayTestScope.pinsResponse(d: RegisterResponse, sid: String): HttpResponse =
        client.get("/v1/spaces/$sid/pins") { bearerAuth(d.token) }

    private suspend fun RelayTestScope.pins(d: RegisterResponse, sid: String): List<String> {
        val r = pinsResponse(d, sid)
        check(r.status == HttpStatusCode.OK) { "pins ${r.status}" }
        return r.body<SpacePins>().ids
    }

    private suspend fun RelayTestScope.putPins(d: RegisterResponse, sid: String, vararg ids: String): HttpResponse =
        client.put("/v1/spaces/$sid/pins") { bearerAuth(d.token); contentType(ContentType.Application.Json); setBody(SpacePins(ids.toList())) }

    private suspend fun RelayTestScope.pinOk(d: RegisterResponse, sid: String, vararg ids: String): List<String> {
        val r = putPins(d, sid, *ids)
        check(r.status == HttpStatusCode.OK) { "put pins ${r.status}" }
        return r.body<SpacePins>().ids
    }

    @Test fun pinsRoundTripInOrder() = relayTest {
        val w = world()
        assertEquals(emptyList(), pins(w.b, w.sid))
        assertEquals(listOf(w.room.id, w.chat.id), pinOk(w.b, w.sid, w.room.id, w.chat.id))
        assertEquals(listOf(w.room.id, w.chat.id), pins(w.b, w.sid))
        assertEquals(listOf(w.chat.id, w.general.id, w.room.id), pinOk(w.b, w.sid, w.chat.id, w.general.id, w.room.id))
        assertEquals(listOf(w.chat.id, w.general.id, w.room.id), pins(w.b, w.sid))
        // The same person's other device sees the same pins: they follow the account.
        assertEquals(listOf(w.chat.id, w.general.id, w.room.id), pins(secondDevice(w.b), w.sid))
        assertEquals(emptyList(), pinOk(w.b, w.sid))
        assertEquals(emptyList(), pins(w.b, w.sid))
    }

    @Test fun pinsArePersonal() = relayTest {
        val w = world()
        pinOk(w.b, w.sid, w.chat.id)
        pinOk(w.c, w.sid, w.room.id)
        assertEquals(listOf(w.chat.id), pins(w.b, w.sid))
        assertEquals(listOf(w.room.id), pins(w.c, w.sid))
        assertEquals(emptyList(), pins(w.a, w.sid)) // not even the admin sees anyone else's
        // Someone outside the space has none to read or write.
        val stranger = register("Stranger")
        assertEquals(HttpStatusCode.NotFound, pinsResponse(stranger, w.sid).status)
        assertEquals(HttpStatusCode.NotFound, putPins(stranger, w.sid, w.chat.id).status)
        assertEquals(HttpStatusCode.NotFound, pinsResponse(w.b, "no-such-space").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/spaces/${w.sid}/pins").status)
    }

    @Test fun onlyWhatThePersonCanSeeIsPinned() = relayTest {
        val w = world()
        val crew = newRole(w.a, w.sid, "Crew")
        val secret = newChannelIn(w.a, w.sid, "secret")
        lock(w.a, "chats", secret.id, roleIds = listOf(crew.id))
        val hidden = newRoomIn(w.a, w.sid, "Hidden")
        lock(w.a, "voice-rooms", hidden.id, roleIds = listOf(crew.id))
        val other = spaceOf(w.b)
        val elsewhere = chatsAs(w.b, other).single { it.name == "general" }
        // Unknown ids, items B can't see, items of another space and repeats are left out; the rest keeps its order.
        assertEquals(
            listOf(w.room.id, w.chat.id),
            pinOk(w.b, w.sid, w.room.id, "nope", secret.id, hidden.id, elsewhere.id, w.chat.id, w.room.id),
        )
        assertEquals(listOf(w.room.id, w.chat.id), pins(w.b, w.sid))
        // The admin sees the locked ones, so may pin them.
        assertEquals(listOf(secret.id, hidden.id), pinOk(w.a, w.sid, secret.id, hidden.id))
        // Too many ids in one request.
        val many = (0..Limits.MAX_PINS_PER_SPACE).map { "x$it" }.toTypedArray()
        assertError(putPins(w.b, w.sid, *many), HttpStatusCode.BadRequest, "too_many_pins")
        assertEquals(listOf(w.room.id, w.chat.id), pins(w.b, w.sid))
    }

    @Test fun pinsSurviveARestart() {
        val db = File(createTempDirectory("pins-db").toFile(), "relay.db")
        val files = FileStorage(createTempDirectory("pins-files").toFile())
        lateinit var who: RegisterResponse
        lateinit var sid: String
        lateinit var ids: List<String>
        relayTest(store = Store("jdbc:sqlite:$db"), files = files) {
            val w = world()
            who = w.b; sid = w.sid
            ids = pinOk(w.b, w.sid, w.room.id, w.chat.id)
        }
        relayTest(store = Store("jdbc:sqlite:$db"), files = files) {
            assertEquals(ids, pins(who, sid))
        }
    }

    @Test fun deletingAChannelOrRoomUnpinsItAndTellsTheirDevices() = relayTest {
        val w = world()
        val bPc = secondDevice(w.b)
        pinOk(w.b, w.sid, w.chat.id, w.room.id, w.general.id)
        pinOk(w.c, w.sid, w.room.id)
        withEvents(bPc) {
            assertEquals(HttpStatusCode.NoContent, client.delete("/v1/chats/${w.chat.id}") { bearerAuth(w.a.token) }.status)
            assertEquals(RelayEvent.PinsChanged(w.sid, listOf(w.room.id, w.general.id)), nextPins())
            assertEquals(HttpStatusCode.NoContent, client.delete("/v1/voice-rooms/${w.room.id}") { bearerAuth(w.a.token) }.status)
            assertEquals(RelayEvent.PinsChanged(w.sid, listOf(w.general.id)), nextPins())
        }
        assertEquals(listOf(w.general.id), pins(w.b, w.sid))
        assertEquals(emptyList(), pins(w.c, w.sid))
    }

    @Test fun losingSightOfAnItemUnpinsItForGood() = relayTest {
        val w = world()
        val crew = newRole(w.a, w.sid, "Crew")
        grant(w.a, w.sid, w.c, crew.id)
        pinOk(w.b, w.sid, w.chat.id, w.room.id)
        pinOk(w.c, w.sid, w.chat.id, w.room.id)
        withEvents(w.b) {
            lock(w.a, "chats", w.chat.id, roleIds = listOf(crew.id))
            assertEquals(RelayEvent.PinsChanged(w.sid, listOf(w.room.id)), nextPins())
            lock(w.a, "voice-rooms", w.room.id, roleIds = listOf(crew.id))
            assertEquals(RelayEvent.PinsChanged(w.sid, emptyList()), nextPins())
        }
        assertEquals(emptyList(), pins(w.b, w.sid))
        assertEquals(listOf(w.chat.id, w.room.id), pins(w.c, w.sid)) // C still sees both
        // Unlocking again does not bring B's pins back: they were cleared, not hidden.
        assertEquals(HttpStatusCode.OK, placement(w.a, "chats", w.chat.id, UNLOCK_JSON).status)
        assertEquals(emptyList(), pins(w.b, w.sid))
        // Losing the role that let C see the room unpins it for C.
        assertEquals(HttpStatusCode.OK, setRoles(w.a, w.sid, accountOf(w.c)).status)
        assertEquals(listOf(w.chat.id), pins(w.c, w.sid))
    }

    @Test fun leavingOrBeingKickedClearsThePins() = relayTest {
        val w = world()
        pinOk(w.b, w.sid, w.chat.id)
        pinOk(w.c, w.sid, w.room.id)
        assertEquals(HttpStatusCode.NoContent, kick(w.b, w.sid, accountOf(w.b)).status) // B leaves
        assertEquals(HttpStatusCode.NoContent, kick(w.a, w.sid, accountOf(w.c)).status) // C is kicked
        assertTrue(store.pins(w.sid, accountOf(w.b)).isEmpty())
        assertTrue(store.pins(w.sid, accountOf(w.c)).isEmpty())
        joinSpace(w.a, w.sid, w.b)
        assertEquals(emptyList(), pins(w.b, w.sid))
        // Deleting the space leaves nothing behind.
        pinOk(w.a, w.sid, w.chat.id)
        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/spaces/${w.sid}") { bearerAuth(w.a.token) }.status)
        assertTrue(store.pins(w.sid, accountOf(w.a)).isEmpty())
    }

    @Test fun changesGoToThePersonsOwnDevicesOnly() = relayTest {
        val w = world()
        val bPc = secondDevice(w.b)
        withEvents(bPc) {
            pinOk(w.b, w.sid, w.room.id, w.chat.id)
            assertEquals(RelayEvent.PinsChanged(w.sid, listOf(w.room.id, w.chat.id)), nextPins())
        }
        withEvents(w.c) {
            pinOk(w.b, w.sid, w.chat.id)
            pinOk(w.c, w.sid, w.general.id)
            // C hears only of C's own change.
            assertEquals(RelayEvent.PinsChanged(w.sid, listOf(w.general.id)), nextPins())
        }
    }

    /** The next [RelayEvent.PinsChanged], skipping anything else (space and chat changes). */
    private suspend fun EventReader.nextPins(): RelayEvent.PinsChanged {
        while (true) { val e = next(); if (e is RelayEvent.PinsChanged) return e }
    }
}
