package app.mjolnir.server

import app.mjolnir.protocol.*
import io.ktor.client.call.body
import io.ktor.client.request.*
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlin.test.*

class DmsTest {
    /** These tests make more accounts than one IP may by default. */
    private val many = RelayLimits(registrationsPerHourPerIp = 100)

    private suspend fun RelayTestScope.fileAttachment(d: RegisterResponse): Attachment {
        val f = upload(d, "notes.txt", "hello".toByteArray(), "text/plain")
        return Attachment(f.id, AttachmentKind.FILE, f.name, f.sizeBytes, f.mimeType)
    }

    @Test fun dmOnlyBetweenFriendsAndReused() = relayTest(limits = many) {
        val a = register("Ann"); val b = register("Bo"); val c = register("Cy")
        befriend(a, b)
        val r = openDm(a, accountOf(b))
        assertEquals(HttpStatusCode.Created, r.status)
        val dm = r.body<ChatSummary>()
        assertEquals(ChatKind.DM, dm.kind)
        assertEquals("", dm.name)
        assertEquals("", dm.spaceId)
        assertEquals("", dm.ownerId)
        assertTrue(dm.member)
        // The same DM, whoever opens it.
        val again = openDm(a, accountOf(b))
        assertEquals(HttpStatusCode.OK, again.status)
        assertEquals(dm.id, again.body<ChatSummary>().id)
        assertEquals(dm.id, dmWith(b, a).id)
        assertError(openDm(a, accountOf(c)), HttpStatusCode.Forbidden, "not_friends", "stranger")
        assertError(openDm(a, accountOf(a)), HttpStatusCode.Forbidden, "not_friends", "self")
        assertError(openDm(a, "nobody"), HttpStatusCode.Forbidden, "not_friends", "unknown")
        // Both list it; a stranger can't see it.
        assertEquals(listOf(dm.id), dmsOf(a).map { it.id })
        assertEquals(listOf(dm.id), dmsOf(b).map { it.id })
        assertTrue(dmsOf(c).isEmpty())
        assertError(syncIn(c, dm.id), HttpStatusCode.NotFound, "not_found", "stranger syncs")

        // The chat engine: send, event, sync with both members.
        withEvents(b) {
            val sent = postIn(a, dm.id, "hi Bo")
            assertEquals(HttpStatusCode.Created, sent.status)
            val ev = next()
            assertTrue(ev is RelayEvent.ChatChanged && ev.chatId == dm.id, "$ev")
        }
        val sync = syncIn(b, dm.id).body<ChatSync>()
        assertEquals(listOf("hi Bo"), sync.messages.mapNotNull { it.text })
        assertEquals(setOf(accountOf(a), accountOf(b)), sync.members.map { it.deviceId }.toSet())
        assertEquals("", sync.ownerId)
        // Attachments and edits work between friends.
        assertEquals(HttpStatusCode.Created, postIn(b, dm.id, "file", listOf(fileAttachment(b))).status)
        val mine = sync.messages.single()
        val edit = client.patch("/v1/chats/${dm.id}/messages/${mine.id}") {
            bearerAuth(a.token); contentType(ContentType.Application.Json); setBody(EditMessageRequest("hi Bo!"))
        }
        assertEquals(HttpStatusCode.OK, edit.status)

        // Unfriended and friends again: still the same DM, with its history.
        unfriend(a, accountOf(b))
        befriend(b, a)
        assertEquals(dm.id, dmWith(a, b).id)
        assertEquals(1, dmsOf(a).size)
    }

