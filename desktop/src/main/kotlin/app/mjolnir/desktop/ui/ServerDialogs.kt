package app.mjolnir.desktop.ui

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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.mjolnir.desktop.InviteUi
import app.mjolnir.desktop.JoinUi
import app.mjolnir.client.Messages
import app.mjolnir.client.ServerSettingsTab
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.PairingCode
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.Space
import kotlinx.coroutines.delay

/** What the server dialogs, the ▾ menu and the member pane can ask for; the window wires these to the [app.mjolnir.desktop.SpacesController]. */
class SpacesActions(
    val onCreate: (String) -> Unit = {},
    val onJoin: (String) -> Unit = {},
    val onInvite: (Space) -> Unit = {},
    val onDismissInvite: () -> Unit = {},
    val onRemove: (Space, Peer) -> Unit = { _, _ -> },
    val onLeave: (Space) -> Unit = {},
    val onRename: (Space, String) -> Unit = { _, _ -> },
    val onDelete: (Space) -> Unit = {},
    val onMakeAdmin: (Space, Peer) -> Unit = { _, _ -> },
    val onTakeOver: (Space) -> Unit = {},
    val onDismissNotice: () -> Unit = {},
    val onDismissJoin: () -> Unit = {},
    val onCreateChat: (Space, String) -> Unit = { _, _ -> },
    /** The admin's *Reset PIN…* for a member: the space, the member (a person) and the temporary PIN chosen. */
    val onResetPin: (Space, Peer, String) -> Unit = { _, _, _ -> },
)

/** A dialog of the server view or the rail's "+". */
sealed interface SpaceDialog {
    /** The rail's "+": create a server, or go on to join one. */
    data object Add : SpaceDialog
    data object New : SpaceDialog
    data object Join : SpaceDialog
    /** *Join a server*: an invite link or code (a relay with servers). */
    data object JoinServer : SpaceDialog
    /** *Server settings* of [space], opened on [tab] when given. */
    data class Settings(val space: Space, val tab: ServerSettingsTab? = null) : SpaceDialog
    data class Rename(val space: Space) : SpaceDialog
    /** Before servers: the admin's invite code for [space], with its countdown. */
    data class InviteCode(val space: Space) : SpaceDialog
    data class NewChat(val space: Space) : SpaceDialog
    /** The admin's *Reset PIN…* for [member]: the confirmation, with the temporary PIN to give them. */
    data class ResetPin(val space: Space, val member: Peer, val name: String) : SpaceDialog
    /** A destructive or far-reaching action waits for a yes: [title] asks, [confirmLabel] is the button that does it. */
    data class Confirm(val title: String, val confirmLabel: String, val action: () -> Unit) : SpaceDialog
}

private val MAX_SPACE_NAME = Limits.MAX_SPACE_NAME_LENGTH

/** A member as listed: "Display name (username)" for a person on an accounts relay, else the (nick)name as before. */
internal fun memberLabel(member: Peer, nicknameOf: (Peer) -> String, accounts: Boolean): String {
    val name = nicknameOf(member)
    return if (accounts && member.username != null && member.username != name) "$name (${member.username})" else name
}

/** The admin's invite code with its countdown; once it runs out, *Get a new code*. */
@Composable
internal fun InvitePanel(invite: InviteUi, onNewCode: () -> Unit, onClose: () -> Unit, clock: () -> Long) {
    var remaining by remember(invite) { mutableLongStateOf(invite.expiresAtMs - clock()) }
    LaunchedEffect(invite) {
        while (true) {
            remaining = invite.expiresAtMs - clock()
            if (remaining <= 0) break
            delay(250)
        }
    }
    Row(
        Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (remaining > 0) {
            ForgeCode(PairingCode.display(invite.code))
            ForgeBodyText("Expires in ${formatRemaining(remaining)}", muted = true, modifier = Modifier.weight(1f))
        } else {
            Spacer(Modifier.weight(1f))
            ForgePrimaryButton("Get a new code", onClick = onNewCode)
        }
        ForgeTextButton("Close", muted = true, onClick = onClose)
    }
}

