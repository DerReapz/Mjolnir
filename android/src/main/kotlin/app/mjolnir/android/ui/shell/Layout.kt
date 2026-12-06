package app.mjolnir.android.ui.shell

import app.mjolnir.android.ui.ChatListUi
import app.mjolnir.android.ui.FriendsUi
import app.mjolnir.android.ui.SpacesUi
import app.mjolnir.android.ui.clockTime
import app.mjolnir.android.ui.listTime
import app.mjolnir.client.AccountState
import app.mjolnir.client.Messages
import app.mjolnir.client.groupFaces
import app.mjolnir.client.findConversations
import app.mjolnir.client.ConversationMatch
import app.mjolnir.client.MemberGroup
import app.mjolnir.client.Presence
import app.mjolnir.client.canTakeOver
import app.mjolnir.client.dmPartner
import app.mjolnir.client.initials
import app.mjolnir.client.presenceOf
import app.mjolnir.client.voice.ActiveVoice
import app.mjolnir.protocol.CallOutcome
import app.mjolnir.protocol.ChatEvent
import app.mjolnir.protocol.ChatKind
import app.mjolnir.protocol.ChatMessage
import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.Space
import app.mjolnir.protocol.VoiceRoom

/*
 * The phone's stage 3 layout as plain models (the PhoneServer, PhoneHome and PhoneVoice artboards): what the bottom
 * navigation, the server rail, the channel column, the member sheet, Messages, You and the voice screen show. The
 * composables in this package draw them; the view models they read are the ones the old tabs used.
 */

/** The bottom navigation: Servers, Messages, Send, You. */
enum class PhoneTab(val label: String) {
    SERVERS(Messages.SERVERS),
    MESSAGES(Messages.MESSAGES),
    SEND(Messages.SEND),
    YOU(Messages.YOU),
}

/** The tabs shown: Messages (friends, DMs, calls) only on a relay with friends (protocol 4, signed in). */
fun phoneTabs(friendFeatures: Boolean): List<PhoneTab> =
    if (friendFeatures) PhoneTab.entries else PhoneTab.entries - PhoneTab.MESSAGES

/** The Send tab's own row: today's Send screen, Received (Caught), Devices and the Guest room. */
enum class SendSection(val label: String) {
    SEND(Messages.SEND),
    RECEIVED(Messages.RECEIVED),
    DEVICES(Messages.DEVICES),
    GUEST(Messages.GUEST_ROOM),
}

/** One icon of the Servers tab's rail. */
sealed interface RailEntry {
    /** Home: friends and messages (opens Messages); [badge] = unread DMs + friend requests waiting. */
    data class Home(val badge: Int) : RailEntry

    data class Server(val id: String, val name: String, val initials: String, val unread: Int, val selected: Boolean) : RailEntry {
        /** What a screen reader says: the name, and the unread count when there is one. */
        val description: String get() = Messages.railServer(name, unread)
    }

    /** "+": Add or join a server. */
    data object Add : RailEntry
}

/** The rail: Home (with friends), then each server in the relay's order (as on the PC) with its unread count, then "+". */
fun serverRail(spaces: List<Space>, list: ChatListUi, selectedId: String?, friendFeatures: Boolean, pendingRequests: Int): List<RailEntry> {
    val unreadBySpace = list.groups.associate { g -> g.spaceId to (g.channels + g.privateChats).sumOf { it.unread } }
    return buildList {
        if (friendFeatures) add(RailEntry.Home(list.direct.sumOf { it.unread } + pendingRequests))
        for (space in spaces) {
            add(RailEntry.Server(space.id, space.name, initials(space.name, oneWord = 1), unreadBySpace[space.id] ?: 0, space.id == selectedId))
        }
        add(RailEntry.Add)
    }
}

/** The server whose channels show: the one chosen if this phone is still in it, else the rail's first; null with none. */
fun pickServer(spaces: List<Space>, chosen: String?): String? =
    spaces.firstOrNull { it.id == chosen }?.id ?: spaces.firstOrNull()?.id

/** What the server header's menu (the name with its chevron) offers. */
enum class ServerAction(val label: String) {
    SETTINGS(Messages.SERVER_SETTINGS),
    INVITE(Messages.INVITE_PEOPLE),
    /** An older relay's space only: a server holds no private chats. */
    NEW_CHAT(Messages.NEW_CHAT_PHONE),
    NEW_TEXT_CHANNEL(Messages.NEW_TEXT_CHANNEL),
    NEW_VOICE_CHANNEL(Messages.NEW_VOICE_CHANNEL),
    RENAME(Messages.RENAME_SERVER),
    DELETE(Messages.DELETE_SERVER),
    LEAVE(Messages.LEAVE_SERVER),
    TAKE_OVER(Messages.TAKE_OVER_AS_ADMIN),
}

