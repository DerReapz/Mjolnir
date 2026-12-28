package app.mjolnir.android.ui

import android.content.ClipData
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.semantics.Role as SemanticsRole
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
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
import app.mjolnir.client.lockedNote
import app.mjolnir.client.memberColor
import app.mjolnir.protocol.Access
import app.mjolnir.protocol.Category
import app.mjolnir.protocol.CreateRoleRequest
import app.mjolnir.protocol.InviteCode
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.Permission
import app.mjolnir.protocol.ROLE_COLORS
import app.mjolnir.protocol.Role
import app.mjolnir.protocol.Space
import app.mjolnir.protocol.UpdateRoleRequest
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The theme colour of a role colour token ([ROLE_COLORS]); the text colour for none. */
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
    else -> Forge.Text
}

/** A form or a choice over Server settings, until done. */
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
 * *Server settings* for [spaceId], over the Spaces screen: the tabs the viewer may use (Categories, Roles, Invites,
 * Members), opening on [initialTab] when they have it. A refused action shows at the top of this screen; Back (or the
 * system back) returns to Spaces.
 */
@Composable
fun ServerSettingsScreen(vm: ServerSettingsViewModel, spaceId: String, initialTab: ServerSettingsTab?, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val ui by vm.state.collectAsState()
    LaunchedEffect(spaceId) { vm.open(spaceId, initialTab) }
    BackHandler(onBack = onBack)
    var sub by remember { mutableStateOf<Sub?>(null) }
    val space = ui.space?.takeIf { it.id == spaceId }
    Column(modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                listOfNotNull(Messages.SERVER_SETTINGS, space?.name).joinToString(" · "), Modifier.weight(1f),
                style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            TextButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("Back") }
        }
        ui.notice?.let { NoticeBar(it, vm::dismissNotice) }
        if (space == null) return@Column
        if (ui.tabs.size > 1) {
            Row(Modifier.fillMaxWidth().border(1.dp, Forge.Border, ButtonShape)) {
                for (t in ui.tabs) {
                    val on = t == ui.tab
                    Text(
                        t.label, color = if (on) Forge.OnAccent else Forge.Text, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                        fontSize = 13.sp, textAlign = TextAlign.Center, maxLines = 1,
                        modifier = Modifier.weight(1f).background(if (on) Forge.Accent else Color.Transparent, ButtonShape)
                            .clickable(role = SemanticsRole.Tab) { vm.pickTab(t) }.padding(vertical = 12.dp),
                    )
                }
            }
        }
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            when (ui.tab) {
                ServerSettingsTab.CATEGORIES -> CategoriesTab(ui, space, vm) { sub = it }
                ServerSettingsTab.ROLES -> RolesTab(ui, space, vm) { sub = it }
                ServerSettingsTab.INVITES -> InvitesTab(ui, space, vm)
                ServerSettingsTab.MEMBERS -> MembersTab(ui, space, vm) { sub = it }
                null -> {}
            }
        }
    }
    val open = sub
    if (open != null && space != null) SubDialog(open, ui, space, vm, done = { sub = null })
}

@Composable
private fun SectionHeading(text: String) {
    Text(text.uppercase(), color = Forge.Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.5.sp, modifier = Modifier.padding(top = 10.dp, bottom = 2.dp))
}

@Composable
private fun SmallButton(label: String, muted: Boolean = false, description: String? = null, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.heightIn(min = 48.dp).let { m -> if (description != null) m.semantics { contentDescription = description } else m },
    ) { Text(label, color = if (muted) Forge.Muted else Forge.Accent, fontSize = 13.sp, maxLines = 1) }
}

