package app.mjolnir.android.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.mjolnir.android.ui.AddServerDialog
import app.mjolnir.android.ui.ApprovalCard
import app.mjolnir.android.ui.ChannelEditDialogs
import app.mjolnir.android.ui.ChatRow
import app.mjolnir.android.ui.ChatViewModel
import app.mjolnir.android.ui.Forge
import app.mjolnir.android.ui.FriendsViewModel
import app.mjolnir.android.ui.InvitationCard
import app.mjolnir.android.ui.JoinServerDialog
import app.mjolnir.android.ui.LockIcon
import app.mjolnir.android.ui.MicPromptBar
import app.mjolnir.android.ui.NewChatDialog
import app.mjolnir.android.ui.NewVoiceRoomDialog
import app.mjolnir.android.ui.NoticeBar
import app.mjolnir.android.ui.PhoneVoiceActions
import app.mjolnir.android.ui.PhoneVoiceUi
import app.mjolnir.android.ui.ServerDialogsHost
import app.mjolnir.android.ui.ServerItem
import app.mjolnir.android.ui.ServerNameDialog
import app.mjolnir.android.ui.ServerSettingsScreen
import app.mjolnir.android.ui.ServerSettingsViewModel
import app.mjolnir.android.ui.SpaceGrotesk
import app.mjolnir.android.ui.SpacesViewModel
import app.mjolnir.android.ui.VoiceRoomDialog
import app.mjolnir.android.ui.VoiceRoomRow
import app.mjolnir.android.ui.VoiceViewModel
import app.mjolnir.android.ui.serverItems
import app.mjolnir.client.ChannelMenuItem
import app.mjolnir.client.ChannelMenuOpen
import app.mjolnir.client.ChannelMenuTarget
import app.mjolnir.client.Messages
import app.mjolnir.client.NewChannelKind
import app.mjolnir.client.channelMenu
import app.mjolnir.client.channelMenuOpen
import app.mjolnir.client.ServerSettingsTab
import app.mjolnir.protocol.ChatKind
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.Space

/**
 * The Servers tab per the PhoneServer artboard: the rail (Home with friends, the servers, "+") beside the selected
 * server's column (its name with the menu, Invite people, the categories with their channels and voice rooms, and
 * *Members · n online*). Every server action the old Spaces screen had is in the menu or the member sheet; Server
 * settings opens over the tab.
 */
