@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package app.mjolnir.desktop.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import app.mjolnir.client.Messages
import app.mjolnir.desktop.InviteUi
import app.mjolnir.desktop.JoinUi
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.Space
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A server's own actions in the new layout (before servers too: device mode, protocol 2): the ▾ menu (invite, rename,
 * delete, leave, take over, new chat), the member pane's options (make admin, remove) and the rail's "+" (create).
 * These were the Devices tab's space cards.
 */
class ServerMenuTest {
    private val me = Peer("me", "This PC", DeviceKind.PC, online = true)
    private val fred = Peer("fred", "Fred's phone", DeviceKind.PHONE, online = true)
    private val now = 1_700_000_000_000L
    private fun space(adminId: String, silent: Boolean = false) = Space("s1", "Friends", adminId, listOf(me, fred), silent)

    private fun ComposeUiTest.show(space: Space, invite: InviteUi? = null, actions: SpacesActions = SpacesActions()) = setContent {
        MjolnirTheme {
            ChatsTabContent(
                ChatsUi(
                    emptyList(), emptyList(), emptyMap(), "me", if (space.adminId == "me") setOf("s1") else emptySet(), null, emptyList(), emptyList(), { it.name },
                    notice = null, spaces = listOf(space), server = "s1", invite = invite,
                ),
                ChatsActions(spaces = actions),
                now = { now },
            )
        }
    }

    private fun ComposeUiTest.menu() = onNodeWithContentDescription(Messages.SERVER_MENU).performClick()
    private fun ComposeUiTest.top(text: String) = onNodeWithText(text).fetchSemanticsNode().boundsInRoot.top

    @Test fun adminCardOffersAdminActionsAndMarksTheAdmin() = runComposeUiTest {
        show(space("me"))
        // The admin heads the member list.
        assertTrue(top("ADMIN — 1") < top("This PC") && top("This PC") < top("ONLINE — 1") && top("ONLINE — 1") < top("Fred's phone"))
        menu()
        onNodeWithText(Messages.INVITE_PEOPLE).assertExists()
        onNodeWithText(Messages.RENAME_SERVER).assertExists()
        onNodeWithText(Messages.DELETE_SERVER).assertExists()
        onNodeWithText(Messages.LEAVE_SERVER).assertDoesNotExist()
        menu()
        onNodeWithText("Fred's phone").performClick() // on Fred only, not on this device
        onNodeWithText(Messages.MAKE_ADMIN).assertExists()
        onNodeWithText(Messages.REMOVE).assertExists()
    }

    @Test fun memberCardOffersLeaveAndTakeOverOnlyAfterThirtyDays() = runComposeUiTest {
        show(space("fred"))
        menu()
        onNodeWithText(Messages.LEAVE_SERVER).assertExists()
        onNodeWithText(Messages.TAKE_OVER_AS_ADMIN).assertDoesNotExist()
        onNodeWithText(Messages.DELETE_SERVER).assertDoesNotExist()
        menu()
        onNodeWithText("Fred's phone").performClick()
        onNodeWithText(Messages.REMOVE).assertDoesNotExist()
    }

    @Test fun silentAdminCanBeTakenOverAfterConfirming() = runComposeUiTest {
        var tookOver: Space? = null
        show(space("fred", silent = true), actions = SpacesActions(onTakeOver = { tookOver = it }))
        menu()
        onNodeWithText(Messages.TAKE_OVER_AS_ADMIN).performClick()
        assertEquals(null, tookOver) // asks first
        onNodeWithText("Take over Friends?").assertExists()
        onNodeWithText(Messages.TAKE_OVER_AS_ADMIN).performClick() // the dialog's (the menu closed)
        assertEquals("s1", tookOver?.id)
    }

    @Test fun deleteNeedsAConfirmation() = runComposeUiTest {
        val deleted = mutableListOf<String>()
        show(space("me"), actions = SpacesActions(onDelete = { deleted += it.id }))
        menu()
        onNodeWithText(Messages.DELETE_SERVER).performClick()
        onNodeWithText("Delete Friends?").assertExists()
        onNodeWithText("Cancel").performClick()
        assertEquals(emptyList(), deleted)
        menu()
        onNodeWithText(Messages.DELETE_SERVER).performClick()
        onNodeWithText(Messages.DELETE_SERVER).performClick()
        assertEquals(listOf("s1"), deleted)
    }

