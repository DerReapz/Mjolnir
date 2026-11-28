package app.mjolnir.client.voice

import java.util.concurrent.ConcurrentLinkedDeque

/**
 * A microphone that yields a 1 kHz tone while [loud], else silence, paced at one 20 ms frame per read. While [lost]
 * (unplugged) its reads return -1, as a device gone mid-call does.
 */
class FakeMic(@Volatile var loud: Boolean = false, @Volatile var lost: Boolean = false) : AudioInput {
    @Volatile var started = false
    @Volatile var stopped = false
    /** The thread [start] ran on. */
    @Volatile var startThread: String? = null
    private var index = 0

    override fun start() { started = true; startThread = Thread.currentThread().name }

    override fun read(into: ShortArray): Int {
        if (stopped || lost) return -1
        Thread.sleep(20)
        val frame = if (loud) Signals.tone(index) else Signals.silence()
        index++
        frame.copyInto(into)
        return frame.size
    }

    override fun stop() { stopped = true }
}

/** A speaker that keeps what it is given; while [lost] (unplugged) its writes throw. */
class FakeSpeaker(@Volatile var lost: Boolean = false) : AudioOutput {
    @Volatile var started = false
    @Volatile var stopped = false
    val frames = ConcurrentLinkedDeque<ShortArray>()

    override fun start() { started = true }
    override fun write(pcm: ShortArray) { if (lost) error("device unplugged"); frames.addLast(pcm.copyOf()); while (frames.size > 500) frames.pollFirst() }
    override fun stop() { stopped = true }

    /** RMS of the last [n] frames written (0 when none). */
    fun recentRms(n: Int = 10): Double {
        val last = frames.toList().takeLast(n)
        if (last.isEmpty()) return 0.0
        return last.map { Signals.rms(it) }.average()
    }
}

/**
 * A microphone that plays [clip] in a loop, paced at one 20 ms frame per read. [reads] counts the frames read, so a
 * test can measure in frames of audio (deterministic under CI load) rather than in wall time.
 */
class ClipMic(private val clip: ShortArray) : AudioInput {
    @Volatile var started = false
    @Volatile var stopped = false
    @Volatile var reads = 0
        private set
    private var pos = 0

    override fun start() { started = true }

    override fun read(into: ShortArray): Int {
        if (stopped) return -1
        Thread.sleep(20)
        for (i in into.indices) { into[i] = clip[pos]; pos = (pos + 1) % clip.size }
        reads++
        return into.size
    }

    override fun stop() { stopped = true }
}
