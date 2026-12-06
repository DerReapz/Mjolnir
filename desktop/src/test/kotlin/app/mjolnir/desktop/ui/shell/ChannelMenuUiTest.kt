@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package app.mjolnir.desktop.ui.shell

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.click
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.ComposeUiTest
import app.mjolnir.client.Messages
import app.mjolnir.client.ServerSettingsTab
import app.mjolnir.desktop.ui.ChatsActions
import app.mjolnir.desktop.ui.ChatsTabContent
import app.mjolnir.desktop.ui.ChatsUi
import app.mjolnir.desktop.ui.MjolnirTheme
import app.mjolnir.desktop.ui.ServerSettingsActions
import app.mjolnir.desktop.ui.SpaceDialog
import app.mjolnir.desktop.ui.VoiceActions
import app.mjolnir.desktop.ui.VoiceUi
import app.mjolnir.protocol.Access
import app.mjolnir.protocol.Category
import app.mjolnir.protocol.ChatKind
import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.Permission
import app.mjolnir.protocol.Role
import app.mjolnir.protocol.Space
import app.mjolnir.protocol.VoiceRoom
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Item 3: the channel column's right-click menu, per permission, and what each item opens. Item 1: the New channel link. */
class ChannelMenuUiTest {
    private val now = 1_700_000_000_000L
    private val ann = Peer("ann", "Ann", DeviceKind.PC, online = true)
    private val dee = Peer("dee", "Dee", DeviceKind.PHONE, online = true)
    private val adminRole = Role("r-admin", "Admin", "amber", 0, true, Permission.entries.toSet(), "admin")
    private val dnd = Role("r-dnd", "D&D", "purple", 1, true, emptySet())
    private val everyone = Role("r-all", "@everyone", "blue", 2, false, setOf(Permission.CREATE_INVITES), "everyone")
    private val tabletop = Category("t", "Tabletop", 0, Access(roleIds = listOf("r-dnd")))
    private val general = Category("g", "General", 1)
    private val empty = Category("e", "Empty", 2)

    private fun server(perms: Set<Permission> = Permission.entries.toSet()) = Space(
        "s1", "Friends", "ann", listOf(ann, dee), categories = listOf(general, tabletop, empty), roles = listOf(adminRole, dnd, everyone),
        myPermissions = perms, memberRoles = mapOf("ann" to listOf("r-admin"), "dee" to listOf("r-dnd")),
    )

    private fun chat(id: String, name: String, cat: String, pos: Int = 0) =
        ChatSummary(id, "s1", "Friends", name, "ann", 1, 1, true, null, kind = ChatKind.OPEN, categoryId = cat, position = pos)

    private val chats = listOf(chat("c1", "general", "g"), chat("c2", "campaign", "t"), chat("c3", "staff", "g", 1))
    private val rooms = mapOf("s1" to listOf(VoiceRoom("v1", "s1", "Lounge", "ann", categoryId = "g"), VoiceRoom("v2", "s1", "Table", "ann", categoryId = "t")))

    private fun ui(space: Space = server(), self: String = "ann", pins: List<String> = emptyList(), pinsAvailable: Boolean = true) = ChatsUi(
        chats, emptyList(), emptyMap(), self, if (self == space.adminId) setOf("s1") else emptySet(), null, emptyList(), emptyList(), { it.name }, notice = null,
        voice = VoiceUi(true, listOf(space), rooms), servers = true, spaces = listOf(space), server = "s1",
        pins = mapOf("s1" to pins), pinsAvailable = pinsAvailable,
    )

    private val allItems = listOf(
        Messages.NEW_CATEGORY, Messages.NEW_TEXT_CHANNEL, Messages.NEW_VOICE_CHANNEL, Messages.INVITE_PEOPLE, Messages.PIN_TO_TOP, Messages.UNPIN,
        Messages.EDIT_CHANNEL, Messages.EDIT_CATEGORY, Messages.DELETE_CATEGORY,
    )

    /** The menu's entries, as shown (inside the menu only: some labels are also elsewhere on screen). */
    private fun ComposeUiTest.menuShows(vararg labels: String) {
        val menu = onNodeWithContentDescription(Messages.CHANNEL_OPTIONS)
        menu.assertExistsCompat()
        for (l in allItems) {
            val shown = onAllNodesWithText(l).fetchSemanticsNodes().any { n -> generateSequence(n) { it.parent }.any { it.id == menu.fetchSemanticsNode().id } }
            assertEquals(l in labels, shown, "$l in the menu")
        }
    }

