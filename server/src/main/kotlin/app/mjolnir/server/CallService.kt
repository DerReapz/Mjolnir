package app.mjolnir.server

import app.mjolnir.protocol.CallEndReason
import app.mjolnir.protocol.CallOutcome
import app.mjolnir.protocol.ChatEvent
import app.mjolnir.protocol.ChatKind
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.RelayEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Runs the calls' timeouts; injectable so tests drive them. */
fun interface CallTimer {
    /** Runs [action] once after [delayMs] unless the returned function (cancel) is called first. */
    fun schedule(delayMs: Long, action: () -> Unit): () -> Unit
}

/** The real [CallTimer]: a coroutine on [scope] that waits [delayMs]. */
class CoroutineCallTimer(private val scope: CoroutineScope) : CallTimer {
    override fun schedule(delayMs: Long, action: () -> Unit): () -> Unit {
        val job = scope.launch {
            delay(delayMs)
            action()
        }
        return { job.cancel() }
    }
}

/**
 * The calls of DMs and group DMs, in memory only (as voice participants are): at most one per chat, each with its own
 * voice room ([Call.roomId], joined through `/v1/voice/{roomId}` by the chat's members only). A call room is in no space
 * and is gone when its call ends. Thread-safe: every decision is made under one lock; events and voice changes follow
 * outside it. Every id is a person (account) id.
 */
class CallService {
    /**
     * [calleeId] is the other person of a DM call (null for a group call). A DM call is [ringing] until it is answered;
     * [answeredAtMs] is then when (for a group call: when the first person joined). [peak] is the most people it held.
     */
    class Call internal constructor(
        val chatId: String,
        val roomId: String,
        val kind: ChatKind,
        val callerId: String,
        val calleeId: String?,
    ) {
        @Volatile var ringing: Boolean = kind == ChatKind.DM
            internal set
        @Volatile var answeredAtMs: Long? = null
            internal set
        @Volatile var peak: Int = 0
            internal set
        internal var cancelTimer: (() -> Unit)? = null
        /** The timer armed last: one that fires after it was replaced or cancelled does nothing. */
        internal var timerToken: Any? = null

        /** People in it at once: 2 in a DM, up to [Limits.MAX_GROUP_DM_PEOPLE] in a group DM. */
        val maxParticipants: Int get() = if (kind == ChatKind.DM) Limits.MAX_DM_CALL_PEOPLE else Limits.MAX_GROUP_DM_PEOPLE
    }

    internal val lock = Any()
    private val byChat = HashMap<String, Call>()
    private val byRoom = HashMap<String, Call>()

    fun callIn(chatId: String): Call? = synchronized(lock) { byChat[chatId] }

    fun callOfRoom(roomId: String): Call? = synchronized(lock) { byRoom[roomId] }

    /** Every call going on now. */
    fun all(): List<Call> = synchronized(lock) { byChat.values.toList() }

    internal fun addLocked(call: Call) {
        byChat[call.chatId] = call
        byRoom[call.roomId] = call
    }

    /** Removes [call] when it is still the current one; false when it already ended. Call under [lock]. */
    internal fun removeLocked(call: Call): Boolean {
        if (byChat[call.chatId] !== call) return false
        byChat.remove(call.chatId)
        byRoom.remove(call.roomId)
        call.ringing = false
        call.cancelTimer?.invoke()
        call.cancelTimer = null
        call.timerToken = null
        return true
    }
}

/** The outcome of starting a call. */
sealed interface CallStart {
    data class Started(val roomId: String) : CallStart
    data object NotFriends : CallStart
}

private fun RelayDeps.callPeer(personId: String): Peer = store.person(personId)?.toPeer() ?: Peer(personId, "Unknown device", DeviceKind.PC)

/** The members of [chatId] (every device of each gets the call's events). */
private fun RelayDeps.callMembers(chatId: String): List<String> = store.chatMembers(chatId).map { it.id }

/** (Re)arms [call]'s timer: after [Limits.CALL_RING_MS], [onTimeout]. Call under the service lock. */
private fun RelayDeps.armLocked(call: CallService.Call) {
    call.cancelTimer?.invoke()
    val token = Any()
    call.timerToken = token
    call.cancelTimer = callTimer.schedule(Limits.CALL_RING_MS) {
        if (synchronized(calls.lock) { call.timerToken === token }) onCallTimeout(call)
    }
}

