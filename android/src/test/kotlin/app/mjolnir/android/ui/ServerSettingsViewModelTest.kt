package app.mjolnir.android.ui

import androidx.lifecycle.SavedStateHandle
import app.mjolnir.android.MainDispatcherRule
import app.mjolnir.android.PhoneIdle
import app.mjolnir.client.AccessUpdate
import app.mjolnir.client.ChatController
import app.mjolnir.client.ChatStore
import app.mjolnir.client.FakeRelayApi
import app.mjolnir.client.IdleReporter
import app.mjolnir.client.JsonFileStore
import app.mjolnir.client.Messages
import app.mjolnir.client.lockEditorSave
import app.mjolnir.client.canDeleteChannel
import app.mjolnir.client.canDeleteVoiceChannel
import app.mjolnir.client.Nicknames
import app.mjolnir.client.Presence
import app.mjolnir.client.ServerSettingsTab
import app.mjolnir.protocol.Access
import app.mjolnir.protocol.Category
import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.CreateRoleRequest
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.Permission
import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.Role
import app.mjolnir.protocol.Space
import app.mjolnir.protocol.VoiceRoom
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The phone's servers: categories in the chat list, locks, Server settings, joining by link, the member list and idle. */
@OptIn(ExperimentalCoroutinesApi::class)
class ServerSettingsViewModelTest {
    @get:Rule val main = MainDispatcherRule()
    @get:Rule val tmp = TemporaryFolder()

    private val now = 1_700_000_000_000L
    private val ann = Peer("ann", "Ann", DeviceKind.PC, online = true)
    private val dee = Peer("dee", "Dee", DeviceKind.PHONE, online = true, away = true, activeAtMs = now - 12 * 60_000)
    private val zed = Peer("zed", "Zed", DeviceKind.PC, online = true)
    private val off = Peer("off", "Off", DeviceKind.PHONE, online = false, lastSeenMs = now - 2 * 3_600_000)
    private val adminRole = Role("r-admin", "Admin", "amber", 0, true, Permission.entries.toSet(), "admin")
    private val dnd = Role("r-dnd", "D&D", "purple", 1, true, emptySet())
    private val everyone = Role("r-all", "@everyone", "blue", 2, false, setOf(Permission.CREATE_INVITES), "everyone")
    private val general = Category("g", "General", 1)
    private val tabletop = Category("t", "Tabletop", 0, Access(roleIds = listOf("r-dnd")))

    private val api = FakeRelayApi().apply { me = ann }
    private lateinit var nicknames: Nicknames
    private lateinit var controller: ChatController

    private fun server(perms: Set<Permission> = Permission.entries.toSet()) = Space(
        "s1", "Friends", "ann", listOf(ann, dee, zed, off),
        categories = listOf(general, tabletop), roles = listOf(adminRole, dnd, everyone), myPermissions = perms,
        memberRoles = mapOf("ann" to listOf("r-admin"), "dee" to listOf("r-dnd")),
    )

    private lateinit var generalChat: String
    private lateinit var campaign: String
    private lateinit var staff: String
    private val lounge = VoiceRoom("v1", "s1", "Lounge", "ann", categoryId = "g")
    private val table = VoiceRoom("v2", "s1", "Table", "ann", categoryId = "t")

    @Before fun setUp() {
        nicknames = Nicknames(JsonFileStore(File(tmp.root, "nicknames.json"), MapSerializer(String.serializer(), String.serializer())) { emptyMap() })
        controller = ChatController({ api }, ChatStore(tmp.newFolder("chats")), CoroutineScope(main.dispatcher)) { api.me.deviceId }
        api.spaceList += server()
        generalChat = api.addChannel("s1", "general", owner = ann).also { api.chatState.setPlacement(it, "g", 0) }
        campaign = api.addChannel("s1", "campaign", owner = ann).also { api.chatState.setPlacement(it, "t", 0) }
        staff = api.addChannel("s1", "staff", owner = ann).also { api.chatState.setPlacement(it, "g", 1, Access(personIds = listOf("ann"))) }
    }

