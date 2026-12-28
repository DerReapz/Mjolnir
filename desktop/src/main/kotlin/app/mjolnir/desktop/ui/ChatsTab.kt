package app.mjolnir.desktop.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.geometry.Rect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.DragData
import androidx.compose.ui.draganddrop.dragData
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.mjolnir.client.MentionPicks
import app.mjolnir.client.PendingSend
import app.mjolnir.client.Messages
import app.mjolnir.client.ServerSettingsTab
import app.mjolnir.client.presenceDisplay
import app.mjolnir.client.presenceOf
import app.mjolnir.client.dmPartner
import app.mjolnir.client.Segment
import app.mjolnir.client.capCodePoints
import app.mjolnir.client.emptyChannelHint
import app.mjolnir.client.insertMention
import app.mjolnir.client.inviteCandidates
import app.mjolnir.client.latestOwnMessage
import app.mjolnir.client.mentionCandidates
import app.mjolnir.client.mentionQuery
import app.mjolnir.client.mentionSpans
import app.mjolnir.client.messageReceipts
import app.mjolnir.client.Presence
import app.mjolnir.client.canInvite
import app.mjolnir.client.chatDisplayName
import app.mjolnir.client.isDirect
import app.mjolnir.client.chatSections
import app.mjolnir.client.canManageRoom
import app.mjolnir.client.categoryTree
import app.mjolnir.client.lockedNote
import app.mjolnir.client.Permissions
import app.mjolnir.protocol.Permission
import app.mjolnir.protocol.ChatKind
import kotlinx.coroutines.delay
import app.mjolnir.client.messageSegments
import app.mjolnir.client.receiptLineFor
import app.mjolnir.client.RelayException
import app.mjolnir.client.TextPart
import app.mjolnir.client.linkify
import app.mjolnir.desktop.AppController
import app.mjolnir.desktop.browseWithSystem
import app.mjolnir.protocol.Attachment
import app.mjolnir.protocol.ChatEvent
import app.mjolnir.protocol.ChatInvite
import app.mjolnir.protocol.ChatMessage
import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.InviteState
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.MessageReceipt
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.Receipt
import app.mjolnir.protocol.Space
import app.mjolnir.protocol.VoiceRoom
import java.io.File
import java.net.URI
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.swing.JFileChooser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

private val DANGER = Color(0xFFF87171)
internal val MINE_FILL = Color(0xFF3B2A0E)
internal val MINE_BORDER = Color(0xFF5A4114)

/** Everything the Chats tab shows, so the tab is stateless and can be tested and rendered headless. */
class ChatsUi(
    val chats: List<ChatSummary>,
    val invites: List<ChatInvite>,
    /** Per chat id, the messages above the read marker; chats without any are absent. */
    val unread: Map<String, Int>,
    val selfId: String?,
    /** The spaces this device administers: it sees their chats ("admin view") and may moderate them. */
    val adminSpaceIds: Set<String>,
    val selectedId: String?,
    /** The selected chat's messages, system entries included. */
    val messages: List<ChatMessage>,
    val members: List<Peer>,
    val nicknameOf: (Peer) -> String,
    val notice: String?,
    /** Who has seen and read how much of the selected chat. */
    val receipts: List<Receipt> = emptyList(),
    /** The chats with an unread message that mentions this device: the list marks them with an `@`. */
    val unreadMentions: Set<String> = emptySet(),
    /** Sends with files not posted yet (any chat's; the selected chat's show greyed at its end). */
    val pending: List<PendingSend> = emptyList(),
    /** Where photos, GIFs and their thumbnails come from. */
    val media: ChatMediaSource = NoChatMedia,
    /** GIFs animate, and videos play, only while the window is showing. */
    val animate: Boolean = true,
    /** The last download's result ("Saved to …"), shown until dismissed; [notice] is for failures. */
    val info: String? = null,
    /** How videos play inline. */
    val video: VideoSupport = NoVideo,
    /** A dialog of the tab (New chat, Invite, Settings) covers the conversation: videos pause and hide their player. */
    val overlayOpen: Boolean = false,
    /** Who is online, by device id (the shared client's presence). */
    val presence: Map<String, Presence> = emptyMap(),
    /** Voice rooms: the list per space and the room this device is in. */
    val voice: VoiceUi = VoiceUi(),
    /** A relay with servers: each server lists its categories (collapsible) with their channels and voice rooms. */
    val servers: Boolean = false,
    /** This device's spaces (their categories, roles and the viewer's permissions). */
    val spaces: List<Space> = emptyList(),
    /** The categories collapsed on this PC, by id. */
    val collapsedCategories: Set<String> = emptySet(),
    /** A relay with friends (protocol 4): DMs and group DMs are listed under "Direct messages", with New DM. */
    val friends: Boolean = false,
    /** How a chat is named in the list and its header: a DM by the other person, a group DM by its name or members. */
    val titleOf: (ChatSummary) -> String = ::chatTitle,
    /** The group DMs' calls going on, by chat id: their header offers "Call in progress · Join". */
    val groupCalls: Map<String, app.mjolnir.client.voice.GroupCall> = emptyMap(),
    /** The server on screen (the rail's choice); null is Home (DMs and friends). */
    val server: String? = null,
    /** The member pane is wanted (its toggle); it still hides below 1000 px. */
    val showMembers: Boolean = true,
    /** Who is signed in here, for the user panel. */
    val profile: app.mjolnir.desktop.ui.shell.ProfileUi = app.mjolnir.desktop.ui.shell.ProfileUi(),
    /** Home's friends side (protocol 4); null hides Friends and Active now. */
    val home: app.mjolnir.desktop.ui.shell.HomeUi? = null,
    /** The live join flow and the admin's invite code (before servers), for the server dialogs. */
    val join: app.mjolnir.desktop.JoinUi = app.mjolnir.desktop.JoinUi.Idle,
    val invite: app.mjolnir.desktop.InviteUi? = null,
    /** The last failed server action. */
    val spaceNotice: String? = null,
    /** An accounts relay: members are people (Reset PIN, "Name (username)"). */
    val accounts: Boolean = false,
    /** A group DM's member count, once synced. */
    val memberCount: (ChatSummary) -> Int? = { null },
    /** A DM's other person, once synced (their presence dot). */
    val partnerOf: (ChatSummary) -> Peer? = { null },
    /** A group DM's avatar: two of its other members ([groupFaces]); empty before its members are known. */
    val groupFaces: (ChatSummary) -> List<Peer> = { emptyList() },
    /** This person's pins by server ([app.mjolnir.client.PinsController.pins]): the "Pinned" group, in pin order. */
    val pins: Map<String, List<String>> = emptyMap(),
    /** False on an older relay without pins: no *Pin to top*. */
    val pinsAvailable: Boolean = true,
) {
    val selected: ChatSummary? get() = chats.firstOrNull { it.id == selectedId }

    /** Names a device id of an event in [message]: the members, the message's author, else "Someone". */
    fun nameResolver(message: ChatMessage): (String) -> String = { id ->
        (members.firstOrNull { it.deviceId == id } ?: message.author.takeIf { it.deviceId == id })?.let(nicknameOf) ?: "Someone"
    }
}

/** What the Chats tab can ask for. The suspending ones answer whether the relay took it, so the composer keeps its text on a refusal. */
class ChatsActions(
    val onSelect: (String) -> Unit = {},
    val onApprove: (ChatInvite) -> Unit = {},
    val onDeny: (ChatInvite) -> Unit = {},
    val onJoin: (ChatInvite) -> Unit = {},
    val onDecline: (ChatInvite) -> Unit = {},
    /** Text and the device ids it mentions. */
    val onSend: suspend (String, List<String>) -> Boolean = { _, _ -> true },
    val onSaveEdit: suspend (ChatMessage, String, List<String>) -> Boolean = { _, _, _ -> true },
    /** When each member first saw and read the message, for its Info; empty when that can't be fetched. */
    val onLoadReceipts: suspend (ChatMessage) -> List<MessageReceipt> = { emptyList() },
    val onDeleteMessage: (ChatMessage) -> Unit = {},
    val onCopy: (String) -> Unit = {},
    val onOpenLink: (String) -> Unit = {},
    val onInvite: () -> Unit = {},
    val onSettings: () -> Unit = {},
    val onAdminJoin: () -> Unit = {},
    val onDismissNotice: () -> Unit = {},
    val voice: VoiceActions = VoiceActions(),
    /** Saves these attachments of the message into the save folder. */
    val onDownload: (ChatMessage, List<Attachment>) -> Unit = { _, _ -> },
    /** *Attach*: pick files or folders to send to the open chat. */
    val onAttach: () -> Unit = {},
    /** Files or folders dropped on the open chat: sent there. */
    val onDropFiles: (List<File>) -> Unit = {},
    /** *Cancel* on a send still going, *Dismiss* on one that failed for good: drops it. */
    val onDismissSend: (String) -> Unit = {},
    /** The conversation's own overlays (message Info, the image viewer) opened or closed. */
    val onOverlayChange: (Boolean) -> Unit = {},
    /** A category heading was clicked: collapse or expand it. */
    val onToggleCategory: (String) -> Unit = {},
    /** "+" by Direct messages: New DM or New group DM. */
    val onNewDm: () -> Unit = {},
    /** *Call* in a DM (rings the other person) or *Start call* in a group DM. */
    val onCall: (ChatSummary) -> Unit = {},
    /** *Join* on a group DM's call in progress. */
    val onJoinCall: (ChatSummary) -> Unit = {},
    /** The conversation header's members toggle. */
    val onToggleMembers: () -> Unit = {},
    /** The server ▾ menu, the member pane and the rail's "+" act through these. */
    val spaces: SpacesActions = SpacesActions(),
    /** A server dialog is opening (the window clears stale join and invite state). */
    val onSpaceDialog: (SpaceDialog) -> Unit = {},
    /** Draws *Server settings* (its live data lives with the caller). */
    val serverSettings: @Composable (SpaceDialog.Settings, () -> Unit) -> Unit = { _, _ -> },
    /** *New chat…* in a server: a private chat, or (with Manage channels) a channel placed in [categoryId]. */
    val onCreateChat: (Space, String) -> Unit = { _, _ -> },
    val onCreateChannel: (Space, String, String?) -> Unit = { _, _, _ -> },
    /** A voice channel made in the New channel dialog, placed in the category given; null: [VoiceActions.onCreateRoom]. */
    val onCreateVoiceChannel: ((Space, String, String?) -> Unit)? = null,
    /** The channel menu's *Pin to top* / *Unpin* of a channel or voice channel (personal; follows the account). */
    val onPin: (Space, String) -> Unit = { _, _ -> },
    val onUnpin: (Space, String) -> Unit = { _, _ -> },
    /** What the channel menu's New category, Edit channel and Edit category dialogs act through, for a server. */
    val serverEdits: (Space) -> ServerSettingsActions = { ServerSettingsActions() },
    val home: app.mjolnir.desktop.ui.shell.HomeActions = app.mjolnir.desktop.ui.shell.HomeActions(),
)

