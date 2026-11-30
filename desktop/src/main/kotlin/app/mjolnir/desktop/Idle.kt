package app.mjolnir.desktop

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Structure

/** How long without input before this PC counts as idle (the relay then shows its person as Away, if no other device is in use). */
const val IDLE_THRESHOLD_MS = 10 * 60_000L

/** How often the idle time is read. */
const val IDLE_CHECK_MS = 15_000L

/**
 * Turns the time since the last input ([idleMillis]) into idle / in use, and calls [report] only when that changes:
 * idle at [thresholdMs] or more without input, in use again at the next input.
 */
class IdleWatcher(
    private val idleMillis: () -> Long,
    /** The new state and, going idle, when the last input was (Ruling R-SR2: Away counts from it). */
    private val report: (idle: Boolean, lastActiveAtMs: Long?) -> Unit,
    private val thresholdMs: Long = IDLE_THRESHOLD_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    @Volatile private var idle = false

    @Synchronized fun check() {
        val idleFor = idleMillis()
        val now = idleFor >= thresholdMs
        if (now != idle) {
            idle = now
            report(now, if (now) clock() - idleFor else null)
        }
    }
}

/**
 * The OS's time since the last keyboard or mouse input, on Windows through `GetLastInputInfo` (JNA); null anywhere else,
 * or when JNA can't load, so the caller falls back to the app window's last input.
 */
object WindowsIdle {
    @Structure.FieldOrder("cbSize", "dwTime")
    class LastInputInfo : Structure() {
        @JvmField var cbSize: Int = 8
        @JvmField var dwTime: Int = 0
    }

    private interface User32 : Library {
        fun GetLastInputInfo(info: LastInputInfo): Boolean
    }

    private interface Kernel32 : Library {
        fun GetTickCount(): Int
    }

    private val libs: Pair<User32, Kernel32>? by lazy {
        if (!System.getProperty("os.name").orEmpty().lowercase().contains("win")) return@lazy null
        try {
            Native.load("user32", User32::class.java) to Native.load("kernel32", Kernel32::class.java)
        } catch (_: Throwable) {
            null
        }
    }

    fun idleMillis(): Long? {
        val (user32, kernel32) = libs ?: return null
        return try {
            val info = LastInputInfo()
            if (!user32.GetLastInputInfo(info)) return null
            // Both are 32-bit tick counts that wrap every 49.7 days: the unsigned difference is right across a wrap.
            (kernel32.GetTickCount() - info.dwTime).toLong() and 0xFFFF_FFFFL
        } catch (_: Throwable) {
            null
        }
    }
}
