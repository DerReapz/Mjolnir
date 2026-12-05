package app.mjolnir.server

import app.mjolnir.protocol.*
import io.ktor.client.call.body
import io.ktor.client.request.*
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlin.test.*

/**
 * A DM grows into a group DM (owner decision, stage 2): either person adds a friend of theirs; the chat becomes a group
 * DM in place (same id, history, receipts and files) and group DM rules apply from then on. Every id is a person id.
 */
class DmGrowTest {
    private val many = RelayLimits(registrationsPerHourPerIp = 100)

    private suspend fun RelayTestScope.read(d: RegisterResponse, chatId: String, rev: Long) =
        client.post("/v1/chats/$chatId/read") { bearerAuth(d.token); contentType(ContentType.Application.Json); setBody(ReadRequest(rev)) }

    @Test fun convertKeepsHistoryAndId() = relayTest(limits = many) {
        val a = register("Ann"); val b = register("Bo"); val c = register("Cy")
        befriend(a, b); befriend(a, c)
        val dm = dmWith(a, b)
        assertEquals(ChatKind.DM, dm.kind)
        val f = upload(b, "notes.txt", "hello".toByteArray(), "text/plain")
        postIn(a, dm.id, "one")
        val withFile = postIn(b, dm.id, "file", listOf(Attachment(f.id, AttachmentKind.FILE, f.name, f.sizeBytes, f.mimeType))).body<ChatMessage>()
        assertEquals(HttpStatusCode.NoContent, read(b, dm.id, withFile.rev).status)

        val grown = withEvents(b) {
            withEvents(c) {
                val r = addToGroup(a, dm.id, accountOf(c))
                assertEquals(HttpStatusCode.OK, r.status)
                val evC = next()
                assertTrue(evC is RelayEvent.ChatChanged && evC.chatId == dm.id, "added person hears: $evC")
                r.body<ChatSummary>()
            }.also {
                var ev = next()
                while (ev is RelayEvent.ChatChanged && ev.receipts.isNotEmpty()) ev = next() // receipt-only changes from before
                assertTrue(ev is RelayEvent.ChatChanged && ev.chatId == dm.id, "other DM person hears: $ev")
            }
        }
        assertEquals(dm.id, grown.id)
        assertEquals(ChatKind.GROUP_DM, grown.kind)
        assertEquals("", grown.name)
        assertEquals(ChatKind.GROUP_DM, dmsOf(b).single { it.id == dm.id }.kind)
        assertEquals(ChatKind.GROUP_DM, dmsOf(c).single { it.id == dm.id }.kind)

        // The same history (now readable by the newcomer), with the join recorded after it.
        val sync = syncIn(c, dm.id).body<ChatSync>()
        assertEquals(listOf("one", "file"), sync.messages.mapNotNull { it.text })
        assertEquals(ChatEvent.MemberJoined(accountOf(c)), sync.messages.last().event)
        assertEquals(ChatKind.GROUP_DM, sync.kind)
        assertEquals(setOf(a, b, c).map { accountOf(it) }.toSet(), sync.members.map { it.deviceId }.toSet())
        // Receipts kept: Bo's read marker is where it was.
        val bo = syncIn(a, dm.id).body<ChatSync>().receipts.single { it.deviceId == accountOf(b) }
        assertEquals(withFile.rev, bo.readRev)
        // Files kept: the attachment downloads, for the newcomer too.
        assertEquals(HttpStatusCode.OK, client.get("/v1/files/${f.id}") { bearerAuth(c.token) }.status)
        assertEquals(HttpStatusCode.OK, client.get("/v1/files/${f.id}") { bearerAuth(a.token) }.status)
    }

    @Test fun onlyFriendsOfAdder() = relayTest(limits = many) {
        val a = register("Ann"); val b = register("Bo"); val c = register("Cy"); val s = register("Stranger")
        befriend(a, b); befriend(a, c)
        val dm = dmWith(a, b)
        // Bo is not Cy's friend: Bo can't add Cy, though Ann could.
        assertError(addToGroup(b, dm.id, accountOf(c)), HttpStatusCode.Forbidden, "not_friends", "not the adder's friend")
        assertError(addToGroup(a, dm.id, accountOf(s)), HttpStatusCode.Forbidden, "not_friends", "stranger")
        assertError(addToGroup(a, dm.id, "nobody"), HttpStatusCode.Forbidden, "not_friends", "unknown")
        assertError(addToGroup(a, dm.id, accountOf(b)), HttpStatusCode.Conflict, "already_member", "the other DM person")
        assertError(addToGroup(a, dm.id, accountOf(a)), HttpStatusCode.Conflict, "already_member", "self")
        // Someone outside the DM can't grow it.
        befriend(s, c)
        assertError(addToGroup(s, dm.id, accountOf(c)), HttpStatusCode.NotFound, "not_found", "outsider")
        // Refusals left it a DM of two.
        val still = syncIn(a, dm.id).body<ChatSync>()
        assertEquals(2, still.members.size)
        assertEquals(ChatKind.DM, still.kind)
        assertEquals(ChatKind.DM, dmsOf(a).single().kind)
        assertEquals(HttpStatusCode.OK, addToGroup(a, dm.id, accountOf(c)).status)
    }

