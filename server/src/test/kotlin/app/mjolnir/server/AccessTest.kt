package app.mjolnir.server

import app.mjolnir.protocol.*
import io.ktor.client.call.body
import io.ktor.client.request.*
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.websocket.close
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.test.*

class AccessTest {
    /** Admin A; B holds the D&D role; C holds nothing. `dnd` (an open channel) and the `Table` room are locked to D&D. */
    private class World(
        val a: RegisterResponse, val b: RegisterResponse, val c: RegisterResponse,
        val sid: String, val dnd: Role, val chat: ChatSummary, val room: VoiceRoom,
    )

    private suspend fun RelayTestScope.world(): World {
        val a = register("A"); val b = register("B"); val c = register("C")
        val sid = spaceOf(a, b, c)
        val dnd = newRole(a, sid, "D&D", color = "purple")
        grant(a, sid, b, dnd.id)
        val chat = newChannelIn(a, sid, "dnd")
        lock(a, "chats", chat.id, roleIds = listOf(dnd.id))
        val room = newRoomIn(a, sid, "Table")
        lock(a, "voice-rooms", room.id, roleIds = listOf(dnd.id))
        return World(a, b, c, sid, dnd, chat, room)
    }

    private suspend fun RelayTestScope.say(d: RegisterResponse, chatId: String, text: String, mentions: List<String> = emptyList(), att: List<Attachment> = emptyList()) =
        client.post("/v1/chats/$chatId/messages") {
            bearerAuth(d.token); contentType(ContentType.Application.Json); setBody(PostMessageRequest(text, mentions, att))
        }

    /** Reads events until every one of [wanted] has matched one; returns everything read. */
    private suspend fun EventReader.until(vararg wanted: (RelayEvent) -> Boolean): List<RelayEvent> {
        val left = wanted.toMutableList()
        val seen = mutableListOf<RelayEvent>()
        withTimeout(5_000) {
            while (left.isNotEmpty()) {
                val e = next()
                seen += e
                left.firstOrNull { it(e) }?.let { left.remove(it) }
            }
        }
        return seen
    }

    private fun RelayEvent.mentions(id: String): Boolean = when (this) {
        is RelayEvent.ChatChanged -> chatId == id
        is RelayEvent.ChatDeleted -> chatId == id
        is RelayEvent.VoiceRoomChanged -> room.id == id
        is RelayEvent.VoiceRoomDeleted -> roomId == id
        is RelayEvent.PresenceChanged -> voiceRoomId == id
        else -> false
    }

