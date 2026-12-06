package app.mjolnir.client

import app.mjolnir.protocol.ChatKind
import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.FriendsView
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.RelayEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/*
 * Friends (protocol 4): the friends list, requests and blocks, shared by desktop and Android, plus how DMs and group DMs
 * are named. The relay remains the judge of every action. Every id here is a person id.
 */

/** The Friends tabs, in order. */
enum class FriendsTab {
    ONLINE, ALL, PENDING, ADD_FRIEND;

    val label: String get() = when (this) {
        ONLINE -> Messages.ONLINE
        ALL -> Messages.ALL
        PENDING -> Messages.PENDING
        ADD_FRIEND -> Messages.ADD_FRIEND
    }
}

private val EMPTY_VIEW = FriendsView(emptyList(), emptyList(), emptyList(), emptyList())

/**
 * The friends of [view] that [tab] lists, by name: everyone for ALL, those online or away ([presenceOf]: what the tracker
 * knows, else what the list said) for ONLINE, nobody for the other tabs (they list requests or a form).
 */
fun friendsIn(view: FriendsView, tab: FriendsTab, presence: Map<String, Presence>, shownName: (Peer) -> String = { it.name }): List<Peer> {
    val byName = compareBy<Peer> { shownName(it).lowercase() }.thenBy { it.deviceId }
    return when (tab) {
        FriendsTab.ALL -> view.friends.sortedWith(byName)
        FriendsTab.ONLINE -> view.friends.filter { presenceOf(it, presence).online }.sortedWith(byName)
        else -> emptyList()
    }
}

/** A DM or a group DM: in no space, between friends. */
fun isDirect(chat: ChatSummary): Boolean = chat.kind == ChatKind.DM || chat.kind == ChatKind.GROUP_DM

/** Whether [chat] offers *Add people*: any member of a group DM, and either person in a DM (which then becomes a group DM). */
fun canAddPeople(chat: ChatSummary): Boolean = chat.member && isDirect(chat)

/** The note *Add people* shows for [chat]: a DM says it will become a group DM; null for anything else. */
fun addPeopleNote(chat: ChatSummary): String? = if (chat.kind == ChatKind.DM) Messages.ADD_PEOPLE_TO_DM_NOTE else null

/**
 * How [chat] is named in lists and headers: a DM by the other person; a group DM by its name, else its other members'
 * names (by name, ", " between them); any other chat by its name. [members] are the chat's (from its sync; empty before one).
 */
fun chatDisplayName(chat: ChatSummary, members: List<Peer>, selfId: String?, shownName: (Peer) -> String = { it.name }): String {
    val others = members.filter { it.deviceId != selfId }
    return when (chat.kind) {
        ChatKind.DM -> others.firstOrNull()?.let(shownName) ?: chat.name.ifBlank { Messages.DIRECT_MESSAGES }
        ChatKind.GROUP_DM -> chat.name.ifBlank {
            others.map(shownName).sortedBy { it.lowercase() }.joinToString(", ").ifBlank { Messages.NEW_GROUP_DM }
        }
        else -> chat.name
    }
}

/**
 * A one-to-one DM row's second line, only when there is one: `In voice: {room}` ([roomName] names the room, null when
 * this device can't), else `Away · active …`; nothing while plainly online or offline.
 */
fun dmRowLine(presence: Presence?, roomName: (String) -> String?, nowMs: Long): String? {
    presence ?: return null
    presence.voiceRoomId?.let(roomName)?.let { return Messages.inVoice(it) }
    if (presence.online && presence.away) return Messages.away(nowMs, presence.activeAtMs)
    return null
}

/** A group DM's avatar: two of its other members, overlapped. */
fun groupFaces(members: List<Peer>, selfId: String?): List<Peer> = members.filter { it.deviceId != selfId }.take(2)

/** One hit of *Find or start a conversation*. */
sealed interface ConversationMatch {
    /** A DM or group DM there is, shown as [label]. */
    data class Open(val chat: ChatSummary, val label: String) : ConversationMatch
    /** A friend with no DM yet: picking them starts one. */
    data class Start(val friend: Peer, val label: String) : ConversationMatch
}

