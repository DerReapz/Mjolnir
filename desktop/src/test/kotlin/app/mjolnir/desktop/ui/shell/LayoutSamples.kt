package app.mjolnir.desktop.ui.shell

import app.mjolnir.client.FriendsTab
import app.mjolnir.client.Presence
import app.mjolnir.client.voice.ActiveVoice
import app.mjolnir.client.voice.VoiceState
import app.mjolnir.desktop.RelayStatus
import app.mjolnir.desktop.ui.ChatsUi
import app.mjolnir.desktop.ui.FriendsUi
import app.mjolnir.desktop.ui.VoiceUi
import app.mjolnir.protocol.Access
import app.mjolnir.protocol.Category
import app.mjolnir.protocol.ChatKind
import app.mjolnir.protocol.ChatMessage
import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.FriendRequest
import app.mjolnir.protocol.FriendsView
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.Permission
import app.mjolnir.protocol.Role
import app.mjolnir.protocol.Space
import app.mjolnir.protocol.VoiceRoom

/** The DesktopServer and DesktopHome artboards' sample data: the Home Test server, its people, and Home's friends. */
object LayoutSamples {
    const val NOW = 1_700_000_000_000L
    private const val MIN = 60_000L

    val me = Peer("dr", "Devilz Reapz", DeviceKind.PC, online = true, voiceRoomId = "lounge")
    val matt = Peer("mm", "Matts mobile", DeviceKind.PHONE, online = true, voiceRoomId = "lounge")
    val bigPc = Peer("bp", "BigPc", DeviceKind.PC, online = true, voiceRoomId = "lounge")
    val andrea = Peer("an", "Andrea", DeviceKind.PC, online = true, away = true, activeAtMs = NOW - 12 * MIN)
    val office = Peer("op", "Office-PC", DeviceKind.PC, online = false, lastSeenMs = NOW - 120 * MIN)
    val zed = Peer("zl", "Zed's laptop", DeviceKind.PC, online = false, lastSeenMs = NOW - 26 * 60 * MIN)
    val sam = Peer("sa", "Sam", DeviceKind.PC, online = true, voiceRoomId = "lounge")
    val kol = Peer("ko", "Kol", DeviceKind.PHONE)

    val adminRole = Role("r-admin", "Admin", "amber", 0, true, Permission.entries.toSet(), "admin")
    val dndRole = Role("r-dnd", "D&D", "purple", 1, true, emptySet())
    val everyone = Role("r-all", "@everyone", "blue", 2, false, setOf(Permission.CREATE_INVITES), "everyone")
    val general = Category("g", "General", 0)
    val dnd = Category("d", "D&D", 1, Access(roleIds = listOf("r-dnd")))
    val investing = Category("i", "Investing", 2)

    val homeTest = Space(
        "ht", "Home Test", "dr", listOf(me, matt, bigPc, andrea, office, zed),
        categories = listOf(general, dnd, investing), roles = listOf(adminRole, dndRole, everyone), myPermissions = Permission.entries.toSet(),
        memberRoles = mapOf("dr" to listOf("r-admin"), "an" to listOf("r-dnd")),
    )
    val dungeonCrew = Space("dc", "Dungeon Crew", "an", listOf(me, andrea))
    val work = Space("w", "Work", "op", listOf(me, office))

    private fun channel(id: String, name: String, cat: String, pos: Int) =
        ChatSummary(id, "ht", "Home Test", name, "dr", 10, 10, true, null, kind = ChatKind.OPEN, categoryId = cat, position = pos)

    val generalChat = channel("c-general", "general", "g", 0)
    val screenshots = channel("c-shots", "screenshots", "g", 1)
    val announcements = channel("c-ann", "announcements", "g", 2)
    val campaign = channel("c-camp", "campaign-notes", "d", 0)
    val maps = channel("c-maps", "maps-and-handouts", "d", 1)
    val crewChat = ChatSummary("c-crew", "dc", "Dungeon Crew", "general", "an", 4, 0, true, null, kind = ChatKind.OPEN)

    val lounge = VoiceRoom("lounge", "ht", "Lounge", "dr", listOf(matt, bigPc, me), mutedIds = listOf("bp"), categoryId = "g")
    val tavern = VoiceRoom("tavern", "ht", "Tavern", "dr", categoryId = "d")

    private fun msg(id: String, author: Peer, text: String, minute: Int) =
        ChatMessage(id, "c-general", author, minute.toLong(), NOW - (10 - minute) * MIN, text = text)

