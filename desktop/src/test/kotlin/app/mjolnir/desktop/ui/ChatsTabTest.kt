@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package app.mjolnir.desktop.ui

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import app.mjolnir.client.Messages
import app.mjolnir.protocol.ChatEvent
import app.mjolnir.protocol.ChatKind
import app.mjolnir.protocol.ChatInvite
import app.mjolnir.protocol.ChatMessage
import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.InviteState
import app.mjolnir.protocol.MessageReceipt
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.Receipt
import app.mjolnir.protocol.Space
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import androidx.compose.ui.test.onRoot

class ChatsTabTest {
    private val me = Peer("me", "This PC", DeviceKind.PC)
    private val fred = Peer("fred", "Fred's phone", DeviceKind.PHONE)
    private val zed = Peer("zed", "Zed's laptop", DeviceKind.PC)
    private val link = "https://lakeside-cabins.example/booking/2214"
    private val at = 1_700_000_000_000L

    private fun chat(
        id: String = "c1", name: String = "Holiday planning", space: String = "Friends", spaceId: String = "s1",
        owner: String = "me", member: Boolean = true, last: ChatMessage? = null, kind: ChatKind = ChatKind.PRIVATE, muted: Boolean = false,
    ) = ChatSummary(id, spaceId, space, name, owner, rev = 5, readRev = 0, member = member, lastMessage = last, kind = kind, muted = muted)

    private fun msg(
        id: String, author: Peer, text: String?, rev: Long = 1, edited: Long? = null, deleted: Boolean = false,
        byAdmin: Boolean = false, event: ChatEvent? = null, mentions: List<String> = emptyList(),
    ) = ChatMessage(id, "c1", author, rev, at + rev * 60_000, edited, deleted, byAdmin, text, event, mentions)

    private fun ui(
        chats: List<ChatSummary> = listOf(chat()), selected: String? = "c1", messages: List<ChatMessage> = emptyList(),
        invites: List<ChatInvite> = emptyList(), unread: Map<String, Int> = emptyMap(), adminOf: Set<String> = emptySet(),
        members: List<Peer> = listOf(me, fred), receipts: List<Receipt> = emptyList(), unreadMentions: Set<String> = emptySet(),
        server: String? = "s1",
    ) = ChatsUi(chats, invites, unread, "me", adminOf, selected, messages, members, { it.name }, notice = null, receipts = receipts, unreadMentions = unreadMentions, server = server)

    private fun androidx.compose.ui.test.ComposeUiTest.show(ui: ChatsUi, actions: ChatsActions = ChatsActions()) =
        setContent { MjolnirTheme { ChatsTabContent(ui, actions, now = { at }) } }

    @Test fun listGroupsBySpaceWithUnread() = runComposeUiTest {
        // One server at a time (the rail picks it): Friends' chats, an unread dot on Game night; Work's chats aren't here.
        var server by mutableStateOf("s1")
        setContent {
            MjolnirTheme {
                ChatsTabContent(ui(
                    chats = listOf(chat(), chat("c2", "Game night"), chat("c3", "Design review", "Work", "s2")),
                    selected = null, unread = mapOf("c2" to 3), server = server,
                ), ChatsActions(), now = { at })
            }
        }
        onNodeWithText("Friends").assertExists() // the server's header
        onNodeWithText("Game night").assertExists()
        onNodeWithText("Design review").assertDoesNotExist()
        onAllNodesWithContentDescription(app.mjolnir.client.Messages.UNREAD).assertCountEquals(1) // Game night's unread
        server = "s2"
        onNodeWithText("Work").assertExists()
        onNodeWithText("Design review").assertExists()
        onNodeWithText("Game night").assertDoesNotExist()
    }

    @Test fun approvalCardShowsInviterAndName() = runComposeUiTest {
        val invite = ChatInvite("i1", "c1", "Holiday planning", "Friends", zed, fred, InviteState.PENDING_APPROVAL)
        val log = mutableListOf<String>()
        show(ui(invites = listOf(invite)), ChatsActions(onApprove = { log += "approve ${it.id}" }, onDeny = { log += "deny ${it.id}" }))
        onNodeWithText("Fred's phone wants to add Zed's laptop", substring = true).assertExists()
        onNodeWithText("Approve").performClick()
        onNodeWithText("Deny").performClick()
        assertEquals(listOf("approve i1", "deny i1"), log)
    }