@Composable
fun ServersScreen(
    chatVm: ChatViewModel, spacesVm: SpacesViewModel, modifier: Modifier = Modifier,
    voiceVm: VoiceViewModel? = null, friendsVm: FriendsViewModel? = null, settingsVm: ServerSettingsViewModel? = null,
    /** The rail's Home: the Messages tab. */
    onHome: () -> Unit = {},
    /** Opens the voice screen. */
    onOpenVoice: () -> Unit = {},
    /** The app's page in the system settings (a refused microphone). */
    onOpenAppSettings: () -> Unit = {},
    /** You → Voice settings. */
    onVoiceSettings: () -> Unit = {},
    /** A server whose Invite people was asked for elsewhere (the voice screen); [onInviteHandled] once it opened. */
    inviteRequest: String? = null, onInviteHandled: () -> Unit = {},
) {
    val list by chatVm.list.collectAsState()
    val chatSpaces by chatVm.spaces.collectAsState()
    val spacesUi by spacesVm.state.collectAsState()
    val chosen by chatVm.selectedServer.collectAsState()
    val notice by chatVm.notice.collectAsState()
    val names by chatVm.nicknameMap.collectAsState()
    val friendFeatures by chatVm.friendFeatures.collectAsState()
    val voice = voiceVm?.ui?.collectAsState()?.value ?: PhoneVoiceUi()
    val pending = friendsVm?.ui?.collectAsState()?.value?.pendingCount ?: 0
    LaunchedEffect(Unit) { chatVm.refresh(); spacesVm.refresh() }
    // A server joined, created, left or deleted: its chats follow at once.
    LaunchedEffect(spacesUi.spaces.map { it.id }.toSet()) { chatVm.refresh() }

    // The management list first (admins, members, notices), then any the chat side knows that it doesn't yet.
    val spaces = (spacesUi.spaces + chatSpaces + voice.spaces).distinctBy { it.id }
    val selectedId = pickServer(spaces, chosen)
    val space = spaces.firstOrNull { it.id == selectedId }

    var settingsFor by rememberSaveable { mutableStateOf<String?>(null) }
    var settingsTab by rememberSaveable { mutableStateOf<ServerSettingsTab?>(null) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var creating by rememberSaveable { mutableStateOf(false) }
    var joining by rememberSaveable { mutableStateOf(false) }
    var renamingId by rememberSaveable { mutableStateOf<String?>(null) }
    var newChatIn by rememberSaveable { mutableStateOf<String?>(null) }
    var newChannelVoice by rememberSaveable { mutableStateOf(false) } // the New channel dialog opens on Voice channel
    var newChannelCategory by rememberSaveable { mutableStateOf<String?>(null) } // where it goes (null: the relay's first)
    var menuFor by remember { mutableStateOf<ChannelMenuTarget?>(null) } // a long-press: the channel menu
    var editing by remember { mutableStateOf<Pair<String, ChannelMenuOpen>?>(null) } // the menu's New category / Edit dialogs
    var newRoomIn by rememberSaveable { mutableStateOf<String?>(null) }
    var managing by rememberSaveable { mutableStateOf<String?>(null) }
    var membersOpen by rememberSaveable { mutableStateOf(false) }

    fun invite(s: Space) {
        if (spacesUi.canInviteByLink(s)) { settingsTab = ServerSettingsTab.INVITES; settingsFor = s.id } else spacesVm.invite(s.id)
    }
    LaunchedEffect(inviteRequest, spaces.size) {
        val id = inviteRequest ?: return@LaunchedEffect
        spaces.firstOrNull { it.id == id }?.let { chatVm.selectServer(it.id); invite(it); onInviteHandled() }
    }

    val openSettings = settingsFor
    if (openSettings != null && settingsVm != null && spacesUi.serverFeatures) {
        ServerSettingsScreen(settingsVm, openSettings, settingsTab, onBack = { settingsFor = null; settingsVm.close(); spacesVm.refresh() }, modifier)
        return
    }

    // The server on screen: this person's pins there, read fresh (another device may have changed them meanwhile).
    LaunchedEffect(selectedId, spacesUi.serverFeatures) { val id = selectedId; if (id != null && spacesUi.serverFeatures) chatVm.refreshPins(id) }

    val voiceActions = voiceVm?.let { v ->
        PhoneVoiceActions(
            onJoin = v::join, onLeave = v::leave, onMute = v::setMuted, onTalking = v::setTalking, onOpenMic = v::setOpenMic,
            onNewRoom = { newRoomIn = it }, onManage = { managing = it.id }, onDismissNotice = v::dismissNotice,
            onDismissMicPrompt = v::dismissMicPrompt, onOpenSettings = { v.dismissMicPrompt(); onOpenAppSettings() },
            onVoiceSettings = onVoiceSettings, onOpen = onOpenVoice, onDeafen = v::setDeafened,
        )
    } ?: PhoneVoiceActions()
    val nameOf: (Peer) -> String = { p -> names[p.deviceId] ?: p.name }

    Row(modifier.fillMaxSize().background(Forge.Background)) {
        ServerRail(
            serverRail(spaces, list, selectedId, friendFeatures, pending),
            onHome = onHome, onServer = chatVm::selectServer, onAdd = { adding = true },
        )
        Column(
            Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(topStart = 16.dp)).background(Forge.Column),
        ) {
            if (space == null) {
                NoServers(onCreate = { creating = true }, onJoin = { spacesVm.dismissJoin(); joining = true })
                return@Column
            }
            val actions = serverActions(space, spacesUi, chatVm.canCreateChannels(space.id), voice.supported)
            ServerHeader(
                space.name, actions,
                onAction = { action ->
                    when (action) {
                        ServerAction.SETTINGS -> { settingsTab = null; settingsFor = space.id }
                        ServerAction.INVITE -> invite(space)
                        ServerAction.NEW_CHAT, ServerAction.NEW_TEXT_CHANNEL -> { newChannelVoice = false; newChatIn = space.id }
                        ServerAction.NEW_VOICE_CHANNEL -> if (spacesUi.serverFeatures) { newChannelVoice = true; newChatIn = space.id } else newRoomIn = space.id
                        ServerAction.RENAME -> renamingId = space.id
                        ServerAction.DELETE -> spacesVm.askDelete(space)
                        ServerAction.LEAVE -> spacesVm.askLeave(space)
                        ServerAction.TAKE_OVER -> spacesVm.askTakeOver(space)
                    }
                },
                onInvite = if (ServerAction.INVITE in actions) ({ invite(space) }) else null,
            )
            notice?.let { NoticeBar(it, chatVm::dismissNotice) }
            spacesUi.notice?.let { NoticeBar(it, spacesVm::dismissNotice) }
            voice.notice?.let { NoticeBar(it, voiceActions.onDismissNotice) }
            voice.micPrompt?.let { MicPromptBar(it, voiceActions.onOpenSettings, voiceActions.onDismissMicPrompt) }
            ChannelList(
                space, list, spacesUi.pinResetNotices(space), voice, voiceActions, nameOf, chatVm,
                knownNames = spaces.mapTo(HashSet()) { it.name },
                membersTitle = spacesUi.membersTitle(space), onMembers = { membersOpen = true },
                onNewRoom = { if (spacesUi.serverFeatures) { newChannelVoice = true; newChannelCategory = null; newChatIn = space.id } else newRoomIn = space.id },
                // Item 1: one way in, the New channel dialog (Text channel first), in the last category, the one it sits under.
                onNewChannel = { newChannelVoice = false; newChannelCategory = space.categories.maxByOrNull { it.position }?.id; newChatIn = space.id },
                onMenu = if (spacesUi.serverFeatures) ({ target -> menuFor = target }) else null,
            )
            menuFor?.let { target ->
                val items = channelMenu(target, space, chatVm.selfIdNow(), voice.supported, list.pinsAvailable, isPinned(list, space.id, target))
                if (items.isEmpty()) LaunchedEffect(target) { menuFor = null }
                else ChannelMenuSheet(items, onDismiss = { menuFor = null }) { item ->
                    menuFor = null
                    when (val picked = channelMenuOpen(item, target, space)) {
                        null -> {}
                        is ChannelMenuOpen.NewChannel -> {
                            newChannelVoice = picked.kind == NewChannelKind.VOICE; newChannelCategory = picked.categoryId; newChatIn = space.id
                        }
                        ChannelMenuOpen.Invite -> invite(space)
                        is ChannelMenuOpen.Pin -> chatVm.pin(space.id, picked.itemId)
                        is ChannelMenuOpen.Unpin -> chatVm.unpin(space.id, picked.itemId)
                        else -> { settingsVm?.open(space.id); editing = space.id to picked }
                    }
                }
            }
        }
    }

    ServerDialogsHost(spacesVm, spacesUi)
    if (adding) AddServerDialog(
        onCreate = { adding = false; creating = true }, onJoin = { adding = false; spacesVm.dismissJoin(); joining = true }, onClose = { adding = false },
    )
    if (creating) ServerNameDialog(Messages.CREATE_A_SERVER, "", "Create", onCancel = { creating = false }) { spacesVm.create(it); creating = false }
    if (joining) JoinServerDialog(spacesUi.join, spacesUi.serverFeatures, onJoin = spacesVm::join, onClose = { spacesVm.dismissJoin(); joining = false })
    renamingId?.let { id ->
        val s = spaces.find { it.id == id }
        if (s == null) LaunchedEffect(id) { renamingId = null }
        else ServerNameDialog(Messages.RENAME_SERVER, s.name, "Save", onCancel = { renamingId = null }) { spacesVm.rename(id, it); renamingId = null }
    }
    newChatIn?.let { id ->
        val s = spaces.filter { it.id == id }
        val category = newChannelCategory
        NewChatDialog(
            s, onCreate = { sp, name, channel -> if (channel) chatVm.createChannel(sp, name, category) else chatVm.createChat(sp, name); newChatIn = null },
            canMakeChannel = { chatVm.canCreateChannels(it.id) }, onClose = { newChatIn = null },
            channelsOnly = spacesUi.serverFeatures, voiceFirst = newChannelVoice, category = category,
            onCreateVoice = if (voice.supported && voiceVm != null) ({ sp, name ->
                voiceVm.createRoom(sp.id, name) { room -> if (category != null && room.categoryId != category) chatVm.placeRoom(room.id, category) }
                newChatIn = null
            }) else null,
        )
    }
    editing?.let { (id, picked) ->
        val close = { editing = null; settingsVm?.close(); spacesVm.refresh() }
        if (settingsVm == null) LaunchedEffect(id) { editing = null }
        else ChannelEditDialogs(picked, settingsVm, onClose = close)
    }
    newRoomIn?.let { id ->
        NewVoiceRoomDialog(spaces.firstOrNull { it.id == id }?.name.orEmpty(), onCreate = { name -> voiceVm?.createRoom(id, name); newRoomIn = null }, onClose = { newRoomIn = null })
    }
    managing?.let { id ->
        val room = voice.rooms.values.firstNotNullOfOrNull { rooms -> rooms.find { it.id == id } }
        if (room == null) LaunchedEffect(id) { managing = null } // deleted meanwhile
        else VoiceRoomDialog(room, onRename = { voiceVm?.renameRoom(room, it) }, onDelete = { voiceVm?.deleteRoom(room) }, onClose = { managing = null })
    }
    if (membersOpen && space != null) MembersSheet(space, spacesUi, spacesVm, onDismiss = { membersOpen = false })
}

