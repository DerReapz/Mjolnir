@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package app.mjolnir.desktop.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import app.mjolnir.client.FakeRelayApi
import app.mjolnir.client.FriendsTab
import app.mjolnir.client.Messages
import app.mjolnir.client.Presence
import app.mjolnir.client.RelayMode
import app.mjolnir.desktop.AppController
import app.mjolnir.desktop.MainTab
import app.mjolnir.desktop.offlineUpdater
import app.mjolnir.desktop.voice.DesktopAudioFactory
import app.mjolnir.protocol.Account
import app.mjolnir.protocol.ChatEvent
import app.mjolnir.protocol.ChatKind
import app.mjolnir.protocol.ChatMessage
import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.CallOutcome
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.FriendRequest
import app.mjolnir.protocol.FriendsView
import app.mjolnir.protocol.Peer
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir

class FriendsTabTest {
    @TempDir lateinit var dir: File

    private val now = 1_700_000_000_000L
    private val me = Peer("me", "Me", DeviceKind.PC)
    private val ann = Peer("ann", "Ann", DeviceKind.PC, online = true)
    private val bo = Peer("bo", "Bo", DeviceKind.PHONE, online = false, lastSeenMs = now - 2 * 3_600_000)
    private val cy = Peer("cy", "Cy", DeviceKind.PC)
    private val dee = Peer("dee", "Dee", DeviceKind.PC)
    private val view = FriendsView(
        friends = listOf(bo, ann),
        incoming = listOf(FriendRequest("r1", cy, me, now)),
        outgoing = listOf(FriendRequest("r2", me, dee, now)),
        blocked = emptyList(),
    )

