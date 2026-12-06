package app.mjolnir.desktop.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.mjolnir.client.ChannelMenuOpen
import app.mjolnir.client.ChannelMenuTarget
import app.mjolnir.client.Messages
import app.mjolnir.client.PinnedItem
import app.mjolnir.client.channelMenu
import app.mjolnir.client.channelMenuOpen
import app.mjolnir.client.pinnedItems
import app.mjolnir.client.withoutPinned
import app.mjolnir.client.Permissions
import app.mjolnir.client.ServerSettingsTab
import app.mjolnir.client.canManageRoom
import app.mjolnir.client.canTakeOver
import app.mjolnir.client.categoryTree
import app.mjolnir.client.chatSections
import app.mjolnir.client.lockedNote
import app.mjolnir.client.serverSettingsTabs
import app.mjolnir.desktop.ui.ChatsActions
import app.mjolnir.desktop.ui.ChatsUi
import app.mjolnir.desktop.ui.Forge
import app.mjolnir.desktop.ui.ForgeFonts
import app.mjolnir.desktop.ui.ForgeIcon
import app.mjolnir.desktop.ui.LockIcon
import app.mjolnir.desktop.ui.SpaceDialog
import app.mjolnir.desktop.ui.VoiceConnectedBar
import app.mjolnir.desktop.ui.VoiceNotice
import app.mjolnir.desktop.ui.VoiceRoomRow
import app.mjolnir.desktop.ui.VoiceRoomsSection
import app.mjolnir.protocol.ChatKind
import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.Permission
import app.mjolnir.protocol.Space
import app.mjolnir.protocol.VoiceRoom

val COLUMN_WIDTH = 248.dp

/** One entry of the ▾ menu. */
internal class MenuEntry(val label: String, val danger: Boolean = false, val onClick: () -> Unit)

/** What the server's ▾ menu and its invite icon open: the dialogs of the server view. */
internal class ServerOpeners(
    val onSpaceDialog: (SpaceDialog) -> Unit,
    /** *New chat…* (with the Channel choice where allowed); [categoryId] places a new channel in that category. */
    val onNewChat: (Space, categoryId: String?) -> Unit,
    val onNewRoom: (Space) -> Unit,
    val onManageRoom: (VoiceRoom) -> Unit,
    /** An item of the channel column's right-click menu was chosen ([channelMenuOpen]). */
    val onMenu: (Space, ChannelMenuOpen) -> Unit = { _, _ -> },
)

/** Who may invite to [server], and how: a link on a relay with servers, the admin's code before. */
internal fun canInviteTo(server: Space, selfId: String?, servers: Boolean): Boolean =
    if (servers) Permissions.can(server, Permission.CREATE_INVITES, selfId) else server.adminId == selfId

/** The ▾ menu of [server] for [selfId] (the spec's settings, invites, roles, leave), in order. */
internal fun serverMenu(server: Space, ui: ChatsUi, actions: ChatsActions, open: ServerOpeners): List<MenuEntry> {
    val self = ui.selfId
    val isAdmin = server.adminId == self
    fun confirm(title: String, label: String, action: () -> Unit) = open.onSpaceDialog(SpaceDialog.Confirm(title, label, action))
    return buildList {
        if (ui.servers && serverSettingsTabs(server, self).isNotEmpty()) add(MenuEntry(Messages.SERVER_SETTINGS) { open.onSpaceDialog(SpaceDialog.Settings(server)) })
        if (canInviteTo(server, self, ui.servers)) add(MenuEntry(Messages.INVITE_PEOPLE) { invite(server, ui, actions, open) })
        // A server holds text and voice channels only, made with Manage channels; an older relay's space still has New chat….
        if (!ui.servers) add(MenuEntry(Messages.NEW_CHAT_PC) { open.onNewChat(server, null) })
        else if (Permissions.canCreateChannels(server, self)) add(MenuEntry(Messages.NEW_TEXT_CHANNEL) { open.onNewChat(server, null) })
        if (ui.voice.supported && (!ui.servers || Permissions.canCreateChannels(server, self))) add(MenuEntry(Messages.NEW_VOICE_CHANNEL) { open.onNewRoom(server) })
        if (isAdmin) {
            add(MenuEntry(Messages.RENAME_SERVER) { open.onSpaceDialog(SpaceDialog.Rename(server)) })
            add(MenuEntry(Messages.DELETE_SERVER, danger = true) { confirm(Messages.deleteServerConfirm(server.name), Messages.DELETE_SERVER) { actions.spaces.onDelete(server) } })
        } else {
            if (canTakeOver(server)) add(MenuEntry(Messages.TAKE_OVER_AS_ADMIN) { confirm(Messages.takeOverConfirm(server.name), Messages.TAKE_OVER_AS_ADMIN) { actions.spaces.onTakeOver(server) } })
            add(MenuEntry(Messages.LEAVE_SERVER, danger = true) { confirm(Messages.leaveServerConfirm(server.name), Messages.LEAVE_SERVER) { actions.spaces.onLeave(server) } })
        }
    }
}

