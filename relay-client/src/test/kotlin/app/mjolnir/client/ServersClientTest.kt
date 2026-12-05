package app.mjolnir.client

import app.mjolnir.protocol.Access
import app.mjolnir.protocol.Account
import app.mjolnir.protocol.Category
import app.mjolnir.protocol.ChatKind
import app.mjolnir.protocol.ChatMessage
import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.CreateRoleRequest
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.Invite
import app.mjolnir.protocol.MjolnirJson
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.Permission
import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.Role
import app.mjolnir.protocol.Space
import app.mjolnir.protocol.UpdateRoleRequest
import app.mjolnir.protocol.VoiceRoom
import app.mjolnir.server.RelayDeps
import app.mjolnir.server.RelayLimits
import app.mjolnir.server.Store
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest

class ServersClientTest {
    private suspend fun refused(block: suspend () -> Unit): RelayException {
        try { block() } catch (e: RelayException) { return e }
        fail("expected the relay to refuse")
    }

    @Test fun callsAndErrors() = clientTest(
        RelayDeps(store = Store("jdbc:sqlite::memory:"), version = "1.0.0", limits = RelayLimits(invitesPerHourPerPerson = 1_000)),
    ) {
        val admin = newDevice("Admin", DeviceKind.PC)
        val dee = newDevice("Dee", DeviceKind.PHONE)
        val late = newDevice("Late", DeviceKind.PHONE)
        val space = admin.api.createSpace("Friends")
        val general = space.categories.single()
        val chat = admin.api.chats(space.id).single()
        val lounge = admin.api.voiceRooms(space.id).single()

        // Categories: create, move to the top, put the channel and the room in it.
        val games = admin.api.createCategory(space.id, "Games")
        assertEquals("Games", games.name)
        assertEquals(0, admin.api.updateCategory(space.id, games.id, position = 0).position)
        assertEquals("Tabletop", admin.api.updateCategory(space.id, games.id, name = "Tabletop").name)
        assertEquals(games.id, admin.api.placeChat(chat.id, categoryId = games.id).categoryId)
        assertEquals(games.id, admin.api.placeRoom(lounge.id, categoryId = games.id).categoryId)
        assertEquals(listOf(games.id, general.id), admin.api.spaces().single().categories.map { it.id })
        val notEmpty = refused { admin.api.deleteCategory(space.id, games.id) }
        assertEquals("category_not_empty", notEmpty.message)
        assertEquals(Messages.CATEGORY_NOT_EMPTY, Messages.serverError(notEmpty))

        // Roles: create, rename, order, assign, delete.
        val dnd = admin.api.createRole(space.id, CreateRoleRequest("D&D", "purple", showSeparately = true))
        val mods = admin.api.createRole(space.id, CreateRoleRequest("Mods", "teal", setOf(Permission.KICK_MEMBERS)))
        assertEquals("DnD", admin.api.updateRole(space.id, dnd.id, UpdateRoleRequest(name = "DnD")).name)
        val ordered = admin.api.orderRoles(space.id, listOf(dnd.id, mods.id))
        assertEquals(listOf("Admin", "DnD", "Mods", "@everyone"), ordered.map { it.name })
        admin.api.deleteRole(space.id, mods.id)

        // Lock the category to the role: a member without it doesn't see it, nor the channel and room in it.
        admin.api.updateCategory(space.id, games.id, access = AccessUpdate.Lock(Access(roleIds = listOf(dnd.id))))
        val invite = admin.api.createInvite(space.id, expiresInMinutes = 60, maxUses = 1)
        assertEquals(1, invite.maxUses)
        assertEquals(listOf(invite.code), admin.api.invites(space.id).map { it.code })
        assertEquals("http://localhost/i/${invite.code}", admin.api.inviteLink(invite.code))
        val joined = dee.api.joinServerInvite("http://localhost/i/${invite.code}")
        assertEquals(space.id, joined.id)
        assertEquals(listOf(general.id), joined.categories.map { it.id })
        assertTrue(dee.api.chats(space.id).isEmpty())
        val withRole = admin.api.setMemberRoles(space.id, dee.accountId, listOf(dnd.id))
        assertEquals(listOf(dnd.id), withRole.memberRoles[dee.accountId])
        assertEquals(listOf(games.id, general.id), dee.api.spaces().single().categories.map { it.id })
        assertEquals(listOf(chat.id), dee.api.chats(space.id).map { it.id })
        // Unlocking opens it again for everyone.
        admin.api.updateCategory(space.id, games.id, access = AccessUpdate.Unlock)
        assertEquals(null, admin.api.spaces().single().categories.first().access)

        // The invite was used up: the next person gets the copy.
        val expired = refused { late.api.joinServerInvite(invite.code) }
        assertEquals("invite_expired", expired.message)
        assertEquals("This invite has expired", Messages.serverError(expired))
        // A revoked one too.
        val second = dee.api.createInvite(space.id)
        assertEquals(listOf(second.code), dee.api.invites(space.id).map { it.code })
        admin.api.revokeInvite(second.code)
        assertEquals("This invite has expired", Messages.serverError(refused { late.api.joinServerInvite(second.code) }))
        assertEquals(Messages.NOT_AN_INVITE, Messages.serverError(refused { late.api.joinServerInvite("not a code") }))

        // At most 25 roles (Admin and @everyone count) and 50 active invites.
        repeat(22) { admin.api.createRole(space.id, CreateRoleRequest("R$it", "blue")) }
        val roles = refused { admin.api.createRole(space.id, CreateRoleRequest("One more", "blue")) }
        assertEquals("too_many_roles", roles.message)
        assertEquals(Messages.TOO_MANY_ROLES, Messages.serverError(roles))
        repeat(50) { admin.api.createInvite(space.id) }
        val invites = refused { admin.api.createInvite(space.id) }
        assertEquals("too_many_invites", invites.message)
        assertEquals(Messages.TOO_MANY_INVITES, Messages.serverError(invites))

        // Idle reports are taken (204).
        dee.api.setIdle(true)
        dee.api.setIdle(false)
    }

