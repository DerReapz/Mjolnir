package app.mjolnir.android.ui.shell

import app.mjolnir.android.ui.ChatListUi
import app.mjolnir.android.ui.ChatRow
import app.mjolnir.android.ui.FriendsUi
import app.mjolnir.android.ui.SpacesUi
import app.mjolnir.client.AccountState
import app.mjolnir.client.Messages
import app.mjolnir.client.Presence
import app.mjolnir.client.voice.ActiveVoice
import app.mjolnir.client.voice.VoiceState
import app.mjolnir.protocol.Account
import app.mjolnir.protocol.CallOutcome
import app.mjolnir.protocol.Category
import app.mjolnir.protocol.ChatEvent
import app.mjolnir.protocol.ChatKind
import app.mjolnir.protocol.ChatMessage
import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.FriendRequest
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.Role
import app.mjolnir.protocol.Space
import app.mjolnir.protocol.VoiceRoom
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

/** The phone's stage 3 layout (PhoneServer, PhoneHome, PhoneVoice artboards) as the screens' models compute it. */
class LayoutViewModelTest {
    private val me = Peer("me", "Devilz Reapz", DeviceKind.PHONE)
    private val matt = Peer("matt", "Matts mobile", DeviceKind.PHONE)
    private val big = Peer("big", "BigPc", DeviceKind.PC)
    private val sam = Peer("sam", "Sam", DeviceKind.PHONE)
    private val andrea = Peer("andrea", "Andrea", DeviceKind.PHONE)
    private val kol = Peer("kol", "Kol", DeviceKind.PHONE)
    private val zone = ZoneId.systemDefault()
    private val now = LocalDateTime.of(2026, 11, 30, 20, 0).atZone(zone).toInstant().toEpochMilli()
    private val at1840 = LocalDateTime.of(2026, 11, 30, 18, 40).atZone(zone).toInstant().toEpochMilli()

    private fun space(id: String, name: String, admin: Peer = me, members: List<Peer> = listOf(me), categories: List<Category> = emptyList()) =
        Space(id, name, admin.deviceId, members, categories = categories)

    private fun chat(id: String, spaceId: String, name: String, kind: ChatKind = ChatKind.OPEN, last: ChatMessage? = null) =
        ChatSummary(id, spaceId, if (spaceId.isEmpty()) "" else "Home Test", name, me.deviceId, 1, 0, true, last, kind)

    private fun row(chat: ChatSummary, unread: Int = 0, title: String = chat.name) = ChatRow(chat, unread, "", chat.lastMessage?.sentAtEpochMs, title = title)

    @Test fun bottomNavFourTabs() {
        val tabs = phoneTabs(friendFeatures = true)
        assertEquals(listOf(PhoneTab.SERVERS, PhoneTab.MESSAGES, PhoneTab.SEND, PhoneTab.YOU), tabs)
        assertEquals(listOf("Servers", "Messages", "Send", "You"), tabs.map { it.label })
        // The Send tab keeps today's Send screen and its neighbours.
        assertEquals(listOf("Send", "Received", "Devices", "Guest room"), SendSection.entries.map { it.label })
    }

