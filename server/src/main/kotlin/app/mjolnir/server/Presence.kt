package app.mjolnir.server

import app.mjolnir.protocol.RelayEvent
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * The pending "offline" reports, one per person whose last device dropped less than the grace period ago, and the
 * locks that serialize each person's presence decisions (a fired offline check and a fresh online report never interleave).
 * Presence is per person: every key here is a person id (see [RelayDeps.personOf]).
 */
class PresenceWatch {
    internal val pending = ConcurrentHashMap<String, Job>()
    /** Device id -> when it said it became idle; cleared when it says it is in use again or its last event socket closes. */
    internal val idleSince = ConcurrentHashMap<String, Long>()
    /** Person id -> the `activeAtMs` their co-members were told when they went away; absent while they are not away. */
    internal val awayAt = ConcurrentHashMap<String, Long>()
    private val locks = Array(64) { Any() }

    /** Test hook: runs inside the lock after an offline check found the person still gone, just before the report. */
    @Volatile internal var beforeOfflineReport: (String) -> Unit = {}

    internal fun lockFor(personId: String): Any = locks[Math.floorMod(personId.hashCode(), locks.size)]

    /** True while [personId]'s offline report waits out the grace: their co-members still have them as online. */
    fun offlinePending(personId: String): Boolean = pending.containsKey(personId)
}

/** Who [deviceId] acts as in presence and voice: its account, or itself for a guest or a device without one. */
fun RelayDeps.personOf(deviceId: String): String = store.device(deviceId)?.accountId ?: deviceId

/** The devices of the members (people) of [spaceId]. */
internal fun RelayDeps.memberDevices(spaceId: String): Set<String> =
    store.members(spaceId).flatMapTo(HashSet()) { store.deviceIdsOf(it.id) }

/**
 * The devices of the people that share any space with person [personId], and of their friends, without that person's
 * own: the only ones told about their presence.
 */
fun RelayDeps.coMembers(personId: String): Set<String> =
    (store.spacesOf(personId).flatMapTo(mutableSetOf()) { s -> memberDevices(s.id) } +
        store.friendIds(personId).flatMap { store.deviceIdsOf(it) }) - store.deviceIdsOf(personId).toSet()

/** The voice room [personId] is in and the devices of the people who may see that room (the only ones who may learn it), if any. */
private fun RelayDeps.voiceRoomOf(personId: String): Pair<String, Set<String>>? {
    val roomId = voice.roomOf(personId) ?: return null
    if (store.voiceRoom(roomId) == null) return null
    return roomId to access.roomAudience(roomId).flatMapTo(HashSet()) { store.deviceIdsOf(it) }
}

/**
 * [personId]'s voice room as [viewerId], a member of [spaceId], sees it: set only when the room belongs to that space and
 * the viewer may see it (a locked room they can't see reads as no room).
 */
fun RelayDeps.voiceRoomIn(spaceId: String, personId: String, viewerId: String): String? =
    voice.roomOf(personId)?.takeIf { store.voiceRoom(it)?.spaceId == spaceId && access.canSeeRoom(it, viewerId) }

/**
 * Sends [personId]'s presence to [to] (their co-members' devices by default); the voice room goes only to members of that
 * room's space. Away (and since when) is as last settled by [syncAway].
 */
private fun RelayDeps.emitPresence(personId: String, online: Boolean, lastSeenMs: Long?, to: Collection<String> = coMembers(personId)) {
    val inVoice = voiceRoomOf(personId)
    val awayAt = if (online) presence.awayAt[personId] else null
    for (id in to) {
        val roomId = inVoice?.takeIf { id in it.second }?.first
        hub.emit(id, RelayEvent.PresenceChanged(personId, online, lastSeenMs, roomId, away = awayAt != null, activeAtMs = awayAt))
    }
}

/**
 * When [personId] became away, or null when they are not: away means at least one device has an open event socket,
 * every such device has said it is idle, and they are in no voice room (its link open or within its grace). The time
 * is the latest last input among those devices (see [onIdleChanged]).
 */
private fun RelayDeps.awaySinceNow(personId: String): Long? {
    if (voice.roomOf(personId) != null) return null
    val connected = store.deviceIdsOf(personId).filter { hub.isConnected(it) }
    if (connected.isEmpty()) return null
    return connected.maxOf { presence.idleSince[it] ?: return null }
}

/**
 * Settles [personId]'s away state against what their co-members were last told; true when it changed (the caller then
 * reports it). Staying away keeps the time first reported. Call under [PresenceWatch.lockFor].
 */
private fun RelayDeps.syncAway(personId: String): Boolean {
    val now = awaySinceNow(personId)
    return if (now == null) presence.awayAt.remove(personId) != null
    else presence.awayAt.putIfAbsent(personId, now) == null
}

/** While [personId] is away: when the last of their devices became idle (what members see as `activeAtMs`); else null. */
fun RelayDeps.awayAt(personId: String): Long? = presence.awayAt[personId]

fun RelayDeps.isAway(personId: String): Boolean = awayAt(personId) != null

