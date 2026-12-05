package app.mjolnir.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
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

/**
 * Home's Friends page (the DesktopHome artboard): the header with Online, All, Pending (its red count) and the green Add
 * Friend; the username field with *Send request*; then the requests waiting on this person (`PENDING — n`) and the
 * friends of the tab (`ONLINE — n`), each with *Message*, *Call* and a menu with *Unfriend* and *Block*.
 */
@Composable
fun FriendsTabContent(ui: FriendsUi, actions: FriendsActions) {
    var confirm by remember { mutableStateOf<Confirm?>(null) }
    Box(Modifier.fillMaxSize().background(Forge.background)) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 52.dp).drawBehind { drawLine(Forge.border, Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx()) }
                    .padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(Messages.FRIENDS, style = TextStyle(fontFamily = ForgeFonts.grotesk700, fontSize = 16.sp, color = Forge.text), modifier = Modifier.padding(end = 10.dp))
                for (tab in FriendsTab.entries) TabChip(tab, selected = tab == ui.tab, pending = ui.view.incoming.size, onClick = { actions.onTab(tab) })
            }
            ui.notice?.let {
                Row(Modifier.padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(it, Modifier.weight(1f), style = text(13, Forge.error))
                    ForgeTextButton("Close", muted = true, onClick = actions.onDismissNotice)
                }
            }
            AddFriend(actions)
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 18.dp, vertical = 14.dp)) {
                val incoming = ui.view.incoming
                val outgoing = ui.view.outgoing
                val requests = if (ui.tab == FriendsTab.ADD_FRIEND) emptyList() else incoming
                if (requests.isNotEmpty()) {
                    item(key = "pending-heading") { Heading(Messages.memberGroup(Messages.PENDING, requests.size), first = true) }
                    items(requests, key = { "in-${it.id}" }) { r -> IncomingRow(r, ui, actions) }
                }
                when (ui.tab) {
                    FriendsTab.ONLINE, FriendsTab.ALL -> {
                        val friends = friendsIn(ui.view, ui.tab, ui.presence, ui.nicknameOf)
                        item(key = "friends-heading") { Heading(Messages.memberGroup(ui.tab.label, friends.size), first = requests.isEmpty()) }
                        if (friends.isEmpty()) item(key = "none") {
                            Text(if (ui.tab == FriendsTab.ONLINE) Messages.NO_FRIENDS_ONLINE else Messages.NO_FRIENDS_YET, style = text(14, Forge.muted))
                        }
                        items(friends, key = { it.deviceId }) { friend -> FriendRow(friend, ui, actions, onConfirm = { confirm = it }) }
                    }
                    FriendsTab.ADD_FRIEND -> {}
                    FriendsTab.PENDING -> {
                        if (incoming.isEmpty() && outgoing.isEmpty()) item(key = "none") { Text(Messages.NO_PENDING_REQUESTS, style = text(14, Forge.muted)) }
                        if (outgoing.isNotEmpty()) item(key = "sent-heading") { Heading(Messages.memberGroup(Messages.FRIEND_REQUEST_SENT, outgoing.size), first = requests.isEmpty()) }
                        items(outgoing, key = { "out-${it.id}" }) { r ->
                            val name = ui.nicknameOf(r.to)
                            PersonRow(r.to, name, Messages.FRIEND_REQUEST_SENT, dot = null) {
                                RoundButton(app.mjolnir.desktop.ui.shell.ShellIcons.cross, Messages.cancelRequest(name), DANGER_TEXT) { actions.onCancel(r) }
                            }
                        }
                    }
                }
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
private fun Heading(title: String, first: Boolean) = Text(
    title, style = text(11, Forge.muted, ForgeFonts.inter600).copy(letterSpacing = 1.sp),
    modifier = Modifier.padding(top = if (first) 4.dp else 14.dp, bottom = 6.dp),
)

@Composable
private fun TabChip(tab: FriendsTab, selected: Boolean, pending: Int, onClick: () -> Unit) {
    val add = tab == FriendsTab.ADD_FRIEND
    Row(
        Modifier.heightIn(min = 32.dp).clip(Forge.buttonShape)
            .background(when { add -> Forge.online.copy(alpha = if (selected) 1f else 0.9f); selected -> Forge.selected; else -> Color.Transparent }, Forge.buttonShape)
            .clickable(role = Role.Tab, onClick = onClick).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(tab.label, style = text(14, if (add) Forge.onOnline else if (selected) Forge.text else Forge.muted, if (add || selected) ForgeFonts.inter600 else ForgeFonts.inter400))
        if (tab == FriendsTab.PENDING && pending > 0) {
            Box(Modifier.semantics(mergeDescendants = true) { contentDescription = "$pending pending" }) { app.mjolnir.desktop.ui.shell.UnreadBadge(pending) }
        }
    }
}

/** A person's row: avatar (with [dot]), name and [line], then [buttons]; a line between rows. */
@Composable
private fun PersonRow(person: Peer, name: String, line: String?, dot: Color?, buttons: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .drawBehind { drawLine(Forge.border, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx()) }.padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        app.mjolnir.desktop.ui.shell.Avatar(person.deviceId, name, 36.dp, dot = dot, ring = Forge.background)
        Column(Modifier.weight(1f)) {
            Text(name, style = text(14, family = ForgeFonts.inter600), maxLines = 1, overflow = TextOverflow.Ellipsis)
            line?.let { Text(it, style = text(12, Forge.muted), maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        buttons()
    }
}

/** A round 36 px icon button in a 44 px hit target, as the artboard's Message, Call, accept and decline. */
@Composable
private fun RoundButton(paths: List<String>, label: String, tint: Color, onClick: () -> Unit) =
    app.mjolnir.desktop.ui.shell.IconButton(
        paths, label, onClick = onClick, tint = tint, fill = Forge.selected, shape = androidx.compose.foundation.shape.CircleShape,
        visual = 36.dp, iconSize = 17.dp,
    )

@Composable
private fun IncomingRow(r: FriendRequest, ui: FriendsUi, actions: FriendsActions) {
    val name = ui.nicknameOf(r.from)
    PersonRow(r.from, name, Messages.WANTS_TO_BE_FRIENDS, dot = null) {
        RoundButton(app.mjolnir.desktop.ui.shell.ShellIcons.check, Messages.acceptRequest(name), Forge.online) { actions.onAccept(r) }
        RoundButton(app.mjolnir.desktop.ui.shell.ShellIcons.cross, Messages.declineRequest(name), DANGER_TEXT) { actions.onDecline(r) }
    }
}

/** A friend: name, status line, *Message* and *Call*, and a menu with *Unfriend* and *Block* (each asks first). */
@Composable
private fun FriendRow(friend: Peer, ui: FriendsUi, actions: FriendsActions, onConfirm: (Confirm) -> Unit) {
    val name = ui.nicknameOf(friend)
    val presence = presenceOf(friend, ui.presence)
    var menu by remember(friend.deviceId) { mutableStateOf(false) }
    Column {
        PersonRow(friend, name, memberLine(presence, ui.now, roomName = ui.roomName), dot = app.mjolnir.desktop.ui.shell.dotColor(presenceDisplay(presence, ui.now))) {
            RoundButton(app.mjolnir.desktop.ui.shell.ShellIcons.chat, Messages.messagePerson(name), Forge.text) { actions.onMessage(friend) }
            RoundButton(app.mjolnir.desktop.ui.shell.ShellIcons.phone, Messages.callPerson(name), Forge.text) { actions.onCall(friend) }
            Box(
                Modifier.width(32.dp).heightIn(min = 44.dp).clip(Forge.buttonShape)
                    .semantics { contentDescription = "Friend menu $name" }.clickable(role = Role.Button) { menu = !menu },
                contentAlignment = Alignment.Center,
            ) { Text("⋯", style = text(16, Forge.muted)) }
        }
        if (menu) {
            Column(
                Modifier.padding(start = 58.dp, bottom = 6.dp).width(160.dp).background(Forge.surface, RoundedCornerShape(10.dp))
                    .border(1.dp, Forge.dashed, RoundedCornerShape(10.dp)).padding(6.dp),
            ) {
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

/** *Add a friend by username*: the field and *Send request*; the answer ("Friend request sent", or why not) shows below. */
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
    Column(Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, top = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(Messages.ADD_A_FRIEND_BY_USERNAME.uppercase(), style = text(12, Forge.muted, ForgeFonts.inter600).copy(letterSpacing = 1.sp))
        Row(
            Modifier.fillMaxWidth().background(Forge.rail, Forge.inputShape).border(1.dp, Forge.border, Forge.inputShape).padding(6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BasicTextField(
                username, { username = it.take(Limits.MAX_SPACE_NAME_LENGTH); answer = null }, singleLine = true,
                textStyle = text(14), cursorBrush = SolidColor(Forge.accent),
                modifier = Modifier.weight(1f).trackTextFocus().onPreviewKeyEvent { e ->
                    if (e.type == KeyEventType.KeyDown && e.key == Key.Enter) { send(); true } else false
                },
                decorationBox = { inner ->
                    Box(Modifier.fillMaxWidth().heightIn(min = 34.dp).padding(horizontal = 8.dp), contentAlignment = Alignment.CenterStart) {
                        if (username.isEmpty()) Text(Messages.ADD_FRIEND_PLACEHOLDER, style = text(14, Forge.muted))
                        inner()
                    }
                },
            )
            ChatButton(Messages.SEND_REQUEST, ::send, primary = true, enabled = username.isNotBlank() && !busy, tall = true)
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

/** *Add people* to a group DM or a DM (which then becomes a group DM, as [note] says): the friends not in it yet, to pick from. */
@Composable
fun AddPeopleDialog(candidates: List<Peer>, nicknameOf: (Peer) -> String, onAdd: (List<Peer>) -> Unit, onClose: () -> Unit, note: String? = null) {
    val picked = remember { mutableStateListOf<String>() }
    ForgeModal(onDismiss = onClose, scrollable = true) {
        Text(Messages.ADD_PEOPLE, style = MaterialTheme.typography.titleMedium)
        if (note != null) Text(note, style = text(13, Forge.muted))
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
