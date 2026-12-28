package app.mjolnir.server

import app.mjolnir.protocol.Limits
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import org.slf4j.LoggerFactory
import java.io.File
import kotlin.system.exitProcess

private const val MIB = 1_048_576L

/**
 * `--reset-pin <username> <pin>`: sets the PIN (which the person must change at next sign-in) and lifts any lockout,
 * without starting the server. Returns the exit code: 0 on success, 1 for an unknown username, a bad PIN or bad usage.
 */
fun resetPinCommand(args: List<String>, store: Store, pins: PinHasher, out: (String) -> Unit): Int {
    if (args.size != 3) { out("usage: --reset-pin <username> <pin>"); return 1 }
    val account = store.accountByUsername(args[1]) ?: run { out("No account named ${args[1]}"); return 1 }
    val pin = args[2]
    if (!validPinFormat(pin)) { out("The PIN must be exactly ${Limits.PIN_LENGTH} digits"); return 1 }
    if (weakPin(pin)) { out("That PIN is too easy to guess"); return 1 }
    store.ownerResetPin(account.id, pins.hash(pin))
    out("PIN reset for ${account.username}")
    return 0
}

fun main(args: Array<String>) {
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    val db = System.getenv("MJOLNIR_DB") ?: "./mjolnir.db"
    val dataDir = File(db).absoluteFile.parentFile
    val store = Store("jdbc:sqlite:$db", deliveryTtlMs = queueTtlMsFrom(System.getenv("MJOLNIR_QUEUE_DAYS")))
    val pepper = try {
        startupPepper(store, dataDir, System::getenv)
    } catch (e: IllegalStateException) {
        LoggerFactory.getLogger("app.mjolnir.server.Main").error(e.message)
        System.err.println(e.message)
        exitProcess(1)
    }
    val pins = PinHasher(pepper)
    if (args.firstOrNull() == "--reset-pin") exitProcess(resetPinCommand(args.toList(), store, pins, ::println))
    val filesDir = System.getenv("MJOLNIR_FILES") ?: "./files"
    val maxStorageMb = System.getenv("MJOLNIR_MAX_STORAGE_MB")?.toLongOrNull() ?: 2048L
    val maxChatFileBytes = System.getenv("MJOLNIR_MAX_CHAT_FILE_MB")?.toLongOrNull()?.coerceAtLeast(1)?.let { it * MIB }
    val maxFileBytes = maxFileBytesFrom(System.getenv("MJOLNIR_MAX_FILE_MB"))
    val files = FileStorage(
        dir = File(filesDir),
        maxFileBytes = maxFileBytes,
        maxTotalBytes = maxStorageMb * MIB,
        maxUploadBytes = maxOf(maxFileBytes, maxChatFileBytes ?: 0L),
    )
    val log = LoggerFactory.getLogger("app.mjolnir.server.Main")
    val push: PushSender = if (!System.getenv("GOOGLE_APPLICATION_CREDENTIALS").isNullOrBlank()) {
        try {
            FirebaseApp.initializeApp()
            FcmPushSender(FirebaseMessaging.getInstance()).also { log.info("FCM enabled") }
        } catch (e: Exception) {
            // A bad or unreadable credentials file must not keep the relay from starting.
            log.warn("FCM disabled (init failed: {})", e.toString())
            NoopPushSender
        }
    } else {
        log.info("FCM disabled (GOOGLE_APPLICATION_CREDENTIALS not set)")
        NoopPushSender
    }
    val defaults = RelayLimits()
    val limits = defaults.copy(
        maxSpacesPerAccount = System.getenv("MJOLNIR_MAX_SPACES")?.toIntOrNull()?.coerceAtLeast(1) ?: defaults.maxSpacesPerAccount,
        maxMembersPerSpace = System.getenv("MJOLNIR_MAX_MEMBERS")?.toIntOrNull()?.coerceAtLeast(2) ?: defaults.maxMembersPerSpace,
        maxChatFileBytes = maxChatFileBytes,
        maxVoicePerRoom = System.getenv("MJOLNIR_MAX_VOICE")?.toIntOrNull()?.coerceIn(1, 16) ?: defaults.maxVoicePerRoom,
        guestMaxBytes = System.getenv("MJOLNIR_GUEST_MAX_MB")?.toLongOrNull()?.coerceAtLeast(1)?.let { it * MIB },
    )
    val deps = RelayDeps(store = store, pins = pins, limits = limits, files = files, push = push, relayUpdates = relayUpdatesFrom(System::getenv))
    embeddedServer(Netty, port = port, host = "0.0.0.0") { relayModule(deps) }.start(wait = true)
}

/** The per-file limit from `MJOLNIR_MAX_FILE_MB`; 100 MB when unset or not a number. */
internal fun maxFileBytesFrom(mb: String?): Long = (mb?.trim()?.toLongOrNull() ?: 100L).coerceIn(0L, Long.MAX_VALUE / MIB) * MIB

/** How long the relay queues a delivery, from `MJOLNIR_QUEUE_DAYS`: 7 days when unset or invalid, null (no end) for 0. */
internal fun queueTtlMsFrom(days: String?): Long? = when (val n = days?.trim()?.toLongOrNull()) {
    null, !in 0L..MAX_QUEUE_DAYS -> Limits.DELIVERY_TTL_MS
    0L -> null
    else -> n * DAY_MS
}

private const val DAY_MS = 86_400_000L
private const val MAX_QUEUE_DAYS = 36_500L
