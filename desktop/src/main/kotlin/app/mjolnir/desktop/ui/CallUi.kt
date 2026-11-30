package app.mjolnir.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogWindow
import androidx.compose.ui.window.rememberDialogState
import app.mjolnir.client.Messages
import app.mjolnir.client.voice.IncomingCall
import app.mjolnir.client.voice.OutgoingCall
import app.mjolnir.desktop.AppController

/** The ringing card: `{name} is calling` with *Accept* and *Decline*. */
@Composable
fun RingingCard(call: IncomingCall, name: String, onAccept: () -> Unit, onDecline: () -> Unit) {
    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        Text(Messages.isCalling(name), style = MaterialTheme.typography.titleMedium)
        Row {
            Spacer(Modifier.weight(1f))
            ForgeSecondaryButton(Messages.DECLINE, onClick = onDecline)
            Spacer(Modifier.width(12.dp))
            ForgePrimaryButton(Messages.ACCEPT, onClick = onAccept)
        }
    }
}

/**
 * A ringing call's own small window, over everything (the main window may be closed to the tray): the [RingingCard].
 * It goes when the call is answered (here or on another device), declined or ended; closing it declines.
 */
@Composable
fun RingingWindow(c: AppController, call: IncomingCall, name: String, icon: Painter) {
    // Answers run in the controller's scope: this window leaves the composition as soon as the ringing stops.
    DialogWindow(
        onCloseRequest = { c.declineCall(call) },
        state = rememberDialogState(size = DpSize(360.dp, 170.dp)),
        title = "Mjolnir",
        icon = icon,
        alwaysOnTop = true,
    ) {
        MjolnirTheme { RingingCard(call, name, onAccept = { c.acceptCall(call) }, onDecline = { c.declineCall(call) }) }
    }
}

/** The caller's strip while the other person's devices ring: `Calling {name}…` with *Hang up*. */
@Composable
fun OutgoingCallStrip(call: OutgoingCall, onHangUp: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(Forge.surface)
            .drawBehind { drawLine(Forge.border, Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx()) }
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(Messages.calling(call.name), style = TextStyle(fontFamily = ForgeFonts.inter600, fontSize = 13.sp, color = Forge.text), modifier = Modifier.weight(1f))
        ForgeTextButton(Messages.HANG_UP, onClick = onHangUp)
    }
}
