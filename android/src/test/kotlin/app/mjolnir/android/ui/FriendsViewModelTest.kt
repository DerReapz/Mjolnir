package app.mjolnir.android.ui

import app.mjolnir.android.MainDispatcherRule
import app.mjolnir.client.FakeRelayApi
import app.mjolnir.client.FriendsController
import app.mjolnir.client.FriendsTab
import app.mjolnir.client.Messages
import app.mjolnir.client.Presence
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.Peer
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FriendsViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    private val api = FakeRelayApi()
    private val ann = Peer("ann", "Ann", DeviceKind.PC, online = true, username = "ann")
    private val bo = Peer("bo", "Bo", DeviceKind.PHONE, username = "bo")
    private val cy = Peer("cy", "Cy", DeviceKind.PC, username = "cy")
    private val dee = Peer("dee", "Dee", DeviceKind.PC, username = "dee")

    @Test fun friendsViewModel() = runTest {
        api.addFriend(bo)
        api.addFriend(ann)
        api.requestFrom(cy)
        api.people["dee"] = dee
        val enabled = MutableStateFlow(true)
        val presence = MutableStateFlow<Map<String, Presence>>(emptyMap())
        val controller = FriendsController({ api }, CoroutineScope(main.dispatcher), enabled = { enabled.value })
        val vm = FriendsViewModel(controller, presence, enabled)
        vm.refresh(); advanceUntilIdle()

        // Online first: only who is online; All lists everyone by name; Pending has the request and the badge counts it.
        assertTrue(vm.ui.value.enabled)
        assertEquals(FriendsTab.ONLINE, vm.ui.value.tab)
        assertEquals(listOf("Ann"), vm.ui.value.friends.map { it.name })
        assertEquals(1, vm.ui.value.pendingCount)
        vm.selectTab(FriendsTab.ALL); advanceUntilIdle()
        assertEquals(listOf("Ann", "Bo"), vm.ui.value.friends.map { it.name })
        // A friend going online live moves into Online.
        presence.value = mapOf("bo" to Presence(online = true, lastSeenMs = null))
        vm.selectTab(FriendsTab.ONLINE); advanceUntilIdle()
        assertEquals(listOf("Ann", "Bo"), vm.ui.value.friends.map { it.name })
        vm.selectTab(FriendsTab.PENDING); advanceUntilIdle()
        val request = vm.ui.value.incoming.single()
        assertEquals("Cy wants to be friends", Messages.wantsToBeFriends(request.from.name))

        // Accept: the request goes and Cy is a friend.
        vm.accept(request); advanceUntilIdle()
        assertEquals(0, vm.ui.value.pendingCount)
        assertEquals(listOf("Ann", "Bo", "Cy"), vm.ui.value.allFriends.map { it.name })

        // Add Friend: an unknown username reads the one no_such_user copy; a real one is sent and listed as outgoing.
        vm.selectTab(FriendsTab.ADD_FRIEND)
        vm.sendRequest("nobody"); advanceUntilIdle()
        assertEquals(Messages.NO_SUCH_USER, vm.ui.value.result)
        vm.sendRequest(" dee "); advanceUntilIdle()
        assertEquals(Messages.FRIEND_REQUEST_SENT, vm.ui.value.result)
        val sent = vm.ui.value.outgoing.single()
        assertEquals("Dee", sent.to.name)
        vm.cancel(sent); advanceUntilIdle()
        assertTrue(vm.ui.value.outgoing.isEmpty())
        // Declining another request.
        val again = api.requestFrom(dee)
        vm.refresh(); advanceUntilIdle()
        vm.decline(again); advanceUntilIdle()
        assertTrue(vm.ui.value.incoming.isEmpty())

        // Block: Bo leaves the friends and shows under Blocked (Settings); Unblock takes them off.
        vm.block(bo); advanceUntilIdle()
        assertEquals(listOf("Bo"), vm.ui.value.blocked.map { it.name })
        assertFalse(vm.ui.value.allFriends.any { it.deviceId == "bo" })
        vm.unblock(bo); advanceUntilIdle()
        assertTrue(vm.ui.value.blocked.isEmpty())
        vm.unfriend(ann); advanceUntilIdle()
        assertEquals(listOf("Cy"), vm.ui.value.allFriends.map { it.name })

        // A refused action becomes the notice (unfriending someone who is not a friend).
        vm.unfriend(ann); advanceUntilIdle()
        assertEquals(Messages.friendError(app.mjolnir.client.RelayException(app.mjolnir.client.RelayErrorKind.NOT_FOUND, "not_found")), vm.ui.value.notice)
        vm.dismissNotice(); advanceUntilIdle()
        assertNull(vm.ui.value.notice)

        // Below protocol 4 (or device mode) the friends features hide and nothing is asked.
        enabled.value = false
        val asked = api.friendCalls
        vm.refresh(); advanceUntilIdle()
        assertFalse(vm.ui.value.enabled)
        assertTrue(vm.ui.value.allFriends.isEmpty())
        assertEquals(asked, api.friendCalls)
    }
}