/** The 72 dp rail: Home with its badge, a divider, each server (a pill by the selected one), "+". */
@Composable
private fun ServerRail(entries: List<RailEntry>, onHome: () -> Unit, onServer: (String) -> Unit, onAdd: () -> Unit) {
    Column(
        Modifier.width(72.dp).fillMaxHeight().background(Forge.Rail).verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        for (entry in entries) {
            when (entry) {
                is RailEntry.Home -> {
                    Box(Modifier.size(48.dp)) {
                        Box(
                            Modifier.matchParentSize().semantics {
                                contentDescription = if (entry.badge > 0) "${Messages.HOME_RAIL}, ${entry.badge} unread" else Messages.HOME_RAIL
                            }.clip(RoundedCornerShape(16.dp)).background(Forge.Surface).clickable(role = Role.Button, onClick = onHome),
                            contentAlignment = Alignment.Center,
                        ) { Icon(ShellIcons.chat, contentDescription = null, tint = Forge.Text, modifier = Modifier.size(22.dp)) }
                        if (entry.badge > 0) CountBadge(entry.badge, Modifier.align(Alignment.BottomEnd).offset(4.dp, 4.dp), ring = Forge.Rail)
                    }
                    Box(Modifier.width(32.dp).height(2.dp).background(Forge.Border, RoundedCornerShape(1.dp)))
                }
                is RailEntry.Server -> Box(Modifier.width(72.dp), contentAlignment = Alignment.Center) {
                    if (entry.selected || entry.unread > 0) {
                        Box(
                            Modifier.align(Alignment.CenterStart).width(4.dp).height(if (entry.selected) 36.dp else 8.dp)
                                .background(Forge.Text, RoundedCornerShape(topEnd = 4.dp, bottomEnd = 4.dp)),
                        )
                    }
                    val (fill, ink) = avatarColors(entry.id)
                    Box(
                        Modifier.size(48.dp).semantics { contentDescription = entry.description }
                            .clip(if (entry.selected) RoundedCornerShape(14.dp) else CircleShape)
                            .background(if (entry.selected) Forge.Accent else fill)
                            .clickable(role = Role.Tab) { onServer(entry.id) },
                        contentAlignment = Alignment.Center,
                    ) { ServerInitials(entry.initials, if (entry.selected) Forge.OnAccent else ink) }
                    if (entry.unread > 0) CountBadge(entry.unread, Modifier.align(Alignment.BottomEnd).offset((-8).dp, 4.dp), ring = Forge.Rail)
                }
                RailEntry.Add -> Box(
                    Modifier.size(48.dp).clip(CircleShape).background(Forge.Surface)
                        .drawBehind {
                            drawRoundRect(
                                Forge.Dashed, cornerRadius = CornerRadius(size.width / 2),
                                style = Stroke(1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()))),
                            )
                        }
                        .clickable(role = Role.Button, onClick = onAdd).semantics { contentDescription = Messages.ADD_OR_JOIN_A_SERVER },
                    contentAlignment = Alignment.Center,
                ) { Icon(ShellIcons.plus, contentDescription = null, tint = Forge.Online, modifier = Modifier.size(20.dp)) }
            }
        }
    }
}