/**
 * The dialog for [dialog], drawn over its parent. [join] is the live state of the join flow, [invite] the admin's code
 * before servers. [settings] draws *Server settings* (its data lives with the caller). [onOpen] moves to another dialog
 * (the rail's "+" going on to Join a server). [serverFeatures] picks the join flow: a link or code, or the old code.
 */
@Composable
fun SpaceDialogHost(
    dialog: SpaceDialog?, join: JoinUi, actions: SpacesActions, onClose: () -> Unit,
    settings: @Composable (SpaceDialog.Settings, () -> Unit) -> Unit = { _, _ -> },
    invite: InviteUi? = null, serverFeatures: Boolean = true, onOpen: (SpaceDialog) -> Unit = {}, clock: () -> Long = System::currentTimeMillis,
) {
    when (dialog) {
        null -> {}
        SpaceDialog.Add -> AddServerDialog(
            onCreate = { actions.onCreate(it); onClose() },
            onJoin = { actions.onDismissJoin(); onOpen(if (serverFeatures) SpaceDialog.JoinServer else SpaceDialog.Join) },
            onClose = onClose,
        )
        SpaceDialog.JoinServer -> JoinServerDialog(join, actions, onClose)
        is SpaceDialog.Settings -> settings(dialog, onClose)
        is SpaceDialog.NewChat -> NameDialog("New chat in ${dialog.space.name}", "", "Create", onClose, placeholder = "Holiday planning") { actions.onCreateChat(dialog.space, it); onClose() }
        SpaceDialog.New -> NameDialog(Messages.NEW_SERVER, "", "Create", onClose) { actions.onCreate(it); onClose() }
        is SpaceDialog.Rename -> NameDialog(Messages.RENAME_SERVER, dialog.space.name, "Save", onClose) { actions.onRename(dialog.space, it); onClose() }
        is SpaceDialog.InviteCode -> ForgeModal(onDismiss = { actions.onDismissInvite(); onClose() }) {
            Text(Messages.invitePeople(dialog.space.name), style = MaterialTheme.typography.titleMedium)
            val code = invite?.takeIf { it.spaceId == dialog.space.id }
            if (code == null) Text(Messages.CODE_FROM_THE_ADMIN, style = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 13.sp, color = Forge.muted))
            else InvitePanel(code, onNewCode = { actions.onInvite(dialog.space) }, onClose = { actions.onDismissInvite(); onClose() }, clock)
        }
        is SpaceDialog.Confirm -> ForgeModal(onDismiss = onClose) {
            Text(dialog.title, style = MaterialTheme.typography.titleMedium)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
                ForgeSecondaryButton("Cancel", onClick = onClose)
                ForgePrimaryButton(dialog.confirmLabel, onClick = { dialog.action(); onClose() })
            }
        }
        SpaceDialog.Join -> JoinDialog(join, actions, onClose)
        is SpaceDialog.ResetPin -> ResetPinDialog(dialog, actions, onClose)
    }
}

/** The rail's "+": *Create a server* with its name, or *Join a server* with an invite. */
@Composable
private fun AddServerDialog(onCreate: (String) -> Unit, onJoin: () -> Unit, onClose: () -> Unit) {
    var name by remember { mutableStateOf("") }
    val valid = name.isNotBlank()
    ForgeModal(onDismiss = onClose) {
        Text(Messages.CREATE_A_SERVER, style = MaterialTheme.typography.titleMedium)
        Text(Messages.SERVER_NAME, style = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 13.sp, color = Forge.muted))
        ForgeInput(name, { name = it.take(MAX_SPACE_NAME) }, placeholder = "Friends", onEnter = { if (valid) onCreate(name.trim()) })
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            ForgeTextButton(Messages.JOIN_A_SERVER, onClick = onJoin)
            Spacer(Modifier.weight(1f))
            ForgeSecondaryButton(Messages.CANCEL, onClick = onClose)
            ForgePrimaryButton("Create", enabled = valid, onClick = { onCreate(name.trim()) })
        }
    }
}

