package app.mjolnir.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.mjolnir.client.Messages
import app.mjolnir.client.Presence
import app.mjolnir.client.presenceDisplay
import app.mjolnir.protocol.ChatKind
import app.mjolnir.protocol.ChatSummary
import kotlinx.coroutines.delay
import app.mjolnir.protocol.ChatInvite
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.Space
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val AvatarUnread = androidx.compose.ui.graphics.Color(0xFF3B2A0E)
private val MutedBadge = androidx.compose.ui.graphics.Color(0xFF4A4A4A)
private val OnlineDot = androidx.compose.ui.graphics.Color(0xFF3FB950)
private val OfflineDot = androidx.compose.ui.graphics.Color(0xFF6E7681)
private val AvatarIdle = androidx.compose.ui.graphics.Color(0xFF262626)
private val AwayDot = androidx.compose.ui.graphics.Color(0xFFEAB308)

/** The Chats tab: the list (or Friends), and over it the open chat or its settings. Back steps out one level. */
@Composable
fun ChatsScreen(
    vm: ChatViewModel, modifier: Modifier = Modifier, voice: VoiceViewModel? = null, onOpenSettings: () -> Unit = {}, onVoiceSettings: () -> Unit = {},
    friends: FriendsViewModel? = null,
) {
    val selected by vm.selectedId.collectAsState()
    var settings by rememberSaveable { mutableStateOf(false) }
    var friendsOpen by rememberSaveable { mutableStateOf(false) }
    val friendFeatures by vm.friendFeatures.collectAsState()
    LaunchedEffect(Unit) { vm.refresh() }
    LaunchedEffect(selected) { if (selected == null) settings = false }
    LaunchedEffect(friendFeatures) { if (!friendFeatures) friendsOpen = false }
    BackHandler(enabled = selected != null || friendsOpen) {
        when {
            settings -> settings = false
            selected != null -> vm.close()
            else -> friendsOpen = false
        }
    }
    when {
        selected != null && settings -> ChatSettingsScreen(vm, onBack = { settings = false }, modifier, friends)
        selected != null -> ChatScreen(vm, onBack = vm::close, onSettings = { settings = true }, modifier, voice)
        friendsOpen && friends != null -> {
            val presence by vm.presence.collectAsState()
            FriendsScreen(
                friends, presence, onBack = { friendsOpen = false },
                // Message opens the DM over the list; Call also rings them (Back from the DM returns to the list).
                onMessage = { p -> friendsOpen = false; vm.openDm(p.deviceId) },
                onCall = { p -> friendsOpen = false; vm.openDm(p.deviceId) { chat -> voice?.call(chat, p.name) } },
                modifier = modifier,
            )
        }
        else -> ChatListScreen(vm, modifier, voice, onOpenSettings, onVoiceSettings, friends, onFriends = { friendsOpen = true })
    }
}

