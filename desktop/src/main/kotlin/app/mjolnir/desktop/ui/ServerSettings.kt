package app.mjolnir.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role as SemanticsRole
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.mjolnir.client.AccessUpdate
import app.mjolnir.client.lockEditorSave
import app.mjolnir.client.BUILT_IN_ADMIN
import app.mjolnir.client.BUILT_IN_EVERYONE
import app.mjolnir.client.Messages
import app.mjolnir.client.Permissions
import app.mjolnir.client.ServerSettingsTab
import app.mjolnir.client.canDeleteChannel
import app.mjolnir.client.canDeleteVoiceChannel
import app.mjolnir.client.categoryTree
import app.mjolnir.client.lockedNote
import app.mjolnir.client.serverSettingsTabs
import app.mjolnir.protocol.Access
import app.mjolnir.protocol.Category
import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.CreateRoleRequest
import app.mjolnir.protocol.Invite
import app.mjolnir.protocol.InviteCode
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.Permission
import app.mjolnir.protocol.ROLE_COLORS
import app.mjolnir.protocol.Role
import app.mjolnir.protocol.Space
import app.mjolnir.protocol.UpdateRoleRequest
import app.mjolnir.protocol.VoiceRoom

/** What Server settings shows for [space], as [selfId] sees it. */
class ServerSettingsUi(
    val space: Space,
    val selfId: String?,
    /** The space's chats (the viewer's list). */
    val chats: List<ChatSummary>,
    val rooms: List<VoiceRoom>,
    /** The active invite links the viewer may see. */
    val invites: List<Invite>,
    /** The link just made, to copy. */
    val createdLink: String?,
    val nowMs: Long,
    val nicknameOf: (Peer) -> String,
    /** A refused action's copy ([Messages.serverError]), shown at the top of the dialog where the person acted. */
    val notice: String? = null,
    /** The whole link of an invite code, to show and copy. */
    val linkOf: (String) -> String = { it },
)

class ServerSettingsActions(
    val onCreateCategory: (String) -> Unit = {},
    val onRenameCategory: (Category, String) -> Unit = { _, _ -> },
    val onMoveCategory: (Category, Int) -> Unit = { _, _ -> },
    val onLockCategory: (Category, AccessUpdate) -> Unit = { _, _ -> },
    val onDeleteCategory: (Category) -> Unit = {},
    val onMoveChat: (ChatSummary, String) -> Unit = { _, _ -> },
    val onLockChat: (ChatSummary, AccessUpdate) -> Unit = { _, _ -> },
    val onMoveRoom: (VoiceRoom, String) -> Unit = { _, _ -> },
    val onLockRoom: (VoiceRoom, AccessUpdate) -> Unit = { _, _ -> },
    /** Deletes a text channel / a voice channel (people in it are disconnected by the relay, `room_deleted`). */
    val onDeleteChat: (ChatSummary) -> Unit = {},
    val onDeleteRoom: (VoiceRoom) -> Unit = {},
    /** The channel menu's Edit channel: a new name for a text / voice channel. */
    val onRenameChat: (ChatSummary, String) -> Unit = { _, _ -> },
    val onRenameRoom: (VoiceRoom, String) -> Unit = { _, _ -> },
    val onCreateRole: (CreateRoleRequest) -> Unit = {},
    val onUpdateRole: (Role, UpdateRoleRequest) -> Unit = { _, _ -> },
    val onDeleteRole: (Role) -> Unit = {},
    val onMoveRole: (Role, Int) -> Unit = { _, _ -> },
    val onSetMemberRoles: (Peer, List<String>) -> Unit = { _, _ -> },
    val onKick: (Peer) -> Unit = {},
    val onLoadInvites: () -> Unit = {},
    val onCreateInvite: (expiresInMinutes: Int?, maxUses: Int?) -> Unit = { _, _ -> },
    val onRevokeInvite: (Invite) -> Unit = {},
    val onCopy: (String) -> Unit = {},
    val onDismissNotice: () -> Unit = {},
)