private val timeFormat = DateTimeFormatter.ofPattern("HH:mm")

private fun clockTime(ms: Long): String = timeFormat.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))

/** How close (and on the same day) a message must follow the last one from its author to share its header. */
private const val GROUP_GAP_MS = 5 * 60_000L

private fun dayOf(ms: Long): LocalDate = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate()

/** A message header's time, as on the DesktopServer artboard: `19:04` today, `Wed 19:04` within a week, else `3 Nov 19:04`. */
internal fun messageTime(ms: Long, now: Long): String {
    val day = dayOf(ms)
    val today = dayOf(now)
    return when {
        day == today -> clockTime(ms)
        day.isAfter(today.minusDays(7)) -> DateTimeFormatter.ofPattern("EEE", Locale.getDefault()).format(day) + " " + clockTime(ms)
        else -> DateTimeFormatter.ofPattern("d MMM", Locale.getDefault()).format(day) + " " + clockTime(ms)
    }
}

/** Whether [m] opens a new run with its own avatar, name and time: not when it follows [prev] by the same author within a few minutes. */
internal fun startsGroup(prev: ChatMessage?, m: ChatMessage): Boolean {
    if (prev == null || prev.event != null || m.event != null || prev.author.deviceId != m.author.deviceId) return true
    if (m.sentAtEpochMs - prev.sentAtEpochMs !in 0..GROUP_GAP_MS) return true
    return dayOf(prev.sentAtEpochMs) != dayOf(m.sentAtEpochMs)
}

/** Whether your first send still going continues your last message's run (yours, a few minutes ago). */
internal fun pendingContinues(last: ChatMessage?, selfId: String?, now: Long): Boolean =
    last != null && last.event == null && last.author.deviceId == selfId && now - last.sentAtEpochMs in 0..GROUP_GAP_MS

/** The list's timestamp: the time today, the weekday within a week, else the date. */
private fun listTime(ms: Long, now: Long): String {
    val zone = ZoneId.systemDefault()
    val day = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
    val today = LocalDate.ofInstant(Instant.ofEpochMilli(now), zone)
    return when {
        day == today -> clockTime(ms)
        day.isAfter(today.minusDays(7)) -> DateTimeFormatter.ofPattern("EEE", Locale.getDefault()).format(day)
        else -> DateTimeFormatter.ofPattern("d MMM", Locale.getDefault()).format(day)
    }
}

private fun titleStyle(size: Int) = TextStyle(fontFamily = ForgeFonts.grotesk700, fontSize = size.sp, color = Forge.text)
private fun body(size: Int = 14, family: androidx.compose.ui.text.font.FontFamily = ForgeFonts.inter400, color: Color = Forge.text) =
    TextStyle(fontFamily = family, fontSize = size.sp, color = color)

/** The accent pill used for unread counts (the sidebar's too). */
@Composable
internal fun ForgeBadge(text: String, muted: Boolean = false) = Text(
    text, style = body(11, ForgeFonts.inter600, if (muted) Forge.text else Forge.onAccent),
    modifier = Modifier.background(if (muted) MUTED_FILL else Forge.accent, RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 1.dp),
)

private val MUTED_FILL = Color(0xFF6E7681)
private val ONLINE_DOT = Color(0xFF3FB950)
private val OFFLINE_DOT = Color(0xFF6E7681)
private val AWAY_DOT = Color(0xFFEAB308)

/** A channel shows as `# name`; a private chat by its name. */
internal fun chatTitle(chat: ChatSummary) = if (chat.kind == ChatKind.OPEN) "# ${chat.name}" else chat.name

/** The current time, ticking each minute so "Last seen 5m ago" stays right. */
@Composable
internal fun rememberMinuteClock(clock: () -> Long): Long {
    var now by remember { mutableStateOf(clock()) }
    LaunchedEffect(Unit) { while (true) { delay(60_000); now = clock() } }
    return now
}

/** The 8 dp presence dot (green online, grey otherwise) with "Online" or "Last seen …"; nothing at all while unknown (see [presenceDisplay]). */
@Composable
internal fun PresenceStatus(presence: Presence?, nowMs: Long, modifier: Modifier = Modifier) {
    val shown = presenceDisplay(presence, nowMs) ?: return
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        PresenceDot(shown)
        Text(shown.text, style = body(12, color = Forge.muted), maxLines = 1)
    }
}

/** The 8 dp dot: green online, yellow away, grey offline. */
@Composable
internal fun PresenceDot(shown: app.mjolnir.client.PresenceDisplay) =
    Box(Modifier.size(8.dp).background(when { shown.away -> AWAY_DOT; shown.online -> ONLINE_DOT; else -> OFFLINE_DOT }, CircleShape))

/** A compact button at the mockup's 32 px (34 px for [tall]), primary (accent) or outlined; disabled ones keep their place but do nothing. */
@Composable
internal fun ChatButton(
    label: String, onClick: () -> Unit, modifier: Modifier = Modifier, primary: Boolean = false,
    enabled: Boolean = true, danger: Boolean = false, tall: Boolean = false,
) {
    val shape = Forge.buttonShape
    val fill = if (primary) (if (enabled) Forge.accent else Forge.accent.copy(alpha = 0.3f)) else Color.Transparent
    val ink = when { primary -> Forge.onAccent; danger -> DANGER; enabled -> Forge.text; else -> Forge.muted }
    val line = when { primary -> Color.Transparent; danger -> Color(0xFF5B2626); else -> Forge.border }
    Box(
        modifier.heightIn(min = if (tall) 34.dp else 32.dp).clip(shape).background(fill, shape).border(1.dp, line, shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) { Text(label, style = body(13, if (primary) ForgeFonts.inter600 else ForgeFonts.inter400, ink), maxLines = 1) }
}

/** A dashed rounded outline, as around the mockup's invitation card. */
private fun Modifier.dashedBorder(color: Color, radius: Float = 10f): Modifier = drawBehind {
    val stroke = Stroke(1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())))
    drawRoundRect(color, Offset(0.5f, 0.5f), Size(size.width - 1f, size.height - 1f), CornerRadius(radius.dp.toPx()), style = stroke)
}

/**
 * The chat area of the new layout: the server on screen ([ChatsUi.server]: its channel column, the conversation and the
 * member pane) or Home (the DM column with the Friends page or the DM open, and Active now), and their dialogs.
 */