    @Test fun removeAndMakeAdminNeedAConfirmation() = runComposeUiTest {
        val log = mutableListOf<String>()
        show(space("me"), actions = SpacesActions(onRemove = { _, m -> log += "remove ${m.deviceId}" }, onMakeAdmin = { _, m -> log += "admin ${m.deviceId}" }))
        onNodeWithText("Fred's phone").performClick()
        onNodeWithText(Messages.REMOVE).performClick()
        onNodeWithText("Remove Fred's phone from Friends?").assertExists()
        onNodeWithText(Messages.REMOVE).performClick()
        onNodeWithText("Fred's phone").performClick()
        onNodeWithText(Messages.MAKE_ADMIN).performClick()
        onNodeWithText("Make Fred's phone admin of Friends?").assertExists()
        onNodeWithText(Messages.MAKE_ADMIN).performClick()
        assertEquals(listOf("remove fred", "admin fred"), log)
    }

    @Test fun inviteShowsCodeAndCountdown() = runComposeUiTest {
        var asked = 0
        show(space("me"), invite = InviteUi("s1", "ABC234", now + 300_000), actions = SpacesActions(onInvite = { asked++ }))
        onNodeWithContentDescription(Messages.INVITE_PEOPLE).performClick() // the header's invite icon
        assertEquals(1, asked) // a code is asked for
        onNodeWithText("ABC-234").assertExists()
        onNodeWithText("Expires in 5:00").assertExists()
    }

    @Test fun expiredInviteOffersAFreshCode() = runComposeUiTest {
        var asked = 0
        show(space("me"), invite = InviteUi("s1", "ABC234", now - 1), actions = SpacesActions(onInvite = { asked++ }))
        menu()
        onNodeWithText(Messages.INVITE_PEOPLE).performClick()
        onNodeWithText("Get a new code").performClick()
        assertEquals(2, asked)
    }

    @Test fun newSpaceDialogCreatesWithTheTypedName() = runComposeUiTest {
        val created = mutableListOf<String>()
        var joinShown = false
        setContent { MjolnirTheme { SpaceDialogHost(SpaceDialog.Add, JoinUi.Idle, SpacesActions(onCreate = { created += it }), onClose = {}, onOpen = { joinShown = it == SpaceDialog.JoinServer }) } }
        onNodeWithText(Messages.CREATE_A_SERVER).assertExists()
        onNodeWithText("Create").performClick() // disabled while the name is empty
        assertEquals(emptyList(), created)
        onNode(hasSetTextAction()).performTextInput("Work")
        onNodeWithText("Create").performClick()
        assertEquals(listOf("Work"), created)
        onNodeWithText(Messages.JOIN_A_SERVER).performClick() // or go on to join one
        assertTrue(joinShown)
    }

    @Test fun newChatOnAnyCardCreatesInThatSpace() = runComposeUiTest {
        val created = mutableListOf<Pair<String, String>>()
        setContent {
            MjolnirTheme {
                ChatsTabContent(
                    ChatsUi(emptyList(), emptyList(), emptyMap(), "me", emptySet(), null, emptyList(), emptyList(), { it.name }, notice = null, spaces = listOf(space("fred")), server = "s1"),
                    ChatsActions(onCreateChat = { s, name -> created += s.id to name }), now = { now },
                )
            }
        }
        menu() // a member's server, not the admin's
        onNodeWithText(Messages.NEW_CHAT_PC).performClick()
        onNode(hasSetTextAction()).performTextInput("Holiday planning")
        onNodeWithText("Create").performClick()
        assertEquals(listOf("s1" to "Holiday planning"), created)
    }

    @Test fun joinDialogShowsTheFlowStates() = runComposeUiTest {
        var join by mutableStateOf<JoinUi>(JoinUi.Idle)
        val joined = mutableListOf<String>()
        setContent {
            var open by mutableStateOf<SpaceDialog?>(SpaceDialog.Join)
            MjolnirTheme { SpaceDialogHost(open, join, SpacesActions(onJoin = { joined += it }), onClose = { open = null }) }
        }
        onNode(hasSetTextAction()).performTextInput("abc-234")
        onNodeWithText("Join").performClick()
        assertEquals(listOf("abc-234"), joined)
        join = JoinUi.Waiting("Fred's PC")
        onNodeWithText("Waiting for Fred's PC to accept…").assertExists()
        join = JoinUi.Joined("Friends")
        onNodeWithText("Joined Friends").assertExists()
        join = JoinUi.Failed("That's a pairing code. Use Pair a device.")
        onNodeWithText("That's a pairing code. Use Pair a device.").assertExists()
    }

    @Test fun memberShowsPresence() = runComposeUiTest {
        val ann = Peer("ann", "Ann's PC", DeviceKind.PC, online = true)
        val bo = Peer("bo", "Bo's phone", DeviceKind.PHONE, online = false, lastSeenMs = now - 5 * 60_000)
        show(Space("s1", "Friends", "me", listOf(me, ann, bo)))
        assertTrue(onAllNodesWithText("Online").fetchSemanticsNodes().size >= 2) // Ann in the pane (and the user panel)
        onNodeWithText("Last seen 5m ago").assertExists()
        onAllNodesWithText("OFFLINE — 1").assertCountEquals(1)
    }
}