    private fun chatVm(collapsed: Set<String> = emptySet(), saved: MutableList<Set<String>> = mutableListOf()) = ChatViewModel(
        controller, api, nicknames, { api.me.deviceId }, MutableStateFlow(true), MutableStateFlow(true), SavedStateHandle(),
        io = main.dispatcher, serverFeatures = MutableStateFlow(true), collapsedCategories = { collapsed }, saveCollapsedCategories = { saved += it },
    )

    private fun ServerItem.label(): String = when (this) {
        is ServerItem.PinnedHeading -> "PINNED"
        is ServerItem.Heading -> (if (collapsed) "› " else "▾ ") + category.name.uppercase()
        is ServerItem.Chat -> chatTitle(row.chat)
        is ServerItem.Room -> "🔊 ${room.name}"
    }

    private fun ChatViewModel.items(): List<ServerItem> {
        val ui = list.value
        val group = ui.groups.single { it.spaceId == "s1" }
        return serverItems(ui.servers.getValue("s1"), group.channels + group.privateChats, listOf(lounge, table), ui.collapsed)
    }

    @Test fun categoriesListedInOrderAndCollapse() = runTest {
        val saved = mutableListOf<Set<String>>()
        val vm = chatVm(saved = saved)
        vm.refresh(); controller.refresh(); advanceUntilIdle()
        assertEquals(
            listOf("▾ TABLETOP", "# campaign", "🔊 Table", "▾ GENERAL", "# general", "# staff", "🔊 Lounge"),
            vm.items().map { it.label() },
        )
        vm.toggleCategory("t"); advanceUntilIdle()
        assertEquals(listOf("› TABLETOP", "▾ GENERAL", "# general", "# staff", "🔊 Lounge"), vm.items().map { it.label() })
        assertEquals(setOf("t"), saved.last(), "remembered on this phone")

        // A new screen (or a restart) reads what this phone remembered.
        val again = chatVm(collapsed = setOf("t"))
        again.refresh(); advanceUntilIdle()
        assertEquals("› TABLETOP", again.items().first().label())
        again.toggleCategory("t"); advanceUntilIdle()
        assertEquals("▾ TABLETOP", again.items().first().label())
    }

    @Test fun deviceModeOrOldRelayListsNoCategories() = runTest {
        val vm = ChatViewModel(controller, api, nicknames, { api.me.deviceId }, MutableStateFlow(true), MutableStateFlow(true), SavedStateHandle())
        vm.refresh(); controller.refresh(); advanceUntilIdle()
        assertTrue(vm.list.value.servers.isEmpty(), "today's Channels / Private chats sections")
        assertEquals(3, vm.list.value.groups.single().channels.size)
    }

    @Test fun lockedItemsShowLock() = runTest {
        val vm = chatVm()
        vm.refresh(); controller.refresh(); advanceUntilIdle()
        val notes = vm.items().associate { it.label() to it.lockNote }
        // The category heading, and each item in it that follows its lock.
        assertEquals("Only D&D can see this channel.", notes["▾ TABLETOP"])
        assertEquals("Only D&D can see this channel.", notes["# campaign"])
        assertEquals("Only D&D can see this channel.", notes["🔊 Table"])
        // #staff has its own lock; #general and Lounge none.
        assertEquals("Only Ann can see this channel.", notes["# staff"])
        assertNull(notes["▾ GENERAL"]); assertNull(notes["# general"]); assertNull(notes["🔊 Lounge"])
    }

    private fun settingsVm(chats: List<ChatSummary> = emptyList(), changed: MutableList<Unit> = mutableListOf()) = ServerSettingsViewModel(
        api, nicknames, selfId = { api.me.deviceId }, chats = MutableStateFlow(chats),
        rooms = MutableStateFlow(mapOf("s1" to listOf(lounge, table))), clock = { now }, onChanged = { changed += Unit },
    )