@Composable
fun ChatsTabContent(ui: ChatsUi, actions: ChatsActions, now: () -> Long = System::currentTimeMillis) {
    var managedRoom by remember { mutableStateOf<VoiceRoom?>(null) } // the room whose options are open
    var newRoomIn by remember { mutableStateOf<Space?>(null) } // the server a *New voice room* dialog is open for
    var newChatIn by remember { mutableStateOf<Pair<Space, String?>?>(null) } // *New chat…* / *New channel*, and the category of a "+"
    var newChannelVoice by remember { mutableStateOf(false) } // *New voice channel*: the dialog opens on Voice channel
    var spaceDialog by remember { mutableStateOf<SpaceDialog?>(null) }
    var finding by remember { mutableStateOf(false) } // Home's *Find a conversation*
    var edit by remember { mutableStateOf<Pair<Space, app.mjolnir.client.ChannelMenuOpen>?>(null) } // the channel menu's New category / Edit dialogs
    val covered = managedRoom != null || newRoomIn != null || newChatIn != null || spaceDialog != null || finding || edit != null
    val openDialog = { d: SpaceDialog -> actions.onSpaceDialog(d); spaceDialog = d }
    val open = app.mjolnir.desktop.ui.shell.ServerOpeners(
        onSpaceDialog = openDialog, onNewChat = { s, cat -> newChannelVoice = false; newChatIn = s to cat },
        // On a relay with servers, a voice channel is made in the same New channel dialog.
        onNewRoom = { if (ui.servers) { newChannelVoice = true; newChatIn = it to null } else newRoomIn = it }, onManageRoom = { managedRoom = it },
        onMenu = { s, picked ->
            when (picked) {
                is app.mjolnir.client.ChannelMenuOpen.NewChannel -> { newChannelVoice = picked.kind == app.mjolnir.client.NewChannelKind.VOICE; newChatIn = s to picked.categoryId }
                app.mjolnir.client.ChannelMenuOpen.Invite -> openDialog(SpaceDialog.Settings(s, ServerSettingsTab.INVITES))
                is app.mjolnir.client.ChannelMenuOpen.Pin -> actions.onPin(s, picked.itemId)
                is app.mjolnir.client.ChannelMenuOpen.Unpin -> actions.onUnpin(s, picked.itemId)
                is app.mjolnir.client.ChannelMenuOpen.DeleteCategory -> openDialog(
                    SpaceDialog.Confirm(Messages.deleteCategoryConfirm(picked.category.name), Messages.DELETE) { actions.serverEdits(s).onDeleteCategory(picked.category) },
                )
                else -> edit = s to picked
            }
        },
    )
    val clock = rememberMinuteClock(now)
    Box(Modifier.fillMaxSize()) {
        val server = ui.server?.let { app.mjolnir.desktop.ui.shell.serverOf(ui, it) }
        if (server != null) {
            app.mjolnir.desktop.ui.shell.ServerView(server, ui, actions, open, clock) { ConversationPane(ui, actions, membersToggle = true, covered = covered, now = now) }
        } else {
            app.mjolnir.desktop.ui.shell.HomeView(
                ui, actions, onFind = { finding = true },
                conversation = { ConversationPane(ui, actions, membersToggle = false, covered = covered, now = now) },
                friendsPage = { ui.home?.let { FriendsTabContent(it.friends, actions.home.friends) } }, nowMs = clock,
            )
        }
        if (finding) app.mjolnir.desktop.ui.shell.FindConversationDialog(
            ui, onPick = { finding = false; actions.onSelect(it.id) }, onClose = { finding = false },
            onStart = { finding = false; actions.home.friends.onMessage(it) },
        )
        managedRoom?.let { VoiceRoomDialog(it, actions.voice, onClose = { managedRoom = null }) }
        newRoomIn?.let { space ->
            NewVoiceRoomDialog(space.name, onCreate = { room -> actions.voice.onCreateRoom(space.id, room); newRoomIn = null }, onClose = { newRoomIn = null })
        }
        newChatIn?.let { (space, category) ->
            NewChatDialog(
                listOf(space), onCreate = { s, name -> actions.onCreateChat(s, name); newChatIn = null },
                onCreateChannel = { s, name -> actions.onCreateChannel(s, name, category); newChatIn = null },
                canMakeChannel = { !ui.servers || Permissions.canCreateChannels(it, ui.selfId) }, channelFirst = category != null,
                channelsOnly = ui.servers, category = category, voiceFirst = newChannelVoice,
                onCreateVoice = if (ui.voice.supported) ({ s, name ->
                    actions.onCreateVoiceChannel?.invoke(s, name, category) ?: actions.voice.onCreateRoom(s.id, name); newChatIn = null
                }) else null,
                onClose = { newChatIn = null },
            )
        }
        edit?.let { (s, picked) ->
            // The live server (the menu's copy goes stale after each change); gone (left, deleted): the dialog closes.
            val space = ui.spaces.firstOrNull { it.id == s.id }
            if (space == null) LaunchedEffect(s.id) { edit = null }
            else ChannelEditDialog(
                picked,
                ServerSettingsUi(space, ui.selfId, ui.chats.filter { it.spaceId == space.id }, ui.voice.rooms[space.id].orEmpty(), emptyList(), null, now(), ui.nicknameOf),
                actions.serverEdits(space), onClose = { edit = null },
            )
        }
        SpaceDialogHost(
            spaceDialog, ui.join, actions.spaces, onClose = { spaceDialog = null }, settings = actions.serverSettings,
            invite = ui.invite, serverFeatures = ui.servers, onOpen = openDialog, clock = now,
        )
    }
}

/** `{inviter} wants to add {name} to {chat}` for the owner, with *Approve* / *Deny*. */
@Composable
internal fun ApprovalCard(invite: ChatInvite, nicknameOf: (Peer) -> String, actions: ChatsActions) {
    val inviter = nicknameOf(invite.inviter)
    val invitee = nicknameOf(invite.invitee)
    val text = buildAnnotatedString {
        val sentence = Messages.inviteApproval(inviter, invitee) + " to ${invite.chatName}"
        append(sentence)
        val bold = SpanStyle(fontFamily = ForgeFonts.inter600)
        addStyle(bold, 0, inviter.length)
        val nameAt = inviter.length + " wants to add ".length
        addStyle(bold, nameAt, nameAt + invitee.length)
    }
    Column(
        Modifier.padding(start = 14.dp, end = 14.dp, bottom = 10.dp).fillMaxWidth().background(Forge.surface, Forge.inputShape)
            .border(1.dp, Forge.accent, Forge.inputShape).padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(text, style = body(13))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ChatButton(Messages.APPROVE, { actions.onApprove(invite) }, Modifier.weight(1f), primary = true)
            ChatButton(Messages.DENY, { actions.onDeny(invite) }, Modifier.weight(1f))
        }
    }
}

/** `You're invited to {chat}` (its space) with *Join* / *Decline*. */
@Composable
internal fun InvitationCard(invite: ChatInvite, actions: ChatsActions) {
    val text = buildAnnotatedString {
        val head = Messages.invitedTo(invite.chatName)
        append(head)
        addStyle(SpanStyle(fontFamily = ForgeFonts.inter600, color = Forge.text), head.length - invite.chatName.length, head.length)
        append(" (${invite.spaceName})")
    }
    Column(
        Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp).fillMaxWidth().dashedBorder(Forge.dashed)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(text, style = body(12, color = Forge.muted))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ChatButton(Messages.JOIN, { actions.onJoin(invite) }, Modifier.weight(1f), primary = true)
            ChatButton(Messages.DECLINE, { actions.onDecline(invite) }, Modifier.weight(1f))
        }
    }
}

// ---- the conversation ----

