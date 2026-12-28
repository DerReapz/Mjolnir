package app.mjolnir.android.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import app.mjolnir.client.Messages

/**
 * *Update relay* on the phone (the relay's admin only): [button] draws the control and is given what a tap does, which is
 * to ask first; only **Update** calls [onUpdate].
 */
@Composable
internal fun ConfirmedRelayUpdate(onUpdate: () -> Unit, button: @Composable (ask: () -> Unit) -> Unit) {
    var asking by rememberSaveable { mutableStateOf(false) }
    button { asking = true }
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text(Messages.UPDATE_RELAY_TITLE) },
            text = { Text(Messages.UPDATE_RELAY_WARNING) },
            confirmButton = { TextButton(onClick = { asking = false; onUpdate() }) { Text(Messages.UPDATE) } },
            dismissButton = { TextButton(onClick = { asking = false }) { Text(Messages.CANCEL) } },
        )
    }
}