/**
 * [me] starts a call in [chat], a DM or group DM they are in (the caller checks that). A DM call rings the other person
 * on every device, when the two are friends and neither blocked the other (else [CallStart.NotFriends]: a block looks
 * like any non-friend, and nothing rings). A group call just starts: every member hears it is in progress. A chat with a
 * call going already gives that call's room (no new ringing).
 */
fun RelayDeps.startCall(chat: ChatRow, me: String): CallStart {
    val other = if (chat.kind == ChatKind.DM) callMembers(chat.id).firstOrNull { it != me } else null
    if (chat.kind == ChatKind.DM && (other == null || !store.mayMessage(me, other))) return CallStart.NotFriends
    // The start is told inside the lock, so a socket connecting meanwhile hears it exactly once: either live (it was
    // added first) or in its connect replay (taken under this lock too, see callsOnConnect's callers).
    val members = if (other == null) callMembers(chat.id) else emptyList()
    val call = synchronized(calls.lock) {
        calls.callIn(chat.id)?.let { return CallStart.Started(it.roomId) }
        CallService.Call(chat.id, newId(), chat.kind, me, other).also {
            calls.addLocked(it)
            armLocked(it)
            if (other != null) emitToPeople(listOf(other), RelayEvent.CallRinging(chat.id, it.roomId, callPeer(me)))
            else emitToPeople(members, RelayEvent.CallInProgress(chat.id, it.roomId, emptyList(), startedBy = me))
        }
    }
    if (other != null) pingPeople(listOf(other), PushKind.CALL)
    // The other members' phones show "Call in progress · Join" (a notification, no ringing).
    else pingPeople(members - me, PushKind.GROUP_CALL)
    return CallStart.Started(call.roomId)
}

/**
 * The callee [me] answers [chatId]'s ringing call from [deviceId] (null: by joining its room). Their other devices stop
 * ringing ([RelayEvent.CallAnswered], then [RelayEvent.CallEnded] `answered_elsewhere`) and the caller's devices hear it
 * was answered. Null when no call rings for [me] there.
 */
fun RelayDeps.acceptCall(chatId: String, me: String, deviceId: String?): String? {
    val call = synchronized(calls.lock) {
        val c = calls.callIn(chatId)?.takeIf { it.ringing && it.calleeId == me } ?: return null
        c.ringing = false
        c.answeredAtMs = clock.nowMs()
        // Nobody may join: then the call goes, as one nobody answered would.
        armLocked(c)
        c
    }
    emitToPeople(listOf(call.callerId, me), RelayEvent.CallAnswered(chatId), except = deviceId)
    emitToPeople(listOf(me), RelayEvent.CallEnded(chatId, CallEndReason.ANSWERED_ELSEWHERE), except = deviceId)
    return call.roomId
}

/** The callee [me] declines [chatId]'s ringing call; false when none rings for them. */
fun RelayDeps.declineCall(chatId: String, me: String): Boolean {
    val call = calls.callIn(chatId)?.takeIf { it.ringing && it.calleeId == me } ?: return false
    return endCall(call, CallOutcome.DECLINED, CallEndReason.DECLINED, onlyIfRinging = true)
}

/**
 * Ends [call] once: its room closes (the people still in it are let go with `call_ended`), [outcome] (if any) is
 * recorded as a call line authored by the caller, and every member hears [reason]. With [onlyIfRinging] nothing happens
 * unless it still rings (an answer that came first wins). False when it had already ended.
 */
private fun RelayDeps.endCall(call: CallService.Call, outcome: CallOutcome?, reason: String, onlyIfRinging: Boolean = false): Boolean {
    val now = clock.nowMs()
    val duration = synchronized(calls.lock) {
        if (onlyIfRinging && !call.ringing) return false
        if (!calls.removeLocked(call)) return false
        call.answeredAtMs?.let { (now - it).coerceAtLeast(0) }
    }
    voice.closeRoom(call.roomId, CALL_ENDED)
    if (outcome != null && store.recordCall(call.chatId, call.callerId, ChatEvent.Call(outcome, duration.takeIf { outcome == CallOutcome.ENDED }), now)) {
        store.chat(call.chatId)?.let { emitToPeople(access.audience(it.id), RelayEvent.ChatChanged(it.id, it.rev)) }
    }
    emitToPeople(callMembers(call.chatId), RelayEvent.CallEnded(call.chatId, reason))
    return true
}

/** The voice-close reason of the people still in a call's room when it ends. */
const val CALL_ENDED = "call_ended"

/**
 * [call]'s timer fired: a DM call still ringing is missed (one call line, "Missed call" / "No answer"); a call answered
 * (or a group call started) that nobody is in goes, with no call line.
 */
