package app.mjolnir.client

import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.VoiceRoom
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/*
 * Personal pins (item 3): a person pins channels and voice channels of a server to a "Pinned" group at the top of its
 * channel list, in pin order. Only they see their pins, on every device of their account; the relay keeps them
 * (`/v1/spaces/{id}/pins`) and clears one when its channel goes or they lose sight of it.
 */

/** One row of the Pinned group: a text channel or a voice channel. */
sealed interface PinnedItem {
    val id: String

    data class Channel(val chat: ChatSummary) : PinnedItem { override val id: String get() = chat.id }
    data class Room(val room: VoiceRoom) : PinnedItem { override val id: String get() = room.id }
}

/** The Pinned group: [pins] in pin order, as the [chats] and [rooms] this device has; an id it doesn't know is skipped. */
fun pinnedItems(pins: List<String>, chats: List<ChatSummary>, rooms: List<VoiceRoom>): List<PinnedItem> {
    val chatById = chats.associateBy { it.id }
    val roomById = rooms.associateBy { it.id }
    return pins.mapNotNull { id -> chatById[id]?.let { PinnedItem.Channel(it) } ?: roomById[id]?.let { PinnedItem.Room(it) } }
}

/**
 * The category tree without the [pinned] items: a pinned channel shows only in the Pinned group, not twice. Every
 * category stays, even one its pins emptied (it still takes a new channel).
 */
fun withoutPinned(tree: List<CategoryItems>, pinned: Set<String>): List<CategoryItems> =
    if (pinned.isEmpty()) tree
    else tree.map { c -> c.copy(chats = c.chats.filter { it.id !in pinned }, rooms = c.rooms.filter { it.id !in pinned }) }

/**
 * This person's pins in each server, shared by desktop and Android: [pins] by space id, kept current from
 * [RelayEvent.PinsChanged] (another of their devices), deletions and each reconnect. [pin], [unpin] and [reorder] change
 * what is shown at once and then take the relay's answer (it keeps only what they can see); a refused change puts back
 * what was there and throws the [RelayException]. Background work ([refresh], [onEvent]) keeps what it has on failure.
 */
class PinsController(
    private val api: () -> RelayApi?,
    private val scope: CoroutineScope,
) {
    private val _pins = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    /** Pinned channel and voice room ids by space id, in pin order. A space not read yet is absent. */
    val pins: StateFlow<Map<String, List<String>>> = _pins.asStateFlow()

    private val _available = MutableStateFlow(true)
    /** False once the relay turned out to have no pins (an older one): the apps then hide *Pin to top*. */
    val available: StateFlow<Boolean> = _available.asStateFlow()

    @Volatile private var generation = 0

    fun pinsOf(spaceId: String): List<String> = _pins.value[spaceId].orEmpty()

    fun isPinned(spaceId: String, itemId: String): Boolean = itemId in pinsOf(spaceId)

    private fun requireApi(): RelayApi = api() ?: throw RelayException(RelayErrorKind.NETWORK, "not connected")

    /** Reads this person's pins in [spaceId] (call when the server is opened). A failure keeps what is shown. */
    suspend fun refresh(spaceId: String) {
        val a = api() ?: return
        val gen = generation
        try {
            val ids = a.pins(spaceId)
            if (gen == generation) _pins.update { it + (spaceId to ids) }
        } catch (e: RelayException) {
            // A relay without the route answers a bare 404 ("HTTP 404"); its own not_found means not a member.
            if (e.kind == RelayErrorKind.NOT_FOUND && e.message?.startsWith("HTTP") == true) _available.value = false
        }
    }

    /** *Pin to top*: adds [itemId] at the end of the Pinned group (where it is when already pinned). */
    suspend fun pin(spaceId: String, itemId: String) {
        val now = pinsOf(spaceId)
        if (itemId in now) return
        change(spaceId, now + itemId)
    }

    /** *Unpin*. */
    suspend fun unpin(spaceId: String, itemId: String) {
        val now = pinsOf(spaceId)
        if (itemId !in now) return
        change(spaceId, now - itemId)
    }

    /** Puts the Pinned group of [spaceId] in the order of [ids] (a drag). */
    suspend fun reorder(spaceId: String, ids: List<String>) = change(spaceId, ids.distinct())

    private suspend fun change(spaceId: String, wanted: List<String>) {
        val a = requireApi()
        val gen = generation
        val before = _pins.value[spaceId]
        _pins.update { it + (spaceId to wanted) }
        try {
            val kept = a.setPins(spaceId, wanted)
            if (gen == generation) _pins.update { it + (spaceId to kept) }
        } catch (e: RelayException) {
            if (gen == generation) _pins.update { if (before == null) it - spaceId else it + (spaceId to before) }
            throw e
        }
    }

    /** Feeds a relay event in. */
    fun onEvent(e: RelayEvent) {
        when (e) {
            is RelayEvent.PinsChanged -> _pins.update { it + (e.spaceId to e.ids) }
            is RelayEvent.ChatDeleted -> drop(e.chatId)
            is RelayEvent.VoiceRoomDeleted -> drop(e.roomId)
            is RelayEvent.SpaceDeleted -> _pins.update { it - e.space.id }
            RelayEvent.Connected -> _pins.value.keys.toList().forEach { id -> scope.launch { refresh(id) } }
            else -> Unit
        }
    }

    /** Takes [itemId] out of every space's pins here (the relay clears it too and says so). */
    private fun drop(itemId: String) =
        _pins.update { all -> if (all.values.none { itemId in it }) all else all.mapValues { (_, ids) -> ids - itemId } }

    /** Forgets everything (signed out, another relay). */
    fun clear() {
        generation++
        _pins.value = emptyMap()
        _available.value = true
    }
}