@Composable
fun ChatListScreen(
    vm: ChatViewModel, modifier: Modifier = Modifier, voiceVm: VoiceViewModel? = null, onOpenSettings: () -> Unit = {}, onVoiceSettings: () -> Unit = {},
    friendsVm: FriendsViewModel? = null, onFriends: () -> Unit = {},
) {
    val ui by vm.list.collectAsState()
    val friends = friendsVm?.ui?.collectAsState()?.value ?: FriendsUi()
    var newDirect by rememberSaveable { mutableStateOf(false) }
    val spaces by vm.spaces.collectAsState()
    val notice by vm.notice.collectAsState()
    val names by vm.nicknameMap.collectAsState()
    var creating by rememberSaveable { mutableStateOf(false) }
    val voice = voiceVm?.ui?.collectAsState()?.value ?: PhoneVoiceUi()
    var newRoomIn by rememberSaveable { mutableStateOf<String?>(null) }
    var managing by rememberSaveable { mutableStateOf<String?>(null) }
    val voiceActions = voiceVm?.let { v ->
        PhoneVoiceActions(
            onJoin = v::join, onLeave = v::leave, onMute = v::setMuted, onTalking = v::setTalking, onOpenMic = v::setOpenMic,
            onNewRoom = { newRoomIn = it }, onManage = { managing = it.id }, onDismissNotice = v::dismissNotice,
            onDismissMicPrompt = v::dismissMicPrompt, onOpenSettings = { v.dismissMicPrompt(); onOpenSettings() }, onVoiceSettings = onVoiceSettings,
        )
    } ?: PhoneVoiceActions()
    ChatListContent(
        ui, nameOf = { p -> names[p.deviceId] ?: p.name }, notice = notice, modifier = modifier,
        onOpen = vm::open, onNewChat = { creating = true },
        onApprove = vm::approve, onDeny = vm::deny, onJoin = vm::join, onDecline = vm::decline, onDismissNotice = vm::dismissNotice,
        voice = voice, voiceActions = voiceActions, onToggleCategory = vm::toggleCategory,
        pendingFriends = friends.pendingCount, onFriends = onFriends, onNewDirect = { newDirect = true },
    )
    if (newDirect) NewDirectDialog(friends.allFriends, onStart = { ids, name -> vm.startDirect(ids, name); newDirect = false }, onClose = { newDirect = false })
    if (creating) NewChatDialog(
        spaces, onCreate = { space, name, channel -> if (channel) vm.createChannel(space, name) else vm.createChat(space, name); creating = false },
        canMakeChannel = { vm.canCreateChannels(it.id) }, onClose = { creating = false },
    )
    newRoomIn?.let { spaceId ->
        val spaceName = voice.spaces.firstOrNull { it.id == spaceId }?.name ?: ui.groups.firstOrNull { it.spaceId == spaceId }?.spaceName.orEmpty()
        NewVoiceRoomDialog(spaceName, onCreate = { name -> voiceVm?.createRoom(spaceId, name); newRoomIn = null }, onClose = { newRoomIn = null })
    }
    managing?.let { id ->
        val room = voice.rooms.values.firstNotNullOfOrNull { list -> list.find { it.id == id } }
        if (room == null) LaunchedEffect(id) { managing = null } // deleted meanwhile
        else VoiceRoomDialog(room, onRename = { voiceVm?.renameRoom(room, it) }, onDelete = { voiceVm?.deleteRoom(room) }, onClose = { managing = null })
    }
}

