package app.mjolnir.client.voice

import app.mjolnir.client.RelayApi
import app.mjolnir.client.RelayErrorKind
import app.mjolnir.client.RelayException
import app.mjolnir.protocol.CallEndReason
import app.mjolnir.protocol.ChatKind
import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.VoiceRoom
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A DM call ringing on this device: [from] calls in DM [chatId]; accepting joins voice room [roomId]. */
data class IncomingCall(val chatId: String, val roomId: String, val from: Peer)

/** This person's DM call while it rings the other person ("Calling {name}…"); [name] is who is called. */
data class OutgoingCall(val chatId: String, val roomId: String, val name: String)

/** A group DM's call going on: who is in room [roomId] ("Call in progress · Join"). */
data class GroupCall(val chatId: String, val roomId: String, val participants: List<Peer>)

/**
 * DM and group DM calls (protocol 4) for the apps: the ringing cards, the caller's "Calling {name}…" and the group calls
 * going on, kept current from the relay's call events. A call's room is an ordinary voice room, joined and left through
 * the apps' voice engine ([joinRoom], [leaveRoom]: the [VoiceController] in use), so one voice at a time holds as before.
 *
 * A ringing card goes on [RelayEvent.CallAnswered] (answered here or on another device), on [RelayEvent.CallEnded],
 * when declined here, or by itself [ringTimeoutMs] after it began (the relay's own end was missed while offline).
 * Calls live in the relay's memory only, so on each [RelayEvent.Connected] the state is checked against the relay's
 * replay: a ring or group call it doesn't replay within [replayGraceMs] goes, and "Calling…" goes at once (it also goes
 * when its voice session ends, [onVoiceRoom]).
 * User actions throw the [RelayException] of a refused call ([app.mjolnir.client.Messages.friendError] has the copy).
 */