@Composable
private fun CategoriesTab(ui: ServerSettingsUi, space: Space, vm: ServerSettingsViewModel, open: (Sub) -> Unit) {
    val categories = space.categories.sortedBy { it.position }
    for (group in ui.tree) {
        val c = group.category
        if (c != null) {
            val i = categories.indexOfFirst { it.id == c.id }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(c.name.uppercase(), Modifier.weight(1f), color = Forge.Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                c.access?.let { LockIcon(lockedNote(space, it)) }
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                if (i > 0) SmallButton("↑", description = Messages.MOVE_UP) { vm.moveCategory(c, -1) }
                if (i in 0 until categories.lastIndex) SmallButton("↓", description = Messages.MOVE_DOWN) { vm.moveCategory(c, 1) }
                SmallButton(Messages.RENAME) { open(Sub.Rename(c)) }
                SmallButton(Messages.LOCK) { open(Sub.Lock(c.name, c.access) { vm.lockCategory(c, it) }) }
                SmallButton(Messages.DELETE, muted = true) { open(Sub.Confirm(Messages.deleteCategoryConfirm(c.name), Messages.DELETE) { vm.deleteCategory(c) }) }
            }
        }
        for (chat in group.chats) {
            ItemRow(chatTitle(chat), (chat.access ?: c?.access)?.let { lockedNote(space, it) },
                onMove = { open(Sub.MoveTo(chatTitle(chat), chat.categoryId) { id -> vm.moveChat(chat, id) }) },
                onLock = { open(Sub.Lock(chatTitle(chat), chat.access) { vm.lockChat(chat, it) }) },
                onDelete = if (vm.canDelete(chat)) ({ open(Sub.Confirm(vm.deleteConfirm(chat), Messages.DELETE) { vm.deleteChat(chat) }) }) else null)
        }
        for (room in group.rooms) {
            ItemRow("🔊 ${room.name}", (room.access ?: c?.access)?.let { lockedNote(space, it) },
                onMove = { open(Sub.MoveTo(room.name, room.categoryId) { id -> vm.moveRoom(room, id) }) },
                onLock = { open(Sub.Lock(room.name, room.access) { vm.lockRoom(room, it) }) },
                onDelete = if (vm.canDelete(room)) ({ open(Sub.Confirm(vm.deleteConfirm(room), Messages.DELETE) { vm.deleteRoom(room) }) }) else null)
        }
    }
    var name by rememberSaveable { mutableStateOf("") }
    Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            name, { name = it.take(Limits.MAX_CATEGORY_NAME_LENGTH) }, Modifier.weight(1f), singleLine = true, shape = FieldShape, colors = forgeFieldColors(),
            placeholder = { Text(Messages.CATEGORY_NAME, color = Forge.Muted) },
        )
        OutlinedButton(onClick = { vm.createCategory(name.trim()); name = "" }, enabled = name.isNotBlank(), shape = ButtonShape, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(Messages.NEW_CATEGORY)
        }
    }
}

@Composable
private fun ItemRow(title: String, lock: String?, onMove: () -> Unit, onLock: () -> Unit, onDelete: (() -> Unit)? = null) {
    TitleAndButtons(Modifier.padding(start = 12.dp), title = {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
            lock?.let { LockIcon(it) }
        }
    }) {
        SmallButton(Messages.MOVE_TO + "…", onClick = onMove)
        SmallButton(Messages.LOCK, onClick = onLock)
        onDelete?.let { SmallButton(Messages.DELETE, muted = true, onClick = it) }
    }
}

/** Whether a row's buttons ([buttonsPx] wide) fit beside its title in [rowPx], leaving the title at least [minTitlePx]. */
internal fun buttonsBesideTitle(rowPx: Int, buttonsPx: Int, minTitlePx: Int): Boolean = rowPx - buttonsPx >= minTitlePx

/**
 * A title with its buttons: on one line, the title taking what the buttons leave (ending in an ellipsis), unless that
 * leaves it under 120 dp ([buttonsBesideTitle]); then the buttons go below it, right-aligned, wrapping if they must. A
 * button is never squeezed or clipped.
 */
