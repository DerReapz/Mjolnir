package app.mjolnir.client

import app.mjolnir.protocol.Account
import app.mjolnir.protocol.ChatKind
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.RelayEvent
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir

class FriendsClientTest {
    @TempDir lateinit var dir: File

    private suspend fun refused(block: suspend () -> Unit): RelayException {
        try { block() } catch (e: RelayException) { return e }
        fail("expected the relay to refuse")
    }

    @Test fun viewAndActions() = clientTest {
        val ann = newDevice("Ann", DeviceKind.PC)
        val bo = newDevice("Bo", DeviceKind.PHONE)
        val cy = newDevice("Cy", DeviceKind.PC)
        val dee = newDevice("Dee", DeviceKind.PC)
        val scope = CoroutineScope(SupervisorJob())
        try {
            val annF = FriendsController({ ann.api }, scope, enabled = { true })
            val boF = FriendsController({ bo.api }, scope, enabled = { true })

            // Send a request: the sender sees it outgoing, the other person incoming (the Pending badge counts those).
            assertEquals(Messages.FRIEND_REQUEST_SENT, annF.sendRequest(bo.username))
            assertEquals(listOf("Bo"), annF.view.value.outgoing.map { it.to.name })
            assertEquals(0, annF.pendingCount.value)
            boF.refresh()
            assertEquals(listOf("Ann"), boF.view.value.incoming.map { it.from.name })
            assertEquals(1, boF.pendingCount.value)
            boF.accept(boF.view.value.incoming.single().id)
            assertEquals(0, boF.pendingCount.value)
            annF.refresh()
            assertEquals(listOf("Bo"), annF.view.value.friends.map { it.name })

            // Decline and cancel.
            cy.api.sendFriendRequest(ann.username)
            annF.refresh()
            annF.decline(annF.view.value.incoming.single().id)
            assertTrue(annF.view.value.incoming.isEmpty())
            annF.sendRequest(dee.username)
            annF.cancel(annF.view.value.outgoing.single().id)
            assertTrue(annF.view.value.outgoing.isEmpty())

            // The tabs: Online holds friends online (Bo's device is not connected), All holds everyone.
            val view = annF.view.value
            assertEquals(listOf("Bo"), friendsIn(view, FriendsTab.ALL, emptyMap()).map { it.name })
            assertEquals(emptyList(), friendsIn(view, FriendsTab.ONLINE, emptyMap()).map { it.name })
            val bosId = view.friends.single().deviceId
            assertEquals(listOf("Bo"), friendsIn(view, FriendsTab.ONLINE, mapOf(bosId to Presence(online = true, lastSeenMs = null))).map { it.name })
            assertEquals(listOf(FriendsTab.ONLINE, FriendsTab.ALL, FriendsTab.PENDING, FriendsTab.ADD_FRIEND), FriendsTab.entries)
            assertEquals(listOf("Online", "All", "Pending", "Add Friend"), FriendsTab.entries.map { it.label })

            // Message: the DM with Bo, listed with the chats and shown as Bo.
            val chats = ChatController({ ann.api }, ChatStore(dir), scope, friendFeatures = { true }) { ann.accountId }
            val dm = chats.openDm(bosId)
            assertEquals(ChatKind.DM, dm.kind)
            chats.refresh()
            assertEquals(listOf(dm.id), chats.chats.value.filter { isDirect(it) }.map { it.id })
            assertEquals("Bo", chatDisplayName(dm, chats.members(dm.id).value, ann.accountId))
            chats.send(dm.id, "hi Bo")

            // A group DM: needs two friends besides the creator; named by its members until renamed.
            dee.api.sendFriendRequest(ann.username)
            annF.refresh()
            annF.accept(annF.view.value.incoming.single().id)
            val deesId = annF.view.value.friends.first { it.name == "Dee" }.deviceId
            val group = chats.createGroupDm(listOf(bosId, deesId), null)
            assertEquals(ChatKind.GROUP_DM, group.kind)
            assertEquals("Bo, Dee", chatDisplayName(group, chats.members(group.id).value, ann.accountId))
            assertEquals("Crew", chatDisplayName(group.copy(name = "Crew"), chats.members(group.id).value, ann.accountId))

            // Unfriend, then block and unblock: Blocked lists them in Settings → Privacy.
            annF.unfriend(deesId)
            assertEquals(listOf("Bo"), annF.view.value.friends.map { it.name })
            annF.block(bosId)
            assertEquals(listOf("Bo"), annF.view.value.blocked.map { it.name })
            assertTrue(annF.view.value.friends.isEmpty())
            annF.unblock(bosId)
            assertTrue(annF.view.value.blocked.isEmpty())

            // After the unfriend the DM stays readable, but sending is refused with the friends-only copy.
            val e = refused { chats.send(dm.id, "still there?") }
            assertEquals(Messages.ONLY_FRIENDS, Messages.chatError(e))
            assertEquals("You can only message friends", Messages.ONLY_FRIENDS)

            // FriendsChanged refreshes the view.
            bo.api.sendFriendRequest(ann.username)
            annF.onEvent(RelayEvent.FriendsChanged)
            withTimeoutOrFail { annF.pendingCount.value == 1 }
        } finally {
            scope.cancel()
        }
    }