/** The conversation pane: the header, the messages, and the composer (or the admin's *Join*). [membersToggle] shows the member pane's toggle. */
@OptIn(ExperimentalFoundationApi::class, ExperimentalComposeUiApi::class)
@Composable
internal fun ConversationPane(ui: ChatsUi, actions: ChatsActions, membersToggle: Boolean, covered: Boolean = false, now: () -> Long = System::currentTimeMillis) {
    val chat = ui.selected
    if (chat == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val serverId = ui.server
            val text = when {
                // A server on a relay with servers: its text channels (no private chats), made with Manage channels.
                ui.servers && serverId != null -> if (ui.chats.none { it.spaceId == serverId }) {
                    Messages.noChannelsYet(ui.spaces.firstOrNull { it.id == serverId }?.let { Permissions.canCreateChannels(it, ui.selfId) } == true)
                } else Messages.CHOOSE_A_CHAT
                ui.chats.isEmpty() -> Messages.noChatsYet(Messages.NEW_CHAT_PC)
                else -> Messages.CHOOSE_A_CHAT
            }
            Text(text, style = body(14, color = Forge.muted))
        }
        return
    }
    val isAdmin = chat.spaceId in ui.adminSpaceIds
    // Deleting others' messages: the admin, or Delete others' messages on a relay with servers.
    val moderator = isAdmin || ui.spaces.firstOrNull { it.id == chat.spaceId }?.let { Permissions.can(it, Permission.DELETE_MESSAGES, ui.selfId) } == true
    var editing by remember(chat.id) { mutableStateOf<ChatMessage?>(null) }
    var info by remember(chat.id) { mutableStateOf<ChatMessage?>(null) }
    var viewing by remember(chat.id) { mutableStateOf<Pair<ChatMessage, Attachment>?>(null) }
    // A dialog of the chat area ([covered]) counts too: videos pause under it and Ctrl+V sends nothing.
    val overlay = info != null || viewing != null || covered
    SideEffect { actions.onOverlayChange(overlay) }
    DisposableEffect(Unit) { onDispose { actions.onOverlayChange(false) } }
    val latestOwn = remember(ui.messages, ui.selfId) { latestOwnMessage(ui.messages, ui.selfId) }
    val names = remember(ui.members, ui.messages) {
        (ui.messages.map { it.author } + ui.members).associateBy { it.deviceId } + ui.members.associateBy { it.deviceId }
    }
    val nameOf = { id: String -> names[id]?.let(ui.nicknameOf) ?: "Someone" }
    val pending = ui.pending.filter { it.chatId == chat.id }
    val dropTarget = remember(actions.onDropFiles) {
        object : DragAndDropTarget {
            override fun onDrop(event: DragAndDropEvent): Boolean {
                val data = event.dragData() as? DragData.FilesList ?: return false
                actions.onDropFiles(data.readFiles().mapNotNull { runCatching { File(URI(it)) }.getOrNull() })
                return true
            }
        }
    }
    // Files dropped on a chat you're in are sent there (else they go to the Send tab, like anywhere in the window).
    val drop = if (chat.member) Modifier.dragAndDropTarget(shouldStartDragAndDrop = { it.dragData() is DragData.FilesList }, target = dropTarget) else Modifier
    // Videos play only wholly inside the list and with nothing over the conversation (ruling CV-R2).
    val listBounds = remember { mutableStateOf<Rect?>(null) }
    CompositionLocalProvider(LocalVideoStage provides VideoStage(listBounds, covered = ui.overlayOpen || overlay)) {
        Column(Modifier.fillMaxSize().then(drop)) {
            ConversationHeader(chat, ui, actions, membersToggle)
            (ui.notice ?: ui.info)?.let {
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(it, Modifier.weight(1f), style = body(13, color = if (ui.notice != null) Forge.error else Forge.muted))
                    ForgeTextButton("Close", muted = true, onClick = actions.onDismissNotice)
                }
            }
            val listState = rememberLazyListState()
            val hint = emptyChannelHint(chat, ui.messages)?.takeIf { pending.isEmpty() } // an open channel nobody has written in yet
            val count = ui.messages.size + pending.size + (if (hint != null) 1 else 0)
            LaunchedEffect(chat.id, count) { if (count > 0) listState.scrollToItem(count - 1) } // the newest message
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth().onGloballyPositioned { listBounds.value = it.boundsInWindow() }, state = listState,
                // Rows carry 8 dp of their own on the left, for a mention's amber edge (the artboard's 18 dp margin in all).
                contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 10.dp, end = 18.dp, top = 6.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                hint?.let { item(key = "channel-hint") { Box(Modifier.padding(top = 10.dp)) { SystemLine(it) } } }
                itemsIndexed(ui.messages, key = { _, m -> m.id }) { i, m ->
                    val event = m.event
                    if (event != null) Box(Modifier.padding(top = 10.dp)) { SystemLine(Messages.systemLine(m, ui.selfId, nameOf)) }
                    else MessageRow(
                        m, mine = m.author.deviceId == ui.selfId, byAdmin = moderator, ui, actions, onEdit = { editing = it }, onInfo = { info = it },
                        receiptLine = if (m.id == latestOwn?.id) receiptLineOf(m, ui) else "",
                        onOpen = { a -> viewing = m to a },
                        header = startsGroup(ui.messages.getOrNull(i - 1), m), now = now(),
                    )
                }
                val selfName = ui.members.firstOrNull { it.deviceId == ui.selfId }?.let(ui.nicknameOf) ?: Messages.YOU
                val continues = pendingContinues(ui.messages.lastOrNull(), ui.selfId, now())
                itemsIndexed(pending, key = { _, p -> "pending-${p.id}" }) { i, p ->
                    PendingSendBubbles(p, onDismiss = { actions.onDismissSend(p.id) }, selfId = ui.selfId.orEmpty(), name = selfName, header = i == 0 && !continues)
                }
            }
            if (chat.member) {
                Composer(chat, editing, ui, actions, onDone = { editing = null })
            } else if (isAdmin) {
                Row(
                    Modifier.fillMaxWidth().background(Forge.strip).drawBehind { drawLine(Forge.border, Offset.Zero, Offset(size.width, 0f), 1.dp.toPx()) }
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(Messages.ADMIN_VIEW_JOIN, Modifier.weight(1f), style = body(13, color = Forge.muted))
                    ChatButton(Messages.JOIN, actions.onAdminJoin, primary = true, tall = true)
                }
            }
        }
    }
    info?.let { MessageInfoDialog(it, ui, actions, onClose = { info = null }) }
    viewing?.let { (m, a) -> ImageViewer(a, ui.media, ui.animate, onDownload = { actions.onDownload(m, listOf(a)) }, onClose = { viewing = null }) }
}

/** The line under your latest message ("Read by Ann · Seen by Bo"), or empty while nobody has seen it. */
private fun receiptLineOf(m: ChatMessage, ui: ChatsUi): String = receiptLineFor(m, ui.receipts, ui.members, ui.nicknameOf)

/** ⋯ → *Info*: who has read and who has only seen the message, with times. */
@Composable
private fun MessageInfoDialog(m: ChatMessage, ui: ChatsUi, actions: ChatsActions, onClose: () -> Unit) {
    val r = messageReceipts(m, ui.receipts, ui.members)
    val times by produceState(emptyList<MessageReceipt>(), m.id) { value = actions.onLoadReceipts(m) } // this message's own times, not the member's latest
    ForgeModal(onDismiss = onClose) {
        Column(Modifier.semantics { contentDescription = "Message info" }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(Messages.INFO, style = androidx.compose.material3.MaterialTheme.typography.titleMedium)
            for ((label, list, at) in listOf(
                Triple(Messages.READ, r.read, { rc: Receipt -> times.firstOrNull { it.deviceId == rc.deviceId }?.readAtEpochMs }),
                Triple(Messages.SEEN, r.seen, { rc: Receipt -> times.firstOrNull { it.deviceId == rc.deviceId }?.seenAtEpochMs }),
            )) {
                ForgeSectionLabel(label)
                if (list.isEmpty()) Text(Messages.NOBODY_YET, style = body(13, color = Forge.muted))
                else if (label == Messages.SEEN && ui.selected?.kind == ChatKind.OPEN) {
                    val names = list.mapNotNull { rc -> ui.members.firstOrNull { it.deviceId == rc.deviceId }?.let(ui.nicknameOf) }
                    Text(Messages.seenBySummary(names), style = body(14))
                } else for (rc in list) {
                    val name = ui.members.firstOrNull { it.deviceId == rc.deviceId }?.let(ui.nicknameOf) ?: continue
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(name, style = body(14))
                        at(rc)?.let { Text(clockTime(it), style = body(13, color = Forge.muted)) }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { ForgeSecondaryButton("Close", onClick = onClose) }
        }
    }
}

/** The header's note on a channel: who can see it (`Only D&D can see this channel.`, or everyone in the server). */
internal fun channelNote(chat: ChatSummary, space: Space?): String {
    val access = chat.access ?: space?.categories?.firstOrNull { it.id == chat.categoryId }?.access
    return if (access != null && space != null) lockedNote(space, access) else Messages.channelHint(chat.spaceName)
}

/**
 * The conversation header (the DesktopServer artboard): `# name | Everyone in {server} can see this channel.` (who may see
 * a locked one), a private chat's or DM's own line; then Call, Invite…, the chat's ⋯ and the members toggle.
 */
@Composable
private fun ConversationHeader(chat: ChatSummary, ui: ChatsUi, actions: ChatsActions, membersToggle: Boolean) {
    val owner = if (chat.ownerId == ui.selfId) "you" else ui.members.firstOrNull { it.deviceId == chat.ownerId }?.let(ui.nicknameOf) ?: "someone"
    val count = ui.members.size
    val space = ui.spaces.firstOrNull { it.id == chat.spaceId }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).drawBehind { drawLine(Forge.border, Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx()) }
            .padding(start = 18.dp, end = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val open = chat.kind == ChatKind.OPEN
        if (open) Text("#", style = body(20, color = Forge.muted))
        Text(ui.titleOf(chat).let { if (open) it.removePrefix("# ") else it }, style = titleStyle(16), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 260.dp))
        val line = when (chat.kind) {
            ChatKind.DM -> Messages.DIRECT_MESSAGE
            ChatKind.GROUP_DM -> "Group DM · ${Messages.nMembers(count)}"
            ChatKind.OPEN -> channelNote(chat, space)
            else -> "${Messages.PRIVATE_CHAT} · ${Messages.nMembers(count)} · owner: $owner"
        }
        Text(
            line, style = body(13, color = Forge.muted), maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).drawBehind { drawLine(Forge.border, Offset(0f, 2.dp.toPx()), Offset(0f, size.height - 2.dp.toPx()), 1.dp.toPx()) }.padding(start = 10.dp),
        )
        if (ui.friends && isDirect(chat) && chat.member) {
            val going = ui.groupCalls[chat.id]
            when {
                chat.kind == ChatKind.DM -> ChatButton(Messages.CALL, { actions.onCall(chat) }, tall = true)
                going != null && ui.voice.active?.roomId != going.roomId -> ChatButton(Messages.CALL_IN_PROGRESS_JOIN, { actions.onJoinCall(chat) }, primary = true, tall = true)
                going == null -> ChatButton(Messages.START_CALL, { actions.onCall(chat) }, tall = true)
            }
        }
        if (canInvite(chat)) ChatButton(Messages.INVITE, actions.onInvite, tall = true)
        Box(
            Modifier.size34().clip(Forge.buttonShape).semantics { contentDescription = "Chat settings" }.clickable(role = Role.Button, onClick = actions.onSettings),
            contentAlignment = Alignment.Center,
        ) { Text("⋯", style = body(16, color = Forge.muted)) }
        if (membersToggle && app.mjolnir.desktop.ui.shell.sidePaneShows(app.mjolnir.desktop.ui.shell.windowWidth())) {
            app.mjolnir.desktop.ui.shell.IconButton(
                app.mjolnir.desktop.ui.shell.ShellIcons.members, if (ui.showMembers) Messages.HIDE_MEMBER_LIST else Messages.SHOW_MEMBER_LIST,
                onClick = actions.onToggleMembers, tint = if (ui.showMembers) Forge.text else Forge.muted,
                fill = if (ui.showMembers) Forge.selected else Color.Transparent, visual = 34.dp,
            )
        }
    }
}