@Composable
private fun TitleAndButtons(modifier: Modifier = Modifier, title: @Composable () -> Unit, buttons: @Composable () -> Unit) {
    androidx.compose.ui.layout.Layout(
        content = {
            Box { title() }
            androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.End) { buttons() }
        },
        modifier = modifier.fillMaxWidth(),
    ) { measurables, constraints ->
        val (titleM, buttonsM) = measurables
        val width = constraints.maxWidth
        val wanted = buttonsM.maxIntrinsicWidth(constraints.maxHeight)
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        if (buttonsBesideTitle(width, wanted, 120.dp.roundToPx())) {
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
private fun RolesTab(ui: ServerSettingsUi, space: Space, vm: ServerSettingsViewModel, open: (Sub) -> Unit) {
    val roles = space.roles.sortedBy { it.position }
    val own = roles.filter { it.builtIn == null }
    for (role in roles) {
        val editable = Permissions.canEditRole(space, ui.selfId, role)
        val i = own.indexOf(role)
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(10.dp).background(roleColor(role.color), CircleShape))
            Text(role.name, Modifier.weight(1f), color = roleColor(role.color), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (editable && role.builtIn == null) {
                if (i > 0) SmallButton("↑", description = Messages.MOVE_UP) { vm.moveRole(role, -1) }
                if (i in 0 until own.lastIndex) SmallButton("↓", description = Messages.MOVE_DOWN) { vm.moveRole(role, 1) }
            }
            if (editable) SmallButton(Messages.EDIT) { open(Sub.EditRole(role)) }
            if (editable && role.builtIn == null) {
                SmallButton(Messages.DELETE, muted = true) { open(Sub.Confirm(Messages.deleteRoleConfirm(role.name), Messages.DELETE) { vm.deleteRole(role) }) }
            }
        }
    }
    OutlinedButton(
        onClick = { open(Sub.EditRole(null)) }, enabled = roles.size < Limits.MAX_ROLES_PER_SPACE, shape = ButtonShape,
        modifier = Modifier.padding(top = 8.dp).heightIn(min = 48.dp),
    ) { Text(Messages.NEW_ROLE) }
}

/** Copies the invite [link]; reads *Copied* for two seconds after a tap. */
@Composable
private fun CopyButton(link: String) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var taps by remember(link) { mutableStateOf(0) }
    var copied by remember(link) { mutableStateOf(false) }
    LaunchedEffect(taps) { if (taps > 0) { copied = true; delay(2000); copied = false } }
    SmallButton(if (copied) Messages.COPIED else Messages.COPY) {
        scope.launch { clipboard.setClipEntry(ClipData.newPlainText(Messages.INVITES, link).toClipEntry()); taps++ }
    }
}

@Composable
private fun InvitesTab(ui: ServerSettingsUi, space: Space, vm: ServerSettingsViewModel) {
    if (Permissions.can(space, Permission.CREATE_INVITES, ui.selfId)) {
        var expiry by rememberSaveable { mutableStateOf<Int?>(InviteCode.DEFAULT_EXPIRY_MINUTES) }
        var uses by rememberSaveable { mutableStateOf<Int?>(null) }
        Text(Messages.invitePeople(space.name), fontWeight = FontWeight.SemiBold)
        SectionHeading(Messages.EXPIRE_AFTER)
        Choices(InviteCode.EXPIRY_MINUTES, expiry, Messages::expiryLabel) { expiry = it }
        SectionHeading(Messages.MAX_USES)
        Choices(InviteCode.MAX_USES, uses, Messages::maxUsesLabel) { uses = it }
        Button(onClick = { vm.createInvite(expiry, uses) }, shape = ButtonShape, modifier = Modifier.padding(top = 8.dp).heightIn(min = 48.dp)) {
            Text(Messages.CREATE_LINK, fontWeight = FontWeight.SemiBold)
        }
        ui.createdLink?.let { link ->
            Row(
                Modifier.fillMaxWidth().background(Forge.Surface, ButtonShape).padding(start = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(link, Modifier.weight(1f).padding(vertical = 8.dp), color = Forge.Accent, fontSize = 13.sp) // whole: wraps, never cut
                CopyButton(link)
            }
        }
    }
    SectionHeading(Messages.INVITES)
    if (ui.invites.isEmpty()) Text(Messages.NO_INVITES, color = Forge.Muted)
    val now = rememberMinuteClock(vm::now)
    for (invite in ui.invites) {
        val link = vm.linkOf(invite)
        Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Text(link, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${Messages.inviteBy(ui.nameOf(invite.createdBy))} · ${Messages.inviteUses(invite.uses, invite.maxUses)} · ${Messages.inviteTimeLeft(now, invite.expiresAtMs)}",
                    Modifier.weight(1f), color = Forge.Muted, fontSize = 12.sp,
                )
                CopyButton(link)
                if (Permissions.canRevoke(space, ui.selfId, invite)) SmallButton(Messages.REVOKE, muted = true) { vm.revokeInvite(invite) }
            }
        }
    }
}