    @Test fun settingsTabsOnlyWithPermission() = runTest {
        val vm = settingsVm()
        vm.open("s1"); advanceUntilIdle()
        assertEquals(ServerSettingsTab.entries, vm.state.value.tabs)
        assertEquals(ServerSettingsTab.CATEGORIES, vm.state.value.tab)

        // Dee holds only what @everyone gives: Create invites.
        api.me = dee
        api.spaceList[0] = server(setOf(Permission.CREATE_INVITES))
        vm.open("s1", ServerSettingsTab.ROLES); advanceUntilIdle()
        assertEquals(listOf(ServerSettingsTab.INVITES), vm.state.value.tabs)
        assertEquals(ServerSettingsTab.INVITES, vm.state.value.tab, "a tab they lack opens the first they have")

        // The Spaces screen offers Server settings only with a tab, and Invite… only with Create invites.
        val spaces = SpacesUi(selfId = "dee", serverFeatures = true)
        assertTrue(spaces.canOpenSettings(server(setOf(Permission.CREATE_INVITES))))
        assertTrue(spaces.canInviteByLink(server(setOf(Permission.CREATE_INVITES))))
        assertFalse(spaces.canOpenSettings(server(emptySet())))
        assertFalse(spaces.canInviteByLink(server(emptySet())))
        assertFalse(SpacesUi(selfId = "ann").canOpenSettings(server()), "no Server settings without servers")
    }

    @Test fun lockDropsPeopleWhoLeft() = runTest {
        controller.refresh(); advanceUntilIdle()
        val vm = settingsVm(controller.chats.value)
        vm.open("s1"); advanceUntilIdle()
        // "gone" left the server: the dialog can't show them ticked, so the save mustn't resend them (the relay refuses it).
        val staffChat = controller.chats.value.single { it.id == staff }
        vm.lockChat(staffChat, AccessUpdate.Lock(Access(personIds = listOf("dee", "gone")))); advanceUntilIdle()
        assertEquals(AccessUpdate.Lock(Access(personIds = listOf("dee"))), api.placements.last().access)
        vm.lockRoom(table, AccessUpdate.Lock(Access(roleIds = listOf("r-dnd"), personIds = listOf("gone")))); advanceUntilIdle()
        assertEquals(AccessUpdate.Lock(Access(roleIds = listOf("r-dnd"))), api.placements.last().access)
        vm.lockCategory(general, AccessUpdate.Lock(Access(personIds = listOf("zed", "gone")))); advanceUntilIdle()
        assertEquals(Access(personIds = listOf("zed")), vm.state.value.space!!.categories.first { it.id == general.id }.access)
    }

    /** Ruling R-SR5: the last person on a lock left, or an empty lock saved unchanged: it stays locked. */
    @Test fun lockSaveKeepsItLocked() = runTest {
        controller.refresh(); advanceUntilIdle()
        val vm = settingsVm(controller.chats.value)
        vm.open("s1"); advanceUntilIdle()
        val staffChat = controller.chats.value.single { it.id == staff }
        // What the phone's dialog saves (the shared rule), sent through the view model.
        vm.lockChat(staffChat, lockEditorSave(server(), Access(personIds = listOf("gone")), emptySet(), setOf("gone"))); advanceUntilIdle()
        assertEquals(AccessUpdate.Lock(Access()), api.placements.last().access)
        vm.lockChat(staffChat, lockEditorSave(server(), Access(), emptySet(), emptySet())); advanceUntilIdle()
        assertEquals(AccessUpdate.Lock(Access()), api.placements.last().access)
        vm.lockRoom(table, AccessUpdate.Lock(Access(personIds = listOf("gone")))); advanceUntilIdle()
        assertEquals(AccessUpdate.Lock(Access()), api.placements.last().access, "never unlocked by the filter")
    }