/** The theme colour of a role colour token ([ROLE_COLORS]). */
internal fun roleColor(token: String?): Color = when (token) {
    "amber" -> Color(0xFFF59E0B)
    "red" -> Color(0xFFEF4444)
    "orange" -> Color(0xFFF97316)
    "yellow" -> Color(0xFFEAB308)
    "green" -> Color(0xFF22C55E)
    "teal" -> Color(0xFF14B8A6)
    "blue" -> Color(0xFF3B82F6)
    "indigo" -> Color(0xFF6366F1)
    "purple" -> Color(0xFFA855F7)
    "pink" -> Color(0xFFEC4899)
    else -> Forge.text
}

private fun small(size: Int = 13, color: Color = Forge.text, family: androidx.compose.ui.text.font.FontFamily = ForgeFonts.inter400) =
    TextStyle(fontFamily = family, fontSize = size.sp, color = color)

/** A screen of the dialog other than its tabs: a form or a choice that replaces them until done. */
private sealed interface Sub {
    data class Rename(val category: Category) : Sub
    /** Who may see [title]'s item: [current] is its own lock; [save] gets the change. */
    data class Lock(val title: String, val current: Access?, val save: (AccessUpdate) -> Unit) : Sub
    data class MoveTo(val title: String, val current: String?, val move: (String) -> Unit) : Sub
    /** A new role (null) or [role] being edited. */
    data class EditRole(val role: Role?) : Sub
    data class Confirm(val title: String, val label: String, val action: () -> Unit) : Sub
}

/**
 * *Server settings*: the tabs [selfId] may use ([serverSettingsTabs]): Categories (create, rename, reorder, lock, delete,
 * and move or lock each channel and voice room), Roles (create, edit, reorder, delete), Invites (make a link, list and
 * revoke) and Members (assign roles, kick). [initialTab] opens on that tab when the viewer has it.
 */
