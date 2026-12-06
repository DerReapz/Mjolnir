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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.mjolnir.client.ConversationMatch
import app.mjolnir.client.Messages
import app.mjolnir.client.dmRowLine
import app.mjolnir.client.findConversations
import app.mjolnir.client.isDirect
import app.mjolnir.client.presenceDisplay
import app.mjolnir.client.presenceOf
import app.mjolnir.desktop.ui.ChatsActions
import app.mjolnir.desktop.ui.ChatsUi
import app.mjolnir.desktop.ui.Forge
import app.mjolnir.desktop.ui.ForgeFonts
import app.mjolnir.desktop.ui.ForgeIcon
import app.mjolnir.desktop.ui.ForgeInput
import app.mjolnir.desktop.ui.ForgeModal
import app.mjolnir.desktop.ui.ForgeSecondaryButton
import app.mjolnir.desktop.ui.FriendsActions
import app.mjolnir.desktop.ui.FriendsUi
import app.mjolnir.desktop.ui.InvitationCard
import app.mjolnir.desktop.ui.VoiceConnectedBar
import app.mjolnir.desktop.ui.VoiceNotice
import app.mjolnir.protocol.ChatKind
import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.VoiceRoom

val ACTIVE_NOW_WIDTH = 280.dp

/** A friend in voice, for Active now: the room ([room] null when it isn't one this PC can join) and `Lounge · Home Test`. */
data class ActiveFriend(val friend: Peer, val name: String, val where: String, val room: VoiceRoom?)

/** Home's friends side (protocol 4): the Friends page in the centre and Active now on the right. */
class HomeUi(
    val friends: FriendsUi,
    /** The Friends page is open (else the DM [ChatsUi.selectedId] is). */
    val friendsPage: Boolean,
    val activeNow: List<ActiveFriend> = emptyList(),
)

class HomeActions(
    val friends: FriendsActions = FriendsActions(),
    /** *Friends* in the left column. */
    val onFriendsPage: () -> Unit = {},
)

/**
 * Home (the DesktopHome artboard): the left column (Find a conversation, Friends, DIRECT MESSAGES with "+"), the centre
 * (the Friends page, or the DM or group DM open) and Active now on the right (hidden below [WIDE_WINDOW]).
 */
@Composable
internal fun HomeView(
    ui: ChatsUi, actions: ChatsActions, onFind: () -> Unit,
    conversation: @Composable () -> Unit, friendsPage: @Composable () -> Unit, nowMs: Long = System.currentTimeMillis(),
) {
    val home = ui.home
    val dmOpen = ui.selected?.let(::isDirect) == true && home?.friendsPage != true
    Row(Modifier.fillMaxSize().background(Forge.background)) {
        HomeColumn(ui, actions, friendsSelected = home != null && !dmOpen, onFind, nowMs)
        Box(Modifier.width(1.dp).fillMaxHeight().background(Forge.border))
        Box(Modifier.weight(1f).fillMaxHeight()) {
            when {
                dmOpen || home == null -> conversation()
                else -> friendsPage()
            }
        }
        if (home != null && sidePaneShows(windowWidth())) ActiveNow(home.activeNow, onJoin = actions.voice.onJoin)
    }
}