private fun invite(server: Space, ui: ChatsUi, actions: ChatsActions, open: ServerOpeners) {
    if (ui.servers) open.onSpaceDialog(SpaceDialog.Settings(server, ServerSettingsTab.INVITES))
    else { actions.spaces.onInvite(server); open.onSpaceDialog(SpaceDialog.InviteCode(server)) }
}

/**
 * The server's column (the DesktopServer artboard): the header (name ▾ and the invite icon), the server's notices and
 * chat approvals, the categories with their `#` channels and voice rooms (or, before servers, Channels, Private chats
 * and Voice), the invitations to its chats, then the "Voice connected" bar and the user panel.
 */
@Composable
internal fun ChannelColumn(server: Space, ui: ChatsUi, actions: ChatsActions, open: ServerOpeners, menuOpen: Boolean, onMenu: (Boolean) -> Unit) {
    Box(Modifier.width(COLUMN_WIDTH).fillMaxHeight().background(Forge.panel)) {
        Column(Modifier.fillMaxWidth().fillMaxHeight()) {
            ServerHeader(server, ui, actions, open, menuOpen, onMenu)
            ui.spaceNotice?.let { ColumnNotice(it, Forge.error, actions.spaces.onDismissNotice) }
            if (ui.accounts) for (n in server.notices.filter { it.kind == "pin_reset" }) {
                Text(Messages.pinResetNotice(n.adminName, n.personName), style = shellText(12, Forge.accent), modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp))
            }
            val ids = ui.chats.filter { it.spaceId == server.id }.mapTo(HashSet()) { it.id }
            for (invite in ui.invites.filter { it.state == app.mjolnir.protocol.InviteState.PENDING_APPROVAL && it.chatId in ids }) {
                app.mjolnir.desktop.ui.ApprovalCard(invite, ui.nicknameOf, actions)
            }
            val menu = remember(server.id) { ChannelMenuState() }
            // On a relay with servers, a right-click on a row, a heading or the empty space opens the channel menu.
            Box(Modifier.weight(1f).fillMaxWidth().testTag(CHANNEL_LIST_TAG).then(if (ui.servers) Modifier.channelMenuArea(menu) else Modifier)) {
                LazyColumn(Modifier.fillMaxSize().padding(horizontal = 8.dp), contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 10.dp)) {
                    channelItems(server, ui, actions, open, menu)
                }
                menu.open?.let { (target, at) ->
                    val items = channelMenu(target, server, ui.selfId, ui.voice.supported, ui.pinsAvailable, isPinned(ui, server, target))
                    if (items.isEmpty()) LaunchedEffect(target, at) { menu.open = null }
                    else ChannelContextMenu(items, at, onClose = { menu.open = null }) { item ->
                        menu.open = null
                        channelMenuOpen(item, target, server)?.let { open.onMenu(server, it) }
                    }
                }
            }
            for (invite in ui.invites.filter { it.state == app.mjolnir.protocol.InviteState.APPROVED && invitationServer(it, ui) == server.id }) {
                app.mjolnir.desktop.ui.InvitationCard(invite, actions)
            }
            ui.voice.notice?.let { VoiceNotice(it, actions.voice.onDismissNotice) }
            VoiceConnectedBar(ui.voice, ui.voice.activeRoom?.let { r -> spaceName(ui, r.spaceId) }, actions.voice)
            UserPanel(ui.profile, ui.voice.active, onMute = actions.voice.onMute, onDeafen = actions.voice.onDeafen, onSettings = actions.voice.onVoiceSettings, joined = ui.voice.active != null)
        }
        if (menuOpen) ServerMenu(serverMenu(server, ui, actions, open), onClose = { onMenu(false) })
    }
}

