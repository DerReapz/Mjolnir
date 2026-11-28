package app.mjolnir.android.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import app.mjolnir.client.RelayApi
import app.mjolnir.client.voice.AudioInput
import app.mjolnir.client.voice.AudioOutput
import app.mjolnir.client.voice.VoiceAudioFactory
import app.mjolnir.client.voice.VoiceController
import app.mjolnir.client.voice.clarity.EchoMemory
import app.mjolnir.client.voice.clarity.InMemoryEchoMemory
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private const val SAMPLE_RATE = 48_000
private const val FRAME_SAMPLES = 960
private const val FRAME_BYTES = FRAME_SAMPLES * 2

/** The phone's voice rooms: open mic by default (ruling: phone open mic, PC push to talk). */
fun phoneVoiceController(
    api: RelayApi, scope: CoroutineScope, audio: VoiceAudioFactory, selfId: () -> String?, audioDispatcher: CoroutineDispatcher,
    echoMemory: EchoMemory = InMemoryEchoMemory(),
): VoiceController = VoiceController(api, scope, audio, selfId, openMicByDefault = true, audioDispatcher = audioDispatcher, echoMemory = echoMemory)

/**
 * The threads capture and playout block on, at the system's urgent-audio priority so a busy phone doesn't starve them:
 * two per session (one capturing, one playing), with room for a session handover.
 */
fun newVoiceAudioDispatcher(): CoroutineDispatcher {
    val n = AtomicInteger()
    return Executors.newFixedThreadPool(4, ThreadFactory { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            r.run()
        }, "mjolnir-voice-audio-${n.incrementAndGet()}").apply { isDaemon = true }
    }).asCoroutineDispatcher()
}

/**
 * `AudioManager.mode` is `MODE_IN_COMMUNICATION` while any voice device is open, and goes back to what it was when the
 * last one closes. [apply] (true: set, false: restore) runs under the lock, so a claim and a release never interleave.
 */
internal class CommunicationMode(private val apply: (on: Boolean) -> Unit) {
    private val lock = Any()
    private var open = 0

    /** One open device; release it exactly when the device closes (a second release does nothing). */
    inner class Claim internal constructor() {
        private val released = AtomicBoolean(false)
        fun release() {
            if (!released.compareAndSet(false, true)) return
            synchronized(lock) { if (--open == 0) apply(false) }
        }
    }

    fun claim(): Claim = synchronized(lock) {
        if (open++ == 0) apply(true)
        Claim()
    }
}

/** API 31's `AudioDeviceInfo.TYPE_BLE_HEADSET`, spelled out so it compiles to the same value below it. */
private const val TYPE_BLE_HEADSET = 26

/** Communication devices by preference: a headset of any kind before the loudspeaker. */
private val COMMUNICATION_PREFERENCE = listOf(
    TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_USB_HEADSET,
    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
)

/** What counts as a headset below Android 12 (the loudspeaker goes off while one is connected). */
private val HEADSET_TYPES = setOf(
    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_USB_HEADSET, TYPE_BLE_HEADSET,
)

/** Android 12+: the type of the communication device to use among [available], or null to leave the default route. */
internal fun chooseCommunicationType(available: Collection<Int>): Int? = COMMUNICATION_PREFERENCE.firstOrNull { it in available }

/** The name under which the echo reducer remembers an output route's leak: its type and product name. */
internal fun routeKey(type: Int, name: CharSequence?): String = "$type:${name?.toString()?.trim().orEmpty()}"

/** Below Android 12: whether the loudspeaker should be on with these outputs connected. */
internal fun speakerphoneFor(outputs: Collection<Int>): Boolean = outputs.none { it in HEADSET_TYPES }

/**
 * The microphone and speaker of voice sessions: `AudioRecord` on `VOICE_COMMUNICATION` (the platform's echo canceller and
 * noise suppressor attached when the phone has them) and `AudioTrack` for voice communication, both 48 kHz mono 16-bit.
 * A device that fails to open throws from `start()`, which ends the session with the audio error.
 */
class AndroidAudioFactory(context: Context) : VoiceAudioFactory {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val mode = CommunicationMode(::setCommunication)
    private var previousMode = AudioManager.MODE_NORMAL
    private var previousSpeaker = false
    /** Guards the routing, which runs both from [setCommunication] and from device changes on the main thread. */
    private val routeLock = Any()
    private var routing = false

