package app.mjolnir.android.data

import app.mjolnir.android.throwing.Sensitivity
import app.mjolnir.client.SavedSession
import app.mjolnir.client.voice.clarity.VoiceClaritySettings
import kotlinx.serialization.Serializable

@Serializable
enum class LargeFilePolicy { WAIT_FOR_WIFI, USE_MOBILE_DATA }

@Serializable
data class PhoneConfig(
    val relayUrl: String,
    val deviceId: String? = null,
    val token: String? = null,
    val deviceName: String,
    val targetPcId: String? = null,
    /** The space whose card [targetPcId] was chosen under; null for a paired device. */
    val targetSpaceId: String? = null,
    val sensitivity: Sensitivity = Sensitivity.MEDIUM,
    val largeFilePolicy: LargeFilePolicy = LargeFilePolicy.WAIT_FOR_WIFI,
    val largeFileThresholdMb: Int = 25,
    /** Noise removal and echo reduction for voice rooms (the device names are the PC's; the phone leaves them null). */
    val voice: VoiceClaritySettings = VoiceClaritySettings(),
    /** The echo leak learned per output route (see [app.mjolnir.android.voice.routeKey]), in dB. */
    val echoLeaks: Map<String, Float> = emptyMap(),
    /** The account side of the session beside [token] (relay mode, signed-in account, revoked token); see [SavedSession]. */
    val session: SavedSession = SavedSession(),
    /** The server categories collapsed in this phone's chat list, by id. */
    val collapsedCategories: Set<String> = emptySet(),
    /** Settings → Keep recent clips: the chat media cache's cap in bytes (one of [app.mjolnir.client.ChatMediaCache.CAP_CHOICES]). */
    val clipCacheBytes: Long = app.mjolnir.client.ChatMediaCache.DEFAULT_CAP_BYTES,
)