    @Test fun invitationCardJoinDecline() = runComposeUiTest {
        val invite = ChatInvite("i2", "c9", "Book club", "Friends", me, fred, InviteState.APPROVED)
        val log = mutableListOf<String>()
        show(ui(selected = null, invites = listOf(invite)), ChatsActions(onJoin = { log += "join ${it.id}" }, onDecline = { log += "decline ${it.id}" }))
        onNodeWithText("You're invited to Book club", substring = true).assertExists()
        onNodeWithText("Join").performClick()
        onNodeWithText("Decline").performClick()
        assertEquals(listOf("join i2", "decline i2"), log)
    }

    @Test fun adminViewTag() = runComposeUiTest {
        show(ui(chats = listOf(chat(member = false, spaceId = "s2", space = "Work")), selected = null, adminOf = setOf("s2"), server = "s2"))
        onNodeWithText("admin view").assertExists()
    }

    @Test fun adminOpeningAChatTheyAreNotInCanJoinInsteadOfTyping() = runComposeUiTest {
        var joined = 0
        show(ui(chats = listOf(chat(member = false)), adminOf = setOf("s1")), ChatsActions(onAdminJoin = { joined++ }))
        onNodeWithText("Message Holiday planning").assertDoesNotExist()
        onNodeWithText("Join").performClick()
        assertEquals(1, joined)
    }

    @Test fun ownMessageMenuHasEditDelete() = runComposeUiTest {
        show(ui(messages = listOf(msg("m1", me, "see $link"))))
        onNodeWithContentDescription("Message menu").performClick()
        onNodeWithText("Copy link").assertExists()
        onNodeWithText("Edit").assertExists()
        onNodeWithText("Delete").assertExists()
    }

    @Test fun othersMessageMenuHasCopyLinkOnly() = runComposeUiTest {
        val copied = mutableListOf<String>()
        show(ui(messages = listOf(msg("m1", fred, "Found it $link and https://second.example"))), ChatsActions(onCopy = { copied += it }))
        onNodeWithContentDescription("Message menu").performClick()
        onNodeWithText("Edit").assertDoesNotExist()
        onNodeWithText("Delete").assertDoesNotExist()
        onNodeWithText("Copy link").performClick()
        assertEquals(listOf(link), copied) // the first link
    }

    @Test fun messageWithoutLinkHasNoCopyLinkAndNoMenuForOthers() = runComposeUiTest {
        show(ui(messages = listOf(msg("m1", fred, "no links here"))))
        onNodeWithContentDescription("Message menu").assertDoesNotExist()
    }

    @Test fun adminSeesDeleteOnOthers() = runComposeUiTest {
        val deleted = mutableListOf<String>()
        show(ui(messages = listOf(msg("m1", fred, "hello")), adminOf = setOf("s1")), ChatsActions(onDeleteMessage = { deleted += it.id }))
        onNodeWithContentDescription("Message menu").performClick()
        onNodeWithText("Edit").assertDoesNotExist() // the admin cannot edit other people's text
        onNodeWithText("Delete").performClick()
        assertEquals(listOf("m1"), deleted)
    }

    // ---- flat rows (DesktopServer, ruling R-L1a) ----

    @Test fun messageTimeIsTheArtboardsWeekdayAndClock() {
        val zone = java.time.ZoneId.systemDefault()
        fun ms(d: java.time.LocalDateTime) = d.atZone(zone).toInstant().toEpochMilli()
        val now = ms(java.time.LocalDateTime.of(2026, 12, 4, 20, 0)) // a Friday
        val wed = java.time.LocalDateTime.of(2026, 12, 2, 19, 4)
        assertEquals("19:04", messageTime(ms(java.time.LocalDateTime.of(2026, 12, 4, 19, 4)), now)) // today: the clock
        assertEquals(java.time.format.DateTimeFormatter.ofPattern("EEE", java.util.Locale.getDefault()).format(wed) + " 19:04", messageTime(ms(wed), now))
        val old = java.time.LocalDateTime.of(2026, 11, 3, 19, 4)
        assertEquals(java.time.format.DateTimeFormatter.ofPattern("d MMM", java.util.Locale.getDefault()).format(old) + " 19:04", messageTime(ms(old), now))
    }

