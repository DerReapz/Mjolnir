package app.mjolnir.android.calls

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import app.mjolnir.android.MainActivity
import app.mjolnir.android.MjolnirApp
import app.mjolnir.android.receive.EXTRA_CHAT
import app.mjolnir.android.receive.EXTRA_SCREEN
import app.mjolnir.android.receive.SCREEN_CHATS
import app.mjolnir.android.ui.ButtonShape
import app.mjolnir.android.ui.Forge
import app.mjolnir.android.ui.MjolnirTheme
import app.mjolnir.client.Messages
import app.mjolnir.client.RelayException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The ringing screen: `{name} is calling` with Accept and Decline, over the lock screen (it turns the screen on). The call
 * notification's full-screen intent opens it, and so does its Accept button (with [ACTION_CALL_ACCEPT]): answering starts
 * the microphone service, which Android allows only from the foreground. It goes once the call stops ringing here.
 */
class IncomingCallActivity : ComponentActivity() {
    private val container get() = (application as MjolnirApp).container

    private var chatId by mutableStateOf<String?>(null)
    private var name by mutableStateOf("")
    private var notice by mutableStateOf<String?>(null)
    private var answering = false
    /** The call was seen ringing in this process: once it stops ringing (answered elsewhere, missed, ended) the screen goes. */
    private var seenRinging = false

    /** Asks for the microphone (set by the screen's composition, as the main activity does); the answer goes to [onMic]. */
    private var requestMic: (() -> Unit)? = null
    /** An Accept that arrived before the screen was composed waits for [requestMic]. */
    private var acceptWaiting by mutableStateOf(false)

    private fun onMic(granted: Boolean) {
        if (granted) answer() else notice = Messages.MIC_PERMISSION
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        handle(intent, fresh = savedInstanceState == null)
        // Started by the notification in a process that never heard the ring: listen for it (and for its end).
        container.ringListener.check()
        setContent {
            MjolnirTheme {
                val mic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission(), ::onMic)
                requestMic = { mic.launch(Manifest.permission.RECORD_AUDIO) }
                LaunchedEffect(acceptWaiting) { if (acceptWaiting) { acceptWaiting = false; accept() } }
                RingingScreen()
            }
        }
        lifecycleScope.launch {
            container.calls.controller.ringing.collect { list ->
                val id = chatId ?: return@collect
                if (list.any { it.chatId == id }) seenRinging = true
                else if (seenRinging && !answering) finish()
            }
        }
        // Never left ringing on screen: the relay ends a ring after 30 s.
        lifecycleScope.launch { delay(app.mjolnir.protocol.Limits.CALL_RING_MS + 5_000L); if (!answering) finish() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent, fresh = true)
    }

    private fun handle(intent: Intent, fresh: Boolean) {
        val id = intent.getStringExtra(EXTRA_CALL_CHAT) ?: run { finish(); return }
        if (id != chatId) seenRinging = false
        chatId = id
        name = intent.getStringExtra(EXTRA_CALL_NAME).orEmpty()
        if (fresh && callAction(intent.action) == CallAction.ACCEPT) accept()
    }

    private fun accept() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            val ask = requestMic
            if (ask == null) acceptWaiting = true else ask()
            return
        }
        answer()
    }

    /** Answers, joins the call (in the VoiceService) and opens its DM in the app; a refusal says why, then the screen goes. */
    private fun answer() {
        val id = chatId ?: return
        if (answering) return
        answering = true
        lifecycleScope.launch {
            try {
                container.calls.accept(id, name)
                startActivity(
                    Intent(this@IncomingCallActivity, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        .putExtra(EXTRA_SCREEN, SCREEN_CHATS).putExtra(EXTRA_CHAT, id),
                )
                finish()
            } catch (e: CancellationException) {
                throw e
            } catch (e: RelayException) {
                notice = Messages.friendError(e)
                delay(2_000)
                finish()
            }
        }
    }

    private fun decline() {
        val id = chatId ?: return finish()
        container.calls.let { calls ->
            (application as MjolnirApp).appScope.launch {
                try { calls.decline(id) } catch (e: CancellationException) { throw e } catch (_: Exception) { }
            }
        }
        finish()
    }

    @androidx.compose.runtime.Composable
    private fun RingingScreen() {
        Column(
            Modifier.fillMaxSize().background(Forge.Background).padding(horizontal = 24.dp, vertical = 48.dp),
            verticalArrangement = Arrangement.SpaceBetween, horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(Messages.isCalling(name), style = MaterialTheme.typography.headlineSmall, color = Forge.Text, textAlign = TextAlign.Center)
                notice?.let { Text(it, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = ::decline, shape = ButtonShape, modifier = Modifier.weight(1f).heightIn(min = 56.dp)) { Text(Messages.DECLINE) }
                Button(onClick = ::accept, shape = ButtonShape, modifier = Modifier.weight(1f).heightIn(min = 56.dp)) {
                    Text(Messages.ACCEPT, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}