/**
 * *Find or start a conversation*: the conversations of [labelled] whose label holds [query] (all of them while it is
 * blank), then the [friends] whose name holds it and who have no DM yet ([dmPartners]), to start one.
 */
fun findConversations(
    query: String, labelled: List<Pair<ChatSummary, String>>, friends: List<Peer>, dmPartners: Set<String>, nameOf: (Peer) -> String,
): List<ConversationMatch> {
    val q = query.trim()
    val open = labelled.filter { (_, label) -> q.isEmpty() || label.contains(q, ignoreCase = true) }.map { (c, l) -> ConversationMatch.Open(c, l) }
    if (q.isEmpty()) return open
    val start = friends.filter { it.deviceId !in dmPartners && nameOf(it).contains(q, ignoreCase = true) }
        .sortedBy { nameOf(it).lowercase() }.map { ConversationMatch.Start(it, nameOf(it)) }
    return open + start
}

/** The other person of a DM with [members], or null (not a DM, or its members aren't known yet). */
fun dmPartner(chat: ChatSummary, members: List<Peer>, selfId: String?): Peer? =
    if (chat.kind == ChatKind.DM) members.firstOrNull { it.deviceId != selfId } else null

/**
 * The friends side of the client: this person's friends (with presence), the requests sent to and by them, and the
 * people they blocked; kept current from [RelayEvent.FriendsChanged] and each reconnect. Below protocol 4 ([enabled]
 * false: device mode or an older relay) it never asks the relay and its view stays empty.
 *
 * User actions throw the [RelayException] of a refused call ([Messages.friendError] has its copy); background work
 * ([refresh], [onEvent]) keeps what it has on failure.
 */
class FriendsController(
    private val api: () -> RelayApi?,
    private val scope: CoroutineScope,
    /** Whether the relay has friends ([AccountController.friendFeatures]). */
    private val enabled: () -> Boolean,
) {
    private val _view = MutableStateFlow(EMPTY_VIEW)
    /** Friends, incoming and outgoing requests, and the people blocked. */
    val view: StateFlow<FriendsView> = _view.asStateFlow()

    private val _pendingCount = MutableStateFlow(0)
    /** The requests waiting on this person's answer: the Pending tab's badge. */
    val pendingCount: StateFlow<Int> = _pendingCount.asStateFlow()

    @Volatile private var generation = 0

    private fun show(v: FriendsView) {
        _view.value = v
        _pendingCount.value = v.incoming.size
    }

    private fun requireApi(): RelayApi = api() ?: throw RelayException(RelayErrorKind.NETWORK, "not connected")

    /** Fetches the view; below protocol 4 it empties it instead. A failure keeps what is shown. */
    suspend fun refresh() {
        if (!enabled()) { show(EMPTY_VIEW); return }
        val a = api() ?: return
        val gen = generation
        try {
            val v = a.friends()
            if (gen == generation) show(v)
        } catch (e: RelayException) { /* keep the view; the next change or reconnect asks again */ }
    }

    /** Feeds a relay event in: a friends change or a reconnect refreshes the view. */
    fun onEvent(e: RelayEvent) {
        if (e == RelayEvent.FriendsChanged || e == RelayEvent.Connected) scope.launch { refresh() }
    }

    private suspend fun act(block: suspend (RelayApi) -> FriendsView) {
        val gen = generation
        val v = block(requireApi())
        if (gen == generation) show(v)
    }

    /** Asks the person with [username] to be friends; answers the line to show ([Messages.FRIEND_REQUEST_SENT]). */
    suspend fun sendRequest(username: String): String {
        act { it.sendFriendRequest(username.trim()) }
        return Messages.FRIEND_REQUEST_SENT
    }

    suspend fun accept(requestId: String) = act { it.acceptFriendRequest(requestId) }
    suspend fun decline(requestId: String) = act { it.declineFriendRequest(requestId) }
    /** Takes back a request this person sent. */
    suspend fun cancel(requestId: String) = act { it.cancelFriendRequest(requestId) }
    suspend fun unfriend(personId: String) = act { it.unfriend(personId) }
    suspend fun block(personId: String) = act { it.block(personId) }
    suspend fun unblock(personId: String) = act { it.unblock(personId) }

    /** Forgets everything (signed out, another relay). */
    fun clear() {
        generation++
        show(EMPTY_VIEW)
    }
}
