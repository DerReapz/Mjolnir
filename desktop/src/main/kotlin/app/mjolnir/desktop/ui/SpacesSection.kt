package app.mjolnir.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.mjolnir.desktop.InviteUi
import app.mjolnir.desktop.JoinUi
import app.mjolnir.client.Messages
import app.mjolnir.client.Presence
import app.mjolnir.client.canTakeOver
import app.mjolnir.client.Permissions
import app.mjolnir.client.ServerSettingsTab
import app.mjolnir.client.memberColor
import app.mjolnir.client.memberGroups
import app.mjolnir.client.memberLine
import app.mjolnir.client.presenceDisplay
import app.mjolnir.client.presenceOf
import app.mjolnir.client.serverSettingsTabs
import app.mjolnir.protocol.Permission
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.PairingCode
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.Space
import kotlinx.coroutines.delay

/** What the Spaces section can ask for; the Devices tab wires these to the [app.mjolnir.desktop.SpacesController]. */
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

/** A dialog the Spaces section opens over the Devices tab. */
sealed interface SpaceDialog {
    data object New : SpaceDialog
    data object Join : SpaceDialog
    /** *Join a server*: an invite link or code (a relay with servers). */
    data object JoinServer : SpaceDialog
    /** *Server settings* of [space], opened on [tab] when given. */
    data class Settings(val space: Space, val tab: ServerSettingsTab? = null) : SpaceDialog
    data class Rename(val space: Space) : SpaceDialog
    data class NewChat(val space: Space) : SpaceDialog
    /** The admin's *Reset PIN…* for [member]: the confirmation, with the temporary PIN to give them. */
    data class ResetPin(val space: Space, val member: Peer, val name: String) : SpaceDialog
    /** A destructive or far-reaching action waits for a yes: [title] asks, [confirmLabel] is the button that does it. */
    data class Confirm(val title: String, val confirmLabel: String, val action: () -> Unit) : SpaceDialog
}

private val MAX_SPACE_NAME = Limits.MAX_SPACE_NAME_LENGTH
private val nameStyle = TextStyle(fontFamily = ForgeFonts.inter600, fontSize = 14.sp, color = Forge.text)

/**
 * The *Spaces* section of the Devices tab: *New space…* and *Join a space*, then one card per space. The admin's card
 * has *Invite…*, *Rename space*, *Delete space* and per member *Remove* and *Make admin*; a member's card has
 * *Leave space* and, once the admin has been silent for 30 days, *Take over as admin*. [clock] says what time it is.
 * On an accounts relay ([accounts]) members are people: the admin also has *Reset PIN…* on each other member, members
 * show as "Display name (username)", and a space's notices (an admin's PIN reset) show on its card.
 */
@Composable
fun SpacesSection(
    spaces: List<Space>,
    selfId: String?,
    nicknameOf: (Peer) -> String,
    invite: InviteUi?,
    notice: String?,
    onDialog: (SpaceDialog) -> Unit,
    actions: SpacesActions,
    clock: () -> Long = System::currentTimeMillis,
    presence: Map<String, Presence> = emptyMap(),
    accounts: Boolean = false,
    /** A relay with servers: *Join a server*, *Server settings…*, invite links, and the member list grouped by role with Away. */
    serverFeatures: Boolean = false,
    /** The name of a voice room by id, for `In voice: {room}`. */
    roomName: (String) -> String? = { null },
) {
    val now = rememberMinuteClock(clock)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ForgeSectionLabel("Spaces")
            Spacer(Modifier.weight(1f))
            ForgeSecondaryButton("New space…", onClick = { onDialog(SpaceDialog.New) })
            if (serverFeatures) ForgeSecondaryButton(Messages.JOIN_A_SERVER, onClick = { onDialog(SpaceDialog.JoinServer) })
            else ForgeSecondaryButton("Join a space", onClick = { onDialog(SpaceDialog.Join) })
        }
        notice?.let {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(it, Modifier.weight(1f), style = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 13.sp, color = Forge.error))
                ForgeTextButton("Close", muted = true, onClick = actions.onDismissNotice)
            }
        }
        for (space in spaces) {
            if (serverFeatures) ServerCard(space, selfId, nicknameOf, onDialog, actions, presence, now, accounts, roomName)
            else SpaceCard(space, isAdmin = space.adminId == selfId, selfId, nicknameOf, invite?.takeIf { it.spaceId == space.id }, onDialog, actions, clock, presence, now, accounts)
        }
    }
}

