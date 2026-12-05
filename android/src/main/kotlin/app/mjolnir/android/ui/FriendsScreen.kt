package app.mjolnir.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.mjolnir.client.FriendsTab
import app.mjolnir.client.Messages
import app.mjolnir.client.Presence
import app.mjolnir.protocol.FriendRequest
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.Peer

private val FriendsBackIcon = strokeIcon("back", "M15 18l-6-6 6-6")
private val FriendsDanger = Color(0xFFF87171)

/** Confirming Unfriend or Block on a friend. */
private class FriendConfirm(val title: String, val label: String, val action: () -> Unit)

/**
 * The Friends screen, reached from Chats: Online, All, Pending (with its badge) and Add Friend. A friend offers Message,
 * Call and a ⋯ menu with Unfriend and Block (both confirmed first).
 */
@Composable
fun FriendsScreen(
    vm: FriendsViewModel, presence: Map<String, Presence>, onBack: () -> Unit,
    onMessage: (Peer) -> Unit, onCall: (Peer) -> Unit, modifier: Modifier = Modifier,
) {
    val ui by vm.ui.collectAsState()
    LaunchedEffect(Unit) { vm.refresh() }
    FriendsContent(
        ui, presence, modifier, onBack = onBack, onTab = vm::selectTab, onMessage = onMessage, onCall = onCall,
        onUnfriend = vm::unfriend, onBlock = vm::block, onAccept = vm::accept, onDecline = vm::decline, onCancel = vm::cancel,
        onSend = vm::sendRequest, onDismissNotice = vm::dismissNotice,
    )
}