    // ---- permission rules (pure) ----

    private val adminRole = Role("r-admin", "Admin", "amber", 0, true, Permission.entries.toSet(), "admin")
    private val modRole = Role("r-mod", "Mods", "teal", 1, true, setOf(Permission.MANAGE_CHANNELS, Permission.MANAGE_ROLES, Permission.KICK_MEMBERS))
    private val dndRole = Role("r-dnd", "D&D", "purple", 2, true, emptySet())
    private val quietRole = Role("r-quiet", "Quiet", "green", 3, false, emptySet())
    private val everyone = Role("r-all", "@everyone", "blue", 4, false, setOf(Permission.CREATE_INVITES), "everyone")
    private val ann = Peer("ann", "Ann", DeviceKind.PC, online = true)
    private val mo = Peer("mo", "Mo", DeviceKind.PC, online = true)
    private val max = Peer("max", "Max", DeviceKind.PC, online = true)
    private val dee = Peer("dee", "Dee", DeviceKind.PHONE, online = true, away = true, activeAtMs = 1_000)
    private val zed = Peer("zed", "Zed", DeviceKind.PHONE, online = true)
    private val off = Peer("off", "Off", DeviceKind.PHONE, online = false, lastSeenMs = 5)

    /** The space as [viewer] sees it: its permissions are the viewer's. */
    private fun server(viewer: String, perms: Set<Permission>, everyoneRole: Role = everyone) = Space(
        "s1", "Friends", "ann", listOf(ann, mo, max, dee, zed, off),
        roles = listOf(adminRole, modRole, dndRole, quietRole, everyoneRole),
        myPermissions = perms,
        memberRoles = mapOf("ann" to listOf("r-admin"), "mo" to listOf("r-mod"), "max" to listOf("r-mod"), "dee" to listOf("r-dnd"), "zed" to listOf("r-quiet")),
    ).also { assertTrue(viewer.isNotEmpty()) }

