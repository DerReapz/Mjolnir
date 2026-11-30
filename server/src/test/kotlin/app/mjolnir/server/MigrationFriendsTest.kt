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

    /**
     * Turns a database written by this build into one exactly as v1.0.224 (the servers release, before friends) left it:
     * the `chats` table as that release defined it (`space_id NOT NULL`, its columns in that order, no `dm_key`), and no
     * `meta`, friendships, friend requests or blocks. With [preServers], also as from before servers (no categories, roles
     * or placement columns), like ServersTest's database.
     */
    private fun makeV1_0_224(db: File, preServers: Boolean) {
        DriverManager.getConnection("jdbc:sqlite:$db").use { c ->
            c.createStatement().use { st ->
                for (t in listOf("meta", "friendships", "friend_requests", "blocks")) st.executeUpdate("DROP TABLE $t")
                // v1.0.224's definition: created with six columns, the rest added one by one (in this order) on later starts.
                st.executeUpdate(
                    """CREATE TABLE chats_old(
                    id TEXT PRIMARY KEY,
                    space_id TEXT NOT NULL,
                    name TEXT NOT NULL,
                    owner_id TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    rev INTEGER NOT NULL DEFAULT 0)"""
                )
                st.executeUpdate("ALTER TABLE chats_old ADD COLUMN kind TEXT NOT NULL DEFAULT 'PRIVATE'")
                val placement = if (preServers) "" else ",category_id,position,access_json"
                if (!preServers) {
                    st.executeUpdate("ALTER TABLE chats_old ADD COLUMN category_id TEXT NULL")
                    st.executeUpdate("ALTER TABLE chats_old ADD COLUMN position INTEGER NOT NULL DEFAULT 0")
                    st.executeUpdate("ALTER TABLE chats_old ADD COLUMN access_json TEXT NULL")
                }
                val cols = "id,space_id,name,owner_id,created_at,rev,kind$placement"
                st.executeUpdate("INSERT INTO chats_old($cols) SELECT $cols FROM chats")
                st.executeUpdate("DROP TABLE chats")
                st.executeUpdate("ALTER TABLE chats_old RENAME TO chats")
                st.executeUpdate("CREATE INDEX chats_space ON chats(space_id)")
                if (preServers) {
                    st.executeQuery("SELECT name FROM sqlite_master WHERE type='index' AND tbl_name IN ('voice_rooms','categories','roles','member_roles') AND sql IS NOT NULL").use { rs ->
                        buildList { while (rs.next()) add(rs.getString(1)) }
                    }.forEach { st.executeUpdate("DROP INDEX $it") }
                    for (t in listOf("categories", "roles", "member_roles")) st.executeUpdate("DROP TABLE $t")
                    for (col in listOf("category_id", "position", "access_json")) st.executeUpdate("ALTER TABLE voice_rooms DROP COLUMN $col")
                }
            }
        }
    }

    /** `chats`' columns as (name, notnull) in order. */
    private fun chatColumns(db: File): List<Pair<String, Boolean>> = DriverManager.getConnection("jdbc:sqlite:$db").use { c ->
        c.createStatement().use { st ->
            st.executeQuery("PRAGMA table_info(chats)").use { rs -> buildList { while (rs.next()) add(rs.getString("name") to (rs.getInt("notnull") != 0)) } }
        }
    }

    private fun tables(db: File): Set<String> = DriverManager.getConnection("jdbc:sqlite:$db").use { c ->
        c.createStatement().use { st -> st.executeQuery("SELECT name FROM sqlite_master WHERE type='table'").use { rs -> buildSet { while (rs.next()) add(rs.getString(1)) } } }
    }

    /** Every table's schema and rows, for "a later start changed nothing". */
    private fun dump(db: File): List<String> = DriverManager.getConnection("jdbc:sqlite:$db").use { c ->
        c.createStatement().use { st ->
            val schema = st.executeQuery("SELECT type, name, sql FROM sqlite_master ORDER BY type, name").use { rs ->
                buildList { while (rs.next()) add("${rs.getString(1)} ${rs.getString(2)}: ${rs.getString(3)}") }
            }
            schema + schema.filter { it.startsWith("table ") }.map { it.removePrefix("table ").substringBefore(":") }.flatMap { t ->
                st.executeQuery("SELECT * FROM \"$t\"").use { rs ->
                    val n = rs.metaData.columnCount
                    buildList { while (rs.next()) add("$t " + (1..n).joinToString("|") { rs.getString(it) ?: "NULL" }) }.sorted()
                }
            }
        }
    }

    @Test fun upgradeFromV1_0_224() = upgradeFromOldRelay(preServers = false)

    @Test fun upgradeFromBeforeServers() = upgradeFromOldRelay(preServers = true)

    /**
     * Review Focus 3 end to end: the owner's relay database (v1.0.224 shape, or older) with real private chats, through
     * the backup, the `chats` rebuild and both migrations in one start; a second start changes nothing.
     */
    private fun upgradeFromOldRelay(preServers: Boolean) {
        val dir = createTempDirectory("mjolnir-v1-0-224").toFile()
        val db = File(dir, "mjolnir.db")
        val url = "jdbc:sqlite:${db.absolutePath}"
        val files = FileStorage(createTempDirectory("mjolnir-files").toFile())
        lateinit var ann: RegisterResponse; lateinit var bo: RegisterResponse; lateinit var cy: RegisterResponse; lateinit var di: RegisterResponse
        lateinit var spaceId: String; lateinit var tripId: String; lateinit var pairId: String; lateinit var generalId: String
        lateinit var before: ChatSync; lateinit var pairBefore: ChatSync; lateinit var generalBefore: ChatSync; lateinit var fileId: String
        val photo = ByteArray(300) { (it % 7).toByte() }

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
            assertNotNull(store.createInvite(trip.id, accountOf(di), accountOf(ann), clock.now))
            assertNotNull(store.createInvite(pair.id, accountOf(di), accountOf(cy), clock.now))
            store.setMuted(trip.id, accountOf(cy), true)
            assertEquals(HttpStatusCode.Created, postIn(ann, trip.id, "hello all").status)
            val f = upload(bo, "map.jpg", photo, "image/jpeg")
            fileId = f.id
            val att = Attachment(f.id, AttachmentKind.IMAGE, "map.jpg", f.sizeBytes, "image/jpeg", 10, 10)
            assertEquals(HttpStatusCode.Created, postIn(bo, trip.id, "the map", listOf(att)).status)
            assertEquals(HttpStatusCode.Created, postIn(bo, pair.id, "psst").status)
            assertEquals(HttpStatusCode.Created, postIn(di, generalId, "hi club").status)
            val rev = store.chat(trip.id)!!.rev
            for (d in listOf(ann, bo)) {
                client.post("/v1/chats/${trip.id}/read") { bearerAuth(d.token); contentType(ContentType.Application.Json); setBody(ReadRequest(rev)) }
            }
            client.post("/v1/chats/${trip.id}/seen") { bearerAuth(cy.token); contentType(ContentType.Application.Json); setBody(SeenRequest(rev)) }
            before = syncIn(ann, trip.id).body()
            pairBefore = syncIn(cy, pair.id).body()
            generalBefore = syncIn(di, generalId).body()
            assertEquals(3, before.receipts.size)
        }
        makeV1_0_224(db, preServers)
        // The fixture is the old shape: NOT NULL space_id, no dm_key, no migration flag, PRIVATE chats.
        val oldColumns = listOf("id", "space_id", "name", "owner_id", "created_at", "rev", "kind") +
            if (preServers) emptyList() else listOf("category_id", "position", "access_json")
        assertEquals(oldColumns, chatColumns(db).map { it.first })
        assertTrue(chatColumns(db).single { it.first == "space_id" }.second)
        assertFalse("meta" in tables(db))
        assertEquals("PRIVATE", kindIn(url, tripId))

        // The first start of this build.
        relayTest(limits = many, store = Store(url, dir), files = files) {
            // The backup was written first: the old shape, untouched.
            val backup = File(dir, "mjolnir.pre-friends.db")
            assertTrue(backup.isFile)
            assertFalse(File(dir, "mjolnir.pre-friends.db.tmp").exists())
            assertEquals(oldColumns, chatColumns(backup).map { it.first })
            assertTrue(chatColumns(backup).single { it.first == "space_id" }.second)
            assertFalse("meta" in tables(backup))
            assertEquals("PRIVATE", kindIn("jdbc:sqlite:${backup.absolutePath}", tripId))
            assertEquals("PRIVATE", kindIn("jdbc:sqlite:${backup.absolutePath}", pairId))
            assertEquals(preServers, File(dir, "mjolnir.pre-servers.db").isFile)

            // The table was rebuilt: space_id may be null now, every column there.
            assertFalse(chatColumns(db).single { it.first == "space_id" }.second)
            assertEquals(
                listOf("id", "space_id", "name", "owner_id", "created_at", "rev", "kind", "category_id", "position", "access_json", "dm_key"),
                chatColumns(db).map { it.first },
            )

            // Both private chats are group DMs, out of the server.
            for ((id, name) in listOf(tripId to "Trip (from Book Club)", pairId to "Pair (from Book Club)")) {
                val chat = store.chat(id)!!
                assertEquals(ChatKind.GROUP_DM, chat.kind, name)
                assertEquals(name, chat.name)
                assertNull(chat.spaceId)
                assertEquals("", chat.ownerId)
                assertNull(chat.categoryId)
                assertNull(chat.access)
            }
            assertEquals(setOf(accountOf(bo), accountOf(cy)), store.chatMembers(pairId).map { it.id }.toSet())
            assertEquals(setOf(tripId, pairId), dmsOf(cy).map { it.id }.toSet())
            assertEquals(setOf(tripId), dmsOf(ann).map { it.id }.toSet())
            assertTrue(dmsOf(di).isEmpty())
            // The server lists its open channel only, still in its General category, with its history.
            val listed = client.get("/v1/spaces/$spaceId/chats") { bearerAuth(ann.token) }.body<List<ChatSummary>>().map { it.id }
            assertEquals(listOf(generalId), listed)
            val general = store.chat(generalId)!!
            assertEquals(ChatKind.OPEN, general.kind)
            assertEquals(spaceId, general.spaceId)
            val categories = store.categoriesIn(spaceId)
            assertEquals(listOf("General"), categories.map { it.name })
            assertEquals(categories.single().id, general.categoryId)
            assertEquals(generalBefore.messages, syncIn(di, generalId).body<ChatSync>().messages)

            // Members, history, receipts, mute and the file are as they were.
            val after = syncIn(ann, tripId).body<ChatSync>()
            assertEquals(before.members.map { it.deviceId }.toSet(), after.members.map { it.deviceId }.toSet())
            assertEquals(before.messages, after.messages)
            assertEquals(before.receipts.sortedBy { it.deviceId }, after.receipts.sortedBy { it.deviceId })
            assertEquals(before.rev, after.rev)
            assertEquals(pairBefore.messages, syncIn(cy, pairId).body<ChatSync>().messages)
            assertTrue(store.isMuted(tripId, accountOf(cy)))
            for (d in listOf(ann, cy)) {
                val r = client.get("/v1/files/$fileId") { bearerAuth(d.token) }
                assertEquals(HttpStatusCode.OK, r.status)
                assertContentEquals(photo, r.readRawBytes())
            }
            assertEquals(HttpStatusCode.NotFound, client.get("/v1/files/$fileId") { bearerAuth(di.token) }.status)
            // The pending invites went.
            assertTrue(client.get("/v1/chat-invites") { bearerAuth(di.token) }.body<List<ChatInvite>>().isEmpty())
            assertEquals(0, store.inviteParties(tripId).size + store.inviteParties(pairId).size)
        }

        // A second start: no backup, no rebuild, no migration; nothing in the database changes.
        listOf("mjolnir.pre-friends.db", "mjolnir.pre-servers.db", "mjolnir.pre-accounts.db").forEach { File(dir, it).delete() }
        val settled = dump(db)
        Store(url, dir)
        assertEquals(settled, dump(db))
        assertFalse(File(dir, "mjolnir.pre-friends.db").exists())
        assertFalse(File(dir, "mjolnir.pre-servers.db").exists())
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