@Composable
fun FriendsContent(
    ui: FriendsUi, presence: Map<String, Presence>, modifier: Modifier = Modifier,
    onBack: () -> Unit = {}, onTab: (FriendsTab) -> Unit = {},
    onMessage: (Peer) -> Unit = {}, onCall: (Peer) -> Unit = {}, onUnfriend: (Peer) -> Unit = {}, onBlock: (Peer) -> Unit = {},
    onAccept: (FriendRequest) -> Unit = {}, onDecline: (FriendRequest) -> Unit = {}, onCancel: (FriendRequest) -> Unit = {},
    onSend: (String) -> Unit = {}, onDismissNotice: () -> Unit = {},
) {
    var confirm by remember { mutableStateOf<FriendConfirm?>(null) }
    val now = rememberMinuteClock()
    Column(modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 20.dp, top = 12.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(44.dp).clickable(role = Role.Button, onClick = onBack).semantics { contentDescription = "Back" }, contentAlignment = Alignment.Center) {
                Icon(FriendsBackIcon, contentDescription = null)
            }
            Text(Messages.FRIENDS, style = MaterialTheme.typography.headlineSmall)
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for (tab in FriendsTab.entries) {
                val active = tab == ui.tab
                val badge = if (tab == FriendsTab.PENDING && ui.pendingCount > 0) ui.pendingCount else null
                TextButton(
                    onClick = { onTab(tab) }, modifier = Modifier.heightIn(min = 48.dp)
                        .then(if (badge != null) Modifier.semantics { contentDescription = "${tab.label}, $badge pending" } else Modifier),
                ) {
                    Text(tab.label, color = if (active) Forge.Accent else Forge.Muted, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
                    if (badge != null) {
                        Text(
                            badge.toString(), color = Forge.OnAccent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(start = 6.dp).background(Forge.Accent, RoundedCornerShape(10.dp)).padding(horizontal = 7.dp, vertical = 1.dp),
                        )
                    }
                }
            }
        }
        ui.notice?.let { NoticeBar(it, onDismissNotice) }
        when (ui.tab) {
            FriendsTab.ONLINE, FriendsTab.ALL -> LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                if (ui.friends.isEmpty()) item(key = "empty") {
                    EmptyLine(if (ui.tab == FriendsTab.ONLINE) Messages.NO_FRIENDS_ONLINE else Messages.NO_FRIENDS_YET)
                }
                for (friend in ui.friends) item(key = friend.deviceId) {
                    FriendRow(
                        friend, presenceOf(friend, presence), now, onMessage = { onMessage(friend) }, onCall = { onCall(friend) },
                        onUnfriend = { confirm = FriendConfirm(Messages.unfriendConfirm(friend.name), Messages.UNFRIEND) { onUnfriend(friend) } },
                        onBlock = { confirm = FriendConfirm(Messages.blockConfirm(friend.name), Messages.BLOCK) { onBlock(friend) } },
                    )
                }
            }
            FriendsTab.PENDING -> LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                if (ui.incoming.isEmpty() && ui.outgoing.isEmpty()) item(key = "empty") { EmptyLine(Messages.NO_PENDING_REQUESTS) }
                for (r in ui.incoming) item(key = "in-${r.id}") {
                    RequestRow(Messages.wantsToBeFriends(r.from.name)) {
                        Button(onClick = { onAccept(r) }, shape = ButtonShape, modifier = Modifier.heightIn(min = 44.dp)) { Text(Messages.ACCEPT, fontWeight = FontWeight.SemiBold) }
                        OutlinedButton(onClick = { onDecline(r) }, shape = ButtonShape, modifier = Modifier.heightIn(min = 44.dp)) { Text(Messages.DECLINE) }
                    }
                }
                for (r in ui.outgoing) item(key = "out-${r.id}") {
                    RequestRow("${r.to.name} · ${Messages.FRIEND_REQUEST_SENT}") {
                        OutlinedButton(onClick = { onCancel(r) }, shape = ButtonShape, modifier = Modifier.heightIn(min = 44.dp)) { Text("Cancel") }
                    }
                }
            }
            FriendsTab.ADD_FRIEND -> AddFriend(ui.result, onSend, Modifier.weight(1f))
        }
    }
    confirm?.let { c ->
        AlertDialog(
            onDismissRequest = { confirm = null }, title = { Text(c.title) },
            confirmButton = { TextButton(onClick = { confirm = null; c.action() }, modifier = Modifier.heightIn(min = 48.dp)) { Text(c.label, color = FriendsDanger) } },
            dismissButton = { TextButton(onClick = { confirm = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") } },
        )
    }
}

@Composable
private fun EmptyLine(text: String) {
    Text(text, color = Forge.Muted, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp))
}

@Composable
private fun FriendRow(
    friend: Peer, presence: Presence, now: Long, onMessage: () -> Unit, onCall: () -> Unit, onUnfriend: () -> Unit, onBlock: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 20.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(friend.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            PresenceStatus(presence, now)
        }
        TextButton(onClick = onMessage, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.MESSAGE) }
        TextButton(onClick = onCall, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.CALL) }
        Box {
            Box(
                Modifier.size(44.dp).clickable(role = Role.Button) { menu = true }.semantics { contentDescription = "More for ${friend.name}" },
                contentAlignment = Alignment.Center,
            ) { Text("⋯", fontSize = 20.sp) }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text(Messages.UNFRIEND) }, onClick = { menu = false; onUnfriend() })
                DropdownMenuItem(text = { Text(Messages.BLOCK, color = FriendsDanger) }, onClick = { menu = false; onBlock() })
            }
        }
    }
}