    /** Headsets plugged in or out (or Bluetooth connecting) during a call move the call there. */
    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = reroute()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = reroute()
    }

    /** The platform's own echo canceller: Mjolnir's echo reduction stays off when the phone has one. */
    override fun hasPlatformEchoCanceller(): Boolean = AcousticEchoCanceler.isAvailable()

    /** The output route a call will use ([route]'s choice), by type and name: a headset and the loudspeaker leak differently. */
    override fun deviceKey(): String {
        val am = audioManager ?: return "default"
        return try {
            val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
            val type = if (Build.VERSION.SDK_INT >= 31) {
                chooseCommunicationType(am.availableCommunicationDevices.map { it.type })
            } else {
                if (speakerphoneFor(outputs.map { it.type })) AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                else outputs.firstOrNull { it.type in HEADSET_TYPES }?.type
            }
            val device = (if (Build.VERSION.SDK_INT >= 31) am.availableCommunicationDevices else outputs).firstOrNull { it.type == type }
            if (device == null) "default" else routeKey(device.type, device.productName)
        } catch (_: RuntimeException) {
            "default"
        }
    }

    override fun input(): AudioInput = AndroidAudioInput(appContext, mode)
    override fun output(): AudioOutput = AndroidAudioOutput(mode)

    /** Under [CommunicationMode]'s lock: on for the first open device, off (everything restored) when the last one closes. */
    @Suppress("DEPRECATION") // isSpeakerphoneOn: the way to route below Android 12
    private fun setCommunication(on: Boolean) {
        val am = audioManager ?: return
        synchronized(routeLock) {
            try {
                if (on) {
                    previousMode = am.mode
                    if (Build.VERSION.SDK_INT < 31) previousSpeaker = am.isSpeakerphoneOn
                    am.mode = AudioManager.MODE_IN_COMMUNICATION
                    routing = true
                    route(am)
                    am.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper()))
                } else {
                    routing = false
                    am.unregisterAudioDeviceCallback(deviceCallback)
                    if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice() else am.isSpeakerphoneOn = previousSpeaker
                    am.mode = previousMode
                }
            } catch (_: RuntimeException) {
                // Routing is best effort; the session still runs on the default route.
            }
        }
    }

    private fun reroute() {
        val am = audioManager ?: return
        synchronized(routeLock) {
            if (!routing) return
            try {
                route(am)
            } catch (_: RuntimeException) {
            }
        }
    }

    /**
     * Under [routeLock]. Android 12+: the best communication device (a headset by preference, else the loudspeaker, never
     * the earpiece). Below: the loudspeaker unless a headset is connected.
     */
    @Suppress("DEPRECATION")
    private fun route(am: AudioManager) {
        if (Build.VERSION.SDK_INT >= 31) {
            val devices = am.availableCommunicationDevices
            val type = chooseCommunicationType(devices.map { it.type })
            val device = devices.firstOrNull { it.type == type }
            if (device == null) am.clearCommunicationDevice()
            else if (am.communicationDevice?.id != device.id) am.setCommunicationDevice(device)
        } else {
            val on = speakerphoneFor(am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type })
            if (am.isSpeakerphoneOn != on) am.isSpeakerphoneOn = on
        }
    }
}

private class AndroidAudioInput(private val context: Context, private val mode: CommunicationMode) : AudioInput {
    private val lock = Any()
    @Volatile private var record: AudioRecord? = null
    @Volatile private var stopped = false
    private var claim: CommunicationMode.Claim? = null
    private val effects = mutableListOf<AudioEffect>()

    override fun start() {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("no microphone permission")
        }
        val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(min > 0) { "no 48 kHz capture" }
        synchronized(lock) {
            if (stopped) return
            claim = mode.claim()
            val r = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(min, FRAME_BYTES * 4),
            )
            record = r
            check(r.state == AudioRecord.STATE_INITIALIZED) { "microphone unavailable" }
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(r.audioSessionId)?.let { it.enabled = true; effects += it }
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(r.audioSessionId)?.let { it.enabled = true; effects += it }
            r.startRecording()
            check(r.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "microphone busy" }
        }
    }

    override fun read(into: ShortArray): Int {
        var got = 0
        while (got < FRAME_SAMPLES) {
            if (stopped) return -1
            val n = synchronized(lock) {
                val r = record ?: return -1
                if (stopped) return -1
                r.read(into, got, FRAME_SAMPLES - got, AudioRecord.READ_BLOCKING)
            }
            if (n <= 0) return -1 // stopped, or the device failed
            got += n
        }
        return got
    }

    /** `AudioRecord.stop()` returns a blocked read at once; the record is freed once that read has let go of it. */
    override fun stop() {
        stopped = true
        record?.let { runCatching { it.stop() } }
        synchronized(lock) {
            effects.forEach { runCatching { it.release() } }
            effects.clear()
            record?.let { runCatching { it.release() } }
            record = null
            claim?.release()
            claim = null
        }
    }
}

private class AndroidAudioOutput(private val mode: CommunicationMode) : AudioOutput {
    private val lock = Any()
    @Volatile private var track: AudioTrack? = null
    @Volatile private var stopped = false
    private var claim: CommunicationMode.Claim? = null

    override fun start() {
        val min = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(min > 0) { "no 48 kHz playback" }
        synchronized(lock) {
            if (stopped) return
            claim = mode.claim()
            val t = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder().setSampleRate(SAMPLE_RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build(),
                )
                .setBufferSizeInBytes(maxOf(min, FRAME_BYTES * 6)) // about 120 ms: room for jitter, little added delay
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track = t
            check(t.state == AudioTrack.STATE_INITIALIZED) { "speaker unavailable" }
            t.play()
        }
    }

    override fun write(pcm: ShortArray) {
        synchronized(lock) {
            val t = track ?: return
            if (stopped) return
            t.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
        }
    }

    /** `pause()` returns a blocked write at once; the track is freed once that write has let go of it. */
    override fun stop() {
        stopped = true
        track?.let { runCatching { it.pause() }; runCatching { it.flush() } }
        synchronized(lock) {
            track?.let { runCatching { it.stop() }; runCatching { it.release() } }
            track = null
            claim?.release()
            claim = null
        }
    }
}
