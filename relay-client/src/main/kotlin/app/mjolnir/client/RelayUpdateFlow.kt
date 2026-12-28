package app.mjolnir.client

import app.mjolnir.protocol.RelayUpdateState
import app.mjolnir.protocol.Versions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/** Whether to show *Update relay*: signed in to the account that runs the relay. */
val AccountState.isRelayAdmin: Boolean get() = this is AccountState.SignedIn && account.relayAdmin

/** The relay admin's *Update relay* row: the relay's [version] once known, what the update is doing or did, and whether one is running. */
data class RelayUpdateUi(val version: String? = null, val message: String? = null, val busy: Boolean = false)

/**
 * *Update relay* in Settings, shared by the apps and shown only to the relay's admin ([app.mjolnir.protocol.Account.relayAdmin]):
 * asks the relay to update itself, then looks every [POLL_MS] until it says there was nothing newer, it failed, or it
 * went away and came back with a newer version.
 */
class RelayUpdateFlow(
    private val api: () -> RelayApi?,
    private val scope: CoroutineScope,
    /** Milliseconds that only move forward (not the wall clock). */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val _state = MutableStateFlow(RelayUpdateUi())
    val state: StateFlow<RelayUpdateUi> = _state.asStateFlow()

    private val running = AtomicBoolean(false)

    /** Reads the relay's version for the row (Settings opened). Says nothing when it can't. */
    fun load(): Job = scope.launch {
        val relay = api() ?: return@launch
        try {
            val version = relay.relayUpdateStatus().version
            if (relay === api()) _state.update { it.copy(version = version) }
        } catch (_: RelayException) {
        }
    }

    /** The admin confirmed *Update relay*. Does nothing while one runs. */
    fun update(): Job = scope.launch {
        if (!running.compareAndSet(false, true)) return@launch
        try {
            run()
        } finally {
            _state.update { it.copy(busy = false) }
            running.set(false)
        }
    }

    private suspend fun run() {
        val relay = api() ?: return
        say(Messages.CHECKING_FOR_RELAY_UPDATE)
        val before = try {
            relay.updateRelay().version
        } catch (e: RelayException) {
            return finish(Messages.relayUpdateRefused(e))
        }
        _state.update { it.copy(version = before) }
        var goneAt: Long? = null
        while (true) {
            delay(POLL_MS)
            // The app moved to another relay: this row is about that one now.
            if (api() !== relay) { _state.value = RelayUpdateUi(); return }
            val status = try {
                relay.relayUpdateStatus()
            } catch (e: RelayException) {
                if (e.kind !in AWAY) return finish(Messages.RELAY_UPDATE_FAILED)
                val since = goneAt ?: clock().also { goneAt = it }
                if (clock() - since >= GONE_LIMIT_MS) return finish(Messages.RELAY_NOT_BACK)
                say(Messages.RELAY_RESTARTING)
                continue
            }
            goneAt = null
            when {
                Versions.isNewer(status.version, before) -> return finish(Messages.relayUpdated(status.version), status.version)
                status.state == RelayUpdateState.RUNNING -> say(Messages.CHECKING_FOR_RELAY_UPDATE)
                status.state == RelayUpdateState.UP_TO_DATE -> return finish(Messages.relayUpToDate(status.version))
                // IDLE: it restarted without becoming newer.
                else -> return finish(Messages.RELAY_UPDATE_FAILED)
            }
        }
    }

    private fun say(message: String) = _state.update { it.copy(message = message, busy = true) }

    private fun finish(message: String, version: String? = null) =
        _state.update { RelayUpdateUi(version ?: it.version, message, busy = false) }

    companion object {
        const val POLL_MS = 2_000L
        const val GONE_LIMIT_MS = 5 * 60_000L

        /** How a relay that is restarting looks: no answer, or a reverse proxy's error page (a 5xx, or a 404 that isn't the relay's own). */
        private val AWAY = setOf(RelayErrorKind.NETWORK, RelayErrorKind.SERVER, RelayErrorKind.RELAY_OUTDATED)
    }
}