    private fun SemanticsNodeInteraction.assertExistsCompat() { fetchSemanticsNode() }

    private fun ComposeUiTest.pick(label: String) {
        val menuId = onNodeWithContentDescription(Messages.CHANNEL_OPTIONS).fetchSemanticsNode().id
        val nodes = onAllNodesWithText(label)
        val i = nodes.fetchSemanticsNodes().indexOfFirst { n -> generateSequence(n) { it.parent }.any { it.id == menuId } }
        nodes[i].performClick()
    }

    /** A click on the layer under the menu, in a corner the menus here never cover. */
    private fun ComposeUiTest.closeMenu() = onNodeWithTag(MENU_SCRIM_TAG).performMouseInput { click(Offset(2f, 2f)) }

    private fun SemanticsNodeInteraction.rightClick() = performMouseInput { rightClick(center) }

    @Test fun memberWithoutManageChannelsSeesOnlyInviteAndPin() = runComposeUiTest {
        setContent { MjolnirTheme { ChatsTabContent(ui(server(setOf(Permission.CREATE_INVITES)), self = "dee"), ChatsActions(), now = { now }) } }
        onNodeWithText("# general").rightClick()
        menuShows(Messages.INVITE_PEOPLE, Messages.PIN_TO_TOP)
        // A click outside closes it.
        closeMenu()
        onNodeWithContentDescription(Messages.CHANNEL_OPTIONS).assertDoesNotExist()
        // A heading: only Invite people (no New, no Edit); an older relay without pins: no Pin to top.
        onNodeWithText("▾ GENERAL").rightClick()
        menuShows(Messages.INVITE_PEOPLE)
    }

    @Test fun noMenuWhenNothingIsAllowed() = runComposeUiTest {
        setContent { MjolnirTheme { ChatsTabContent(ui(server(emptySet()).copy(roles = listOf(adminRole, dnd, everyone.copy(permissions = emptySet()))), self = "dee", pinsAvailable = false), ChatsActions(), now = { now }) } }
        onNodeWithText("# general").rightClick()
        onNodeWithContentDescription(Messages.CHANNEL_OPTIONS).assertDoesNotExist()
    }

    @Test fun manageChannelsSeesEverythingWhereItApplies() = runComposeUiTest {
        setContent { MjolnirTheme { ChatsTabContent(ui(pins = listOf("v2")), ChatsActions(), now = { now }) } }
        onNodeWithText("# general").rightClick()
        menuShows(Messages.NEW_CATEGORY, Messages.NEW_TEXT_CHANNEL, Messages.NEW_VOICE_CHANNEL, Messages.INVITE_PEOPLE, Messages.PIN_TO_TOP, Messages.EDIT_CHANNEL)
        closeMenu()
        // A pinned voice channel offers Unpin.
        onNodeWithText("Table").rightClick()
        menuShows(Messages.NEW_CATEGORY, Messages.NEW_TEXT_CHANNEL, Messages.NEW_VOICE_CHANNEL, Messages.INVITE_PEOPLE, Messages.UNPIN, Messages.EDIT_CHANNEL)
        closeMenu()
        // A heading with channels: Edit category, no Delete category; an empty one: both.
        onNodeWithText("▾ GENERAL").rightClick()
        menuShows(Messages.NEW_CATEGORY, Messages.NEW_TEXT_CHANNEL, Messages.NEW_VOICE_CHANNEL, Messages.INVITE_PEOPLE, Messages.EDIT_CATEGORY)
        closeMenu()
        onNodeWithText("▾ EMPTY").rightClick()
        menuShows(Messages.NEW_CATEGORY, Messages.NEW_TEXT_CHANNEL, Messages.NEW_VOICE_CHANNEL, Messages.INVITE_PEOPLE, Messages.EDIT_CATEGORY, Messages.DELETE_CATEGORY)
        closeMenu()
        // Empty space: only the New items and Invite people.
        onNodeWithTag(CHANNEL_LIST_TAG).performMouseInput { rightClick(Offset(width / 2f, height - 4f)) }
        menuShows(Messages.NEW_CATEGORY, Messages.NEW_TEXT_CHANNEL, Messages.NEW_VOICE_CHANNEL, Messages.INVITE_PEOPLE)
    }

