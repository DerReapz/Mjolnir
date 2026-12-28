@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package app.mjolnir.desktop.ui

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.test.runComposeUiTest
import app.mjolnir.client.AccessUpdate
import app.mjolnir.client.FakeRelayApi
import app.mjolnir.client.Messages
import app.mjolnir.client.Permissions
import app.mjolnir.client.Presence
import app.mjolnir.client.RelayMode
import app.mjolnir.client.ServerSettingsTab
import app.mjolnir.desktop.AppController
import app.mjolnir.desktop.JoinUi
import app.mjolnir.desktop.SpacesController
import app.mjolnir.desktop.offlineUpdater
import app.mjolnir.desktop.voice.DesktopAudioFactory
import app.mjolnir.protocol.Access
import app.mjolnir.protocol.Account
import app.mjolnir.protocol.Category
import app.mjolnir.protocol.ChatKind
import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.Permission
import app.mjolnir.protocol.Role
import app.mjolnir.protocol.Space
import app.mjolnir.protocol.VoiceRoom
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir

class ServerSettingsTest {
    @TempDir lateinit var dir: File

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

    private fun server(perms: Set<Permission> = Permission.entries.toSet()) = Space(
        "s1", "Friends", "ann", listOf(ann, dee, zed, off),
        categories = listOf(general, tabletop), roles = listOf(adminRole, dnd, everyone), myPermissions = perms,
        memberRoles = mapOf("ann" to listOf("r-admin"), "dee" to listOf("r-dnd")),
    )

    private fun chat(id: String, name: String, cat: String, pos: Int = 0, access: Access? = null) =
        ChatSummary(id, "s1", "Friends", name, "ann", 1, 1, true, null, kind = ChatKind.OPEN, categoryId = cat, position = pos, access = access)

    private val chats = listOf(chat("c1", "general", "g"), chat("c2", "campaign", "t"), chat("c3", "staff", "g", 1, Access(personIds = listOf("ann"))))
    private val rooms = mapOf("s1" to listOf(VoiceRoom("v1", "s1", "Lounge", "ann", categoryId = "g"), VoiceRoom("v2", "s1", "Table", "ann", categoryId = "t")))

    private fun ui(collapsed: Set<String> = emptySet(), space: Space = server(), self: String = "ann", list: List<ChatSummary> = chats) = ChatsUi(
        list, emptyList(), emptyMap(), self, if (self == space.adminId) setOf("s1") else emptySet(), null, emptyList(), emptyList(), { it.name }, notice = null,
        voice = VoiceUi(true, listOf(space), rooms), servers = true, spaces = listOf(space), collapsedCategories = collapsed, server = "s1",
    )

    @Test fun categoriesListedInOrderAndCollapse() = runComposeUiTest {
        var collapsed by mutableStateOf(emptySet<String>())
        val toggled = mutableListOf<String>()
        setContent {
            MjolnirTheme {
                ChatsTabContent(ui(collapsed), ChatsActions(onToggleCategory = { toggled += it; collapsed = if (it in collapsed) collapsed - it else collapsed + it }), now = { now })
            }
        }
        val top = onNodeWithText("▾ TABLETOP").fetchSemanticsNode().boundsInRoot.top
        val next = onNodeWithText("▾ GENERAL").fetchSemanticsNode().boundsInRoot.top
        assertTrue(top < next, "categories in their order")
        assertTrue(onNodeWithText("# general").fetchSemanticsNode().boundsInRoot.top < onNodeWithText("# staff").fetchSemanticsNode().boundsInRoot.top)
        onNodeWithText("Table").assertExists()
        onNodeWithText("▾ TABLETOP").performClick()
        assertEquals(listOf("t"), toggled)
        onNodeWithText("› TABLETOP").assertExists()
        onNodeWithText("# campaign").assertDoesNotExist()
        onNodeWithText("Table").assertDoesNotExist()
        onNodeWithText("# general").assertExists()
    }