class CallController(
    private val api: () -> RelayApi?,
    private val scope: CoroutineScope,
    private val joinRoom: (VoiceRoom) -> Unit,
    private val leaveRoom: () -> Unit,
    private val selfId: () -> String?,
    private val ringTimeoutMs: Long = Limits.CALL_RING_MS + RING_GRACE_MS,
    /** How long after a (re)connect the relay's replay of the calls going on may take; what isn't replayed goes then. */
    private val replayGraceMs: Long = REPLAY_GRACE_MS,
) {
    private val _ringing = MutableStateFlow<List<IncomingCall>>(emptyList())
    /** The calls ringing on this device, oldest first: each shows a ringing card with Accept and Decline. */
    val ringing: StateFlow<List<IncomingCall>> = _ringing.asStateFlow()

    private val _rings = MutableSharedFlow<IncomingCall>(extraBufferCapacity = 8)
    /** Each call as it starts ringing here (not its replays on reconnect): what the apps turn into a notification. */
    val rings: SharedFlow<IncomingCall> = _rings.asSharedFlow()

    private val _outgoing = MutableStateFlow<OutgoingCall?>(null)
    /** This person's DM call while it rings: "Calling {name}…"; null once answered, ended or hung up. */
    val outgoing: StateFlow<OutgoingCall?> = _outgoing.asStateFlow()

    private val _groupCalls = MutableStateFlow<Map<String, GroupCall>>(emptyMap())
    /** The group calls going on, by chat id. */
    val groupCalls: StateFlow<Map<String, GroupCall>> = _groupCalls.asStateFlow()

    private val _groupCallsStarted = MutableSharedFlow<GroupCall>(extraBufferCapacity = 8)
    /**
     * Each group call as this device first hears of it (not its updates or replays on reconnect), when someone else
     * started it and this person isn't in it: what the apps turn into a "Call in progress · Join" notification.
     */
    val groupCallsStarted: SharedFlow<GroupCall> = _groupCallsStarted.asSharedFlow()

    private val expiries = HashMap<String, Job>()

    /** Guards the call state below and the flows' read-modify-writes that depend on it. */
    private val lock = Any()
    /** Since the last [RelayEvent.Connected]: the chats whose calls the relay must replay to keep (null: none pending). */
    private var unconfirmed: MutableSet<String>? = null
    private var reconcile: Job? = null
    /** The voice room this device is in now ([onVoiceRoom]); and whether the outgoing call's room was joined. */
    private var voiceRoomId: String? = null
    private var outgoingJoined = false

    private fun requireApi(): RelayApi = api() ?: throw RelayException(RelayErrorKind.NETWORK, "not connected")

    private fun roomOf(roomId: String, name: String, dm: Boolean) = VoiceRoom(
        id = roomId, spaceId = "", name = name, creatorId = "", maxParticipants = if (dm) Limits.MAX_DM_CALL_PEOPLE else Limits.MAX_GROUP_DM_PEOPLE,
    )

    /**
     * *Call* in [chat] (a DM rings the other person; a group DM starts a call members can join) and joins its room,
     * named [name] (the person or group). An answer for a call already going on just joins it.
     */
    suspend fun call(chat: ChatSummary, name: String) {
        val dm = chat.kind == ChatKind.DM
        val roomId = requireApi().startCall(chat.id).roomId
        // Set before the join, so the voice session's start and end ([onVoiceRoom]) are tied to it. Calling back a call
        // that rings here answers it: nothing to wait for then.
        if (dm && _ringing.value.none { it.chatId == chat.id }) synchronized(lock) {
            _outgoing.value = OutgoingCall(chat.id, roomId, name)
            outgoingJoined = voiceRoomId == roomId
        }
        joinRoom(roomOf(roomId, name, dm))
    }

    /** *Accept* on a ringing card: answers on the relay (other devices stop ringing) and joins the call's room. */
    suspend fun accept(call: IncomingCall, name: String = call.from.name) {
        stopRinging(call.chatId)
        val roomId = requireApi().acceptCall(call.chatId).roomId
        joinRoom(roomOf(roomId, name, dm = true))
    }

    /** *Decline* on a ringing card: it goes at once; the relay ends the ringing everywhere and records the call. */
    suspend fun decline(call: IncomingCall) {
        stopRinging(call.chatId)
        requireApi().declineCall(call.chatId)
    }

    /** *Join* on a group DM's call in progress. */
    fun join(chatId: String, name: String) {
        val call = _groupCalls.value[chatId] ?: return
        joinRoom(roomOf(call.roomId, name, dm = false))
    }

    /** *Hang up*: leaves the call's room (while it rings, the relay records it as missed for the other person). */
    fun hangUp() {
        _outgoing.value = null
        leaveRoom()
    }

    fun onEvent(e: RelayEvent) {
        when (e) {
            // A new connection: the relay replays the calls going on right after it opens. What it doesn't replay soon
            // is gone (a relay restart, or an end missed while the socket was down); "Calling…" is never replayed.
            is RelayEvent.Connected -> reconnected()
            is RelayEvent.CallRinging -> { confirm(e.chatId); ring(IncomingCall(e.chatId, e.roomId, e.from)) }
            is RelayEvent.CallAnswered -> { stopRinging(e.chatId); clearOutgoing(e.chatId) }
            is RelayEvent.CallEnded -> {
                stopRinging(e.chatId)
                clearOutgoing(e.chatId)
                if (e.reason != CallEndReason.ANSWERED_ELSEWHERE) _groupCalls.update { it - e.chatId }
            }
            is RelayEvent.CallInProgress -> {
                confirm(e.chatId)
                val call = GroupCall(e.chatId, e.roomId, e.participants)
                var fresh = false
                _groupCalls.update { calls -> fresh = calls[e.chatId]?.roomId != e.roomId; calls + (e.chatId to call) }
                val self = selfId()
                if (fresh && (self == null || (e.startedBy != self && e.participants.none { it.deviceId == self }))) _groupCallsStarted.tryEmit(call)
            }
            else -> {}
        }
    }

    /**
     * The voice room this device is in now (null: none), from the app's voice engine. When the outgoing call's room
     * was joined and its session ends (hung up, the room went with the relay, the connection failed), "Calling…" goes.
     */
    fun onVoiceRoom(roomId: String?) = synchronized(lock) {
        voiceRoomId = roomId
        val out = _outgoing.value ?: return@synchronized
        if (roomId == out.roomId) outgoingJoined = true
        else if (outgoingJoined) { _outgoing.value = null; outgoingJoined = false }
    }

    private fun reconnected() = synchronized(lock) {
        _outgoing.value = null
        outgoingJoined = false
        unconfirmed = (_ringing.value.map { it.chatId } + _groupCalls.value.keys).toMutableSet()
        reconcile?.cancel()
        reconcile = scope.launch {
            delay(replayGraceMs)
            val gone = synchronized(lock) { unconfirmed.also { unconfirmed = null } }.orEmpty()
            gone.forEach(::stopRinging)
            _groupCalls.update { it - gone }
        }
    }

    private fun confirm(chatId: String) = synchronized(lock) { unconfirmed?.remove(chatId) }

    private fun ring(call: IncomingCall) {
        if (call.from.deviceId == selfId()) return
        var fresh = false
        _ringing.update { list -> if (list.any { it.chatId == call.chatId }) list.map { if (it.chatId == call.chatId) call else it } else list + call.also { fresh = true } }
        if (!fresh) return
        _rings.tryEmit(call)
        synchronized(expiries) {
            expiries.remove(call.chatId)?.cancel()
            expiries[call.chatId] = scope.launch { delay(ringTimeoutMs); stopRinging(call.chatId) }
        }
    }

    private fun stopRinging(chatId: String) {
        _ringing.update { list -> list.filter { it.chatId != chatId } }
        synchronized(expiries) { expiries.remove(chatId)?.cancel() }
    }

    private fun clearOutgoing(chatId: String) {
        _outgoing.update { if (it?.chatId == chatId) null else it }
    }

    /** Forgets every call (signed out, another relay). */
    fun clear() {
        synchronized(expiries) { expiries.values.forEach { it.cancel() }; expiries.clear() }
        synchronized(lock) { reconcile?.cancel(); reconcile = null; unconfirmed = null; outgoingJoined = false }
        _ringing.value = emptyList()
        _outgoing.value = null
        _groupCalls.value = emptyMap()
    }

    private companion object {
        /** How long past the relay's ring time a card waits for the relay's end before it goes by itself. */
        const val RING_GRACE_MS = 5_000L
        /** The replay comes right after the socket opens, ahead of any other event; this is plenty. */
        const val REPLAY_GRACE_MS = 3_000L
    }
}
