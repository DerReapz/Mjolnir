package app.mjolnir.desktop.ui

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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.mjolnir.client.FriendsTab
import app.mjolnir.client.Messages
import app.mjolnir.client.Presence
import app.mjolnir.client.friendsIn
import app.mjolnir.client.memberLine
import app.mjolnir.client.presenceDisplay
import app.mjolnir.client.presenceOf
import app.mjolnir.desktop.AppController
import app.mjolnir.protocol.FriendRequest
import app.mjolnir.protocol.FriendsView
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.Peer
import kotlinx.coroutines.launch

/** Everything the Friends tab shows, so it is stateless and can be tested headless. */
class FriendsUi(
    val view: FriendsView,
    val tab: FriendsTab,
    /** Who is online, by person id (the shared client's presence; the list's own values fill in). */
    val presence: Map<String, Presence>,
    val nicknameOf: (Peer) -> String,
    val now: Long,
    /** The last failed action, shown until dismissed. */
    val notice: String? = null,
    /** Names a voice room this person can see, for `In voice: {room}`. */
    val roomName: (String) -> String? = { null },
)

/** What the Friends tab can ask for. [onSendRequest] answers the line to show under the field. */
class FriendsActions(
    val onTab: (FriendsTab) -> Unit = {},
    val onSendRequest: suspend (String) -> String = { Messages.FRIEND_REQUEST_SENT },
    val onAccept: (FriendRequest) -> Unit = {},
    val onDecline: (FriendRequest) -> Unit = {},
    val onCancel: (FriendRequest) -> Unit = {},
    val onMessage: (Peer) -> Unit = {},
    val onCall: (Peer) -> Unit = {},
    val onUnfriend: (Peer) -> Unit = {},
    val onBlock: (Peer) -> Unit = {},
    val onDismissNotice: () -> Unit = {},
)

private fun text(size: Int, color: Color = Forge.text, family: androidx.compose.ui.text.font.FontFamily = ForgeFonts.inter400) =
    TextStyle(fontFamily = family, fontSize = size.sp, color = color)

private val DANGER_TEXT = Color(0xFFF87171)

/** A confirm step for Unfriend and Block. */
private class Confirm(val title: String, val label: String, val action: () -> Unit)

/** The Friends tab (today's layout; stage 3 restyles it): Online, All, Pending (with its badge) and Add Friend. */
@Composable
fun FriendsTabContent(ui: FriendsUi, actions: FriendsActions) {
    var confirm by remember { mutableStateOf<Confirm?>(null) }
    Box(Modifier.fillMaxSize().background(Forge.background)) {
        Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(Messages.FRIENDS, style = TextStyle(fontFamily = ForgeFonts.grotesk700, fontSize = 20.sp, color = Forge.text), modifier = Modifier.padding(end = 12.dp))
                for (tab in FriendsTab.entries) TabChip(tab, selected = tab == ui.tab, pending = ui.view.incoming.size, onClick = { actions.onTab(tab) })
            }
            ui.notice?.let {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(it, Modifier.weight(1f), style = text(13, Forge.error))
                    ForgeTextButton("Close", muted = true, onClick = actions.onDismissNotice)
                }
            }
            when (ui.tab) {
                FriendsTab.ONLINE, FriendsTab.ALL -> FriendList(ui, actions, onConfirm = { confirm = it })
                FriendsTab.PENDING -> PendingList(ui, actions)
                FriendsTab.ADD_FRIEND -> AddFriend(actions)
            }
        }
        confirm?.let { c ->
            ForgeModal(onDismiss = { confirm = null }) {
                Text(c.title, style = MaterialTheme.typography.titleMedium)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
                    ForgeSecondaryButton(Messages.CANCEL, onClick = { confirm = null })
                    ForgePrimaryButton(c.label, onClick = { c.action(); confirm = null })
                }
            }
        }
    }
}

@Composable
private fun TabChip(tab: FriendsTab, selected: Boolean, pending: Int, onClick: () -> Unit) {
    val add = tab == FriendsTab.ADD_FRIEND
    Row(
        Modifier.heightIn(min = 32.dp).clip(Forge.buttonShape)
            .background(when { add -> Forge.accent.copy(alpha = if (selected) 1f else 0.85f); selected -> Forge.surface; else -> Color.Transparent }, Forge.buttonShape)
            .clickable(role = Role.Tab, onClick = onClick).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(tab.label, style = text(14, if (add) Forge.onAccent else if (selected) Forge.text else Forge.muted, if (selected) ForgeFonts.inter600 else ForgeFonts.inter400))
        if (tab == FriendsTab.PENDING && pending > 0) {
            Box(Modifier.semantics(mergeDescendants = true) { contentDescription = "$pending pending" }) { ForgeBadge(pending.toString()) }
        }
    }
}