@Composable
fun ServerSettingsDialog(ui: ServerSettingsUi, actions: ServerSettingsActions, initialTab: ServerSettingsTab? = null, onClose: () -> Unit) {
    val tabs = serverSettingsTabs(ui.space, ui.selfId)
    var picked by remember { mutableStateOf(initialTab) }
    val tab = picked?.takeIf { it in tabs } ?: tabs.firstOrNull()
    var sub by remember { mutableStateOf<Sub?>(null) }
    ForgeModal(onDismiss = onClose, maxWidth = 640.dp, scrollable = true) {
        Text("${Messages.SERVER_SETTINGS} · ${ui.space.name}", style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        // A refusal shows here, over whatever the person was doing, not behind the dialog (as on the phone).
        ui.notice?.let {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(it, Modifier.weight(1f), style = small(13, Forge.error))
                ForgeTextButton(Messages.DISMISS, muted = true, onClick = actions.onDismissNotice)
            }
        }
        val open = sub
        if (open != null) {
            SubScreen(open, ui, actions, done = { sub = null })
            return@ForgeModal
        }
        Row(Modifier.fillMaxWidth().border(1.dp, Forge.border, Forge.buttonShape), horizontalArrangement = Arrangement.spacedBy(0.dp)) {
            for (t in tabs) {
                val on = t == tab
                Text(
                    t.label, style = small(13, if (on) Forge.onAccent else Forge.text, if (on) ForgeFonts.inter600 else ForgeFonts.inter400),
                    modifier = Modifier.weight(1f).background(if (on) Forge.accent else Color.Transparent)
                        .clickable(role = SemanticsRole.Tab) { picked = t }.padding(vertical = 8.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
        }
        Column(Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            when (tab) {
                ServerSettingsTab.CATEGORIES -> CategoriesTab(ui, actions) { sub = it }
                ServerSettingsTab.ROLES -> RolesTab(ui, actions) { sub = it }
                ServerSettingsTab.INVITES -> InvitesTab(ui, actions)
                ServerSettingsTab.MEMBERS -> MembersTab(ui, actions) { sub = it }
                null -> {}
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { ForgeSecondaryButton("Close", onClick = onClose) }
    }
}

@Composable
private fun CategoriesTab(ui: ServerSettingsUi, actions: ServerSettingsActions, open: (Sub) -> Unit) {
    val categories = ui.space.categories.sortedBy { it.position }
    for (group in categoryTree(ui.space, ui.chats, ui.rooms)) {
        val c = group.category
        if (c != null) {
            val i = categories.indexOf(c)
            TitleAndButtons(Modifier.padding(top = 6.dp), title = { m ->
                Row(m, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(c.name.uppercase(), Modifier.weight(1f, fill = false), style = small(12, Forge.muted, ForgeFonts.inter600), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    c.access?.let { LockIcon(lockedNote(ui.space, it)) }
                }
            }) {
                if (i > 0) ForgeTextButton("↑", onClick = { actions.onMoveCategory(c, -1) }, modifier = Modifier.semantics { contentDescription = Messages.MOVE_UP })
                if (i < categories.lastIndex) ForgeTextButton("↓", onClick = { actions.onMoveCategory(c, 1) }, modifier = Modifier.semantics { contentDescription = Messages.MOVE_DOWN })
                ForgeTextButton(Messages.RENAME, onClick = { open(Sub.Rename(c)) })
                ForgeTextButton(Messages.LOCK, onClick = { open(Sub.Lock(c.name, c.access) { actions.onLockCategory(c, it) }) })
                ForgeTextButton(Messages.DELETE, muted = true, onClick = { open(Sub.Confirm(Messages.deleteCategoryConfirm(c.name), Messages.DELETE) { actions.onDeleteCategory(c) }) })
            }
        }
        for (chat in group.chats) ItemRow(chatTitle(chat), (chat.access ?: c?.access)?.let { lockedNote(ui.space, it) }, onMove = {
            open(Sub.MoveTo(chatTitle(chat), chat.categoryId) { id -> actions.onMoveChat(chat, id) })
        }, onLock = { open(Sub.Lock(chatTitle(chat), chat.access) { actions.onLockChat(chat, it) }) },
            onDelete = if (canDeleteChannel(chat, ui.selfId, ui.space)) ({
                open(Sub.Confirm(Messages.deleteChannelConfirm(chat.name, ui.space.name), Messages.DELETE) { actions.onDeleteChat(chat) })
            }) else null)
        for (room in group.rooms) ItemRow("🔊 ${room.name}", (room.access ?: c?.access)?.let { lockedNote(ui.space, it) }, onMove = {
            open(Sub.MoveTo(room.name, room.categoryId) { id -> actions.onMoveRoom(room, id) })
        }, onLock = { open(Sub.Lock(room.name, room.access) { actions.onLockRoom(room, it) }) },
            onDelete = if (canDeleteVoiceChannel(room, ui.selfId, ui.space)) ({
                open(Sub.Confirm(Messages.deleteVoiceRoomConfirm(room.name), Messages.DELETE) { actions.onDeleteRoom(room) })
            }) else null)
    }
    var name by remember { mutableStateOf("") }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { ForgeInput(name, { name = it.take(Limits.MAX_CATEGORY_NAME_LENGTH) }, placeholder = Messages.CATEGORY_NAME) }
        ForgeSecondaryButton(Messages.NEW_CATEGORY, enabled = name.isNotBlank(), onClick = { actions.onCreateCategory(name.trim()); name = "" })
    }
}

@Composable
private fun ItemRow(title: String, lock: String?, onMove: () -> Unit, onLock: () -> Unit, onDelete: (() -> Unit)? = null) {
    TitleAndButtons(Modifier.padding(start = 12.dp), title = { m ->
        Row(m, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, Modifier.weight(1f, fill = false), style = small(14), maxLines = 1, overflow = TextOverflow.Ellipsis)
            lock?.let { LockIcon(it) }
        }
    }) {
        ForgeTextButton(Messages.MOVE_TO + "…", onClick = onMove)
        ForgeTextButton(Messages.LOCK, onClick = onLock)
        onDelete?.let { ForgeTextButton(Messages.DELETE, muted = true, onClick = it) }
    }
}

/** The Move-to choices' list, for tests. */
internal const val MOVE_TO_CHOICES_TAG = "move-to-choices"

/** The narrowest a row's title gets before its buttons go to a line of their own. */
private val MIN_TITLE_WIDTH = 120.dp

/**
 * A title with its buttons: on one line, the title taking what the buttons leave (ending in an ellipsis); when that
 * would leave it under [MIN_TITLE_WIDTH], the buttons go on a line of their own below it, wrapping if they must. A
 * button is never squeezed or clipped.
 */
@Composable
internal fun TitleAndButtons(modifier: Modifier = Modifier, title: @Composable (Modifier) -> Unit, buttons: @Composable () -> Unit) {
    androidx.compose.ui.layout.Layout(
        content = {
            Box { title(Modifier) }
            androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End), verticalArrangement = Arrangement.Center) { buttons() }
        },
        modifier = modifier.fillMaxWidth(),
    ) { measurables, constraints ->
        val (titleM, buttonsM) = measurables
        val width = constraints.maxWidth
        val wanted = buttonsM.maxIntrinsicWidth(constraints.maxHeight)
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        if (width - wanted >= MIN_TITLE_WIDTH.roundToPx()) {
            val b = buttonsM.measure(loose.copy(maxWidth = wanted))
            val t = titleM.measure(loose.copy(maxWidth = width - b.width))
            val h = maxOf(t.height, b.height)
            layout(width, h) {
                t.placeRelative(0, (h - t.height) / 2)
                b.placeRelative(width - b.width, (h - b.height) / 2)
            }
        } else {
            val t = titleM.measure(loose.copy(maxWidth = width))
            val b = buttonsM.measure(loose.copy(minWidth = width, maxWidth = width))
            layout(width, t.height + b.height) {
                t.placeRelative(0, 0)
                b.placeRelative(0, t.height)
            }
        }
    }
}

@Composable
private fun RolesTab(ui: ServerSettingsUi, actions: ServerSettingsActions, open: (Sub) -> Unit) {
    val roles = ui.space.roles.sortedBy { it.position }
    val own = roles.filter { it.builtIn == null }
    for (role in roles) {
        val editable = Permissions.canEditRole(ui.space, ui.selfId, role)
        val i = own.indexOf(role)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.size(10.dp).background(roleColor(role.color), CircleShape))
            Text(role.name, Modifier.weight(1f), style = small(14, roleColor(role.color), ForgeFonts.inter600), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (editable && role.builtIn == null) {
                if (i > 0) ForgeTextButton("↑", onClick = { actions.onMoveRole(role, -1) }, modifier = Modifier.semantics { contentDescription = Messages.MOVE_UP })
                if (i < own.lastIndex) ForgeTextButton("↓", onClick = { actions.onMoveRole(role, 1) }, modifier = Modifier.semantics { contentDescription = Messages.MOVE_DOWN })
            }
            if (editable) ForgeTextButton(Messages.EDIT, onClick = { open(Sub.EditRole(role)) })
            if (editable && role.builtIn == null) {
                ForgeTextButton(Messages.DELETE, muted = true, onClick = { open(Sub.Confirm(Messages.deleteRoleConfirm(role.name), Messages.DELETE) { actions.onDeleteRole(role) }) })
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.End) {
        ForgeSecondaryButton(Messages.NEW_ROLE, enabled = roles.size < Limits.MAX_ROLES_PER_SPACE, onClick = { open(Sub.EditRole(null)) })
    }
}

/** Copies [text]; reads *Copied* for two seconds after a click. */
@Composable
private fun CopyButton(text: String, onCopy: (String) -> Unit) {
    var clicks by remember(text) { mutableStateOf(0) }
    var copied by remember(text) { mutableStateOf(false) }
    LaunchedEffect(clicks) { if (clicks > 0) { copied = true; kotlinx.coroutines.delay(2000); copied = false } }
    ForgeTextButton(if (copied) Messages.COPIED else Messages.COPY, onClick = { onCopy(text); clicks++ })
}

@Composable
private fun InvitesTab(ui: ServerSettingsUi, actions: ServerSettingsActions) {
    LaunchedEffect(ui.space.id) { actions.onLoadInvites() }
    val canCreate = Permissions.can(ui.space, Permission.CREATE_INVITES, ui.selfId)
    if (canCreate) {
        var expiry by remember { mutableStateOf<Int?>(InviteCode.DEFAULT_EXPIRY_MINUTES) }
        var uses by remember { mutableStateOf<Int?>(null) }
        Text(Messages.invitePeople(ui.space.name), style = small(14, family = ForgeFonts.inter600))
        Text(Messages.EXPIRE_AFTER, style = small(12, Forge.muted))
        Choices(InviteCode.EXPIRY_MINUTES, expiry, Messages::expiryLabel) { expiry = it }
        Text(Messages.MAX_USES, style = small(12, Forge.muted))
        Choices(InviteCode.MAX_USES, uses, Messages::maxUsesLabel) { uses = it }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            ForgePrimaryButton(Messages.CREATE_LINK, onClick = { actions.onCreateInvite(expiry, uses) })
        }
        ui.createdLink?.let { link ->
            Row(Modifier.fillMaxWidth().forgeRow().padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(link, Modifier.weight(1f), style = small(13, Forge.accent)) // whole: wraps, never cut
                CopyButton(link, actions.onCopy)
            }
        }
    }
    ForgeSectionLabel(Messages.INVITES)
    if (ui.invites.isEmpty()) Text(Messages.NO_INVITES, style = small(13, Forge.muted))
    for (invite in ui.invites) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val link = ui.linkOf(invite.code)
            Column(Modifier.weight(1f)) {
                Text(link, style = small(13, family = ForgeFonts.inter600))
                Text(
                    "${Messages.inviteBy(ui.nicknameOf(invite.createdBy))} · ${Messages.inviteUses(invite.uses, invite.maxUses)} · ${Messages.inviteTimeLeft(ui.nowMs, invite.expiresAtMs)}",
                    style = small(12, Forge.muted), maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            CopyButton(link, actions.onCopy)
            if (Permissions.canRevoke(ui.space, ui.selfId, invite)) ForgeTextButton(Messages.REVOKE, muted = true, onClick = { actions.onRevokeInvite(invite) })
        }
    }
}

/** One choice of [options] as a row of chips. */
@Composable
private fun <T> Choices(options: List<T>, picked: T, label: (T) -> String, onPick: (T) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (o in options) {
            val on = o == picked
            Text(
                label(o), style = small(12, if (on) Forge.onAccent else Forge.text, if (on) ForgeFonts.inter600 else ForgeFonts.inter400),
                modifier = Modifier.background(if (on) Forge.accent else Color.Transparent, Forge.buttonShape).border(1.dp, Forge.border, Forge.buttonShape)
                    .clickable(role = SemanticsRole.RadioButton) { onPick(o) }.padding(horizontal = 8.dp, vertical = 5.dp),
            )
        }
    }
}

@Composable
private fun MembersTab(ui: ServerSettingsUi, actions: ServerSettingsActions, open: (Sub) -> Unit) {
    val assignable = Permissions.assignableRoles(ui.space, ui.selfId)
    for (member in ui.space.members.sortedBy { ui.nicknameOf(it).lowercase() }) {
        val held = ui.space.memberRoles[member.deviceId].orEmpty()
        val name = ui.nicknameOf(member)
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(name, Modifier.weight(1f), style = small(14, roleColor(app.mjolnir.client.memberColor(ui.space, member.deviceId)), ForgeFonts.inter600), maxLines = 1)
                if (Permissions.canKick(ui.space, ui.selfId, member.deviceId)) {
                    ForgeTextButton(Messages.KICK, muted = true, onClick = { open(Sub.Confirm(Messages.kickConfirm(name, ui.space.name), Messages.KICK) { actions.onKick(member) }) })
                }
            }
            if (Permissions.canSetRolesOf(ui.space, ui.selfId, member.deviceId) && assignable.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    // A role they can't give (Ruling R-SR3) shows only where it can be taken away.
                    for (role in assignable.filter { it.id in held || Permissions.canGive(ui.space, ui.selfId, it) }) {
                        val on = role.id in held
                        Text(
                            (if (on) "✓ " else "") + role.name, style = small(12, if (on) roleColor(role.color) else Forge.muted),
                            modifier = Modifier.border(1.dp, if (on) roleColor(role.color) else Forge.border, Forge.buttonShape)
                                .clickable(role = SemanticsRole.Checkbox) { actions.onSetMemberRoles(member, if (on) held - role.id else held + role.id) }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
            } else {
                val names = held.mapNotNull { id -> ui.space.roles.firstOrNull { it.id == id && it.builtIn != BUILT_IN_ADMIN }?.name }
                if (names.isNotEmpty()) Text(names.joinToString(", "), style = small(12, Forge.muted))
            }
        }
    }
}

@Composable
private fun SubScreen(sub: Sub, ui: ServerSettingsUi, actions: ServerSettingsActions, done: () -> Unit) {
    when (sub) {
        is Sub.Rename -> {
            var name by remember { mutableStateOf(sub.category.name) }
            ForgeInput(name, { name = it.take(Limits.MAX_CATEGORY_NAME_LENGTH) }, placeholder = Messages.CATEGORY_NAME)
            Buttons(done, Messages.SAVE, enabled = name.isNotBlank()) { actions.onRenameCategory(sub.category, name.trim()) }
        }
        is Sub.Confirm -> {
            Text(sub.title, style = small(14))
            Buttons(done, sub.label) { sub.action() }
        }
        is Sub.MoveTo -> {
            Text("${Messages.MOVE_TO}: ${sub.title}", style = small(14, family = ForgeFonts.inter600), maxLines = 2, overflow = TextOverflow.Ellipsis)
            // The choices scroll when there are many; a long name ends in an ellipsis on its one line.
            Column(Modifier.fillMaxWidth().heightIn(max = 320.dp).testTag(MOVE_TO_CHOICES_TAG).verticalScroll(rememberScrollState())) {
                for (c in ui.space.categories.sortedBy { it.position }) {
                    val on = c.id == sub.current
                    Text(
                        c.name, style = small(14, if (on) Forge.accent else Forge.text, if (on) ForgeFonts.inter600 else ForgeFonts.inter400),
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 36.dp).clickable(role = SemanticsRole.Button) { if (!on) sub.move(c.id); done() }.padding(8.dp),
                    )
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { ForgeSecondaryButton(Messages.CANCEL, onClick = done) }
        }
        is Sub.Lock -> LockEditor(sub, ui, done)
        is Sub.EditRole -> RoleEditor(sub.role, ui, actions, done)
    }
}

@Composable
private fun Buttons(cancel: () -> Unit, label: String, enabled: Boolean = true, action: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
        ForgeSecondaryButton(Messages.CANCEL, onClick = cancel)
        ForgePrimaryButton(label, enabled = enabled, onClick = { action(); cancel() })
    }
}

@Composable
private fun Check(label: String, on: Boolean, color: Color = Forge.text, onToggle: () -> Unit) {
    Text(
        (if (on) "☑ " else "☐ ") + label, style = small(14, color),
        modifier = Modifier.fillMaxWidth().clickable(role = SemanticsRole.Checkbox, onClick = onToggle).padding(vertical = 4.dp),
    )
}

/** Who may see an item: roles and people; Save never unlocks (only Unlock does, Ruling R-SR5). The admin and Manage channels always see it. */
@Composable
private fun LockEditor(sub: Sub.Lock, ui: ServerSettingsUi, done: () -> Unit) {
    var roles by remember { mutableStateOf(sub.current?.roleIds.orEmpty().toSet()) }
    var people by remember { mutableStateOf(sub.current?.personIds.orEmpty().toSet()) }
    Text("${Messages.WHO_CAN_SEE}: ${sub.title}", style = small(14, family = ForgeFonts.inter600))
    Column(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
        ForgeSectionLabel(Messages.ROLES)
        for (role in ui.space.roles.filter { it.builtIn != BUILT_IN_ADMIN }.sortedBy { it.position }) {
            Check(role.name, role.id in roles, roleColor(role.color)) { roles = if (role.id in roles) roles - role.id else roles + role.id }
        }
        ForgeSectionLabel(Messages.MEMBERS)
        for (m in ui.space.members.filter { it.deviceId != ui.space.adminId }) {
            Check(ui.nicknameOf(m), m.deviceId in people) { people = if (m.deviceId in people) people - m.deviceId else people + m.deviceId }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
        ForgeSecondaryButton(Messages.CANCEL, onClick = done)
        if (sub.current != null) ForgeSecondaryButton(Messages.UNLOCK, onClick = { sub.save(AccessUpdate.Unlock); done() })
        ForgePrimaryButton(Messages.SAVE, onClick = {
            sub.save(lockEditorSave(ui.space, sub.current, roles, people))
            done()
        })
    }
}

/** A new role or [role]: name, colour, Show separately, and permissions. @everyone keeps its name and never shows separately. */
@Composable
private fun RoleEditor(role: Role?, ui: ServerSettingsUi, actions: ServerSettingsActions, done: () -> Unit) {
    val everyone = role?.builtIn == BUILT_IN_EVERYONE
    var name by remember { mutableStateOf(role?.name.orEmpty()) }
    var color by remember { mutableStateOf(role?.color ?: ROLE_COLORS.first()) }
    var separate by remember { mutableStateOf(role?.showSeparately ?: false) }
    var perms by remember { mutableStateOf(role?.permissions ?: emptySet()) }
    Text(role?.name ?: Messages.NEW_ROLE, style = small(14, family = ForgeFonts.inter600))
    if (!everyone) ForgeInput(name, { name = it.take(Limits.MAX_ROLE_NAME_LENGTH) }, placeholder = Messages.ROLE_NAME)
    Text(Messages.COLOUR, style = small(12, Forge.muted))
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (token in ROLE_COLORS) {
            Box(
                Modifier.size(22.dp).background(roleColor(token), CircleShape).border(2.dp, if (token == color) Forge.text else Color.Transparent, CircleShape)
                    .clickable(role = SemanticsRole.RadioButton) { color = token }.semantics { contentDescription = token },
            )
        }
    }
    if (!everyone) Check(Messages.SHOW_SEPARATELY, separate) { separate = !separate }
    Text(Messages.PERMISSIONS, style = small(12, Forge.muted))
    for (p in Permission.entries) Check(Messages.permissionLabel(p), p in perms) { perms = if (p in perms) perms - p else perms + p }
    Spacer(Modifier.width(1.dp))
    Buttons(done, Messages.SAVE, enabled = everyone || name.isNotBlank()) {
        if (role == null) actions.onCreateRole(CreateRoleRequest(name.trim(), color, perms, separate))
        else actions.onUpdateRole(
            role,
            UpdateRoleRequest(
                name = name.trim().takeIf { !everyone && it != role.name }, color = color.takeIf { it != role.color },
                permissions = perms.takeIf { it != role.permissions }, showSeparately = separate.takeIf { !everyone && it != role.showSeparately },
            ),
        )
    }
}

/**
 * The channel menu's dialogs ([picked]): *New category* (a name), *Edit channel* (rename, move to a category, Lock… /
 * Unlock, Delete with the existing confirmation) and *Edit category* (rename, Lock… / Unlock). A lock is saved as soon as
 * its editor's Save is pressed, as in Server settings; the name and the category on Save.
 */
@Composable
fun ChannelEditDialog(picked: app.mjolnir.client.ChannelMenuOpen, ui: ServerSettingsUi, actions: ServerSettingsActions, onClose: () -> Unit) {
    var sub by remember(picked) { mutableStateOf<Sub?>(null) }
    ForgeModal(onDismiss = onClose, scrollable = true) {
        val open = sub
        if (open != null) {
            SubScreen(open, ui, actions, done = { sub = null })
            return@ForgeModal
        }
        when (picked) {
            app.mjolnir.client.ChannelMenuOpen.NewCategory -> {
                var name by remember { mutableStateOf("") }
                Text(Messages.NEW_CATEGORY, style = MaterialTheme.typography.titleMedium)
                ForgeInput(name, { name = it.take(Limits.MAX_CATEGORY_NAME_LENGTH) }, placeholder = Messages.CATEGORY_NAME, onEnter = {
                    if (name.isNotBlank()) { actions.onCreateCategory(name.trim()); onClose() }
                })
                Buttons(onClose, "Create", enabled = name.isNotBlank()) { actions.onCreateCategory(name.trim()) }
            }
            is app.mjolnir.client.ChannelMenuOpen.EditCategory -> {
                val c = ui.space.categories.firstOrNull { it.id == picked.category.id } ?: picked.category
                var name by remember { mutableStateOf(c.name) }
                Text(Messages.EDIT_CATEGORY, style = MaterialTheme.typography.titleMedium)
                ForgeInput(name, { name = it.take(Limits.MAX_CATEGORY_NAME_LENGTH) }, placeholder = Messages.CATEGORY_NAME)
                LockLine(ui.space, c.access) { sub = Sub.Lock(c.name, c.access) { a -> actions.onLockCategory(c, a) } }
                Buttons(onClose, Messages.SAVE, enabled = name.isNotBlank()) { if (name.trim() != c.name) actions.onRenameCategory(c, name.trim()) }
            }
            is app.mjolnir.client.ChannelMenuOpen.EditChat -> {
                val chat = ui.chats.firstOrNull { it.id == picked.chat.id } ?: picked.chat
                EditItem(
                    ui, chat.name, chat.categoryId, chat.access, chatTitle(chat),
                    onLock = { sub = Sub.Lock(chatTitle(chat), chat.access) { a -> actions.onLockChat(chat, a) } },
                    onDelete = if (app.mjolnir.client.canDeleteChannel(chat, ui.selfId, ui.space)) ({
                        sub = Sub.Confirm(Messages.deleteChannelConfirm(chat.name, ui.space.name), Messages.DELETE) { actions.onDeleteChat(chat); onClose() }
                    }) else null,
                    onCancel = onClose,
                ) { name, category ->
                    if (name != chat.name) actions.onRenameChat(chat, name)
                    if (category != null && category != chat.categoryId) actions.onMoveChat(chat, category)
                }
            }
            is app.mjolnir.client.ChannelMenuOpen.EditRoom -> {
                val room = ui.rooms.firstOrNull { it.id == picked.room.id } ?: picked.room
                EditItem(
                    ui, room.name, room.categoryId, room.access, room.name,
                    onLock = { sub = Sub.Lock(room.name, room.access) { a -> actions.onLockRoom(room, a) } },
                    onDelete = if (app.mjolnir.client.canDeleteVoiceChannel(room, ui.selfId, ui.space)) ({
                        sub = Sub.Confirm(Messages.deleteVoiceRoomConfirm(room.name), Messages.DELETE) { actions.onDeleteRoom(room); onClose() }
                    }) else null,
                    onCancel = onClose,
                ) { name, category ->
                    if (name != room.name) actions.onRenameRoom(room, name)
                    if (category != null && category != room.categoryId) actions.onMoveRoom(room, category)
                }
            }
            else -> onClose()
        }
    }
}

/** The lock's state with *Lock…* (and *Unlock* via the editor). */
@Composable
private fun LockLine(space: Space, access: Access?, onLock: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(access?.let { lockedNote(space, it) } ?: Messages.channelHint(space.name), Modifier.weight(1f), style = small(12, Forge.muted))
        ForgeTextButton(Messages.LOCK, onClick = onLock)
    }
}