    @Test fun collapsedCategoriesAreRememberedOnThisPc() = runTest {
        File(dir, "config.json").writeText("""{"relayUrl":"https://a.example","deviceName":"PC"}""")
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val c = AppController(dir, scope, newUpdater = { offlineUpdater(dir, it) }, newVoiceAudio = { s, f -> DesktopAudioFactory(s, f) }) { _, _ -> FakeRelayApi() }
        c.toggleCategory("t")
        assertEquals(setOf("t"), c.config.value.collapsedCategories)
        assertTrue(File(dir, "config.json").readText().contains("collapsedCategories"))
        c.toggleCategory("t")
        assertEquals(emptySet(), c.config.value.collapsedCategories)
        scope.cancel()
    }

    @Test fun lockedItemsShowLock() = runComposeUiTest {
        setContent { MjolnirTheme { ChatsTabContent(ui(), ChatsActions(), now = { now }) } }
        // The category heading, and each item in it (they follow its lock): #campaign and Table.
        onAllNodesWithContentDescription("Only D&D can see this channel.").assertCountEquals(3)
        // #staff has its own lock; #general and Lounge none.
        onAllNodesWithContentDescription("Only Ann can see this channel.").assertCountEquals(1)
    }

    @Test fun createActionsOnlyWithManageChannels() = runComposeUiTest {
        var space by mutableStateOf(server(setOf(Permission.CREATE_INVITES)))
        val made = mutableListOf<String>()
        setContent {
            MjolnirTheme {
                ChatsTabContent(
                    ui(space = space, self = "dee"),
                    ChatsActions(
                        onCreateChat = { _, n -> made += "private $n" }, onCreateChannel = { _, n, _ -> made += "text $n" },
                        voice = VoiceActions(onCreateRoom = { s, n -> made += "voice $s $n" }),
                    ),
                    now = { now },
                )
            }
        }
        // Dee (Ruling R-SR1): no Manage channels, so nothing to create: no New text channel, no New voice channel, and
        // never a private chat (servers hold only text and voice channels).
        onNodeWithContentDescription(Messages.SERVER_MENU).performClick()
        onNodeWithText(Messages.NEW_TEXT_CHANNEL).assertDoesNotExist()
        onNodeWithText(Messages.NEW_VOICE_CHANNEL).assertDoesNotExist()
        onNodeWithText(Messages.NEW_CHAT_PC).assertDoesNotExist()
        onNodeWithText(Messages.LEAVE_SERVER).assertExists() // the menu is open
        space = server(setOf(Permission.CREATE_INVITES, Permission.MANAGE_CHANNELS))
        onAllNodesWithText(Messages.NEW_VOICE_CHANNEL).assertCountEquals(1) // the menu's; the list's link is New channel now (item 1)
        onNodeWithText(Messages.NEW_CHANNEL).assertExists()
        onNodeWithText(Messages.NEW_CHAT_PC).assertDoesNotExist()
        onNodeWithText(Messages.NEW_TEXT_CHANNEL).performClick()
        // New channel: Text channel | Voice channel, who will see it, a name. No Chat choice.
        onAllNodesWithText(Messages.NEW_CHANNEL).assertCountEquals(2) // the dialog's title over the list's link
        onNodeWithText(Messages.CHANNEL_NAME).assertExists()
        onNodeWithText(Messages.TEXT_CHANNEL).assertExists()
        onNodeWithText("Chat").assertDoesNotExist()
        onNodeWithText("Only D&D can see this channel.").assertExists() // it goes in Tabletop, the first category, locked
        onNode(hasSetTextAction()).performTextInput("games")
        onNodeWithText("Create").performClick()
        assertEquals(listOf("text games"), made)
        // The menu's New voice channel opens the same dialog on Voice channel.
        onNodeWithContentDescription(Messages.SERVER_MENU).performClick()
        onAllNodesWithText(Messages.NEW_VOICE_CHANNEL).onLast().performClick()
        onAllNodesWithText(Messages.NEW_CHANNEL).assertCountEquals(2)
        onNode(hasSetTextAction()).performTextInput("Lounge 2")
        onNodeWithText("Create").performClick()
        assertEquals(listOf("text games", "voice s1 Lounge 2"), made)
    }