    private val asAdmin = server("ann", Permission.entries.toSet())
    private val asMo = server("mo", modRole.permissions + Permission.CREATE_INVITES)
    private val asDee = server("dee", setOf(Permission.CREATE_INVITES))

    @Test fun lockSavesOnlyCurrentMembersAndRoles() {
        // "gone" left the server and "r-old" was deleted: the editor can't show them, so it can't send them either.
        val stale = AccessUpdate.Lock(Access(roleIds = listOf(modRole.id, "r-old"), personIds = listOf("dee", "gone")))
        assertEquals(AccessUpdate.Lock(Access(listOf(modRole.id), listOf("dee"))), stale.forMembersOf(asAdmin))
        // Nobody left on it (Ruling R-SR5): it stays locked, to the admin and Manage channels only; never opened up.
        assertEquals(AccessUpdate.Lock(Access()), AccessUpdate.Lock(Access(personIds = listOf("gone"))).forMembersOf(asAdmin))
        assertEquals(AccessUpdate.Unlock, AccessUpdate.Unlock.forMembersOf(asAdmin))
        assertEquals(AccessUpdate.Keep, AccessUpdate.Keep.forMembersOf(asAdmin))
    }

    /** Ruling R-SR5: Save never unlocks; only the explicit Unlock does. */
    @Test fun lockEditorSaveNeverUnlocks() {
        // A locked item saved with nothing ticked stays locked (an empty list), and so does an empty lock saved unchanged.
        assertEquals(AccessUpdate.Lock(Access()), lockEditorSave(asAdmin, Access(personIds = listOf("dee")), emptySet(), emptySet()))
        assertEquals(AccessUpdate.Lock(Access()), lockEditorSave(asAdmin, Access(), emptySet(), emptySet()))
        // The last person on it left: still locked.
        assertEquals(AccessUpdate.Lock(Access()), lockEditorSave(asAdmin, Access(personIds = listOf("gone")), emptySet(), setOf("gone")))
        // An open item saved with nothing ticked stays open: no change.
        assertEquals(AccessUpdate.Keep, lockEditorSave(asAdmin, null, emptySet(), emptySet()))
        assertEquals(AccessUpdate.Lock(Access(listOf(modRole.id), listOf("dee"))), lockEditorSave(asAdmin, null, setOf(modRole.id), setOf("dee", "gone")))
    }

