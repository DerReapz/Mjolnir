package app.mjolnir.client.voice.clarity

/**
 * What the speaker played recently, for the echo reducer: the playout loop [push]es each mixed 20 ms frame's RMS
 * level (dBFS) with the time it played, and capture asks [levelAt] for the level at a past moment.
 *
 * It keeps the last [KEEP_MS] (400 ms) of pushes. Playout and capture run on different threads, so access is locked;
 * both are called once per 20 ms frame (capture asks a few dozen times), so the lock is never contended for long.
 */
class FarEndReference {
    private val lock = Any()
    private val times = LongArray(CAPACITY)
    private val levels = FloatArray(CAPACITY)
    private var newest = -1 // index of the newest entry
    private var size = 0

    /** Records that a frame at [levelDb] dBFS started playing at [atMs]. */
    fun push(levelDb: Float, atMs: Long) {
        synchronized(lock) {
            if (size > 0 && atMs < times[newest]) size = 0 // the clock went backwards: start over
            newest = (newest + 1) % CAPACITY
            times[newest] = atMs
            levels[newest] = levelDb
            if (size < CAPACITY) size++
            // Forget what is older than the window.
            while (size > 1 && times[(newest - size + 1 + CAPACITY) % CAPACITY] <= atMs - KEEP_MS) size--
        }
    }

    /** The level that was playing at [atMs], or [UNKNOWN_DB] (−100) if nothing known played then. */
    fun levelAt(atMs: Long): Float {
        synchronized(lock) {
            if (size == 0) return UNKNOWN_DB
            val latest = times[newest]
            if (atMs <= latest - KEEP_MS) return UNKNOWN_DB
            for (n in 0 until size) {
                val i = (newest - n + CAPACITY) % CAPACITY
                if (times[i] <= atMs) return if (atMs - times[i] < VALID_MS) levels[i] else UNKNOWN_DB
            }
            return UNKNOWN_DB
        }
    }

    companion object {
        const val UNKNOWN_DB = -100f
        const val KEEP_MS = 400L

        /** A push covers its 20 ms frame, with 10 ms of slack for playout timing jitter. */
        private const val VALID_MS = 30L
        private const val CAPACITY = 64
    }
}