    @Test fun serversRailAndChannelList() {
        val general = Category("cg", "General", 0)
        val home = space("s1", "Home Test", categories = listOf(general))
        val dnd = space("s2", "Dungeon Crew", admin = matt, members = listOf(me, matt))
        val work = space("s3", "Work", admin = big, members = listOf(me, big))
        val dm = chat("d1", "", "", ChatKind.DM)
        val list = ChatListUi(
            groups = listOf(
                app.mjolnir.android.ui.ChatGroup("Dungeon Crew", listOf(row(chat("c2", "s2", "tavern"), unread = 3), row(chat("c3", "s2", "notes"), unread = 1)), emptyList(), "s2"),
            ),
            direct = listOf(row(dm, unread = 1)), friends = true,
        )
        val rail = serverRail(listOf(work, home, dnd), list, selectedId = "s1", friendFeatures = true, pendingRequests = 1)
        // Home (DMs) on top with unread DMs + requests, then the servers in the relay's order (as on the PC), then "+".
        assertEquals(RailEntry.Home(badge = 2), rail.first())
        assertEquals(RailEntry.Add, rail.last())
        val servers = rail.filterIsInstance<RailEntry.Server>()
        assertEquals(listOf("Work", "Home Test", "Dungeon Crew"), servers.map { it.name })
        assertEquals(listOf("W", "HT", "DC"), servers.map { it.initials })
        assertEquals(listOf(0, 0, 4), servers.map { it.unread })
        assertEquals(listOf(false, true, false), servers.map { it.selected })
        assertEquals("Dungeon Crew, 4 unread", servers[2].description)
        assertEquals("Home Test", servers[1].description)
        // The chosen server, else the first one in the relay's order; none without servers.
        assertEquals("s3", pickServer(listOf(home, work), "s3"))
        assertEquals("s3", pickServer(listOf(work, home), "gone"))
        assertEquals(null, pickServer(emptyList(), "s1"))
        // The header menu: everything the old Spaces card offered, by right.
        val ui = SpacesUi(spaces = listOf(home, dnd), selfId = me.deviceId, serverFeatures = true)
        val mine = serverActions(home, ui, canCreateChannels = true, voiceSupported = true)
        assertEquals(
            listOf(ServerAction.SETTINGS, ServerAction.INVITE, ServerAction.NEW_TEXT_CHANNEL, ServerAction.NEW_VOICE_CHANNEL, ServerAction.RENAME, ServerAction.DELETE),
            mine,
        )
        assertEquals(listOf("Server settings", "Invite people", "New text channel", "New voice channel", "Rename server", "Delete server"), mine.map { it.label })
        // Servers have no private chats: without Manage channels there is nothing to create, and never a New chat.
        val theirs = serverActions(dnd.copy(adminSilent = true), ui, canCreateChannels = false, voiceSupported = true)
        assertEquals(listOf(ServerAction.LEAVE, ServerAction.TAKE_OVER), theirs)
        assertEquals("Leave server", ServerAction.LEAVE.label)
    }

    @Test fun voiceRoomAvatarsNamesCount() {
        val lounge = VoiceRoom("r1", "s1", "Lounge", "matt", participants = listOf(matt, big), mutedIds = listOf("big"))
        val active = ActiveVoice("r1", "Lounge", VoiceState.Live, speaking = setOf("matt"), muted = false, talking = false, openMic = true, mutedIds = setOf("big"))
        val line = voiceRoomLine(lounge, active, me.deviceId) { it.name }
        assertEquals("2/8", line.count)
        assertEquals("Matts mobile, BigPc", line.names)
        assertEquals(listOf("MM", "BP"), line.people.map { it.initials })
        assertEquals(listOf(true, false), line.people.map { it.speaking })
        assertEquals(listOf(false, true), line.people.map { it.muted })
        // Not in the room: who is there, nobody shown speaking.
        val outside = voiceRoomLine(lounge, null, me.deviceId) { it.name }
        assertEquals(listOf(false, false), outside.people.map { it.speaking })
        assertEquals(listOf(false, true), outside.people.map { it.muted }) // the relay's mute list
        assertEquals("0/8", voiceRoomLine(lounge.copy(participants = emptyList()), null, null) { it.name }.count)
        // The voice screen's header and sound line.
        assertEquals("Home Test · 3 of 8", voiceScreenSubtitle("Home Test", 3, 8))
        // The empty states' copy (shared Messages), saying where to start one.
        assertEquals("No chats yet. Start one with New chat in the server menu.", Messages.noChatsYet(Messages.NEW_CHAT_PHONE)) // an older relay's server
        assertEquals("No channels yet. Start one with New text channel in the server menu.", Messages.noChannelsYet(canCreate = true))
        assertEquals("No messages yet. Start one with New message.", Messages.NO_DMS_YET)
        assertEquals("Back to Home Test, voice keeps going", Messages.backKeepsVoice("Home Test"))
        assertEquals("Speaker", soundLabel("2:Pixel"))
        assertEquals("Headset", soundLabel("7:Buds"))
        assertEquals("Phone", soundLabel("default"))
        assertEquals("Open mic · voice keeps going with the screen off", voiceModeHint(openMic = true))
        assertEquals("Push to talk · voice keeps going with the screen off", voiceModeHint(openMic = false))
    }