    @Test fun lockedChannelInvisibleOnEveryPath() { val push = RecordingPush(); relayTest(push = push) {
        val w = world()
        val general = chatsAs(w.a, w.sid).single { it.name == "general" }
        setPushToken(w.a, "a-token"); setPushToken(w.c, "c-token")

        // Listed only for those with access, with its lock.
        assertTrue(chatsAs(w.c, w.sid).none { it.id == w.chat.id })
        assertEquals(Access(listOf(w.dnd.id)), chatsAs(w.b, w.sid).single { it.id == w.chat.id }.access)
        assertTrue(roomsAs(w.c, w.sid).none { it.id == w.room.id })
        assertEquals(Access(listOf(w.dnd.id)), roomsAs(w.b, w.sid).single { it.id == w.room.id }.access)

        // Read and write: not found.
        val id = w.chat.id
        for ((method, path, body) in listOf(
            Triple("GET", "/v1/chats/$id/sync", null),
            Triple("POST", "/v1/chats/$id/messages", """{"text":"hi"}"""),
            Triple("POST", "/v1/chats/$id/read", """{"rev":1}"""),
            Triple("POST", "/v1/chats/$id/seen", """{"rev":1}"""),
            Triple("PUT", "/v1/chats/$id/mute", """{"muted":true}"""),
            Triple("PATCH", "/v1/chats/$id", """{"name":"x"}"""),
            Triple("DELETE", "/v1/chats/$id", null),
            Triple("PATCH", "/v1/chats/$id/placement", """{"position":0}"""),
            Triple("PATCH", "/v1/voice-rooms/${w.room.id}", """{"name":"x"}"""),
            Triple("PATCH", "/v1/voice-rooms/${w.room.id}/placement", """{"position":0}"""),
        )) assertError(jsonCall(w.c, method, path, body), HttpStatusCode.NotFound, "not_found", "$method $path")

        // Mentions: C can't be mentioned there.
        assertError(say(w.b, id, "hey", listOf(accountOf(w.c))), HttpStatusCode.BadRequest, "invalid_mention")

        withEvents(w.c, presence = true) {
            val file = upload(w.b, "map.png", ByteArray(50) { 3 }, "image/png")
            val att = Attachment(file.id, AttachmentKind.IMAGE, "map.png", 50, "image/png", 10, 10)
            assertEquals(HttpStatusCode.Created, say(w.b, id, "secret plans", listOf(accountOf(w.a)), listOf(att)).status)
            val ws = voiceSocket(w.b, w.room.id)
            awaitSeated(accountOf(w.b), w.room.id)
            // A sentinel C does see; everything before it has been delivered by then.
            assertEquals(HttpStatusCode.Created, say(w.a, general.id, "sentinel").status)
            val got = until({ it is RelayEvent.ChatChanged && it.chatId == general.id })
            assertTrue(got.none { it.mentions(id) || it.mentions(w.room.id) }, "C heard of the locked items: $got")

            // Files of the locked channel: not found for C, fine for the admin.
            assertEquals(HttpStatusCode.NotFound, client.get("/v1/files/${file.id}") { bearerAuth(w.c.token) }.status)
            assertEquals(HttpStatusCode.OK, client.get("/v1/files/${file.id}") { bearerAuth(w.a.token) }.status)

            // Presence: C's view of B has no voice room; the admin's has it.
            assertNull(spaceAs(w.c, w.sid).members.single { it.deviceId == accountOf(w.b) }.voiceRoomId)
            assertEquals(w.room.id, spaceAs(w.a, w.sid).members.single { it.deviceId == accountOf(w.b) }.voiceRoomId)

            // Voice join: not found, and C hears nothing about it.
            val mine = voiceSocket(w.c, w.room.id)
            assertEquals("not_found", withTimeout(5_000) { mine.closeReason.await() }?.message)
            assertNull(deps.voice.roomOf(accountOf(w.c)))
            ws.close(VOICE_LEAVE)
            withTimeout(5_000) { while (deps.voice.roomOf(accountOf(w.b)) != null) delay(10) }
            assertEquals(HttpStatusCode.Created, say(w.a, general.id, "sentinel 2").status)
            val more = until({ it is RelayEvent.ChatChanged && it.chatId == general.id })
            assertTrue(more.none { it.mentions(id) || it.mentions(w.room.id) }, "C heard of the locked items: $more")
        }

        // Push: the admin's phone rang for the locked post, C's never did (only the sentinels).
        withTimeout(5_000) { while ("a-token" !in push.pinged || push.pinged.count { it == "c-token" } < 2) delay(10) }
        delay(200)
        assertEquals(2, push.pinged.count { it == "c-token" }, "C rang only for the two sentinels")
        // Unread: nothing of it reaches C's list.
        assertTrue(chatsAs(w.c, w.sid).none { it.id == id })
    } }

    @Test fun leavingOrKickedDropsFromAccessLists() = relayTest {
        val a = register("A"); val b = register("B"); val c = register("C")
        val sid = spaceOf(a, b, c)
        val secret = newCategory(a, sid, "Secret")
        assertEquals(HttpStatusCode.OK, lockCategory(a, sid, secret.id, roleIds = emptyList(), personIds = listOf(accountOf(b), accountOf(c))).status)
        val chat = newChannelIn(a, sid, "plans")
        lock(a, "chats", chat.id, personIds = listOf(accountOf(b), accountOf(c)))
        val room = newRoomIn(a, sid, "Huddle")
        lock(a, "voice-rooms", room.id, personIds = listOf(accountOf(b)))

        assertEquals(HttpStatusCode.NoContent, kick(a, sid, accountOf(b)).status)
        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/spaces/$sid/members/${accountOf(c)}") { bearerAuth(c.token) }.status) // C leaves
        // Gone from every list: the locks stay (nobody else on them is opened up), but name nobody who left.
        val view = spaceAs(a, sid)
        assertEquals(Access(), view.categories.single { it.id == secret.id }.access)
        assertEquals(Access(), chatsAs(a, sid).single { it.id == chat.id }.access)
        assertEquals(Access(), roomsAs(a, sid).single { it.id == room.id }.access)
        // So the lock can be edited again as it now reads (the relay refuses people who aren't members).
        val read = chatsAs(a, sid).single { it.id == chat.id }.access!!
        assertEquals(HttpStatusCode.OK, placement(a, "chats", chat.id, """{"access":${accessJson(read.roleIds, read.personIds)}}""").status)

        // Coming back starts fresh: what the admin gave them before isn't restored.
        joinSpace(a, sid, b); joinSpace(a, sid, c)
        for (who in listOf(b, c)) {
            assertTrue(chatsAs(who, sid).none { it.id == chat.id }, "chat")
            assertTrue(roomsAs(who, sid).none { it.id == room.id }, "room")
            assertTrue(spaceAs(who, sid).categories.none { it.id == secret.id }, "category")
        }
    }