/** The list per the `PhoneChatList` mockup: approvals and invitations as cards, the chats grouped by space in 56 dp rows. */
@Composable
fun ChatListContent(
    ui: ChatListUi, nameOf: (Peer) -> String, notice: String?, modifier: Modifier = Modifier,
    now: () -> Long = System::currentTimeMillis,
    onOpen: (String) -> Unit = {}, onNewChat: () -> Unit = {},
    onApprove: (ChatInvite) -> Unit = {}, onDeny: (ChatInvite) -> Unit = {},
    onJoin: (ChatInvite) -> Unit = {}, onDecline: (ChatInvite) -> Unit = {}, onDismissNotice: () -> Unit = {},
    voice: PhoneVoiceUi = PhoneVoiceUi(), voiceActions: PhoneVoiceActions = PhoneVoiceActions(),
    /** A category heading was tapped: collapse or expand it (a relay with servers). */
    onToggleCategory: (String) -> Unit = {},
    /** On a relay with friends ([ChatListUi.friends]): the Friends button's badge (requests waiting), and its tap. */
    pendingFriends: Int = 0, onFriends: () -> Unit = {},
    /** The Direct messages section's "+": New DM / New group DM. */
    onNewDirect: () -> Unit = {},
) {
    Column(modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Chats", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
            if (ui.friends) {
                OutlinedButton(
                    onClick = onFriends, shape = ButtonShape,
                    modifier = Modifier.heightIn(min = 44.dp).then(if (pendingFriends > 0) Modifier.semantics { contentDescription = "${Messages.FRIENDS}, $pendingFriends pending" } else Modifier),
                ) {
                    Text(Messages.FRIENDS)
                    if (pendingFriends > 0) {
                        Text(
                            pendingFriends.toString(), color = Forge.OnAccent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(start = 6.dp).background(Forge.Accent, RoundedCornerShape(10.dp)).padding(horizontal = 7.dp, vertical = 1.dp),
                        )
                    }
                }
            }
            OutlinedButton(onClick = onNewChat, shape = ButtonShape, modifier = Modifier.heightIn(min = 44.dp)) { Text(Messages.NEW_CHAT_PHONE) }
        }
        notice?.let { NoticeBar(it, onDismissNotice) }
        voice.micPrompt?.let { MicPromptBar(it, voiceActions.onOpenSettings, voiceActions.onDismissMicPrompt) }
        // Each space once, by name: its chats, then (on a relay with voice) its voice rooms, even with no chat yet.
        val byId = ui.groups.associateBy { it.spaceId }
        val spaceIds = if (!voice.supported) ui.groups.map { it.spaceId } else {
            (ui.groups.map { it.spaceId to it.spaceName } + voice.spaces.map { it.id to it.name })
                .distinctBy { it.first }.sortedBy { it.second.lowercase() }.map { it.first }
        }
        val spaceNames = voice.spaces.associate { it.id to it.name } + ui.groups.associate { it.spaceId to it.spaceName }
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            for (invite in ui.approvals) item(key = "approve-${invite.id}") { ApprovalCard(invite, nameOf, onApprove, onDeny) }
            for (invite in ui.invitations) item(key = "invite-${invite.id}") { InvitationCard(invite, onJoin, onDecline) }
            if (showNoChatsHint(ui, voice)) {
                item(key = "empty") {
                    Text(
                        "No chats yet. Start one with ${Messages.NEW_CHAT_PHONE}.", color = Forge.Muted, style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                    )
                }
            }
            // DMs and group DMs first, in no space (old private chats moved here too).
            if (ui.friends) {
                item(key = "direct-heading") {
                    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            Messages.DIRECT_MESSAGES.uppercase(), Modifier.weight(1f), color = Forge.Muted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                            letterSpacing = 1.sp,
                        )
                        Box(
                            Modifier.size(44.dp).clickable(role = Role.Button, onClick = onNewDirect)
                                .semantics { contentDescription = "${Messages.NEW_DM} or ${Messages.NEW_GROUP_DM.replaceFirstChar(Char::lowercaseChar)}" },
                            contentAlignment = Alignment.Center,
                        ) { Text("+", fontSize = 20.sp, color = Forge.Accent) }
                    }
                }
                for (row in ui.direct) item(key = row.chat.id) { ChatRowItem(row, now, onClick = { onOpen(row.chat.id) }) }
            }
            for (spaceId in spaceIds) {
                val group = byId[spaceId] ?: ChatGroup(spaceNames[spaceId].orEmpty(), emptyList(), emptyList(), spaceId)
                item(key = "space-$spaceId") {
                    Text(
                        group.spaceName.uppercase(), color = Forge.Muted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp,
                        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 6.dp),
                    )
                }
                val server = ui.servers[spaceId]
                if (server != null) {
                    // A server: its categories (collapsible, remembered on this phone) with their channels and voice rooms.
                    val rooms = if (voice.supported) voice.rooms[spaceId].orEmpty() else emptyList()
                    for (entry in serverItems(server, group.channels + group.privateChats, rooms, ui.collapsed)) {
                        when (entry) {
                            is ServerItem.Heading -> item(key = "category-${entry.category.id}") { CategoryHeading(entry, onToggleCategory) }
                            is ServerItem.Chat -> item(key = entry.row.chat.id) { ChatRowItem(entry.row, now, onClick = { onOpen(entry.row.chat.id) }, lockNote = entry.lockNote) }
                            is ServerItem.Room -> item(key = "room-${entry.room.id}") { VoiceRoomRow(entry.room, voice, nameOf, voiceActions, entry.lockNote) }
                        }
                    }
                    if (voice.supported && spaceId in ui.canCreateIn) item(key = "new-room-$spaceId") { NewVoiceRoomButton(spaceId, voiceActions) }
                    continue
                }
                if (group.channels.isNotEmpty()) {
                    item(key = "channels-$spaceId") { SectionLabel(Messages.CHANNELS) }
                    for (row in group.channels) item(key = row.chat.id) { ChatRowItem(row, now, onClick = { onOpen(row.chat.id) }) }
                }
                if (group.privateChats.isNotEmpty()) {
                    item(key = "private-$spaceId") { SectionLabel(Messages.PRIVATE_CHATS) }
                    for (row in group.privateChats) item(key = row.chat.id) { ChatRowItem(row, now, onClick = { onOpen(row.chat.id) }) }
                }
                if (voice.supported) item(key = "voice-$spaceId") { VoiceRoomsSection(spaceId, voice, nameOf, voiceActions) }
            }
        }
        voice.notice?.let { NoticeBar(it, voiceActions.onDismissNotice) }
        VoicePanel(voice, nameOf, voiceActions)
    }
}