/** The column's header: the server's name with its chevron (the server menu) and the round Invite people button. */
@Composable
private fun ServerHeader(name: String, actions: List<ServerAction>, onAction: (ServerAction) -> Unit, onInvite: (() -> Unit)?) {
    var menu by rememberSaveable { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 18.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) {
            Row(
                Modifier.heightIn(min = 44.dp).clickable(role = Role.Button) { menu = true }.semantics { contentDescription = "$name, ${Messages.SERVER_MENU}" },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(name, fontFamily = SpaceGrotesk, fontWeight = FontWeight.Bold, fontSize = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                Icon(if (menu) ShellIcons.chevronDown else ShellIcons.chevronRight, contentDescription = null, tint = Forge.Text, modifier = Modifier.size(16.dp))
            }
            DropdownMenu(menu, onDismissRequest = { menu = false }, containerColor = Forge.Surface) {
                for (action in actions) {
                    DropdownMenuItem(
                        text = { Text(action.label, color = if (action == ServerAction.DELETE || action == ServerAction.LEAVE) Forge.Danger else Forge.Text) },
                        onClick = { menu = false; onAction(action) }, modifier = Modifier.heightIn(min = 48.dp),
                    )
                }
            }
        }
        if (onInvite != null) RoundIconButton(ShellIcons.invite, Messages.INVITE_PEOPLE, onInvite)
    }
}