/** *Edit channel*: the name, the category (one choice), the lock, Delete; Save applies the name and the category. */
@Composable
private fun EditItem(
    ui: ServerSettingsUi, currentName: String, currentCategory: String?, access: Access?, title: String,
    onLock: () -> Unit, onDelete: (() -> Unit)?, onCancel: () -> Unit, onSave: (String, String?) -> Unit,
) {
    var name by remember { mutableStateOf(currentName) }
    var category by remember { mutableStateOf(currentCategory) }
    Text(Messages.EDIT_CHANNEL, style = MaterialTheme.typography.titleMedium)
    Text(title, style = small(13, Forge.muted), maxLines = 1, overflow = TextOverflow.Ellipsis)
    Text(Messages.CHANNEL_NAME, style = small(12, Forge.muted))
    ForgeInput(name, { name = it.take(Limits.MAX_SPACE_NAME_LENGTH) }, placeholder = "general")
    Text(Messages.CATEGORY, style = small(12, Forge.muted))
    androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (c in ui.space.categories.sortedBy { it.position }) {
            val on = c.id == category
            Text(
                c.name, style = small(12, if (on) Forge.onAccent else Forge.text, if (on) ForgeFonts.inter600 else ForgeFonts.inter400), maxLines = 1,
                modifier = Modifier.background(if (on) Forge.accent else Color.Transparent, Forge.buttonShape).border(1.dp, Forge.border, Forge.buttonShape)
                    .clickable(role = SemanticsRole.RadioButton) { category = c.id }.padding(horizontal = 8.dp, vertical = 5.dp),
            )
        }
    }
    LockLine(ui.space, access, onLock)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        onDelete?.let { ForgeTextButton(Messages.DELETE, muted = true, onClick = it) }
        Spacer(Modifier.weight(1f))
        ForgeSecondaryButton(Messages.CANCEL, onClick = onCancel)
        ForgePrimaryButton(Messages.SAVE, enabled = name.isNotBlank(), onClick = { onSave(name.trim(), category); onCancel() })
    }
}