@Composable
private fun HomeColumn(ui: ChatsUi, actions: ChatsActions, friendsSelected: Boolean, onFind: () -> Unit, nowMs: Long) {
    val direct = if (ui.friends) ui.chats.filter(::isDirect).sortedByDescending { it.lastMessage?.sentAtEpochMs ?: 0L } else emptyList()
    Column(Modifier.width(COLUMN_WIDTH).fillMaxHeight().background(Forge.panel)) {
        Row(
            Modifier.fillMaxWidth().height(52.dp).drawBehind { drawLine(Forge.border, Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx()) }
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                Messages.FIND_OR_START_CONVERSATION, style = shellText(13, Forge.muted), maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().heightIn(min = 34.dp).clip(Forge.buttonShape).background(Forge.rail, Forge.buttonShape)
                    .border(1.dp, Forge.border, Forge.buttonShape).semantics { role = Role.Button }.clickable(onClick = onFind)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            )
        }
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            ui.home?.let { home ->
                val pending = home.friends.view.incoming.size
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 40.dp).clip(Forge.rowShape).background(if (friendsSelected) Forge.selected else Color.Transparent, Forge.rowShape)
                        .semantics { role = Role.Button }.clickable(onClick = actions.home.onFriendsPage).padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    ForgeIcon(ShellIcons.members, if (friendsSelected) Forge.text else Forge.muted, 18.dp)
                    Text(Messages.FRIENDS, Modifier.weight(1f), style = shellText(14, if (friendsSelected) Forge.text else Forge.muted, ForgeFonts.inter600))
                    if (pending > 0) UnreadBadge(pending)
                }
            }
            if (ui.friends) {
                Row(Modifier.fillMaxWidth().padding(start = 6.dp, top = 14.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    ColumnHeading(Messages.DIRECT_MESSAGES, Modifier.weight(1f))
                    IconButton(ShellIcons.plus, Messages.NEW_MESSAGE, onClick = actions.onNewDm, iconSize = 14.dp, visual = 32.dp)
                }
                for (chat in direct) DmRow(chat, ui, actions, nowMs)
            }
            // Invitations to chats of a server this PC doesn't list (they show in their server's column otherwise).
            for (invite in ui.invites.filter { it.state == app.mjolnir.protocol.InviteState.APPROVED && invitationServer(it, ui) == null }) InvitationCard(invite, actions)
        }
        ui.voice.notice?.let { VoiceNotice(it, actions.voice.onDismissNotice) }
        VoiceConnectedBar(ui.voice, ui.voice.activeRoom?.let { r -> spaceName(ui, r.spaceId) }, actions.voice)
        UserPanel(ui.profile, ui.voice.active, onMute = actions.voice.onMute, onDeafen = actions.voice.onDeafen, onSettings = actions.voice.onVoiceSettings, joined = ui.voice.active != null)
    }
}

/**
 * A row of the DM list, as in the owner's reference: a DM shows the other person's avatar with their presence dot, their
 * name and a second line only when there is one ([dmRowLine]); a group DM shows two members' avatars overlapped, its
 * name (or members' names) and `{n} Members`. Unread: a white mark at the left edge, a bold name and the count.
 */
