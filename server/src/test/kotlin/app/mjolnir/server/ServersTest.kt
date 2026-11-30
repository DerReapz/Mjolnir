package app.mjolnir.server

import app.mjolnir.protocol.*
import io.ktor.client.call.body
import io.ktor.http.HttpStatusCode
import java.io.File
import java.sql.DriverManager
import kotlin.io.path.createTempDirectory
import kotlin.test.*
import kotlinx.coroutines.withTimeout

class ServersTest {
    private val t0 = 1_700_000_000_000L

    /** Turns a database written by this build back into one from before servers: no categories, roles or placement columns. */
    private fun makePreServers(db: File) {
        DriverManager.getConnection("jdbc:sqlite:$db").use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT name FROM sqlite_master WHERE type='index' AND tbl_name IN ('chats','voice_rooms','categories','roles','member_roles') AND sql IS NOT NULL").use { rs ->
                    buildList { while (rs.next()) add(rs.getString(1)) }
                }.forEach { st.executeUpdate("DROP INDEX $it") }
                st.executeUpdate("DROP TABLE categories")
                st.executeUpdate("DROP TABLE roles")
                st.executeUpdate("DROP TABLE member_roles")
                for (t in listOf("chats", "voice_rooms")) for (col in listOf("category_id", "position", "access_json")) {
                    st.executeUpdate("ALTER TABLE $t DROP COLUMN $col")
                }
            }
        }
    }

    @Test fun migrationPutsEverythingInGeneral() {
        val dir = createTempDirectory().toFile()
        val db = File(dir, "mjolnir.db")
        val before = Store("jdbc:sqlite:$db")
        val space = before.createSpace("admin1", "Old", t0)
        before.addMember(space.id, "bob1", t0)
        val privateChat = before.createChat(space.id, "bob1", "Trip", t0)!!
        val room = before.createVoiceRoom(space.id, "bob1", "Games", t0)!!
        val other = before.createSpace("carol1", "Other", t0)
        val pending = before.createPairing("admin1", "ABCD2345", t0, CodeKind.SPACE_INVITE, space.id)
        makePreServers(db)

        val backup = File(dir, "mjolnir.pre-servers.db")
        assertFalse(backup.exists())
        val s = Store("jdbc:sqlite:$db")
        assertTrue(backup.isFile, "backed up before migrating")
        assertFalse(File(dir, "mjolnir.pre-servers.db.tmp").exists())
        DriverManager.getConnection("jdbc:sqlite:$backup").use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT COUNT(*) FROM sqlite_master WHERE name='categories'").use { rs -> rs.next(); assertEquals(0, rs.getInt(1)) }
                st.executeQuery("SELECT COUNT(*) FROM chats").use { rs -> rs.next(); assertEquals(3, rs.getInt(1)) }
            }
        }
        for (sp in listOf(space, other)) {
            val cats = s.categoriesIn(sp.id)
            assertEquals(listOf("General"), cats.map { it.name }, sp.name)
            val general = cats.single().id
            val chats = s.chatsOf(sp.id, sp.adminId, isAdmin = true)
            assertTrue(chats.isNotEmpty())
            chats.forEach { assertEquals(general, it.categoryId, it.name) }
            s.voiceRoomsIn(sp.id).forEach { assertEquals(general, it.categoryId, it.name) }
            val roles = s.rolesIn(sp.id)
            assertEquals(listOf("admin", "everyone"), roles.map { it.builtIn })
            assertEquals(setOf(Permission.CREATE_INVITES), roles.single { it.builtIn == "everyone" }.permissions)
        }
        assertEquals(s.categoriesIn(space.id).single().id, s.chat(privateChat.id)!!.categoryId)
        assertEquals(s.categoriesIn(space.id).single().id, s.voiceRoom(room.id)!!.categoryId)
        // Old join codes are retired.
        assertNull(s.openPairingByCode(pending.code, t0 + 1))

        // A second start migrates nothing again and writes no new backup.
        backup.delete()
        val again = Store("jdbc:sqlite:$db")
        assertFalse(backup.exists())
        assertEquals(1, again.categoriesIn(space.id).size)
        assertEquals(2, again.rolesIn(space.id).size)
    }

    @Test fun newSpaceHasGeneralAdminEveryone() = relayTest {
        val a = register("A"); val b = register("B")
        val sid = spaceOf(a, b)
        val view = spaceAs(a, sid)
        assertEquals(listOf("General"), view.categories.map { it.name })
        val general = view.categories.single()
        assertEquals(0, general.position); assertNull(general.access)
        assertEquals(listOf("admin", "everyone"), view.roles.map { it.builtIn })
        val admin = view.roles[0]; val everyone = view.roles[1]
        assertEquals("Admin", admin.name); assertEquals("@everyone", everyone.name)
        assertEquals(Permission.entries.toSet(), admin.permissions)
        assertTrue(admin.showSeparately)
        assertEquals(setOf(Permission.CREATE_INVITES), everyone.permissions)
        assertTrue(admin.color in ROLE_COLORS && everyone.color in ROLE_COLORS)
        assertEquals(Permission.entries.toSet(), view.myPermissions)
        assertEquals(listOf(admin.id), view.memberRoles[accountOf(a)])
        assertEquals(setOf(Permission.CREATE_INVITES), spaceAs(b, sid).myPermissions)
        assertEquals(listOf("general"), chatsAs(b, sid).map { it.name })
        assertEquals(general.id, chatsAs(b, sid).single().categoryId)
        assertEquals(general.id, roomsAs(b, sid).single { it.name == "Lounge" }.categoryId)
    }

    @Test fun categoryCrud() = relayTest {
        val a = register("A"); val b = register("B"); val outsider = register("O")
        val sid = spaceOf(a, b)
        val general = spaceAs(a, sid).categories.single()
        assertError(createCategory(b, sid, "Games"), HttpStatusCode.Forbidden, "missing_permission", "plain member")
        assertError(createCategory(outsider, sid, "Games"), HttpStatusCode.NotFound, "not_found", "outsider")
        assertError(createCategory(a, sid, " "), HttpStatusCode.BadRequest, "invalid_name", "blank")
        assertError(createCategory(a, sid, "x".repeat(41)), HttpStatusCode.BadRequest, "invalid_name", "too long")
        val games = newCategory(a, sid, "Games")
        assertEquals(1, games.position)
        assertEquals(listOf("General", "Games"), spaceAs(b, sid).categories.map { it.name })

        // Rename and move to the top.
        val r = jsonCall(a, "PATCH", "/v1/spaces/$sid/categories/${games.id}", """{"name":"Play","position":0}""")
        assertEquals(HttpStatusCode.OK, r.status)
        assertEquals(listOf("Play" to 0, "General" to 1), spaceAs(b, sid).categories.map { it.name to it.position })
        assertError(jsonCall(b, "PATCH", "/v1/spaces/$sid/categories/${games.id}", """{"name":"No"}"""), HttpStatusCode.Forbidden, "missing_permission")

        // A new channel goes to the first category unless told; it can name one and be moved.
        val first = newChannelIn(a, sid, "first")
        assertEquals(games.id, first.categoryId)
        val inGeneral = newChannelIn(a, sid, "talk", general.id)
        assertEquals(general.id, inGeneral.categoryId)
        assertEquals(HttpStatusCode.OK, placement(a, "chats", first.id, """{"categoryId":"${general.id}","position":0}""").status)
        val listed = chatsAs(b, sid).filter { it.categoryId == general.id }.sortedBy { it.position }.map { it.name }
        assertEquals("first", listed.first())
        assertError(placement(b, "chats", first.id, """{"position":1}"""), HttpStatusCode.Forbidden, "missing_permission")
        assertError(placement(a, "chats", first.id, """{"categoryId":"nope"}"""), HttpStatusCode.BadRequest, "invalid_category")
        val room = newRoomIn(a, sid, "Hangout", games.id)
        assertEquals(games.id, room.categoryId)
        assertEquals(HttpStatusCode.OK, placement(a, "voice-rooms", room.id, """{"categoryId":"${general.id}"}""").status)
        assertEquals(general.id, roomsAs(b, sid).single { it.id == room.id }.categoryId)

        // Empty: it can go. A member with Manage channels can manage them too.
        assertEquals(HttpStatusCode.NoContent, jsonCall(a, "DELETE", "/v1/spaces/$sid/categories/${games.id}").status)
        assertEquals(listOf("General"), spaceAs(b, sid).categories.map { it.name })
        val mods = newRole(a, sid, "Mods", Permission.MANAGE_CHANNELS)
        grant(a, sid, b, mods.id)
        val bs = newCategory(b, sid, "B's")
        assertEquals(HttpStatusCode.NoContent, jsonCall(b, "DELETE", "/v1/spaces/$sid/categories/${bs.id}").status)
        assertError(jsonCall(a, "DELETE", "/v1/spaces/$sid/categories/${bs.id}"), HttpStatusCode.NotFound, "not_found")
    }

    @Test fun cantDeleteNonEmptyCategory() = relayTest {
        val a = register("A")
        val sid = spaceOf(a)
        val general = spaceAs(a, sid).categories.single()
        assertError(jsonCall(a, "DELETE", "/v1/spaces/$sid/categories/${general.id}"), HttpStatusCode.Conflict, "category_not_empty")
        // Only a voice room left in it: still not empty.
        val games = newCategory(a, sid, "Games")
        val room = newRoomIn(a, sid, "Hangout", games.id)
        assertError(jsonCall(a, "DELETE", "/v1/spaces/$sid/categories/${games.id}"), HttpStatusCode.Conflict, "category_not_empty")
        assertEquals(HttpStatusCode.OK, placement(a, "voice-rooms", room.id, """{"categoryId":"${general.id}"}""").status)
        assertEquals(HttpStatusCode.NoContent, jsonCall(a, "DELETE", "/v1/spaces/$sid/categories/${games.id}").status)
    }

    @Test fun roleCrudAndOrder() = relayTest {
        val a = register("A"); val b = register("B")
        val sid = spaceOf(a, b)
        assertError(createRole(b, sid, "Mods"), HttpStatusCode.Forbidden, "missing_permission")
        assertError(createRole(a, sid, "Mods", color = "beige"), HttpStatusCode.BadRequest, "invalid_color")
        assertError(createRole(a, sid, "x".repeat(33)), HttpStatusCode.BadRequest, "invalid_name")
        assertError(createRole(a, sid, " "), HttpStatusCode.BadRequest, "invalid_name")
        val mods = newRole(a, sid, "Mods", Permission.KICK_MEMBERS)
        val dnd = newRole(a, sid, "D&D", color = "purple")
        assertEquals(listOf("Admin", "Mods", "D&D", "@everyone"), spaceAs(b, sid).roles.map { it.name })
        assertEquals(listOf(0, 1, 2, 3), spaceAs(b, sid).roles.map { it.position })

        val r = jsonCall(a, "PATCH", "/v1/spaces/$sid/roles/${mods.id}", """{"name":"Moderators","color":"green","showSeparately":true}""")
        assertEquals(HttpStatusCode.OK, r.status)
        val edited = r.body<Role>()
        assertEquals("Moderators", edited.name); assertEquals("green", edited.color); assertTrue(edited.showSeparately)
        assertEquals(setOf(Permission.KICK_MEMBERS), edited.permissions)
        assertError(jsonCall(a, "PATCH", "/v1/spaces/$sid/roles/${mods.id}", """{"color":"beige"}"""), HttpStatusCode.BadRequest, "invalid_color")

        assertEquals(HttpStatusCode.OK, jsonCall(a, "PUT", "/v1/spaces/$sid/roles/order", """{"roleIds":["${dnd.id}","${mods.id}"]}""").status)
        assertEquals(listOf("Admin", "D&D", "Moderators", "@everyone"), spaceAs(b, sid).roles.map { it.name })
        assertError(jsonCall(a, "PUT", "/v1/spaces/$sid/roles/order", """{"roleIds":["${dnd.id}"]}"""), HttpStatusCode.BadRequest, "bad_order")

        grant(a, sid, b, mods.id, dnd.id)
        assertEquals(listOf(dnd.id, mods.id), spaceAs(a, sid).memberRoles[accountOf(b)])
        assertEquals(HttpStatusCode.NoContent, jsonCall(a, "DELETE", "/v1/spaces/$sid/roles/${dnd.id}").status)
        assertEquals(listOf(mods.id), spaceAs(a, sid).memberRoles[accountOf(b)])
        assertEquals(listOf("Admin", "Moderators", "@everyone"), spaceAs(b, sid).roles.map { it.name })

        val builtIns = spaceAs(a, sid).roles.filter { it.builtIn != null }
        builtIns.forEach { assertError(jsonCall(a, "DELETE", "/v1/spaces/$sid/roles/${it.id}"), HttpStatusCode.BadRequest, "built_in", it.name) }
        assertError(setRoles(a, sid, accountOf(b), builtIns.first().id), HttpStatusCode.BadRequest, "built_in")
        assertError(setRoles(a, sid, accountOf(b), "nope"), HttpStatusCode.BadRequest, "invalid_role")
    }

    @Test fun tooManyRoles() = relayTest {
        val a = register("A")
        val sid = spaceOf(a)
        repeat(Limits.MAX_ROLES_PER_SPACE - 2) { newRole(a, sid, "R$it") }
        assertEquals(Limits.MAX_ROLES_PER_SPACE, spaceAs(a, sid).roles.size)
        assertError(createRole(a, sid, "One more"), HttpStatusCode.Conflict, "too_many_roles")
    }

    @Test fun permissionsAreUnionOfRoles() = relayTest {
        val a = register("A"); val b = register("B")
        val sid = spaceOf(a, b)
        val chans = newRole(a, sid, "Chans", Permission.MANAGE_CHANNELS)
        val kick = newRole(a, sid, "Kick", Permission.KICK_MEMBERS)
        grant(a, sid, b, chans.id, kick.id)
        assertEquals(setOf(Permission.CREATE_INVITES, Permission.MANAGE_CHANNELS, Permission.KICK_MEMBERS), spaceAs(b, sid).myPermissions)
        val everyone = spaceAs(a, sid).roles.single { it.builtIn == "everyone" }
        assertEquals(HttpStatusCode.OK, jsonCall(a, "PATCH", "/v1/spaces/$sid/roles/${everyone.id}", """{"permissions":[]}""").status)
        assertEquals(setOf(Permission.MANAGE_CHANNELS, Permission.KICK_MEMBERS), spaceAs(b, sid).myPermissions)
        assertEquals(Permission.entries.toSet(), spaceAs(a, sid).myPermissions)
        assertEquals(deps.access.permissions(sid, accountOf(b)), spaceAs(b, sid).myPermissions)
        grant(a, sid, b)
        assertEquals(emptySet(), spaceAs(b, sid).myPermissions)
    }

    @Test fun hierarchyEnforced() = relayTest {
        val a = register("A"); val m = register("M"); val x = register("X"); val p = register("P")
        val sid = spaceOf(a, m, x, p)
        val top = newRole(a, sid, "Top")
        val mod = newRole(a, sid, "Mod", Permission.MANAGE_ROLES)
        val helper = newRole(a, sid, "Helper")
        grant(a, sid, m, mod.id)
        grant(a, sid, p, mod.id)

        // Creating: allowed, but never with a permission the manager lacks.
        val made = createRole(m, sid, "Fresh").body<Role>()
        assertEquals(listOf("Admin", "Top", "Mod", "Helper", "Fresh", "@everyone"), spaceAs(a, sid).roles.map { it.name })
        assertError(createRole(m, sid, "Kickers", permissions = setOf(Permission.KICK_MEMBERS)), HttpStatusCode.Forbidden, "missing_permission")

        // Editing: only roles strictly below their own highest.
        assertError(jsonCall(m, "PATCH", "/v1/spaces/$sid/roles/${top.id}", """{"name":"T"}"""), HttpStatusCode.Forbidden, "hierarchy", "above")
        assertError(jsonCall(m, "PATCH", "/v1/spaces/$sid/roles/${mod.id}", """{"name":"M"}"""), HttpStatusCode.Forbidden, "hierarchy", "own")
        assertEquals(HttpStatusCode.OK, jsonCall(m, "PATCH", "/v1/spaces/$sid/roles/${helper.id}", """{"name":"Helpers"}""").status)
        assertError(jsonCall(m, "PATCH", "/v1/spaces/$sid/roles/${helper.id}", """{"permissions":["KICK_MEMBERS"]}"""), HttpStatusCode.Forbidden, "missing_permission")

        // Granting: never a role at or above their own.
        assertError(setRoles(m, sid, accountOf(x), top.id), HttpStatusCode.Forbidden, "hierarchy", "grant above")
        assertError(setRoles(m, sid, accountOf(x), mod.id), HttpStatusCode.Forbidden, "hierarchy", "grant own")
        assertEquals(HttpStatusCode.OK, setRoles(m, sid, accountOf(x), helper.id).status)
        assertEquals(listOf(helper.id), spaceAs(a, sid).memberRoles[accountOf(x)])
        // Nor touching someone whose highest role is at or above theirs.
        assertError(setRoles(m, sid, accountOf(p), mod.id, helper.id), HttpStatusCode.Forbidden, "hierarchy", "peer")
        assertError(setRoles(m, sid, accountOf(a), helper.id), HttpStatusCode.Forbidden, "hierarchy", "admin")

        // Ordering: roles below can be rearranged, nothing moves above them.
        assertError(jsonCall(m, "PUT", "/v1/spaces/$sid/roles/order", """{"roleIds":["${top.id}","${helper.id}","${mod.id}","${made.id}"]}"""), HttpStatusCode.Forbidden, "hierarchy")
        assertEquals(HttpStatusCode.OK, jsonCall(m, "PUT", "/v1/spaces/$sid/roles/order", """{"roleIds":["${top.id}","${mod.id}","${made.id}","${helper.id}"]}""").status)
        assertEquals(listOf("Admin", "Top", "Mod", "Fresh", "Helpers", "@everyone"), spaceAs(a, sid).roles.map { it.name })

        // Deleting: only below.
        assertError(jsonCall(m, "DELETE", "/v1/spaces/$sid/roles/${top.id}"), HttpStatusCode.Forbidden, "hierarchy")
        assertError(jsonCall(m, "DELETE", "/v1/spaces/$sid/roles/${mod.id}"), HttpStatusCode.Forbidden, "hierarchy")
        assertEquals(HttpStatusCode.NoContent, jsonCall(m, "DELETE", "/v1/spaces/$sid/roles/${helper.id}").status)

        // Losing Manage roles stops it all.
        grant(a, sid, m)
        assertError(createRole(m, sid, "Again"), HttpStatusCode.Forbidden, "missing_permission")
    }

    /** Ruling R-SR3: assigning a role can't hand out (or gain) a permission the manager lacks, even below them. */
    @Test fun assigningCantEscalate() = relayTest {
        val a = register("A"); val m = register("M"); val x = register("X")
        val sid = spaceOf(a, m, x)
        val mod = newRole(a, sid, "Mod", Permission.MANAGE_ROLES)
        val kickers = newRole(a, sid, "Kickers", Permission.KICK_MEMBERS) // made by the admin, below Mod
        val helper = newRole(a, sid, "Helper")
        grant(a, sid, m, mod.id)
        assertError(setRoles(m, sid, accountOf(m), mod.id, kickers.id), HttpStatusCode.Forbidden, "missing_permission", "self")
        assertError(setRoles(m, sid, accountOf(x), kickers.id), HttpStatusCode.Forbidden, "missing_permission", "someone else")
        assertNull(spaceAs(a, sid).memberRoles[accountOf(x)], "nothing changed")
        assertEquals(HttpStatusCode.OK, setRoles(m, sid, accountOf(x), helper.id).status, "a role with nothing they lack")
        // The admin may; and taking such a role away isn't handing anything out.
        grant(a, sid, x, kickers.id, helper.id)
        assertEquals(HttpStatusCode.OK, setRoles(m, sid, accountOf(x), helper.id).status)
        // With the permission themselves, they may give it.
        grant(a, sid, m, mod.id, kickers.id)
        assertEquals(HttpStatusCode.OK, setRoles(m, sid, accountOf(x), kickers.id).status)
    }

    @Test fun kickNeedsPermissionAndHierarchy() = relayTest {
        val a = register("A"); val k = register("K"); val peer = register("Peer"); val low = register("Low"); val plain = register("Plain")
        val sid = spaceOf(a, k, peer, low, plain)
        val kickers = newRole(a, sid, "Kickers", Permission.KICK_MEMBERS)
        val lower = newRole(a, sid, "Lower")
        grant(a, sid, k, kickers.id); grant(a, sid, peer, kickers.id); grant(a, sid, low, lower.id)

        assertError(kick(plain, sid, accountOf(low)), HttpStatusCode.Forbidden, "missing_permission")
        assertError(kick(k, sid, accountOf(peer)), HttpStatusCode.Forbidden, "hierarchy", "same role")
        assertError(kick(k, sid, accountOf(a)), HttpStatusCode.Forbidden, "hierarchy", "the admin")
        assertEquals(HttpStatusCode.NoContent, kick(k, sid, accountOf(low)).status)
        assertEquals(HttpStatusCode.NoContent, kick(k, sid, accountOf(plain)).status)
        assertEquals(setOf(accountOf(a), accountOf(k), accountOf(peer)), store.members(sid).map { it.id }.toSet())
        // Leaving needs nothing; the admin may kick anyone below.
        assertEquals(HttpStatusCode.NoContent, kick(peer, sid, accountOf(peer)).status)
        assertEquals(HttpStatusCode.NoContent, kick(a, sid, accountOf(k)).status)
        assertEquals(listOf(accountOf(a)), store.members(sid).map { it.id })
    }
}