    @Test fun dmGrowsIntoGroupDm() = clientTest {
        val ann = newDevice("Ann", DeviceKind.PC)
        val bo = newDevice("Bo", DeviceKind.PHONE)
        val cy = newDevice("Cy", DeviceKind.PC)
        val scope = CoroutineScope(SupervisorJob())
        try {
            val annF = FriendsController({ ann.api }, scope, enabled = { true })
            for (other in listOf(bo, cy)) {
                annF.sendRequest(other.username)
                val friendsOfOther = FriendsController({ other.api }, scope, enabled = { true })
                friendsOfOther.refresh()
                friendsOfOther.accept(friendsOfOther.view.value.incoming.single().id)
            }
            val annChats = ChatController({ ann.api }, ChatStore(File(dir, "ann")), scope, friendFeatures = { true }) { ann.accountId }
            val boChats = ChatController({ bo.api }, ChatStore(File(dir, "bo")), scope, friendFeatures = { true }) { bo.accountId }
            val dm = annChats.openDm(bo.accountId)
            annChats.send(dm.id, "hi Bo")
            boChats.refresh()
            val boDm = boChats.chats.value.single { it.id == dm.id }
            assertEquals(ChatKind.DM, boDm.kind)
            // Either person in a DM may add people; a channel or a chat one isn't in offers no such thing.
            assertTrue(canAddPeople(dm))
            assertTrue(canAddPeople(boDm))
            assertFalse(canAddPeople(dm.copy(member = false)))
            assertFalse(canAddPeople(dm.copy(kind = ChatKind.OPEN)))
            assertFalse(canAddPeople(dm.copy(kind = ChatKind.PRIVATE)))
            assertEquals(Messages.ADD_PEOPLE_TO_DM_NOTE, addPeopleNote(dm))
            assertEquals(null, addPeopleNote(dm.copy(kind = ChatKind.GROUP_DM)))

            // Ann adds Cy: the same chat, now a group DM, for Ann at once and for Bo when the relay tells him.
            val grown = annChats.addGroupDmMember(dm.id, cy.accountId)
            assertEquals(dm.id, grown.id)
            assertEquals(ChatKind.GROUP_DM, annChats.chats.value.single { it.id == dm.id }.kind)
            assertTrue(canAddPeople(grown))
            boChats.onEvent(RelayEvent.ChatChanged(dm.id, grown.rev))
            withTimeoutOrFail { boChats.chats.value.single { it.id == dm.id }.kind == ChatKind.GROUP_DM }
            assertEquals("Ann, Cy", chatDisplayName(boChats.chats.value.single { it.id == dm.id }, boChats.members(dm.id).value, bo.accountId))
            assertEquals(listOf("hi Bo"), boChats.messages(dm.id).value.mapNotNull { it.text })
        } finally {
            scope.cancel()
        }
    }