/** No server yet: the line and the two ways in. */
@Composable
private fun NoServers(onCreate: () -> Unit, onJoin: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(Messages.SERVERS, fontFamily = SpaceGrotesk, fontWeight = FontWeight.Bold, fontSize = 18.sp)
        Text(Messages.NO_SERVERS_YET, color = Forge.Muted)
        Button(onClick = onCreate, shape = app.mjolnir.android.ui.ButtonShape, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.CREATE_A_SERVER) }
        OutlinedButton(onClick = onJoin, shape = app.mjolnir.android.ui.ButtonShape, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.JOIN_A_SERVER) }
    }
}

/**
 * The selected server's channels: approvals and invitations for it (and any whose server isn't listed), the admins'
 * notices, then per category its channels and voice rooms (a relay with servers), else Channels, Private chats and Voice;
 * *New voice room* where allowed, and *Members · n online*.
 */
@Composable
private fun ChannelList(
    space: Space, list: app.mjolnir.android.ui.ChatListUi, notices: List<String>, voice: PhoneVoiceUi, actions: PhoneVoiceActions,
    nameOf: (Peer) -> String, chatVm: ChatViewModel, knownNames: Set<String>, membersTitle: String, onMembers: () -> Unit, onNewRoom: () -> Unit,
    onNewChannel: () -> Unit = onNewRoom,
    /** A long-press on a row, a heading or the empty space (a relay with servers): the channel menu. */
    onMenu: ((ChannelMenuTarget) -> Unit)? = null,
) {
    val group = list.groups.firstOrNull { it.spaceId == space.id }
    val rows = group?.let { it.channels + it.privateChats }.orEmpty()
    val rooms = if (voice.supported) voice.rooms[space.id].orEmpty() else emptyList()
    val server = list.servers[space.id]
    fun mine(name: String) = name == space.name || name !in knownNames
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 8.dp)) {
        for (n in notices) item(key = "notice-$n") { Text(n, color = Forge.Accent, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp)) }
        for (invite in list.approvals.filter { mine(it.spaceName) }) item(key = "approve-${invite.id}") { ApprovalCard(invite, nameOf, chatVm::approve, chatVm::deny) }
        for (invite in list.invitations.filter { mine(it.spaceName) }) item(key = "invite-${invite.id}") { InvitationCard(invite, chatVm::join, chatVm::decline) }
        if (server != null) {
            for (entry in serverItems(server, rows, rooms, list.collapsed, list.pins[space.id].orEmpty())) {
                val hold = onMenu?.let { m -> menuTarget(entry)?.let { t -> { m(t) } } }
                when (entry) {
                    ServerItem.PinnedHeading -> item(key = "pinned") { Heading(Messages.PINNED) }
                    is ServerItem.Heading -> item(key = "category-${entry.category.id}") { CategoryHeading(entry, chatVm::toggleCategory, hold) }
                    is ServerItem.Chat -> item(key = (if (entry.pinned) "pinned-" else "") + entry.row.chat.id) { ChannelRow(entry.row, entry.lockNote, hold) { chatVm.open(entry.row.chat.id) } }
                    is ServerItem.Room -> item(key = (if (entry.pinned) "pinned-room-" else "room-") + entry.room.id) { VoiceRoomRow(entry.room, voice, nameOf, actions, entry.lockNote, hold) }
                }
            }
        } else {
            if (group != null && group.channels.isNotEmpty()) {
                item(key = "channels") { Heading(Messages.CHANNELS) }
                for (row in group.channels) item(key = row.chat.id) { ChannelRow(row, null) { chatVm.open(row.chat.id) } }
            }
            if (group != null && group.privateChats.isNotEmpty()) {
                item(key = "private") { Heading(Messages.PRIVATE_CHATS) }
                for (row in group.privateChats) item(key = row.chat.id) { ChannelRow(row, null) { chatVm.open(row.chat.id) } }
            }
            if (rooms.isNotEmpty()) {
                item(key = "voice") { Heading(Messages.VOICE) }
                for (room in rooms) item(key = "room-${room.id}") { VoiceRoomRow(room, voice, nameOf, actions) }
            }
        }
        if (rows.isEmpty() && rooms.isEmpty()) item(key = "empty") {
            Text(if (server != null) Messages.noChannelsYet(space.id in list.canCreateIn) else Messages.noChatsYet(Messages.NEW_CHAT_PHONE), color = Forge.Muted, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 6.dp, vertical = 8.dp))
        }
        if (server != null && space.id in list.canCreateIn) item(key = "new-channel") {
            // Item 1: New channel, opening the New channel dialog (Text channel | Voice channel).
            Text(
                Messages.NEW_CHANNEL, color = Forge.Accent, fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
                modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable(role = Role.Button, onClick = onNewChannel).padding(horizontal = 10.dp, vertical = 12.dp),
            )
        } else if (voice.supported && server == null) item(key = "new-room") {
            Text(
                Messages.NEW_VOICE_CHANNEL, color = Forge.Accent, fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
                modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable(role = Role.Button, onClick = onNewRoom).padding(horizontal = 10.dp, vertical = 12.dp),
            )
        }
        item(key = "members") {
            val shape = RoundedCornerShape(10.dp)
            Box(
                Modifier.padding(top = 8.dp, bottom = 12.dp).fillMaxWidth().heightIn(min = 44.dp).clip(shape)
                    .drawBehind {
                        drawRoundRect(
                            Forge.Dashed, cornerRadius = CornerRadius(10.dp.toPx()),
                            style = Stroke(1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()))),
                        )
                    }
                    .clickable(role = Role.Button, onClick = onMembers),
                contentAlignment = Alignment.Center,
            ) { Text(membersTitle, color = Forge.Muted, fontSize = 14.sp) }
        }
        // The empty space below: a long-press there opens the menu's New items and Invite people.
        if (onMenu != null) item(key = "empty-space") {
            Box(
                Modifier.fillMaxWidth().heightIn(min = 160.dp).semantics { contentDescription = Messages.CHANNEL_OPTIONS }
                    .pointerInput(Unit) { detectTapGestures(onLongPress = { onMenu(ChannelMenuTarget.Empty) }) },
            )
        }
    }
}