@Composable
private fun SpaceCard(
    space: Space, isAdmin: Boolean, selfId: String?, nicknameOf: (Peer) -> String, invite: InviteUi?,
    onDialog: (SpaceDialog) -> Unit, actions: SpacesActions, clock: () -> Long,
    presence: Map<String, Presence>, now: Long, accounts: Boolean,
) {
    fun confirm(title: String, label: String, action: () -> Unit) = onDialog(SpaceDialog.Confirm(title, label, action))
    Column(Modifier.fillMaxWidth().forgeCard(selected = false).padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(space.name, Modifier.weight(1f), style = nameStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
            ForgeSecondaryButton(Messages.NEW_CHAT_PC, onClick = { onDialog(SpaceDialog.NewChat(space)) })
            if (isAdmin) {
                ForgeSecondaryButton("Invite…", onClick = { actions.onInvite(space) })
                ForgeSecondaryButton("Rename space", onClick = { onDialog(SpaceDialog.Rename(space)) })
                ForgeSecondaryButton("Delete space", onClick = { confirm("Delete ${space.name}?", "Delete space") { actions.onDelete(space) } })
            } else {
                if (canTakeOver(space)) {
                    ForgeSecondaryButton("Take over as admin", onClick = { confirm("Take over ${space.name}?", "Take over as admin") { actions.onTakeOver(space) } })
                }
                ForgeSecondaryButton("Leave space", onClick = { confirm("Leave ${space.name}?", "Leave space") { actions.onLeave(space) } })
            }
        }
        if (invite != null) InvitePanel(invite, onNewCode = { actions.onInvite(space) }, onClose = actions.onDismissInvite, clock)
        if (accounts) for (n in space.notices.filter { it.kind == "pin_reset" }) {
            Text(Messages.pinResetNotice(n.adminName, n.personName), style = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 13.sp, color = Forge.accent))
        }
        for (member in space.members) {
            val admin = member.deviceId == space.adminId
            val self = member.deviceId == selfId
            Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(memberLabel(member, nicknameOf, accounts), style = TextStyle(fontFamily = ForgeFonts.inter500, fontSize = 14.sp, color = Forge.text), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val kind = if (member.kind == DeviceKind.PHONE) "Phone" else "PC"
                    Text(if (admin) "$kind · admin" else kind, style = MaterialTheme.typography.bodySmall.copy(color = Forge.muted))
                    PresenceStatus(presence[member.deviceId] ?: Presence(member.online, member.lastSeenMs), now)
                }
                if (isAdmin && !self && accounts) {
                    ForgeTextButton(Messages.RESET_PIN, onClick = { onDialog(SpaceDialog.ResetPin(space, member, nicknameOf(member))) })
                }
                if (isAdmin && !self) {
                    ForgeTextButton("Make admin", onClick = {
                        confirm("Make ${nicknameOf(member)} admin of ${space.name}?", "Make admin") { actions.onMakeAdmin(space, member) }
                    })
                    ForgeTextButton("Remove", muted = true, onClick = {
                        confirm("Remove ${nicknameOf(member)} from ${space.name}?", "Remove") { actions.onRemove(space, member) }
                    })
                }
            }
        }
    }
}

/**
 * A server's card (a relay with servers): *Server settings…* when the viewer has any of its tabs, *Invite…* with Create
 * invites, the admin's *Rename* and *Delete*, a member's *Leave*; then the member list grouped by role ([memberGroups]),
 * each name in its highest role's colour with `In voice`, `Away · active …` or `Last seen …`, and *Kick* where allowed.
 */
