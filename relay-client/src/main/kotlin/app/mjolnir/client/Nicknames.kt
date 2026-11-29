package app.mjolnir.client

import app.mjolnir.protocol.Peer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val MAX_NICKNAME_CODE_POINTS = 40

/** Marks a store whose keys are person ids (see [Nicknames.keyByPeople]); never shown. */
private const val PEOPLE_KEYS_MARK = "\u0000people"

/**
 * Local nicknames for peers, persisted through [store]: keyed by device id on a relay from before accounts, by person id
 * once signed in ([keyByPeople]).
 */
class Nicknames(private val store: JsonFileStore<Map<String, String>>) {
    private val state = MutableStateFlow(store.read().shown())

    private fun Map<String, String>.shown() = this - PEOPLE_KEYS_MARK

    val changes: StateFlow<Map<String, String>> = state.asStateFlow()

    fun get(deviceId: String): String? = state.value[deviceId]

    /** Trims and caps at 40 code points; a blank nickname removes the entry. */
    fun set(deviceId: String, nickname: String) {
        val trimmed = nickname.trim()
        if (trimmed.isEmpty()) return remove(deviceId)
        val capped = if (trimmed.codePointCount(0, trimmed.length) > MAX_NICKNAME_CODE_POINTS) {
            trimmed.substring(0, trimmed.offsetByCodePoints(0, MAX_NICKNAME_CODE_POINTS))
        } else trimmed
        state.value = store.update { it + (deviceId to capped) }.shown()
    }

    fun remove(deviceId: String) {
        state.value = store.update { it - deviceId }.shown()
    }

    /** Forgets every nickname (the pairings they belonged to are gone, e.g. after a relay change), and how they were keyed. */
    fun clear() {
        state.value = store.update { emptyMap() }
    }

    /**
     * At sign-in: the first time, the device-keyed entries are dropped (members are people now); after that the
     * person-keyed ones stay.
     */
    fun keyByPeople() {
        state.value = store.update { m -> if (PEOPLE_KEYS_MARK in m) m else mapOf(PEOPLE_KEYS_MARK to "1") }.shown()
    }

    fun displayName(peer: Peer): String = get(peer.deviceId) ?: peer.name
}