/** The server an invitation is for: its chat's server when the chat is listed, else the server of that name. */
internal fun invitationServer(invite: app.mjolnir.protocol.ChatInvite, ui: ChatsUi): String? =
    ui.chats.firstOrNull { it.id == invite.chatId }?.spaceId
        ?: (ui.spaces + ui.voice.spaces).firstOrNull { it.name == invite.spaceName }?.id
        ?: ui.chats.firstOrNull { it.spaceName == invite.spaceName && !app.mjolnir.client.isDirect(it) }?.spaceId

/** The name of server [id] as listed anywhere in [ui]. */
internal fun spaceName(ui: ChatsUi, id: String): String? =
    (ui.spaces + ui.voice.spaces).firstOrNull { it.id == id }?.name ?: ui.chats.firstOrNull { it.spaceId == id }?.spaceName

@Composable
private fun ServerHeader(server: Space, ui: ChatsUi, actions: ChatsActions, open: ServerOpeners, menuOpen: Boolean, onMenu: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(52.dp).drawBehind { drawLine(Forge.border, Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx()) }
            .padding(start = 8.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).heightIn(min = 44.dp).clip(Forge.buttonShape)
                .semantics(mergeDescendants = true) { contentDescription = Messages.SERVER_MENU; role = Role.Button }
                .clickable { onMenu(!menuOpen) }.padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(server.name, Modifier.weight(1f, fill = false), style = shellText(16, family = ForgeFonts.grotesk700), maxLines = 1, overflow = TextOverflow.Ellipsis)
            ForgeIcon(ShellIcons.chevronDown, Forge.text, 14.dp)
        }
        if (canInviteTo(server, ui.selfId, ui.servers)) IconButton(ShellIcons.invite, Messages.INVITE_PEOPLE, onClick = { invite(server, ui, actions, open) }, width = 44.dp)
    }
}

/** The ▾ menu, under the header, over the channel list; a click outside closes it. */
@Composable
private fun ServerMenu(entries: List<MenuEntry>, onClose: () -> Unit) {
    Box(
        Modifier.fillMaxWidth().fillMaxHeight().clickable(
            interactionSource = androidx.compose.runtime.remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
            indication = null, onClick = onClose,
        ),
    ) {
        Column(
            Modifier.padding(start = 8.dp, end = 8.dp, top = 50.dp).fillMaxWidth().background(Forge.rail, RoundedCornerShape(10.dp))
                .border(1.dp, Forge.border, RoundedCornerShape(10.dp)).padding(6.dp),
        ) {
            for (e in entries) {
                Text(
                    e.label, style = shellText(13, if (e.danger) Forge.danger else Forge.text),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 36.dp).clip(RoundedCornerShape(6.dp))
                        .clickable(role = Role.Button) { onClose(); e.onClick() }.padding(horizontal = 10.dp, vertical = 9.dp),
                )
            }
        }
    }
}

@Composable
internal fun ColumnNotice(text: String, color: Color, onDismiss: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f), style = shellText(12, color))
        IconButton(ShellIcons.cross, Messages.DISMISS, onClick = onDismiss, iconSize = 12.dp, visual = 36.dp)
    }
}