@Composable
private fun RequestRow(text: String, buttons: @Composable () -> Unit) {
    Column(
        Modifier.padding(start = 20.dp, end = 20.dp, bottom = 10.dp).fillMaxWidth()
            .border(1.dp, Forge.Border, RoundedCornerShape(12.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(text, style = MaterialTheme.typography.bodyMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { buttons() }
    }
}

@Composable
private fun AddFriend(result: String?, onSend: (String) -> Unit, modifier: Modifier = Modifier) {
    var username by rememberSaveable { mutableStateOf("") }
    Column(modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(
            username, { username = it.take(Limits.MAX_SPACE_NAME_LENGTH) }, singleLine = true, shape = FieldShape, colors = forgeFieldColors(),
            label = { Text(Messages.ADD_A_FRIEND_BY_USERNAME) }, modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = { onSend(username) }, enabled = username.isNotBlank(), shape = ButtonShape, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text(Messages.SEND_REQUEST, fontWeight = FontWeight.SemiBold) }
        result?.let { Text(it, color = if (it == Messages.FRIEND_REQUEST_SENT) Forge.Muted else MaterialTheme.colorScheme.error) }
    }
}

/**
 * *New DM* / *New group DM*: pick friends; one opens (or starts) your DM with them, two or more make a group DM with an
 * optional name.
 */
@Composable
fun NewDirectDialog(friends: List<Peer>, onStart: (personIds: List<String>, name: String?) -> Unit, onClose: () -> Unit) {
    val picked = remember { mutableStateListOf<String>() }
    var name by rememberSaveable { mutableStateOf("") }
    val group = picked.size >= 2
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (group) Messages.NEW_GROUP_DM else Messages.NEW_DM) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (friends.isEmpty()) Text(Messages.NO_FRIENDS_TO_MESSAGE, color = Forge.Muted)
                PickList(friends, picked, max = Limits.MAX_GROUP_DM_PEOPLE - 1)
                if (group) {
                    OutlinedTextField(
                        name, { name = it.take(Limits.MAX_SPACE_NAME_LENGTH) }, singleLine = true, shape = FieldShape, colors = forgeFieldColors(),
                        label = { Text(Messages.GROUP_NAME_OPTIONAL) }, modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onStart(picked.toList(), name.trim().takeIf { group && it.isNotEmpty() }) },
                enabled = picked.isNotEmpty(), modifier = Modifier.heightIn(min = 48.dp),
            ) { Text("Start") }
        },
        dismissButton = { TextButton(onClick = onClose, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") } },
    )
}

/** *Add people* in a group DM or a DM ([note] says a DM becomes a group DM): your friends who aren't in it, up to the room (10 people). */
@Composable
fun AddPeopleDialog(candidates: List<Peer>, room: Int, onAdd: (List<String>) -> Unit, onClose: () -> Unit, note: String? = null) {
    val picked = remember { mutableStateListOf<String>() }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(Messages.ADD_PEOPLE) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (note != null) Text(note, color = Forge.Muted)
                if (candidates.isEmpty()) Text(Messages.NO_FRIENDS_TO_MESSAGE, color = Forge.Muted)
                if (room <= 0) Text(Messages.GROUP_FULL, color = Forge.Muted)
                PickList(candidates, picked, max = room)
            }
        },
        confirmButton = {
            TextButton(onClick = { onAdd(picked.toList()) }, enabled = picked.isNotEmpty(), modifier = Modifier.heightIn(min = 48.dp)) { Text("Add") }
        },
        dismissButton = { TextButton(onClick = onClose, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") } },
    )
}

/** Friends to tick, at most [max] of them. */
@Composable
private fun PickList(people: List<Peer>, picked: MutableList<String>, max: Int) {
    for (peer in people) {
        val on = peer.deviceId in picked
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .toggleable(on, enabled = on || picked.size < max, role = Role.Checkbox) { if (on) picked.remove(peer.deviceId) else picked.add(peer.deviceId) },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Checkbox(on, onCheckedChange = null, enabled = on || picked.size < max)
            Text(peer.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Settings → Privacy: the people this person blocked, each with *Unblock*. Only on a relay with friends. */
@Composable
fun BlockedSection(ui: FriendsUi, onUnblock: (Peer) -> Unit) {
    if (!ui.enabled) return
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SectionLabel(Messages.PRIVACY)
        Text(Messages.BLOCKED, color = Forge.Muted, style = MaterialTheme.typography.labelMedium)
        if (ui.blocked.isEmpty()) Text(Messages.NOBODY_BLOCKED, color = Forge.Muted, style = MaterialTheme.typography.bodyMedium)
        for (peer in ui.blocked) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(peer.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                OutlinedButton(onClick = { onUnblock(peer) }, shape = ButtonShape, modifier = Modifier.heightIn(min = 44.dp)) { Text(Messages.UNBLOCK) }
            }
        }
    }
}