@Composable
private fun FriendList(ui: FriendsUi, actions: FriendsActions, onConfirm: (Confirm) -> Unit) {
    val friends = friendsIn(ui.view, ui.tab, ui.presence, ui.nicknameOf)
    ForgeSectionLabel("${ui.tab.label} — ${friends.size}")
    if (friends.isEmpty()) {
        Text(if (ui.tab == FriendsTab.ONLINE) Messages.NO_FRIENDS_ONLINE else Messages.NO_FRIENDS_YET, style = text(14, Forge.muted))
        return
    }
    LazyColumn(Modifier.fillMaxWidth()) {
        items(friends, key = { it.deviceId }) { friend -> FriendRow(friend, ui, actions, onConfirm) }
    }
}

/** A friend: name, status line, *Message* and *Call*, and a menu with *Unfriend* and *Block* (each asks first). */
@Composable
private fun FriendRow(friend: Peer, ui: FriendsUi, actions: FriendsActions, onConfirm: (Confirm) -> Unit) {
    val name = ui.nicknameOf(friend)
    val presence = presenceOf(friend, ui.presence)
    var menu by remember(friend.deviceId) { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .drawBehind { drawLine(Forge.border, Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx()) },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(name, style = text(14, family = ForgeFonts.inter600), maxLines = 1, overflow = TextOverflow.Ellipsis)
            val line = memberLine(presence, ui.now, roomName = ui.roomName)
            if (line != null) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                presenceDisplay(presence, ui.now)?.let { PresenceDot(it) }
                Text(line, style = text(12, Forge.muted), maxLines = 1)
            }
        }
        ChatButton(Messages.MESSAGE, { actions.onMessage(friend) })
        ChatButton(Messages.CALL, { actions.onCall(friend) })
        Box {
            Box(
                Modifier.width(32.dp).heightIn(min = 32.dp).clip(Forge.buttonShape)
                    .semantics { contentDescription = "Friend menu $name" }.clickable(role = Role.Button) { menu = !menu },
                contentAlignment = Alignment.Center,
            ) { Text("⋯", style = text(16, Forge.muted)) }
        }
        if (menu) {
            Column(Modifier.width(140.dp).background(Forge.surface, RoundedCornerShape(10.dp)).border(1.dp, Forge.dashed, RoundedCornerShape(10.dp)).padding(6.dp)) {
                for ((label, act) in listOf(
                    Messages.UNFRIEND to Confirm(Messages.unfriendConfirm(name), Messages.UNFRIEND) { actions.onUnfriend(friend) },
                    Messages.BLOCK to Confirm(Messages.blockConfirm(name), Messages.BLOCK) { actions.onBlock(friend) },
                )) {
                    Text(
                        label, style = text(13, DANGER_TEXT),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 32.dp).clip(RoundedCornerShape(6.dp))
                            .clickable(role = Role.Button) { menu = false; onConfirm(act) }.padding(horizontal = 10.dp, vertical = 7.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun PendingList(ui: FriendsUi, actions: FriendsActions) {
    val incoming = ui.view.incoming
    val outgoing = ui.view.outgoing
    if (incoming.isEmpty() && outgoing.isEmpty()) {
        Text(Messages.NO_PENDING_REQUESTS, style = text(14, Forge.muted))
        return
    }
    LazyColumn(Modifier.fillMaxWidth()) {
        items(incoming, key = { "in-${it.id}" }) { r ->
            RequestRow(Messages.wantsToBeFriends(ui.nicknameOf(r.from)), null) {
                ChatButton(Messages.ACCEPT, { actions.onAccept(r) }, primary = true)
                ChatButton(Messages.DECLINE, { actions.onDecline(r) })
            }
        }
        items(outgoing, key = { "out-${it.id}" }) { r ->
            RequestRow(ui.nicknameOf(r.to), Messages.FRIEND_REQUEST_SENT) {
                ChatButton(Messages.CANCEL, { actions.onCancel(r) })
            }
        }
    }
}

@Composable
private fun RequestRow(title: String, subtitle: String?, buttons: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .drawBehind { drawLine(Forge.border, Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx()) },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = text(14, family = ForgeFonts.inter600), maxLines = 1, overflow = TextOverflow.Ellipsis)
            subtitle?.let { Text(it, style = text(12, Forge.muted)) }
        }
        buttons()
    }
}

/** *Add Friend*: the username field and *Send request*; the answer ("Friend request sent", or why not) shows below. */
@Composable
private fun AddFriend(actions: FriendsActions) {
    var username by remember { mutableStateOf("") }
    var answer by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun send() {
        val name = username.trim()
        if (name.isEmpty() || busy) return
        busy = true
        scope.launch {
            val line = actions.onSendRequest(name)
            answer = line
            if (line == Messages.FRIEND_REQUEST_SENT) username = ""
            busy = false
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(Messages.ADD_A_FRIEND_BY_USERNAME, style = text(14))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ForgeInput(username, { username = it.take(Limits.MAX_SPACE_NAME_LENGTH); answer = null }, Modifier.weight(1f), placeholder = Messages.USERNAME, onEnter = ::send)
            ForgePrimaryButton(Messages.SEND_REQUEST, onClick = ::send, enabled = username.isNotBlank() && !busy)
        }
        answer?.let { Text(it, style = text(13, if (it == Messages.FRIEND_REQUEST_SENT) Forge.muted else Forge.error)) }
    }
}

/** Settings → *Privacy*: the people blocked, each with *Unblock*. [heading] off inside a card that has its own. */
@Composable
fun PrivacySection(blocked: List<Peer>, nicknameOf: (Peer) -> String, onUnblock: (Peer) -> Unit, heading: Boolean = true) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (heading) ForgeSectionLabel(Messages.PRIVACY)
        Text(Messages.BLOCKED, style = text(14, family = ForgeFonts.inter600))
        if (blocked.isEmpty()) Text(Messages.NOBODY_BLOCKED, style = text(13, Forge.muted))
        for (peer in blocked.sortedBy { nicknameOf(it).lowercase() }) {
            Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(nicknameOf(peer), Modifier.weight(1f), style = text(14), maxLines = 1, overflow = TextOverflow.Ellipsis)
                ChatButton(Messages.UNBLOCK, { onUnblock(peer) })
            }
        }
    }
}