/**
 * Device [deviceId] of [personId] says it is idle (or in use again). The first "idle" sets its time; saying it again
 * keeps it. That time is the device's last input (Ruling R-SR2): [lastActiveAtMs] as long before now as it was before
 * [sentAtMs] on the device's clock (or, without [sentAtMs], as given), never in the future; now when it sends neither.
 * Co-members hear only when the person's away state changes.
 */
fun RelayDeps.onIdleChanged(personId: String, deviceId: String, idle: Boolean, lastActiveAtMs: Long? = null, sentAtMs: Long? = null) {
    synchronized(presence.lockFor(personId)) {
        val now = clock.nowMs()
        val activeAt = when {
            lastActiveAtMs == null -> now
            sentAtMs != null -> now - (sentAtMs - lastActiveAtMs).coerceAtLeast(0)
            else -> lastActiveAtMs.coerceAtMost(now)
        }
        if (idle) presence.idleSince.putIfAbsent(deviceId, activeAt) else presence.idleSince.remove(deviceId)
        if (syncAway(personId)) emitPresence(personId, isOnline(personId), null)
    }
}

/** How many of [personId]'s devices have an open event socket. */
private fun RelayDeps.connectedDevices(personId: String): Int = store.deviceIdsOf(personId).count { hub.isConnected(it) }

/** True while any of [personId]'s devices has an open event socket, or they are in a voice room (its link is open, or within its grace). */
fun RelayDeps.presentNow(personId: String): Boolean = voice.roomOf(personId) != null || connectedDevices(personId) > 0

/** What members see as [personId]'s presence: present, or gone for less than the offline grace. */
fun RelayDeps.isOnline(personId: String): Boolean = presentNow(personId) || presence.offlinePending(personId)

/**
 * [personId] joined, left or switched voice rooms; [spaceIds] are the spaces of the rooms involved and [wasInVoice]
 * whether they were in a room before; [deviceId] is the device that held (or holds) the seat. Only the co-members in
 * those spaces hear it, with the room they are in now. When the voice link is the person's only connection (no device
 * has an event socket), their online state changed too, and every co-member hears that; going offline writes the
 * seat device's last-seen time. Under the presence lock, so it never interleaves with an online or offline report.
 */
fun RelayDeps.onVoiceChanged(personId: String, spaceIds: Collection<String>, wasInVoice: Boolean, deviceId: String? = null) {
    synchronized(presence.lockFor(personId)) {
        val inVoice = voice.roomOf(personId) != null
        val eventOnline = connectedDevices(personId) > 0 || presence.offlinePending(personId)
        val online = eventOnline || inVoice
        if (!online && deviceId != null) store.setLastSeen(deviceId, clock.nowMs())
        // Joining voice ends away; leaving it with every device idle starts it again: everyone who sees them hears that.
        val awayChanged = syncAway(personId)
        val coMembers = coMembers(personId)
        val to = if ((!eventOnline && inVoice != wasInVoice) || awayChanged) coMembers
            else spaceIds.toSet().flatMapTo(HashSet()) { s -> memberDevices(s) }.filter { it in coMembers }
        emitPresence(personId, online, if (online) null else store.personLastSeen(personId).takeIf { it > 0 }, to)
    }
}

/**
 * One of [personId]'s devices opened its first event socket (it is already in the hub). Any pending offline report is
 * dropped, and when it is the person's only connected device their co-members hear they are online; a second device
 * says nothing. A caller that adds the device to the hub inside [PresenceWatch.lockFor] too makes two devices
 * connecting at once report exactly one online.
 */
fun RelayDeps.onConnected(personId: String) {
    // The device is already in the hub, so an offline check that runs after this lock sees it connected; one that
    // holds the lock now reports offline first, and this online report follows it.
    synchronized(presence.lockFor(personId)) {
        presence.pending.remove(personId)?.cancel()
        // A device that connects is in use until it says otherwise, so the person is no longer away.
        val awayChanged = syncAway(personId)
        if (connectedDevices(personId) <= 1 || awayChanged) emitPresence(personId, true, null)
    }
}

/**
 * One of [personId]'s event connections closed (the caller wrote that device's last-seen time). When none of the
 * person's devices is connected and they are in no voice room, their co-members hear they are offline after
 * [RelayDeps.presenceGraceMs], unless one reconnected meanwhile; the report carries the latest last-seen of their devices.
 */
fun RelayDeps.onDisconnected(personId: String) {
    // A person still in a voice room stays online; leaving voice reports them offline then (see onVoiceChanged). The
    // device that went may have been the only one in use: then they are away now.
    synchronized(presence.lockFor(personId)) {
        val awayChanged = syncAway(personId)
        if (presentNow(personId)) {
            if (awayChanged) emitPresence(personId, true, null)
            return
        }
    }
    lateinit var job: Job
    job = asyncScope.launch(start = CoroutineStart.LAZY) {
        try {
            delay(presenceGraceMs)
            synchronized(presence.lockFor(personId)) {
                if (!presentNow(personId)) {
                    presence.pending.remove(personId, job) // from here on a member list says offline too
                    presence.beforeOfflineReport(personId)
                    emitPresence(personId, false, store.personLastSeen(personId).takeIf { it > 0 })
                }
            }
        } finally {
            presence.pending.remove(personId, job)
        }
    }
    presence.pending.put(personId, job)?.cancel()
    job.start()
}