    @Test fun consecutiveMessagesFromOneAuthorShareAHeader() {
        val a = msg("a", fred, "one", rev = 1)
        assertTrue(startsGroup(null, a))
        assertFalse(startsGroup(a, msg("b", fred, "two", rev = 3))) // 2 minutes later
        assertTrue(startsGroup(a, msg("b", me, "two", rev = 2))) // someone else
        assertTrue(startsGroup(a, msg("b", fred, "two", rev = 7))) // 6 minutes later
        assertTrue(startsGroup(msg("e", fred, null, rev = 1, event = ChatEvent.MemberJoined("fred")), msg("b", fred, "hi", rev = 2))) // after a system line
        val zone = java.time.ZoneId.systemDefault()
        val late = java.time.LocalDate.of(2026, 12, 2).atTime(23, 59).atZone(zone).toInstant().toEpochMilli()
        assertTrue(startsGroup(a.copy(sentAtEpochMs = late), a.copy(id = "b", sentAtEpochMs = late + 2 * 60_000))) // past midnight
    }

    @Test fun messagesAreFlatLeftRowsWithNameAndTime() = runComposeUiTest {
        val fmt = java.time.format.DateTimeFormatter.ofPattern("HH:mm")
        fun clock(rev: Long) = fmt.format(java.time.Instant.ofEpochMilli(at + rev * 60_000).atZone(java.time.ZoneId.systemDefault()))
        show(ui(messages = listOf(msg("m1", fred, "one", 1), msg("m2", fred, "two", 2), msg("m3", me, "mine", 3), msg("m4", me, "also mine", 4))))
        // One header per run of messages: the name (yours too) and the time of its first message.
        onAllNodesWithText("Fred's phone").assertCountEquals(1)
        onAllNodesWithText("This PC").assertCountEquals(1)
        onAllNodesWithText(clock(1)).assertCountEquals(1)
        onAllNodesWithText(clock(2)).assertCountEquals(0)
        onAllNodesWithText(clock(3)).assertCountEquals(1)
        // Your own messages sit on the left like everyone's.
        val width = onRoot().fetchSemanticsNode().boundsInRoot.width
        assertTrue(onNodeWithText("mine").fetchSemanticsNode().boundsInRoot.left < width / 2, "own message on the left")
        assertEquals(onNodeWithText("one").fetchSemanticsNode().boundsInRoot.left, onNodeWithText("mine").fetchSemanticsNode().boundsInRoot.left)
    }

    @Test fun editedLabelShown() = runComposeUiTest {
        show(ui(messages = listOf(msg("m1", me, "Perfect", edited = at + 1))))
        onNodeWithText("(edited)", substring = true).assertExists()
    }

    @Test fun deletedShowsMessageDeleted() = runComposeUiTest {
        show(ui(messages = listOf(msg("m1", fred, null, deleted = true), msg("m2", fred, null, rev = 2, deleted = true, byAdmin = true))))
        onNodeWithText("Message deleted").assertExists()
        onNodeWithText("Deleted by the server admin").assertExists()
        onNodeWithContentDescription("Message menu").assertDoesNotExist()
    }

    @Test fun moderatorDeleteSaysModerator() = runComposeUiTest {
        show(ui(messages = listOf(msg("m1", fred, null, deleted = true).copy(deletedByModerator = true))))
        onNodeWithText("Deleted by a moderator").assertExists()
        onNodeWithText("Deleted by the server admin").assertDoesNotExist()
    }