/**
 * *New DM* / *New group DM*: pick friends; one opens the DM with them, two or more make a group DM (3–10 people with
 * you), with an optional name.
 */
@Composable
fun NewDmDialog(friends: List<Peer>, nicknameOf: (Peer) -> String, onCreate: (List<Peer>, String?) -> Unit, onClose: () -> Unit) {
    val picked = remember { mutableStateListOf<String>() }
    var name by remember { mutableStateOf("") }
    val group = picked.size > 1
    val sorted = friends.sortedBy { nicknameOf(it).lowercase() }
    val valid = picked.isNotEmpty() && picked.size < Limits.MAX_GROUP_DM_PEOPLE
    fun create() { if (valid) onCreate(picked.mapNotNull { id -> friends.firstOrNull { it.deviceId == id } }, name.trim().ifEmpty { null }.takeIf { group }) }
    ForgeModal(onDismiss = onClose) {
        Text(if (group) Messages.NEW_GROUP_DM else Messages.NEW_DM, style = MaterialTheme.typography.titleMedium)
        if (friends.isEmpty()) Text(Messages.NO_FRIENDS_TO_MESSAGE, style = text(13, Forge.muted))
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
            items(sorted, key = { it.deviceId }) { peer ->
                val on = peer.deviceId in picked
                fun toggle() { if (on) picked.remove(peer.deviceId) else picked.add(peer.deviceId) }
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 40.dp).clickable { toggle() }.padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Checkbox(on, { toggle() }, colors = forgeCheckboxColors())
                    Text(nicknameOf(peer), Modifier.weight(1f), style = text(14), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (group) {
            Text(Messages.GROUP_NAME_OPTIONAL, style = text(12, Forge.muted))
            ForgeInput(name, { name = it.take(Limits.MAX_SPACE_NAME_LENGTH) }, onEnter = ::create)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
            ForgeSecondaryButton(Messages.CANCEL, onClick = onClose)
            ForgePrimaryButton(if (group) "Create" else Messages.MESSAGE, enabled = valid, onClick = ::create)
        }
    }
}

/** *Add people* to a group DM: the friends not in it yet, to pick from. */
@Composable
fun AddPeopleDialog(candidates: List<Peer>, nicknameOf: (Peer) -> String, onAdd: (List<Peer>) -> Unit, onClose: () -> Unit) {
    val picked = remember { mutableStateListOf<String>() }
    ForgeModal(onDismiss = onClose) {
        Text(Messages.ADD_PEOPLE, style = MaterialTheme.typography.titleMedium)
        if (candidates.isEmpty()) Text(Messages.NO_FRIENDS_TO_MESSAGE, style = text(13, Forge.muted))
        for (peer in candidates.sortedBy { nicknameOf(it).lowercase() }) {
            val on = peer.deviceId in picked
            fun toggle() { if (on) picked.remove(peer.deviceId) else picked.add(peer.deviceId) }
            Row(
                Modifier.fillMaxWidth().heightIn(min = 40.dp).clickable { toggle() }.padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Checkbox(on, { toggle() }, colors = forgeCheckboxColors())
                Text(nicknameOf(peer), Modifier.weight(1f), style = text(14), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
            ForgeSecondaryButton(Messages.CANCEL, onClick = onClose)
            ForgePrimaryButton("Add", enabled = picked.isNotEmpty(), onClick = { onAdd(candidates.filter { it.deviceId in picked }) })
        }
    }
}

/** The Friends tab wired to the [AppController]. */
@Composable
fun FriendsTab(c: AppController) {
    val view by c.friends.view.collectAsState()
    val presence by c.chats.presence.collectAsState()
    val nicknames by c.nicknames.changes.collectAsState()
    val notice by c.friendsNotice.collectAsState()
    var tab by remember { mutableStateOf(FriendsTab.ONLINE) }
    val now = rememberMinuteClock(System::currentTimeMillis)
    LaunchedEffect(Unit) { c.friends.refresh() }
    FriendsTabContent(
        FriendsUi(view, tab, presence, nicknameOf = { p -> nicknames.nicknameOr(p.deviceId, p.name) }, now = now, notice = notice),
        FriendsActions(
            onTab = { tab = it },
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
    )
}