    @Test fun newChannelDialogSwitchesToVoice() = runComposeUiTest {
        val made = mutableListOf<String>()
        setContent {
            MjolnirTheme {
                NewChatDialog(
                    listOf(server()), onCreate = { _, n -> made += "private $n" }, onCreateChannel = { _, n -> made += "text $n" },
                    channelsOnly = true, category = "g", onCreateVoice = { _, n -> made += "voice $n" }, onClose = {},
                )
            }
        }
        onNodeWithText("Everyone in Friends can see this channel.").assertExists() // General has no lock
        onNodeWithText(Messages.VOICE_CHANNEL).performClick()
        onNode(hasSetTextAction()).performTextInput("Table 2")
        onNodeWithText("Create").performClick()
        assertEquals(listOf("voice Table 2"), made)
    }

    @Test fun emptyServerSaysNoChannelsYet() = runComposeUiTest {
        setContent { MjolnirTheme { ChatsTabContent(ui(list = emptyList()), ChatsActions(), now = { now }) } }
        onNodeWithText(Messages.noChannelsYet(canCreate = true)).assertExists()
        onNodeWithText(Messages.noChatsYet(Messages.NEW_CHAT_PC)).assertDoesNotExist()
    }

    @Test fun lockEditorDropsPeopleWhoLeft() = runComposeUiTest {
        val saved = mutableListOf<AccessUpdate>()
        // #staff is locked to Ann and to "gone", who has left the server since.
        val stale = chats.map { if (it.id == "c3") it.copy(access = Access(personIds = listOf("dee", "gone"))) else it }
        setContent {
            MjolnirTheme {
                ServerSettingsDialog(
                    ServerSettingsUi(server(), "ann", stale, rooms["s1"].orEmpty(), emptyList(), null, now, { it.name }),
                    ServerSettingsActions(onLockChat = { _, a -> saved += a }), onClose = {},
                )
            }
        }
        // Lock buttons in list order: TABLETOP, #campaign, Table, GENERAL, #general, #staff, Lounge.
        onAllNodesWithText(Messages.LOCK)[5].performClick()
        onNodeWithText("${Messages.WHO_CAN_SEE}: # staff").assertExists()
        onNodeWithText("☑ Dee").assertExists()
        onNodeWithText(Messages.SAVE).performClick()
        assertEquals(listOf<AccessUpdate>(AccessUpdate.Lock(Access(personIds = listOf("dee")))), saved)
    }

