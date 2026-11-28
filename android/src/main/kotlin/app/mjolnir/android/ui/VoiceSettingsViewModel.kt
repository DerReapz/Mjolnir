package app.mjolnir.android.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mjolnir.android.voice.VoiceSettingsStore
import app.mjolnir.client.Messages
import app.mjolnir.client.voice.ClarityStatus
import app.mjolnir.client.voice.VoiceAudioFactory
import app.mjolnir.client.voice.clarity.MicCheck
import app.mjolnir.client.voice.clarity.VoiceClaritySettings
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** What the Voice section of Settings shows. */
data class VoiceSettingsUi(
    val settings: VoiceClaritySettings = VoiceClaritySettings(),
    /** False when the phone cancels echo itself (`AcousticEchoCanceler`): there is nothing for Mjolnir's echo reduction to do. */
    val showEcho: Boolean = true,
    /** "Auto · 60%" (what Auto chose in a call), "Auto", or "60%". */
    val noiseLabel: String = Messages.AUTO,
    val echoLabel: String = Messages.AUTO,
    /** `Paused for this call` in place of the strength slider, when the device couldn't keep up with noise removal. */
    val noisePausedText: String? = null,
    /** (your microphone, what others hear) in dBFS while the microphone check runs; null otherwise. */
    val micLevels: Pair<Float, Float>? = null,
    /** The check opens the microphone, which a call is using. */
    val canTestMicrophone: Boolean = true,
)

/**
 * The Voice section of Settings: noise removal and echo reduction (Auto or a slider each), and the microphone check.
 * The settings live in [settings] (in memory first, saved soon after, and applied to the call at once); there are no
 * device pickers, as Android routes audio itself. Echo reduction is offered only when [audio] reports no platform
 * echo canceller.
 *
 * The check is refused in a call ([inCall]) and ends when one starts. Without the microphone permission it asks
 * for it ([permissionRequests]) and starts on [onMicPermission].
 */
class VoiceSettingsViewModel(
    private val settings: VoiceSettingsStore,
    clarityStatus: StateFlow<ClarityStatus?>,
    inCall: Flow<Boolean>,
    audio: VoiceAudioFactory,
    private val micCheck: MicCheck,
    private val hasMicPermission: () -> Boolean,
) : ViewModel() {
    private val showEcho = !audio.hasPlatformEchoCanceller()
    @Volatile private var calling = false

    private val _permissionRequests = Channel<Unit>(Channel.CONFLATED)
    /** Emits when the microphone check needs the RECORD_AUDIO permission; the screen asks for it. */
    val permissionRequests: Flow<Unit> = _permissionRequests.receiveAsFlow()

    val ui: StateFlow<VoiceSettingsUi> = combine(settings.settings, clarityStatus, inCall, micCheck.levels) { s, status, call, levels ->
        VoiceSettingsUi(
            settings = s,
            showEcho = showEcho,
            noiseLabel = if (s.noiseAuto) status?.let { Messages.autoPercent(it.noiseStrength) } ?: Messages.AUTO else "${s.noiseStrength}%",
            echoLabel = if (s.echoAuto) status?.echoAmountDb?.let { Messages.autoDb(it) } ?: Messages.AUTO else "${s.echoAmountDb} dB",
            noisePausedText = if (status?.noisePaused == true) Messages.PAUSED_FOR_THIS_CALL else null,
            micLevels = levels,
            canTestMicrophone = !call,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, VoiceSettingsUi(settings.settings.value, showEcho))

    init {
        viewModelScope.launch {
            inCall.collect { call ->
                calling = call
                if (call) micCheck.stop() // the call has the microphone now
            }
        }
    }

    fun setNoiseAuto(on: Boolean) = settings.update { it.copy(noiseAuto = on) }

    /** Moving the slider turns Auto off. */
    fun setNoiseStrength(percent: Int) = settings.update { it.copy(noiseAuto = false, noiseStrength = percent) }

    fun setEchoAuto(on: Boolean) = settings.update { it.copy(echoAuto = on) }

    fun setEchoAmount(db: Int) = settings.update { it.copy(echoAuto = false, echoAmountDb = db) }

    fun testMicrophone() {
        if (calling) return
        if (!hasMicPermission()) {
            _permissionRequests.trySend(Unit)
            return
        }
        micCheck.start()
    }

    fun onMicPermission(granted: Boolean) {
        if (granted && !calling) micCheck.start()
    }

    fun stopMicrophoneCheck() = micCheck.stop()

    override fun onCleared() {
        micCheck.stop()
        settings.flush()
    }
}