    @Test fun errorsToCopy() = clientTest {
        val ann = newDevice("Ann", DeviceKind.PC)
        val bo = newDevice("Bo", DeviceKind.PC)
        val scope = CoroutineScope(SupervisorJob())
        try {
            val annF = FriendsController({ ann.api }, scope, enabled = { true })
            // An unknown username and a request to someone who blocked you read the same.
            val unknown = refused { annF.sendRequest("nobody-here") }
            assertEquals("No one with that username accepts friend requests", Messages.friendError(unknown))
            bo.api.block(ann.accountId)
            val blocked = refused { annF.sendRequest(bo.username) }
            assertEquals(Messages.friendError(unknown), Messages.friendError(blocked))
            bo.api.unblock(ann.accountId)
            annF.sendRequest(bo.username)
            bo.api.acceptFriendRequest(bo.api.friends().incoming.single().id)
            assertEquals("You're already friends.", Messages.friendError(refused { annF.sendRequest(bo.username) }))
            // Not friends: no DM, no call.
            val stranger = newDevice("Cy", DeviceKind.PC)
            val chats = ChatController({ ann.api }, ChatStore(dir), scope, friendFeatures = { true }) { ann.accountId }
            assertEquals(Messages.ONLY_FRIENDS, Messages.friendError(refused { chats.openDm(stranger.accountId) }))
            // A group of more than 10.
            val full = refused { chats.createGroupDm((1..10).map { "p$it" }, null) }
            assertEquals("A group DM holds at most 10 people.", Messages.friendError(full))
            assertEquals("Pick at least two friends for a group DM.", Messages.friendError(refused { chats.createGroupDm(listOf(bo.accountId), null) }))
        } finally {
            scope.cancel()
        }
        // The limits, as the relay names them.
        fun copy(kind: RelayErrorKind, code: String) = Messages.friendError(RelayException(kind, code))
        assertEquals("You can have at most 500 friends.", copy(RelayErrorKind.ALREADY_SENT, "too_many_friends"))
        assertEquals("You have 100 friend requests waiting. Cancel some first.", copy(RelayErrorKind.ALREADY_SENT, "too_many_requests"))
        assertEquals("Too many friend requests. Try again later.", copy(RelayErrorKind.RATE_LIMITED, "rate_limited"))
        assertEquals("You can only message friends", copy(RelayErrorKind.NOT_PAIRED, "not_friends"))
        assertEquals("A group DM holds at most 10 people.", copy(RelayErrorKind.ALREADY_SENT, "group_full"))
        assertEquals("Can't reach the relay. Check your connection.", copy(RelayErrorKind.NETWORK, "down"))
        assertEquals(Messages.RELAY_OUTDATED, copy(RelayErrorKind.RELAY_OUTDATED, "HTTP 404"))
        // A send with files refused the same way says so in its failed bubble.
        assertEquals("Not sent: you can only message friends.", Messages.mediaNotSent(RelayException(RelayErrorKind.NOT_PAIRED, "not_friends")))
    }

    @Test fun belowProtocol4HidesFriends() = runTest {
        fun http(body: String) = HttpClient(MockEngine { respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json")) })
        assertEquals(RelayMode.SERVERS, probeRelayMode(http("""{"version":"1.0.300","protocol":3}"""), "https://r"))
        assertEquals(RelayMode.FRIENDS, probeRelayMode(http("""{"version":"1.0.400","protocol":4}"""), "https://r"))
        assertEquals(RelayMode.FRIENDS, probeRelayMode(http("""{"version":"1.0.500","protocol":5}"""), "https://r"))
        assertTrue(RelayMode.FRIENDS.serverFeatures && RelayMode.FRIENDS.friendFeatures && RelayMode.FRIENDS.hasAccounts)
        assertFalse(RelayMode.SERVERS.friendFeatures)

        val sam = Account("acct-1", "sam", "Sam")
        val fake = FakeRelayApi().apply { relayMode = RelayMode.SERVERS; account = sam; me = Peer("acct-1", "Sam", DeviceKind.PC) }
        val tokens = MemoryTokenStore("tok", "dev-9", SavedSession(RelayMode.SERVERS, sam))
        val accounts = AccountController(fake, tokens, this)
        accounts.refresh()
        assertTrue(accounts.serverFeatures.value)
        assertFalse(accounts.friendFeatures.value, "a protocol 3 relay has no friends")

        // Hidden below protocol 4: nothing asks the relay for friends or DMs.
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        val friends = FriendsController({ fake }, scope, enabled = { accounts.friendFeatures.value })
        val chats = ChatController({ fake }, ChatStore(dir), scope, friendFeatures = { accounts.friendFeatures.value }) { "acct-1" }
        friends.refresh(); chats.refresh()
        friends.onEvent(RelayEvent.FriendsChanged); advanceUntilIdle()
        assertEquals(0, fake.friendCalls)
        assertEquals(0, fake.dmListCalls)
        assertTrue(friends.view.value.friends.isEmpty())

        fake.relayMode = RelayMode.FRIENDS
        accounts.refresh()
        assertTrue(accounts.friendFeatures.value)
        assertEquals(RelayMode.FRIENDS, tokens.session().mode, "remembered for a start while offline")
        assertTrue(AccountController(fake, tokens, this).friendFeatures.value)
        fake.addFriend(Peer("acct-2", "Bo", DeviceKind.PC))
        friends.refresh(); chats.refresh()
        assertEquals(listOf("Bo"), friends.view.value.friends.map { it.name })
        assertEquals(1, fake.friendCalls)
        assertEquals(1, fake.dmListCalls)
        // Back to an older relay: the list empties.
        fake.relayMode = RelayMode.SERVERS
        accounts.refresh()
        assertFalse(accounts.friendFeatures.value)
        friends.refresh()
        assertTrue(friends.view.value.friends.isEmpty())
        scope.cancel()
    }
}

/** Waits (up to 5 s of real time) for [cond]. */
internal suspend fun withTimeoutOrFail(cond: () -> Boolean) {
    kotlinx.coroutines.withTimeout(5_000) { while (!cond()) kotlinx.coroutines.delay(10) }
}