/** Whether [target] (a channel or voice channel) is in this person's Pinned group of [server]. */
private fun isPinned(ui: ChatsUi, server: Space, target: ChannelMenuTarget): Boolean = when (target) {
    is ChannelMenuTarget.Channel -> target.chat.id in ui.pins[server.id].orEmpty()
    is ChannelMenuTarget.Room -> target.room.id in ui.pins[server.id].orEmpty()
    else -> false
}

/**
 * The list's rows: this person's Pinned group (in pin order), then each category (collapsible, its lock and "+") with its
 * channels then voice rooms (pinned ones leave their category), then *New channel*; flat sections before servers.
 */
private fun LazyListScope.channelItems(server: Space, ui: ChatsUi, actions: ChatsActions, open: ServerOpeners, menu: ChannelMenuState) {
    val chats = ui.chats.filter { it.spaceId == server.id && !app.mjolnir.client.isDirect(it) }
    val rooms = if (ui.voice.supported) ui.voice.rooms[server.id].orEmpty() else emptyList()
    val canManage = { r: VoiceRoom -> r.creatorId == ui.selfId || server.adminId == ui.selfId || canManageRoom(r, ui.selfId, server) }
    if (ui.servers && server.categories.isNotEmpty()) {
        val canCreate = Permissions.canCreateChannels(server, ui.selfId)
        val categoryOf = server.categories.associateBy { it.id }
        val pinned = pinnedItems(ui.pins[server.id].orEmpty(), chats, rooms)
        if (pinned.isNotEmpty()) {
            item(key = "pinned") {
                Text(
                    Messages.PINNED.uppercase(), style = shellText(11, Forge.muted, ForgeFonts.inter600).copy(letterSpacing = 1.sp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 32.dp).padding(start = 6.dp, top = 10.dp),
                )
            }
            for (p in pinned) when (p) {
                is PinnedItem.Channel -> item(key = "pinned-${p.id}") {
                    val chat = p.chat
                    Box(Modifier.channelMenuTarget(menu, ChannelMenuTarget.Channel(chat))) {
                        ChannelRow(chat, ui, actions, lockNote = (chat.access ?: categoryOf[chat.categoryId]?.access)?.let { lockedNote(server, it) })
                    }
                }
                is PinnedItem.Room -> item(key = "pinned-room-${p.id}") {
                    val room = p.room
                    Box(Modifier.channelMenuTarget(menu, ChannelMenuTarget.Room(room))) {
                        VoiceRoomRow(room, ui.voice, ui.nicknameOf, actions.voice, canManage(room), open.onManageRoom, lockNote = (room.access ?: categoryOf[room.categoryId]?.access)?.let { lockedNote(server, it) }, selfId = ui.selfId)
                    }
                }
            }
        }
        val tree = categoryTree(server, chats, rooms)
        for (group in withoutPinned(tree, pinned.mapTo(HashSet()) { it.id })) {
            val category = group.category
            val collapsed = category != null && category.id in ui.collapsedCategories
            // Delete category is offered only for one that holds nothing (pinned items still count: they are in it).
            val holdsNothing = tree.firstOrNull { it.category?.id == category?.id }?.let { it.chats.isEmpty() && it.rooms.isEmpty() } ?: true
            if (category != null) item(key = "category-${category.id}") {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(Forge.rowShape).channelMenuTarget(menu, ChannelMenuTarget.Category(category, holdsNothing))
                        .clickable(role = Role.Button) { actions.onToggleCategory(category.id) }
                        .padding(start = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            (if (collapsed) "› " else "▾ ") + category.name.uppercase(), Modifier.weight(1f, fill = false),
                            style = shellText(11, Forge.muted, ForgeFonts.inter600).copy(letterSpacing = 1.sp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        category.access?.let { LockIcon(lockedNote(server, it)) }
                    }
                    if (canCreate) IconButton(ShellIcons.plus, Messages.addChannelTo(category.name), onClick = { open.onNewChat(server, category.id) }, iconSize = 13.dp, visual = 32.dp)
                }
            }
            if (collapsed) continue
            items(group.chats, key = { it.id }) { chat ->
                Box(Modifier.channelMenuTarget(menu, ChannelMenuTarget.Channel(chat))) {
                    ChannelRow(chat, ui, actions, lockNote = (chat.access ?: category?.access)?.let { lockedNote(server, it) })
                }
            }
            items(group.rooms, key = { "room-${it.id}" }) { room ->
                Box(Modifier.channelMenuTarget(menu, ChannelMenuTarget.Room(room))) {
                    VoiceRoomRow(room, ui.voice, ui.nicknameOf, actions.voice, canManage(room), open.onManageRoom, lockNote = (room.access ?: category?.access)?.let { lockedNote(server, it) }, selfId = ui.selfId)
                }
            }
        }
        // Item 1: one way in, the New channel dialog (Text channel first), in the last category, the one it sits under.
        if (canCreate) item(key = "new-channel") {
            NewChannelLink { open.onNewChat(server, server.categories.maxByOrNull { it.position }?.id) }
        }
        return
    }
    // Before servers (protocol 2, device mode): Channels, Private chats, Voice.
    val sections = chatSections(chats)
    for ((label, rows) in listOf(Messages.CHANNELS to sections.channels, Messages.PRIVATE_CHATS to sections.privateChats)) {
        if (rows.isEmpty()) continue
        item(key = "label-$label") { Text(label, style = shellText(12, Forge.muted, ForgeFonts.inter600), modifier = Modifier.padding(start = 6.dp, top = 8.dp, bottom = 2.dp)) }
        items(rows, key = { it.id }) { chat -> ChannelRow(chat, ui, actions, lockNote = null) }
    }
    if (ui.voice.supported) item(key = "voice") {
        Column { VoiceRoomsSection(server.id, ui.voice, ui.nicknameOf, actions.voice, onNewRoom = { open.onNewRoom(server) }, canManage = canManage, onManage = open.onManageRoom, selfId = ui.selfId) }
    }
}

