package app.mjolnir.android.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mjolnir.client.FriendsController
import app.mjolnir.client.FriendsTab
import app.mjolnir.client.Messages
import app.mjolnir.client.Presence
import app.mjolnir.client.RelayException
import app.mjolnir.client.friendsIn
import app.mjolnir.protocol.FriendRequest
import app.mjolnir.protocol.Peer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** What the Friends screen (and Settings → Blocked, and the New DM picker) shows. */
data class FriendsUi(
    /** A relay with friends (protocol 4, signed in): otherwise nothing about friends shows. */
    val enabled: Boolean = false,
    val tab: FriendsTab = FriendsTab.ONLINE,
    /** The friends [tab] lists (Online or All), by name. */
    val friends: List<Peer> = emptyList(),
    /** Every friend, by name (New DM, Add people). */
    val allFriends: List<Peer> = emptyList(),
    val incoming: List<FriendRequest> = emptyList(),
    val outgoing: List<FriendRequest> = emptyList(),
    val blocked: List<Peer> = emptyList(),
    /** Requests waiting on this person's answer: the Pending badge. */
    val pendingCount: Int = 0,
    /** Add Friend's line under the field: "Friend request sent", or why not. */
    val result: String? = null,
    /** Why the last action failed; null once dismissed. */
    val notice: String? = null,
)

/**
 * The phone's Friends screen over the shared [FriendsController]: the tabs (Online, All, Pending, Add Friend), the
 * request answers, Unfriend, Block, and Settings' Blocked list with Unblock. Every id is a person id.
 */
class FriendsViewModel(
    private val friends: FriendsController,
    presence: StateFlow<Map<String, Presence>>,
    /** Whether the relay has friends ([app.mjolnir.client.AccountController.friendFeatures]). */
    private val enabled: StateFlow<Boolean>,
) : ViewModel() {
    private val tab = MutableStateFlow(FriendsTab.ONLINE)
    private val result = MutableStateFlow<String?>(null)
    private val notice = MutableStateFlow<String?>(null)

    val ui: StateFlow<FriendsUi> = combine(
        combine(friends.view, friends.pendingCount, presence, ::Triple), enabled, tab, result, notice,
    ) { (view, pending, live), on, tab, result, notice ->
        if (!on) FriendsUi(tab = tab)
        else FriendsUi(
            enabled = true, tab = tab, friends = friendsIn(view, tab, live), allFriends = friendsIn(view, FriendsTab.ALL, live),
            incoming = view.incoming, outgoing = view.outgoing, blocked = view.blocked.sortedBy { it.name.lowercase() },
            pendingCount = pending, result = result, notice = notice,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, FriendsUi())

    fun selectTab(t: FriendsTab) {
        tab.value = t
        if (t != FriendsTab.ADD_FRIEND) result.value = null
    }

    /** Fetches the friends again (the screen came up); a failure keeps what is shown. */
    fun refresh() {
        viewModelScope.launch { friends.refresh() }
    }

    /** *Send request* on Add Friend: the line under the field says it went, or why not. */
    fun sendRequest(username: String) {
        if (username.isBlank()) return
        viewModelScope.launch {
            result.value = try {
                friends.sendRequest(username)
            } catch (e: CancellationException) {
                throw e
            } catch (e: RelayException) {
                Messages.friendError(e)
            }
        }
    }

    fun accept(r: FriendRequest) = act { friends.accept(r.id) }
    fun decline(r: FriendRequest) = act { friends.decline(r.id) }
    fun cancel(r: FriendRequest) = act { friends.cancel(r.id) }
    fun unfriend(p: Peer) = act { friends.unfriend(p.deviceId) }
    fun block(p: Peer) = act { friends.block(p.deviceId) }
    fun unblock(p: Peer) = act { friends.unblock(p.deviceId) }

    fun dismissNotice() { notice.value = null }

    private fun act(block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: RelayException) {
                notice.value = Messages.friendError(e)
            }
        }
    }
}