    @Test fun nonFriendsRefusedEverywhere() = relayTest(limits = many) {
        val a = register("Ann"); val b = register("Bo"); val c = register("Cy"); val d = register("Di")
        befriend(a, b); befriend(a, c); befriend(a, d)
        val dm = dmWith(a, b)
        val first = postIn(a, dm.id, "hello").body<ChatMessage>()
        unfriend(b, accountOf(a))
        // Opening, sending, editing and attaching are refused to both sides.
        assertError(openDm(a, accountOf(b)), HttpStatusCode.Forbidden, "not_friends", "open")
        assertError(openDm(b, accountOf(a)), HttpStatusCode.Forbidden, "not_friends", "open back")
        assertError(postIn(a, dm.id, "still?"), HttpStatusCode.Forbidden, "not_friends", "send")
        assertError(postIn(b, dm.id, "no"), HttpStatusCode.Forbidden, "not_friends", "send back")
        val edit = client.patch("/v1/chats/${dm.id}/messages/${first.id}") {
            bearerAuth(a.token); contentType(ContentType.Application.Json); setBody(EditMessageRequest("edited"))
        }
        assertError(edit, HttpStatusCode.Forbidden, "not_friends", "edit")
        assertError(postIn(b, dm.id, "file", listOf(fileAttachment(b))), HttpStatusCode.Forbidden, "not_friends", "attach")
        // A group DM can't be started with, or grown by, a non-friend.
        assertError(createGroupDm(c, listOf(a, b)), HttpStatusCode.Forbidden, "not_friends", "group with non-friend")
        assertError(createGroupDm(a, listOf(b, c)), HttpStatusCode.Forbidden, "not_friends", "group with ex-friend")
        val group = newGroupDm(a, c, d)
        assertError(addToGroup(c, group.id, accountOf(b)), HttpStatusCode.Forbidden, "not_friends", "member adds their non-friend")
        assertError(addToGroup(a, group.id, accountOf(b)), HttpStatusCode.Forbidden, "not_friends", "member adds an ex-friend")
        assertError(addToGroup(a, group.id, "nobody"), HttpStatusCode.Forbidden, "not_friends", "unknown person")
        // Someone outside it can't add anyone, nor see it.
        befriend(b, c)
        assertError(addToGroup(b, group.id, accountOf(c)), HttpStatusCode.NotFound, "not_found", "outsider adds")
        assertError(syncIn(b, group.id), HttpStatusCode.NotFound, "not_found", "outsider syncs")
        // An unfriended DM doesn't grow into a group DM (DmGrowTest has the rest).
        assertError(addToGroup(a, dm.id, accountOf(c)), HttpStatusCode.Forbidden, "not_friends", "grow an unfriended DM")
        assertEquals(2, syncIn(a, dm.id).body<ChatSync>().members.size)
    }

    @Test fun unfriendedDmReadableNotWritable() = relayTest(limits = many) {
        val a = register("Ann"); val b = register("Bo")
        befriend(a, b)
        val dm = dmWith(a, b)
        postIn(a, dm.id, "one"); postIn(b, dm.id, "two")
        unfriend(a, accountOf(b))
        for (who in listOf(a, b)) {
            val s = syncIn(who, dm.id)
            assertEquals(HttpStatusCode.OK, s.status)
            assertEquals(listOf("one", "two"), s.body<ChatSync>().messages.mapNotNull { it.text })
            assertTrue(dmsOf(who).any { it.id == dm.id }, "still listed")
            val read = client.post("/v1/chats/${dm.id}/read") { bearerAuth(who.token); contentType(ContentType.Application.Json); setBody(ReadRequest(10)) }
            assertEquals(HttpStatusCode.NoContent, read.status)
            assertError(postIn(who, dm.id, "x"), HttpStatusCode.Forbidden, "not_friends")
        }
        // A DM has no leave, rename, invites or owner.
        assertError(leave(a, dm.id), HttpStatusCode.Conflict, "not_for_dms", "leave")
        assertError(renameChat(a, dm.id, "Us"), HttpStatusCode.Conflict, "not_for_dms", "rename")
        val inv = client.post("/v1/chats/${dm.id}/invites") { bearerAuth(a.token); contentType(ContentType.Application.Json); setBody(InviteRequest(accountOf(b))) }
        assertError(inv, HttpStatusCode.Conflict, "not_for_dms", "invite")
        val owner = client.post("/v1/chats/${dm.id}/owner") { bearerAuth(a.token); contentType(ContentType.Application.Json); setBody(TransferOwnerRequest(accountOf(b))) }
        assertError(owner, HttpStatusCode.Conflict, "not_for_dms", "owner")
        assertError(client.delete("/v1/chats/${dm.id}") { bearerAuth(a.token) }.let { it }, HttpStatusCode.Conflict, "not_for_dms", "delete")
        befriend(b, a)
        assertEquals(HttpStatusCode.Created, postIn(b, dm.id, "back").status)
    }