class ServerPermissionsTest {
    @Test fun creatingChannelsAndRoomsNeedsManageChannels() = relayTest {
        val a = register("A"); val b = register("B")
        val sid = spaceOf(a, b)
        fun channel(name: String) = MjolnirJson.encodeToString(CreateChatRequest.serializer(), CreateChatRequest(name))
        fun room(name: String) = MjolnirJson.encodeToString(CreateVoiceRoomRequest.serializer(), CreateVoiceRoomRequest(name))
        assertError(jsonCall(b, "POST", "/v1/spaces/$sid/channels", channel("mine")), HttpStatusCode.Forbidden, "missing_permission", "channel")
        assertError(jsonCall(b, "POST", "/v1/spaces/$sid/voice-rooms", room("Mine")), HttpStatusCode.Forbidden, "missing_permission", "room")
        assertEquals(listOf("general"), chatsAs(b, sid).map { it.name }, "nothing was made")
        assertEquals(listOf("Lounge"), roomsAs(b, sid).map { it.name })
        // A private chat stays open to every member until stage 2 moves them to group DMs.
        assertEquals(HttpStatusCode.Created, jsonCall(b, "POST", "/v1/spaces/$sid/chats", channel("trip")).status)
        // The admin always may; a member given Manage channels may.
        newChannelIn(a, sid, "news"); newRoomIn(a, sid, "Games")
        grant(a, sid, b, newRole(a, sid, "Builders", Permission.MANAGE_CHANNELS).id)
        newChannelIn(b, sid, "mine"); newRoomIn(b, sid, "Mine")
    }

