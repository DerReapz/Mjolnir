package app.mjolnir.android.calls

import android.app.Notification
import app.mjolnir.android.notificationId
import app.mjolnir.client.Messages
import app.mjolnir.client.voice.CallController
import app.mjolnir.client.voice.IncomingCall
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.Peer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/** Incoming calls: high importance, the ringtone (see `createCallChannel`). */
const val CHANNEL_CALLS = "calls"

const val ACTION_CALL_ACCEPT = "app.mjolnir.call.ACCEPT"
const val ACTION_CALL_DECLINE = "app.mjolnir.call.DECLINE"
const val EXTRA_CALL_CHAT = "callChat"
const val EXTRA_CALL_NAME = "callName"

/** What a call notification's button does. */
enum class CallAction { ACCEPT, DECLINE }

/** The action of a notification button's intent, or null for anything else (the full-screen intent has none). */
fun callAction(action: String?): CallAction? = when (action) {
    ACTION_CALL_ACCEPT -> CallAction.ACCEPT
    ACTION_CALL_DECLINE -> CallAction.DECLINE
    else -> null
}

/** How long the notification may stay with no word from the relay: its ring time plus the controller's grace. */
private const val CALL_NOTIFICATION_TIMEOUT_MS = Limits.CALL_RING_MS + 5_000L

/**
 * The incoming-call notification: `{name} is calling` in [CHANNEL_CALLS], category CALL, with Accept and Decline. With
 * [fullScreen] it carries a full-screen intent (the ringing screen, over the lock screen); without it, it is a heads-up.
 */
data class IncomingCallSpec(
    val chatId: String,
    val id: Int,
    val channel: String,
    val category: String,
    val title: String,
    val fullScreen: Boolean,
    /** Label to intent action, in order. */
    val actions: List<Pair<String, String>>,
    val callerId: String,
    val callerName: String,
    val timeoutMs: Long,
)

/** The notification id of [chatId]'s ringing. */
fun callNotificationId(chatId: String): Int = notificationId("call:$chatId")

fun incomingCallSpec(call: IncomingCall, name: String, fullScreen: Boolean): IncomingCallSpec = IncomingCallSpec(
    chatId = call.chatId, id = callNotificationId(call.chatId), channel = CHANNEL_CALLS, category = Notification.CATEGORY_CALL,
    title = Messages.isCalling(name), fullScreen = fullScreen,
    actions = listOf(Messages.ACCEPT to ACTION_CALL_ACCEPT, Messages.DECLINE to ACTION_CALL_DECLINE),
    callerId = call.from.deviceId, callerName = name, timeoutMs = CALL_NOTIFICATION_TIMEOUT_MS,
)

/**
 * Whether the ringing may take the whole screen: always below Android 14 ([sdk] < 34); from 14 only while the app holds
 * the full-screen-intent permission ([canUseFullScreenIntent]), else the call shows as a heads-up notification.
 */
fun fullScreenAllowed(sdk: Int, canUseFullScreenIntent: () -> Boolean): Boolean = sdk < 34 || canUseFullScreenIntent()

/** Shows and takes down call notifications (the system's notification manager in the app). */
interface CallAlerts {
    fun show(spec: IncomingCallSpec)
    fun cancel(chatId: String)
}

/**
 * The phone's side of calls: each new ring of [controller] becomes a notification, and it goes as soon as the call stops
 * ringing here (answered here or on another device, declined, missed, ended, or the ring ran out). Accepting joins the
 * call's room through the controller (the app's voice engine, in the VoiceService).
 */
class PhoneCalls(
    val controller: CallController,
    scope: CoroutineScope,
    private val alerts: CallAlerts,
    /** Whether a ring may use a full-screen intent now ([fullScreenAllowed]). */
    private val fullScreen: () -> Boolean,
    private val nameOf: (Peer) -> String = { it.name },
) {
    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            controller.rings.collect { call -> alerts.show(incomingCallSpec(call, nameOf(call.from), fullScreen())) }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var shown = emptySet<String>()
            controller.ringing.collect { list ->
                val now = list.mapTo(HashSet()) { it.chatId }
                (shown - now).forEach(alerts::cancel)
                shown = now
            }
        }
    }

    /**
     * *Accept* (the notification's button, its ringing screen, or the in-app card): the notification goes, the relay is
     * told (the other devices stop ringing) and the call's room is joined. A ring this process never saw (it was started
     * by the notification) is answered all the same, named [fallbackName]. Throws the relay's refusal.
     */
    suspend fun accept(chatId: String, fallbackName: String = "") {
        alerts.cancel(chatId)
        val call = controller.ringing.value.firstOrNull { it.chatId == chatId }
            ?: IncomingCall(chatId, "", Peer("", fallbackName, DeviceKind.PHONE))
        controller.accept(call, nameOf(call.from).ifBlank { fallbackName })
    }

    /** *Decline*: the notification goes and the relay ends the ringing everywhere. Throws the relay's refusal. */
    suspend fun decline(chatId: String) {
        alerts.cancel(chatId)
        val call = controller.ringing.value.firstOrNull { it.chatId == chatId }
            ?: IncomingCall(chatId, "", Peer("", "", DeviceKind.PHONE))
        controller.decline(call)
    }

    /** Signed out or another relay: nothing rings any more. */
    fun clear() {
        controller.ringing.value.forEach { alerts.cancel(it.chatId) }
        controller.clear()
    }
}