/** *Reset PIN…*: says what it does, and takes the temporary PIN the admin will give the member (the relay's rules apply). */
@Composable
private fun ResetPinDialog(dialog: SpaceDialog.ResetPin, actions: SpacesActions, onClose: () -> Unit) {
    var pin by remember { mutableStateOf("") }
    val ready = newPinReady(pin, pin)
    ForgeModal(onDismiss = onClose) {
        Text(Messages.resetPinConfirm(dialog.name), style = MaterialTheme.typography.titleMedium)
        PinField(pin, { pin = it }, Messages.NEW_PIN)
        pinHint(pin, null)?.let { AccountHint(it, Forge.error) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
            ForgeSecondaryButton(Messages.CANCEL, onClick = onClose)
            ForgePrimaryButton(Messages.RESET_PIN_CONFIRM, enabled = ready, onClick = { actions.onResetPin(dialog.space, dialog.member, pin); onClose() })
        }
    }
}

@Composable
private fun NameDialog(
    title: String, initial: String, confirmLabel: String, onCancel: () -> Unit, placeholder: String = "Friends", onConfirm: (String) -> Unit,
) {
    var text by remember { mutableStateOf(initial) }
    val valid = text.isNotBlank()
    ForgeModal(onDismiss = onCancel) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        ForgeInput(text, { text = it.take(MAX_SPACE_NAME) }, placeholder = placeholder, onEnter = { if (valid) onConfirm(text.trim()) })
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
            ForgeSecondaryButton("Cancel", onClick = onCancel)
            ForgePrimaryButton(confirmLabel, enabled = valid, onClick = { onConfirm(text.trim()) })
        }
    }
}

/** *Join a server*: paste an invite link or code; it joins at once (no approval), and the outcome replaces the form. */
@Composable
private fun JoinServerDialog(join: JoinUi, actions: SpacesActions, onClose: () -> Unit) {
    var input by remember { mutableStateOf("") }
    val close = { actions.onDismissJoin(); onClose() }
    ForgeModal(onDismiss = close) {
        Text(Messages.JOIN_A_SERVER, style = MaterialTheme.typography.titleMedium)
        if (join is JoinUi.Joined) {
            Text(Messages.joinedServer(join.spaceName), style = MaterialTheme.typography.titleLarge)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { ForgePrimaryButton("Close", onClick = close) }
            return@ForgeModal
        }
        Text(Messages.INVITE_LINK_OR_CODE, style = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 13.sp, color = Forge.muted))
        ForgeInput(input, { input = it }, placeholder = "https://…/i/ABCD2345", onEnter = { if (input.isNotBlank()) actions.onJoin(input) })
        (join as? JoinUi.Failed)?.let { Text(it.message, style = TextStyle(fontSize = 13.sp, color = Forge.error)) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
            ForgeSecondaryButton("Cancel", onClick = close)
            ForgePrimaryButton("Join", enabled = input.isNotBlank(), onClick = { actions.onJoin(input) })
        }
    }
}

/** *Join a server* before servers (protocol 2, device mode): enter the admin's code, then wait for them; the outcome replaces the form. */
@Composable
private fun JoinDialog(join: JoinUi, actions: SpacesActions, onClose: () -> Unit) {
    var input by remember { mutableStateOf("") }
    val close = { actions.onDismissJoin(); onClose() }
    ForgeModal(onDismiss = close) {
        Text(Messages.JOIN_A_SERVER, style = MaterialTheme.typography.titleMedium)
        when (join) {
            is JoinUi.Waiting -> {
                Text(Messages.waitingForAdmin(join.adminName))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { ForgeSecondaryButton("Close", onClick = close) }
            }
            is JoinUi.Joined -> {
                Text("Joined ${join.spaceName}", style = MaterialTheme.typography.titleLarge)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { ForgePrimaryButton("Close", onClick = close) }
            }
            else -> {
                Text(Messages.CODE_FROM_THE_ADMIN, style = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 13.sp, color = Forge.muted))
                ForgeInput(input, { input = it }, Modifier.width(260.dp), placeholder = "ABC-234", onEnter = { if (input.isNotBlank()) actions.onJoin(input) })
                (join as? JoinUi.Failed)?.let { Text(it.message, style = TextStyle(fontSize = 13.sp, color = Forge.error)) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
                    ForgeSecondaryButton("Cancel", onClick = close)
                    ForgePrimaryButton("Join", enabled = input.isNotBlank(), onClick = { actions.onJoin(input) })
                }
            }
        }
    }
}