private fun Modifier.size34() = this.then(Modifier.width(34.dp).heightIn(min = 34.dp))

@Composable
private fun SystemLine(text: String) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Text(text, style = body(12, color = Forge.muted), textAlign = TextAlign.Center)
    }
}

private class MenuItem(val label: String, val danger: Boolean, val onClick: () -> Unit)

/**
 * One message as a flat row (the DesktopServer artboard, ruling R-L1a): the avatar, then the name and time on one line,
 * the text, its attachments and (under your latest) the receipt line; the ⋯ menu at the end. A row that continues its
 * author's run ([header] false) keeps only the text and what follows. A message that mentions you gets an amber edge.
 */
@Composable
private fun MessageRow(
    m: ChatMessage, mine: Boolean, byAdmin: Boolean, ui: ChatsUi, actions: ChatsActions, onEdit: (ChatMessage) -> Unit,
    onInfo: (ChatMessage) -> Unit, receiptLine: String, onOpen: (Attachment) -> Unit, header: Boolean = true, now: Long = System.currentTimeMillis(),
) {
    var menuOpen by remember(m.id) { mutableStateOf(false) }
    val firstLink = remember(m.text) { m.text?.let { t -> linkify(t).filterIsInstance<TextPart.Link>().firstOrNull()?.url } }
    val items = buildList {
        if (!m.deleted) {
            if (m.attachments.isNotEmpty()) add(MenuItem(Messages.DOWNLOAD, false) { actions.onDownload(m, m.attachments) })
            firstLink?.let { add(MenuItem(Messages.COPY_LINK, false) { actions.onCopy(it) }) }
            if (mine) add(MenuItem(Messages.INFO, false) { onInfo(m) })
            if (mine && m.text != null) add(MenuItem(Messages.EDIT, false) { onEdit(m) })
            if (mine || byAdmin) add(MenuItem(Messages.DELETE, true) { actions.onDeleteMessage(m) })
        }
    }
    val edited = m.editedAtEpochMs != null && !m.deleted
    val mentionsMe = !m.deleted && ui.selfId != null && ui.selfId in m.mentions && !mine
    val edge = if (mentionsMe) {
        Modifier.background(Forge.accentGlow, RoundedCornerShape(4.dp)).drawBehind { drawRect(Forge.accent, size = Size(3.dp.toPx(), size.height)) }
    } else Modifier
    Row(
        Modifier.fillMaxWidth().padding(top = if (header) 12.dp else 0.dp).then(edge).padding(start = 8.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.Top,
    ) {
        val name = ui.nicknameOf(m.author)
        Box(Modifier.width(38.dp)) { if (header) app.mjolnir.desktop.ui.shell.Avatar(m.author.deviceId, name, 38.dp) }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (header) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(name, Modifier.alignByBaseline(), style = body(14, ForgeFonts.inter600), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(messageTime(m.sentAtEpochMs, now) + if (edited) " · ${Messages.EDITED}" else "", Modifier.alignByBaseline(), style = body(12, color = Forge.muted), maxLines = 1)
                }
            }
            if (m.deleted || m.attachments.isEmpty() || !m.text.isNullOrBlank()) MessageText(m, ui, actions)
            if (!m.deleted && m.attachments.isNotEmpty()) {
                MessageAttachments(m, mine, ui.media, ui.animate, onOpen = onOpen, onDownload = { actions.onDownload(m, it) }, video = ui.video)
            }
            if (edited && !header) Text(Messages.EDITED, style = body(11, color = Forge.muted))
            if (receiptLine.isNotEmpty()) Text(receiptLine, style = body(11, color = Forge.muted))
        }
        if (items.isNotEmpty()) {
            Row(verticalAlignment = Alignment.Top) {
                Box(
                    Modifier.padding(horizontal = 4.dp).size34().clip(Forge.buttonShape)
                        .semantics { contentDescription = "Message menu" }.clickable(role = Role.Button) { menuOpen = !menuOpen },
                    contentAlignment = Alignment.Center,
                ) { Text("⋯", style = body(16, color = Forge.muted)) }
                if (menuOpen) {
                    Column(
                        Modifier.width(170.dp).background(Forge.surface, RoundedCornerShape(10.dp)).border(1.dp, Forge.dashed, RoundedCornerShape(10.dp)).padding(6.dp),
                    ) {
                        for (item in items) {
                            Text(
                                item.label, style = body(13, color = if (item.danger) DANGER else Forge.text),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 34.dp).clip(RoundedCornerShape(6.dp))
                                    .clickable(role = Role.Button) { menuOpen = false; item.onClick() }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** A message's plain text with links and mention chips, or the italic deleted label. */
@Composable
private fun MessageText(m: ChatMessage, ui: ChatsUi, actions: ChatsActions) {
    if (m.deleted) {
        Text(Messages.deletedLabel(m), style = body(14, color = Forge.muted).copy(fontStyle = FontStyle.Italic))
    } else {
        val segments = remember(m.text, m.mentions, ui.members, ui.nicknameOf) { messageSegments(m.text.orEmpty(), m.mentions, ui.members, ui.nicknameOf) }
        Text(linked(segments, actions.onOpenLink), style = body(14).copy(lineHeight = 20.sp))
    }
}

/** [segments] with links styled and opening through [open], and mentions as amber chips. */
private fun linked(segments: List<Segment>, open: (String) -> Unit): AnnotatedString = buildAnnotatedString {
    val style = TextLinkStyles(SpanStyle(color = Forge.accent, textDecoration = TextDecoration.Underline))
    val chip = SpanStyle(color = Forge.accent, background = Forge.accentGlow, fontFamily = ForgeFonts.inter600)
    for (seg in segments) {
        val url = seg.link
        if (url != null) withLink(LinkAnnotation.Url(url, style) { open(url) }) { append(seg.text) }
        else if (seg.mention) withStyle(chip) { append(seg.text) }
        else append(seg.text)
    }
}

// ---- the composer ----

/** The text field with *Send* (or *Save* / *Cancel* while [editing] a message); Enter sends, Shift+Enter breaks the line; 4,000 code points at most. */
@Composable
private fun Composer(chat: ChatSummary, editing: ChatMessage?, ui: ChatsUi, actions: ChatsActions, onDone: () -> Unit) {
    // Editing starts from the text as shown here (nicknames), with the message's mentions already picked.
    val start = remember(chat.id, editing?.id) { editing?.let { mentionSpans(it.text.orEmpty(), it.mentions, ui.members, ui.nicknameOf).text }.orEmpty() }
    var text by remember(chat.id, editing?.id) { mutableStateOf(start) }
    // Only members picked from the picker are mentions; typing "@Name" yourself is plain text.
    var picks by remember(chat.id, editing?.id) { mutableStateOf(editing?.let(MentionPicks::of) ?: MentionPicks()) }
    val query = mentionQuery(text)
    val candidates = if (query == null) emptyList() else mentionCandidates(ui.members, ui.selfId, query, ui.nicknameOf)
    fun pick(peer: Peer) {
        val shown = ui.nicknameOf(peer)
        text = capCodePoints(insertMention(text, shown), Limits.MAX_CHAT_TEXT_LENGTH)
        picks = picks.with(peer.deviceId)
    }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val canSend = text.isNotBlank() && !busy
    fun submit() {
        if (!canSend) return
        val (sending, mentions) = picks.outgoing(text, ui.members, ui.selfId, ui.nicknameOf)
        busy = true
        scope.launch {
            try {
                val ok = if (editing != null) actions.onSaveEdit(editing, sending, mentions) else actions.onSend(sending.trim(), mentions)
                if (ok) { text = ""; picks = MentionPicks(); onDone() }
            } finally {
                busy = false
            }
        }
    }
    Column(Modifier.fillMaxWidth()) {
    if (candidates.isNotEmpty()) MentionPicker(candidates, ui.nicknameOf, ::pick)
    // The artboard's composer: one rounded box holding *Attach*, the field and *Send*.
    val box = RoundedCornerShape(12.dp)
    Row(
        Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, bottom = 18.dp).background(Forge.surface, box).border(1.dp, Forge.border, box).padding(6.dp),
        verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (editing == null) {
            Box(
                Modifier.width(44.dp).heightIn(min = 40.dp).clip(RoundedCornerShape(9.dp)).background(Forge.selected, RoundedCornerShape(9.dp))
                    .semantics { contentDescription = "Attach" }
                    .clickable(role = Role.Button, onClick = actions.onAttach),
                contentAlignment = Alignment.Center,
            ) { Text("+", style = body(18)) }
        }
        BasicTextField(
            value = text, onValueChange = { text = capCodePoints(it, Limits.MAX_CHAT_TEXT_LENGTH) },
            textStyle = body(14), cursorBrush = SolidColor(Forge.accent),
            modifier = Modifier.weight(1f).trackTextFocus().onPreviewKeyEvent { e ->
                if (e.type == KeyEventType.KeyDown && e.key == Key.Enter && !e.isShiftPressed) {
                    if (candidates.isNotEmpty()) pick(candidates.first()) else submit() // Enter takes the first match while the picker is open
                    true
                } else false
            },
            decorationBox = { inner ->
                Box(
                    Modifier.fillMaxWidth().heightIn(min = 40.dp, max = 140.dp).padding(horizontal = 6.dp, vertical = 10.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (text.isEmpty()) Text(Messages.messageChat(if (chat.kind == ChatKind.OPEN) "#${chat.name}" else ui.titleOf(chat)), style = body(14, color = Forge.muted), maxLines = 1)
                    inner()
                }
            },
        )
        if (editing != null) {
            ChatButton("Cancel", onDone, Modifier.heightIn(min = 40.dp))
            ChatButton("Save", ::submit, Modifier.heightIn(min = 40.dp), primary = true, enabled = canSend)
        } else {
            Box(Modifier.heightIn(min = 40.dp)) { ChatButton("Send", ::submit, Modifier.heightIn(min = 40.dp), primary = true, enabled = canSend) }
        }
    }
    }
}

/** The members matching what follows the `@`, above the composer. */
@Composable
private fun MentionPicker(candidates: List<Peer>, nicknameOf: (Peer) -> String, onPick: (Peer) -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp).background(Forge.surface, RoundedCornerShape(10.dp))
            .border(1.dp, Forge.dashed, RoundedCornerShape(10.dp)).padding(6.dp).semantics { contentDescription = "Mention picker" },
    ) {
        for (peer in candidates) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 34.dp).clip(RoundedCornerShape(6.dp)).clickable(role = Role.Button) { onPick(peer) }.padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(nicknameOf(peer), Modifier.weight(1f), style = body(13, color = Forge.accent), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(kindLabel(peer), style = body(12, color = Forge.muted))
            }
        }
    }
}

// ---- the stateful tab ----

private sealed interface ChatDialog {
    data object NewDm : ChatDialog
    data object AddPeople : ChatDialog
    data object Settings : ChatDialog
    data object Invite : ChatDialog
}

/**
 * The chat area wired to the [AppController]: the server on screen ([AppController.selectedServer]) or Home, the chat
 * open (read while visible), Home's Friends page and Active now, the server dialogs, and the chat dialogs.
 * [friendsPage]: Home shows the Friends page ([onFriendsPage] opens it); [onChat] shows a chat picked in the list;
 * [onSettings] is the user panel's gear.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChatsTab(
    c: AppController, parent: java.awt.Component? = null, onSettings: () -> Unit = {},
    friendsPage: Boolean = false, onFriendsPage: () -> Unit = {}, onChat: () -> Unit = {},
) {
    val chats by c.chats.chats.collectAsState()
    val invites by c.chats.invites.collectAsState()
    val unread by c.chats.unread.collectAsState()
    val unreadMentions by c.chats.unreadMentions.collectAsState()
    val selectedId by c.selectedChat.collectAsState()
    val server by c.selectedServer.collectAsState()
    val showMembers by c.memberPaneShown.collectAsState()
    val spaces by c.spaces.spaces.collectAsState()
    val selfId by c.selfId.collectAsState() // the person when signed in, this PC in device mode
    val nicknames by c.nicknames.changes.collectAsState()
    val notice by c.chatNotice.collectAsState()
    val showing by c.windowShowing.collectAsState()
    val pending by c.chats.pendingSends.collectAsState()
    val info by c.chatInfo.collectAsState()
    val selected = chats.firstOrNull { it.id == selectedId }
    val id = selected?.id
    val messages by remember(id) { id?.let(c.chats::messages) ?: MutableStateFlow(emptyList()) }.collectAsState()
    val members by remember(id) { id?.let(c.chats::members) ?: MutableStateFlow(emptyList()) }.collectAsState()
    val presence by c.chats.presence.collectAsState()
    val voiceRooms by c.voice.rooms.collectAsState()
    val serverFeatures by c.serverFeatures.collectAsState()
    val config by c.config.collectAsState()
    val voiceSupported by c.voice.supported.collectAsState()
    val voiceActive by c.voice.active.collectAsState()
    val voiceNotice by c.voiceNotice.collectAsState()
    val receipts by remember(id) { id?.let(c.chats::receipts) ?: MutableStateFlow(emptyList()) }.collectAsState()
    val friendFeatures by c.friendFeatures.collectAsState()
    val friendsView by c.friends.view.collectAsState()
    val friendsNotice by c.friendsNotice.collectAsState()
    val groupCalls by c.calls.groupCalls.collectAsState()
    val relayStatus by c.relayStatus.collectAsState()
    val accountState by c.account.state.collectAsState()
    val join by c.spaces.join.collectAsState()
    val invite by c.spaces.invite.collectAsState()
    val spaceNotice by c.spaces.notice.collectAsState()
    val serverInvites by c.spaces.serverInvites.collectAsState()
    val createdLink by c.spaces.createdLink.collectAsState()
    val pins by c.pins.pins.collectAsState()
    val pinsAvailable by c.pins.available.collectAsState()
    // The server on screen: this person's pins there, read fresh (another device may have changed them while offline).
    LaunchedEffect(server, serverFeatures) { val s = server; if (s != null && serverFeatures) c.refreshPins(s) }
    var friendsTab by remember { mutableStateOf(app.mjolnir.client.FriendsTab.ONLINE) }
    var accountNotice by remember { mutableStateOf<String?>(null) }
    var dialog by remember { mutableStateOf<ChatDialog?>(null) }
    var conversationOverlay by remember { mutableStateOf(false) }
    // Ctrl+V sends files to the open chat only while no dialog or viewer covers it (MainWindow asks chatPasteTarget).
    SideEffect { c.chatOverlayOpen = dialog != null || conversationOverlay }
    DisposableEffect(c) { onDispose { c.chatOverlayOpen = false } }
    val nicknameOf = { p: Peer -> nicknames.nicknameOr(p.deviceId, p.name) }
    val adminSpaceIds = spaces.filter { it.adminId == selfId }.mapTo(HashSet()) { it.id }
    // A DM is named by the other person, a group DM by its name or members (cached with each chat's sync).
    val titleOf = { chat: ChatSummary ->
        if (isDirect(chat)) chatDisplayName(chat, if (chat.id == id) members else c.chats.members(chat.id).value, selfId, nicknameOf) else chatTitle(chat)
    }
    val now = rememberMinuteClock(System::currentTimeMillis)
    val allRooms = voiceRooms.values.flatten()
    val roomWhere = { roomId: String ->
        allRooms.firstOrNull { it.id == roomId }?.let { r -> spaces.firstOrNull { it.id == r.spaceId }?.let { Messages.roomInServer(r.name, it.name) } ?: r.name }
    }

    LaunchedEffect(Unit) { c.chats.refresh(); c.chats.refreshInvites(); c.spaces.refresh() }
    LaunchedEffect(friendFeatures) { if (friendFeatures) c.friends.refresh() }
    // A server on screen without a chat of it open: its last one, else its first channel (once its chats are listed).
    LaunchedEffect(server, chats) {
        val s = server
        if (s != null && (selected == null || selected.spaceId != s || isDirect(selected))) c.selectServer(s)
    }
    // The chat on screen: a chat of the server open, or at Home a DM unless the Friends page shows (the DM is only remembered then).
    val onScreen = selected?.takeIf { s -> if (server != null) s.spaceId == server && !isDirect(s) else !friendsPage && isDirect(s) }?.id
    // The chat on screen is open: its messages are read, and do not notify.
    DisposableEffect(onScreen, showing) { // a minimised window shows nothing: not open, not read
        if (onScreen != null && showing) c.chats.openChat.value = onScreen
        onDispose { c.chats.openChat.compareAndSet(onScreen, null) }
    }
    LaunchedEffect(id) { if (id != null) c.chats.sync(id) }
    LaunchedEffect(onScreen, messages.lastOrNull()?.rev, selected?.member, showing) {
        if (onScreen != null && showing && selected?.member == true) try { c.chats.markRead(onScreen) } catch (_: RelayException) { /* the next change tries again */ }
    }

    fun run(block: suspend app.mjolnir.client.ChatController.() -> Unit) { c.scope.launch { c.chatCall(block) } }
    val spacesActions = remember(c) {
        SpacesActions(
            onCreate = c.spaces::create, onJoin = { c.spaces.join(it) },
            onInvite = { c.spaces.invite(it.id) }, onDismissInvite = c.spaces::dismissInvite,
            onRemove = { space, member -> c.spaces.remove(space.id, member.deviceId) },
            onLeave = { c.spaces.leave(it.id) }, onRename = { space, name -> c.spaces.rename(space.id, name) },
            onDelete = { c.spaces.delete(it.id) }, onMakeAdmin = { space, member -> c.spaces.makeAdmin(space.id, member.deviceId) },
            onTakeOver = { c.spaces.takeOver(it.id) },
            onDismissNotice = { c.spaces.dismissNotice(); accountNotice = null }, onDismissJoin = c.spaces::dismissJoin,
            onCreateChat = c::createChat,
            onResetPin = { space, member, pin -> c.resetPin(space.id, member.deviceId, pin) { accountNotice = it } },
        )
    }
    val actions = ChatsActions(
        onSelect = { c.selectChat(it); onChat() },
        onApprove = { i -> run { approveInvite(i.id) } },
        onDeny = { i -> run { denyInvite(i.id) } },
        onJoin = { i -> c.scope.launch { c.chatCall { joinInvite(i.id) }?.let { c.selectChat(i.chatId) } } },
        onDecline = { i -> run { declineInvite(i.id) } },
        onSend = { text, mentions -> id != null && c.chatCall { send(id, text, mentions) } != null },
        onSaveEdit = { m, text, mentions -> c.chatCall { edit(m.chatId, m.id, text, mentions) } != null },
        onLoadReceipts = { m -> try { c.chats.messageReceipts(m.chatId, m.id) } catch (_: RelayException) { emptyList() } },
        onDeleteMessage = { m -> run { delete(m.chatId, m.id) } },
        onCopy = ::copyToClipboard,
        onOpenLink = { url -> c.scope.launch(Dispatchers.IO) { try { browseWithSystem(URI(url)) } catch (_: Exception) {} } },
        onInvite = { dialog = ChatDialog.Invite },
        onSettings = { dialog = ChatDialog.Settings },
        onAdminJoin = { if (id != null) run { adminJoinChat(id) } },
        onDismissNotice = c::dismissChatNotice,
        onDownload = c::downloadChatFiles,
        onAttach = {
            val chooser = JFileChooser().apply { fileSelectionMode = JFileChooser.FILES_AND_DIRECTORIES; isMultiSelectionEnabled = true; dialogTitle = "Attach" }
            if (id != null && chooser.showOpenDialog(parent) == JFileChooser.APPROVE_OPTION) c.sendChatFiles(id, chooser.selectedFiles.toList())
        },
        onDropFiles = { files -> if (id != null) c.sendChatFiles(id, files) },
        onDismissSend = c.chats::dismissSend,
        onOverlayChange = { conversationOverlay = it },
        onToggleCategory = c::toggleCategory,
        onNewDm = { dialog = ChatDialog.NewDm },
        onCall = { chat -> c.callChat(chat, titleOf(chat)) },
        onJoinCall = { chat -> c.joinGroupCall(chat.id, titleOf(chat)) },
        onToggleMembers = c::toggleMemberPane,
        spaces = spacesActions,
        onSpaceDialog = {
            if (it == SpaceDialog.Join || it == SpaceDialog.JoinServer) c.spaces.dismissJoin()
            if (it is SpaceDialog.Settings) { c.spaces.dismissCreatedLink(); c.spaces.dismissNotice() } // an older notice isn't about the dialog
        },
        serverSettings = { d, close ->
            // The live space (the dialog's copy goes stale after each change).
            val space = spaces.firstOrNull { it.id == d.space.id }
            if (space == null) close() else ServerSettingsDialog(
                ServerSettingsUi(
                    space, selfId, chats.filter { it.spaceId == space.id }, voiceRooms[space.id].orEmpty(),
                    serverInvites[space.id].orEmpty(), createdLink, now, nicknameOf, notice = spaceNotice, linkOf = c.spaces::inviteLink,
                ),
                serverSettingsActions(c, space), initialTab = d.tab, onClose = close,
            )
        },
        onCreateChat = c::createChat,
        onCreateChannel = c::createChannel,
        onCreateVoiceChannel = { space, name, category -> c.createVoiceRoom(space.id, name, category) },
        onPin = { space, item -> c.pin(space.id, item) },
        onUnpin = { space, item -> c.unpin(space.id, item) },
        serverEdits = { space -> serverSettingsActions(c, space) },
        home = app.mjolnir.desktop.ui.shell.HomeActions(
            friends = FriendsActions(
                onTab = { friendsTab = it },
                onSendRequest = c::sendFriendRequest,
                onAccept = { c.acceptFriend(it.id) },
                onDecline = { c.declineFriend(it.id) },
                onCancel = { c.cancelFriendRequest(it.id) },
                onMessage = { c.messageFriend(it) },
                onCall = { c.callFriend(it) },
                onUnfriend = { c.unfriend(it.deviceId) },
                onBlock = { c.block(it.deviceId) },
                onDismissNotice = c::dismissFriendsNotice,
            ),
            onFriendsPage = onFriendsPage,
        ),
        voice = VoiceActions(
            onJoin = c::joinVoice, onLeave = c.voice::leave, onMute = c.voice::setMuted, onTalking = c.voice::setTalking,
            onOpenMic = c.voice::setOpenMic, onCreateRoom = c::createVoiceRoom, onRename = { r, n -> c.renameVoiceRoom(r.id, n) }, onDelete = { c.deleteVoiceRoom(it.id) },
            onDismissNotice = c::dismissVoiceNotice, onVoiceSettings = onSettings, onDeafen = c.voice::setDeafened,
        ),
    )
    val home = if (!friendFeatures) null else app.mjolnir.desktop.ui.shell.HomeUi(
        friends = FriendsUi(friendsView, friendsTab, presence, nicknameOf, now = now, notice = friendsNotice, roomName = roomWhere),
        friendsPage = friendsPage,
        activeNow = friendsView.friends.mapNotNull { f ->
            val p = presenceOf(f, presence)
            val roomId = p.voiceRoomId?.takeIf { p.online } ?: return@mapNotNull null
            app.mjolnir.desktop.ui.shell.ActiveFriend(f, nicknameOf(f), roomWhere(roomId) ?: Messages.VOICE, allRooms.firstOrNull { it.id == roomId })
        }.sortedBy { it.name.lowercase() },
    )
    val signedIn = accountState as? app.mjolnir.client.AccountState.SignedIn
    val profile = app.mjolnir.desktop.ui.shell.ProfileUi(selfId.orEmpty(), signedIn?.account?.displayName ?: config.deviceName, relayStatus)

    Box(Modifier.fillMaxSize()) {
        ChatsTabContent(
            ChatsUi(
                chats, invites, unread, selfId, adminSpaceIds, selectedId, messages, members, nicknameOf, notice, receipts, unreadMentions,
                pending = pending, media = c.chatMediaSource, animate = showing, info = info, video = JavaFxVideo,
                overlayOpen = dialog != null, presence = presence,
                voice = VoiceUi(voiceSupported, spaces, voiceRooms, voiceActive, voiceNotice),
                servers = serverFeatures, spaces = spaces, collapsedCategories = config.collapsedCategories,
                friends = friendFeatures, titleOf = titleOf, groupCalls = groupCalls,
                server = server, showMembers = showMembers, profile = profile, home = home,
                join = join, invite = invite, spaceNotice = spaceNotice ?: accountNotice,
                accounts = accountState !is app.mjolnir.client.AccountState.DeviceMode,
                memberCount = { chat -> (if (chat.id == id) members else c.chats.members(chat.id).value).size.takeIf { it > 0 } },
                partnerOf = { chat -> dmPartner(chat, if (chat.id == id) members else c.chats.members(chat.id).value, selfId) },
                groupFaces = { chat -> app.mjolnir.client.groupFaces(if (chat.id == id) members else c.chats.members(chat.id).value, selfId) },
                pins = pins, pinsAvailable = pinsAvailable,
            ),
            actions,
        )
        val close = { dialog = null }
        when (dialog) {
            null -> {}
            ChatDialog.NewDm -> NewDmDialog(friendsView.friends, nicknameOf, onCreate = { people, name -> c.startDirect(people, name); onChat(); close() }, onClose = close)
            ChatDialog.AddPeople -> if (selected != null) {
                val inChat = members.mapTo(HashSet()) { it.deviceId }
                AddPeopleDialog(friendsView.friends.filter { it.deviceId !in inChat }, nicknameOf, onAdd = { c.addToGroupDm(selected.id, it); close() }, onClose = close, note = app.mjolnir.client.addPeopleNote(selected))
            }
            ChatDialog.Invite -> if (selected != null) {
                val space = spaces.firstOrNull { it.id == selected.spaceId }
                ChatInviteDialog(
                    selected.name, selected.spaceName, isOwner = selected.ownerId == selfId,
                    candidates = space?.let { inviteCandidates(it, members, selfId) }.orEmpty(), nicknameOf = nicknameOf,
                    onInvite = { picked -> picked.forEach { p -> run { inviteToChat(selected.id, p.deviceId) } }; close() },
                    onClose = close,
                )
            }
            ChatDialog.Settings -> if (selected != null) {
                ChatSettingsDialog(
                    ChatSettings(
                        selected, members, invites.filter { it.chatId == selected.id }, selfId, selected.spaceId in adminSpaceIds, nicknameOf,
                        ChatSettingsActions(
                            onMute = { muted -> run { setMuted(selected.id, muted) } },
                            onRename = { name -> run { renameChat(selected.id, name) } },
                            onMakeOwner = { p -> run { transferChatOwner(selected.id, p.deviceId) } },
                            onRemove = { p -> run { removeChatMember(selected.id, p.deviceId) } },
                            onLeave = { run { leaveChat(selected.id) }; close() },
                            onDelete = { run { deleteChat(selected.id) }; close() },
                            onApprove = { i -> run { approveInvite(i.id) } },
                            onDeny = { i -> run { denyInvite(i.id) } },
                            onAddPeople = { dialog = ChatDialog.AddPeople },
                        ),
                        presence = presence,
                        space = spaces.firstOrNull { it.id == selected.spaceId },
                        title = titleOf(selected),
                    ),
                    onClose = close,
                )
            }
        }
    }
}