    @Test fun deleteChannelsFromCategories() = runTest { // owner addition: Delete beside Move to… and Lock…
        api.voiceRoomsBySpace["s1"] = mutableListOf(lounge, table)
        controller.refresh(); advanceUntilIdle()
        val changed = mutableListOf<Unit>()
        val vm = settingsVm(controller.chats.value, changed)
        vm.open("s1"); advanceUntilIdle()
        val staffChat = controller.chats.value.first { it.id == staff }
        // The admin (and Manage channels, as the relay allows) may delete; the confirmations are the existing copy.
        assertTrue(vm.canDelete(staffChat)); assertTrue(vm.canDelete(table))
        assertEquals("Delete #staff? Everyone in Friends loses its messages.", vm.deleteConfirm(staffChat))
        assertEquals("Delete Table? Anyone in it is disconnected.", vm.deleteConfirm(table))
        vm.deleteChat(staffChat); advanceUntilIdle()
        assertTrue(api.chats("s1").none { it.id == staff }, "the channel is gone on the relay")
        vm.deleteRoom(table); advanceUntilIdle()
        assertEquals(listOf("v1"), api.voiceRoomsBySpace.getValue("s1").map { it.id })
        assertEquals(2, changed.size, "the lists refresh after each")
        // Someone without Manage channels who didn't make them: no Delete.
        val bare = Space("s1", "Friends", "ann", listOf(ann, dee), categories = listOf(general), roles = listOf(adminRole, everyone), myPermissions = emptySet())
        assertFalse(canDeleteChannel(staffChat.copy(ownerId = "ann"), "dee", bare))
        assertFalse(canDeleteVoiceChannel(lounge, "dee", bare))
    }

    @Test fun serverActionsAndTheirErrorsShowInSettings() = runTest {
        controller.refresh(); advanceUntilIdle()
        val changed = mutableListOf<Unit>()
        val vm = settingsVm(controller.chats.value, changed)
        vm.open("s1"); advanceUntilIdle()
        assertEquals(listOf("Tabletop", "General"), vm.state.value.tree.mapNotNull { it.category?.name })

        // A refusal shows inside Server settings, where the user is.
        vm.deleteCategory(general); advanceUntilIdle()
        assertEquals(Messages.CATEGORY_NOT_EMPTY, vm.state.value.notice)
        vm.dismissNotice(); runCurrent()
        assertNull(vm.state.value.notice)

        vm.createCategory("Games"); advanceUntilIdle()
        assertEquals(listOf("Tabletop", "General", "Games"), vm.state.value.space!!.categories.sortedBy { it.position }.map { it.name })
        assertTrue(changed.isNotEmpty(), "the Spaces list and the chats refresh")
        val games = vm.state.value.space!!.categories.first { it.name == "Games" }
        vm.moveCategory(games, -1); advanceUntilIdle()
        assertEquals(listOf("Tabletop", "Games", "General"), vm.state.value.space!!.categories.sortedBy { it.position }.map { it.name })
        vm.lockCategory(games, AccessUpdate.Lock(Access(roleIds = listOf("r-dnd")))); advanceUntilIdle()
        assertEquals(Access(roleIds = listOf("r-dnd")), vm.state.value.space!!.categories.first { it.id == games.id }.access)
        vm.moveChat(controller.chats.value.first { it.id == generalChat }, games.id); advanceUntilIdle()
        assertEquals(games.id, api.placements.last().categoryId)

        vm.createRole(CreateRoleRequest("Mods", "green", setOf(Permission.KICK_MEMBERS), true)); advanceUntilIdle()
        val mods = vm.state.value.space!!.roles.first { it.name == "Mods" }
        vm.moveRole(mods, -1); advanceUntilIdle()
        assertEquals(listOf("Admin", "Mods", "D&D", "@everyone"), vm.state.value.space!!.roles.sortedBy { it.position }.map { it.name })
        vm.toggleMemberRole(zed, mods); advanceUntilIdle()
        assertEquals(Triple("s1", "zed", listOf(mods.id)), api.memberRoleChanges.last())
        vm.toggleMemberRole(dee, dnd); advanceUntilIdle()
        assertEquals(Triple("s1", "dee", emptyList<String>()), api.memberRoleChanges.last())

        vm.createInvite(60, 5); advanceUntilIdle()
        val invite = vm.state.value.invites.single()
        assertEquals(5, invite.maxUses)
        assertEquals(api.inviteLink(invite.code), vm.state.value.createdLink)
        assertEquals(api.inviteLink(invite.code), vm.linkOf(invite)) // each row shows and copies the whole link
        vm.revokeInvite(invite); advanceUntilIdle()
        assertTrue(vm.state.value.invites.isEmpty())

        vm.kick(zed); advanceUntilIdle()
        assertFalse(vm.state.value.space!!.members.any { it.deviceId == "zed" })
        vm.kick(zed); advanceUntilIdle()
        assertEquals("That's no longer there.", vm.state.value.notice)
    }