    @Test fun membersSheetOnlineCount() {
        val adminRole = Role("ra", "Admin", "amber", 0, true, emptySet(), builtIn = "admin")
        val dndRole = Role("rd", "D&D", "purple", 1, true, emptySet())
        val everyone = Role("re", "@everyone", "grey", 2, false, emptySet(), builtIn = "everyone")
        val home = Space(
            "s1", "Home Test", me.deviceId, listOf(me, matt, big, sam), roles = listOf(adminRole, dndRole, everyone),
            memberRoles = mapOf(me.deviceId to listOf("ra"), "matt" to listOf("rd")),
        )
        val presence = mapOf(
            me.deviceId to Presence(true, null), "matt" to Presence(true, null), "big" to Presence(true, null, away = true), "sam" to Presence(false, 1L),
        )
        val ui = SpacesUi(spaces = listOf(home), selfId = me.deviceId, presence = presence, serverFeatures = true)
        val sheet = membersSheet(home, ui)
        assertEquals("Members · 3 online", sheet.title)
        assertEquals(listOf("ADMIN — 1", "D&D — 1", "ONLINE — 1", "OFFLINE — 1"), sheet.groups.map { it.title.uppercase() })
        // Actions by right: the admin may make admin, kick and (on an accounts relay) reset a PIN; never on their own row.
        assertEquals(listOf(MemberAction.MAKE_ADMIN, MemberAction.KICK), memberActions(home, matt, ui))
        assertEquals(emptyList(), memberActions(home, me, ui))
        assertEquals(listOf(MemberAction.MAKE_ADMIN, MemberAction.KICK, MemberAction.RESET_PIN), memberActions(home, matt, ui.copy(accounts = true)))
        // A relay below protocol 3: one flat list and Remove instead of Kick.
        val old = SpacesUi(spaces = listOf(home), selfId = me.deviceId, presence = presence)
        val flat = membersSheet(home, old)
        assertEquals("Members · 3 online", flat.title)
        assertEquals(1, flat.groups.size)
        assertEquals(listOf(MemberAction.MAKE_ADMIN, MemberAction.REMOVE), memberActions(home, matt, old))
        // Live: a member coming online moves the count without reopening the sheet.
        assertEquals("Members · 4 online", membersSheet(home, ui.copy(presence = presence + ("sam" to Presence(true, null)))).title)
    }

    @Test fun messagesRequestsActiveNowDmsMissedCalls() {
        val toAndrea = chat("d1", "", "", ChatKind.DM, ChatMessage("m1", "d1", andrea, 3, at1840 - 60_000, text = "sent the map files, check them before Friday"))
        val toSam = chat("d2", "", "", ChatKind.DM, ChatMessage("m2", "d2", sam, 4, at1840, event = ChatEvent.Call(CallOutcome.MISSED)))
        val mineToSam = chat("d3", "", "", ChatKind.DM, ChatMessage("m3", "d3", me, 5, at1840, text = "call you back after dinner"))
        val group = chat("g1", "", "Private chat test (from Home Test)", ChatKind.GROUP_DM, ChatMessage("m4", "g1", big, 6, at1840, event = ChatEvent.MemberJoined("big")))
        val list = ChatListUi(
            direct = listOf(row(toAndrea, unread = 1, title = "Andrea"), row(toSam, title = "Sam"), row(mineToSam, title = "Sam"), row(group)),
            friends = true,
        )
        val friends = FriendsUi(
            enabled = true, allFriends = listOf(andrea, kol, sam), incoming = listOf(FriendRequest("f1", kol, me, 1)), pendingCount = 1,
        )
        val presence = mapOf("sam" to Presence(true, null), "andrea" to Presence(true, null, away = true), "kol" to Presence(false, 1L))
        val members = mapOf("d1" to listOf(me, andrea), "d2" to listOf(me, sam), "d3" to listOf(me, sam), "g1" to listOf(me, big, matt))
        val ui = messagesUi(friends, list, presence, me.deviceId, membersOf = { members[it].orEmpty() }, nameOf = { it.name }, now = now)
        assertEquals(1, ui.requests)
        assertEquals("Kol wants to be friends", ui.requestsLine)
        assertEquals(listOf("Andrea", "Sam"), ui.activeNow.map { it.name }) // online and away friends, by name
        assertEquals(listOf("Andrea", "Sam", "Sam", "Private chat test (from Home Test)"), ui.dms.map { it.title })
        val (a, s, mine, g) = ui.dms
        assertEquals("sent the map files, check them before Friday", a.line)
        assertEquals(1, a.unread)
        assertEquals(null, a.trailing) // the badge instead of a time
        assertEquals("andrea", a.partner?.deviceId)
        assertEquals("AN", a.initials)
        assertTrue(s.missedCall)
        assertEquals("Missed call · 18:40", s.trailing)
        assertEquals("You: call you back after dinner", mine.line)
        assertEquals("18:40", mine.trailing)
        assertFalse(mine.missedCall)
        assertEquals(3, g.groupSize)
        assertEquals("BigPc joined", g.line)
        assertEquals(listOf(big, matt), g.faces) // the group avatar: two members overlapped
        assertEquals(emptyList(), a.faces)
        // Find or start a conversation: the DMs whose name matches, then friends with no DM yet to start one.
        val k = messagesUi(friends, list, presence, me.deviceId, membersOf = { members[it].orEmpty() }, nameOf = { it.name }, now = now, query = "k")
        assertEquals(emptyList(), k.dms.map { it.title })
        assertEquals(listOf(kol), k.startWith)
        val sams = messagesUi(friends, list, presence, me.deviceId, membersOf = { members[it].orEmpty() }, nameOf = { it.name }, now = now, query = "sam")
        assertEquals(listOf("Sam", "Sam"), sams.dms.map { it.title })
        assertEquals(emptyList(), sams.startWith, "Sam has a DM: found, not offered again")
        assertEquals(emptyList(), ui.startWith)
        assertEquals("Find or start a conversation", Messages.FIND_OR_START_CONVERSATION)
        // Several requests, and none.
        val two = friends.copy(incoming = friends.incoming + FriendRequest("f2", sam, me, 2), pendingCount = 2)
        assertEquals("Kol and 1 more want to be friends", messagesUi(two, list, presence, me.deviceId, { emptyList() }, { it.name }, now).requestsLine)
        assertEquals(Messages.NO_PENDING_REQUESTS, messagesUi(friends.copy(incoming = emptyList(), pendingCount = 0), list, presence, me.deviceId, { emptyList() }, { it.name }, now).requestsLine)
    }