    @Test fun systemLinesAreCentredCopy() = runComposeUiTest {
        show(ui(messages = listOf(
            msg("e1", fred, null, 1, event = ChatEvent.MemberJoined("fred")),
            msg("e2", fred, null, 2, event = ChatEvent.MemberLeft("fred")),
            msg("e3", me, null, 3, event = ChatEvent.MemberRemoved("zed", byAdmin = true)),
            msg("e4", me, null, 4, event = ChatEvent.OwnerChanged("fred")),
            msg("e5", me, null, 5, event = ChatEvent.Renamed("Trip")),
        ), members = listOf(me, fred, zed)))
        onNodeWithText("Fred's phone joined").assertExists()
        onNodeWithText("Fred's phone left").assertExists()
        onNodeWithText("Zed's laptop · Removed by the server admin").assertExists()
        onNodeWithText("Fred's phone is now the owner").assertExists()
        onNodeWithText("Renamed to Trip").assertExists()
    }

    @Test fun emptyStatesSayWhereNewChatIs() = runComposeUiTest {
        var state by mutableStateOf(ui(chats = emptyList(), selected = null))
        setContent { MjolnirTheme { ChatsTabContent(state, ChatsActions(), now = { at }) } }
        onNodeWithText(app.mjolnir.client.Messages.noChatsYet(app.mjolnir.client.Messages.NEW_CHAT_PC)).assertExists()
        onNodeWithText("No chats yet. Start one with New chat… in the server menu.").assertExists()
        state = ui(selected = null)
        onNodeWithText(app.mjolnir.client.Messages.CHOOSE_A_CHAT).assertExists()
    }

    @Test fun composerPlaceholderNamesChat() = runComposeUiTest {
        show(ui())
        onNodeWithText("Message Holiday planning").assertExists()
    }

    @Test fun composerSendsTypedText() = runComposeUiTest {
        val sent = mutableListOf<String>()
        show(ui(), ChatsActions(onSend = { text, _ -> sent += text; true }))
        onNodeWithText("Send").performClick() // empty: nothing
        assertEquals(emptyList(), sent)
        onNode(hasSetTextAction()).performTextInput("  hello there ")
        onNodeWithText("Message Holiday planning").assertDoesNotExist() // the placeholder gives way to the text
        onNodeWithText("Send").performClick()
        waitForIdle()
        assertEquals(listOf("hello there"), sent)
    }

    // ---- mentions and receipts ----

    @Test fun receiptLineUnderLatestOwnMessage() = runComposeUiTest {
        val mine = listOf(msg("m1", me, "first", rev = 1), msg("m2", me, "second", rev = 2), msg("m3", fred, "reply", rev = 3))
        show(ui(
            messages = mine, members = listOf(me, fred, zed),
            receipts = listOf(Receipt("me", 3, 3), Receipt("fred", 3, 2, 10, 20), Receipt("zed", 2, 1, 11, 12)),
        ))
        // Only under the latest message of mine (m2): Fred read it, Zed has only seen it.
        onNodeWithText("Read by Fred's phone · Seen by Zed's laptop").assertExists()
        onNodeWithText("Read by", substring = true).assertExists() // exactly one such line
    }

    @Test fun receiptLineSaysEveryoneOnceAllRead() = runComposeUiTest {
        show(ui(messages = listOf(msg("m1", me, "hi", rev = 1)), receipts = listOf(Receipt("me", 1, 1), Receipt("fred", 1, 1, 5, 6))))
        onNodeWithText("Read by everyone").assertExists()
    }

    @Test fun noReceiptLineWhileNobodyHasSeenIt() = runComposeUiTest {
        show(ui(messages = listOf(msg("m1", me, "hi", rev = 1)), receipts = listOf(Receipt("me", 1, 1), Receipt("fred", 0, 0))))
        onNodeWithText("Read by", substring = true).assertDoesNotExist()
        onNodeWithText("Seen by", substring = true).assertDoesNotExist()
    }