    @Test fun deleteMessagesAndManageChannelsAct() = relayTest {
        val a = register("A"); val b = register("B"); val c = register("C")
        val sid = spaceOf(a, b, c)
        val general = chatsAs(a, sid).single { it.name == "general" }
        val msg = jsonCall(c, "POST", "/v1/chats/${general.id}/messages", """{"text":"hi"}""").body<ChatMessage>()
        assertError(jsonCall(b, "DELETE", "/v1/chats/${general.id}/messages/${msg.id}"), HttpStatusCode.Forbidden, "not_author")
        assertError(jsonCall(b, "PATCH", "/v1/chats/${general.id}", """{"name":"lobby"}"""), HttpStatusCode.Forbidden, "not_owner")
        val mods = newRole(a, sid, "Mods", Permission.DELETE_MESSAGES, Permission.MANAGE_CHANNELS)
        grant(a, sid, b, mods.id)
        assertEquals(HttpStatusCode.NoContent, jsonCall(b, "DELETE", "/v1/chats/${general.id}/messages/${msg.id}").status)
        // Ruling R-SR4: a moderator's delete says so; the admin's keeps its own label.
        suspend fun deleted(id: String) = jsonCall(c, "GET", "/v1/chats/${general.id}/sync").body<ChatSync>().messages.single { it.id == id }
        assertTrue(deleted(msg.id).deletedByModerator); assertFalse(deleted(msg.id).deletedByAdmin)
        val second = jsonCall(c, "POST", "/v1/chats/${general.id}/messages", """{"text":"again"}""").body<ChatMessage>()
        assertEquals(HttpStatusCode.NoContent, jsonCall(a, "DELETE", "/v1/chats/${general.id}/messages/${second.id}").status)
        assertTrue(deleted(second.id).deletedByAdmin); assertFalse(deleted(second.id).deletedByModerator)
        assertEquals(HttpStatusCode.OK, jsonCall(b, "PATCH", "/v1/chats/${general.id}", """{"name":"lobby"}""").status)
        val room = roomsAs(b, sid).single { it.name == "Lounge" }
        assertEquals(HttpStatusCode.OK, jsonCall(b, "PATCH", "/v1/voice-rooms/${room.id}", """{"name":"Hall"}""").status)
    }

    @Test fun handingOverAdminHidesLockedFromTheOldAdmin() = relayTest {
        val a = register("A"); val b = register("B")
        val sid = spaceOf(a, b)
        val chat = newChannelIn(a, sid, "secret")
        lock(a, "chats", chat.id) // nobody but the admin (and Manage channels)
        withEvents(a) {
            assertEquals(HttpStatusCode.OK, jsonCall(a, "POST", "/v1/spaces/$sid/admin", """{"deviceId":"${accountOf(b)}"}""").status)
            withTimeout(5_000) { while (true) { val e = next(); if (e is RelayEvent.ChatDeleted && e.chatId == chat.id) break } }
        }
        assertTrue(chatsAs(a, sid).none { it.id == chat.id })
        assertTrue(chatsAs(b, sid).any { it.id == chat.id })
    }
}
