package app.mjolnir.android.receive

import android.content.Context
import app.mjolnir.android.MjolnirApp
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * What the relay's push "doorbell" (a data message with no content) asks for: `{"type":"inbox"}` fetches the inbox;
 * `{"type":"call"}` (a DM call ringing, or with `"group":"true"` a group call that started) briefly opens the call-only
 * ring listener, which hears the call replayed. Only a call push opens a socket (ruling R-S2a).
 */
class PushDoorbell(private val drainInbox: () -> Unit, private val listenForCalls: () -> Unit) {
    fun onPush(data: Map<String, String>) {
        when (data["type"]) {
            "inbox" -> drainInbox()
            "call" -> listenForCalls()
        }
    }
}

/** Receives the relay's doorbells ([PushDoorbell]). */
class MjolnirMessagingService : FirebaseMessagingService() {
    override fun onMessageReceived(message: RemoteMessage) {
        PushDoorbell(
            drainInbox = { enqueueInboxDrain(applicationContext) },
            listenForCalls = { (applicationContext as MjolnirApp).container.ringListener.check() },
        ).onPush(message.data)
    }

    override fun onNewToken(token: String) {
        val app = applicationContext as MjolnirApp
        app.appScope.launch { sendPushToken(app, token) }
    }
}

/** Fetches the FCM token and gives it to the relay. Does nothing when Firebase isn't set up (no google-services.json). */
fun syncPushToken(context: Context) {
    val app = context.applicationContext as MjolnirApp
    if (FirebaseApp.getApps(app).isEmpty()) return
    try {
        FirebaseMessaging.getInstance().token.addOnSuccessListener { token ->
            app.appScope.launch { sendPushToken(app, token) }
        }
    } catch (e: IllegalStateException) {
        // Firebase not usable: the phone still gets items on start and on the periodic drain.
    }
}

private suspend fun sendPushToken(app: MjolnirApp, token: String) {
    try {
        if (app.container.config.read().token == null) return // registered later; that path syncs again
        app.container.api.setPushToken(token)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // RelayException, IOException, or no relay URL yet; the next start tries again.
    }
}