/**
 * The server menu, by right: Server settings (a relay with servers, with a tab to show), Invite people (an invite link
 * with Create invites; below protocol 3 the admin's code), New text channel (with Manage channels; New chat below
 * protocol 3, whose spaces still have private chats), New voice channel (a relay with voice; on a server with Manage channels), then Rename and Delete for the admin, Leave (and Take over once the admin is silent) for a member.
 */
fun serverActions(space: Space, ui: SpacesUi, canCreateChannels: Boolean, voiceSupported: Boolean): List<ServerAction> {
    val admin = space.adminId == ui.selfId
    return buildList {
        if (ui.canOpenSettings(space)) add(ServerAction.SETTINGS)
        if (ui.canInviteByLink(space) || (!ui.serverFeatures && admin)) add(ServerAction.INVITE)
        if (!ui.serverFeatures) add(ServerAction.NEW_CHAT) else if (canCreateChannels) add(ServerAction.NEW_TEXT_CHANNEL)
        if (voiceSupported && (!ui.serverFeatures || canCreateChannels)) add(ServerAction.NEW_VOICE_CHANNEL)
        if (admin) {
            add(ServerAction.RENAME)
            add(ServerAction.DELETE)
        } else {
            add(ServerAction.LEAVE)
            if (canTakeOver(space)) add(ServerAction.TAKE_OVER)
        }
    }
}

/** Someone in a voice room, as the room's row and the voice screen show them. */
data class RoomPerson(val id: String, val name: String, val initials: String, val speaking: Boolean, val muted: Boolean)

/** A voice room's row: `n/8`, the avatars of the people inside and their names. */
data class VoiceRoomLine(val count: String, val people: List<RoomPerson>, val names: String)

/** [room]'s row; who speaks is known only in the room this phone is in ([active]). */
fun voiceRoomLine(room: VoiceRoom, active: ActiveVoice?, selfId: String?, nameOf: (Peer) -> String): VoiceRoomLine {
    val here = active?.takeIf { it.roomId == room.id }
    val people = room.participants.map { p ->
        val name = nameOf(p)
        RoomPerson(
            p.deviceId, name, initials(name), speaking = here != null && p.deviceId in here.speaking,
            muted = here?.showsMuted(p.deviceId, selfId) ?: (p.deviceId in room.mutedIds),
        )
    }
    return VoiceRoomLine(Messages.voiceCount(room.participants.size, room.maxParticipants), people, people.joinToString(", ") { it.name })
}

/** What the voice screen shows: where the room is, who is in it (id to name), and the line under the room's name. */
data class VoiceScreenModel(val place: String, val people: List<Pair<String, String>>, val subtitle: String)

/**
 * The voice screen's model. A server's room: its server as the place and the people its room list has. A DM or group
 * DM call (a room in no server's list): the person or group it is with (the call's room is named so) as the place, and
 * the people the session's roster has, named through [names] (nicknames), the group call's people, or for a DM the
 * person called. Before anyone is known: just you. [nameOf] names a server room's people.
 */
fun voiceScreenModel(voice: app.mjolnir.android.ui.PhoneVoiceUi, serverName: String?, names: Map<String, String>, nameOf: (Peer) -> String): VoiceScreenModel {
    val active = voice.active ?: return VoiceScreenModel(serverName.orEmpty(), emptyList(), "")
    val self = voice.selfId
    val room = voice.activeRoom
    val people: List<Pair<String, String>>
    val place: String
    val max: Int
    if (room != null) {
        place = serverName.orEmpty()
        max = room.maxParticipants
        people = room.participants.map { it.deviceId to (if (it.deviceId == self) Messages.YOU else nameOf(it)) }
    } else {
        val group = voice.groupCalls.values.firstOrNull { it.roomId == active.roomId }
        place = active.roomName
        max = if (group != null) app.mjolnir.protocol.Limits.MAX_GROUP_DM_PEOPLE else app.mjolnir.protocol.Limits.MAX_DM_CALL_PEOPLE
        people = active.participants.map { id ->
            id to when (id) {
                self -> Messages.YOU
                else -> names[id] ?: group?.participants?.firstOrNull { it.deviceId == id }?.let(nameOf) ?: if (group == null) active.roomName else Messages.SOMEONE
            }
        }
    }
    val shown = people.ifEmpty { listOf((self ?: "me") to Messages.YOU) }
    val subtitle = if (place.isEmpty()) "" else voiceScreenSubtitle(place, people.size.coerceAtLeast(1), max)
    return VoiceScreenModel(place, shown, subtitle)
}

