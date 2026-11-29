package app.mjolnir.server

import com.google.firebase.messaging.AndroidConfig
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.Message
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import kotlinx.coroutines.withContext

/** A "doorbell": wakes the phone so it fetches its inbox. It never carries content. */
interface PushSender { suspend fun ping(pushToken: String) }

object NoopPushSender : PushSender { override suspend fun ping(pushToken: String) {} }

class FcmPushSender(private val messaging: FirebaseMessaging) : PushSender {
    override suspend fun ping(pushToken: String) {
        val message = Message.builder()
            .setToken(pushToken)
            .putData("type", "inbox")
            .setAndroidConfig(AndroidConfig.builder().setPriority(AndroidConfig.Priority.HIGH).build())
            .build()
        withContext(Dispatchers.IO) { messaging.send(message) }
    }
}

private val log = LoggerFactory.getLogger("app.mjolnir.server.Push")

/** Rings the doorbell of every device of [accountId] (a guest or pre-accounts device id is its own device). */
fun RelayDeps.pingAccount(accountId: String) {
    store.deviceIdsOf(accountId).forEach { pingDevice(it) }
}

/** Rings [deviceId]'s phone doorbell, if it has a push token (a send goes to one device). Never fails the caller. */
fun RelayDeps.pingDevice(deviceId: String) {
    val token = store.device(deviceId)?.takeIf { !it.signedOut }?.pushToken ?: return
    asyncScope.launch {
        try {
            push.ping(token)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("push ping failed: {}", e.toString())
        }
    }
}
