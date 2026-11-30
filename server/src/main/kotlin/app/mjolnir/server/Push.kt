package app.mjolnir.server

import com.google.firebase.messaging.AndroidConfig
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.Message
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import kotlinx.coroutines.withContext

/**
 * What a push "doorbell" says (never any content): [INBOX] (`{"type":"inbox"}`: fetch the inbox), or a call for this
 * person (`{"type":"call"}`): [CALL] a DM call ringing, [GROUP_CALL] (`"group":"true"`) a group DM's call that started
 * (a notification, no ringing). Only a call push makes the phone listen for call events in the background.
 */
enum class PushKind(val type: String, val group: Boolean) {
    INBOX("inbox", false),
    CALL("call", false),
    GROUP_CALL("call", true),
}

/** A "doorbell": wakes the phone so it fetches its inbox, or listens for a call ([PushKind]). It never carries content. */
interface PushSender { suspend fun ping(pushToken: String, kind: PushKind = PushKind.INBOX) }

object NoopPushSender : PushSender { override suspend fun ping(pushToken: String, kind: PushKind) {} }

class FcmPushSender(private val messaging: FirebaseMessaging) : PushSender {
    override suspend fun ping(pushToken: String, kind: PushKind) {
        val message = Message.builder()
            .setToken(pushToken)
            .putData("type", kind.type)
            .apply { if (kind.group) putData("group", "true") }
            .setAndroidConfig(AndroidConfig.builder().setPriority(AndroidConfig.Priority.HIGH).build())
            .build()
        withContext(Dispatchers.IO) { messaging.send(message) }
    }
}

private val log = LoggerFactory.getLogger("app.mjolnir.server.Push")

/** Rings the doorbell of every device of [accountId] (a guest or pre-accounts device id is its own device). */
fun RelayDeps.pingAccount(accountId: String, kind: PushKind = PushKind.INBOX) {
    store.deviceIdsOf(accountId).forEach { pingDevice(it, kind) }
}

/** Rings [deviceId]'s phone doorbell, if it has a push token (a send goes to one device). Never fails the caller. */
fun RelayDeps.pingDevice(deviceId: String, kind: PushKind = PushKind.INBOX) {
    val token = store.device(deviceId)?.takeIf { !it.signedOut }?.pushToken ?: return
    asyncScope.launch {
        try {
            push.ping(token, kind)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("push ping failed: {}", e.toString())
        }
    }
}
