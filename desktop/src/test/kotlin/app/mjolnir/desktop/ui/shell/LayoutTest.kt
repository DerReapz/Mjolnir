@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package app.mjolnir.desktop.ui.shell

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceUntilIdle
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.runDesktopComposeUiTest
import app.mjolnir.client.Messages
import app.mjolnir.desktop.MainTab
import app.mjolnir.desktop.RelayStatus
import app.mjolnir.desktop.ui.ChatsActions
import app.mjolnir.desktop.ui.ChatsTabContent
import app.mjolnir.desktop.ui.ChatsUi
import app.mjolnir.desktop.ui.FriendsActions
import app.mjolnir.desktop.ui.MjolnirTheme
import app.mjolnir.desktop.ui.SpacesActions
import app.mjolnir.desktop.ui.VoiceActions
import app.mjolnir.desktop.ui.VoiceUi
import app.mjolnir.desktop.ui.shell.LayoutSamples.NOW
import app.mjolnir.protocol.Space
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.onParent
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LayoutTest {
    private fun ComposeUiTest.show(ui: ChatsUi, actions: ChatsActions = ChatsActions()) =
        setContent { MjolnirTheme { ChatsTabContent(ui, actions, now = { NOW }) } }

    private fun ComposeUiTest.top(text: String) = onNodeWithText(text).fetchSemanticsNode().boundsInRoot.top
    private fun ComposeUiTest.topOf(description: String) = onNodeWithContentDescription(description).fetchSemanticsNode().boundsInRoot.top

    @Test fun railHomeServersPlusSendWithBadges() = runComposeUiTest {
        var homeBadge by mutableStateOf(2)
        var crewUnread by mutableStateOf(4)
        val log = mutableListOf<String>()
        setContent {
            MjolnirTheme {
                Rail(
                    home = true, homeBadge = homeBadge,
                    servers = listOf(RailServer("ht", "Home Test"), RailServer("dc", "Dungeon Crew", crewUnread), RailServer("w", "Work")),
                    selected = RailSelection.Server("ht"),
                    onHome = { log += "home" }, onServer = { log += "server $it" }, onAdd = { log += "add" }, onSend = { log += "send" },
                )
            }
        }
        // Order: Home, the servers, "+", Send at the bottom.
        val order = listOf(Messages.HOME_RAIL, "Home Test", "Dungeon Crew, 4 unread", "Work", Messages.ADD_OR_JOIN_A_SERVER, Messages.SEND_TO_MY_DEVICES)
        val tops = order.map { topOf(it) }
        assertEquals(tops.sorted(), tops, "rail order")
        onNodeWithText("HT").assertExists(); onNodeWithText("DC").assertExists(); onNodeWithText("W").assertExists()
        onNodeWithText("2").assertExists() // Home: unread DMs and friend requests
        onNodeWithText("4").assertExists() // Dungeon Crew's unread
        for (d in order) onNodeWithContentDescription(d).performClick()
        assertEquals(listOf("home", "server ht", "server dc", "server w", "add", "send"), log)
        // Live: the badges follow the counts without reopening anything.
        homeBadge = 0; crewUnread = 7
        onNodeWithText("2").assertDoesNotExist()
        onNodeWithContentDescription("Dungeon Crew, 7 unread").assertExists()
        onNodeWithText("7").assertExists()
    }

    @Test fun serverViewCategoriesChannelsVoiceParticipants() = runComposeUiTest {
        val log = mutableListOf<String>()
        show(LayoutSamples.serverUi(), ChatsActions(onSelect = { log += "select $it" }, voice = VoiceActions(onJoin = { log += "join ${it.name}" })))
        onNodeWithContentDescription(Messages.SERVER_MENU).assertExists()
        onNodeWithText("Home Test").assertExists()
        onNodeWithContentDescription(Messages.INVITE_PEOPLE).assertExists()
        // Categories in order, each with its channels, then its voice rooms; D&D locked; Investing collapsed.
        val rows = listOf("▾ GENERAL", "# general", "# screenshots", "# announcements", "Lounge", "▾ D&D", "# campaign-notes", "# maps-and-handouts", "Tavern", "› INVESTING")
        val tops = rows.map { top(it) }
        assertEquals(tops.sorted(), tops, "list order")
        onAllNodesWithContentDescription("Only D&D can see this channel.").assertCountEquals(4) // the heading, its two channels and Tavern
        onNodeWithContentDescription(Messages.addChannelTo("General")).assertExists()
        // Unread: a dot on #screenshots only.
        onAllNodesWithContentDescription(Messages.UNREAD).assertCountEquals(1)
        // Lounge: 3/8 and the people in it, Matt speaking, BigPc muted.
        onNodeWithText("3/8").assertExists()
        for (name in listOf("Matts mobile", "BigPc")) assertTrue(onAllNodesWithText(name).fetchSemanticsNodes().isNotEmpty())
        onAllNodesWithContentDescription("Speaking").assertCountEquals(1)
        onAllNodesWithContentDescription("Muted").assertCountEquals(1)
        onNodeWithText("# screenshots").performClick()
        onNodeWithText("Tavern").performClick()
        assertEquals(listOf("select c-shots", "join Tavern"), log)
    }

    @Test fun voiceConnectedBarAndUserPanel() = runComposeUiTest {
        var ui by mutableStateOf(LayoutSamples.serverUi())
        val log = mutableListOf<String>()
        setContent {
            MjolnirTheme {
                ChatsTabContent(ui, ChatsActions(voice = VoiceActions(
                    onLeave = { log += "leave" }, onMute = { log += "mute $it" }, onDeafen = { log += "deafen $it" }, onVoiceSettings = { log += "settings" },
                )), now = { NOW })
            }
        }
        onNodeWithText(Messages.VOICE_CONNECTED).assertExists()
        onNodeWithText("Lounge · Home Test").assertExists()
        assertEquals(4, onAllNodesWithText("In voice: Lounge").fetchSemanticsNodes().size) // the user panel's status line, and me, Matt and BigPc in the member pane
        assertTrue(onAllNodesWithText("Devilz Reapz").fetchSemanticsNodes().isNotEmpty())
        onNodeWithContentDescription(Messages.LEAVE_VOICE_CALL).performClick()
        onNodeWithContentDescription(Messages.MUTE_MICROPHONE).performClick()
        onNodeWithContentDescription(Messages.DEAFEN).performClick()
        onNodeWithContentDescription(Messages.SETTINGS).performClick()
        assertEquals(listOf("leave", "mute true", "deafen true", "settings"), log)
        // Out of voice: no bar, Online, and mute and deafen do nothing.
        ui = LayoutSamples.serverUi(voice = false)
        onNodeWithText(Messages.VOICE_CONNECTED).assertDoesNotExist()
        onNodeWithText(Messages.ONLINE).assertExists()
        onNodeWithContentDescription(Messages.MUTE_MICROPHONE).performClick()
        assertEquals(4, log.size)
        // The relay's state shows while it isn't connected.
        ui = LayoutSamples.serverUi(voice = false).let { u -> copyProfile(u, ProfileUi("dr", "Devilz Reapz", RelayStatus.CONNECTING)) }
        onNodeWithText(RelayStatus.CONNECTING.label).assertExists()
    }

    private fun copyProfile(u: ChatsUi, p: ProfileUi) = ChatsUi(
        u.chats, u.invites, u.unread, u.selfId, u.adminSpaceIds, u.selectedId, u.messages, u.members, u.nicknameOf, u.notice,
        presence = u.presence, voice = u.voice, servers = u.servers, spaces = u.spaces, friends = u.friends, server = u.server, profile = p,
    )

    @Test fun hitTargetsAreAtLeast44() = runDesktopComposeUiTest(1280, 800) {
        var ui by mutableStateOf(LayoutSamples.serverUi())
        setContent { MjolnirTheme { ChatsTabContent(ui, ChatsActions(), now = { NOW }) } }
        fun androidx.compose.ui.test.SemanticsNodeInteraction.big() = assertWidthIsAtLeast(44.dp).assertHeightIsAtLeast(44.dp)
        for (d in listOf(Messages.addChannelTo("General"), Messages.INVITE_PEOPLE, Messages.LEAVE_VOICE_CALL, Messages.HIDE_MEMBER_LIST)) onNodeWithContentDescription(d).big()
        onNodeWithText("▾ GENERAL").assertHeightIsAtLeast(44.dp)
        onNodeWithText(Messages.PUSH_TO_TALK).assertHeightIsAtLeast(44.dp)
        onNodeWithText(Messages.OPEN_MIC).assertHeightIsAtLeast(44.dp)
        onNodeWithText(Messages.HOLD_TO_TALK).onParent().assertHeightIsAtLeast(44.dp)
        ui = LayoutSamples.homeUi()
        onNodeWithContentDescription(Messages.NEW_MESSAGE).big()
    }

    @Test fun conversationHeaderOpenAndLockedCopy() = runComposeUiTest {
        var ui by mutableStateOf(LayoutSamples.serverUi())
        var toggled = 0
        setContent { MjolnirTheme { ChatsTabContent(ui, ChatsActions(onToggleMembers = { toggled++ }), now = { NOW }) } }
        onNodeWithText("general").assertExists() // the header's name, beside its #
        onNodeWithText("Everyone in Home Test can see this channel.").assertExists()
        onNodeWithText("Message #general").assertExists() // the composer
        onNodeWithText("this is general chat. everyone in the server sees it").assertExists()
        onNodeWithContentDescription(Messages.HIDE_MEMBER_LIST).performClick()
        assertEquals(1, toggled)
        ui = LayoutSamples.serverUi(selected = "c-camp")
        onNodeWithText("campaign-notes").assertExists()
        onNodeWithText("Only D&D can see this channel.").assertExists()
        onNodeWithText("Message #campaign-notes").assertExists()
        ui = LayoutSamples.serverUi(showMembers = false)
        onNodeWithContentDescription(Messages.SHOW_MEMBER_LIST).assertExists()
    }

    @Test fun memberPaneRoleGroupsOnlineOffline() = runComposeUiTest {
        val log = mutableListOf<String>()
        setContent { MjolnirTheme { ChatsTabContent(LayoutSamples.serverUi(), ChatsActions(spaces = SpacesActions(onMakeAdmin = { _, m -> log += "admin ${m.deviceId}" })), now = { NOW }) } }
        val headings = listOf("ADMIN — 1", "D&D — 1", "ONLINE — 2", "OFFLINE — 2")
        val tops = headings.map { top(it) }
        assertEquals(tops.sorted(), tops, "member headings in order")
        onNodeWithText("Away · active 12m ago").assertExists()
        assertEquals(4, onAllNodesWithText("In voice: Lounge").fetchSemanticsNodes().size) // me, Matt and BigPc in the pane, and the user panel
        onNodeWithText("Last seen 2h ago").assertExists()
        // The admin acts on a member from the pane; each action asks first.
        onNodeWithText("Andrea").performClick()
        onNodeWithText(Messages.MAKE_ADMIN).performClick()
        onNodeWithText("Make Andrea admin of Home Test?").assertExists()
        onAllNodesWithText(Messages.MAKE_ADMIN).onLast().performClick()
        assertEquals(listOf("admin an"), log)
    }

    private fun androidx.compose.ui.test.SemanticsNodeInteractionCollection.onLast() = this[fetchSemanticsNodes().size - 1]

    @Test fun memberPaneHidesBelow1000() {
        runDesktopComposeUiTest(999, 700) {
            show(LayoutSamples.serverUi())
            onNodeWithText("ADMIN — 1").assertDoesNotExist()
            onNodeWithContentDescription(Messages.HIDE_MEMBER_LIST).assertDoesNotExist()
        }
        runDesktopComposeUiTest(1000, 700) {
            var ui by mutableStateOf(LayoutSamples.serverUi())
            setContent { MjolnirTheme { ChatsTabContent(ui, ChatsActions(), now = { NOW }) } }
            onNodeWithText("ADMIN — 1").assertExists()
            ui = LayoutSamples.serverUi(showMembers = false)
            onNodeWithText("ADMIN — 1").assertDoesNotExist()
        }
        // 800×600 less the 72 px rail: nothing clips; the composer and the user panel are on screen.
        runDesktopComposeUiTest(800 - 72, 600) {
            show(LayoutSamples.serverUi())
            for (node in listOf(onNodeWithText("Message #general"), onNodeWithContentDescription(Messages.SETTINGS), onNodeWithContentDescription("Chat settings"))) {
                val b = node.fetchSemanticsNode().boundsInRoot
                assertTrue(b.right <= 728f && b.bottom <= 600f && b.left >= 0f, "on screen: $b")
            }
        }
        assertTrue(!sidePaneShows(999.dp) && sidePaneShows(1000.dp) && !sidePaneShows(1280.dp, wanted = false))
    }

    private val Int.dp get() = androidx.compose.ui.unit.Dp(this.toFloat())

    @Test fun homeFriendsTabsDmsActiveNow() = runComposeUiTest {
        val log = mutableListOf<String>()
        show(
            LayoutSamples.homeUi(),
            ChatsActions(
                onSelect = { log += "select $it" }, onNewDm = { log += "new dm" },
                home = HomeActions(FriendsActions(onAccept = { log += "accept ${it.id}" }, onMessage = { log += "message ${it.name}" }, onCall = { log += "call ${it.name}" }), onFriendsPage = { log += "friends" }),
                voice = VoiceActions(onJoin = { log += "join ${it.name}" }),
            ),
        )
        // The left column: Find a conversation, Friends (1 request), DIRECT MESSAGES with "+", the DMs.
        val left = listOf(Messages.FIND_OR_START_CONVERSATION, Messages.DIRECT_MESSAGES.uppercase(), "Sam", "Private chat test (from Home Test)")
        val tops = left.map { onAllNodesWithText(it)[0].fetchSemanticsNode().boundsInRoot.top } // the first of each is the left column's
        assertEquals(tops.sorted(), tops, "left column order")
        // The rows as in the owner's reference: a group's "{n} Members", a DM's second line only when there is one
        // (Sam in voice, Andrea away), and Andrea's unread mark at the left edge.
        onNodeWithText("3 Members").assertExists()
        onAllNodesWithText("In voice: Lounge").assertCountEquals(1)
        assertTrue(onAllNodesWithText("Away · active 12m ago").fetchSemanticsNodes().isNotEmpty())
        onAllNodesWithContentDescription(Messages.UNREAD).assertCountEquals(1)
        onAllNodesWithText("1").assertCountEquals(3) // Friends' request, Andrea's unread DM, Pending's badge
        // The centre: the Friends tabs, Add a friend, Pending and Online.
        for (t in listOf(Messages.ONLINE, Messages.ALL, Messages.PENDING, Messages.ADD_FRIEND)) assertTrue(onAllNodesWithText(t).fetchSemanticsNodes().isNotEmpty())
        onNodeWithText(Messages.ADD_A_FRIEND_BY_USERNAME.uppercase()).assertExists()
        onNodeWithText(Messages.SEND_REQUEST).assertExists()
        onNodeWithText("PENDING — 1").assertExists()
        onNodeWithText("ONLINE — 2").assertExists()
        onNodeWithText(Messages.WANTS_TO_BE_FRIENDS).assertExists()
        onNodeWithText("In voice: Lounge · Home Test").assertExists()
        onNodeWithContentDescription(Messages.acceptRequest("Kol")).performClick()
        onNodeWithContentDescription(Messages.messagePerson("Sam")).performClick()
        onNodeWithContentDescription(Messages.callPerson("Andrea")).performClick()
        // Active now: Sam in Lounge, with Join voice.
        onNodeWithText(Messages.ACTIVE_NOW).assertExists()
        onNodeWithText("Lounge · Home Test").assertExists()
        onNodeWithText(Messages.ACTIVE_NOW_HINT).assertExists()
        onNodeWithText(Messages.JOIN_VOICE).performClick()
        onAllNodesWithText("Andrea")[0].performClick() // her DM in the left column
        onNodeWithContentDescription(Messages.NEW_MESSAGE).performClick()
        onAllNodesWithText(Messages.FRIENDS)[0].performClick() // the left column's Friends
        assertEquals(listOf("accept fr1", "message Sam", "call Andrea", "join Lounge", "select dm-an", "new dm", "friends"), log)
    }

    @Test fun sendAndSettingsStillReachable() = runComposeUiTest {
        // Every tab of before has its place: the Send area's four, Settings, Home and the servers.
        assertEquals(ShellArea.Send, shellArea(MainTab.SEND, "ht", true))
        assertEquals(ShellArea.Send, shellArea(MainTab.RECEIVED, null, true))
        assertEquals(ShellArea.Send, shellArea(MainTab.DEVICES, null, false))
        assertEquals(ShellArea.Send, shellArea(MainTab.GUEST, null, true))
        assertEquals(ShellArea.Settings, shellArea(MainTab.SETTINGS, "ht", true))
        assertEquals(ShellArea.Home, shellArea(MainTab.FRIENDS, "ht", true))
        assertEquals(ShellArea.Home, shellArea(MainTab.CHATS, null, true))
        assertEquals(ShellArea.Server("ht"), shellArea(MainTab.CHATS, "ht", true))
        assertEquals(RailSelection.Send, railSelection(ShellArea.Send))
        var tab by mutableStateOf(MainTab.SEND)
        var settings = 0
        setContent {
            MjolnirTheme {
                SendArea(
                    tab, onTab = { tab = it }, guestBadge = "12:00", relay = RelayStatus.CONNECTED, profile = ProfileUi("dr", "Devilz Reapz"),
                    voice = VoiceUi(), voiceActions = VoiceActions(), onSettings = { settings++ },
                ) { androidx.compose.material3.Text("screen ${tab.name}") }
            }
        }
        onNodeWithText(Messages.SEND_AREA).assertExists()
        for ((label, t) in listOf("Received" to MainTab.RECEIVED, "Devices" to MainTab.DEVICES, "Guest room" to MainTab.GUEST, "Send" to MainTab.SEND)) {
            onNodeWithText(label).performClick()
            onNodeWithText("screen ${t.name}").assertExists()
        }
        onNodeWithText("12:00").assertExists() // the Guest room's countdown
        onNodeWithText(RelayStatus.CONNECTED.label).assertExists()
        onNodeWithContentDescription(Messages.SETTINGS).performClick()
        assertEquals(1, settings)
    }

    @Test fun findAConversationOpensIt() = runComposeUiTest {
        val picked = mutableListOf<String>()
        show(LayoutSamples.homeUi(), ChatsActions(onSelect = { picked += it }))
        onNodeWithText(Messages.FIND_OR_START_CONVERSATION).performClick()
        onAllNodes(androidx.compose.ui.test.hasSetTextAction()).onLast().performTextInput("gen") // the dialog's field (Add Friend's is behind it)
        onNodeWithText("# general · Home Test").performClick() // a channel of a server, by name
        assertEquals(listOf("c-general"), picked)
    }

    @Test fun findOrStartAConversationStartsADmWithAFriend() = runComposeUiTest {
        val log = mutableListOf<String>()
        val view = LayoutSamples.friendsView.copy(friends = LayoutSamples.friendsView.friends + LayoutSamples.zed)
        show(LayoutSamples.homeUi(view = view), ChatsActions(onSelect = { log += "select $it" }, home = HomeActions(FriendsActions(onMessage = { log += "message ${it.name}" }))))
        onNodeWithText(Messages.FIND_OR_START_CONVERSATION).performClick()
        onAllNodes(androidx.compose.ui.test.hasSetTextAction()).onLast().performTextInput("zed")
        onNodeWithText(Messages.messagePerson("Zed's laptop")).performClick() // no DM yet: start one
        assertEquals(listOf("message Zed's laptop"), log)
    }

    @Test fun theRailFollowsTheChatAndRemembersEachServersLast() = kotlinx.coroutines.test.runTest {
        val dir = kotlin.io.path.createTempDirectory("layout").toFile()
        val api = app.mjolnir.client.FakeRelayApi().apply {
            relayMode = app.mjolnir.client.RelayMode.FRIENDS; account = app.mjolnir.protocol.Account("acct-1", "sam", "Sam")
            me = app.mjolnir.protocol.Peer("acct-1", "Sam", app.mjolnir.protocol.DeviceKind.PC)
        }
        java.io.File(dir, "config.json").writeText(
            """{"relayUrl":"https://a.example","deviceId":"dev-9","token":"tok","deviceName":"PC","session":{"mode":"FRIENDS","account":{"id":"acct-1","username":"sam","displayName":"Sam"}}}""",
        )
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.test.StandardTestDispatcher(testScheduler))
        val c = app.mjolnir.desktop.AppController(dir, scope, newUpdater = { app.mjolnir.desktop.offlineUpdater(dir, it) }, newVoiceAudio = { st, f -> app.mjolnir.desktop.voice.DesktopAudioFactory(st, f) }) { _, _ -> api }
        try {
            val one = api.createSpace("One"); val two = api.createSpace("Two")
            val chat = api.createChat(one.id, "plans"); val general = api.createChannel(one.id, "general"); val other = api.createChannel(two.id, "general")
            c.spaces.refresh(); c.chats.refresh(); advanceUntilIdle()
            assertEquals(null, c.selectedServer.value) // Home first
            // A server opens on its first channel the person is in, then on the chat last open there.
            c.selectServer(one.id)
            assertEquals(general.id, c.selectedChat.value)
            c.selectChat(chat.id); assertEquals(one.id, c.selectedServer.value)
            c.selectServer(two.id); assertEquals(other.id, c.selectedChat.value)
            c.selectServer(one.id); assertEquals(chat.id, c.selectedChat.value)
            // A DM opens Home; Home goes back to it.
            api.addFriend(LayoutSamples.andrea)
            c.messageFriend(LayoutSamples.andrea); advanceUntilIdle()
            val dm = c.selectedChat.value!!
            assertEquals(null, c.selectedServer.value)
            c.selectServer(two.id); c.selectServer(null)
            assertEquals(dm, c.selectedChat.value)
            // The member pane's toggle.
            assertTrue(c.memberPaneShown.value); c.toggleMemberPane(); assertEquals(false, c.memberPaneShown.value)
        } finally { scope.cancel(); dir.deleteRecursively() }
    }

    @Test fun degradesOnOlderRelay() = runComposeUiTest {
        // Below protocol 4: no Home on the rail, no Home area.
        assertEquals(ShellArea.Server("ht"), shellArea(MainTab.FRIENDS, "ht", false))
        assertEquals(ShellArea.NoServers, shellArea(MainTab.CHATS, null, false))
        assertEquals(RailSelection.None, railSelection(ShellArea.NoServers))
        var mode by mutableStateOf(0)
        setContent {
            MjolnirTheme {
                when (mode) {
                    0 -> Rail(home = false, homeBadge = 3, servers = listOf(RailServer("ht", "Home Test")), selected = RailSelection.Server("ht"), onHome = {}, onServer = {}, onAdd = {}, onSend = {})
                    // Below protocol 3 (device mode too): a space without categories, roles or settings.
                    else -> ChatsTabContent(
                        LayoutSamples.serverUi(servers = false, space = Space("ht", "Home Test", "dr", LayoutSamples.homeTest.members)).let { u ->
                            ChatsUi(
                                u.chats.map { it.copy(categoryId = null) }, u.invites, u.unread, u.selfId, u.adminSpaceIds, u.selectedId, u.messages, u.members, u.nicknameOf, u.notice,
                                presence = u.presence, voice = u.voice, servers = false, spaces = u.spaces, friends = false, server = "ht", profile = u.profile,
                            )
                        },
                        ChatsActions(), now = { NOW },
                    )
                }
            }
        }
        onNodeWithContentDescription(Messages.HOME_RAIL).assertDoesNotExist()
        onNodeWithContentDescription("Home Test").assertExists()
        mode = 1
        onNodeWithText(Messages.CHANNELS).assertExists() // the flat list of before
        onNodeWithText("▾ GENERAL").assertDoesNotExist()
        onNodeWithText("ADMIN — 1").assertExists() // the member pane still groups the admin, online and offline
        onNodeWithContentDescription(Messages.SERVER_MENU).performClick()
        onNodeWithText(Messages.SERVER_SETTINGS).assertDoesNotExist()
        onNodeWithText(Messages.INVITE_PEOPLE).assertExists() // the admin's code
        onNodeWithText(Messages.RENAME_SERVER).assertExists()
        onNodeWithText(Messages.DELETE_SERVER).assertExists()
    }
}
