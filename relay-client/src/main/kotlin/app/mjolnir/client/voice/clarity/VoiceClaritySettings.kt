package app.mjolnir.client.voice.clarity

import kotlinx.serialization.Serializable

/**
 * One device's voice clarity settings, kept in each app's config store and passed live to the session.
 *
 * - [noiseStrength] is 0–100% (0 is off); [echoAmountDb] is 0–30 dB. Out-of-range values are clamped where they are
 *   used (see [clamped]), so a hand-edited config can't break anything.
 * - [microphone] and [speaker] name the devices; null means the system default. The phone ignores them.
 */
@Serializable
data class VoiceClaritySettings(
    val noiseAuto: Boolean = true,
    val noiseStrength: Int = 60,
    val echoAuto: Boolean = true,
    val echoAmountDb: Int = 12,
    val microphone: String? = null,
    val speaker: String? = null,
) {
    /** These settings with the strength in 0..100 and the amount in 0..30. */
    fun clamped(): VoiceClaritySettings {
        val strength = noiseStrength.coerceIn(0, MAX_STRENGTH)
        val amount = echoAmountDb.coerceIn(0, MAX_ECHO_DB)
        return if (strength == noiseStrength && amount == echoAmountDb) this
        else copy(noiseStrength = strength, echoAmountDb = amount)
    }

    companion object {
        const val MAX_STRENGTH = 100
        const val MAX_ECHO_DB = 30
    }
}
