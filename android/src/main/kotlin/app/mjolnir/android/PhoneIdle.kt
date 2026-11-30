package app.mjolnir.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** How long the screen is off before the phone counts as idle (as long as the PC's no-input threshold). */
const val SCREEN_OFF_IDLE_MS = 10 * 60_000L

/**
 * The phone's idle state for Away: idle while the app is in the background ([foreground] false, from the process
 * lifecycle), or once the screen has been off [screenOffMs]. Each change goes to [setIdle] (the app's
 * [app.mjolnir.client.IdleReporter], which tells the relay only what changed and says it again after a reconnect).
 */
class PhoneIdle(
    /** The new state and, going idle, when the phone was last in use (Ruling R-SR2: Away counts from it). */
    private val setIdle: (idle: Boolean, lastActiveAtMs: Long?) -> Unit,
    private val scope: CoroutineScope,
    foreground: StateFlow<Boolean>,
    private val screenOffMs: Long = SCREEN_OFF_IDLE_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private var inFront = foreground.value
    private var screenOffLong = false
    /** When the app last went to the background, and when the screen last went off (null while it is on). */
    private var backgroundAt: Long? = if (inFront) null else clock()
    private var screenOffAt: Long? = null
    private var screenTimer: Job? = null
    private var told: Boolean? = null

    init {
        scope.launch {
            foreground.collect { fg ->
                synchronized(lock) {
                    if (inFront && !fg) backgroundAt = clock()
                    if (fg) backgroundAt = null
                    inFront = fg
                }
                update()
            }
        }
    }

    /** The screen went on or off (`ACTION_SCREEN_ON` / `ACTION_SCREEN_OFF`). */
    fun screenChanged(on: Boolean) {
        synchronized(lock) {
            screenTimer?.cancel()
            screenTimer = null
            screenOffLong = false
            screenOffAt = if (on) null else screenOffAt ?: clock()
            if (!on) {
                screenTimer = scope.launch {
                    delay(screenOffMs)
                    synchronized(lock) { screenOffLong = true }
                    update()
                }
            }
        }
        update()
    }

    private fun update() {
        var lastActive: Long? = null
        val idle = synchronized(lock) {
            val now = !inFront || screenOffLong
            if (told == now || (told == null && !now)) return // nothing new (and "active" is what the relay assumes)
            told = now
            // The earlier of going to the background and the screen going off: the phone was last used then.
            if (now) lastActive = listOfNotNull(backgroundAt.takeIf { !inFront }, screenOffAt.takeIf { screenOffLong }).minOrNull()
            now
        }
        setIdle(idle, lastActive)
    }
}