    @Test fun tabsAndPendingBadge() = runComposeUiTest {
        var tab by mutableStateOf(FriendsTab.ONLINE)
        val messaged = mutableListOf<Peer>(); val called = mutableListOf<Peer>()
        val accepted = mutableListOf<String>(); val declined = mutableListOf<String>(); val cancelled = mutableListOf<String>()
        setContent {
            MjolnirTheme {
                FriendsTabContent(
                    FriendsUi(view, tab, presence = emptyMap(), nicknameOf = { it.name }, now = now),
                    FriendsActions(
                        onTab = { tab = it }, onMessage = { messaged += it }, onCall = { called += it },
                        onAccept = { accepted += it.id }, onDecline = { declined += it.id }, onCancel = { cancelled += it.id },
                    ),
                )
            }
        }
        fun tab(label: String) = onNode(hasText(label) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))
        for (label in listOf("Online", "All", "Pending", "Add Friend")) tab(label).assertExists()
        onNodeWithContentDescription("1 pending").assertExists() // the Pending tab's badge: requests waiting on me
        // Online: only Ann, with her status line and Message and Call.
        onNodeWithText("Ann").assertExists()
        onNodeWithText("Bo").assertDoesNotExist()
        onNodeWithContentDescription(Messages.messagePerson("Ann")).performClick()
        onNodeWithContentDescription(Messages.callPerson("Ann")).performClick()
        assertEquals(listOf(ann), messaged); assertEquals(listOf(ann), called)
        // All: everyone, by name.
        tab("All").performClick()
        assertTrue(onNodeWithText("Ann").fetchSemanticsNode().boundsInRoot.top < onNodeWithText("Bo").fetchSemanticsNode().boundsInRoot.top)
        onNodeWithText("Last seen 2h ago").assertExists()
        // Pending: incoming with Accept and Decline, outgoing with Cancel.
        tab("Pending").performClick()
        onNodeWithText("Cy").assertExists()
        onNodeWithText(Messages.WANTS_TO_BE_FRIENDS).assertExists()
        onNodeWithContentDescription(Messages.acceptRequest("Cy")).performClick()
        onNodeWithContentDescription(Messages.declineRequest("Cy")).performClick()
        onNodeWithText("Dee").assertExists()
        onNodeWithText(Messages.FRIEND_REQUEST_SENT).assertExists()
        onNodeWithContentDescription(Messages.cancelRequest("Dee")).performClick()
        assertEquals(listOf("r1"), accepted); assertEquals(listOf("r1"), declined); assertEquals(listOf("r2"), cancelled)
    }

    @Test fun sidebarShowsFriendsOnlyWithFriendFeatures() = runComposeUiTest {
        // The rail's Home (friends and DMs) shows only with friend features, carrying the requests to answer.
        var friends by mutableStateOf(false)
        setContent {
            MjolnirTheme {
                app.mjolnir.desktop.ui.shell.Rail(
                    home = friends, homeBadge = 2, servers = emptyList(), selected = app.mjolnir.desktop.ui.shell.RailSelection.Send,
                    onHome = {}, onServer = {}, onAdd = {}, onSend = {},
                )
            }
        }
        onNodeWithContentDescription(Messages.HOME_RAIL).assertDoesNotExist()
        friends = true
        onNodeWithContentDescription(Messages.HOME_RAIL).assertExists()
        onNodeWithText("2").assertExists()
    }

    @Test fun unfriendAndBlockAskFirst() = runComposeUiTest {
        val unfriended = mutableListOf<Peer>(); val blocked = mutableListOf<Peer>()
        setContent {
            MjolnirTheme {
                FriendsTabContent(
                    FriendsUi(view, FriendsTab.ALL, presence = emptyMap(), nicknameOf = { it.name }, now = now),
                    FriendsActions(onUnfriend = { unfriended += it }, onBlock = { blocked += it }),
                )
            }
        }
        onNodeWithContentDescription("Friend menu Ann").performClick()
        onNodeWithText(Messages.UNFRIEND).performClick()
        onNodeWithText("Unfriend Ann?").assertExists()
        onAllNodesWithText(Messages.UNFRIEND).onFirst().performClick() // the confirm button (the menu closed)
        assertEquals(listOf(ann), unfriended)
        onNodeWithContentDescription("Friend menu Bo").performClick()
        onNodeWithText(Messages.BLOCK).performClick()
        onNodeWithText("Block Bo? They won't be able to message, call or friend you.").assertExists()
        onAllNodesWithText(Messages.BLOCK).onFirst().performClick()
        assertEquals(listOf(bo), blocked)
    }

    @Test fun addFriendSendsRequest() = runComposeUiTest {
        val sent = mutableListOf<String>()
        var answer: String? = Messages.FRIEND_REQUEST_SENT
        setContent {
            MjolnirTheme {
                FriendsTabContent(
                    FriendsUi(view, FriendsTab.ADD_FRIEND, presence = emptyMap(), nicknameOf = { it.name }, now = now),
                    FriendsActions(onSendRequest = { sent += it; answer!! }),
                )
            }
        }
        onNodeWithText(Messages.ADD_A_FRIEND_BY_USERNAME.uppercase()).assertExists()
        onNode(hasSetTextAction()).performTextInput("bo_the_great")
        onNodeWithText(Messages.SEND_REQUEST).performClick()
        waitForIdle()
        assertEquals(listOf("bo_the_great"), sent)
        onNodeWithText(Messages.FRIEND_REQUEST_SENT).assertExists()
        // A refusal shows its copy, the same for an unknown name and a block.
        answer = Messages.NO_SUCH_USER
        onNode(hasSetTextAction()).performTextInput("x")
        onNodeWithText(Messages.SEND_REQUEST).performClick()
        waitForIdle()
        onNodeWithText("No one with that username accepts friend requests").assertExists()
    }

    @Test fun addFriendThroughTheController() = runTest {
        val sam = Account("acct-1", "sam", "Sam")
        val api = FakeRelayApi().apply { relayMode = RelayMode.FRIENDS; account = sam; me = Peer("acct-1", "Sam", DeviceKind.PC) }
        api.people["bo"] = bo
        File(dir, "config.json").writeText(
            """{"relayUrl":"https://a.example","deviceId":"dev-9","token":"tok","deviceName":"PC","session":{"mode":"FRIENDS","account":{"id":"acct-1","username":"sam","displayName":"Sam"}}}""",
        )
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val c = AppController(dir, scope, newUpdater = { offlineUpdater(dir, it) }, newVoiceAudio = { s, f -> DesktopAudioFactory(s, f) }) { _, _ -> api }
        assertTrue(c.friendFeatures.value)
        assertEquals(Messages.FRIEND_REQUEST_SENT, c.sendFriendRequest("bo"))
        assertEquals(listOf("Bo"), c.friends.view.value.outgoing.map { it.to.name })
        assertEquals(Messages.NO_SUCH_USER, c.sendFriendRequest("nobody"))
        // Message on a friend opens the DM on the Chats tab.
        api.addFriend(ann)
        c.messageFriend(ann); advanceUntilIdle()
        val dm = c.chats.chats.value.single()
        assertEquals(ChatKind.DM, dm.kind)
        assertEquals(dm.id, c.selectedChat.value)
        scope.cancel()
    }

    @Test fun dmListAndNewGroupDm() = runComposeUiTest {
        val dm = ChatSummary("dm-1", "", "", "", "", 3, 3, true, ChatMessage("m1", "dm-1", ann, 3, now, event = ChatEvent.Call(CallOutcome.MISSED)), kind = ChatKind.DM)
        val group = ChatSummary("g-1", "", "", "", "", 2, 2, true, null, kind = ChatKind.GROUP_DM)
        val names = mapOf("dm-1" to "Ann", "g-1" to "Bo, Cy")
        var newDm = 0
        val selected = mutableListOf<String>()
        var selectedDm by mutableStateOf<String?>(null)
        setContent {
            MjolnirTheme {
                ChatsTabContent(
                    ChatsUi(
                        listOf(dm, group), emptyList(), emptyMap(), "me", emptySet(), selectedDm, if (selectedDm == null) emptyList() else listOfNotNull(dm.lastMessage), emptyList(), { it.name }, notice = null,
                        friends = true, titleOf = { names.getValue(it.id) },
                    ),
                    ChatsActions(onSelect = { selected += it }, onNewDm = { newDm++ }),
                    now = { now },
                )
            }
        }
        onNodeWithText(Messages.DIRECT_MESSAGES.uppercase()).assertExists()
        onNodeWithText("Ann").assertExists()
        onNodeWithText("Bo, Cy").assertExists()
        onNodeWithText("Bo, Cy").performClick()
        assertEquals(listOf("g-1"), selected)
        onNodeWithContentDescription(Messages.NEW_MESSAGE).performClick()
        assertEquals(1, newDm)
        // Ann called me: the missed call shows in the DM, in the callee's wording.
        selectedDm = "dm-1"
        onNodeWithText("Missed call").assertExists()
    }

    @Test fun newGroupDmDialog() = runComposeUiTest {
        val made = mutableListOf<Pair<List<String>, String?>>()
        setContent { MjolnirTheme { NewDmDialog(listOf(bo, ann, cy), { it.name }, onCreate = { people, name -> made += people.map { it.deviceId } to name }, onClose = {}) } }
        onNodeWithText(Messages.NEW_DM).assertExists()
        onNodeWithText("Ann").performClick()
        onNodeWithText(Messages.GROUP_NAME_OPTIONAL).assertDoesNotExist() // one friend: a DM
        onNodeWithText("Bo").performClick()
        onNodeWithText(Messages.NEW_GROUP_DM).assertExists()
        onNode(hasSetTextAction()).performTextInput("Crew")
        onNodeWithText("Create").performClick()
        assertEquals<List<Pair<List<String>, String?>>>(listOf(listOf("ann", "bo") to "Crew"), made)
    }

    @Test fun blockedListUnblock() = runComposeUiTest {
        var blocked by mutableStateOf(listOf(bo))
        val unblocked = mutableListOf<Peer>()
        setContent { MjolnirTheme { PrivacySection(blocked, { it.name }, onUnblock = { unblocked += it; blocked = blocked - it }) } }
        onNodeWithText(Messages.PRIVACY.uppercase()).assertExists()
        onNodeWithText(Messages.BLOCKED).assertExists()
        onNodeWithText("Bo").assertExists()
        onNodeWithText(Messages.UNBLOCK).performClick()
        assertEquals(listOf(bo), unblocked)
        onNodeWithText("Bo").assertDoesNotExist()
        onNodeWithText(Messages.NOBODY_BLOCKED).assertExists()
        assertFalse(unblocked.isEmpty())
    }
}
