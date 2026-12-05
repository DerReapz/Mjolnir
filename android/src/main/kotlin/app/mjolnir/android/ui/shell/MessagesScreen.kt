package app.mjolnir.android.ui.shell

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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.mjolnir.android.ui.ChatViewModel
import app.mjolnir.android.ui.Forge
import app.mjolnir.android.ui.FriendsUi
import app.mjolnir.android.ui.FriendsViewModel
import app.mjolnir.android.ui.NoticeBar
import app.mjolnir.android.ui.SpaceGrotesk
import app.mjolnir.android.ui.rememberMinuteClock
import app.mjolnir.client.Messages
import app.mjolnir.client.initials
import app.mjolnir.client.presenceOf
import app.mjolnir.protocol.Peer

/**
 * The Messages tab per the PhoneHome artboard: the header with Add a friend and New message, the Friend requests card,
 * ACTIVE NOW (friends online, a tap opens their DM) and DIRECT MESSAGES (last line, time or missed call, unread badge).
 * Live: it reads the chat list, the friends and presence as they change.
 */
@Composable
fun MessagesScreen(
    chatVm: ChatViewModel, friendsVm: FriendsViewModel, modifier: Modifier = Modifier,
    onRequests: () -> Unit = {}, onAddFriend: () -> Unit = {}, onNewMessage: () -> Unit = {},
) {
    val list by chatVm.list.collectAsState()
    val friends by friendsVm.ui.collectAsState()
    val presence by chatVm.presence.collectAsState()
    val names by chatVm.nicknameMap.collectAsState()
    val notice by chatVm.notice.collectAsState()
    val now = rememberMinuteClock()
    LaunchedEffect(Unit) { chatVm.refresh(); friendsVm.refresh() }
    val nameOf: (Peer) -> String = { p -> names[p.deviceId] ?: p.name }
    val ui = messagesUi(friends, list, presence, chatVm.selfDeviceId, chatVm::membersOf, nameOf, now)
    MessagesContent(ui, friends, presence, nameOf, now, notice, modifier, chatVm::dismissNotice, friendsVm::dismissNotice, onRequests, onAddFriend, onNewMessage,
        onOpenDm = chatVm::open, onFriend = { chatVm.openDm(it.deviceId) })
}

@Composable
private fun MessagesContent(
    ui: MessagesUi, friends: FriendsUi, presence: Map<String, app.mjolnir.client.Presence>, nameOf: (Peer) -> String, now: Long, notice: String?,
    modifier: Modifier, onDismissNotice: () -> Unit, onDismissFriendsNotice: () -> Unit,
    onRequests: () -> Unit, onAddFriend: () -> Unit, onNewMessage: () -> Unit, onOpenDm: (String) -> Unit, onFriend: (Peer) -> Unit,
) {
    LazyColumn(modifier.fillMaxSize()) {
        item(key = "header") {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(Messages.MESSAGES, Modifier.weight(1f), fontFamily = SpaceGrotesk, fontWeight = FontWeight.Bold, fontSize = 22.sp)
                RoundIconButton(ShellIcons.userPlus, Messages.ADD_A_FRIEND, onAddFriend, tint = Forge.Online)
                RoundIconButton(ShellIcons.newMessage, Messages.NEW_MESSAGE, onNewMessage)
            }
        }
        notice?.let { item(key = "notice") { NoticeBar(it, onDismissNotice) } }
        friends.notice?.let { item(key = "friends-notice") { NoticeBar(it, onDismissFriendsNotice) } }
        item(key = "requests") {
            val shape = RoundedCornerShape(12.dp)
            Row(
                Modifier.padding(start = 20.dp, end = 20.dp, bottom = 10.dp).fillMaxWidth().heightIn(min = 56.dp).clip(shape)
                    .background(Forge.Surface).border(1.dp, Forge.Border, shape).clickable(role = Role.Button, onClick = onRequests)
                    .semantics(mergeDescendants = true) { if (ui.requests > 0) contentDescription = "${Messages.FRIEND_REQUESTS}, ${ui.requests}: ${ui.requestsLine}" }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(ShellIcons.people, contentDescription = null, tint = Forge.Accent, modifier = Modifier.size(22.dp))
                Column(Modifier.weight(1f)) {
                    Text(Messages.FRIEND_REQUESTS, fontWeight = FontWeight.SemiBold)
                    Text(ui.requestsLine, color = Forge.Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (ui.requests > 0) CountBadge(ui.requests)
            }
        }
        item(key = "active-heading") { SectionHeading(Messages.ACTIVE_NOW) }
        item(key = "active") {
            if (ui.activeNow.isEmpty()) Text(Messages.NO_FRIENDS_ONLINE, color = Forge.Muted, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
            else Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                for (friend in ui.activeNow) {
                    val name = nameOf(friend)
                    Column(
                        Modifier.width(64.dp).clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button) { onFriend(friend) }
                            .semantics(mergeDescendants = true) { contentDescription = Messages.messagePerson(name) },
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Avatar(friend.deviceId, initials(name), 52.dp, dot = dotColor(presenceOf(friend, presence), now))
                        Text(name, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        item(key = "dm-heading") { SectionHeading(Messages.DIRECT_MESSAGES) }
        if (ui.dms.isEmpty()) item(key = "dm-empty") {
            Text("No messages yet. Start one with ${Messages.NEW_MESSAGE}.", color = Forge.Muted, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
        }
        for (dm in ui.dms) item(key = dm.chatId) { DmRowItem(dm, presence, now) { onOpenDm(dm.chatId) } }
    }
}

@Composable
private fun SectionHeading(text: String) {
    Text(
        text.uppercase(), color = Forge.Muted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp,
        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 6.dp),
    )
}

/** A DM row: avatar with presence (a group shows its member count), name, unread badge or time / missed call, last line. */
@Composable
private fun DmRowItem(dm: DmRow, presence: Map<String, app.mjolnir.client.Presence>, now: Long, onClick: () -> Unit) {
    val unread = dm.unread > 0
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).clickable(role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) { if (unread) contentDescription = "${dm.title}, ${dm.unread} unread" }
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (dm.groupSize != null) {
            Box(Modifier.size(44.dp).background(Forge.Selected, CircleShape), contentAlignment = Alignment.Center) {
                Text(dm.groupSize.toString(), fontWeight = FontWeight.Bold)
            }
        } else {
            Avatar(dm.partner?.deviceId ?: dm.chatId, dm.initials, 44.dp, dot = dm.partner?.let { dotColor(presenceOf(it, presence), now) })
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(dm.title, Modifier.weight(1f, fill = false), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Box(Modifier.weight(1f))
                if (dm.muted) Text(Messages.MUTED, color = Forge.Muted, fontSize = 11.sp, modifier = Modifier.padding(start = 8.dp))
                if (unread) CountBadge(dm.unread, Modifier.padding(start = 8.dp))
                else dm.trailing?.let { Text(it, color = Forge.Muted, fontSize = 12.sp, maxLines = 1, modifier = Modifier.padding(start = 8.dp)) }
            }
            Text(dm.line, color = if (unread) Forge.Text else Forge.Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
