package app.mjolnir.desktop.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.mjolnir.client.Messages
import app.mjolnir.client.Permissions
import app.mjolnir.client.Presence
import app.mjolnir.client.memberColor
import app.mjolnir.client.memberGroups
import app.mjolnir.client.memberLine
import app.mjolnir.client.presenceDisplay
import app.mjolnir.client.presenceOf
import app.mjolnir.desktop.ui.Forge
import app.mjolnir.desktop.ui.ForgeFonts
import app.mjolnir.desktop.ui.SpaceDialog
import app.mjolnir.desktop.ui.SpacesActions
import app.mjolnir.desktop.ui.memberLabel
import app.mjolnir.desktop.ui.roleColor
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.Space

val MEMBER_PANE_WIDTH = 240.dp

/** Below this window width the member pane (and Home's Active now) hides, so the conversation keeps its room. */
val WIDE_WINDOW = 1000.dp

/** Whether the side panes show: wanted, and the window at least [WIDE_WINDOW] wide. */
fun sidePaneShows(windowWidth: Dp, wanted: Boolean = true): Boolean = wanted && windowWidth >= WIDE_WINDOW

/** The window's width now (the scene's, in a test or an offscreen render). */
@Composable
internal fun windowWidth(): Dp = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() }

/** What the member pane may do to a member, for the viewer [selfId] of [server]. */
internal class MemberOptions(val server: Space, val selfId: String?, val servers: Boolean, val accounts: Boolean, val actions: SpacesActions, val onSpaceDialog: (SpaceDialog) -> Unit)

/**
 * The member pane (the DesktopServer artboard, spec section 1): a heading per role shown separately (`ADMIN — 1`,
 * `D&D — 1`), then `ONLINE — n` and `OFFLINE — n` ([memberGroups]); each person with their avatar and presence dot, the
 * name in their highest role's colour and `In voice: …`, `Away · active …` or `Last seen …`. Offline people are dimmed.
 * A click on someone the viewer may act on opens Make admin, Reset PIN, Kick or Remove (each asks first).
 */
@Composable
internal fun MemberPane(
    server: Space, presence: Map<String, Presence>, nicknameOf: (Peer) -> String, now: Long, roomName: (String) -> String?,
    options: MemberOptions,
) {
    Column(
        Modifier.width(MEMBER_PANE_WIDTH).fillMaxHeight().background(Forge.panel)
            .drawBehind { drawLine(Forge.border, Offset(0f, 0f), Offset(0f, size.height), 1.dp.toPx()) }
            .semantics { contentDescription = Messages.MEMBERS }
            .verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for ((i, group) in memberGroups(server, presence, nicknameOf).withIndex()) {
            ColumnHeading(group.title, Modifier.padding(start = 6.dp, end = 6.dp, top = if (i == 0) 0.dp else 12.dp, bottom = 4.dp))
            for (member in group.members) MemberRow(member, server, presence, nicknameOf, now, roomName, options)
        }
    }
}

@Composable
private fun MemberRow(
    member: Peer, server: Space, presence: Map<String, Presence>, nicknameOf: (Peer) -> String, now: Long,
    roomName: (String) -> String?, options: MemberOptions,
) {
    val p = presenceOf(member, presence)
    val shown = presenceDisplay(p, now)
    val online = p.online
    val name = nicknameOf(member)
    val entries = memberEntries(member, name, options)
    var open by remember(member.deviceId) { mutableStateOf(false) }
    Column {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 42.dp).clip(Forge.rowShape)
                .then(if (entries.isNotEmpty()) Modifier.semantics { role = Role.Button }.clickable { open = !open } else Modifier)
                .alpha(if (online) 1f else 0.55f).padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Avatar(member.deviceId, name, 32.dp, dot = dotColor(shown), ring = Forge.panel, offline = !online)
            Column(Modifier.weight(1f)) {
                val color = memberColor(server, member.deviceId)
                Text(
                    memberLabel(member, nicknameOf, options.accounts), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = shellText(14, if (color != null && online) roleColor(color) else Forge.text, ForgeFonts.inter600),
                )
                memberLine(p, now, roomName = roomName)?.let { Text(it, style = shellText(12, Forge.muted), maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
        }
        if (open && entries.isNotEmpty()) Column(
            Modifier.padding(start = 48.dp, bottom = 4.dp).fillMaxWidth().background(Forge.rail, RoundedCornerShape(10.dp))
                .border(1.dp, Forge.border, RoundedCornerShape(10.dp)).padding(4.dp)
                .semantics { contentDescription = Messages.memberMenu(name) },
        ) {
            for (e in entries) Text(
                e.label, style = shellText(13, if (e.danger) Forge.danger else Forge.text),
                modifier = Modifier.fillMaxWidth().heightIn(min = 36.dp).clip(RoundedCornerShape(6.dp))
                    .clickable(role = Role.Button) { open = false; e.onClick() }.padding(horizontal = 10.dp, vertical = 9.dp),
            )
        }
    }
}

/** What the viewer may do to [member]: the admin's Reset PIN (accounts) and Make admin; Kick with Kick members, or the admin's Remove before servers. */
private fun memberEntries(member: Peer, name: String, o: MemberOptions): List<MenuEntry> {
    val space = o.server
    val self = member.deviceId == o.selfId
    val isAdmin = space.adminId == o.selfId
    fun confirm(title: String, label: String, action: () -> Unit) = o.onSpaceDialog(SpaceDialog.Confirm(title, label, action))
    return buildList {
        if (self) return@buildList
        if (isAdmin && o.accounts) add(MenuEntry(Messages.RESET_PIN) { o.onSpaceDialog(SpaceDialog.ResetPin(space, member, name)) })
        if (isAdmin) add(MenuEntry(Messages.MAKE_ADMIN) { confirm(Messages.makeAdminConfirm(name, space.name), Messages.MAKE_ADMIN) { o.actions.onMakeAdmin(space, member) } })
        if (o.servers) {
            if (Permissions.canKick(space, o.selfId, member.deviceId)) add(MenuEntry(Messages.KICK, danger = true) { confirm(Messages.kickConfirm(name, space.name), Messages.KICK) { o.actions.onRemove(space, member) } })
        } else if (isAdmin) {
            add(MenuEntry(Messages.REMOVE, danger = true) { confirm(Messages.removeConfirm(name, space.name), Messages.REMOVE) { o.actions.onRemove(space, member) } })
        }
    }
}