@Composable
private fun ServerCard(
    space: Space, selfId: String?, nicknameOf: (Peer) -> String, onDialog: (SpaceDialog) -> Unit, actions: SpacesActions,
    presence: Map<String, Presence>, now: Long, accounts: Boolean, roomName: (String) -> String?,
) {
    fun confirm(title: String, label: String, action: () -> Unit) = onDialog(SpaceDialog.Confirm(title, label, action))
    val isAdmin = space.adminId == selfId
    Column(Modifier.fillMaxWidth().forgeCard(selected = false).padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(space.name, Modifier.weight(1f), style = nameStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
            ForgeSecondaryButton(Messages.NEW_CHAT_PC, onClick = { onDialog(SpaceDialog.NewChat(space)) })
            if (serverSettingsTabs(space, selfId).isNotEmpty()) ForgeSecondaryButton("${Messages.SERVER_SETTINGS}…", onClick = { onDialog(SpaceDialog.Settings(space)) })
            if (Permissions.can(space, Permission.CREATE_INVITES, selfId)) {
                ForgeSecondaryButton("Invite…", onClick = { onDialog(SpaceDialog.Settings(space, ServerSettingsTab.INVITES)) })
            }
            if (isAdmin) {
                ForgeSecondaryButton("Rename space", onClick = { onDialog(SpaceDialog.Rename(space)) })
                ForgeSecondaryButton("Delete space", onClick = { confirm("Delete ${space.name}?", "Delete space") { actions.onDelete(space) } })
            } else {
                if (canTakeOver(space)) {
                    ForgeSecondaryButton("Take over as admin", onClick = { confirm("Take over ${space.name}?", "Take over as admin") { actions.onTakeOver(space) } })
                }
                ForgeSecondaryButton("Leave space", onClick = { confirm("Leave ${space.name}?", "Leave space") { actions.onLeave(space) } })
            }
        }
        if (accounts) for (n in space.notices.filter { it.kind == "pin_reset" }) {
            Text(Messages.pinResetNotice(n.adminName, n.personName), style = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 13.sp, color = Forge.accent))
        }
        val online = space.members.count { presenceOf(it, presence).online }
        Text(Messages.membersOnline(online), style = TextStyle(fontFamily = ForgeFonts.inter500, fontSize = 13.sp, color = Forge.muted))
        for (group in memberGroups(space, presence, nicknameOf)) {
            Text(group.title, Modifier.padding(top = 6.dp), style = TextStyle(fontFamily = ForgeFonts.inter600, fontSize = 12.sp, color = Forge.muted))
            for (member in group.members) {
                val self = member.deviceId == selfId
                val name = nicknameOf(member)
                Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            memberLabel(member, nicknameOf, accounts), maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = TextStyle(fontFamily = ForgeFonts.inter500, fontSize = 14.sp, color = roleColor(memberColor(space, member.deviceId))),
                        )
                        val p = presenceOf(member, presence)
                        memberLine(p, now, roomName = roomName)?.let { line ->
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                presenceDisplay(p, now)?.let { PresenceDot(it) }
                                Text(line, style = MaterialTheme.typography.bodySmall.copy(color = Forge.muted), maxLines = 1)
                            }
                        }
                    }
                    if (isAdmin && !self && accounts) {
                        ForgeTextButton(Messages.RESET_PIN, onClick = { onDialog(SpaceDialog.ResetPin(space, member, name)) })
                    }
                    if (isAdmin && !self) {
                        ForgeTextButton("Make admin", onClick = { confirm("Make $name admin of ${space.name}?", "Make admin") { actions.onMakeAdmin(space, member) } })
                    }
                    if (Permissions.canKick(space, selfId, member.deviceId)) {
                        ForgeTextButton(Messages.KICK, muted = true, onClick = { confirm(Messages.kickConfirm(name, space.name), Messages.KICK) { actions.onRemove(space, member) } })
                    }
                }
            }
        }
    }
}

/** A member as listed: "Display name (username)" for a person on an accounts relay, else the (nick)name as before. */
internal fun memberLabel(member: Peer, nicknameOf: (Peer) -> String, accounts: Boolean): String {
    val name = nicknameOf(member)
    return if (accounts && member.username != null && member.username != name) "$name (${member.username})" else name
}

/** The admin's invite code with its countdown; once it runs out, *Get a new code*. */
@Composable
private fun InvitePanel(invite: InviteUi, onNewCode: () -> Unit, onClose: () -> Unit, clock: () -> Long) {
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
 * The dialog for [dialog], drawn over its parent. [join] is the live state of the join flow. [settings] draws *Server
 * settings* (its data lives with the caller).
 */
@Composable
fun SpaceDialogHost(
    dialog: SpaceDialog?, join: JoinUi, actions: SpacesActions, onClose: () -> Unit,
    settings: @Composable (SpaceDialog.Settings, () -> Unit) -> Unit = { _, _ -> },
) {
    when (dialog) {
        null -> {}
        SpaceDialog.JoinServer -> JoinServerDialog(join, actions, onClose)
        is SpaceDialog.Settings -> settings(dialog, onClose)
        is SpaceDialog.NewChat -> NameDialog("New chat in ${dialog.space.name}", "", "Create", onClose, placeholder = "Holiday planning") { actions.onCreateChat(dialog.space, it); onClose() }
        SpaceDialog.New -> NameDialog("New space", "", "Create", onClose) { actions.onCreate(it); onClose() }
        is SpaceDialog.Rename -> NameDialog("Rename space", dialog.space.name, "Save", onClose) { actions.onRename(dialog.space, it); onClose() }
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

/** *Join a space*: enter the invite code, then wait for the admin; the outcome replaces the form. */
@Composable
private fun JoinDialog(join: JoinUi, actions: SpacesActions, onClose: () -> Unit) {
    var input by remember { mutableStateOf("") }
    val close = { actions.onDismissJoin(); onClose() }
    ForgeModal(onDismiss = close) {
        Text("Join a space", style = MaterialTheme.typography.titleMedium)
        when (join) {
            is JoinUi.Waiting -> {
                Text("Waiting for ${join.adminName} to accept…")
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { ForgeSecondaryButton("Close", onClick = close) }
            }
            is JoinUi.Joined -> {
                Text("Joined ${join.spaceName}", style = MaterialTheme.typography.titleLarge)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { ForgePrimaryButton("Close", onClick = close) }
            }
            else -> {
                Text("Code from the admin", style = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 13.sp, color = Forge.muted))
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