    @Test fun refusedActionShowsItsCopyInTheDialog() = runComposeUiTest {
        val api = FakeRelayApi().apply { me = ann; spaceList += server() }
        api.addChannel("s1", "general", owner = ann).also { api.chatState.setPlacement(it, "g", 0) }
        val scope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.Unconfined)
        val c = SpacesController({ api }, scope, { now }, serverFeatures = { true })
        c.refresh()
        setContent {
            MjolnirTheme {
                val notice by c.notice.collectAsState()
                ServerSettingsDialog(
                    ServerSettingsUi(c.spaces.value.single(), "ann", chats, rooms["s1"].orEmpty(), emptyList(), null, now, { it.name }, notice = notice),
                    ServerSettingsActions(onDeleteCategory = { c.deleteCategory("s1", it.id) }, onDismissNotice = c::dismissNotice), onClose = {},
                )
            }
        }
        // GENERAL still holds #general: the relay refuses, and the refusal shows here, where the delete was asked for.
        onAllNodesWithText(Messages.DELETE)[3].performClick() // TABLETOP, #campaign, Table, then GENERAL
        onNodeWithText(Messages.deleteCategoryConfirm("General")).assertExists()
        onAllNodesWithText(Messages.DELETE).onLast().performClick()
        onNodeWithText(Messages.CATEGORY_NOT_EMPTY).assertExists()
        onNodeWithText(Messages.DISMISS).performClick()
        onNodeWithText(Messages.CATEGORY_NOT_EMPTY).assertDoesNotExist()
        scope.cancel()
    }

    /** Ruling R-SR5: Save keeps a locked item locked even when nobody shows ticked; only Unlock opens it. */
    @Test fun deleteTextAndVoiceChannelsFromCategories() = runComposeUiTest { // owner addition
        val deleted = mutableListOf<String>()
        setContent {
            MjolnirTheme {
                ServerSettingsDialog(
                    ServerSettingsUi(server(), "ann", chats, rooms["s1"].orEmpty(), emptyList(), null, now, { it.name }),
                    ServerSettingsActions(onDeleteChat = { deleted += "chat ${it.id}" }, onDeleteRoom = { deleted += "room ${it.id}" }), onClose = {},
                )
            }
        }
        // Delete buttons in list order: TABLETOP, #campaign, Table, GENERAL, #general, #staff, Lounge.
        onAllNodesWithText(Messages.DELETE).assertCountEquals(7)
        onAllNodesWithText(Messages.DELETE)[5].performScrollTo().performClick() // #staff
        onNodeWithText(Messages.deleteChannelConfirm("staff", "Friends")).assertExists() // asks first
        assertEquals(emptyList(), deleted)
        onAllNodesWithText(Messages.DELETE).onLast().performClick()
        assertEquals(listOf("chat c3"), deleted)
        onAllNodesWithText(Messages.DELETE)[6].performScrollTo().performClick() // Lounge
        onNodeWithText(Messages.deleteVoiceRoomConfirm("Lounge")).assertExists()
        onAllNodesWithText(Messages.DELETE).onLast().performClick()
        assertEquals(listOf("chat c3", "room v1"), deleted)
    }

    @Test fun noDeleteWithoutTheRelaysRight() = runComposeUiTest {
        // Dee is not the admin and made none of them, but has Manage channels: Delete shows, as the relay allows; without
        // Manage channels (and not the creator) it would not.
        val mine = server(setOf(Permission.MANAGE_CHANNELS)).copy(adminId = "zed")
        setContent {
            MjolnirTheme {
                ServerSettingsDialog(ServerSettingsUi(mine, "dee", chats, rooms["s1"].orEmpty(), emptyList(), null, now, { it.name }), ServerSettingsActions(), onClose = {})
            }
        }
        onAllNodesWithText(Messages.DELETE).assertCountEquals(7) // Manage channels: as the relay allows
        assertTrue(app.mjolnir.client.canDeleteChannel(chats[0], "dee", mine))
        assertTrue(!app.mjolnir.client.canDeleteVoiceChannel(rooms.getValue("s1")[0], "dee", mine.copy(myPermissions = emptySet())))
    }

    @Test fun lockEditorSaveKeepsItLocked() = runComposeUiTest {
        val saved = mutableListOf<AccessUpdate>()
        var access by mutableStateOf<Access?>(Access(personIds = listOf("gone"))) // the last person on it left
        setContent {
            MjolnirTheme {
                val list = chats.map { if (it.id == "c3") it.copy(access = access) else it }
                ServerSettingsDialog(
                    ServerSettingsUi(server(), "ann", list, rooms["s1"].orEmpty(), emptyList(), null, now, { it.name }),
                    ServerSettingsActions(onLockChat = { _, a -> saved += a }), onClose = {},
                )
            }
        }
        onAllNodesWithText(Messages.LOCK)[5].performClick() // #staff
        onNodeWithText(Messages.SAVE).performClick()
        access = Access() // an empty lock, opened and saved unchanged
        onAllNodesWithText(Messages.LOCK)[5].performClick()
        onNodeWithText(Messages.SAVE).performClick()
        assertEquals(listOf<AccessUpdate>(AccessUpdate.Lock(Access()), AccessUpdate.Lock(Access())), saved)
        onAllNodesWithText(Messages.LOCK)[5].performClick()
        onNodeWithText(Messages.UNLOCK).performClick()
        assertEquals(AccessUpdate.Unlock, saved.last(), "only Unlock opens it")
    }

    /** A server with many categories, one of them with a long name: Move to… must show every choice, whole. */
    private fun crowded(): Space {
        val long = "A category with a very long name that never fits on one line of the dialog"
        val many = (0 until 14).map { Category("k$it", if (it == 3) long else "Category $it", it + 2) }
        return server().copy(categories = listOf(general, tabletop) + many)
    }

    /** [node] is drawn whole: nothing of it is clipped away by the dialog, a row or the window. */
    private fun assertWhole(node: androidx.compose.ui.semantics.SemanticsNode, what: String) {
        val shown = node.boundsInRoot
        assertTrue(shown.width >= node.size.width - 1 && shown.height >= node.size.height - 1, "$what is clipped: shown $shown of ${node.size}")
    }

    @Test fun moveToChoicesScrollAndShowWhole() = androidx.compose.ui.test.runDesktopComposeUiTest(800, 600) {
        val moved = mutableListOf<String>()
        val space = crowded()
        val long = chats + chat("c9", "a channel whose name is far too long for the row it sits in", "g", 2)
        setContent {
            MjolnirTheme {
                ServerSettingsDialog(
                    ServerSettingsUi(space, "ann", long, rooms["s1"].orEmpty(), emptyList(), null, now, { it.name }),
                    ServerSettingsActions(onMoveChat = { _, id -> moved += id }), onClose = {},
                )
            }
        }
        // Every row's Move to… and Lock show whole, beside a long name too.
        val moves = onAllNodesWithText(Messages.MOVE_TO + "…", useUnmergedTree = true)
        for (i in moves.fetchSemanticsNodes().indices) assertWhole(moves[i].performScrollTo().fetchSemanticsNode(), "Move to…")
        onAllNodesWithText(Messages.MOVE_TO + "…")[0].performScrollTo().performClick() // #campaign, first in list order
        onNodeWithText("${Messages.MOVE_TO}: # campaign").assertExists()
        // Each choice, down to the last, scrolls into view and shows whole on one line; a long name ends in an ellipsis.
        for (c in space.categories.sortedBy { it.position }) {
            val choice = onNodeWithText(c.name)
            // Scroll the choices (their own list) until this one is inside it.
            val list = onNodeWithTag(MOVE_TO_CHOICES_TAG, useUnmergedTree = true)
            val n = choice.fetchSemanticsNode()
            val box = list.fetchSemanticsNode().boundsInRoot
            val top = n.positionInRoot.y; val bottom = top + n.size.height
            val dy = if (bottom > box.bottom) bottom - box.bottom else if (top < box.top) top - box.top else 0f
            if (dy != 0f) list.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.ScrollBy) { it(0f, dy) }
            val node = choice.fetchSemanticsNode()
            assertWhole(node, c.name)
            assertTrue(node.boundsInRoot.bottom <= 600 && node.boundsInRoot.top >= 0, "${c.name} on screen: ${node.boundsInRoot}")
            assertTrue(node.size.height < 50, "${c.name} on one line: ${node.size}")
        }
        onNodeWithText(Messages.CANCEL).performScrollTo().assertIsDisplayed()
        onNodeWithText("Category 13").performClick()
        assertEquals(listOf("k13"), moved)
        // The owner's screen: the Move-to state at the smallest window, for checking by eye.
        onAllNodesWithText(Messages.MOVE_TO + "…")[0].performClick()
        val shot = File("build/screenshots").apply { mkdirs() }.resolve("server-settings-moveto-800x600.png")
        val image = org.jetbrains.skia.Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap())
        shot.writeBytes(image.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)!!.bytes)
    }

    @Test fun inviteLinksShowWholeWithCopy() = androidx.compose.ui.test.runDesktopComposeUiTest(800, 700) {
        val base = "https://a-rather-long-relay-name.my-home-network.example-dynamic-dns.org:8443"
        fun invite(code: String) = app.mjolnir.protocol.Invite(code, "s1", ann, 0, null, now + 3_600_000, now)
        val copied = mutableListOf<String>()
        setContent {
            MjolnirTheme {
                ServerSettingsDialog(
                    ServerSettingsUi(server(), "ann", chats, rooms["s1"].orEmpty(), listOf(invite("NEWCODE1"), invite("OLDCODE2")),
                        "$base/i/NEWCODE1", now, { it.name }, linkOf = { "$base/i/$it" }),
                    ServerSettingsActions(onCopy = { copied += it }), initialTab = ServerSettingsTab.INVITES, onClose = {},
                )
            }
        }
        onAllNodesWithText("$base/i/NEWCODE1", useUnmergedTree = true).assertCountEquals(2) // the new link and its row
        val links = onAllNodesWithText(base, substring = true, useUnmergedTree = true).fetchSemanticsNodes()
        assertEquals(3, links.size)
        for (node in links) {
            assertWhole(node, "link")
            val laidOut = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            node.config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action!!(laidOut)
            assertTrue(!laidOut.single().hasVisualOverflow, "the whole link shows, without an ellipsis")
        }
        mainClock.autoAdvance = false
        onAllNodesWithText(Messages.COPY)[0].performScrollTo().performClick()
        onAllNodesWithText(Messages.COPY).onLast().performScrollTo().performClick()
        assertEquals(listOf("$base/i/NEWCODE1", "$base/i/OLDCODE2"), copied)
        mainClock.advanceTimeBy(500)
        onAllNodesWithText(Messages.COPIED).assertCountEquals(2)
        val image = org.jetbrains.skia.Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap())
        File("build/screenshots").apply { mkdirs() }.resolve("server-settings-invites.png")
            .writeBytes(image.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)!!.bytes)
        mainClock.advanceTimeBy(2500)
        onAllNodesWithText(Messages.COPIED).assertCountEquals(0)
    }

    @Test fun rowButtonsNeverClippedWhenNarrow() = androidx.compose.ui.test.runDesktopComposeUiTest(360, 600) {
        val long = chats + chat("c9", "a channel whose name is far too long for the row it sits in", "g", 2)
        setContent {
            MjolnirTheme {
                ServerSettingsDialog(ServerSettingsUi(crowded(), "ann", long, rooms["s1"].orEmpty(), emptyList(), null, now, { it.name }), ServerSettingsActions(), onClose = {})
            }
        }
        for (label in listOf(Messages.MOVE_TO + "…", Messages.LOCK, Messages.RENAME, Messages.DELETE)) {
            val all = onAllNodesWithText(label, useUnmergedTree = true)
            for (i in all.fetchSemanticsNodes().indices) {
                val n = all[i].performScrollTo().fetchSemanticsNode()
                assertWhole(n, label)
                assertTrue(n.size.height < 30, "$label on one line: ${n.size}")
            }
        }
    }

    @Test fun settingsTabsOnlyWithPermission() = runComposeUiTest {
        var space by mutableStateOf(server())
        var self by mutableStateOf("ann")
        setContent {
            MjolnirTheme {
                ServerSettingsDialog(
                    ServerSettingsUi(space, self, chats, rooms["s1"].orEmpty(), emptyList(), null, now, { it.name }), ServerSettingsActions(), onClose = {},
                )
            }
        }
        for (tab in listOf("Categories", "Roles", "Invites", "Members")) onNodeWithText(tab).assertExists()
        // Dee holds only what @everyone gives: Create invites.
        space = server(setOf(Permission.CREATE_INVITES)); self = "dee"
        onNodeWithText("Invites").assertExists()
        onNodeWithText("Categories").assertDoesNotExist()
        onNodeWithText("Roles").assertDoesNotExist()
        onNodeWithText("Members").assertDoesNotExist()
        onNodeWithText(Messages.CREATE_LINK).assertExists()
    }

    @Test fun serverSettingsButtonOnlyWithATab() = runComposeUiTest {
        // The server's ▾ menu: Server settings with a tab of it; Invite people (and the header's invite icon) with Create invites.
        var space by mutableStateOf(server(setOf(Permission.CREATE_INVITES)))
        val opened = mutableListOf<SpaceDialog>()
        setContent { MjolnirTheme { ChatsTabContent(ui(space = space, self = "dee"), ChatsActions(onSpaceDialog = { opened += it }), now = { now }) } }
        onNodeWithContentDescription(Messages.SERVER_MENU).performClick()
        onNodeWithText(Messages.SERVER_SETTINGS).performClick()
        assertEquals(SpaceDialog.Settings(space), opened.single())
        onNodeWithContentDescription(Messages.SERVER_MENU).performClick()
        onNodeWithText(Messages.INVITE_PEOPLE).performClick()
        assertEquals(SpaceDialog.Settings(space, ServerSettingsTab.INVITES), opened.last())
        onNodeWithContentDescription(Messages.INVITE_PEOPLE).performClick()
        assertEquals(SpaceDialog.Settings(space, ServerSettingsTab.INVITES), opened.last())
        space = server(emptySet()).copy(roles = listOf(adminRole, dnd, everyone.copy(permissions = emptySet())))
        onNodeWithContentDescription(Messages.SERVER_MENU).performClick()
        onNodeWithText(Messages.SERVER_SETTINGS).assertDoesNotExist()
        onNodeWithText(Messages.INVITE_PEOPLE).assertDoesNotExist()
        onNodeWithContentDescription(Messages.INVITE_PEOPLE).assertDoesNotExist()
        onNodeWithText(Messages.LEAVE_SERVER).assertExists()
    }

    @Test fun joinByLink() = runTest {
        val api = FakeRelayApi().apply { offerInvite("ABCD2345", Space("s9", "Friends", "ann", listOf(ann))) }
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val c = SpacesController({ api }, scope, { now }, serverFeatures = { true })
        c.join("https://relay.example/i/ABCD2345"); advanceUntilIdle()
        assertEquals(JoinUi.Joined("Friends"), c.join.value)
        assertEquals(listOf("ABCD2345"), api.joinedCodes)
        assertEquals(listOf("s9"), c.spaces.value.map { it.id })
        c.dismissJoin()
        c.join("XXXX2345"); advanceUntilIdle()
        assertEquals(JoinUi.Failed(Messages.INVITE_EXPIRED), c.join.value)
        c.join("hello"); advanceUntilIdle()
        assertEquals(JoinUi.Failed(Messages.NOT_AN_INVITE), c.join.value)
        assertTrue(api.claimExpects.isEmpty(), "no old join codes on a servers relay")
        scope.cancel()
    }

    @Test fun joinServerDialogTakesALinkOrCode() = runComposeUiTest {
        val joined = mutableListOf<String>()
        var join by mutableStateOf<JoinUi>(JoinUi.Idle)
        setContent { MjolnirTheme { SpaceDialogHost(SpaceDialog.JoinServer, join, SpacesActions(onJoin = { joined += it }), onClose = {}) } }
        onNodeWithText(Messages.JOIN_A_SERVER).assertExists()
        onNode(hasSetTextAction()).performTextInput("https://relay.example/i/ABCD2345")
        onNodeWithText("Join").performClick()
        assertEquals(listOf("https://relay.example/i/ABCD2345"), joined)
        join = JoinUi.Failed(Messages.INVITE_EXPIRED)
        onNodeWithText("This invite has expired").assertExists()
        join = JoinUi.Joined("Friends")
        onNodeWithText("Joined Friends").assertExists()
    }

    @Test fun memberGrouping() = runComposeUiTest {
        setContent {
            MjolnirTheme {
                val base = ui()
                ChatsTabContent(
                    ChatsUi(
                        base.chats, base.invites, base.unread, base.selfId, base.adminSpaceIds, base.selectedId, base.messages, base.members, base.nicknameOf, null,
                        presence = mapOf("zed" to Presence(true, null, voiceRoomId = "v1")), voice = base.voice, servers = true, spaces = base.spaces,
                        server = "s1", accounts = true,
                    ),
                    ChatsActions(), now = { now },
                )
            }
        }
        for (heading in listOf("ADMIN — 1", "D&D — 1", "ONLINE — 1", "OFFLINE — 1")) onNodeWithText(heading).assertExists()
        assertTrue(onNodeWithText("ADMIN — 1").fetchSemanticsNode().boundsInRoot.top < onNodeWithText("D&D — 1").fetchSemanticsNode().boundsInRoot.top)
        assertTrue(onNodeWithText("ONLINE — 1").fetchSemanticsNode().boundsInRoot.top < onNodeWithText("OFFLINE — 1").fetchSemanticsNode().boundsInRoot.top)
        onNodeWithText("Away · active 12m ago").assertExists()
        onNodeWithText("In voice: Lounge").assertExists()
        onNodeWithText("Last seen 2h ago").assertExists()
    }

    @Test fun idleReportedAfterTenMinutes() = runTest {
        val sam = Account("acct-1", "sam", "Sam")
        val api = FakeRelayApi().apply { relayMode = RelayMode.SERVERS; account = sam; me = Peer("acct-1", "Sam", DeviceKind.PC) }
        File(dir, "config.json").writeText(
            """{"relayUrl":"https://a.example","deviceId":"dev-9","token":"tok","deviceName":"PC","session":{"mode":"SERVERS","account":{"id":"acct-1","username":"sam","displayName":"Sam"}}}""",
        )
        var idleMs: Long? = 9 * 60_000L + 59_000
        var clock = now
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val c = AppController(
            dir, scope, newUpdater = { offlineUpdater(dir, it) }, newVoiceAudio = { s, f -> DesktopAudioFactory(s, f) },
            systemIdleMillis = { idleMs }, clock = { clock },
        ) { _, _ -> api }
        assertTrue(c.serverFeatures.value)
        c.checkIdle(); advanceUntilIdle()
        assertEquals(emptyList(), api.idleReports, "9:59 without input is not idle yet")
        idleMs = 10 * 60_000L
        c.checkIdle(); advanceUntilIdle()
        assertEquals(listOf(true), api.idleReports)
        c.checkIdle(); advanceUntilIdle()
        assertEquals(listOf(true), api.idleReports, "told once")
        idleMs = 1_000
        c.checkIdle(); advanceUntilIdle()
        assertEquals(listOf(true, false), api.idleReports)

        // Without the OS idle time, the last input in the app window counts.
        idleMs = null
        c.noteInput()
        clock += 10 * 60_000L
        c.checkIdle(); advanceUntilIdle()
        assertEquals(listOf(true, false, true), api.idleReports)
        c.noteInput()
        c.checkIdle(); advanceUntilIdle()
        assertEquals(listOf(true, false, true, false), api.idleReports)
        scope.cancel()
    }

    /** Ruling R-SR2: the report says when the last input was, so Away reads "active 10m ago", not "just now". */
    @Test fun idleReportCarriesLastInput() = runTest {
        val sam = Account("acct-1", "sam", "Sam")
        val api = FakeRelayApi().apply { relayMode = RelayMode.SERVERS; account = sam; me = Peer("acct-1", "Sam", DeviceKind.PC) }
        File(dir, "config.json").writeText(
            """{"relayUrl":"https://a.example","deviceId":"dev-9","token":"tok","deviceName":"PC","session":{"mode":"SERVERS","account":{"id":"acct-1","username":"sam","displayName":"Sam"}}}""",
        )
        var idleMs: Long? = 12 * 60_000L // the PC was idle for 12 minutes when it next looked
        var clock = now
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val c = AppController(
            dir, scope, newUpdater = { offlineUpdater(dir, it) }, newVoiceAudio = { s, f -> DesktopAudioFactory(s, f) },
            systemIdleMillis = { idleMs }, clock = { clock },
        ) { _, _ -> api }
        c.checkIdle(); advanceUntilIdle()
        assertEquals(listOf<Long?>(now - 12 * 60_000L), api.idleLastActive)
        idleMs = 0
        c.checkIdle(); advanceUntilIdle()
        // Without the OS idle time: the last input in the app window.
        idleMs = null
        clock += 60_000
        c.noteInput()
        val input = clock
        clock += 10 * 60_000L
        c.checkIdle(); advanceUntilIdle()
        assertEquals(listOf<Long?>(now - 12 * 60_000L, null, input), api.idleLastActive)
        scope.cancel()
    }
}