    @Test fun rulesFollowPermissions() {
        assertTrue(Permissions.can(asMo, Permission.MANAGE_CHANNELS, "mo"))
        assertFalse(Permissions.can(asDee, Permission.MANAGE_CHANNELS, "dee"))
        // Ruling R-SR1: making channels and voice rooms needs Manage channels; a relay without roles lets any member.
        assertTrue(Permissions.canCreateChannels(asMo, "mo"))
        assertTrue(Permissions.canCreateChannels(asAdmin.copy(myPermissions = emptySet()), "ann"))
        assertFalse(Permissions.canCreateChannels(asDee, "dee"))
        assertTrue(Permissions.canCreateChannels(asDee.copy(roles = emptyList(), myPermissions = emptySet()), "dee"), "a relay before servers")
        // An older relay sends no permissions: the admin still may.
        assertTrue(Permissions.can(asAdmin.copy(myPermissions = emptySet()), Permission.KICK_MEMBERS, "ann"))

        val open = ChatSummary("c1", "s1", "Friends", "general", "ann", 1, 0, true, null, kind = ChatKind.OPEN)
        val private = open.copy(id = "c2", kind = ChatKind.PRIVATE)
        assertTrue(canManage(open, "mo", asMo))
        assertFalse(canManage(private, "mo", asMo))
        assertFalse(canManage(open, "dee", asDee))
        assertTrue(canManage(private, "ann", asAdmin))

        val byAnn = ChatMessage("m1", "c1", ann, 1, 0, null, false, false, "hi")
        assertFalse(canDeleteMessage(byAnn, "dee", asDee))
        assertTrue(canDeleteMessage(byAnn.copy(author = dee), "dee", asDee))
        assertTrue(canDeleteMessage(byAnn, "dee", asDee.copy(myPermissions = setOf(Permission.DELETE_MESSAGES))))

        val room = VoiceRoom("v1", "s1", "Lounge", "ann")
        assertTrue(canManageRoom(room, "mo", asMo))
        assertFalse(canManageRoom(room, "dee", asDee))
        assertTrue(canManageRoom(room.copy(creatorId = "dee"), "dee", asDee))

        // Kick and roles act only below the actor's highest role.
        assertTrue(Permissions.canKick(asMo, "mo", "dee"))
        assertFalse(Permissions.canKick(asMo, "mo", "max"), "same rank")
        assertFalse(Permissions.canKick(asMo, "mo", "ann"), "the admin")
        assertFalse(Permissions.canKick(asDee, "dee", "zed"), "no Kick members")
        assertTrue(Permissions.canKick(asAdmin, "ann", "mo"))
        assertEquals(listOf(dndRole, quietRole), Permissions.assignableRoles(asMo, "mo"))
        assertEquals(listOf(modRole, dndRole, quietRole), Permissions.assignableRoles(asAdmin, "ann"))
        assertTrue(Permissions.assignableRoles(asDee, "dee").isEmpty())
        // Ruling R-SR3: a role carrying a permission Mo lacks can't be given by Mo (only taken away), the admin always may.
        val deleters = dndRole.copy(id = "r-del", permissions = setOf(Permission.DELETE_MESSAGES))
        assertFalse(Permissions.canGive(asMo, "mo", deleters))
        assertTrue(Permissions.canGive(asMo, "mo", dndRole))
        assertTrue(Permissions.canGive(asAdmin, "ann", deleters))
        assertFalse(Permissions.canEditRole(asMo, "mo", modRole))
        assertTrue(Permissions.canEditRole(asMo, "mo", dndRole))
        assertFalse(Permissions.canEditRole(asAdmin, "ann", adminRole), "the Admin role never changes")
        assertTrue(Permissions.canSetRolesOf(asMo, "mo", "dee"))
        assertFalse(Permissions.canSetRolesOf(asMo, "mo", "max"))
        assertFalse(Permissions.canSetRolesOf(asAdmin, "ann", "ann"), "the admin's own roles are the Admin role")

        // Invites: your own, or any with Manage channels.
        val deeInvite = Invite("ABCDEFGH", "s1", dee, 0, null, null, 0)
        assertTrue(Permissions.canRevoke(asDee, "dee", deeInvite))
        assertFalse(Permissions.canRevoke(asDee, "dee", deeInvite.copy(createdBy = ann)))
        assertTrue(Permissions.canRevoke(asMo, "mo", deeInvite))

        // Server settings shows the tabs the viewer may use.
        val all = listOf(ServerSettingsTab.CATEGORIES, ServerSettingsTab.ROLES, ServerSettingsTab.INVITES, ServerSettingsTab.MEMBERS)
        assertEquals(all, serverSettingsTabs(asAdmin, "ann"))
        assertEquals(all, serverSettingsTabs(asMo, "mo"))
        assertEquals(listOf(ServerSettingsTab.INVITES), serverSettingsTabs(asDee, "dee"))
        assertEquals(emptyList(), serverSettingsTabs(server("dee", emptySet(), everyone.copy(permissions = emptySet())), "dee"))
        assertEquals(listOf("Categories", "Roles", "Invites", "Members"), all.map { it.label })
    }