/** Server settings' actions wired to the [AppController]'s spaces controller. */
internal fun serverSettingsActions(c: AppController, space: Space): ServerSettingsActions {
    val s = c.spaces
    return ServerSettingsActions(
        onCreateCategory = { s.createCategory(space.id, it) },
        onRenameCategory = { cat, name -> s.renameCategory(space.id, cat.id, name) },
        onMoveCategory = { cat, delta -> s.moveCategory(space, cat.id, delta) },
        onLockCategory = { cat, access -> s.lockCategory(space.id, cat.id, access) },
        onDeleteCategory = { s.deleteCategory(space.id, it.id) },
        onMoveChat = { chat, cat -> s.placeChat(chat.id, categoryId = cat) },
        onLockChat = { chat, access -> s.placeChat(chat.id, access = access) },
        onMoveRoom = { room, cat -> s.placeRoom(room.id, categoryId = cat) },
        onLockRoom = { room, access -> s.placeRoom(room.id, access = access) },
        onDeleteChat = { chat -> c.scope.launch { c.chatCall { deleteChat(chat.id) } } },
        onDeleteRoom = { room -> c.deleteVoiceRoom(room.id) },
        onRenameChat = { chat, name -> c.scope.launch { c.chatCall { renameChat(chat.id, name) } } },
        onRenameRoom = { room, name -> c.renameVoiceRoom(room.id, name) },
        onCreateRole = { s.createRole(space.id, it) },
        onUpdateRole = { role, req -> s.updateRole(space.id, role.id, req) },
        onDeleteRole = { s.deleteRole(space.id, it.id) },
        onMoveRole = { role, delta -> s.moveRole(space, role.id, delta) },
        onSetMemberRoles = { member, roles -> s.setMemberRoles(space.id, member.deviceId, roles) },
        onKick = { s.remove(space.id, it.deviceId) },
        onLoadInvites = { s.loadInvites(space.id) },
        onCreateInvite = { expiry, uses -> s.createInvite(space.id, expiry, uses) },
        onRevokeInvite = { s.revokeInvite(space.id, it.code) },
        onCopy = ::copyToClipboard,
        onDismissNotice = s::dismissNotice,
    )
}