    @Test fun groupDmCreateAddLeaveRename() = relayTest(limits = many) {
        val a = register("Ann"); val b = register("Bo"); val c = register("Cy"); val e = register("Ed")
        befriend(a, b); befriend(a, c); befriend(b, e)
        assertError(createGroupDm(a, listOf(b)), HttpStatusCode.BadRequest, "too_few_people", "two people")
        assertError(createGroupDm(a, listOf(b, b)), HttpStatusCode.BadRequest, "too_few_people", "duplicate")
        assertError(createGroupDm(a, listOf(b, c), name = "  "), HttpStatusCode.BadRequest, "invalid_name", "blank name")
        val g = withEvents(b) {
            val g = newGroupDm(a, b, c)
            val ev = next()
            assertTrue(ev is RelayEvent.ChatChanged && ev.chatId == g.id, "$ev")
            g
        }
        assertEquals(ChatKind.GROUP_DM, g.kind)
        assertEquals("", g.name)
        assertEquals("", g.spaceId)
        assertEquals("", g.ownerId)
        assertEquals(setOf(a, b, c).map { accountOf(it) }.toSet(), syncIn(c, g.id).body<ChatSync>().members.map { it.deviceId }.toSet())
        assertTrue(dmsOf(c).any { it.id == g.id })
        assertEquals("Trip", newGroupDm(a, b, c, name = "Trip").name)

        // Any member adds a friend of theirs; members need not be friends to talk.
        val added = addToGroup(b, g.id, accountOf(e))
        assertEquals(HttpStatusCode.OK, added.status)
        assertEquals(g.id, added.body<ChatSummary>().id)
        assertError(addToGroup(b, g.id, accountOf(e)), HttpStatusCode.Conflict, "already_member")
        val joined = syncIn(e, g.id).body<ChatSync>()
        assertTrue(joined.messages.any { it.event == ChatEvent.MemberJoined(accountOf(e)) })
        assertEquals(HttpStatusCode.Created, postIn(e, g.id, "hi all").status)
        assertEquals(HttpStatusCode.Created, postIn(c, g.id, "hi Ed").status)

        // Any member renames; an empty name goes back to none.
        val renamed = renameChat(c, g.id, "Crew")
        assertEquals(HttpStatusCode.OK, renamed.status)
        assertEquals("Crew", renamed.body<ChatSummary>().name)
        assertEquals("", renameChat(e, g.id, "").body<ChatSummary>().name)

        // Invites and owner don't apply; nobody removes someone else.
        val inv = client.post("/v1/chats/${g.id}/invites") { bearerAuth(a.token); contentType(ContentType.Application.Json); setBody(InviteRequest(accountOf(e))) }
        assertError(inv, HttpStatusCode.Conflict, "not_for_dms", "invite")
        assertError(leave(a, g.id, accountOf(c)), HttpStatusCode.Forbidden, "not_admin", "remove other")

        // Anyone leaves; the last one out deletes it.
        assertEquals(HttpStatusCode.NoContent, leave(a, g.id).status)
        assertError(syncIn(a, g.id), HttpStatusCode.NotFound, "not_found", "after leaving")
        assertTrue(dmsOf(a).none { it.id == g.id })
        assertEquals(HttpStatusCode.NoContent, leave(b, g.id).status)
        assertEquals(HttpStatusCode.NoContent, leave(c, g.id).status)
        withEvents(e) {
            assertEquals(HttpStatusCode.NoContent, leave(e, g.id).status)
            assertEquals(RelayEvent.ChatDeleted(g.id), next())
        }
        assertNull(store.chat(g.id))
    }

    @Test fun groupFull() = relayTest(limits = many) {
        val a = register("Ann")
        val friends = (1..Limits.MAX_GROUP_DM_PEOPLE).map { register("F$it") }
        friends.forEach { befriend(a, it) }
        assertError(createGroupDm(a, friends), HttpStatusCode.BadRequest, "group_full", "eleven people")
        val g = newGroupDm(a, *friends.dropLast(1).toTypedArray())
        assertEquals(Limits.MAX_GROUP_DM_PEOPLE, syncIn(a, g.id).body<ChatSync>().members.size)
        assertError(addToGroup(a, g.id, accountOf(friends.last())), HttpStatusCode.Conflict, "group_full")
        // Room again once someone leaves.
        leave(friends.first(), g.id)
        assertEquals(HttpStatusCode.OK, addToGroup(a, g.id, accountOf(friends.last())).status)
    }