/** Whether [target] is in this person's Pinned group of [spaceId]. */
private fun isPinned(list: app.mjolnir.android.ui.ChatListUi, spaceId: String, target: ChannelMenuTarget): Boolean = when (target) {
    is ChannelMenuTarget.Channel -> target.chat.id in list.pins[spaceId].orEmpty()
    is ChannelMenuTarget.Room -> target.room.id in list.pins[spaceId].orEmpty()
    else -> false
}

/** The channel menu (a long-press), as a sheet: its items in order, a danger item in red. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun ChannelMenuSheet(items: List<ChannelMenuItem>, onDismiss: () -> Unit, onPick: (ChannelMenuItem) -> Unit) {
    androidx.compose.material3.ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Forge.Column) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 16.dp).semantics { contentDescription = Messages.CHANNEL_OPTIONS }) {
            for (item in items) {
                Text(
                    item.label, color = if (item.danger) Forge.Danger else Forge.Text, fontSize = 16.sp,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(role = Role.Button) { onPick(item) }.padding(horizontal = 20.dp, vertical = 15.dp),
                )
            }
        }
    }
}

@Composable
private fun Heading(text: String) {
    Text(
        text.uppercase(), color = Forge.Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp,
        modifier = Modifier.padding(start = 6.dp, end = 6.dp, top = 12.dp, bottom = 4.dp),
    )
}

/** A category heading per the artboard: ▾ NAME (› while collapsed) with the 🔒 of a locked category; a tap toggles it, a long-press opens the menu. */
@Composable
private fun CategoryHeading(heading: ServerItem.Heading, onToggle: (String) -> Unit, onLongPress: (() -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 44.dp).combinedClickable(role = Role.Button, onLongClick = onLongPress) { onToggle(heading.category.id) }.padding(start = 6.dp, end = 6.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(if (heading.collapsed) ShellIcons.chevronRight else ShellIcons.chevronDown, contentDescription = null, tint = Forge.Muted, modifier = Modifier.size(12.dp))
        Text(
            heading.category.name.uppercase(), color = Forge.Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 4.dp).weight(1f, fill = false),
        )
        heading.lockNote?.let { LockIcon(it) }
    }
}