    @Test fun newVoiceChannelOpensTheDialogOnVoiceInTheClickedCategory() = runComposeUiTest {
        val made = mutableListOf<String>()
        setContent {
            MjolnirTheme {
                ChatsTabContent(
                    ui(), ChatsActions(onCreateChannel = { _, n, cat -> made += "text $n $cat" }, onCreateVoiceChannel = { _, n, cat -> made += "voice $n $cat" }),
                    now = { now },
                )
            }
        }
        onNodeWithText("# campaign").rightClick() // in Tabletop
        pick(Messages.NEW_VOICE_CHANNEL)
        onNodeWithText("Only D&D can see this channel.").assertExists() // the hint of Tabletop, where it goes
        onNode(hasSetTextAction()).performTextInput("Dice")
        onNodeWithText("Create").performClick()
        // Empty space: New text channel goes in the first category (Tabletop), on Text channel.
        onNodeWithTag(CHANNEL_LIST_TAG).performMouseInput { rightClick(Offset(width / 2f, height - 4f)) }
        pick(Messages.NEW_TEXT_CHANNEL)
        onNode(hasSetTextAction()).performTextInput("dice")
        onNodeWithText("Create").performClick()
        assertEquals(listOf("voice Dice t", "text dice t"), made)
    }

    @Test fun newCategoryAndInvite() = runComposeUiTest {
        val made = mutableListOf<String>()
        val dialogs = mutableListOf<SpaceDialog>()
        setContent {
            MjolnirTheme {
                ChatsTabContent(
                    ui(), ChatsActions(onSpaceDialog = { dialogs += it }, serverEdits = { ServerSettingsActions(onCreateCategory = { made += it }) }), now = { now },
                )
            }
        }
        onNodeWithText("# general").rightClick()
        pick(Messages.NEW_CATEGORY)
        onNode(hasSetTextAction()).performTextInput("Music")
        onNodeWithText("Create").performClick()
        assertEquals(listOf("Music"), made)
        onNodeWithText("# general").rightClick()
        pick(Messages.INVITE_PEOPLE)
        // The existing Invite window: Server settings on Invites.
        assertEquals(SpaceDialog.Settings(server(), ServerSettingsTab.INVITES), dialogs.last())
    }

    @Test fun pinAndUnpin() = runComposeUiTest {
        val done = mutableListOf<String>()
        setContent {
            MjolnirTheme {
                ChatsTabContent(ui(pins = listOf("v2")), ChatsActions(onPin = { s, id -> done += "pin ${s.id} $id" }, onUnpin = { s, id -> done += "unpin ${s.id} $id" }), now = { now })
            }
        }
        onNodeWithText("# staff").rightClick()
        pick(Messages.PIN_TO_TOP)
        onNodeWithText("Table").rightClick()
        pick(Messages.UNPIN)
        assertEquals(listOf("pin s1 c3", "unpin s1 v2"), done)
    }

    @Test fun pinnedGroupAtTheTopInPinOrder() = runComposeUiTest {
        setContent { MjolnirTheme { ChatsTabContent(ui(pins = listOf("v2", "c3")), ChatsActions(), now = { now }) } }
        fun top(text: String) = onNodeWithText(text).fetchSemanticsNode().boundsInRoot.top
        val pinned = top(Messages.PINNED.uppercase())
        assertTrue(pinned < top("Table") && top("Table") < top("# staff"), "Pinned, then Table, then #staff (pin order)")
        assertTrue(top("# staff") < top("▾ TABLETOP"), "the Pinned group comes before the categories")
        // Each shows once: no longer under its category.
        onAllNodesWithText("# staff").assertCountEquals(1)
        onAllNodesWithText("Table").assertCountEquals(1)
    }

