package app.mjolnir.client.voice

import app.mjolnir.client.Messages
import app.mjolnir.client.RelayApi
import app.mjolnir.client.RelayErrorKind
import app.mjolnir.client.RelayException
import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.Space
import app.mjolnir.protocol.VoiceRoom
import app.mjolnir.client.voice.clarity.ClarityChain
import app.mjolnir.client.voice.clarity.EchoMemory
import app.mjolnir.client.voice.clarity.EchoReducer
import app.mjolnir.client.voice.clarity.FarEndReference
import app.mjolnir.client.voice.clarity.InMemoryEchoMemory
import app.mjolnir.client.voice.clarity.NoiseRemover
import app.mjolnir.client.voice.clarity.VoiceClaritySettings
import app.mjolnir.client.voice.denoise.RnnWeights
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** The room this device is in and how its session stands. */
data class ActiveVoice(
    val roomId: String,
    val roomName: String,
    val state: VoiceState,
    /** Member ids speaking now (people on an accounts relay, devices before), this device's own [selfId] included. */
    val speaking: Set<String>,
    val muted: Boolean,
    val talking: Boolean,
    val openMic: Boolean,
    /** Member ids in the room that are muted, this device's own [selfId] included while it is. */
    val mutedIds: Set<String> = emptySet(),
    /** This device hears nothing (and its mic is muted) until undeafened. */
    val deafened: Boolean = false,
    /**
     * Member ids in the room as the relay's roster last said (this device's own included), for a room that is in no
     * server's list too (a DM or group call); empty until the roster arrives.
     */
    val participants: List<String> = emptyList(),
) {
    /** Whether [deviceId] (a member id) shows 🔇: me ([selfId]) as set here, anyone else as the relay last said. */
    fun showsMuted(deviceId: String, selfId: String?): Boolean = if (deviceId == selfId) muted else deviceId in mutedIds
}

/** One reading of a session's flows, for [ActiveVoice]. */
private data class Roster(val state: VoiceState, val speaking: Set<String>, val mutedIds: Set<String>, val participants: List<String>)

/**
 * Voice rooms for the apps: the room list of every space, kept current from relay events, and the one [VoiceSession]
 * this device has open. [audio] opens the devices for each session; [selfId] is who "me" is in rosters
 * ([app.mjolnir.client.AccountController.selfId]: the account id when signed in, the device id in device mode).
 * Open mic starts as [openMicByDefault] (the phone) or push to talk (the PC), and [setOpenMic] carries over between rooms.
 */