    private fun spacesVm(presence: Map<String, Presence> = emptyMap(), rooms: Map<String, List<VoiceRoom>> = emptyMap()) = SpacesViewModel(
        api, nicknames, SavedStateHandle(), clock = { now }, presence = MutableStateFlow(presence),
        accounts = MutableStateFlow(true), serverFeatures = MutableStateFlow(true), voiceRooms = MutableStateFlow(rooms),
    )

    @Test fun joinByLink() = runTest {
        api.offerInvite("ABCD2345", Space("s9", "Club", "zed", listOf(zed)))
        val vm = spacesVm()
        vm.join("https://relay.example/i/ABCD2345"); advanceUntilIdle()
        assertEquals(JoinUi.Joined("Club"), vm.state.value.join)
        assertEquals(listOf("ABCD2345"), api.joinedCodes)
        assertTrue(vm.state.value.spaces.any { it.id == "s9" })
        vm.dismissJoin()
        vm.join("XXXX2345"); advanceUntilIdle()
        assertEquals(JoinUi.Failed(Messages.INVITE_EXPIRED), vm.state.value.join)
        vm.join("hello"); advanceUntilIdle()
        assertEquals(JoinUi.Failed(Messages.NOT_AN_INVITE), vm.state.value.join)
        assertTrue(api.claimExpects.isEmpty(), "no old join codes on a servers relay")
    }

    @Test fun memberGrouping() = runTest {
        val vm = spacesVm(presence = mapOf("zed" to Presence(true, null, voiceRoomId = "v1")), rooms = mapOf("s1" to listOf(lounge, table)))
        vm.refresh(); advanceUntilIdle()
        val state = vm.state.value
        val space = state.spaces.single { it.id == "s1" }
        val groups = state.memberGroups(space)
        assertEquals(listOf("ADMIN — 1", "D&D — 1", "ONLINE — 1", "OFFLINE — 1"), groups.map { it.title })
        assertEquals(listOf("Ann", "Dee", "Zed", "Off"), groups.flatMap { g -> g.members.map { it.name } })
        assertEquals("Away · active 12m ago", state.memberLine(dee, now))
        assertTrue(state.isAway(dee))
        assertEquals("In voice: Lounge", state.memberLine(zed, now))
        assertEquals("Last seen 2h ago", state.memberLine(off, now))
        assertEquals(Messages.membersOnline(3), state.membersTitle(space))
        assertEquals("purple", state.memberColor(space, dee))
        // Kick follows the hierarchy: the admin may kick anyone else.
        assertTrue(state.canKick(space, zed))
        assertFalse(state.canKick(space, ann))
    }

    /** Ruling R-SR2: the report says when the phone was last used: when the screen went off or the app went to the background. */
    @Test fun idleReportCarriesWhenLastUsed() = runTest {
        val foreground = MutableStateFlow(true)
        val reporter = IdleReporter({ api }, backgroundScope)
        val idle = PhoneIdle(reporter::setIdle, backgroundScope, foreground, clock = { now + testScheduler.currentTime })
        runCurrent()
        advanceTimeBy(60_000)
        val off = now + testScheduler.currentTime
        idle.screenChanged(on = false)
        advanceTimeBy(10 * 60_000L); runCurrent()
        assertEquals(listOf<Long?>(off), api.idleLastActive, "when the screen went off, not when the 10 minutes ran out")
        idle.screenChanged(on = true); runCurrent()
        advanceTimeBy(30_000)
        val left = now + testScheduler.currentTime
        foreground.value = false; runCurrent()
        assertEquals(listOf<Long?>(off, null, left), api.idleLastActive)
    }