/** One choice of [options] as a row of chips (scrolls sideways on a narrow screen). */
@Composable
private fun <T> Choices(options: List<T>, picked: T, label: (T) -> String, onPick: (T) -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (o in options) {
            val on = o == picked
            Text(
                label(o), color = if (on) Forge.OnAccent else Forge.Text, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal, fontSize = 13.sp,
                modifier = Modifier.background(if (on) Forge.Accent else Color.Transparent, ButtonShape).border(1.dp, Forge.Border, ButtonShape)
                    .clickable(role = SemanticsRole.RadioButton) { onPick(o) }.padding(horizontal = 12.dp, vertical = 12.dp),
            )
        }
    }
}

@Composable
private fun MembersTab(ui: ServerSettingsUi, space: Space, vm: ServerSettingsViewModel, open: (Sub) -> Unit) {
    val assignable = Permissions.assignableRoles(space, ui.selfId)
    for (member in space.members.sortedBy { ui.nameOf(it).lowercase() }) {
        val held = space.memberRoles[member.deviceId].orEmpty()
        val name = ui.nameOf(member)
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(name, Modifier.weight(1f), color = roleColor(memberColor(space, member.deviceId)), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (Permissions.canKick(space, ui.selfId, member.deviceId)) {
                    SmallButton(Messages.KICK, muted = true) { open(Sub.Confirm(Messages.kickConfirm(name, space.name), Messages.KICK) { vm.kick(member) }) }
                }
            }
            if (Permissions.canSetRolesOf(space, ui.selfId, member.deviceId) && assignable.isNotEmpty()) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    // A role they can't give (Ruling R-SR3) shows only where it can be taken away.
                    for (role in assignable.filter { it.id in held || Permissions.canGive(space, ui.selfId, it) }) {
                        val on = role.id in held
                        Text(
                            (if (on) "✓ " else "") + role.name, color = if (on) roleColor(role.color) else Forge.Muted, fontSize = 13.sp,
                            modifier = Modifier.border(1.dp, if (on) roleColor(role.color) else Forge.Border, ButtonShape)
                                .clickable(role = SemanticsRole.Checkbox) { vm.toggleMemberRole(member, role) }
                                .padding(horizontal = 12.dp, vertical = 12.dp),
                        )
                    }
                }
            } else {
                val names = held.mapNotNull { id -> space.roles.firstOrNull { it.id == id && it.builtIn != BUILT_IN_ADMIN }?.name }
                if (names.isNotEmpty()) Text(names.joinToString(", "), color = Forge.Muted, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun SubDialog(sub: Sub, ui: ServerSettingsUi, space: Space, vm: ServerSettingsViewModel, done: () -> Unit) {
    when (sub) {
        is Sub.Rename -> {
            var name by rememberSaveable { mutableStateOf(sub.category.name) }
            AlertDialog(
                onDismissRequest = done, title = { Text(Messages.RENAME) },
                text = {
                    OutlinedTextField(
                        name, { name = it.take(Limits.MAX_CATEGORY_NAME_LENGTH) }, singleLine = true, shape = FieldShape, colors = forgeFieldColors(),
                        placeholder = { Text(Messages.CATEGORY_NAME, color = Forge.Muted) },
                    )
                },
                confirmButton = { TextButton(onClick = { vm.renameCategory(sub.category, name.trim()); done() }, enabled = name.isNotBlank()) { Text(Messages.SAVE) } },
                dismissButton = { TextButton(onClick = done) { Text(Messages.CANCEL) } },
            )
        }
        is Sub.Confirm -> AlertDialog(
            onDismissRequest = done, title = { Text(sub.title) },
            confirmButton = { TextButton(onClick = { sub.action(); done() }) { Text(sub.label) } },
            dismissButton = { TextButton(onClick = done) { Text(Messages.CANCEL) } },
        )
        is Sub.MoveTo -> AlertDialog(
            onDismissRequest = done, title = { Text("${Messages.MOVE_TO}: ${sub.title}", maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    for (c in space.categories.sortedBy { it.position }) {
                        val on = c.id == sub.current
                        Text(
                            c.name, color = if (on) Forge.Accent else Forge.Text, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = SemanticsRole.Button) { if (!on) sub.move(c.id); done() }.padding(vertical = 14.dp),
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = done) { Text(Messages.CANCEL) } },
        )
        is Sub.Lock -> LockDialog(sub, ui, space, done)
        is Sub.EditRole -> RoleDialog(sub.role, vm, done)
    }
}

@Composable
private fun CheckRow(label: String, on: Boolean, color: Color = Forge.Text, onToggle: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = SemanticsRole.Checkbox, onClick = onToggle), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(on, onCheckedChange = null)
        Text(label, Modifier.padding(start = 10.dp), color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Who may see an item: roles and people; Save never unlocks (only Unlock does, Ruling R-SR5). The admin and Manage channels always see it. */
@Composable
private fun LockDialog(sub: Sub.Lock, ui: ServerSettingsUi, space: Space, done: () -> Unit) {
    var roles by remember { mutableStateOf(sub.current?.roleIds.orEmpty().toSet()) }
    var people by remember { mutableStateOf(sub.current?.personIds.orEmpty().toSet()) }
    AlertDialog(
        onDismissRequest = done,
        title = { Text("${Messages.WHO_CAN_SEE}: ${sub.title}", maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                SectionHeading(Messages.ROLES)
                for (role in space.roles.filter { it.builtIn != BUILT_IN_ADMIN }.sortedBy { it.position }) {
                    CheckRow(role.name, role.id in roles, roleColor(role.color)) { roles = if (role.id in roles) roles - role.id else roles + role.id }
                }
                SectionHeading(Messages.MEMBERS)
                for (m in space.members.filter { it.deviceId != space.adminId }) {
                    CheckRow(ui.nameOf(m), m.deviceId in people) { people = if (m.deviceId in people) people - m.deviceId else people + m.deviceId }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                sub.save(lockEditorSave(space, sub.current, roles, people)) // Ruling R-SR5: Save never unlocks; only Unlock does
                done()
            }) { Text(Messages.SAVE) }
        },
        dismissButton = {
            Row {
                if (sub.current != null) TextButton(onClick = { sub.save(AccessUpdate.Unlock); done() }) { Text(Messages.UNLOCK) }
                TextButton(onClick = done) { Text(Messages.CANCEL) }
            }
        },
    )
}

/** A new role or [role]: name, colour, Show separately and permissions. @everyone keeps its name and never shows separately. */
@Composable
private fun RoleDialog(role: Role?, vm: ServerSettingsViewModel, done: () -> Unit) {
    val everyone = role?.builtIn == BUILT_IN_EVERYONE
    var name by rememberSaveable { mutableStateOf(role?.name.orEmpty()) }
    var color by rememberSaveable { mutableStateOf(role?.color ?: ROLE_COLORS.first()) }
    var separate by rememberSaveable { mutableStateOf(role?.showSeparately ?: false) }
    var perms by remember { mutableStateOf(role?.permissions ?: emptySet()) }
    AlertDialog(
        onDismissRequest = done,
        title = { Text(role?.name ?: Messages.NEW_ROLE, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (!everyone) {
                    OutlinedTextField(
                        name, { name = it.take(Limits.MAX_ROLE_NAME_LENGTH) }, singleLine = true, shape = FieldShape, colors = forgeFieldColors(),
                        placeholder = { Text(Messages.ROLE_NAME, color = Forge.Muted) },
                    )
                }
                SectionHeading(Messages.COLOUR)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (token in ROLE_COLORS) {
                        Box(
                            Modifier.size(44.dp).clickable(role = SemanticsRole.RadioButton) { color = token }.semantics { contentDescription = token },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(Modifier.size(28.dp).background(roleColor(token), CircleShape).border(2.dp, if (token == color) Forge.Text else Color.Transparent, CircleShape))
                        }
                    }
                }
                if (!everyone) CheckRow(Messages.SHOW_SEPARATELY, separate) { separate = !separate }
                SectionHeading(Messages.PERMISSIONS)
                for (p in Permission.entries) CheckRow(Messages.permissionLabel(p), p in perms) { perms = if (p in perms) perms - p else perms + p }
            }
        },
        confirmButton = {
            TextButton(enabled = everyone || name.isNotBlank(), onClick = {
                if (role == null) vm.createRole(CreateRoleRequest(name.trim(), color, perms, separate))
                else vm.updateRole(
                    role,
                    UpdateRoleRequest(
                        name = name.trim().takeIf { !everyone && it != role.name }, color = color.takeIf { it != role.color },
                        permissions = perms.takeIf { it != role.permissions }, showSeparately = separate.takeIf { !everyone && it != role.showSeparately },
                    ),
                )
                done()
            }) { Text(Messages.SAVE) }
        },
        dismissButton = { TextButton(onClick = done) { Text(Messages.CANCEL) } },
    )
}

/**
 * The channel menu's dialogs on the phone ([picked], for the server [vm] has open): *New category* (a name), *Edit
 * channel* (rename, category, Lock… / Unlock, Delete with the existing confirmation), *Edit category* (rename, Lock… /
 * Unlock) and *Delete category* (the existing confirmation). A lock saves from its own dialog, as in Server settings.
 */
@Composable
fun ChannelEditDialogs(picked: app.mjolnir.client.ChannelMenuOpen, vm: ServerSettingsViewModel, onClose: () -> Unit) {
    val ui by vm.state.collectAsState()
    var sub by remember(picked) { mutableStateOf<Sub?>(null) }
    val space = ui.space
    val open = sub
    if (open != null && space != null) {
        SubDialog(open, ui, space, vm, done = { sub = null })
        return
    }
    when (picked) {
        app.mjolnir.client.ChannelMenuOpen.NewCategory -> NameAlert(Messages.NEW_CATEGORY, "", "Create", onClose) { vm.createCategory(it); onClose() }
        is app.mjolnir.client.ChannelMenuOpen.DeleteCategory -> AlertDialog(
            onDismissRequest = onClose, title = { Text(Messages.deleteCategoryConfirm(picked.category.name)) },
            confirmButton = { TextButton(onClick = { vm.deleteCategory(picked.category); onClose() }, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.DELETE) } },
            dismissButton = { TextButton(onClick = onClose, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.CANCEL) } },
        )
        is app.mjolnir.client.ChannelMenuOpen.EditCategory -> {
            val c = space?.categories?.firstOrNull { it.id == picked.category.id } ?: picked.category
            var name by rememberSaveable { mutableStateOf(c.name) }
            AlertDialog(
                onDismissRequest = onClose, title = { Text(Messages.EDIT_CATEGORY) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            name, { name = it.take(Limits.MAX_CATEGORY_NAME_LENGTH) }, singleLine = true, shape = FieldShape, colors = forgeFieldColors(),
                            label = { Text(Messages.CATEGORY_NAME) }, modifier = Modifier.fillMaxWidth(),
                        )
                        if (space != null) LockRow(space, c.access) { sub = Sub.Lock(c.name, c.access) { a -> vm.lockCategory(c, a) } }
                    }
                },
                confirmButton = {
                    TextButton(enabled = name.isNotBlank(), onClick = { if (name.trim() != c.name) vm.renameCategory(c, name); onClose() }, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.SAVE) }
                },
                dismissButton = { TextButton(onClick = onClose, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.CANCEL) } },
            )
        }
        is app.mjolnir.client.ChannelMenuOpen.EditChat -> {
            val chat = ui.tree.flatMap { it.chats }.firstOrNull { it.id == picked.chat.id } ?: picked.chat
            EditChannelAlert(
                space, chat.name, chat.categoryId, chat.access, chatTitle(chat),
                onLock = { sub = Sub.Lock(chatTitle(chat), chat.access) { a -> vm.lockChat(chat, a) } },
                onDelete = if (vm.canDelete(chat)) ({ sub = Sub.Confirm(vm.deleteConfirm(chat), Messages.DELETE) { vm.deleteChat(chat); onClose() } }) else null,
                onClose = onClose,
            ) { name, category ->
                if (name != chat.name) vm.renameChat(chat, name)
                if (category != null && category != chat.categoryId) vm.moveChat(chat, category)
            }
        }
        is app.mjolnir.client.ChannelMenuOpen.EditRoom -> {
            val room = ui.tree.flatMap { it.rooms }.firstOrNull { it.id == picked.room.id } ?: picked.room
            EditChannelAlert(
                space, room.name, room.categoryId, room.access, room.name,
                onLock = { sub = Sub.Lock(room.name, room.access) { a -> vm.lockRoom(room, a) } },
                onDelete = if (vm.canDelete(room)) ({ sub = Sub.Confirm(vm.deleteConfirm(room), Messages.DELETE) { vm.deleteRoom(room); onClose() } }) else null,
                onClose = onClose,
            ) { name, category ->
                if (name != room.name) vm.renameRoom(room, name)
                if (category != null && category != room.categoryId) vm.moveRoom(room, category)
            }
        }
        else -> LaunchedEffect(picked) { onClose() }
    }
}