class VoiceController(
    /** The relay client now in use (the PC's changes with the relay address). */
    private val apiProvider: () -> RelayApi,
    private val scope: CoroutineScope,
    private val audio: VoiceAudioFactory,
    private val selfId: () -> String? = { null },
    openMicByDefault: Boolean = false,
    /** Where each session's capture and playout loops run (they block on the audio devices). */
    private val audioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Paces each session's playout; one ticker per session. */
    private val newTicker: () -> VoiceTicker = { RealtimeTicker() },
    /**
     * Where each speaker's learned echo leak is kept (the apps' config store). Its `remember` may be slow: the
     * controller only ever calls it off the audio thread (see [OffThreadEchoMemory]).
     */
    echoMemory: EchoMemory = InMemoryEchoMemory(),
    /** Makes each session's noise remover; tests give it a slow clock. */
    private val newNoiseRemover: () -> NoiseRemover = { NoiseRemover() },
    /** Where [echoMemory]'s writes run. */
    echoMemoryDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Loads the noise model (87 KB) on [audioDispatcher] when the controller is made, so the first join doesn't on the UI thread. */
    warmUp: () -> Unit = { RnnWeights.bundled() },
) {
    constructor(
        api: RelayApi,
        scope: CoroutineScope,
        audio: VoiceAudioFactory,
        selfId: () -> String? = { null },
        openMicByDefault: Boolean = false,
        audioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        newTicker: () -> VoiceTicker = { RealtimeTicker() },
        echoMemory: EchoMemory = InMemoryEchoMemory(),
        newNoiseRemover: () -> NoiseRemover = { NoiseRemover() },
        echoMemoryDispatcher: CoroutineDispatcher = Dispatchers.IO,
        warmUp: () -> Unit = { RnnWeights.bundled() },
    ) : this({ api }, scope, audio, selfId, openMicByDefault, audioDispatcher, newTicker, echoMemory, newNoiseRemover, echoMemoryDispatcher, warmUp)

    private val api: RelayApi get() = apiProvider()

    private val _rooms = MutableStateFlow<Map<String, List<VoiceRoom>>>(emptyMap())
    /** Each space's voice rooms by space id, in the relay's order. */
    val rooms: StateFlow<Map<String, List<VoiceRoom>>> = _rooms.asStateFlow()

    /** [spaceId]'s rooms by category id, each in order ([app.mjolnir.client.roomsByCategory]): what a server lists under each category. */
    fun roomsByCategory(spaceId: String): Map<String?, List<VoiceRoom>> = app.mjolnir.client.roomsByCategory(_rooms.value[spaceId].orEmpty())

    private val _supported = MutableStateFlow(false)
    /**
     * True once a room list came back from the relay; false before that (it may be an old relay) and on a relay without
     * voice rooms: the apps show nothing for voice then.
     */
    val supported: StateFlow<Boolean> = _supported.asStateFlow()

    private val _active = MutableStateFlow<ActiveVoice?>(null)
    val active: StateFlow<ActiveVoice?> = _active.asStateFlow()

    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 8)
    /**
     * One line when a session ended without the user leaving (connection lost, room full, kicked, ...), and
     * [Messages.NOISE_REMOVAL_PAUSED] once in a call whose device couldn't keep up with noise removal.
     */
    val notices: SharedFlow<String> = _notices.asSharedFlow()

    private val _clarityStatus = MutableStateFlow<ClarityStatus?>(null)
    /** What the clarity chain of the call is doing, updated every 100 ms; null when not in voice. */
    val clarityStatus: StateFlow<ClarityStatus?> = _clarityStatus.asStateFlow()

    @Volatile private var claritySettings = VoiceClaritySettings()
    /** Read by the capture thread every frame: one volatile read, no allocation. */
    private val claritySettingsProvider: () -> VoiceClaritySettings = { claritySettings }
    private val leakMemory = OffThreadEchoMemory(echoMemory, scope, echoMemoryDispatcher)

    private val lock = Any()
    private var session: VoiceSession? = null
    private var watcher: Job? = null
    private var statusJob: Job? = null
    @Volatile private var openMic = openMicByDefault
    @Volatile private var lastSpaces: List<Space> = emptyList()

    // Devices lost mid-call (see [deviceLost]); under [lock], for the session now open.
    private var reopenPending = false
    private var reopens = 0
    private var lastReopenMs = Long.MIN_VALUE / 2

    init {
        scope.launch(audioDispatcher) { runCatching { warmUp() } }
    }

    /** Fetches the rooms of [spaces]; a space whose fetch fails keeps the rooms it had. */
    suspend fun refresh(spaces: List<Space>) {
        lastSpaces = spaces
        val result = LinkedHashMap<String, List<VoiceRoom>>()
        // A list, or a voice relay's own not-found, proves the relay has voice rooms.
        var answered = false
        for (space in spaces) {
            try {
                result[space.id] = api.voiceRooms(space.id)
                answered = true
            } catch (e: RelayException) {
                when (e.kind) {
                    RelayErrorKind.RELAY_OUTDATED -> {
                        _supported.value = false
                        _rooms.value = emptyMap()
                        return
                    }
                    RelayErrorKind.NOT_FOUND -> answered = true // no longer a member
                    else -> _rooms.value[space.id]?.let { result[space.id] = it }
                }
            }
        }
        if (answered) _supported.value = true
        _rooms.value = result
    }

    fun onEvent(e: RelayEvent) {
        when (e) {
            is RelayEvent.VoiceRoomChanged -> upsert(e.room)
            is RelayEvent.VoiceRoomDeleted -> remove(e.roomId)
            is RelayEvent.Connected -> scope.launch {
                try {
                    refresh(lastSpaces)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
            else -> {}
        }
    }

    suspend fun createRoom(spaceId: String, name: String): VoiceRoom = api.createVoiceRoom(spaceId, name).also(::upsert)

    suspend fun renameRoom(id: String, name: String): VoiceRoom = api.renameVoiceRoom(id, name).also(::upsert)

    suspend fun deleteRoom(id: String) {
        api.deleteVoiceRoom(id)
        remove(id)
    }

    /** Joins [room], leaving the room this device is in; joining the room it is already in does nothing. */
    fun join(room: VoiceRoom): Unit = synchronized(lock) {
        val current = session
        if (current != null && _active.value?.roomId == room.id && current.state.value !is VoiceState.Ended) return
        stop()
        val far = FarEndReference()
        val chain = ClarityChain(far, EchoReducer(leakMemory, far), newNoiseRemover(), echoEnabled = !audio.hasPlatformEchoCanceller())
        // The session starts the chain for the call (echo.onCallStart(speakerKey), noise.onCallStart()) on its capture
        // thread before the first frame, since onCallStart isn't thread-safe.
        val s = VoiceSession(
            { onRoster, onFrame -> api.openVoice(room.id, onRoster, onFrame) }, audio.input(), audio.output(), scope, selfId(),
            ticker = newTicker(), audioDispatcher = audioDispatcher,
            clarity = chain, claritySettings = claritySettingsProvider, speakerKey = audio.deviceKey(),
            onDeviceLost = ::deviceLost,
        )
        s.openMic = openMic
        session = s
        reopenPending = false
        reopens = 0
        lastReopenMs = Long.MIN_VALUE / 2
        _active.value = ActiveVoice(room.id, room.name, s.state.value, emptySet(), muted = false, talking = false, openMic = openMic)
        watcher = scope.launch {
            combine(s.state, s.speaking, s.mutedIds, s.participants) { state, speaking, mutedIds, participants ->
                Roster(state, speaking, mutedIds, participants)
            }.collect { (state, speaking, mutedIds, participants) ->
                if (state is VoiceState.Ended) ended(s, state.reason)
                else synchronized(lock) {
                    if (session === s) _active.update { it?.copy(state = state, speaking = speaking, mutedIds = mutedIds, participants = participants) }
                }
            }
        }
        _clarityStatus.value = chain.status()
        statusJob = scope.launch {
            var noticed = false
            while (true) {
                delay(STATUS_MS)
                val status = chain.status()
                synchronized(lock) { if (session === s) _clarityStatus.value = status else return@launch }
                if (status.noisePaused && !noticed) {
                    noticed = true
                    _notices.tryEmit(Messages.NOISE_REMOVAL_PAUSED)
                }
            }
        }
    }

    /** Uses [settings] from now on, in the call too (from its next frame). Stored settings are the app's to keep. */
    fun setClarity(settings: VoiceClaritySettings) {
        claritySettings = settings.clamped()
    }

    /**
     * Reopens the microphone and speaker from [audio] for the call (a device chosen in settings mid-call): only the
     * audio devices restart; the room link stays. Returns true when switched. When [audio] can't open one of them,
     * whatever was opened is stopped again and the call carries on, on its old devices: false. Nothing happens when
     * not in voice (false).
     */
    fun switchDevices(): Boolean = synchronized(lock) {
        val s = session ?: return false
        if (s.state.value is VoiceState.Ended) return false
        val input = try {
            audio.input()
        } catch (e: Exception) {
            return false
        }
        val output = try {
            audio.output()
        } catch (e: Exception) {
            runCatching { input.stop() } // never left open: a hot mic
            return false
        }
        s.switchDevices(input, output, audio.deviceKey())
        true
    }

    /**
     * A device of [s] was lost mid-call (unplugged): its devices are opened again, as for a switch, so the apps' open
     * falls back to the default device and says so (the PC's `{device} isn't available` notice; the phone routes
     * itself). The first reopen is at once and each next one waits until a second after the last; a device lost again
     * and again (more than [MAX_REOPENS] reopens [REOPENS_FORGOTTEN_MS] apart or closer) ends the call as an audio
     * error, as does a reopen that can't open a device at all. Called on the audio thread.
     */
    private fun deviceLost(s: VoiceSession) = synchronized(lock) {
        if (session !== s || reopenPending) return@synchronized
        val now = System.nanoTime() / 1_000_000
        if (now - lastReopenMs > REOPENS_FORGOTTEN_MS) reopens = 0
        if (reopens >= MAX_REOPENS) {
            s.endWithAudioError()
            return@synchronized
        }
        reopens++
        reopenPending = true
        val wait = (lastReopenMs + REOPEN_GAP_MS - now).coerceIn(0, REOPEN_GAP_MS)
        scope.launch(audioDispatcher) {
            delay(wait)
            synchronized(lock) {
                if (session !== s) return@launch
                reopenPending = false
                lastReopenMs = System.nanoTime() / 1_000_000
                if (!switchDevices()) s.endWithAudioError()
            }
        }
    }

    private fun ClarityChain.status() = ClarityStatus(
        noiseStrength = noise.effectiveStrength,
        noisePaused = noise.paused,
        echoAmountDb = if (echoEnabled) echo.effectiveAmountDb else null,
        inputLevelDb = inputLevelDb,
        outputLevelDb = outputLevelDb,
    )

    fun leave() = synchronized(lock) { stop() }

    /**
     * Leaves like [leave], then waits up to [timeoutMs] for the leave to reach the relay; true when it did (or there was
     * nothing to leave). An app that quits calls this before closing its relay client, which would cut the link first.
     */
    suspend fun leaveAndWait(timeoutMs: Long): Boolean {
        val s = synchronized(lock) { session.also { stop() } } ?: return true
        return s.awaitLinkClosed(timeoutMs)
    }

    fun setMuted(muted: Boolean) = synchronized(lock) {
        val s = session
        s?.setMuted(muted)
        // Unmuting while deafened undeafens too: a person who speaks wants to hear the answer.
        if (!muted) s?.deafened = false
        _active.update { it?.copy(muted = muted, mutedIds = s?.mutedIds?.value ?: it.mutedIds, deafened = it.deafened && muted) }
    }

    /** Whether the mic was muted before deafening, so undeafening puts it back as it was. */
    private var mutedBeforeDeafen = false

    /** Deafens (hears nothing, mic muted) or undeafens (mic back as it was) the room this device is in; nothing outside one. */
    fun setDeafened(deafened: Boolean) = synchronized(lock) {
        val s = session ?: return@synchronized
        val current = _active.value ?: return@synchronized
        if (current.deafened == deafened) return@synchronized
        if (deafened) mutedBeforeDeafen = current.muted
        val muted = if (deafened) true else mutedBeforeDeafen
        s.deafened = deafened
        s.setMuted(muted)
        _active.update { it?.copy(muted = muted, mutedIds = s.mutedIds.value, deafened = deafened) }
    }

    fun setTalking(talking: Boolean) = synchronized(lock) {
        session?.setTalking(talking)
        _active.update { it?.copy(talking = talking) }
    }

    fun setOpenMic(openMic: Boolean) = synchronized(lock) {
        this.openMic = openMic
        session?.openMic = openMic
        _active.update { it?.copy(openMic = openMic) }
    }

    /** Leaves the current session, if any. Under [lock]. */
    private fun stop() {
        session?.leave()
        watcher?.cancel()
        statusJob?.cancel()
        session = null
        watcher = null
        statusJob = null
        _active.value = null
        _clarityStatus.value = null
    }

    private fun ended(s: VoiceSession, reason: String?) {
        val notice = synchronized(lock) {
            if (session !== s) return
            val left = _active.value
            session = null
            _active.value = null
            watcher?.cancel()
            watcher = null
            statusJob?.cancel()
            statusJob = null
            _clarityStatus.value = null
            left?.let {
                // The room as last listed: its count and the relay's limit (unknown: Messages falls back to 8, never 0/0).
                val room = roomById(it.roomId)
                Messages.voiceEnded(reason, it.roomName, room?.participants?.size ?: 0, room?.maxParticipants ?: 0)
            }
        }
        notice?.let { _notices.tryEmit(it) }
    }

    private fun roomById(id: String): VoiceRoom? = _rooms.value.values.firstNotNullOfOrNull { list -> list.find { it.id == id } }

    private fun upsert(room: VoiceRoom) {
        _rooms.update { map ->
            val list = map[room.spaceId].orEmpty()
            val index = list.indexOfFirst { it.id == room.id }
            map + (room.spaceId to if (index >= 0) list.toMutableList().also { it[index] = room } else list + room)
        }
        _active.update { if (it?.roomId == room.id) it.copy(roomName = room.name) else it }
    }

    private fun remove(roomId: String) {
        _rooms.update { map -> map.mapValues { (_, list) -> list.filter { it.id != roomId } } }
    }

    private companion object {
        const val STATUS_MS = 100L
        /** A lost device is reopened at most once per second... */
        const val REOPEN_GAP_MS = 1_000L
        /** ...and at most this many times in a row before the call ends... */
        const val MAX_REOPENS = 3
        /** ...where reopens further apart than this are not in a row (the device worked meanwhile). */
        const val REOPENS_FORGOTTEN_MS = 10_000L
    }
}

/** The clarity chain of the call, for the settings and the voice panel. */
data class ClarityStatus(
    /** The noise removal strength in force, 0–100% (what Auto chose, while Auto is on). */
    val noiseStrength: Int,
    /** Noise removal stopped for the rest of the call: the device couldn't keep up. */
    val noisePaused: Boolean,
    /** The echo cut in force while others talk, 0–30 dB; null when the platform cancels echo instead. */
    val echoAmountDb: Int?,
    /** The last frame's microphone level, dBFS (−100 for silence). */
    val inputLevelDb: Float,
    /** The last frame's level after cleaning: what the others hear, dBFS. */
    val outputLevelDb: Float,
)

/**
 * An [EchoMemory] safe for the real-time capture thread, over a [store] that may be slow (an app's config file).
 * [remember] updates an in-memory map at once and hands the write to [store] on [dispatcher] in [scope], so the
 * capture thread never waits on it; writes reach [store] in order, the latest per speaker winning. [leakDb] answers
 * from the map, and asks [store] only the first time for each speaker (once per call, before the first frame).
 * So an app only supplies a plain [EchoMemory] over its store.
 */
class OffThreadEchoMemory(
    private val store: EchoMemory,
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : EchoMemory {
    private val known = ConcurrentHashMap<String, Float>()
    private val pending = ConcurrentHashMap<String, Float>()
    private val flushing = AtomicBoolean(false)
    private val writeLock = Any()

    override fun leakDb(speakerKey: String): Float? =
        known[speakerKey] ?: runCatching { store.leakDb(speakerKey) }.getOrNull()?.also { known.putIfAbsent(speakerKey, it) }

    override fun remember(speakerKey: String, leakDb: Float) {
        known[speakerKey] = leakDb
        pending[speakerKey] = leakDb
        if (flushing.compareAndSet(false, true)) scope.launch(dispatcher) { flush() }
    }

    private fun flush() {
        synchronized(writeLock) {
            flushing.set(false) // a remember from now on schedules another flush, which waits for this one
            for (key in pending.keys) {
                val leak = pending.remove(key) ?: continue
                runCatching { store.remember(key, leak) }
            }
        }
    }
}
