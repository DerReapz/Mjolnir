package app.mjolnir.server

import io.ktor.server.websocket.WebSocketServerSession
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * One open voice socket of device [deviceId], holding person [personId]'s seat in [roomId]. Frames for it are queued
 * here and written by one sender coroutine: [control] carries roster text frames (never dropped; a link that lets them
 * pile up is cut), [audio] at most [AUDIO_QUEUE] frames, a frame that does not fit being dropped for this receiver only.
 */
class VoiceLink(val deviceId: String, val personId: String, val roomId: String, val session: WebSocketServerSession) {
    internal val control = Channel<String>(CONTROL_QUEUE)
    internal val audio = Channel<ByteArray>(AUDIO_QUEUE)
    internal val queued = AtomicInteger()
    internal val dropped = AtomicInteger()

    /** Queues [frame] unless the queue is full (then this receiver just misses it). */
    internal fun offerAudio(frame: ByteArray) {
        if (audio.trySend(frame).isSuccess) queued.incrementAndGet() else dropped.incrementAndGet()
    }

    /** Drops the audio queued and not yet being written (a new roster is about to go out). */
    internal fun dropQueuedAudio() {
        while (audio.tryReceive().isSuccess) queued.decrementAndGet()
    }

    companion object {
        const val AUDIO_QUEUE = 16
        const val CONTROL_QUEUE = 32
    }
}

/** The grace timer of person [personId]'s seat after device [deviceId]'s voice socket dropped. */
internal class VoiceGrace(val deviceId: String, val job: Job)

/**
 * Who is in which voice room. In memory only: rooms are stored, participants are not. Thread-safe. A seat belongs to a
 * person: every key here (participants, muted, links, graces, locks) is a person id (see [RelayDeps.personOf]).
 */
class VoiceHub {
    sealed interface JoinResult {
        data object JOINED : JoinResult
        data object FULL : JoinResult
        data class MOVED(val previousRoomId: String) : JoinResult
    }

    private val lock = Any()
    private val rooms = HashMap<String, LinkedHashSet<String>>()
    private val roomByPerson = HashMap<String, String>()
    /** Participants that said they are muted; a person is unmuted again when they leave their room. */
    private val muted = HashSet<String>()
    /** The most people each room held at once, recorded with the join itself, so no leave can come in between. */
    private val peaks = HashMap<String, Int>()

    /** The voice routes set this to close the voice sockets of [personIds] that were removed from [roomId] by the relay. */
    @Volatile var onRemoved: (roomId: String, personIds: List<String>) -> Unit = { _, _ -> }

    /** Each person's open voice socket, on the device holding their seat (a person has at most one: a new one, from any device, replaces it). */
    internal val links = ConcurrentHashMap<String, VoiceLink>()

    /** The grace timers of people whose voice socket dropped: each removes its person from their room when it fires. */
    internal val graces = ConcurrentHashMap<String, VoiceGrace>()

    /**
     * The roster each room's sockets were last sent (written under the room's lock). Audio is indexed by it, not by
     * [participants], which may already be newer than what the receivers hold.
     */
    internal val sentRosters = ConcurrentHashMap<String, List<String>>()

    /** The space of each room someone joined, so its members can be told even after the room is deleted. */
    internal val roomSpaces = ConcurrentHashMap<String, String>()

    private val personLocks = Array(64) { Any() }
    private val roomLocks = Array(64) { Any() }

    /** Serializes one person's seat decisions (join, drop, grace expiry, kick), as [PresenceWatch] does for presence. */
    internal fun lockFor(personId: String): Any = personLocks[Math.floorMod(personId.hashCode(), personLocks.size)]

    /** Serializes what a room's sockets are sent, so a roster and the audio indexed by it are queued in order. */
    internal fun roomLockFor(roomId: String): Any = roomLocks[Math.floorMod(roomId.hashCode(), roomLocks.size)]

    /** Test hook: runs on a voice socket (of device [deviceId]) right after its join, before the room and membership are checked again. */
    @Volatile internal var afterJoin: (roomId: String, deviceId: String) -> Unit = { _, _ -> }

    fun linkOf(personId: String): VoiceLink? = links[personId]