    @Test fun categoriesInOrderWithLocks() {
        val general = Category("g", "General", 1)
        val tabletop = Category("t", "Tabletop", 0, Access(roleIds = listOf("r-dnd")))
        val space = asAdmin.copy(categories = listOf(general, tabletop))
        fun chat(id: String, cat: String?, pos: Int, access: Access? = null, name: String = id) =
            ChatSummary(id, "s1", "Friends", name, "ann", 1, 0, true, null, kind = ChatKind.OPEN, categoryId = cat, position = pos, access = access)
        val chats = listOf(chat("b", "g", 1), chat("a", "g", 0, Access(personIds = listOf("dee"))), chat("dnd", "t", 0), chat("old", null, 0))
        val rooms = listOf(VoiceRoom("v2", "s1", "Quiet", "ann", categoryId = "g", position = 1), VoiceRoom("v1", "s1", "Lounge", "ann", categoryId = "g"))
        val tree = categoryTree(space, chats, rooms)
        assertEquals(listOf("t", "g", null), tree.map { it.category?.id })
        assertEquals(listOf("a", "b"), tree[1].chats.map { it.id })
        assertEquals(listOf("v1", "v2"), tree[1].rooms.map { it.id })
        assertEquals(listOf("old"), tree[2].chats.map { it.id }, "anything without a known category comes last")
        assertTrue(tree[0].locked)
        assertFalse(tree[1].locked)
        assertTrue(isLocked(chats[2].access, tabletop), "a channel follows its category's lock")
        assertTrue(isLocked(chats[1].access, general))
        assertFalse(isLocked(null, general))
        assertEquals("Only D&D can see this channel.", lockedNote(space, tabletop.access!!))
        assertEquals("Only D&D, Dee can see this channel.", lockedNote(space, Access(listOf("r-dnd"), listOf("dee"))))
        // The voice controller groups rooms the same way.
        assertEquals(listOf("v1", "v2"), roomsByCategory(rooms)["g"]?.map { it.id })
    }

    @Test fun newChannelDialogChoicesAndHint() {
        val general = Category("g", "General", 1)
        val tabletop = Category("t", "Tabletop", 0, Access(roleIds = listOf("r-dnd")))
        val space = asAdmin.copy(categories = listOf(general, tabletop))
        // Text channel | Voice channel (voice only where the relay has it); never a private chat in a server.
        assertEquals(listOf(NewChannelKind.TEXT, NewChannelKind.VOICE), newChannelKinds(voiceSupported = true))
        assertEquals(listOf(NewChannelKind.TEXT), newChannelKinds(voiceSupported = false))
        assertEquals(listOf("Text channel", "Voice channel"), NewChannelKind.entries.map { it.label })
        assertEquals("New channel", Messages.NEW_CHANNEL); assertEquals("Channel name", Messages.CHANNEL_NAME)
        // Who will see it: everyone, or the lock of the category it goes in (the first one when none is picked).
        assertEquals("Everyone in Friends can see this channel.", newChannelHint(space, "g"))
        assertEquals("Only D&D can see this channel.", newChannelHint(space, "t"))
        assertEquals("Only D&D can see this channel.", newChannelHint(space, null))
        assertEquals("Everyone in Friends can see this channel.", newChannelHint(space.copy(categories = emptyList()), null))
    }

    @Test fun memberGroupsFollowRoles() {
        val presence = mapOf("zed" to Presence(online = false, lastSeenMs = 9))
        val groups = memberGroups(asAdmin, presence)
        assertEquals(listOf("ADMIN — 1", "MODS — 2", "D&D — 1", "ONLINE — 0", "OFFLINE — 2").filter { !it.endsWith("— 0") }, groups.map { it.title })
        assertEquals(listOf("ann"), groups[0].members.map { it.deviceId })
        assertEquals(listOf("max", "mo"), groups[1].members.map { it.deviceId }, "by name")
        assertEquals(listOf("dee"), groups[2].members.map { it.deviceId }, "away counts as online")
        assertEquals(listOf("off", "zed"), groups[3].members.map { it.deviceId }, "offline people show under Offline, whatever their roles")
        assertEquals("purple", memberColor(asAdmin, "dee"))
        assertEquals("amber", memberColor(asAdmin, "ann"))
        assertEquals("green", memberColor(asAdmin, "zed"), "a role not shown separately still colours the name")
        assertEquals(null, memberColor(asAdmin, "off"))
        assertEquals("Members · 4 online", Messages.membersOnline(4))
        // A relay without roles: the admin still heads the list.
        val plain = Space("s1", "Friends", "ann", listOf(ann, mo, off))
        assertEquals(listOf("ADMIN — 1", "ONLINE — 1", "OFFLINE — 1"), memberGroups(plain, emptyMap()).map { it.title })
    }