    val messages = listOf(
        msg("m1", matt, "this is general chat. everyone in the server sees it", 1),
        msg("m2", bigPc, "Lounge in 5? join voice", 2),
        msg("m3", me, "on my way", 3),
    ).map { it.copy(sentAtEpochMs = it.sentAtEpochMs - 2 * 24 * 60 * MIN) } // two days ago, so the rows read `Wed 19:04` as on the artboard

    val dmAndrea = ChatSummary("dm-an", "", "", "", "dr", 3, 2, true, msg("d1", andrea, "see you there", 4).copy(chatId = "dm-an"), kind = ChatKind.DM)
    val dmSam = ChatSummary("dm-sa", "", "", "", "dr", 2, 2, true, msg("d2", sam, "gg", 2).copy(chatId = "dm-sa"), kind = ChatKind.DM)
    val group = ChatSummary("g-1", "", "", "Private chat test (from Home Test)", "dr", 1, 1, true, null, kind = ChatKind.GROUP_DM)

    val presence: Map<String, Presence> = listOf(me, matt, bigPc, andrea, office, zed, sam).associate {
        it.deviceId to Presence(it.online, it.lastSeenMs, it.away, it.activeAtMs, it.voiceRoomId)
    }

    fun active(speaking: Set<String> = setOf("mm"), muted: Boolean = false) =
        ActiveVoice("lounge", "Lounge", VoiceState.Live, speaking, muted, talking = false, openMic = false, mutedIds = setOf("bp"))

    val friendsView = FriendsView(friends = listOf(sam, andrea), incoming = listOf(FriendRequest("fr1", kol, me, NOW)), outgoing = emptyList(), blocked = emptyList())

    private val titles = mapOf("dm-an" to "Andrea", "dm-sa" to "Sam", "g-1" to "Private chat test (from Home Test)")

    /** The server view: Home Test open on #general, in voice in Lounge. */
    fun serverUi(
        selected: String? = "c-general", voice: Boolean = true, servers: Boolean = true, showMembers: Boolean = true,
        space: Space = homeTest, unread: Map<String, Int> = mapOf("c-shots" to 2, "c-crew" to 4),
    ) = ChatsUi(
        chats = listOf(generalChat, screenshots, announcements, campaign, maps, crewChat), invites = emptyList(), unread = unread,
        selfId = "dr", adminSpaceIds = setOf("ht"), selectedId = selected, messages = if (selected == "c-general") messages else emptyList(),
        members = homeTest.members, nicknameOf = { it.name }, notice = null, presence = presence,
        voice = VoiceUi(true, listOf(space, dungeonCrew, work), mapOf("ht" to listOf(lounge, tavern)), if (voice) active() else null),
        servers = servers, spaces = listOf(space, dungeonCrew, work), collapsedCategories = setOf("i"),
        friends = true, server = "ht", showMembers = showMembers,
        profile = ProfileUi("dr", "Devilz Reapz", RelayStatus.CONNECTED),
    )

    /** Home: the Friends page (Online), Andrea's DM unread, Sam in voice. */
    fun homeUi(friendsPage: Boolean = true, tab: FriendsTab = FriendsTab.ONLINE, selected: String? = null, view: FriendsView = friendsView) = ChatsUi(
        chats = listOf(generalChat, dmAndrea, dmSam, group), invites = emptyList(), unread = mapOf("dm-an" to 1),
        selfId = "dr", adminSpaceIds = setOf("ht"), selectedId = selected, messages = emptyList(), members = emptyList(),
        nicknameOf = { it.name }, notice = null, presence = presence,
        voice = VoiceUi(true, listOf(homeTest), mapOf("ht" to listOf(lounge, tavern)), null),
        servers = true, spaces = listOf(homeTest), friends = true, titleOf = { titles[it.id] ?: app.mjolnir.desktop.ui.chatTitle(it) },
        server = null, profile = ProfileUi("dr", "Devilz Reapz", RelayStatus.CONNECTED),
        home = HomeUi(
            FriendsUi(view, tab, presence, { it.name }, NOW, roomName = { if (it == "lounge") "Lounge · Home Test" else null }),
            friendsPage = friendsPage,
            activeNow = listOf(ActiveFriend(sam, "Sam", "Lounge · Home Test", lounge)),
        ),
        memberCount = { if (it.id == "g-1") 3 else null },
        partnerOf = { when (it.id) { "dm-an" -> andrea; "dm-sa" -> sam; else -> null } },
        groupFaces = { if (it.id == "g-1") listOf(matt, bigPc) else emptyList() },
    )
}
