package app.mjolnir.android.calls

import app.mjolnir.client.RelayException
import app.mjolnir.client.voice.CallController
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.RelayEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Hears a call while the app is in the background (its event socket is closed then). The relay sends a sleeping phone a
 * call push (a DM call ringing, or a group call that started) and replays the calls going on to a socket that connects,
 * so on each call push [check] opens the call-only event socket ([events]: `RelayApi.callEvents`, which never counts for
 * presence or last seen) briefly: [settleMs] for the replay, then for as long as a call rings here (so answered
 * elsewhere, missed or ended takes the notification down), at most [maxMs]. Only when [enabled] (friends on, signed in,
 * app in the background).
 */
class RingListener(
    private val events: () -> Flow<RelayEvent>,
    private val calls: CallController,
    private val scope: CoroutineScope,
    private val enabled: () -> Boolean,
    private val settleMs: Long = SETTLE_MS,
    private val maxMs: Long = Limits.CALL_RING_MS + 5_000L,
) {
    private var job: Job? = null

    fun check() {
        synchronized(this) {
            if (job?.isActive == true || !enabled()) return
            job = scope.launch { withTimeoutOrNull(maxMs) { listen() } }
        }
    }

    private suspend fun listen() = coroutineScope {
        val socket = launch {
            try {
                events().collect { calls.onEvent(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: RelayException) {
                // No socket now: the next doorbell (or opening the app) tries again.
            }
        }
        delay(settleMs)
        calls.ringing.first { it.isEmpty() }
        socket.cancel()
    }

    private companion object { const val SETTLE_MS = 3_000L }
}