    @Test fun awayInPresence() = runTest {
        val now = 100 * 60_000L
        val tracker = PresenceTracker()
        tracker.seed(listOf(Space("s1", "Friends", "ann", listOf(dee.copy(activeAtMs = now - 3 * 60_000), off))))
        assertEquals(Presence(true, null, away = true, activeAtMs = now - 3 * 60_000), tracker.presence.value["dee"])
        tracker.onEvent(RelayEvent.PresenceChanged("dee", online = true, away = true, activeAtMs = now - 12 * 60_000))
        val shown = presenceDisplay(tracker.presence.value["dee"], now, ZoneOffset.UTC)
        assertEquals(PresenceDisplay(true, "Away · active 12m ago", away = true), shown)
        tracker.onEvent(RelayEvent.PresenceChanged("dee", online = true, voiceRoomId = "v1"))
        assertEquals(PresenceDisplay(true, Messages.ONLINE), presenceDisplay(tracker.presence.value["dee"], now, ZoneOffset.UTC))
        assertEquals("In voice: Lounge", memberLine(tracker.presence.value["dee"], now, ZoneOffset.UTC) { if (it == "v1") "Lounge" else null })
        assertEquals("Away · active 2h ago", Messages.away(now, now - 125 * 60_000))
        assertEquals("Away · active just now", Messages.away(now, now - 10_000))
        assertEquals("Away", Messages.away(now, null))

        // The idle reporter tells the relay on a change, and again after each reconnect while idle.
        val api = FakeRelayApi()
        var enabled = true
        val reporter = IdleReporter({ api }, this, enabled = { enabled })
        reporter.setIdle(true); advanceUntilIdle()
        reporter.setIdle(true); advanceUntilIdle()
        assertEquals(listOf(true), api.idleReports)
        reporter.onEvent(RelayEvent.Connected); advanceUntilIdle()
        assertEquals(listOf(true, true), api.idleReports, "a reconnected device counts as active until it says otherwise")
        reporter.setIdle(false); advanceUntilIdle()
        reporter.onEvent(RelayEvent.Connected); advanceUntilIdle()
        assertEquals(listOf(true, true, false), api.idleReports, "active after a reconnect needs no report")
        // A failed report is tried again at the next change or connect.
        api.failAllWith = RelayException(RelayErrorKind.NETWORK, "down")
        reporter.setIdle(true); advanceUntilIdle()
        api.failAllWith = null
        reporter.onEvent(RelayEvent.Connected); advanceUntilIdle()
        assertEquals(listOf(true, true, false, true), api.idleReports)
        // Without server features (device mode, an older relay) nothing is sent.
        enabled = false
        reporter.setIdle(false); advanceUntilIdle()
        assertEquals(4, api.idleReports.size)
    }