    @Test fun blockedRefused() = relayTest(limits = many) {
        val a = register("Ann"); val b = register("Bo"); val c = register("Cy")
        befriend(a, b); befriend(a, c); befriend(b, c)
        val dm = dmWith(a, b)
        // Cy blocked Ann: Ann can't add Cy (a block ends the friendship).
        block(c, accountOf(a))
        assertError(addToGroup(a, dm.id, accountOf(c)), HttpStatusCode.Forbidden, "not_friends", "added person blocked the adder")
        // A DM whose two people can't message each other (one blocked the other) doesn't grow, by either of them.
        unblock(c, accountOf(a)); befriend(a, c)
        block(a, accountOf(b))
        assertError(addToGroup(a, dm.id, accountOf(c)), HttpStatusCode.Forbidden, "not_friends", "blocker grows the DM")
        assertError(addToGroup(b, dm.id, accountOf(c)), HttpStatusCode.Forbidden, "not_friends", "blocked one grows the DM")
        // Merely unfriended: still a read-only DM, so still no growing.
        unblock(a, accountOf(b))
        assertError(addToGroup(b, dm.id, accountOf(c)), HttpStatusCode.Forbidden, "not_friends", "unfriended DM")
        assertEquals(ChatKind.DM, store.chat(dm.id)!!.kind)
        befriend(a, b)
        assertEquals(HttpStatusCode.OK, addToGroup(b, dm.id, accountOf(c)).status)
    }

    @Test fun groupRulesAfterConversion() = relayTest(limits = many) {
        val a = register("Ann"); val b = register("Bo"); val c = register("Cy"); val e = register("Ed")
        befriend(a, b); befriend(a, c); befriend(c, e)
        val dm = dmWith(a, b)
        addToGroup(a, dm.id, accountOf(c))
        // Cy adds a friend of theirs; Ed talks with people who aren't his friends.
        assertEquals(HttpStatusCode.OK, addToGroup(c, dm.id, accountOf(e)).status)
        assertEquals(HttpStatusCode.Created, postIn(e, dm.id, "hi").status)
        // Renamed by anyone; anyone leaves; members need no friendship to keep talking.
        assertEquals("Crew", renameChat(b, dm.id, "Crew").body<ChatSummary>().name)
        unfriend(a, accountOf(b))
        assertEquals(HttpStatusCode.Created, postIn(b, dm.id, "still in the group").status)
        assertEquals(HttpStatusCode.NoContent, leave(a, dm.id).status)
        assertError(syncIn(a, dm.id), HttpStatusCode.NotFound, "not_found", "after leaving")
        // Up to ten people.
        val more = (1..Limits.MAX_GROUP_DM_PEOPLE).map { register("F$it") }
        more.forEach { befriend(c, it) }
        val room = Limits.MAX_GROUP_DM_PEOPLE - syncIn(c, dm.id).body<ChatSync>().members.size
        more.take(room).forEach { assertEquals(HttpStatusCode.OK, addToGroup(c, dm.id, accountOf(it)).status) }
        assertError(addToGroup(c, dm.id, accountOf(more[room])), HttpStatusCode.Conflict, "group_full")
    }

    @Test fun newDmAfterConversionIsFresh() = relayTest(limits = many) {
        val a = register("Ann"); val b = register("Bo"); val c = register("Cy")
        befriend(a, b); befriend(a, c)
        val dm = dmWith(a, b)
        postIn(a, dm.id, "old")
        addToGroup(a, dm.id, accountOf(c))
        val r = openDm(b, accountOf(a))
        assertEquals(HttpStatusCode.Created, r.status)
        val fresh = r.body<ChatSummary>()
        assertNotEquals(dm.id, fresh.id)
        assertEquals(ChatKind.DM, fresh.kind)
        assertTrue(syncIn(a, fresh.id).body<ChatSync>().messages.isEmpty())
        assertEquals(fresh.id, dmWith(a, b).id)
        assertEquals(setOf(dm.id, fresh.id), dmsOf(a).map { it.id }.toSet())
        // The group keeps its history; the fresh DM is a DM of two.
        assertEquals(listOf("old"), syncIn(b, dm.id).body<ChatSync>().messages.mapNotNull { it.text })
        assertEquals(2, syncIn(b, fresh.id).body<ChatSync>().members.size)
    }
}