    @Test fun youHoldsSettingsAndUpdates() {
        assertEquals(listOf(YouItem.ACCOUNT, YouItem.VOICE, YouItem.SENDING, YouItem.UPDATES, YouItem.ABOUT), YouItem.entries)
        assertEquals(listOf("Account", "Voice settings", "Send settings", "Check for updates", "About"), YouItem.entries.map { it.label })
        val acct = AccountState.SignedIn(Account("me", "devilz", "Devilz Reapz"))
        val signedIn = youProfile(acct, "Pixel 8", voiceRoom = null, presence = Presence(online = true, lastSeenMs = null))
        assertEquals(YouProfile("Devilz Reapz", "DR", "Online", YouDot.ONLINE), signedIn)
        assertEquals(YouProfile("Devilz Reapz", "DR", "In voice: Lounge", YouDot.ONLINE), youProfile(acct, "Pixel 8", "Lounge", Presence(true, null)))
        // The relay's own word on you: away (idle), offline (not connected), or nothing while unknown (no relay yet, an old relay).
        assertEquals(YouProfile("Devilz Reapz", "DR", "Away", YouDot.AWAY), youProfile(acct, "Pixel 8", null, Presence(true, null, away = true, activeAtMs = 5)))
        assertEquals(YouProfile("Devilz Reapz", "DR", "Offline", YouDot.OFFLINE), youProfile(acct, "Pixel 8", null, Presence(false, 10)))
        assertEquals(YouProfile("Devilz Reapz", "DR", "", null), youProfile(acct, "Pixel 8", null, presence = null))
        val device = youProfile(AccountState.DeviceMode, "Pixel 8", null, null)
        assertEquals("Pixel 8", device.name)
        assertEquals("P8", device.initials)
        // Every old Settings section is under one of You's rows.
        assertEquals(YouItem.VOICE, youPageFor(SettingsPart.VOICE))
        assertEquals(YouItem.ACCOUNT, youPageFor(SettingsPart.ACCOUNT))
        assertEquals(YouItem.ACCOUNT, youPageFor(SettingsPart.RELAY))
        assertEquals(YouItem.ACCOUNT, youPageFor(SettingsPart.BLOCKED))
        assertEquals(YouItem.SENDING, youPageFor(SettingsPart.FLICK))
        assertEquals(YouItem.SENDING, youPageFor(SettingsPart.LARGE_FILES))
        assertEquals(YouItem.ABOUT, youPageFor(SettingsPart.LICENCES))
        assertEquals(YouItem.UPDATES, youPageFor(SettingsPart.UPDATES))
        assertEquals(SettingsPart.entries.toSet(), YouItem.entries.flatMap { it.parts }.toSet())
    }