/**
 * A channel row: `# name` (a private chat without the #), bold with the white dot while unread, `@` for a mention, its
 * count when muted is off, Muted, `admin view` and the 🔒 of a locked one.
 */
@Composable
private fun ChannelRow(row: ChatRow, lockNote: String?, onLongPress: (() -> Unit)? = null, onClick: () -> Unit) {
    val unread = row.unread > 0
    val channel = row.chat.kind == ChatKind.OPEN
    Row(
        Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(RoundedCornerShape(10.dp)).combinedClickable(role = Role.Button, onLongClick = onLongPress, onClick = onClick)
            .semantics(mergeDescendants = true) { if (unread) contentDescription = "${row.title}, ${row.unread} unread" }.padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val ink = if (unread) Forge.Text else Forge.Muted
        if (channel) Text("#", color = Forge.Muted, fontSize = 20.sp) else Icon(ShellIcons.people, contentDescription = null, tint = Forge.Muted, modifier = Modifier.size(18.dp))
        Text(
            row.title.removePrefix("# "), Modifier.weight(1f, fill = false), color = ink,
            fontWeight = if (unread) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        if (lockNote != null) LockIcon(lockNote)
        if (!row.chat.member) {
            Text(
                Messages.ADMIN_VIEW, color = Forge.Muted, fontSize = 11.sp, maxLines = 1,
                modifier = Modifier.border(1.dp, Forge.Border, RoundedCornerShape(6.dp)).padding(horizontal = 5.dp),
            )
        }
        Box(Modifier.weight(1f))
        if (row.mention) Text("@", color = Forge.Accent, fontSize = 14.sp, fontWeight = FontWeight.Bold, modifier = Modifier.semantics { contentDescription = "Unread mention" })
        if (row.chat.muted) Text(Messages.MUTED, color = Forge.Muted, fontSize = 11.sp, maxLines = 1)
        else if (unread) Box(Modifier.size(8.dp).background(Forge.Text, CircleShape).semantics { contentDescription = Messages.UNREAD })
    }
}