/** Under the voice screen's room name: "Home Test · 3 of 8". */
fun voiceScreenSubtitle(place: String, n: Int, max: Int): String = Messages.roomOccupancy(place, n, max)

/** The voice screen's line under its buttons. */
fun voiceModeHint(openMic: Boolean): String = Messages.voiceModeHint(openMic)

/** The voice screen's Sound line from the output route's key (`{type}:{name}`, or `default`): Speaker, Headset or Phone. */
fun soundLabel(routeKey: String): String = when (routeKey.substringBefore(':').toIntOrNull()) {
    TYPE_BUILTIN_SPEAKER -> Messages.SPEAKER
    in HEADSET_TYPES -> Messages.HEADSET
    else -> Messages.PHONE_EARPIECE
}

private const val TYPE_BUILTIN_SPEAKER = 2

/** `AudioDeviceInfo` headset types: wired headset 3 and headphones 4, Bluetooth SCO 7 and A2DP 8, USB headset 22, BLE headset 26. */
private val HEADSET_TYPES = setOf(3, 4, 7, 8, 22, 26)

/** The member sheet (`Members · n online`): grouped by role on a relay with servers, one list before. */
data class MembersSheetUi(val title: String, val groups: List<MemberGroup>)

fun membersSheet(space: Space, ui: SpacesUi): MembersSheetUi =
    MembersSheetUi(
        ui.membersTitle(space),
        if (ui.serverFeatures) ui.memberGroups(space) else listOf(MemberGroup(Messages.memberGroup(Messages.MEMBERS, space.members.size), space.members.sortedBy { ui.nameOf(it).lowercase() })),
    )

/** What a member's row offers in the sheet. */
enum class MemberAction(val label: String) {
    MAKE_ADMIN(Messages.MAKE_ADMIN),
    KICK(Messages.KICK),
    REMOVE(Messages.REMOVE),
    RESET_PIN(Messages.RESET_PIN),
}

/** By right, never on one's own row: Make admin (the admin), Kick (the role hierarchy) or Remove (below protocol 3), Reset PIN. */
fun memberActions(space: Space, member: Peer, ui: SpacesUi): List<MemberAction> {
    if (member.deviceId == ui.selfId) return emptyList()
    val admin = space.adminId == ui.selfId
    return buildList {
        if (admin) add(MemberAction.MAKE_ADMIN)
        if (ui.serverFeatures) { if (ui.canKick(space, member)) add(MemberAction.KICK) } else if (admin) add(MemberAction.REMOVE)
        if (ui.canResetPin(space, member)) add(MemberAction.RESET_PIN)
    }
}

/** One DM or group DM in Messages. [trailing] is the time (or the missed call) when there is no unread badge. */
data class DmRow(
    val chatId: String,
    val title: String,
    val initials: String,
    val line: String,
    val trailing: String?,
    val unread: Int,
    val missedCall: Boolean,
    /** A group DM's member count (its avatar); null for a DM. */
    val groupSize: Int?,
    /** A DM's other person (their presence dot). */
    val partner: Peer?,
    val muted: Boolean,
    /** A group DM's avatar: two of its other members, overlapped ([groupFaces]); empty for a DM. */
    val faces: List<Peer> = emptyList(),
)

/** The Messages tab: the Friend requests card, ACTIVE NOW, DIRECT MESSAGES. */
data class MessagesUi(
    val requests: Int, val requestsLine: String, val activeNow: List<Peer>, val dms: List<DmRow>,
    /** *Find or start a conversation*: friends whose name matches the search and who have no DM yet. */
    val startWith: List<Peer> = emptyList(),
)

fun messagesUi(
    friends: FriendsUi, list: ChatListUi, presence: Map<String, Presence>, selfId: String?,
    membersOf: (chatId: String) -> List<Peer>, nameOf: (Peer) -> String, now: Long,
    /** The search's text: the DMs it matches, and friends with no DM to start one ([findConversations]). */
    query: String = "",
): MessagesUi {
    if (!friends.enabled) return MessagesUi(0, Messages.NO_PENDING_REQUESTS, emptyList(), emptyList())
    val first = friends.incoming.firstOrNull()
    val line = if (first == null) Messages.NO_PENDING_REQUESTS else Messages.friendRequestsLine(nameOf(first.from), friends.incoming.size - 1)
    val active = friends.allFriends.filter { presenceOf(it, presence).online }.sortedBy { nameOf(it).lowercase() }
    val found = findConversations(query, list.direct.map { it.chat to it.title }, friends.allFriends,
        dmPartners = list.direct.filter { it.chat.kind == ChatKind.DM }.mapNotNullTo(HashSet()) { dmPartner(it.chat, membersOf(it.chat.id), selfId)?.deviceId }, nameOf = nameOf)
    val shown = found.filterIsInstance<ConversationMatch.Open>().mapTo(HashSet()) { it.chat.id }
    val dms = list.direct.filter { it.chat.id in shown }.map { row ->
        val chat = row.chat
        val members = membersOf(chat.id)
        val last = chat.lastMessage
        val missed = last != null && isMissedCall(last, selfId)
        DmRow(
            chat.id, row.title, initials(row.title), dmLine(chat, last, selfId, members, nameOf),
            trailing = when {
                row.unread > 0 -> null
                missed -> Messages.missedCallAt(clockTime(last!!.sentAtEpochMs))
                else -> last?.let { listTime(it.sentAtEpochMs, now) }
            },
            unread = row.unread, missedCall = missed,
            groupSize = if (chat.kind == ChatKind.GROUP_DM) members.size.takeIf { it > 0 } else null,
            partner = dmPartner(chat, members, selfId), muted = chat.muted,
            faces = if (chat.kind == ChatKind.GROUP_DM) groupFaces(members, selfId) else emptyList(),
        )
    }
    return MessagesUi(friends.incoming.size, line, active, dms, found.filterIsInstance<ConversationMatch.Start>().map { it.friend })
}