/** A server's category heading: `▾ NAME` expanded, `› NAME` collapsed; a tap toggles it. A 🔒 shows the category's own lock. */
@Composable
private fun CategoryHeading(heading: ServerItem.Heading, onToggle: (String) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 40.dp).clickable(role = Role.Button) { onToggle(heading.category.id) }
            .padding(start = 20.dp, end = 20.dp, top = 6.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            (if (heading.collapsed) "› " else "▾ ") + heading.category.name.uppercase(), color = Forge.Muted, fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold, letterSpacing = 0.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        heading.lockNote?.let { LockIcon(it) }
    }
}

/** A space's "Channels" / "Private chats" subsection label; an empty subsection shows none. */
@Composable
private fun SectionLabel(text: String) {
    Text(text, color = Forge.Muted, fontSize = 12.sp, modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 6.dp, bottom = 2.dp))
}

/** The title a chat row and header show: `# name` for an open channel, the name for a private chat. */
internal fun chatTitle(chat: ChatSummary): String = if (chat.kind == ChatKind.OPEN) "# ${chat.name}" else chat.name

@Composable
internal fun NoticeBar(text: String, onDismiss: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("Close") }
    }
}

@Composable
private fun ChatRowItem(row: ChatRow, now: () -> Long, onClick: () -> Unit, lockNote: String? = null) {
    val unread = row.unread > 0
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 20.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(40.dp).background(if (unread) AvatarUnread else AvatarIdle, RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                row.title.removePrefix("# ").take(1).uppercase(), fontFamily = SpaceGrotesk, fontWeight = FontWeight.Bold,
                color = if (unread) Forge.Accent else Forge.Text,
            )
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(row.title, Modifier.weight(1f, fill = false), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                if (unread) {
                    Text(
                        row.unread.toString(), color = if (row.chat.muted) Forge.Text else Forge.OnAccent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.background(if (row.chat.muted) MutedBadge else Forge.Accent, RoundedCornerShape(10.dp)).padding(horizontal = 7.dp, vertical = 1.dp),
                    )
                } else row.lastAtEpochMs?.let { Text(listTime(it, now()), color = Forge.Muted, fontSize = 12.sp) }
            }
            Text(
                row.preview, color = if (unread) Forge.Text else Forge.Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** `{inviter} wants to add {name} to {chat}` for the owner, with *Approve* / *Deny*. */
@Composable
private fun ApprovalCard(invite: ChatInvite, nameOf: (Peer) -> String, onApprove: (ChatInvite) -> Unit, onDeny: (ChatInvite) -> Unit) {
    val inviter = nameOf(invite.inviter)
    val invitee = nameOf(invite.invitee)
    val text = buildAnnotatedString {
        append(Messages.inviteApproval(inviter, invitee) + " to ${invite.chatName}")
        val bold = SpanStyle(fontWeight = FontWeight.SemiBold)
        addStyle(bold, 0, inviter.length)
        val nameAt = inviter.length + " wants to add ".length
        addStyle(bold, nameAt, nameAt + invitee.length)
    }
    InviteCard(text, Messages.APPROVE, Messages.DENY, { onApprove(invite) }, { onDeny(invite) })
}

/** `You're invited to {chat}` and its space, with *Join* / *Decline*. */
@Composable
private fun InvitationCard(invite: ChatInvite, onJoin: (ChatInvite) -> Unit, onDecline: (ChatInvite) -> Unit) {
    val text = buildAnnotatedString {
        val head = Messages.invitedTo(invite.chatName)
        append(head)
        addStyle(SpanStyle(fontWeight = FontWeight.SemiBold), head.length - invite.chatName.length, head.length)
        append(" · ${invite.spaceName}")
    }
    InviteCard(text, Messages.JOIN, Messages.DECLINE, { onJoin(invite) }, { onDecline(invite) })
}

@Composable
private fun InviteCard(text: androidx.compose.ui.text.AnnotatedString, yes: String, no: String, onYes: () -> Unit, onNo: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Column(
        Modifier.padding(start = 20.dp, end = 20.dp, bottom = 12.dp).fillMaxWidth().background(Forge.Surface, shape).border(1.dp, Forge.Accent, shape).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(text, style = MaterialTheme.typography.bodyMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onYes, shape = ButtonShape, modifier = Modifier.weight(1f).heightIn(min = 44.dp)) { Text(yes, fontWeight = FontWeight.SemiBold) }
            OutlinedButton(onClick = onNo, shape = ButtonShape, modifier = Modifier.weight(1f).heightIn(min = 44.dp)) { Text(no) }
        }
    }
}

/** *New chat*: choose Chat or Channel, pick the space (when there are several) and name it (a channel has just a name). */
@Composable
fun NewChatDialog(spaces: List<Space>, onCreate: (Space, String, Boolean) -> Unit, onClose: () -> Unit, canMakeChannel: (Space) -> Boolean = { true }) {
    var chosenChannel by rememberSaveable { mutableStateOf(false) }
    var pickedId by rememberSaveable { mutableStateOf(spaces.firstOrNull()?.id) }
    var name by rememberSaveable { mutableStateOf("") }
    val picked = spaces.firstOrNull { it.id == pickedId } ?: spaces.firstOrNull()
    // Without Manage channels in the picked server (Ruling R-SR1) only Chat shows.
    val channelAllowed = picked?.let(canMakeChannel) == true
    val channel = chosenChannel && channelAllowed
    val valid = picked != null && name.isNotBlank()
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (channel) Messages.NEW_CHANNEL else Messages.NEW_CHAT_PHONE) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (spaces.isEmpty()) {
                    Text("Chats live in a space. Join or create a space on the Devices tab first.", color = Forge.Muted)
                } else {
                    if (channelAllowed) Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        for ((label, isChannel) in listOf("Chat" to false, "Channel" to true)) {
                            Row(
                                Modifier.heightIn(min = 48.dp).selectable(channel == isChannel, role = Role.RadioButton) { chosenChannel = isChannel },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(channel == isChannel, onClick = null)
                                Text(label, Modifier.padding(start = 8.dp))
                            }
                        }
                    }
                    if (spaces.size > 1) {
                        Text("Space", color = Forge.Muted, style = MaterialTheme.typography.labelMedium)
                        for (space in spaces) {
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(space.id == picked?.id, role = Role.RadioButton) { pickedId = space.id },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(space.id == picked?.id, onClick = null)
                                Text(space.name, Modifier.padding(start = 10.dp))
                            }
                        }
                    }
                    OutlinedTextField(
                        name, { name = it.take(Limits.MAX_SPACE_NAME_LENGTH) }, singleLine = true, shape = FieldShape, colors = forgeFieldColors(),
                        label = if (channel) ({ Text(Messages.CHANNEL_NAME) }) else null,
                        placeholder = { Text(if (channel) "games" else "Holiday planning", color = Forge.Muted) }, modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = { picked?.let { onCreate(it, name.trim(), channel) } }, enabled = valid, modifier = Modifier.heightIn(min = 48.dp)) { Text("Create") } },
        dismissButton = { TextButton(onClick = onClose, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") } },
    )
}