    @Test fun channelAccessOverridesCategory() = relayTest {
        val a = register("A"); val b = register("B"); val c = register("C"); val d = register("D")
        val sid = spaceOf(a, b, c, d)
        val x = newRole(a, sid, "X")
        grant(a, sid, b, x.id)
        val secret = newCategory(a, sid, "Secret")
        assertEquals(HttpStatusCode.OK, lockCategory(a, sid, secret.id, roleIds = listOf(x.id)).status)
        val plain = newChannelIn(a, sid, "plain", secret.id)
        val own = newChannelIn(a, sid, "own", secret.id)
        lock(a, "chats", own.id, personIds = listOf(accountOf(c)))
        val room = newRoomIn(a, sid, "r", secret.id)

        fun List<ChatSummary>.names() = filter { it.categoryId == secret.id }.map { it.name }.toSet()
        assertEquals(setOf("plain"), chatsAs(b, sid).names())
        assertEquals(setOf("own"), chatsAs(c, sid).names())
        assertEquals(emptySet(), chatsAs(d, sid).names())
        assertTrue(roomsAs(b, sid).any { it.id == room.id })
        assertTrue(roomsAs(c, sid).none { it.id == room.id })
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/chats/${plain.id}/sync") { bearerAuth(c.token) }.status)
        assertEquals(HttpStatusCode.OK, client.get("/v1/chats/${own.id}/sync") { bearerAuth(c.token) }.status)

        // The category is listed for whoever sees something in it (or it), with its lock; never for D.
        assertEquals(Access(listOf(x.id)), spaceAs(b, sid).categories.single { it.id == secret.id }.access)
        assertTrue(spaceAs(c, sid).categories.any { it.id == secret.id })
        assertTrue(spaceAs(d, sid).categories.none { it.id == secret.id })
        // A new chat can't be put in a category its maker can't see. Private chats, as only members with Manage channels
        // (who see every category) may make channels (Ruling R-SR1).
        suspend fun privateChat(who: RegisterResponse, json: String) = jsonCall(who, "POST", "/v1/spaces/$sid/chats", json)
        assertError(privateChat(d, """{"name":"sneaky","categoryId":"${secret.id}"}"""), HttpStatusCode.BadRequest, "invalid_category")
        // With the locked category first, D's new chat goes to the first one D can see.
        assertEquals(HttpStatusCode.OK, jsonCall(a, "PATCH", "/v1/spaces/$sid/categories/${secret.id}", """{"position":0}""").status)
        val general = spaceAs(d, sid).categories.single()
        assertEquals(general.id, privateChat(d, """{"name":"mine"}""").body<ChatSummary>().categoryId)
        assertEquals(secret.id, privateChat(b, """{"name":"theirs"}""").body<ChatSummary>().categoryId)
    }

    @Test fun manageChannelsSeesLocked() = relayTest {
        val w = world()
        val mc = newRole(w.a, w.sid, "Channels", Permission.MANAGE_CHANNELS)
        grant(w.a, w.sid, w.c, mc.id)
        assertTrue(chatsAs(w.c, w.sid).any { it.id == w.chat.id })
        assertTrue(roomsAs(w.c, w.sid).any { it.id == w.room.id })
        assertEquals(HttpStatusCode.OK, client.get("/v1/chats/${w.chat.id}/sync") { bearerAuth(w.c.token) }.status)
        val ws = voiceSocket(w.c, w.room.id)
        awaitSeated(accountOf(w.c), w.room.id)
        ws.close()
    }