    /** Audio frames accepted for [personId]'s socket and not yet written: at most [VoiceLink.AUDIO_QUEUE] queued plus the one being written. */
    internal fun queued(personId: String): Int = links[personId]?.queued?.get() ?: 0

    /** Audio frames [personId]'s socket missed because its queue was full. */
    internal fun dropped(personId: String): Int = links[personId]?.dropped?.get() ?: 0

    fun participants(roomId: String): List<String> = synchronized(lock) { rooms[roomId]?.toList() ?: emptyList() }

    /** The muted participants of [roomId], in roster order. */
    fun mutedIn(roomId: String): List<String> = synchronized(lock) { rooms[roomId]?.filter { it in muted } ?: emptyList() }

    /** Records whether [personId], a participant of [roomId], is muted; true when that changed (false too when they are not in the room). */
    fun setMuted(roomId: String, personId: String, isMuted: Boolean): Boolean = synchronized(lock) {
        if (roomByPerson[personId] != roomId) return false
        if (isMuted) muted.add(personId) else muted.remove(personId)
    }

    fun roomOf(personId: String): String? = synchronized(lock) { roomByPerson[personId] }

    /**
     * Puts [personId] in [roomId], leaving the room they were in. [JoinResult.FULL] (and no change) when the room already
     * holds [max] other people; joining the room one is already in (from any device) is [JoinResult.JOINED].
     */
    fun join(roomId: String, personId: String, max: Int): JoinResult = synchronized(lock) {
        val current = roomByPerson[personId]
        if (current == roomId) return JoinResult.JOINED
        val members = rooms.getOrPut(roomId) { LinkedHashSet() }
        if (members.size >= max) {
            if (members.isEmpty()) rooms.remove(roomId)
            return JoinResult.FULL
        }
        members.add(personId)
        peaks[roomId] = maxOf(peaks[roomId] ?: 0, members.size)
        roomByPerson[personId] = roomId
        if (current != null) {
            removeLocked(current, personId)
            muted.remove(personId) // a new room starts unmuted (the app says so again if it is muted)
            JoinResult.MOVED(current)
        } else JoinResult.JOINED
    }

    /** The most people [roomId] held at once, also when they have left since; kept until [closeRoom] or [forgetPeak]. */
    internal fun peakOf(roomId: String): Int = synchronized(lock) { peaks[roomId] ?: 0 }

    /** [roomId] is no call's room (any more): nobody asks for its peak. */
    internal fun forgetPeak(roomId: String) {
        synchronized(lock) { peaks.remove(roomId) }
    }

    /** Removes [personId] from [roomId]; false when they were not there. */
    fun leave(roomId: String, personId: String): Boolean = synchronized(lock) { removeLocked(roomId, personId) }

    /**
     * The close reason [onRemoved] gives the sockets of a room being closed by [closeRoom] with a reason (a call that
     * ended), while it runs.
     */
    internal val closeReasons = ConcurrentHashMap<String, String>()

    /**
     * Empties [roomId] (it was deleted, or its call ended) and tells [onRemoved]; returns who was in it. [reason] is the
     * close reason their sockets get (by default `room_deleted` or `removed`, see the voice routes).
     */
    fun closeRoom(roomId: String, reason: String? = null): List<String> {
        val gone = synchronized(lock) {
            peaks.remove(roomId)
            val members = rooms.remove(roomId)?.toList() ?: emptyList()
            members.forEach { roomByPerson.remove(it); muted.remove(it) }
            members
        }
        if (gone.isNotEmpty()) {
            reason?.let { closeReasons[roomId] = it }
            try {
                onRemoved(roomId, gone)
            } finally {
                if (reason != null) closeReasons.remove(roomId, reason)
            }
        }
        return gone
    }

    private fun removeLocked(roomId: String, personId: String): Boolean {
        val members = rooms[roomId] ?: return false
        if (!members.remove(personId)) return false
        if (members.isEmpty()) rooms.remove(roomId)
        if (roomByPerson[personId] == roomId) {
            roomByPerson.remove(personId)
            muted.remove(personId)
        }
        return true
    }
}