@Composable
private fun DmRow(chat: ChatSummary, ui: ChatsUi, actions: ChatsActions, nowMs: Long) {
    val selected = chat.id == ui.selectedId
    val unread = ui.unread[chat.id] ?: 0
    val bright = selected || unread > 0
    val title = ui.titleOf(chat)
    val ring = if (selected) Forge.selected else Forge.panel
    Box(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(Forge.rowShape).background(if (selected) Forge.selected else Color.Transparent, Forge.rowShape)
                .semantics { role = Role.Button }.clickable { actions.onSelect(chat.id) }.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val line: String?
            if (chat.kind == ChatKind.GROUP_DM) {
                GroupAvatar(ui.groupFaces(chat), chat.id, title, ring)
                line = ui.memberCount(chat)?.let(Messages::groupMembers)
            } else {
                val partner = ui.partnerOf(chat)
                val presence = partner?.let { presenceOf(it, ui.presence) }
                Avatar(partner?.deviceId ?: chat.id, title, 32.dp, dot = dotColor(presence?.let { presenceDisplay(it, nowMs) }), ring = ring)
                line = dmRowLine(presence, { id -> ui.voice.rooms.values.firstNotNullOfOrNull { rooms -> rooms.find { it.id == id } }?.name }, nowMs)
            }
            Column(Modifier.weight(1f)) {
                Text(title, style = shellText(14, if (bright) Forge.text else Forge.muted, if (bright) ForgeFonts.inter600 else ForgeFonts.inter400), maxLines = 1, overflow = TextOverflow.Ellipsis)
                line?.let { Text(it, style = shellText(12, Forge.muted), maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
            if (unread > 0) UnreadBadge(unread)
        }
        // The reference's unread mark: a short white pill on the column's left edge.
        if (unread > 0) Box(
            Modifier.align(Alignment.CenterStart).offset(x = (-8).dp).size(width = 4.dp, height = 8.dp)
                .background(Forge.text, androidx.compose.foundation.shape.RoundedCornerShape(topEnd = 4.dp, bottomEnd = 4.dp))
                .semantics { contentDescription = Messages.UNREAD },
        )
    }
}

/** A group DM's avatar: two members' avatars overlapped (one while only one is known; the group's initials before that). */
@Composable
private fun GroupAvatar(faces: List<Peer>, id: String, title: String, ring: Color) {
    Box(Modifier.size(32.dp)) {
        when {
            faces.size >= 2 -> {
                Box(Modifier.align(Alignment.TopStart)) { Avatar(faces[0].deviceId, faces[0].name, 22.dp) }
                Box(Modifier.align(Alignment.BottomEnd).background(ring, CircleShape).padding(2.dp)) { Avatar(faces[1].deviceId, faces[1].name, 20.dp) }
            }
            faces.size == 1 -> Avatar(faces[0].deviceId, faces[0].name, 32.dp, ring = ring)
            else -> Avatar(id, title, 32.dp, ring = ring)
        }
    }
}

/** *Find or start a conversation*: a DM, group DM or channel by name, or a new DM with a friend whose name matches. */
@Composable
internal fun FindConversationDialog(ui: ChatsUi, onPick: (ChatSummary) -> Unit, onClose: () -> Unit, onStart: (Peer) -> Unit = {}) {
    var query by remember { mutableStateOf("") }
    val labelled = ui.chats.filter { ui.friends || !isDirect(it) }.map { chat ->
        chat to if (isDirect(chat)) ui.titleOf(chat) else "${ui.titleOf(chat)} · ${chat.spaceName}"
    }
    val friends = if (ui.friends) ui.home?.friends?.view?.friends.orEmpty() else emptyList()
    val partners = ui.chats.filter { it.kind == ChatKind.DM }.mapNotNullTo(HashSet()) { ui.partnerOf(it)?.deviceId }
    val matches = findConversations(query, labelled, friends, partners, ui.nicknameOf).take(12)
    fun pick(m: ConversationMatch) = when (m) {
        is ConversationMatch.Open -> onPick(m.chat)
        is ConversationMatch.Start -> onStart(m.friend)
    }
    ForgeModal(onDismiss = onClose) {
        Text(Messages.FIND_OR_START_CONVERSATION, style = MaterialTheme.typography.titleMedium)
        ForgeInput(query, { query = it }, Modifier.fillMaxWidth(), onEnter = { matches.firstOrNull()?.let(::pick) })
        if (matches.isEmpty()) Text(Messages.NO_CONVERSATIONS_FOUND, style = shellText(13, Forge.muted))
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 300.dp)) {
            items(matches, key = { m -> when (m) { is ConversationMatch.Open -> m.chat.id; is ConversationMatch.Start -> "start-${m.friend.deviceId}" } }) { m ->
                val label = when (m) { is ConversationMatch.Open -> m.label; is ConversationMatch.Start -> Messages.messagePerson(m.label) }
                Text(
                    label, style = shellText(14), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 36.dp).clip(Forge.rowShape).clickable(role = Role.Button) { pick(m) }.padding(horizontal = 10.dp, vertical = 9.dp),
                )
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { ForgeSecondaryButton(Messages.CANCEL, onClick = onClose) }
    }
}

/** Active now: each friend in voice with where they are and *Join voice* (when it's a room this PC can join), then the hint. */
@Composable
internal fun ActiveNow(friends: List<ActiveFriend>, onJoin: (VoiceRoom) -> Unit) {
    Column(
        Modifier.width(ACTIVE_NOW_WIDTH).fillMaxHeight().background(Forge.panel)
            .drawBehind { drawLine(Forge.border, Offset(0f, 0f), Offset(0f, size.height), 1.dp.toPx()) }
            .verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(Messages.ACTIVE_NOW, style = shellText(17, family = ForgeFonts.grotesk700))
        for (a in friends) {
            Column(
                Modifier.fillMaxWidth().background(Forge.surface, Forge.cardShape).border(1.dp, Forge.border, Forge.cardShape).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Avatar(a.friend.deviceId, a.name, 32.dp)
                    Column(Modifier.weight(1f)) {
                        Text(a.name, style = shellText(14, family = ForgeFonts.inter600), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(a.where, style = shellText(12, Forge.muted), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                a.room?.let { room ->
                    Box(
                        Modifier.fillMaxWidth().heightIn(min = 36.dp).clip(Forge.buttonShape).background(Forge.selected, Forge.buttonShape)
                            .semantics { role = Role.Button }.clickable { onJoin(room) },
                        contentAlignment = Alignment.Center,
                    ) { Text(Messages.JOIN_VOICE, style = shellText(13, Forge.text, ForgeFonts.inter600)) }
                }
            }
        }
        Spacer(Modifier.height(0.dp))
        Text(Messages.ACTIVE_NOW_HINT, style = shellText(13, Forge.muted))
    }
}
