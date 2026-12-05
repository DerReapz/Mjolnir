package app.mjolnir.client.voice

import app.mjolnir.client.voice.clarity.ClarityChain
import app.mjolnir.client.voice.clarity.VoiceClaritySettings
import app.mjolnir.client.voice.clarity.rmsDbfs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

sealed interface VoiceState {
    /** Opening the first link. */
    data object Connecting : VoiceState
    /** In the room: the relay sent its roster. */
    data object Live : VoiceState
    /** The link dropped; trying again (for up to 30 s). */
    data object Reconnecting : VoiceState
    /**
     * Over. [reason] is null for [VoiceSession.leave]; `connection_lost` when reconnecting gave up; the relay's reason
     * (`room_full`, `removed`, `room_deleted`, `replaced`, `not_found`) when it closed the link; [VoiceSession.AUDIO_ERROR]
     * when the microphone or speaker failed.
     */
    data class Ended(val reason: String?) : VoiceState
}

/** Paces the playout: returns once per 20 ms frame. */
fun interface VoiceTicker {
    suspend fun awaitTick()
}

/** A fixed-rate 20 ms tick on [nowMs]; when it falls far behind (a stalled device) it starts afresh rather than bursting. */
class RealtimeTicker(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 }) : VoiceTicker {
    private var next = -1L

    override suspend fun awaitTick() {
        val now = nowMs()
        if (next < 0 || now - next > MAX_BEHIND_MS) next = now
        next += OpusCodec.FRAME_MS
        val wait = next - nowMs()
        if (wait > 0) delay(wait)
    }

    private companion object {
        const val MAX_BEHIND_MS = 100L
    }
}

/**
 * One device in one voice room: captures [input], sends it over a link from [links], and plays what the others say on
 * [output]. Three loops run in [scope]:
 * - capture: read a frame, detect speech, gate (mute, push to talk or open mic), encode, send;
 * - receive: each frame goes into its speaker's [JitterBuffer] (on the link's reader);
 * - playout, every 20 ms: pop each speaker, decode, mix, write.
 *
 * An unexpected close reconnects with backoff for up to [reconnectLimitMs], then ends with `connection_lost`; a close
 * with a relay reason ends at once with it. Every sent frame carries a sequence number that advances every 20 ms whether
 * or not the frame is sent, so the receiver's buffer sees silences as gaps in time.
 *
 * [selfId], when given, is who this device is in the rosters (the account id when signed in, else the device id): it is
 * put in [speaking] while this device's own speech is being sent, and its own frames are never played.
 *
 * **Clarity.** With a [clarity] chain, each captured frame is cleaned (echo reduction, then noise removal, with
 * [claritySettings] read per frame) before the speaking detector, so the detector, the gate and the encoder all get the
 * cleaned audio. On open mic, while the noise model runs, a frame only counts towards speech if its level is over the
 * detector's threshold AND the model's voice probability averaged over the last 60 ms is at least 0.5; the detector's
 * hold and release apply to that combined test, so a fan or keyboard never opens the mic and word endings still aren't
 * cut. While the model doesn't run (strength 0, paused, or a frame skipped to catch up), and from the moment noise
 * removal is set to 0% (while the model ramps down), the level alone decides. The
 * chain is started for the call ([ClarityChain.onCallStart]) on the capture thread before the first frame. The playout
 * pushes each mixed frame's level to the chain's [ClarityChain.far], for the echo reducer.
 *
 * [switchDevices] swaps the microphone and speaker mid-call; the link, roster and jitter buffers stay.
 *
 * **A device lost mid-call** (unplugged: a read returns -1 or throws, or a write throws, while its loop is live) stops
 * that loop and is reported to [onDeviceLost], which reopens the devices ([VoiceController] does, with [switchDevices]);
 * the call stays in the room meanwhile. With no [onDeviceLost], it ends the call with [AUDIO_ERROR], so a dead
 * microphone is never left silently in the room. A device that fails to start ends the call with [AUDIO_ERROR].
 */
