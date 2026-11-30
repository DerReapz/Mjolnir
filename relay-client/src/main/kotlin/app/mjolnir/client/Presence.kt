package app.mjolnir.client

import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.Space
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.time.ZoneId

/**
 * Whether a member is online, and when it was last seen (null while unknown or never). [away]: online, but every
 * connected device idle and not in voice, since [activeAtMs]. [voiceRoomId]: the voice room they are in, if any.
 */
data class Presence(
    val online: Boolean,
    val lastSeenMs: Long?,
    val away: Boolean = false,
    val activeAtMs: Long? = null,
    val voiceRoomId: String? = null,
)

/**
 * What a member list shows for a member: the dot (green when [online], yellow when also [away], grey otherwise) and
 * "Online", "Away · active 12m ago" or "Last seen …".
 */
data class PresenceDisplay(val online: Boolean, val text: String, val away: Boolean = false)

/** The display of [presence], or null to show nothing (no dot, no text) while it is unknown, as on an old relay. Both apps use it. */
fun presenceDisplay(presence: Presence?, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): PresenceDisplay? = when {
    presence == null -> null
    presence.online && presence.away -> PresenceDisplay(true, Messages.away(nowMs, presence.activeAtMs), away = true)
    presence.online -> PresenceDisplay(true, Messages.ONLINE)
    presence.lastSeenMs == null -> null
    else -> PresenceDisplay(false, Messages.lastSeen(nowMs, presence.lastSeenMs, zone))
}

/**
 * Who is online, by member id (the person on an accounts relay, the device before): seeded from the spaces' members,
 * then kept current by the relay's presence events.
 */
class PresenceTracker {
    private val _presence = MutableStateFlow<Map<String, Presence>>(emptyMap())
    val presence: StateFlow<Map<String, Presence>> = _presence.asStateFlow()

    /**
     * Replaces the map with what [spaces] say; a device in several spaces is the same device. Only the space owning a
     * voice room reports someone in it, so a room seen in any space is kept.
     */
    fun seed(spaces: List<Space>) {
        _presence.value = buildMap {
            for (s in spaces) for (m in s.members) {
                put(m.deviceId, Presence(m.online, m.lastSeenMs, m.away, m.activeAtMs, m.voiceRoomId ?: get(m.deviceId)?.voiceRoomId))
            }
        }
    }

    fun onEvent(e: RelayEvent) {
        // A report may leave out when (online ones, and offline ones on an accounts relay): the last time known stays.
        if (e is RelayEvent.PresenceChanged) _presence.update {
            val away = e.online && e.away
            it + (e.deviceId to Presence(e.online, e.lastSeenMs ?: it[e.deviceId]?.lastSeenMs, away, e.activeAtMs.takeIf { away }, e.voiceRoomId.takeIf { e.online }))
        }
    }

    fun clear() { _presence.value = emptyMap() }
}

/**
 * Tells the relay whether this device is idle (`POST /v1/presence/idle`), so it can show the person as Away. The app
 * calls [setIdle] when its own idle state changes (the PC: 10 minutes without input; the phone: backgrounded, or the
 * screen off 10 minutes) and passes [onEvent] the relay events: the relay counts a device that (re)connects as in use,
 * so an idle device says so again after each [RelayEvent.Connected]. A failed report is tried again at the next change
 * or connect. Nothing is sent while [enabled] is false (device mode, or a relay without servers).
 */
class IdleReporter(
    private val api: () -> RelayApi?,
    private val scope: CoroutineScope,
    private val enabled: () -> Boolean = { true },
) {
    @Volatile private var idle = false
    /** When this device last had input, sent with "idle" (Ruling R-SR2); null: the relay uses the time it hears. */
    @Volatile private var lastActiveAtMs: Long? = null
    /** What the relay holds for this device; guarded by [mutex]. */
    private var reported = false
    private val mutex = Mutex()

    /** This device's idle state as last set. */
    val isIdle: Boolean get() = idle

    /** [lastActiveAtMs], with [value] true, is when this device was last in use (said again after each reconnect). */
    fun setIdle(value: Boolean, lastActiveAtMs: Long? = null) {
        this.lastActiveAtMs = if (value) lastActiveAtMs else null
        idle = value
        sync(reconnected = false)
    }

    fun onEvent(e: RelayEvent) {
        if (e is RelayEvent.Connected) sync(reconnected = true)
    }

    private fun sync(reconnected: Boolean) {
        scope.launch {
            mutex.withLock {
                if (reconnected) reported = false
                val want = idle
                if (want == reported || !enabled()) return@withLock
                val a = api() ?: return@withLock
                try {
                    a.setIdle(want, if (want) lastActiveAtMs else null)
                    reported = want
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Tried again at the next change or connect.
                }
            }
        }
    }
}