    @Test fun serverRulesDontTouchDms() = relayTest(limits = many) {
        val admin = register("Admin"); val a = register("Ann"); val b = register("Bo"); val c = register("Cy"); val mod = register("Mod")
        val space = spaceOf(admin, a, b, c, mod)
        befriend(a, b); befriend(a, c)
        val dm = dmWith(a, b)
        val group = newGroupDm(a, b, c)
        val msg = postIn(a, dm.id, "private").body<ChatMessage>()
        postIn(a, group.id, "group")
        val modRole = newRole(admin, space, "Mods", Permission.DELETE_MESSAGES, Permission.KICK_MEMBERS, Permission.MANAGE_CHANNELS)
        grant(admin, space, mod, modRole.id)

        // Not in the space's lists, and nobody's space powers reach them.
        assertTrue(chatsAs(admin, space).none { it.id == dm.id || it.id == group.id })
        for (who in listOf(admin, mod)) {
            assertError(syncIn(who, dm.id), HttpStatusCode.NotFound, "not_found", "space power syncs")
            assertError(client.delete("/v1/chats/${dm.id}/messages/${msg.id}") { bearerAuth(who.token) }, HttpStatusCode.NotFound, "not_found", "moderator deletes")
            assertError(placement(who, "chats", dm.id, """{"position":0}"""), HttpStatusCode.NotFound, "not_found", "placement")
            assertError(leave(who, group.id, accountOf(c)), HttpStatusCode.NotFound, "not_found", "remove from group")
            assertError(client.post("/v1/chats/${group.id}/join") { bearerAuth(who.token) }, HttpStatusCode.NotFound, "not_found", "admin join")
        }

        // Locking every category and kicking someone leaves their DMs alone.
        val general = store.categoriesIn(space).first()
        assertEquals(HttpStatusCode.OK, lockCategory(admin, space, general.id, roleIds = listOf(modRole.id)).status)
        withEvents(a) {
            assertEquals(HttpStatusCode.NoContent, kick(mod, space, accountOf(a)).status)
            assertEquals(HttpStatusCode.NoContent, kick(admin, space, accountOf(c)).status)
            // Whatever the kick sends, it is never about the DMs.
            while (true) {
                val ev = nextOrNull(300) ?: break
                if (ev is RelayEvent.ChatDeleted) assertTrue(ev.chatId != dm.id && ev.chatId != group.id, "$ev")
                if (ev is RelayEvent.ChatChanged) assertTrue(ev.chatId != dm.id && ev.chatId != group.id, "$ev")
            }
        }
        assertEquals(setOf(dm.id, group.id), dmsOf(a).map { it.id }.toSet())
        assertEquals(HttpStatusCode.Created, postIn(a, dm.id, "after kick").status)
        assertEquals(HttpStatusCode.Created, postIn(b, dm.id, "still here").status)
        assertEquals(HttpStatusCode.Created, postIn(c, group.id, "me too").status)
        assertEquals(3, syncIn(b, group.id).body<ChatSync>().members.size)
        // Deleting the space doesn't touch them either.
        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/spaces/$space") { bearerAuth(admin.token) }.status)
        assertNotNull(store.chat(dm.id)); assertNotNull(store.chat(group.id))
        assertEquals(HttpStatusCode.Created, postIn(b, group.id, "fine").status)
    }

    @Test fun oldChatsTableTakesSpacelessChats() {
        val dir = kotlin.io.path.createTempDirectory("mjolnir-old-chats").toFile()
        val url = "jdbc:sqlite:${java.io.File(dir, "mjolnir.db").absolutePath}"
        java.sql.DriverManager.getConnection(url).use { c ->
            c.createStatement().use {
                it.executeUpdate("CREATE TABLE chats(id TEXT PRIMARY KEY, space_id TEXT NOT NULL, name TEXT NOT NULL, owner_id TEXT NOT NULL, created_at INTEGER NOT NULL, rev INTEGER NOT NULL DEFAULT 0)")
                it.executeUpdate("INSERT INTO chats VALUES('c1','s1','Trip','p1',5,7)")
            }
        }
        val store = Store(url, dir)
        val old = store.chat("c1")!!
        // The row was copied, then (a private chat) moved to a group DM by the friends migration; its space is gone, so
        // its name stays as it was.
        assertEquals(listOf(null, "Trip", ""), listOf(old.spaceId, old.name, old.ownerId))
        assertEquals(ChatKind.GROUP_DM, old.kind)
        assertEquals(7, old.rev)
        val (dm, created) = store.openDm("a", "b", 10)
        assertTrue(created)
        assertNull(store.chat(dm.id)!!.spaceId)
        assertEquals(dm.id, store.openDm("b", "a", 11).first.id)
        // A second start changes nothing.
        val again = Store(url, dir)
        assertEquals(old, again.chat("c1"))
        assertEquals(ChatKind.DM, again.chat(dm.id)!!.kind)
    }
}