@Composable
private fun NameAlert(title: String, initial: String, confirm: String, onClose: () -> Unit, onSave: (String) -> Unit) {
    var name by rememberSaveable { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onClose, title = { Text(title) },
        text = {
            OutlinedTextField(
                name, { name = it.take(Limits.MAX_CATEGORY_NAME_LENGTH) }, singleLine = true, shape = FieldShape, colors = forgeFieldColors(),
                placeholder = { Text(Messages.CATEGORY_NAME, color = Forge.Muted) }, modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = { TextButton(enabled = name.isNotBlank(), onClick = { onSave(name.trim()) }, modifier = Modifier.heightIn(min = 48.dp)) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onClose, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.CANCEL) } },
    )
}

/** Who sees the item now, with *Lock…*. */
@Composable
private fun LockRow(space: Space, access: Access?, onLock: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(access?.let { lockedNote(space, it) } ?: Messages.channelHint(space.name), Modifier.weight(1f), color = Forge.Muted, fontSize = 12.sp)
        SmallButton(Messages.LOCK, onClick = onLock)
    }
}

/** *Edit channel*: name, category (one choice), the lock, Delete; Save applies the name and the category. */
@Composable
private fun EditChannelAlert(
    space: Space?, currentName: String, currentCategory: String?, access: Access?, title: String,
    onLock: () -> Unit, onDelete: (() -> Unit)?, onClose: () -> Unit, onSave: (String, String?) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(currentName) }
    var category by rememberSaveable { mutableStateOf(currentCategory) }
    AlertDialog(
        onDismissRequest = onClose, title = { Text(Messages.EDIT_CHANNEL) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, color = Forge.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                OutlinedTextField(
                    name, { name = it.take(Limits.MAX_SPACE_NAME_LENGTH) }, singleLine = true, shape = FieldShape, colors = forgeFieldColors(),
                    label = { Text(Messages.CHANNEL_NAME) }, modifier = Modifier.fillMaxWidth(),
                )
                if (space != null) {
                    SectionHeading(Messages.CATEGORY)
                    Choices(space.categories.sortedBy { it.position }.map { it.id }, category, { id -> space.categories.firstOrNull { it.id == id }?.name.orEmpty() }) { category = it }
                    LockRow(space, access, onLock)
                }
                onDelete?.let { SmallButton(Messages.DELETE, muted = true, onClick = it) }
            }
        },
        confirmButton = {
            TextButton(enabled = name.isNotBlank(), onClick = { onSave(name.trim(), category); onClose() }, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.SAVE) }
        },
        dismissButton = { TextButton(onClick = onClose, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.CANCEL) } },
    )
}