    @Test fun editChannelRenamesAndMoves() = runComposeUiTest {
        val done = mutableListOf<String>()
        setContent {
            MjolnirTheme {
                ChatsTabContent(
                    ui(), ChatsActions(serverEdits = {
                        ServerSettingsActions(
                            onRenameChat = { c, n -> done += "rename ${c.id} $n" }, onMoveChat = { c, cat -> done += "move ${c.id} $cat" },
                            onDeleteChat = { done += "delete ${it.id}" },
                        )
                    }),
                    now = { now },
                )
            }
        }
        onNodeWithText("# general").rightClick()
        pick(Messages.EDIT_CHANNEL)
        onNodeWithText(Messages.EDIT_CHANNEL).assertExists() // the dialog's title
        onNode(hasSetTextAction()).performTextClearance()
        onNode(hasSetTextAction()).performTextInput("lobby")
        onNodeWithText("Tabletop").performClick() // the category picker
        onNodeWithText(Messages.SAVE).performClick()
        assertEquals(listOf("rename c1 lobby", "move c1 t"), done)
        // Delete asks first (the existing confirmation).
        onNodeWithText("# general").rightClick()
        pick(Messages.EDIT_CHANNEL)
        onNodeWithText(Messages.LOCK).assertExists()
        onNodeWithText(Messages.DELETE).performClick()
        onNodeWithText(Messages.deleteChannelConfirm("general", "Friends")).assertExists()
        onNodeWithText(Messages.DELETE).performClick()
        assertEquals("delete c1", done.last())
    }

    @Test fun editAndDeleteCategory() = runComposeUiTest {
        val done = mutableListOf<String>()
        setContent {
            MjolnirTheme {
                ChatsTabContent(
                    ui(), ChatsActions(serverEdits = {
                        ServerSettingsActions(onRenameCategory = { c, n -> done += "rename ${c.id} $n" }, onDeleteCategory = { done += "delete ${it.id}" })
                    }),
                    now = { now },
                )
            }
        }
        onNodeWithText("▾ EMPTY").rightClick()
        pick(Messages.EDIT_CATEGORY)
        onNode(hasSetTextAction()).performTextClearance()
        onNode(hasSetTextAction()).performTextInput("Spare")
        onNodeWithText(Messages.SAVE).performClick()
        onNodeWithText("▾ EMPTY").rightClick()
        pick(Messages.DELETE_CATEGORY)
        onNodeWithText(Messages.deleteCategoryConfirm("Empty")).assertExists()
        onNodeWithText(Messages.DELETE).performClick()
        assertEquals(listOf("rename e Spare", "delete e"), done)
    }

    @Test fun newChannelLinkOpensTheDialogOnText() = runComposeUiTest {
        val made = mutableListOf<String>()
        setContent {
            MjolnirTheme {
                ChatsTabContent(ui(), ChatsActions(onCreateChannel = { _, n, cat -> made += "text $n $cat" }, voice = VoiceActions(onCreateRoom = { _, n -> made += "voice $n" })), now = { now })
            }
        }
        // Item 1: the link under the categories says New channel (no more New voice channel link).
        onNodeWithText(Messages.NEW_VOICE_CHANNEL).assertDoesNotExist()
        onNodeWithTag(NEW_CHANNEL_LINK_TAG).performClick()
        onAllNodesWithText(Messages.NEW_CHANNEL).assertCountEquals(2) // the link, and the dialog's title
        onNodeWithText(Messages.TEXT_CHANNEL).assertExists()
        onNodeWithText(Messages.VOICE_CHANNEL).assertExists()
        onNode(hasSetTextAction()).performTextInput("dice")
        onNodeWithText("Create").performClick()
        // Text channel by default, in the category the link sits under (the last one).
        assertEquals(listOf("text dice e"), made)
    }

    @Test fun categoryPlusOpensTheSameDialog() = runComposeUiTest {
        val made = mutableListOf<String>()
        setContent {
            MjolnirTheme {
                ChatsTabContent(ui(), ChatsActions(onCreateChannel = { _, n, cat -> made += "text $n $cat" }, onCreateVoiceChannel = { _, n, cat -> made += "voice $n $cat" }), now = { now })
            }
        }
        onNodeWithContentDescription(Messages.addChannelTo("General")).performClick()
        onNodeWithText(Messages.VOICE_CHANNEL).performClick()
        onNode(hasSetTextAction()).performTextInput("Lounge 2")
        onNodeWithText("Create").performClick()
        assertEquals(listOf("voice Lounge 2 g"), made)
    }
}