/** [clock] re-read every minute, so "Last seen 3m ago" keeps up. */
@Composable
internal fun rememberMinuteClock(clock: () -> Long = System::currentTimeMillis): Long {
    var now by remember { mutableLongStateOf(clock()) }
    LaunchedEffect(Unit) { while (true) { delay(60_000); now = clock() } }
    return now
}

/**
 * The 8 dp presence dot (green online, yellow away, grey otherwise) with "Online", "Away · active …" or "Last seen …";
 * nothing at all while unknown (see [presenceDisplay]). [text] replaces the line (e.g. `In voice: {room}`).
 */
@Composable
internal fun PresenceStatus(presence: Presence?, nowMs: Long, modifier: Modifier = Modifier, text: String? = null) {
    val shown = presenceDisplay(presence, nowMs) ?: return
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(8.dp).background(when { shown.away -> AwayDot; shown.online -> OnlineDot; else -> OfflineDot }, CircleShape))
        Text(text ?: shown.text, color = Forge.Muted, fontSize = 12.sp, maxLines = 1)
    }
}

/** The live presence of [peer], else what the peer itself carries. */
internal fun presenceOf(peer: Peer, live: Map<String, Presence>): Presence = app.mjolnir.client.presenceOf(peer, live)

/** The list's timestamp: the time today, the weekday within a week, else the date. */
internal fun listTime(ms: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
    val day = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
    val today = LocalDate.ofInstant(Instant.ofEpochMilli(now), zone)
    return when {
        day == today -> clockTime(ms, zone)
        day.isAfter(today.minusDays(7)) -> DateTimeFormatter.ofPattern("EEE", Locale.getDefault()).format(day)
        else -> DateTimeFormatter.ofPattern("d MMM", Locale.getDefault()).format(day)
    }
}

internal fun clockTime(ms: Long, zone: ZoneId = ZoneId.systemDefault()): String =
    DateTimeFormatter.ofPattern("HH:mm").format(Instant.ofEpochMilli(ms).atZone(zone))

/** Another app shared something: "Send to a chat" lists the chats this phone can write in; *Throw instead* keeps the old way. */
@Composable
fun ShareToChatDialog(offer: ShareOffer, onPick: (chatId: String) -> Unit, onThrow: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel, containerColor = Forge.Surface,
        title = { Text("Send to a chat") },
        text = {
            LazyColumn(Modifier.heightIn(max = 360.dp).semantics { contentDescription = "Chats to send to" }) {
                items(offer.chats.size) { i ->
                    val chat = offer.chats[i]
                    Column(Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(role = Role.Button) { onPick(chat.id) }.padding(horizontal = 4.dp, vertical = 6.dp)) {
                        Text(offer.titles[chat.id] ?: chatTitle(chat), fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(chat.spaceName.ifEmpty { Messages.DIRECT_MESSAGE }, color = Forge.Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onThrow, modifier = Modifier.heightIn(min = 48.dp)) { Text("Throw instead") } },
        dismissButton = { TextButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") } },
    )
}
