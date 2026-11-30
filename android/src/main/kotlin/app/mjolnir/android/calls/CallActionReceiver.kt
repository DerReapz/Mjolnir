package app.mjolnir.android.calls

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.mjolnir.android.MjolnirApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** A call notification's *Decline*: tells the relay (the ringing ends everywhere) without opening the app. */
class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (callAction(intent.action) != CallAction.DECLINE) return
        val chatId = intent.getStringExtra(EXTRA_CALL_CHAT) ?: return
        val app = context.applicationContext as MjolnirApp
        val pending = goAsync()
        app.appScope.launch {
            try {
                app.container.calls.decline(chatId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Already over, or no network: the relay ends the ringing by itself after 30 s.
            } finally {
                pending.finish()
            }
        }
    }
}