/**
 * *New channel* (the server's ▾ menu, a category's "+"): with [channelsOnly] (a relay with servers, which hold no private
 * chats) choose *Text channel* or *Voice channel* ([onCreateVoice] null: text only), see who will see it, and name it.
 * Otherwise (an older relay's space, which still has private chats) it is *New chat…*: pick the server (when there are
 * several), choose *Chat* or *Text channel*, and name it.
 */
@Composable
internal fun NewChatDialog(
    spaces: List<Space>, onCreate: (Space, String) -> Unit, onCreateChannel: (Space, String) -> Unit = { _, _ -> },
    /** Whether this person may make a channel in a server ([Permissions.canCreateChannels]); without it only *Chat* shows. */
    canMakeChannel: (Space) -> Boolean = { true },
    /** Opens on *Channel* (a category's "+"). */
    channelFirst: Boolean = false,
    /** A relay with servers: a server holds no private chats, so this makes a text channel and offers no *Chat*. */
    channelsOnly: Boolean = false,
    /** The category of a "+" (null: the server menu's, the relay's first). */
    category: String? = null,
    /** With [channelsOnly]: makes a voice channel; null hides the choice (no voice on this relay). */
    onCreateVoice: ((Space, String) -> Unit)? = null,
    /** Opens on *Voice channel* (*New voice channel*). */
    voiceFirst: Boolean = false,
    onClose: () -> Unit,
) {
    if (channelsOnly) return NewChannelDialog(spaces.firstOrNull(), category, onCreateChannel, onCreateVoice, voiceFirst, onClose)
    var picked by remember { mutableStateOf(spaces.firstOrNull()) }
    var name by remember { mutableStateOf("") }
    var chosenChannel by remember { mutableStateOf(channelFirst || channelsOnly) }
    val channelAllowed = picked?.let(canMakeChannel) == true
    val channel = chosenChannel && channelAllowed
    val valid = picked != null && name.isNotBlank()
    fun create() { if (channel) onCreateChannel(picked!!, name.trim()) else onCreate(picked!!, name.trim()) }
    ForgeModal(onDismiss = onClose) {
        Text(if (channel || channelsOnly) Messages.NEW_TEXT_CHANNEL else Messages.NEW_CHAT_PHONE, style = androidx.compose.material3.MaterialTheme.typography.titleMedium)
        if (spaces.isEmpty()) {
            Text(Messages.NO_SERVER_FOR_CHAT, style = body(13, color = Forge.muted))
        } else {
            if (channelAllowed && !channelsOnly) Row(Modifier.fillMaxWidth().border(1.dp, Forge.border, Forge.buttonShape).clip(Forge.buttonShape), horizontalArrangement = Arrangement.spacedBy(0.dp)) {
                for ((label, isChannel) in listOf(Messages.CHAT_CHOICE to false, Messages.TEXT_CHANNEL to true)) {
                    val on = channel == isChannel
                    Text(
                        label, style = body(13, if (on) ForgeFonts.inter600 else ForgeFonts.inter400, if (on) Forge.onAccent else Forge.text), textAlign = TextAlign.Center,
                        modifier = Modifier.weight(1f).background(if (on) Forge.accent else Color.Transparent)
                            .clickable(role = Role.RadioButton) { chosenChannel = isChannel }.padding(vertical = 8.dp),
                    )
                }
            }
            if (spaces.size > 1) {
                ForgeSectionLabel(Messages.SERVER)
                for (space in spaces) {
                    val on = space.id == picked?.id
                    Text(
                        space.name, style = body(14, if (on) ForgeFonts.inter600 else ForgeFonts.inter400, if (on) Forge.accent else Forge.text),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 36.dp).background(if (on) Forge.panel else Color.Transparent, Forge.rowShape)
                            .clickable(role = Role.RadioButton) { picked = space }.padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                }
            }
            if (channel) {
                Text(Messages.TEXT_CHANNEL_NAME, style = body(12, color = Forge.muted))
                picked?.let { Text(Messages.channelHint(it.name), style = body(12, color = Forge.muted)) }
            }
            ForgeInput(name, { name = it.take(Limits.MAX_SPACE_NAME_LENGTH) }, placeholder = if (channel) "general" else "Holiday planning", onEnter = { if (valid) create() })
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
            ForgeSecondaryButton("Cancel", onClick = onClose)
            ForgePrimaryButton("Create", enabled = valid, onClick = ::create)
        }
    }
}