class VoiceSession(
    private val links: VoiceLinkFactory,
    input: AudioInput,
    output: AudioOutput,
    private val scope: CoroutineScope,
    private val selfId: String? = null,
    private val reconnectLimitMs: Long = RECONNECT_LIMIT_MS,
    private val ticker: VoiceTicker = RealtimeTicker(),
    private val audioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val backoffMs: (attempt: Int) -> Long = { min(MAX_BACKOFF_MS, 250L shl it.coerceIn(0, 4)) },
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    /** Cleans each captured frame before the speaking detector; its far-end reference is fed by the playout. */
    private val clarity: ClarityChain? = null,
    /** Read on every captured frame from the capture thread: must be a cheap read (a volatile field) that never blocks. */
    private val claritySettings: () -> VoiceClaritySettings = { DEFAULT_CLARITY },
    /** The speaker's name for the echo reducer's memory (see [VoiceAudioFactory.deviceKey]). */
    speakerKey: String = "default",
    /** Hears that the microphone or speaker was lost mid-call (on the audio thread): reopen them with [switchDevices]. */
    private val onDeviceLost: ((VoiceSession) -> Unit)? = null,
) {
    private val _state = MutableStateFlow<VoiceState>(VoiceState.Connecting)
    val state: StateFlow<VoiceState> = _state.asStateFlow()

    private val _speaking = MutableStateFlow<Set<String>>(emptySet())
    /** Device ids speaking right now (this device's own [selfId] too, while its speech is sent). */
    val speaking: StateFlow<Set<String>> = _speaking.asStateFlow()

    private val _mutedIds = MutableStateFlow<Set<String>>(emptySet())
    /** Device ids of the room shown muted (this device's own [selfId] as set here, the others as the relay last said). */
    val mutedIds: StateFlow<Set<String>> = _mutedIds.asStateFlow()

    private val _participants = MutableStateFlow<List<String>>(emptyList())
    /** Member ids in the room as the relay's roster last said (this device's own included); empty while not connected. */
    val participants: StateFlow<List<String>> = _participants.asStateFlow()

    @Volatile private var muted = false
    @Volatile private var talking = false
    /** Open mic sends only what sounds like speech; otherwise frames are sent while [setTalking] holds the gate. */
    @Volatile var openMic: Boolean = false

    /** Mutes or unmutes the mic and tells the room (now, and again on every new link while muted). */
    fun setMuted(muted: Boolean) {
        synchronized(muteLock) {
            this.muted = muted
            if (!ended.get()) {
                selfId?.let { id -> _mutedIds.update { if (muted) it + id else it - id } }
                current?.sendMuted(muted)
            }
        }
    }

    /** The push-to-talk gate; ignored on [openMic]. */
    fun setTalking(talking: Boolean) { this.talking = talking }

    /** Deafened: the playout writes silence (who speaks still shows). Muting the mic too is [VoiceController]'s part. */
    @Volatile var deafened: Boolean = false

    private class Speaker {
        val buffer = JitterBuffer()
        val codec = OpusCodec()
        val detector = SpeakingDetector()
        var speaking = false
    }

    /** Guards [speakers] and every [JitterBuffer] in it (pushed by the link's reader, popped by playout). */
    private val lock = Any()
    private val speakers = LinkedHashMap<String, Speaker>()
    @Volatile private var roster: List<String> = emptyList()
    @Volatile private var selfSpeaking = false
    @Volatile private var current: VoiceLink? = null
    private val ended = AtomicBoolean(false)
    /** Completes once the session ended and the link it had then is gone. */
    private val linkGone = CompletableDeferred<Unit>()
    /** Orders what [setMuted] and a new link say about the mute, so the relay is never left with an older state. */
    private val muteLock = Any()
    /** Every job of the session; guards [captureJob], [playoutJob] and the device swap. */
    private val jobs = mutableListOf<Job>()
    @Volatile private var input: AudioInput = input
    @Volatile private var output: AudioOutput = output
    @Volatile private var speakerKey: String = speakerKey
    private var captureJob: Job
    private var playoutJob: Job

    // Capture state that outlives one capture loop, so a device switch carries on where it was. Only the capture loop
    // touches it, and a new loop starts only after the old one ended (joined), which orders the accesses.
    private var seq = 0
    private var lastReadMs = -1L
    private var callStarted = false

    /** Ends the session (as a leave) when [scope] ends, so a cancelled scope never leaves the mic on or the device in the room. */
    private val scopeWatch: DisposableHandle? = scope.coroutineContext[Job]?.invokeOnCompletion { finish(null) }

    init {
        synchronized(jobs) {
            // Undispatched, so the first link is open (and closeable by leave) when the constructor returns.
            jobs += scope.launch(start = CoroutineStart.UNDISPATCHED) { connect() }
            captureJob = launchAudio { capture(input, after = null) }
            playoutJob = launchAudio { playout(output, after = null) }
            jobs += captureJob
            jobs += playoutJob
        }
    }

    /**
     * Swaps the microphone and speaker for [input] and [output] (a device chosen mid-call): the old ones stop, and the
     * capture and playout loops start again on the new ones once the old loops have ended. The link, roster and jitter
     * buffers stay, so the room sees no leave or join. [speakerKey] names the new speaker; the echo reducer starts
     * learning afresh from what it remembers for it. After the session ended this does nothing (the given devices are
     * never started).
     */
    fun switchDevices(input: AudioInput, output: AudioOutput, speakerKey: String = this.speakerKey) {
        synchronized(jobs) {
            if (ended.get()) return
            val oldInput = this.input
            val oldCapture = captureJob
            val oldPlayout = playoutJob
            this.input = input
            this.output = output
            this.speakerKey = speakerKey
            oldCapture.cancel()
            oldPlayout.cancel()
            runCatching { oldInput.stop() } // unblocks a pending read; each old loop stops its own device as it ends
            captureJob = launchAudio { capture(input, after = oldCapture) }
            playoutJob = launchAudio { playout(output, after = oldPlayout) }
            jobs.remove(oldCapture); jobs.remove(oldPlayout)
            jobs += captureJob
            jobs += playoutJob
        }
    }

    /** Atomic: a loop cancelled before it ever ran still runs (and returns at once), so its device is always stopped. */
    @OptIn(DelicateCoroutinesApi::class)
    private fun launchAudio(loop: suspend () -> Unit): Job = scope.launch(audioDispatcher, start = CoroutineStart.ATOMIC) { loop() }

    /** Leaves the room for good: the relay drops this device at once. */
    fun leave() = finish(null)

    /** Ends the call as [AUDIO_ERROR]: its devices can't be got back. */
    internal fun endWithAudioError() = finish(AUDIO_ERROR)

    /** A live loop's device was lost: tell [onDeviceLost], or end the call when no one would reopen it. */
    private fun deviceLost() {
        if (ended.get()) return
        val report = onDeviceLost ?: return finish(AUDIO_ERROR)
        report(this)
    }

    /** After the session ended: waits up to [timeoutMs] for its link to be gone (a leave's close handshake done); true when it is. */
    suspend fun awaitLinkClosed(timeoutMs: Long): Boolean = withTimeoutOrNull(timeoutMs) { linkGone.await() } != null

    private fun finish(reason: String?) {
        if (!ended.compareAndSet(false, true)) return
        _state.value = VoiceState.Ended(reason)
        scopeWatch?.dispose()
        val link = current
        current = null
        link?.close()
        if (link == null) linkGone.complete(Unit) else link.closeReason.invokeOnCompletion { linkGone.complete(Unit) }
        synchronized(jobs) { jobs.forEach { it.cancel() } }
        runCatching { input.stop() } // unblocks a pending read
        synchronized(lock) { speakers.clear() }
        _speaking.value = emptySet()
        _mutedIds.value = emptySet()
        _participants.value = emptyList()
    }

    private fun setState(s: VoiceState) = _state.update { if (it is VoiceState.Ended) it else s }

    private suspend fun connect() {
        var lostSince = nowMs()
        var attempt = 0
        var everLive = false
        while (!ended.get()) {
            val live = CompletableDeferred<Unit>()
            val link = try {
                links.open(
                    onRoster = { r ->
                        val ids = r.participants
                        roster = ids
                        if (!ended.get()) _participants.value = ids
                        synchronized(lock) { speakers.keys.retainAll(ids.toSet()) }
                        synchronized(muteLock) {
                            if (!ended.get()) {
                                val self = selfId
                                _mutedIds.value = r.muted.toSet().let { m -> if (self == null) m else if (muted) m + self else m - self }
                                // The relay holds another state for this device (a mute sent on a link that dropped): say it again.
                                if (self != null && (self in r.muted) != muted) current?.sendMuted(muted)
                            }
                        }
                        live.complete(Unit)
                        setState(VoiceState.Live)
                    },
                    onFrame = ::onFrame,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // No link at all (no relay configured, say): end, so the mic and playout stop with it.
                return finish(CONNECTION_LOST)
            }
            synchronized(muteLock) {
                current = link
                if (muted) link.sendMuted(true)
            }
            try {
                if (ended.get()) return
                // Until the relay's roster arrives, the attempt counts against the reconnect limit.
                val remaining = reconnectLimitMs - (nowMs() - lostSince)
                val settled = withTimeoutOrNull(remaining.coerceAtLeast(1)) {
                    select<Unit> {
                        live.onAwait {}
                        link.closeReason.onAwait {}
                    }
                }
                if (settled == null) return finish(CONNECTION_LOST)
                val reason = link.closeReason.await()
                if (ended.get()) return
                if (reason != null) return finish(reason)
            } finally {
                // Left, cancelled or given up while the link is open: close it (a leave), so it never lingers.
                if (!link.closeReason.isCompleted) link.close()
                if (current === link) current = null
            }
            roster = emptyList() // the participants stay shown while it reconnects
            synchronized(lock) { speakers.clear() }
            if (live.isCompleted) { everLive = true; lostSince = nowMs(); attempt = 0 }
            val elapsed = nowMs() - lostSince
            if (elapsed >= reconnectLimitMs) return finish(CONNECTION_LOST)
            setState(if (everLive) VoiceState.Reconnecting else VoiceState.Connecting)
            delay(min(backoffMs(attempt++), reconnectLimitMs - elapsed))
        }
    }

    private fun onFrame(speakerIndex: Int, seq: Int, opus: ByteArray) {
        val id = roster.getOrNull(speakerIndex) ?: return
        if (id == selfId) return
        synchronized(lock) {
            if (ended.get()) return
            speakers.getOrPut(id) { Speaker() }.buffer.push(seq, opus)
        }
    }

    /** The capture loop on [input]; after a device switch it first waits for the old loop ([after]) to end. */
    private suspend fun capture(input: AudioInput, after: Job?) {
        val frame = ShortArray(OpusCodec.FRAME_SAMPLES)
        val codec = OpusCodec()
        val detector = SpeakingDetector()
        val voice = VoiceProbability()
        val chain = clarity
        // On open mic, the frames just before speech was recognised, so its start is not cut off.
        val preRoll = ArrayDeque<Pair<Int, ByteArray>>()
        var sending = false
        var started = false
        try {
            awaitPredecessor(after)
            if (ended.get() || !currentCoroutineContext().isActive) return
            if (chain != null) {
                // Here, on the capture thread with no frame in flight: onCallStart isn't thread-safe.
                if (!callStarted) chain.onCallStart(speakerKey) else chain.echo.onCallStart(speakerKey)
            }
            callStarted = true
            input.start()
            started = true
            if (lastReadMs >= 0) {
                // The frames the switch took still pass in sequence numbers, so the others' buffers see a gap in time.
                val missed = (nowMs() - lastReadMs) / OpusCodec.FRAME_MS - 1
                if (missed > 0) seq = ((seq + missed) and 0xFFFFL).toInt()
            }
            // A blocking read returns once per frame, so a cancelled scope is noticed within 20 ms.
            while (!ended.get() && currentCoroutineContext().isActive) {
                val n = input.read(frame)
                if (ended.get() || !currentCoroutineContext().isActive) break
                if (n < 0) { deviceLost(); break } // unplugged: nothing stopped it
                if (n < frame.size) frame.fill(0, n)
                val readAt = nowMs()
                lastReadMs = readAt
                val s = seq
                seq = (seq + 1) and 0xFFFF
                // Cleaned even while muted, so Auto and the echo reducer stay warm for the unmute.
                val settings = claritySettings()
                // The frame's start (the read returns at its end): the far end's times are when each frame started playing.
                val prob = chain?.process(frame, frame.size, readAt - OpusCodec.FRAME_MS, settings)
                // Turned off, the model still runs while its strength ramps down to 0; the level alone decides at once.
                val modelHeard = if (settings.noiseAuto || settings.noiseStrength > 0) prob else null
                val voiceOk = voice.update(modelHeard)
                if (muted) {
                    detector.reset(); preRoll.clear(); sending = false; selfSpeaking = false
                    continue
                }
                val voiced = detector.update(frame, voiceOk)
                val open = openMic
                val gate = if (open) voiced else talking
                if (gate) {
                    val packet = codec.encode(frame)
                    val link = current
                    if (!sending) {
                        // The model's voice test lags the level by a frame or two, on top of the detector's hold.
                        val reach = if (modelHeard != null) PRE_ROLL_MODEL_FRAMES else PRE_ROLL_FRAMES
                        preRoll.forEachIndexed { i, (ps, p) -> if (i >= preRoll.size - reach) link?.send(ps, p) }
                    }
                    preRoll.clear()
                    link?.send(s, packet)
                } else if (open) {
                    preRoll.addLast(s to codec.encode(frame))
                    while (preRoll.size > PRE_ROLL_MODEL_FRAMES) preRoll.removeFirst()
                } else {
                    preRoll.clear()
                }
                sending = gate
                selfSpeaking = gate && voiced
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A device stopped by a switch may fail its last read: only a live loop's failure counts. One that started
            // and then failed was lost (unplugged); one that never started can't be used.
            if (currentCoroutineContext().isActive) { if (started) deviceLost() else finish(AUDIO_ERROR) }
        } finally {
            selfSpeaking = false
            if (started) runCatching { input.stop() }
        }
    }

    /** The playout loop on [output]; after a device switch it first waits for the old loop ([after]) to end. */
    private suspend fun playout(output: AudioOutput, after: Job?) {
        val silence = ShortArray(OpusCodec.FRAME_SAMPLES)
        val far = clarity?.far
        var started = false
        try {
            awaitPredecessor(after)
            if (ended.get() || !currentCoroutineContext().isActive) return
            output.start()
            started = true
            while (currentCoroutineContext().isActive && !ended.get()) {
                ticker.awaitTick()
                val frames = ArrayList<ShortArray>()
                val now = HashSet<String>()
                val due = synchronized(lock) {
                    speakers.map { (id, sp) ->
                        val wasActive = sp.buffer.active
                        val packet = sp.buffer.pop()
                        // A gap mid-speech is concealed (or rebuilt from the next packet's FEC); a quiet speaker plays nothing.
                        val play = packet != null || wasActive
                        Triple(id, sp, if (play) (packet to if (packet == null) sp.buffer.peek() else null) else null)
                    }
                }
                for ((id, sp, item) in due) {
                    val pcm = item?.let { (packet, next) -> sp.codec.decode(packet, next) }
                    if (pcm != null) frames += pcm
                    sp.speaking = sp.detector.update(pcm ?: silence)
                    if (sp.speaking) now += id
                }
                val mixed = if (deafened) silence else Mixer.mix(frames)
                output.write(mixed)
                far?.push(rmsDbfs(mixed, 0, mixed.size), nowMs())
                if (selfSpeaking && selfId != null) now += selfId
                if (!ended.get() && _speaking.value != now) _speaking.value = now
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (currentCoroutineContext().isActive) { if (started) deviceLost() else finish(AUDIO_ERROR) }
        } finally {
            runCatching { output.stop() }
        }
    }

    /**
     * Waits for the loop this one replaces to end, even if this one is cancelled meanwhile (a second quick switch):
     * the loop after it then waits here too, so each loop waits for the whole chain before it and two loops never
     * run at once (the chain, the codec, the ticker and the devices aren't thread-safe).
     */
    private suspend fun awaitPredecessor(after: Job?) {
        if (after != null) withContext(NonCancellable) { after.join() }
    }

    /**
     * The open-mic voice test: the model's voice probability averaged over the last 3 frames (60 ms) is at least 0.5.
     * A frame without one (the model didn't run) passes, and starts the average afresh. Capture thread only.
     */
    private class VoiceProbability {
        private val last = FloatArray(VOICE_FRAMES)
        private var count = 0
        private var next = 0

        fun update(prob: Float?): Boolean {
            if (prob == null) { count = 0; next = 0; return true }
            last[next] = prob
            next = (next + 1) % VOICE_FRAMES
            if (count < VOICE_FRAMES) count++
            var sum = 0f
            for (i in 0 until count) sum += last[i]
            return sum / count >= VOICE_THRESHOLD
        }
    }

    companion object {
        const val RECONNECT_LIMIT_MS = 30_000L
        private const val MAX_BACKOFF_MS = 2_000L
        /** 100 ms: what the speaking detector needs before it says speech. */
        private const val PRE_ROLL_FRAMES = 5
        /** 160 ms while the noise model runs: its voice probability (averaged over 60 ms) lags the level by 1–2 frames. */
        private const val PRE_ROLL_MODEL_FRAMES = 8
        const val CONNECTION_LOST = "connection_lost"
        const val AUDIO_ERROR = "audio_error"
        private val DEFAULT_CLARITY = VoiceClaritySettings()
        private const val VOICE_FRAMES = 3
        private const val VOICE_THRESHOLD = 0.5f
    }
}
