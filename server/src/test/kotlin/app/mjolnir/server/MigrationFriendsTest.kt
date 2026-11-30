package app.mjolnir.server

import app.mjolnir.protocol.*
import io.ktor.client.call.body
import io.ktor.client.request.*
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import java.io.File
import java.sql.DriverManager
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class MigrationFriendsTest {
    private val many = RelayLimits(registrationsPerHourPerIp = 100)

    /** Makes the database at [url] look as if it came from before friends: the migration's flag is gone. */
    private fun forgetMigration(url: String) {
        DriverManager.getConnection(url).use { c -> c.createStatement().use { it.executeUpdate("DELETE FROM meta WHERE key='$FRIENDS_MIGRATION_KEY'") } }
    }

    private fun kindIn(url: String, chatId: String): String? = DriverManager.getConnection(url).use { c ->
        c.prepareStatement("SELECT kind FROM chats WHERE id=?").use {
            it.setString(1, chatId)
            it.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

    @Test fun privateChatsBecomeGroupDms() {
        val dir = createTempDirectory("mjolnir-pre-friends").toFile()
        val url = "jdbc:sqlite:${File(dir, "mjolnir.db").absolutePath}"
        val files = FileStorage(createTempDirectory("mjolnir-files").toFile())
        lateinit var ann: RegisterResponse; lateinit var bo: RegisterResponse; lateinit var cy: RegisterResponse; lateinit var di: RegisterResponse
        lateinit var spaceId: String; lateinit var tripId: String; lateinit var pairId: String; lateinit var generalId: String
        lateinit var before: ChatSync; lateinit var fileId: String
        val photo = ByteArray(300) { (it % 7).toByte() }

        // A relay from before friends: a server with a private chat of three, one of two, an open channel and pending invites.
        relayTest(limits = many, store = Store(url, dir), files = files) {
            ann = register("Ann"); bo = register("Bo"); cy = register("Cy"); di = register("Di")
            val space = store.createSpace(accountOf(ann), "Book Club", clock.now)
            spaceId = space.id
            listOf(bo, cy, di).forEach { store.addMember(space.id, accountOf(it), clock.now) }
            generalId = store.openChatsIn(space.id).single().id
            val trip = store.createChat(space.id, accountOf(ann), "Trip", clock.now)!!
            tripId = trip.id
            store.addChatMember(trip.id, accountOf(bo), clock.now)
            store.addChatMember(trip.id, accountOf(cy), clock.now)
            val pair = store.createChat(space.id, accountOf(bo), "Pair", clock.now)!!
            pairId = pair.id
            store.addChatMember(pair.id, accountOf(cy), clock.now)
            // Invites waiting for an answer: Di to Trip (by its owner), Di to Pair (by a member, waiting for approval).
            assertNotNull(store.createInvite(trip.id, accountOf(di), accountOf(ann), clock.now))
            assertNotNull(store.createInvite(pair.id, accountOf(di), accountOf(cy), clock.now))
            store.setMuted(trip.id, accountOf(cy), true)
            assertEquals(HttpStatusCode.Created, postIn(ann, trip.id, "hello all").status)
            val f = upload(bo, "map.jpg", photo, "image/jpeg")
            fileId = f.id
            val att = Attachment(f.id, AttachmentKind.IMAGE, "map.jpg", f.sizeBytes, "image/jpeg", 10, 10)
            assertEquals(HttpStatusCode.Created, postIn(bo, trip.id, "the map", listOf(att)).status)
            assertEquals(HttpStatusCode.Created, postIn(bo, pair.id, "psst").status)
            val rev = store.chat(trip.id)!!.rev
            for (d in listOf(ann, bo)) {
                client.post("/v1/chats/${trip.id}/read") { bearerAuth(d.token); contentType(ContentType.Application.Json); setBody(ReadRequest(rev)) }
            }
            client.post("/v1/chats/${trip.id}/seen") { bearerAuth(cy.token); contentType(ContentType.Application.Json); setBody(SeenRequest(rev)) }
            before = syncIn(ann, trip.id).body()
            assertEquals(3, before.receipts.size)
        }
        forgetMigration(url)

        // The same relay after the update.
        relayTest(limits = many, store = Store(url, dir), files = files) {
            // A copy of the database as it was was kept, written through a .tmp.
            val backup = File(dir, "mjolnir.pre-friends.db")
            assertTrue(backup.isFile)
            assertFalse(File(dir, "mjolnir.pre-friends.db.tmp").exists())
            assertEquals("PRIVATE", kindIn("jdbc:sqlite:${backup.absolutePath}", tripId))

            // Both private chats are group DMs now, named after their server, with no space, owner, category or lock.
            for ((id, name) in listOf(tripId to "Trip (from Book Club)", pairId to "Pair (from Book Club)")) {
                val chat = store.chat(id)!!
                assertEquals(ChatKind.GROUP_DM, chat.kind, name)
                assertEquals(name, chat.name)
                assertNull(chat.spaceId)
                assertEquals("", chat.ownerId)
                assertNull(chat.categoryId)
                assertNull(chat.access)
            }
            // A private chat of two is a group DM, not a DM.
            assertEquals(setOf(accountOf(bo), accountOf(cy)), store.chatMembers(pairId).map { it.id }.toSet())
            assertEquals(ChatKind.GROUP_DM, dmsOf(cy).single { it.id == pairId }.kind)
            // Members list them with their DMs; nobody else does.
            assertEquals(setOf(tripId, pairId), dmsOf(cy).map { it.id }.toSet())
            assertEquals(setOf(tripId), dmsOf(ann).map { it.id }.toSet())
            assertTrue(dmsOf(di).isEmpty())
            assertEquals("", dmsOf(ann).single().spaceId)
            // They left the server's chat list (its admin's too); its open channel stays.
            val listed = client.get("/v1/spaces/$spaceId/chats") { bearerAuth(ann.token) }.body<List<ChatSummary>>().map { it.id }
            assertEquals(listOf(generalId), listed)
            assertEquals(ChatKind.OPEN, store.chat(generalId)!!.kind)
            assertEquals(spaceId, store.chat(generalId)!!.spaceId)
            assertError(syncIn(ann, pairId), HttpStatusCode.NotFound, "not_found", "the space admin outside the chat")

            // Members, history, receipts and mute are as they were.
            val after = syncIn(ann, tripId).body<ChatSync>()
            assertEquals(before.members.map { it.deviceId }.toSet(), after.members.map { it.deviceId }.toSet())
            assertEquals(before.messages, after.messages)
            assertEquals(before.receipts.sortedBy { it.deviceId }, after.receipts.sortedBy { it.deviceId })
            assertEquals(before.rev, after.rev)
            assertTrue(store.isMuted(tripId, accountOf(cy)))
            assertEquals(listOf("psst"), syncIn(cy, pairId).body<ChatSync>().messages.mapNotNull { it.text })
            // The file still downloads for every member.
            for (d in listOf(ann, cy)) {
                val r = client.get("/v1/files/$fileId") { bearerAuth(d.token) }
                assertEquals(HttpStatusCode.OK, r.status)
                assertContentEquals(photo, r.readRawBytes())
            }
            assertEquals(HttpStatusCode.NotFound, client.get("/v1/files/$fileId") { bearerAuth(di.token) }.status)

            // The pending invites went.
            assertTrue(client.get("/v1/chat-invites") { bearerAuth(di.token) }.body<List<ChatInvite>>().isEmpty())
            assertEquals(0, store.inviteParties(tripId).size + store.inviteParties(pairId).size)

            // It works as a group DM: members write, rename and leave; members need not be friends.
            assertEquals(HttpStatusCode.Created, postIn(cy, tripId, "still here").status)
            assertEquals(HttpStatusCode.OK, renameChat(bo, tripId, "Trip").status)
            assertEquals(HttpStatusCode.NoContent, leave(ann, tripId).status)
            assertEquals(setOf(accountOf(bo), accountOf(cy)), store.chatMembers(tripId).map { it.id }.toSet())
        }
    }

    @Test fun backupOnceAndMigrationOnce() {
        val dir = createTempDirectory("mjolnir-friends-once").toFile()
        val url = "jdbc:sqlite:${File(dir, "mjolnir.db").absolutePath}"
        val backup = File(dir, "mjolnir.pre-friends.db")
        // A new database is never backed up, and is marked as migrated.
        val fresh = Store(url, dir)
        assertFalse(backup.exists())
        val space = fresh.createSpace("p1", "Book Club", 1)
        val trip = fresh.createChat(space.id, "p1", "Trip", 2)!!
        assertEquals(ChatKind.PRIVATE, Store(url, dir).chat(trip.id)!!.kind)
        assertFalse(backup.exists())

        // From before friends: one backup and one migration. A leftover .tmp from a killed start is replaced.
        forgetMigration(url)
        File(dir, "mjolnir.pre-friends.db.tmp").writeText("partial")
        val migrated = Store(url, dir)
        assertTrue(backup.isFile)
        assertFalse(File(dir, "mjolnir.pre-friends.db.tmp").exists())
        assertEquals("PRIVATE", kindIn("jdbc:sqlite:${backup.absolutePath}", trip.id))
        assertEquals(ChatKind.GROUP_DM, migrated.chat(trip.id)!!.kind)
        assertEquals("Trip (from Book Club)", migrated.chat(trip.id)!!.name)

        // Later starts neither back up nor migrate again.
        assertTrue(backup.delete())
        val later = migrated.createChat(space.id, "p1", "Later", 3)!!
        val again = Store(url, dir)
        assertFalse(backup.exists())
        assertEquals("Trip (from Book Club)", again.chat(trip.id)!!.name)
        assertEquals(ChatKind.PRIVATE, again.chat(later.id)!!.kind)
        assertEquals(space.id, again.chat(later.id)!!.spaceId)

        // An existing backup is never overwritten.
        backup.writeText("first")
        forgetMigration(url)
        Store(url, dir)
        assertEquals("first", backup.readText())

        // A database in memory migrates too (it has nothing to back up).
        val memory = Store("jdbc:sqlite::memory:")
        assertTrue(memory.privateChatsOf("p1").isEmpty())
    }
}