/** A server's *New channel*: Text channel or Voice channel, who will see it, and its name. No private chat. */
@Composable
private fun NewChannelDialog(
    space: Space?, category: String?, onCreateText: (Space, String) -> Unit, onCreateVoice: ((Space, String) -> Unit)?, voiceFirst: Boolean, onClose: () -> Unit,
) {
    val kinds = app.mjolnir.client.newChannelKinds(onCreateVoice != null)
    var kind by remember { mutableStateOf(if (voiceFirst && app.mjolnir.client.NewChannelKind.VOICE in kinds) app.mjolnir.client.NewChannelKind.VOICE else app.mjolnir.client.NewChannelKind.TEXT) }
    var name by remember { mutableStateOf("") }
    val valid = space != null && name.isNotBlank()
    fun create() {
        if (!valid) return
        if (kind == app.mjolnir.client.NewChannelKind.VOICE) onCreateVoice?.invoke(space!!, name.trim()) else onCreateText(space!!, name.trim())
    }
    ForgeModal(onDismiss = onClose) {
        Text(Messages.NEW_CHANNEL, style = androidx.compose.material3.MaterialTheme.typography.titleMedium)
        if (space == null) {
            Text(Messages.NO_SERVER_FOR_CHAT, style = body(13, color = Forge.muted))
        } else {
            if (kinds.size > 1) Row(Modifier.fillMaxWidth().border(1.dp, Forge.border, Forge.buttonShape).clip(Forge.buttonShape)) {
                for (k in kinds) {
                    val on = k == kind
                    Text(
                        k.label, style = body(13, if (on) ForgeFonts.inter600 else ForgeFonts.inter400, if (on) Forge.onAccent else Forge.text), textAlign = TextAlign.Center,
                        modifier = Modifier.weight(1f).background(if (on) Forge.accent else Color.Transparent)
                            .clickable(role = Role.RadioButton) { kind = k }.padding(vertical = 8.dp),
                    )
                }
            }
            Text(Messages.CHANNEL_NAME, style = body(12, color = Forge.muted))
            Text(app.mjolnir.client.newChannelHint(space, category), style = body(12, color = Forge.muted))
            ForgeInput(name, { name = it.take(Limits.MAX_SPACE_NAME_LENGTH) }, placeholder = if (kind == app.mjolnir.client.NewChannelKind.VOICE) "Lounge" else "general", onEnter = ::create)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
            ForgeSecondaryButton(Messages.CANCEL, onClick = onClose)
            ForgePrimaryButton("Create", enabled = valid, onClick = ::create)
        }
    }
}

/** The picker's label for a device's kind. */
internal fun kindLabel(peer: Peer) = if (peer.kind == DeviceKind.PHONE) "Phone" else "PC"
