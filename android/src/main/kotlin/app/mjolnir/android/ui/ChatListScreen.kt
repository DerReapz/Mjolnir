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
import app.mjolnir.client.FriendsTab
import app.mjolnir.android.ui.shell.MessagesScreen
import app.mjolnir.android.ui.shell.ServersScreen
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

private val OnlineDot = androidx.compose.ui.graphics.Color(0xFF3FB950)
private val OfflineDot = androidx.compose.ui.graphics.Color(0xFF6E7681)
private val AwayDot = androidx.compose.ui.graphics.Color(0xFFEAB308)

/**
 * The Servers and Messages tabs' chat side: the tab itself ([home]: Messages, else Servers), and over it the open chat or
 * its settings, or (from Messages) the Friends screen. Back steps out one level.
 */
@Composable
fun ChatsScreen(
    vm: ChatViewModel, home: Boolean, spaces: SpacesViewModel, modifier: Modifier = Modifier, voice: VoiceViewModel? = null,
    onOpenSettings: () -> Unit = {}, onVoiceSettings: () -> Unit = {}, friends: FriendsViewModel? = null,
    serverSettings: ServerSettingsViewModel? = null, onHome: () -> Unit = {}, onOpenVoice: () -> Unit = {},
    inviteRequest: String? = null, onInviteHandled: () -> Unit = {},
) {
    val selected by vm.selectedId.collectAsState()
    var settings by rememberSaveable { mutableStateOf(false) }
    var friendsOpen by rememberSaveable { mutableStateOf(false) }
    var newDirect by rememberSaveable { mutableStateOf(false) }
    val friendFeatures by vm.friendFeatures.collectAsState()
    LaunchedEffect(selected) { if (selected == null) settings = false }
    LaunchedEffect(friendFeatures) { if (!friendFeatures) friendsOpen = false }
    LaunchedEffect(home) { if (!home) friendsOpen = false }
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
        home && friends != null -> MessagesScreen(
            vm, friends, modifier,
            onRequests = { friends.selectTab(FriendsTab.PENDING); friendsOpen = true },
            onAddFriend = { friends.selectTab(FriendsTab.ADD_FRIEND); friendsOpen = true },
            onNewMessage = { newDirect = true },
        )
        else -> ServersScreen(
            vm, spaces, modifier, voice, friends, serverSettings, onHome = onHome, onOpenVoice = onOpenVoice,
            onOpenAppSettings = onOpenSettings, onVoiceSettings = onVoiceSettings, inviteRequest = inviteRequest, onInviteHandled = onInviteHandled,
        )
    }
    if (newDirect && friends != null) {
        val all = friends.ui.collectAsState().value.allFriends
        NewDirectDialog(all, onStart = { ids, name -> vm.startDirect(ids, name); newDirect = false }, onClose = { newDirect = false })
    }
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

/** `{inviter} wants to add {name} to {chat}` for the owner, with *Approve* / *Deny*. */
@Composable
internal fun ApprovalCard(invite: ChatInvite, nameOf: (Peer) -> String, onApprove: (ChatInvite) -> Unit, onDeny: (ChatInvite) -> Unit) {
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
internal fun InvitationCard(invite: ChatInvite, onJoin: (ChatInvite) -> Unit, onDecline: (ChatInvite) -> Unit) {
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

/**
 * *New channel* on a relay with servers ([channelsOnly]: a server holds no private chats): Text channel or Voice channel
 * ([onCreateVoice] null: text only), who will see it, and a name. Otherwise (an older relay's space) *New chat*: choose
 * Chat or Text channel, pick the server (when there are several) and name it (a channel has just a name).
 */
@Composable
fun NewChatDialog(
    spaces: List<Space>, onCreate: (Space, String, Boolean) -> Unit, onClose: () -> Unit, canMakeChannel: (Space) -> Boolean = { true },
    channelsOnly: Boolean = false, onCreateVoice: ((Space, String) -> Unit)? = null, voiceFirst: Boolean = false,
    /** The category a server's New channel goes in (null: the relay's first); its hint says who will see it. */
    category: String? = null,
) {
    if (channelsOnly) return NewChannelDialog(spaces.firstOrNull(), category, onCreateText = { s, n -> onCreate(s, n, true) }, onCreateVoice, voiceFirst, onClose)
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
        title = { Text(if (channel) Messages.NEW_TEXT_CHANNEL else Messages.NEW_CHAT_PHONE) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (spaces.isEmpty()) {
                    Text(Messages.NO_SERVER_FOR_CHAT, color = Forge.Muted)
                } else {
                    if (channelAllowed) Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        for ((label, isChannel) in listOf(Messages.CHAT_CHOICE to false, Messages.TEXT_CHANNEL to true)) {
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
                        Text(Messages.SERVER, color = Forge.Muted, style = MaterialTheme.typography.labelMedium)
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
                        label = if (channel) ({ Text(Messages.TEXT_CHANNEL_NAME) }) else null,
                        placeholder = { Text(if (channel) "games" else "Holiday planning", color = Forge.Muted) }, modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = { picked?.let { onCreate(it, name.trim(), channel) } }, enabled = valid, modifier = Modifier.heightIn(min = 48.dp)) { Text("Create") } },
        dismissButton = { TextButton(onClick = onClose, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") } },
    )
}

/** A server's *New channel*: Text channel or Voice channel, who will see it ([newChannelHint]), and its name. */
@Composable
private fun NewChannelDialog(space: Space?, category: String?, onCreateText: (Space, String) -> Unit, onCreateVoice: ((Space, String) -> Unit)?, voiceFirst: Boolean, onClose: () -> Unit) {
    val kinds = app.mjolnir.client.newChannelKinds(onCreateVoice != null)
    var voice by rememberSaveable { mutableStateOf(voiceFirst && onCreateVoice != null) }
    var name by rememberSaveable { mutableStateOf("") }
    val valid = space != null && name.isNotBlank()
    fun create() { if (valid) { if (voice) onCreateVoice?.invoke(space!!, name.trim()) else onCreateText(space!!, name.trim()) } }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(Messages.NEW_CHANNEL) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (space == null) {
                    Text(Messages.NO_SERVER_FOR_CHAT, color = Forge.Muted)
                } else {
                    if (kinds.size > 1) Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        for (k in kinds) {
                            val isVoice = k == app.mjolnir.client.NewChannelKind.VOICE
                            Row(
                                Modifier.heightIn(min = 48.dp).selectable(voice == isVoice, role = Role.RadioButton) { voice = isVoice },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(voice == isVoice, onClick = null)
                                Text(k.label, Modifier.padding(start = 8.dp))
                            }
                        }
                    }
                    Text(app.mjolnir.client.newChannelHint(space, category), color = Forge.Muted, fontSize = 12.sp)
                    OutlinedTextField(
                        name, { name = it.take(Limits.MAX_SPACE_NAME_LENGTH) }, singleLine = true, shape = FieldShape, colors = forgeFieldColors(),
                        label = { Text(Messages.CHANNEL_NAME) },
                        placeholder = { Text(if (voice) "Lounge" else "games", color = Forge.Muted) }, modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = ::create, enabled = valid, modifier = Modifier.heightIn(min = 48.dp)) { Text("Create") } },
        dismissButton = { TextButton(onClick = onClose, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.CANCEL) } },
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