/**
 * A channel (`# name`) or private chat: bold with a white dot while unread, muted once read; an `@` for an unread mention;
 * its lock; *Muted*; *admin view* for a chat the admin sees without being in it.
 */
@Composable
internal fun ChannelRow(chat: ChatSummary, ui: ChatsUi, actions: ChatsActions, lockNote: String?) {
    val selected = chat.id == ui.selectedId
    val unread = (ui.unread[chat.id] ?: 0) > 0
    val bright = selected || (unread && !chat.muted)
    val ink = if (bright) Forge.text else Forge.muted
    Row(
        Modifier.fillMaxWidth().heightIn(min = 34.dp).clip(Forge.rowShape).background(if (selected) Forge.selected else Color.Transparent, Forge.rowShape)
            .clickable(role = Role.Button) { actions.onSelect(chat.id) }.padding(start = 10.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val title = ui.titleOf(chat)
        val text = buildAnnotatedString {
            if (chat.kind == ChatKind.OPEN && title.startsWith("# ")) {
                withStyle(SpanStyle(color = Forge.muted, fontSize = 17.sp)) { append("#") }
                append(" ")
                append(title.removePrefix("# "))
            } else append(title)
        }
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(text, Modifier.weight(1f, fill = false), style = shellText(14, ink, if (bright) ForgeFonts.inter600 else ForgeFonts.inter400), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (lockNote != null) LockIcon(lockNote)
            if (chat.muted) Text(Messages.MUTED, style = shellText(11, Forge.muted), maxLines = 1)
            if (!chat.member) Text(
                Messages.ADMIN_VIEW, style = shellText(11, Forge.muted), maxLines = 1,
                modifier = Modifier.border(1.dp, Forge.dashed, RoundedCornerShape(6.dp)).padding(horizontal = 5.dp),
            )
        }
        if (chat.id in ui.unreadMentions) Text("@", style = shellText(13, Forge.accent, ForgeFonts.inter600), modifier = Modifier.semantics { contentDescription = "Unread mention" })
        if (unread) Box(Modifier.size(8.dp).background(if (chat.muted) Forge.muted else Forge.text, CircleShape).semantics { contentDescription = Messages.UNREAD })
    }
}