private fun RelayDeps.onCallTimeout(call: CallService.Call) {
    if (call.ringing) {
        endCall(call, CallOutcome.MISSED, CallEndReason.MISSED, onlyIfRinging = true)
    } else if (voice.participants(call.roomId).isEmpty() && call.peak == 0) {
        endCall(call, null, CallEndReason.ENDED)
    }
}

/**
 * [roomId]'s participants changed (someone joined, left, muted or was removed). For a call room: the callee joining a
 * ringing call answers it; a group call's members hear who is in it now; and the call ends when it empties (a DM's that
 * still rang is missed: the caller hung up), or, in a DM that held both, as soon as one of them is gone.
 */
fun RelayDeps.callParticipantsChanged(roomId: String) {
    val call = calls.callOfRoom(roomId) ?: return voice.forgetPeak(roomId)
    val people = voice.participants(roomId)
    val peak = voice.peakOf(roomId)
    if (call.ringing && call.calleeId != null && call.calleeId in people) acceptCall(call.chatId, call.calleeId, null)
    synchronized(calls.lock) {
        if (calls.callOfRoom(roomId) !== call) return
        // Not from [people]: someone may have left between a join and this look, and the call must still end.
        call.peak = maxOf(call.peak, peak)
        if (call.kind == ChatKind.GROUP_DM && people.isNotEmpty() && call.answeredAtMs == null) {
            call.answeredAtMs = clock.nowMs()
            call.cancelTimer?.invoke()
            call.cancelTimer = null
            call.timerToken = null
        }
    }
    when {
        people.isEmpty() && call.peak > 0 ->
            if (call.ringing) endCall(call, CallOutcome.MISSED, CallEndReason.MISSED, onlyIfRinging = true)
            else endCall(call, CallOutcome.ENDED, CallEndReason.ENDED)
        call.kind == ChatKind.DM && !call.ringing && call.peak >= 2 && people.size < 2 -> endCall(call, CallOutcome.ENDED, CallEndReason.ENDED)
        call.kind == ChatKind.GROUP_DM ->
            emitToPeople(callMembers(call.chatId), RelayEvent.CallInProgress(call.chatId, roomId, people.map { callPeer(it) }, startedBy = call.callerId))
    }
}

/**
 * [a] and [b] stopped being friends (unfriend or block): their DM's call, if any, ends for both (a ringing one with no
 * call line; one in progress as "Call ended").
 */
fun RelayDeps.endDmCallBetween(a: String, b: String) {
    val dm = store.dmBetween(a, b) ?: return
    val call = calls.callIn(dm.id) ?: return
    endCall(call, if (call.ringing) null else CallOutcome.ENDED, CallEndReason.ENDED)
}

/** [personId] left group DM [chatId]: they leave its call too (closed `removed`), and the call ends if that emptied it. */
fun RelayDeps.leaveCallOf(chatId: String, personId: String) {
    val call = calls.callIn(chatId) ?: return
    if (voice.leave(call.roomId, personId)) {
        voice.onRemoved(call.roomId, listOf(personId))
        callParticipantsChanged(call.roomId)
    }
}

/**
 * What a device of [personId] that just connected its event socket is told about calls going on: a DM call ringing
 * for them, and the group calls of their group DMs.
 */
fun RelayDeps.callsOnConnect(personId: String): List<RelayEvent> = calls.all().mapNotNull { call ->
    when {
        call.ringing && call.calleeId == personId -> RelayEvent.CallRinging(call.chatId, call.roomId, callPeer(call.callerId))
        call.kind == ChatKind.GROUP_DM && store.isChatMember(call.chatId, personId) ->
            RelayEvent.CallInProgress(call.chatId, call.roomId, voice.participants(call.roomId).map { callPeer(it) }, startedBy = call.callerId)
        else -> null
    }
}

/**
 * Whether [personId] may be in call room [roomId]: a member of its chat (in a DM, still a friend of the other person
 * with neither having blocked the other). Null when [roomId] is no call room or they may not.
 */
fun RelayDeps.callToJoin(roomId: String, personId: String): CallService.Call? {
    val call = calls.callOfRoom(roomId) ?: return null
    if (!store.isChatMember(call.chatId, personId)) return null
    if (call.kind == ChatKind.DM) {
        val other = callMembers(call.chatId).firstOrNull { it != personId } ?: return null
        if (!store.mayMessage(personId, other)) return null
    }
    return call
}