    @Test fun deviceModeOrV2RelayHidesServerFeatures() = runTest {
        fun http(body: String) = HttpClient(MockEngine { respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json")) })
        assertEquals(RelayMode.DEVICE, probeRelayMode(http("""{"version":"1.0.150"}"""), "https://r"))
        assertEquals(RelayMode.ACCOUNTS, probeRelayMode(http("""{"version":"1.0.200","protocol":2}"""), "https://r"))
        assertEquals(RelayMode.SERVERS, probeRelayMode(http("""{"version":"1.0.300","protocol":3}"""), "https://r"))
        assertEquals(RelayMode.FRIENDS, probeRelayMode(http("""{"version":"1.0.400","protocol":4}"""), "https://r")) // friends too (still servers)
        assertFalse(RelayMode.DEVICE.serverFeatures)
        assertFalse(RelayMode.ACCOUNTS.serverFeatures)
        assertTrue(RelayMode.SERVERS.serverFeatures)

        val sam = Account("acct-1", "sam", "Sam")
        val fake = FakeRelayApi().apply { relayMode = RelayMode.ACCOUNTS; account = sam }
        val tokens = MemoryTokenStore("tok", "dev-9", SavedSession(RelayMode.ACCOUNTS, sam))
        val c = AccountController(fake, tokens, this)
        c.refresh()
        assertEquals(AccountState.SignedIn(sam), c.state.value)
        assertFalse(c.serverFeatures.value, "a protocol 2 relay has accounts but no servers")
        fake.relayMode = RelayMode.SERVERS
        c.refresh()
        assertTrue(c.serverFeatures.value)
        assertEquals(RelayMode.SERVERS, tokens.session().mode, "remembered for a start while offline")
        assertTrue(AccountController(fake, tokens, this).serverFeatures.value)
        fake.relayMode = RelayMode.DEVICE
        c.refresh()
        assertEquals(AccountState.DeviceMode, c.state.value)
        assertFalse(c.serverFeatures.value)
        assertNotNull(tokens.session())
    }

    @Test fun joinCodeReadsTheOldReplyShape() = runTest {
        // A protocol-2 relay answers the invite route with the old 5-minute code: no spaceId, createdBy or uses.
        var body: String? = null
        val http = HttpClient(MockEngine { req ->
            body = String(req.body.toByteArray())
            respond("""{"code":"K7M2QX","expiresAtMs":1700000300000}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }) { installMjolnirDefaults() }
        val api = RelayClient(http, "https://r", "1.0.5", token = { "t" })
        assertEquals("K7M2QX", api.createJoinCode("space-1"))
        assertEquals("", body, "the old route takes no body")
        // A protocol-3 relay answers the same route with an Invite; only its code is read.
        val v3 = HttpClient(MockEngine {
            respond(
                """{"code":"ABCD2345","spaceId":"space-1","createdBy":{"deviceId":"p","name":"P","kind":"PC"},"uses":0,"maxUses":null,"expiresAtMs":null,"createdAtMs":1}""",
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }) { installMjolnirDefaults() }
        assertEquals("ABCD2345", RelayClient(v3, "https://r", "1.0.5", token = { "t" }).createJoinCode("space-1"))
    }

    /** Ruling R-SR2: an idle report carries the device's last input, again after each reconnect. */
    @Test fun idleReportCarriesLastInput() = runTest {
        val api = FakeRelayApi()
        val reporter = IdleReporter({ api }, this)
        reporter.setIdle(true, lastActiveAtMs = 1_000); advanceUntilIdle()
        reporter.onEvent(RelayEvent.Connected); advanceUntilIdle()
        assertEquals(listOf<Long?>(1_000, 1_000), api.idleLastActive, "the same last input after a reconnect")
        reporter.setIdle(false); advanceUntilIdle()
        assertEquals(listOf<Long?>(1_000, 1_000, null), api.idleLastActive)

        val bodies = mutableListOf<String>()
        val http = HttpClient(MockEngine { req ->
            bodies += String(req.body.toByteArray())
            respond("", io.ktor.http.HttpStatusCode.NoContent)
        }) { installMjolnirDefaults() }
        val client = RelayClient(http, "https://r", "1.0.5", token = { "t" })
        client.setIdle(true, lastActiveAtMs = 5_000)
        client.setIdle(false)
        val sent = MjolnirJson.decodeFromString(app.mjolnir.protocol.IdleRequest.serializer(), bodies[0])
        assertEquals(true, sent.idle); assertEquals(5_000, sent.lastActiveAtMs)
        assertNotNull(sent.sentAtMs, "with the device's clock, so the relay can allow for it being off")
        assertEquals(app.mjolnir.protocol.IdleRequest(false), MjolnirJson.decodeFromString(app.mjolnir.protocol.IdleRequest.serializer(), bodies[1]))
    }
}
