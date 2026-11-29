package app.mjolnir.client

import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.Space
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.time.ZoneId

/** Whether a device is online, and when it was last seen (null while unknown or never). */
data class Presence(val online: Boolean, val lastSeenMs: Long?)

/** What a member list shows for a device: the dot (green when [online], grey otherwise) and "Online" or "Last seen …". */
data class PresenceDisplay(val online: Boolean, val text: String)

/** The display of [presence], or null to show nothing (no dot, no text) while it is unknown, as on an old relay. Both apps use it. */
fun presenceDisplay(presence: Presence?, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): PresenceDisplay? = when {
    presence == null -> null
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

    /** Replaces the map with what [spaces] say; a device in several spaces is the same device. */
    fun seed(spaces: List<Space>) {
        _presence.value = buildMap { for (s in spaces) for (m in s.members) put(m.deviceId, Presence(m.online, m.lastSeenMs)) }
    }

    fun onEvent(e: RelayEvent) {
        // A report may leave out when (online ones, and offline ones on an accounts relay): the last time known stays.
        if (e is RelayEvent.PresenceChanged) _presence.update {
            it + (e.deviceId to Presence(e.online, e.lastSeenMs ?: it[e.deviceId]?.lastSeenMs))
        }
    }

    fun clear() { _presence.value = emptyMap() }
}
