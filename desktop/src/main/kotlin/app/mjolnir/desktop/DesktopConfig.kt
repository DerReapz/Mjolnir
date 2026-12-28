package app.mjolnir.desktop

import app.mjolnir.client.SavedSession
import app.mjolnir.client.voice.clarity.VoiceClaritySettings
import java.io.File
import java.util.Properties
import kotlinx.serialization.Serializable

@Serializable
data class DesktopConfig(
    val relayUrl: String,
    val deviceId: String? = null,
    val token: String? = null,
    val deviceName: String,
    /** The last device sent to (PC or phone); the persisted key keeps its old name. */
    val lastPhoneId: String? = null,
    /** The space of the card last sent to; null when that was the device's paired card. */
    val lastSpaceId: String? = null,
    val launchAtLogin: Boolean = false,
    val saveDir: String? = null,
    val sendToMenu: Boolean = true,
    val openLinksOnArrival: Boolean = true,
    /** Mjolnir in the Windows Share panel (see ShareMenu.kt). Off by default: turning it on needs an administrator once. */
    val shareMenu: Boolean = false,
    val keepInTray: Boolean = true,
    /** Noise removal, echo reduction and the chosen microphone and speaker. */
    val voice: VoiceClaritySettings = VoiceClaritySettings(),
    /** How much each speaker (by device name, or "default") leaks into the microphone, in dB, as the echo reducer learned it. */
    val echoLeaks: Map<String, Float> = emptyMap(),
    /** The relay's mode, the signed-in account and a revoked token kept for the next sign-in ([app.mjolnir.client.AccountController]). */
    val session: SavedSession = SavedSession(),
    /** The server categories collapsed in the Chats tab's list, by category id (remembered on this PC only). */
    val collapsedCategories: Set<String> = emptySet(),
    /** Settings → Keep recent clips: the chat media cache's cap in bytes (one of [app.mjolnir.client.ChatMediaCache.CAP_CHOICES]). */
    val clipCacheBytes: Long = app.mjolnir.client.ChatMediaCache.DEFAULT_CAP_BYTES,
)

/** The save folder: the configured one, else `%USERPROFILE%\Downloads\Mjolnir`; created on demand. */
fun DesktopConfig.saveDirFile(): File = saveDirFile(defaultHome())

/** As [saveDirFile], with an explicit home folder; a blank [DesktopConfig.saveDir] means the default. */
internal fun DesktopConfig.saveDirFile(home: String): File = saveDirPath(home).also { it.mkdirs() }

/** The save folder without touching the disk (safe to call from composition). */
fun DesktopConfig.saveDirPath(home: String = defaultHome()): File =
    saveDir?.takeIf { it.isNotBlank() }?.let(::File) ?: File(File(home, "Downloads"), "Mjolnir")

private fun defaultHome(): String = System.getenv("USERPROFILE") ?: System.getProperty("user.home")

/** This build's release version, `1.0.N`, from the generated `app-version.properties` resource. */
fun appVersion(): String {
    val props = Properties()
    DesktopConfig::class.java.getResourceAsStream("/app-version.properties")?.use { props.load(it) }
    return props.getProperty("version", "1.0.0").trim()
}

fun defaultDesktopConfig(): DesktopConfig {
    val props = Properties()
    DesktopConfig::class.java.getResourceAsStream("/mjolnir.properties")?.use { props.load(it) }
    return DesktopConfig(
        relayUrl = props.getProperty("relayUrl", "").trim(),
        deviceName = System.getenv("COMPUTERNAME") ?: "My PC",
    )
}

/** `%APPDATA%\Mjolnir`, falling back to `~/.mjolnir`. Holds config.json, seen.json and .lock. */
fun appDataDir(): File {
    val appData = System.getenv("APPDATA")
    return if (appData != null) File(appData, "Mjolnir") else File(System.getProperty("user.home"), ".mjolnir")
}