/** True when [m] is a call this person missed (the callee's "Missed call"). */
private fun isMissedCall(m: ChatMessage, selfId: String?): Boolean {
    val call = m.event as? ChatEvent.Call ?: return false
    return (call.outcome == CallOutcome.MISSED || call.outcome == CallOutcome.DECLINED) && m.author.deviceId != selfId
}

/** A DM's last line: own messages start "You:", the other person's DM message is bare, a group's names its author. */
private fun dmLine(chat: ChatSummary, last: ChatMessage?, selfId: String?, members: List<Peer>, nameOf: (Peer) -> String): String {
    last ?: return Messages.NO_MESSAGES_YET
    fun nameOfId(id: String) = members.firstOrNull { it.deviceId == id }?.let(nameOf) ?: last.author.takeIf { it.deviceId == id }?.let(nameOf) ?: "Someone"
    if (last.event != null) return Messages.systemLine(last, selfId, ::nameOfId)
    val text = Messages.messagePreview(last)
    return when {
        last.author.deviceId == selfId -> Messages.youSaid(text)
        chat.kind == ChatKind.DM -> text
        else -> "${nameOf(last.author)}: $text"
    }
}

/** The parts of today's Settings, each under one of You's rows. */
enum class SettingsPart { ACCOUNT, RELAY, DEVICE_NAME, BLOCKED, FLICK, LARGE_FILES, CLIPS, VOICE, UPDATES, LICENCES }

/** You's rows (profile and status above them); each opens its part of today's Settings. */
enum class YouItem(val label: String, val parts: Set<SettingsPart>) {
    ACCOUNT(Messages.ACCOUNT, setOf(SettingsPart.ACCOUNT, SettingsPart.RELAY, SettingsPart.DEVICE_NAME, SettingsPart.BLOCKED)),
    VOICE(Messages.VOICE_SETTINGS, setOf(SettingsPart.VOICE)),
    SENDING(Messages.SEND_SETTINGS, setOf(SettingsPart.FLICK, SettingsPart.LARGE_FILES, SettingsPart.CLIPS)),
    UPDATES(Messages.CHECK_FOR_UPDATES, setOf(SettingsPart.UPDATES)),
    ABOUT(Messages.ABOUT, setOf(SettingsPart.LICENCES)),
}

/** The You row that holds [part]. */
fun youPageFor(part: SettingsPart): YouItem = YouItem.entries.first { part in it.parts }

/** You's status dot: green online, yellow away, grey offline. */
enum class YouDot { ONLINE, AWAY, OFFLINE }

/** You's header: the account's display name (device mode: the device's name), initials, the status line and dot (none while unknown). */
data class YouProfile(val name: String, val initials: String, val status: String, val dot: YouDot? = null)

fun youProfile(account: AccountState?, deviceName: String, voiceRoom: String?, presence: Presence? = null): YouProfile {
    val name = (account as? AccountState.SignedIn)?.account?.displayName?.ifBlank { null }
        ?: (account as? AccountState.SignedIn)?.account?.username ?: deviceName
    // The relay's word on you (as the PC's user panel follows its relay): nothing while it is unknown.
    val (status, dot) = when {
        voiceRoom != null -> Messages.inVoice(voiceRoom) to YouDot.ONLINE
        presence == null -> "" to null
        presence.online && presence.away -> Messages.AWAY to YouDot.AWAY
        presence.online -> Messages.ONLINE to YouDot.ONLINE
        else -> Messages.OFFLINE to YouDot.OFFLINE
    }
    return YouProfile(name, initials(name), status, dot)
}