    @Test fun degradesOnOlderRelay() {
        // Below protocol 4 or in device mode: no Messages tab, no Home on the rail.
        assertEquals(listOf(PhoneTab.SERVERS, PhoneTab.SEND, PhoneTab.YOU), phoneTabs(friendFeatures = false))
        val crew = space("s1", "Crew")
        val rail = serverRail(listOf(crew), ChatListUi(), selectedId = null, friendFeatures = false, pendingRequests = 0)
        assertEquals(listOf(RailEntry.Server("s1", "Crew", "C", 0, false), RailEntry.Add), rail)
        // Below protocol 3: no server settings or invite links; the admin's invite code and Rename/Delete stay.
        val old = SpacesUi(spaces = listOf(crew), selfId = me.deviceId, serverFeatures = false)
        val actions = serverActions(crew, old, canCreateChannels = false, voiceSupported = false)
        assertEquals(listOf(ServerAction.INVITE, ServerAction.NEW_CHAT, ServerAction.RENAME, ServerAction.DELETE), actions)
        assertFalse(ServerAction.SETTINGS in actions)
        // A relay without voice: no voice rooms to make.
        assertFalse(ServerAction.NEW_VOICE_CHANNEL in actions)
        // Messages with friends off: nothing to show.
        val ui = messagesUi(FriendsUi(), ChatListUi(), emptyMap(), me.deviceId, { emptyList() }, { it.name }, now)
        assertEquals(0, ui.requests)
        assertTrue(ui.dms.isEmpty() && ui.activeNow.isEmpty())
    }

    @Test fun voiceScreenInACallShowsEveryoneAndTheCallsName() {
        fun active(room: String, name: String, ids: List<String>) =
            ActiveVoice(room, name, VoiceState.Live, emptySet(), muted = false, talking = false, openMic = true, participants = ids)
        // A DM call: its room is in no server's list, so the session's roster says who is there; the place is the person.
        val dm = app.mjolnir.android.ui.PhoneVoiceUi(supported = true, active = active("call-1", "Sam", listOf("me", "sam")), selfId = "me")
        val m = voiceScreenModel(dm, serverName = null, names = emptyMap()) { it.name }
        assertEquals("Sam", m.place)
        assertEquals(listOf("me" to Messages.YOU, "sam" to "Sam"), m.people)
        assertEquals("Sam · 2 of 2", m.subtitle)
        // A group DM's call: names from the call's people (or a nickname), its group's title as the place.
        val group = dm.copy(
            active = active("call-2", "Friday crew", listOf("me", "kol", "andrea")),
            groupCalls = mapOf("g1" to app.mjolnir.client.voice.GroupCall("g1", "call-2", listOf(me, kol, andrea))),
        )
        val g = voiceScreenModel(group, serverName = null, names = mapOf("andrea" to "Andy")) { it.name }
        assertEquals("Friday crew", g.place)
        assertEquals(listOf("me" to Messages.YOU, "kol" to "Kol", "andrea" to "Andy"), g.people)
        assertEquals("Friday crew · 3 of 10", g.subtitle)
        // Before the roster arrives: just you.
        val early = voiceScreenModel(dm.copy(active = active("call-1", "Sam", emptyList())), null, emptyMap()) { it.name }
        assertEquals(listOf("me" to Messages.YOU), early.people)
        // A server's room keeps its room list and server name.
        val lounge = VoiceRoom("lounge", "ht", "Lounge", "me", listOf(me, matt, big))
        val server = dm.copy(rooms = mapOf("ht" to listOf(lounge)), active = active("lounge", "Lounge", listOf("me", "matt", "big")))
        val s = voiceScreenModel(server, serverName = "Home Test", names = emptyMap()) { it.name }
        assertEquals("Home Test", s.place)
        assertEquals(listOf("me" to Messages.YOU, "matt" to "Matts mobile", "big" to "BigPc"), s.people)
        assertEquals("Home Test · 3 of 8", s.subtitle)
    }
}
