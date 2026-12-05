package app.mjolnir.android.ui.shell

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.clickable
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.mjolnir.android.ui.Forge
import app.mjolnir.android.ui.SpacesUi
import app.mjolnir.android.ui.SpacesViewModel
import app.mjolnir.android.ui.rememberMinuteClock
import app.mjolnir.android.ui.roleColor
import app.mjolnir.client.Messages
import app.mjolnir.client.initials
import app.mjolnir.client.presenceOf
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.Space

/**
 * *Members · n online* as a bottom sheet: by role (Admin, the roles shown separately, Online, Offline) on a relay with
 * servers, one list before; each member with their presence dot and line, their name in their role's colour, and a ⋯
 * menu with what the viewer may do (Make admin, Kick or Remove, Reset PIN; each asks first). Live: it reads [ui].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MembersSheet(space: Space, ui: SpacesUi, vm: SpacesViewModel, onDismiss: () -> Unit) {
    val sheet = membersSheet(space, ui)
    val now = rememberMinuteClock()
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Forge.Column) {
        LazyColumn(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 16.dp)) {
            item(key = "title") {
                Text(
                    sheet.title, fontWeight = FontWeight.Bold, fontSize = 18.sp,
                    modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 8.dp).semantics { contentDescription = "${space.name}: ${sheet.title}" },
                )
            }
            for (group in sheet.groups) {
                item(key = "g-${group.title}") {
                    Text(
                        group.title, color = Forge.Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp,
                        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 4.dp),
                    )
                }
                for (member in group.members) item(key = "m-${group.title}-${member.deviceId}") { MemberRow(space, member, ui, vm, now) }
            }
        }
    }
}

@Composable
private fun MemberRow(space: Space, member: Peer, ui: SpacesUi, vm: SpacesViewModel, now: Long) {
    val presence = presenceOf(member, ui.presence)
    val online = presence.online
    val label = ui.memberLabel(member)
    val actions = memberActions(space, member, ui)
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 20.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Offline members are dimmed, as in the PC's member pane.
        Avatar(member.deviceId, initials(ui.nameOf(member)), 36.dp, Modifier.alpha(if (online) 1f else 0.5f), dot = dotColor(presence, now), ring = Forge.Column)
        Column(Modifier.weight(1f).alpha(if (online) 1f else 0.6f)) {
            Text(
                label, color = if (ui.serverFeatures) roleColor(ui.memberColor(space, member)) else Forge.Text,
                fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            val line = if (ui.serverFeatures) ui.memberLine(member, now) else {
                val kind = if (member.kind == DeviceKind.PHONE) "Phone" else "PC"
                Messages.deviceKindLine(kind, member.deviceId == space.adminId)
            }
            line?.let { Text(it, color = Forge.Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        if (actions.isNotEmpty()) {
            Box {
                Box(
                    Modifier.size(44.dp).clickable(role = Role.Button) { menu = true }.semantics { contentDescription = Messages.memberMenu(label) },
                    contentAlignment = Alignment.Center,
                ) { Icon(ShellIcons.dots, contentDescription = null, tint = Forge.Muted) }
                DropdownMenu(menu, onDismissRequest = { menu = false }, containerColor = Forge.Surface) {
                    for (action in actions) {
                        DropdownMenuItem(
                            text = { Text(action.label, color = if (action == MemberAction.KICK || action == MemberAction.REMOVE) Forge.Danger else Forge.Text) },
                            onClick = {
                                menu = false
                                when (action) {
                                    MemberAction.MAKE_ADMIN -> vm.askMakeAdmin(space, member)
                                    MemberAction.KICK -> vm.askKick(space, member)
                                    MemberAction.REMOVE -> vm.askRemove(space, member)
                                    MemberAction.RESET_PIN -> vm.askResetPin(space, member)
                                }
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                        )
                    }
                }
            }
        }
    }
}
