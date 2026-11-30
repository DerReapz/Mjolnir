package app.mjolnir.android.calls

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import app.mjolnir.android.MainActivity
import app.mjolnir.android.postNotification
import app.mjolnir.android.receive.EXTRA_CHAT
import app.mjolnir.android.receive.EXTRA_SCREEN
import app.mjolnir.android.receive.SCREEN_CHATS

/** Incoming calls ring: high importance (heads-up), the phone's ringtone, on the lock screen. */
fun createCallChannel(context: Context) {
    val channel = NotificationChannel(CHANNEL_CALLS, "Calls", NotificationManager.IMPORTANCE_HIGH).apply {
        setSound(
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build(),
        )
        enableVibration(true)
        lockscreenVisibility = Notification.VISIBILITY_PUBLIC
    }
    context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
}

/** Whether this app may show a ringing call full screen now ([fullScreenAllowed]). */
fun canRingFullScreen(context: Context): Boolean =
    if (Build.VERSION.SDK_INT >= 34) fullScreenAllowed(Build.VERSION.SDK_INT) { context.getSystemService(NotificationManager::class.java).canUseFullScreenIntent() }
    else true

/** The ringing screen for [spec]'s call; [action] set means a notification button (Accept), none the full-screen intent. */
private fun ringingScreenIntent(context: Context, spec: IncomingCallSpec, action: String?): Intent =
    Intent(context, IncomingCallActivity::class.java)
        .setIdentifier("${spec.chatId}/${action.orEmpty()}") // one PendingIntent per call and button
        .setAction(action)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION)
        .putExtra(EXTRA_CALL_CHAT, spec.chatId)
        .putExtra(EXTRA_CALL_NAME, spec.callerName)

/** The notification manager's side of [CallAlerts]: posts the ringing notification of [IncomingCallSpec], cancels it by chat. */
class AndroidCallAlerts(private val context: Context) : CallAlerts {
    override fun show(spec: IncomingCallSpec) {
        val piFlags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val ringing = PendingIntent.getActivity(context, spec.id, ringingScreenIntent(context, spec, null), piFlags)
        val builder = Notification.Builder(context, spec.channel)
            .setSmallIcon(android.R.drawable.sym_call_incoming)
            .setContentTitle(spec.title)
            .setCategory(spec.category)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setTimeoutAfter(spec.timeoutMs)
            .setContentIntent(ringing)
        // The full-screen intent wakes the phone into the ringing screen (also over the lock screen); without the
        // permission (Android 14+) the call is a heads-up notification with the same buttons.
        if (spec.fullScreen) builder.setFullScreenIntent(ringing, true)
        for ((label, action) in spec.actions) {
            val pending = when (callAction(action)) {
                // Accept opens the ringing screen, which answers: the microphone service may only start from the foreground.
                CallAction.ACCEPT -> PendingIntent.getActivity(context, spec.id + 1, ringingScreenIntent(context, spec, action), piFlags)
                else -> PendingIntent.getBroadcast(
                    context, spec.id + 2,
                    Intent(context, CallActionReceiver::class.java).setAction(action).setIdentifier(spec.chatId).putExtra(EXTRA_CALL_CHAT, spec.chatId),
                    piFlags,
                )
            }
            builder.addAction(Notification.Action.Builder(null as android.graphics.drawable.Icon?, label, pending).build())
        }
        val notification = builder.build().apply { flags = flags or Notification.FLAG_INSISTENT } // the ringtone repeats
        postNotification(context, spec.id, notification)
    }

    override fun cancel(chatId: String) {
        context.getSystemService(NotificationManager::class.java).cancel(callNotificationId(chatId))
    }

    /** A group call's plain notification: tapping it opens the group DM; *Join* opens it and joins the call. */
    override fun showGroupCall(spec: GroupCallSpec) {
        val piFlags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        fun open(action: String?) = Intent(context, MainActivity::class.java)
            .setIdentifier("${spec.chatId}/${action.orEmpty()}") // one PendingIntent per group and button
            .setAction(action)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_SCREEN, SCREEN_CHATS)
            .putExtra(EXTRA_CHAT, spec.chatId)
            .putExtra(EXTRA_CALL_NAME, spec.groupName)
        val builder = Notification.Builder(context, spec.channel)
            .setSmallIcon(android.R.drawable.sym_call_incoming)
            .setContentTitle(spec.title)
            .setContentIntent(PendingIntent.getActivity(context, spec.id, open(null), piFlags))
            .setAutoCancel(true)
        for ((label, action) in spec.actions) {
            builder.addAction(Notification.Action.Builder(null as android.graphics.drawable.Icon?, label, PendingIntent.getActivity(context, spec.id + 1, open(action), piFlags)).build())
        }
        postNotification(context, spec.id, builder.build())
    }

    override fun cancelGroupCall(chatId: String) {
        context.getSystemService(NotificationManager::class.java).cancel(groupCallNotificationId(chatId))
    }
}