    @Test fun adminSeesAll() = relayTest {
        val w = world()
        val secret = newCategory(w.a, w.sid, "Secret")
        lockCategory(w.a, w.sid, secret.id, roleIds = emptyList(), personIds = listOf(accountOf(w.b)))
        val hidden = newChannelIn(w.a, w.sid, "hidden", secret.id)
        lock(w.a, "chats", hidden.id) // locked to nobody
        assertTrue(chatsAs(w.a, w.sid).map { it.id }.containsAll(listOf(w.chat.id, hidden.id)))
        assertTrue(roomsAs(w.a, w.sid).any { it.id == w.room.id })
        assertTrue(spaceAs(w.a, w.sid).categories.any { it.id == secret.id })
        assertEquals(HttpStatusCode.OK, client.get("/v1/chats/${hidden.id}/sync") { bearerAuth(w.a.token) }.status)
        assertTrue(chatsAs(w.b, w.sid).none { it.id == hidden.id })
        val ws = voiceSocket(w.a, w.room.id)
        awaitSeated(accountOf(w.a), w.room.id)
        ws.close()
    }

    @Test fun losingAccessRemovesAndKicks() = relayTest {
        val w = world()
        withEvents(w.b) {
            val ws = voiceSocket(w.b, w.room.id)
            awaitSeated(accountOf(w.b), w.room.id)
            grant(w.a, w.sid, w.b) // the role goes
            until(
                { it is RelayEvent.ChatDeleted && it.chatId == w.chat.id },
                { it is RelayEvent.VoiceRoomDeleted && it.roomId == w.room.id },
            )
            assertEquals("removed", withTimeout(5_000) { ws.closeReason.await() }?.message)
            assertNull(deps.voice.roomOf(accountOf(w.b)))
        }
        assertTrue(chatsAs(w.b, w.sid).none { it.id == w.chat.id })
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/chats/${w.chat.id}/sync") { bearerAuth(w.b.token) }.status)

        // Leaving a person list.
        lock(w.a, "chats", w.chat.id, personIds = listOf(accountOf(w.c)))
        assertTrue(chatsAs(w.c, w.sid).any { it.id == w.chat.id })
        withEvents(w.c) {
            lock(w.a, "chats", w.chat.id, personIds = emptyList())
            until({ it is RelayEvent.ChatDeleted && it.chatId == w.chat.id })
        }

        // The role being deleted; only the people who lose access hear of it, and the others keep it.
        lock(w.a, "chats", w.chat.id, roleIds = listOf(w.dnd.id))
        grant(w.a, w.sid, w.b, w.dnd.id)
        withEvents(w.b) {
            assertEquals(HttpStatusCode.NoContent, jsonCall(w.a, "DELETE", "/v1/spaces/${w.sid}/roles/${w.dnd.id}").status)
            until({ it is RelayEvent.ChatDeleted && it.chatId == w.chat.id })
        }
        assertTrue(chatsAs(w.a, w.sid).any { it.id == w.chat.id })
    }

    @Test fun gainingAccessShowsLive() = relayTest {
        val w = world()
        withEvents(w.c) {
            grant(w.a, w.sid, w.c, w.dnd.id)
            until(
                { it is RelayEvent.ChatChanged && it.chatId == w.chat.id },
                { it is RelayEvent.VoiceRoomChanged && it.room.id == w.room.id },
            )
        }
        assertTrue(chatsAs(w.c, w.sid).any { it.id == w.chat.id })
        val ws = voiceSocket(w.c, w.room.id)
        awaitSeated(accountOf(w.c), w.room.id)
        ws.close()

        // Unlocking shows it to everyone.
        val other = register("D")
        store.addMember(w.sid, accountOf(other), clock.now)
        withEvents(other) {
            assertEquals(HttpStatusCode.OK, placement(w.a, "chats", w.chat.id, UNLOCK_JSON).status)
            until({ it is RelayEvent.ChatChanged && it.chatId == w.chat.id })
        }
        assertNull(chatsAs(other, w.sid).single { it.id == w.chat.id }.access)
    }
}