    @Test fun infoListsReadAndSeen() = runComposeUiTest {
        show(ui(
            messages = listOf(msg("m1", me, "hello", rev = 2)), members = listOf(me, fred, zed),
            receipts = listOf(Receipt("me", 2, 2), Receipt("fred", 2, 2, 10, 20), Receipt("zed", 2, 1, 11, 12)),
        ))
        onNodeWithContentDescription("Message menu").performClick()
        onNodeWithText("Info").performClick()
        onNodeWithContentDescription("Message info").assertExists()
        onNodeWithText("READ").assertExists(); onNodeWithText("SEEN").assertExists()
        onNodeWithText("Fred's phone").assertExists(); onNodeWithText("Zed's laptop").assertExists()
    }

    @Test fun infoTimesArePerMessage() = runComposeUiTest {
        val fmt = java.time.format.DateTimeFormatter.ofPattern("HH:mm")
        fun at(ms: Long) = fmt.format(java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()))
        val early = 1_700_000_000_000L; val late = early + 3 * 3_600_000L
        show(
            ui(
                messages = listOf(msg("m1", me, "first", rev = 1), msg("m2", me, "second", rev = 2)),
                receipts = listOf(Receipt("me", 2, 2), Receipt("fred", 2, 2, late, late)),
            ),
            ChatsActions(onLoadReceipts = { m -> listOf(if (m.id == "m1") MessageReceipt("fred", early, early) else MessageReceipt("fred", late, late)) }),
        )
        onAllNodesWithContentDescription("Message menu")[0].performClick() // the older message
        onNodeWithText("Info").performClick()
        waitForIdle()
        onAllNodesWithText(at(early)).assertCountEquals(1) // Fred read it then: the time of that message
        onAllNodesWithText(at(late)).assertCountEquals(0) // not Fred's latest
    }

    @Test fun infoOnlyOnOwnMessages() = runComposeUiTest {
        show(ui(messages = listOf(msg("m1", fred, "hello $link"))))
        onNodeWithContentDescription("Message menu").performClick()
        onNodeWithText("Info").assertDoesNotExist()
    }

    @Test fun atOpensPicker() = runComposeUiTest {
        val sent = mutableListOf<Pair<String, List<String>>>()
        show(ui(members = listOf(me, fred, zed)), ChatsActions(onSend = { text, mentions -> sent += text to mentions; true }))
        onNodeWithContentDescription("Mention picker").assertDoesNotExist()
        onNode(hasSetTextAction()).performTextInput("hi @")
        onNodeWithContentDescription("Mention picker").assertExists()
        onNodeWithText("Fred's phone").assertExists(); onNodeWithText("Zed's laptop").assertExists()
        onNodeWithText("This PC").assertDoesNotExist() // never yourself
        onNode(hasSetTextAction()).performTextInput("fr") // filtered as you type
        onNodeWithText("Zed's laptop").assertDoesNotExist()
        onNodeWithText("Fred's phone").performClick()
        onNodeWithContentDescription("Mention picker").assertDoesNotExist()
        onNodeWithText("Send").performClick()
        waitForIdle()
        assertEquals(listOf("hi @Fred's phone" to listOf("fred")), sent)
    }

    @Test fun mentionOfMeIsMarkedAndListShowsAt() = runComposeUiTest {
        show(ui(messages = listOf(msg("m1", fred, "hey @This PC", mentions = listOf("me"))), unreadMentions = setOf("c1")))
        onNodeWithText("hey @This PC").assertExists()
        onNodeWithText("@", useUnmergedTree = true).assertExists() // the list's marker
    }

    // ---- settings ----

    private fun settings(
        owner: String = "me", members: List<Peer> = listOf(me, fred), admin: Boolean = false, invites: List<ChatInvite> = emptyList(),
        actions: ChatSettingsActions = ChatSettingsActions(),
    ) = ChatSettings(chat(owner = owner), members, invites, "me", admin, { it.name }, actions)

    @Test fun leaveDisabledForOwner() = runComposeUiTest {
        setContent { MjolnirTheme { ChatSettingsDialog(settings(), onClose = {}) } }
        onNodeWithText("Leave chat").assertIsNotEnabled() // hand ownership over first
        onNodeWithText("Delete chat").assertExists()
        onNodeWithText("Make owner").assertExists() // on Fred
    }

    @Test fun soleOwnerSeesDeleteInsteadOfLeave() = runComposeUiTest { // ruling CC-R5
        setContent { MjolnirTheme { ChatSettingsDialog(settings(members = listOf(me)), onClose = {}) } }
        onNodeWithText("Leave chat").assertDoesNotExist()
        onNodeWithText("Delete chat").assertExists()
    }

    @Test fun memberCanLeaveButNotDelete() = runComposeUiTest {
        val left = mutableListOf<String>()
        setContent { MjolnirTheme { ChatSettingsDialog(settings(owner = "fred", actions = ChatSettingsActions(onLeave = { left += "left" })), onClose = {}) } }
        onNodeWithText("Delete chat").assertDoesNotExist()
        onNodeWithText("Make owner").assertDoesNotExist()
        onNodeWithText("Leave chat").assertIsEnabled().performClick()
        onNodeWithText("Leave Holiday planning?").assertExists() // asks first
        assertEquals(emptyList(), left)
    }

    @Test fun adminCanRemoveMembersAndDelete() = runComposeUiTest {
        val removed = mutableListOf<String>()
        setContent { MjolnirTheme { ChatSettingsDialog(settings(owner = "fred", admin = true, actions = ChatSettingsActions(onRemove = { removed += it.deviceId })), onClose = {}) } }
        onNodeWithText("Delete chat").assertExists()
        onNodeWithText("Remove").performClick() // Fred; the admin is not asked to remove itself
        onNodeWithText("Remove Fred's phone from Holiday planning?").assertExists() // asks first
        assertEquals(emptyList(), removed)
        onNodeWithText("Remove").performClick()
        assertEquals(listOf("fred"), removed)
    }

    @Test fun listPreviewNamesTheSubjectOfAnEvent() = runComposeUiTest {
        // The PC's list has no previews (the artboard); the chat's line names who was removed.
        val removed = msg("e1", me, null, 1, event = ChatEvent.MemberRemoved("zed", byAdmin = true))
        show(ui(chats = listOf(chat(last = removed)), selected = "c1", messages = listOf(removed), members = listOf(me, fred, zed)))
        onNodeWithText("Zed's laptop · Removed by the server admin").assertExists()
    }

    @Test fun dmOffersAddPeople() = runComposeUiTest { // owner decision: a DM grows into a group DM
        var adding = 0
        val dm = chat(name = "", space = "", spaceId = "", owner = "", kind = ChatKind.DM)
        setContent { MjolnirTheme { ChatSettingsDialog(ChatSettings(dm, listOf(me, fred), emptyList(), "me", false, { it.name }, ChatSettingsActions(onAddPeople = { adding++ }), title = "Fred's phone"), onClose = {}) } }
        onNodeWithText(Messages.ADD_PEOPLE).performClick()
        assertEquals(1, adding)
    }

    @Test fun addPeopleToDmSaysItBecomesAGroup() = runComposeUiTest {
        setContent { MjolnirTheme { AddPeopleDialog(listOf(zed), { it.name }, onAdd = {}, onClose = {}, note = Messages.ADD_PEOPLE_TO_DM_NOTE) } }
        onNodeWithText(Messages.ADD_PEOPLE_TO_DM_NOTE).assertExists()
        onNodeWithText("Zed's laptop").assertExists()
    }

    @Test fun emptyMemberListIsNotASoleOwner() = runComposeUiTest {
        setContent { MjolnirTheme { ChatSettingsDialog(settings(members = emptyList()), onClose = {}) } }
        onNodeWithText("Leave chat").assertExists() // members not loaded yet: do not claim the owner is alone
    }

    // ---- open channels ----

    @Test fun listShowsChannelsAbovePrivateChats() = runComposeUiTest {
        show(ui(chats = listOf(chat("c1", "Game night"), chat("c2", "general", kind = ChatKind.OPEN, owner = "fred")), selected = null))
        onNodeWithText("Friends").assertExists() // the server's header
        onNodeWithText("Channels").assertExists()
        onNodeWithText("# general").assertExists()
        onNodeWithText("Private chats").assertExists()
        val y = { t: String -> onNodeWithText(t).fetchSemanticsNode().boundsInRoot.top }
        assert(y("Channels") < y("# general") && y("# general") < y("Private chats") && y("Private chats") < y("Game night"))
    }

    @Test fun emptySectionHidesItsLabel() = runComposeUiTest {
        show(ui(chats = listOf(chat("c1", "Game night")), selected = null))
        onNodeWithText("Channels").assertDoesNotExist()
        onNodeWithText("Private chats").assertExists()
    }

    @Test fun mutedChatShowsMutedLabel() = runComposeUiTest {
        show(ui(chats = listOf(chat("c2", "general", kind = ChatKind.OPEN, muted = true)), selected = null, unread = mapOf("c2" to 4)))
        onNodeWithText("Muted").assertExists()
        onNodeWithContentDescription(app.mjolnir.client.Messages.UNREAD).assertExists() // still marked unread, dimmed
    }

    @Test fun newChannelCreatesWithNameOnly() = runComposeUiTest {
        val made = mutableListOf<String>()
        val space = Space("s1", "Friends", "me", listOf(me, fred))
        setContent { MjolnirTheme { NewChatDialog(listOf(space), onCreate = { _, n -> made += "chat $n" }, onCreateChannel = { sp, n -> made += "channel ${sp.id} $n" }, onClose = {}) } }
        onNodeWithText(Messages.TEXT_CHANNEL).performClick()
        onNodeWithText(Messages.TEXT_CHANNEL_NAME).assertExists()
        onNode(hasSetTextAction()).performTextInput("games")
        onNodeWithText("Create").performClick()
        assertEquals(listOf("channel s1 games"), made)
    }

    @Test fun channelSettingsHideInviteAndLeave() = runComposeUiTest {
        val open = chat(kind = ChatKind.OPEN, name = "general", space = "Home", owner = "fred")
        setContent { MjolnirTheme { ChatSettingsDialog(ChatSettings(open, listOf(me, fred), emptyList(), "me", false, { it.name }, ChatSettingsActions()), onClose = {}) } }
        onNodeWithText("Invite").assertDoesNotExist()
        onNodeWithText("Leave chat").assertDoesNotExist()
        onNodeWithText("Make owner").assertDoesNotExist()
        onNodeWithText("Everyone in Home can see this channel.").assertExists()
        onNodeWithText("Mute").assertExists()
    }

    @Test fun channelHeaderHasNoInvite() = runComposeUiTest {
        show(ui(chats = listOf(chat(kind = ChatKind.OPEN, name = "general", owner = "fred"))))
        onNodeWithText("Invite").assertDoesNotExist()
    }

    @Test fun emptyChannelShowsItsHintInTheConversation() = runComposeUiTest {
        var shown by mutableStateOf(ui(chats = listOf(chat(kind = ChatKind.OPEN, name = "general", owner = "fred"))))
        setContent { MjolnirTheme { ChatsTabContent(shown, ChatsActions(), now = { at }) } }
        // The header always says who sees a channel; the empty conversation says it too.
        onAllNodesWithText("Everyone in Friends can see this channel.").assertCountEquals(2)
        shown = ui(chats = listOf(chat(kind = ChatKind.OPEN, name = "general", owner = "fred")), messages = listOf(msg("m1", fred, "hi")))
        onAllNodesWithText("Everyone in Friends can see this channel.").assertCountEquals(1) // someone wrote: the hint goes
    }

    @Test fun emptyPrivateChatHasNoChannelHint() = runComposeUiTest {
        show(ui())
        onNodeWithText("Everyone in Friends can see this channel.").assertDoesNotExist() // neither in the header nor the conversation
    }

    @Test fun spaceAdminCannotRemoveFromAChannel() = runComposeUiTest {
        val open = chat(kind = ChatKind.OPEN, name = "general", owner = "fred")
        setContent { MjolnirTheme { ChatSettingsDialog(ChatSettings(open, listOf(me, fred), emptyList(), "me", true, { it.name }, ChatSettingsActions()), onClose = {}) } }
        onNodeWithText("Remove").assertDoesNotExist()
    }
}
