package app.mjolnir.android.ui

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.mjolnir.client.AccountRules
import app.mjolnir.client.Messages
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.PairingCode
import kotlinx.coroutines.delay

/**
 * The server dialogs the Servers tab opens over itself (the old Spaces screen's): confirmations of destructive actions,
 * *Reset PIN…*, the admin's invite code (device mode or a relay below protocol 3) and the join request it brings in.
 */
@Composable
internal fun ServerDialogsHost(vm: SpacesViewModel, state: SpacesUi) {
    state.confirm?.let { confirm ->
        AlertDialog(
            onDismissRequest = vm::dismissConfirm,
            title = { Text(confirm.title) },
            confirmButton = { TextButton(onClick = vm::confirm, modifier = Modifier.heightIn(min = 48.dp)) { Text(confirm.confirmLabel) } },
            dismissButton = { TextButton(onClick = vm::dismissConfirm, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.CANCEL) } },
        )
    }
    state.resetPin?.let { ask -> ResetPinDialog(ask, onReset = vm::confirmResetPin, onCancel = vm::dismissResetPin) }
    state.invite?.let { invite ->
        val name = state.spaces.firstOrNull { it.id == invite.spaceId }?.name.orEmpty()
        InviteCodeDialog(name, invite, onNewCode = { vm.invite(invite.spaceId) }, onClose = vm::dismissInvite)
    }
    state.request?.let { request ->
        AlertDialog(
            onDismissRequest = {}, // answer with a button, so a stray tap can't dismiss it
            title = { Text("${request.from.name} wants to join ${request.spaceName}") },
            confirmButton = { TextButton(onClick = { vm.answerRequest(true) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Accept") } },
            dismissButton = { TextButton(onClick = { vm.answerRequest(false) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Reject") } },
        )
    }
}

/** *Reset PIN…*: the confirmation, then the temporary PIN the member signs in with (and must change at once). */
@Composable
private fun ResetPinDialog(ask: ResetPinAsk, onReset: (String) -> Unit, onCancel: () -> Unit) {
    var pin by rememberSaveable { mutableStateOf("") }
    val ready = AccountRules.isValidPin(pin) && !AccountRules.isWeakPin(pin)
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(ask.title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PinField(pin, { pin = it }, Messages.NEW_PIN)
                pinHint(pin, null)?.let { AccountHint(it) }
            }
        },
        confirmButton = { TextButton(onClick = { onReset(pin) }, enabled = ready, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.RESET_PIN_CONFIRM) } },
        dismissButton = { TextButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.CANCEL) } },
    )
}

/**
 * The admin's invite code with its countdown; once it runs out, *Get a new code*. It listens for the join request while
 * it shows; a rotation keeps it, leaving the screen closes it.
 */
@Composable
private fun InviteCodeDialog(server: String, invite: InviteUi, onNewCode: () -> Unit, onClose: () -> Unit) {
    val activity = LocalActivity.current
    DisposableEffect(Unit) { onDispose { if (activity?.isChangingConfigurations != true) onClose() } }
    var remaining by remember(invite) { mutableLongStateOf(invite.expiresAtMs - System.currentTimeMillis()) }
    LaunchedEffect(invite) {
        while (true) {
            remaining = invite.expiresAtMs - System.currentTimeMillis()
            if (remaining <= 0) break
            delay(250)
        }
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("${Messages.INVITE_PEOPLE} · $server") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (remaining > 0) {
                    Text(PairingCode.display(invite.code), color = Forge.Accent, fontSize = 40.sp, fontFamily = SpaceGrotesk, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
                    Text(Messages.expiresIn(formatRemaining(remaining)), color = Forge.Muted)
                } else Text(Messages.CODE_EXPIRED)
            }
        },
        confirmButton = {
            if (remaining <= 0) TextButton(onClick = onNewCode, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.GET_A_NEW_CODE) }
        },
        dismissButton = { TextButton(onClick = onClose, modifier = Modifier.heightIn(min = 48.dp)) { Text("Close") } },
    )
}

/** A server's name: *Create a server* and *Rename server*. */
@Composable
internal fun ServerNameDialog(title: String, initial: String, confirmLabel: String, onCancel: () -> Unit, onConfirm: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf(initial) }
    val valid = text.isNotBlank()
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                shape = FieldShape, colors = forgeFieldColors(), value = text,
                onValueChange = { text = it.take(Limits.MAX_SPACE_NAME_LENGTH) },
                label = { Text(Messages.SERVER_NAME) }, placeholder = { Text("Friends") }, singleLine = true,
            )
        },
        confirmButton = { TextButton(onClick = { onConfirm(text.trim()) }, enabled = valid, modifier = Modifier.heightIn(min = 48.dp)) { Text(confirmLabel) } },
        dismissButton = { TextButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.CANCEL) } },
    )
}

/**
 * *Join a server*: on a relay with servers an invite link or code joins at once; before (device mode, protocol 2) the
 * admin's code, then waiting for the admin. The outcome replaces the form.
 */
@Composable
internal fun JoinServerDialog(join: JoinUi, servers: Boolean, onJoin: (String) -> Unit, onClose: () -> Unit) {
    var input by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (join is JoinUi.Joined) Messages.joinedServer(join.spaceName) else Messages.JOIN_A_SERVER) },
        text = {
            when (join) {
                is JoinUi.Waiting -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator(Modifier.size(24.dp))
                    Text(Messages.waitingForAdmin(join.adminName))
                }
                is JoinUi.Joined -> Text(Messages.JOINED_SEND_HINT)
                else -> OutlinedTextField(
                    shape = FieldShape, colors = forgeFieldColors(), value = input, onValueChange = { input = it },
                    label = { Text(if (servers) Messages.INVITE_LINK_OR_CODE else Messages.CODE_FROM_THE_ADMIN) },
                    placeholder = { Text(if (servers) "ABCD2345" else "ABC-234") },
                    isError = join is JoinUi.Failed, supportingText = (join as? JoinUi.Failed)?.let { { Text(it.message) } },
                    singleLine = true,
                )
            }
        },
        confirmButton = {
            when (join) {
                is JoinUi.Waiting -> {}
                is JoinUi.Joined -> TextButton(onClick = onClose, modifier = Modifier.heightIn(min = 48.dp)) { Text("Close") }
                else -> TextButton(onClick = { onJoin(input) }, enabled = input.isNotBlank(), modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.JOIN) }
            }
        },
        dismissButton = { if (join !is JoinUi.Joined) TextButton(onClick = onClose, modifier = Modifier.heightIn(min = 48.dp)) { Text(if (join is JoinUi.Waiting) "Close" else Messages.CANCEL) } },
    )
}

/** The rail's "+": *Create a server* or *Join a server*. */
@Composable
internal fun AddServerDialog(onCreate: () -> Unit, onJoin: () -> Unit, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(Messages.ADD_OR_JOIN_A_SERVER) },
        text = {
            Column {
                TextButton(onClick = onCreate, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.CREATE_A_SERVER) }
                TextButton(onClick = onJoin, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.JOIN_A_SERVER) }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onClose, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.CANCEL) } },
    )
}