    @Test fun idleReportedAfterTenMinutes() = runTest {
        val foreground = MutableStateFlow(true)
        val reporter = IdleReporter({ api }, backgroundScope)
        val idle = PhoneIdle(reporter::setIdle, backgroundScope, foreground)
        runCurrent()
        assertEquals(emptyList(), api.idleReports)

        // The screen off (with the app still showing): idle after 10 minutes.
        idle.screenChanged(on = false)
        advanceTimeBy(10 * 60_000L - 1_000); runCurrent()
        assertEquals(emptyList(), api.idleReports, "9:59 with the screen off is not idle yet")
        advanceTimeBy(1_000); runCurrent()
        assertEquals(listOf(true), api.idleReports)
        idle.screenChanged(on = true); runCurrent()
        assertEquals(listOf(true, false), api.idleReports)

        // Backgrounded: idle at once; back in front: active.
        foreground.value = false; runCurrent()
        assertEquals(listOf(true, false, true), api.idleReports)
        // Still idle after a reconnect: said again.
        reporter.onEvent(RelayEvent.Connected); runCurrent()
        assertEquals(listOf(true, false, true, true), api.idleReports)
        foreground.value = true; runCurrent()
        assertEquals(listOf(true, false, true, true, false), api.idleReports)

        // The screen back on before 10 minutes: nothing to say.
        idle.screenChanged(on = false)
        advanceTimeBy(5 * 60_000L); runCurrent()
        idle.screenChanged(on = true)
        advanceTimeBy(10 * 60_000L); runCurrent()
        assertEquals(5, api.idleReports.size)
    }

    @Test fun deleteAndManageFollowPermissions() = runTest {
        // Dee may delete others' messages through a role; Zed may not.
        api.me = dee
        api.spaceList[0] = server(setOf(Permission.DELETE_MESSAGES, Permission.MANAGE_CHANNELS))
        val vm = chatVm()
        vm.refresh(); controller.refresh(); advanceUntilIdle()
        val chat = controller.chats.value.first { it.id == generalChat }
        assertTrue(vm.canDeleteOthers(chat))
        assertTrue(vm.canManageChat(chat), "Manage channels renames and deletes an open channel")
        val voice = PhoneVoiceUi(spaces = vm.spaces.value, selfId = "dee")
        assertTrue(voice.canManage(lounge))

        api.me = zed
        api.spaceList[0] = server(setOf(Permission.CREATE_INVITES))
        vm.refresh(); advanceUntilIdle()
        assertFalse(vm.canDeleteOthers(chat))
        assertFalse(vm.canManageChat(chat))
        assertFalse(PhoneVoiceUi(spaces = vm.spaces.value, selfId = "zed").canManage(lounge))
    }

    // Item 3: the menu's Edit channel renames a text or voice channel through the same view model.
    @Test fun editChannelRenames() = runTest {
        api.voiceRoomsBySpace["s1"] = mutableListOf(lounge, table)
        controller.refresh(); advanceUntilIdle()
        val changed = mutableListOf<Unit>()
        val vm = settingsVm(controller.chats.value, changed)
        vm.open("s1"); advanceUntilIdle()
        vm.renameChat(controller.chats.value.first { it.id == generalChat }, "lobby"); advanceUntilIdle()
        assertEquals("lobby", api.chats("s1").single { it.id == generalChat }.name)
        vm.renameRoom(lounge, "Den"); advanceUntilIdle()
        assertEquals("Den", api.voiceRoomsBySpace.getValue("s1").single { it.id == lounge.id }.name)
        assertEquals(2, changed.size, "the lists refresh after each")
    }
}
