package app.mjolnir.server

import app.mjolnir.protocol.ChatEvent
import app.mjolnir.protocol.CodeKind
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.InviteState
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.MjolnirJson
import app.mjolnir.protocol.RegisterResponse
import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.SessionResponse
import io.ktor.client.call.body
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class MoveOverTest {
    /** A device from before accounts (no account yet) and its token. */
    private fun RelayTestScope.legacy(name: String = "Old PC", kind: DeviceKind = DeviceKind.PC): Pair<DeviceRow, String> {
        val token = newToken()
        return store.createDevice(name, kind, sha256Hex(token), clock.now) to token
    }

    /** Signs [token]'s legacy device in to [username]; checks it kept its id and joined the account. */
    private suspend fun RelayTestScope.moveOver(username: String, device: DeviceRow, token: String): SessionResponse {
        val r = signInResponse(username, bearer = token)
        assertEquals(HttpStatusCode.OK, r.status)
        val s = r.body<SessionResponse>()
        assertEquals(device.id, s.deviceId)
        return s
    }

    private fun RelayTestScope.messages(chatId: String) = store.sync(chatId, 0, 10_000).first

    private fun RelayTestScope.general(spaceId: String) = store.openChatsIn(spaceId).single { it.name == DEFAULT_CHANNEL }

    /** Everything a person's data is made of, to compare before and after. */
    private fun RelayTestScope.snapshot(personId: String, spaceId: String): List<Any?> {
        val chats = store.chatsOf(spaceId, personId, isAdmin = true)
        return listOf(
            // People by id: once the device has an account, the same id shows with its username and display name.
            store.spacesOf(personId), store.space(spaceId), store.members(spaceId).map { it.id },
            chats, chats.map { c -> store.chatMembers(c.id).map { it.id } }, chats.map { messages(it.id) },
            chats.map { store.readRev(it.id, personId) }, store.voiceRoomsIn(spaceId),
            listOf("space_members", "chat_members", "chat_messages", "chats").map { store.rowCount(it) },
        )
    }

    @Test fun adoptKeepsEverything() = relayTest {
        val (old, token) = legacy()
        val space = store.createSpace(old.id, "Home", clock.now)
        val chat = store.createChat(space.id, old.id, "plans", clock.now)!!
        store.postMessage(chat.id, old.id, "hi", clock.now)
        store.postMessage(general(space.id).id, old.id, "hello", clock.now)
        store.markRead(chat.id, old.id, 1, clock.now)
        val before = snapshot(old.id, space.id)

        val r = createAccountResponse("alice", deviceName = "PC", kind = DeviceKind.PC, bearer = token)
        assertEquals(HttpStatusCode.Created, r.status)
        assertEquals(old.id, r.body<SessionResponse>().account.id)

        assertEquals(before, snapshot(old.id, space.id))
        assertEquals(old.id, store.space(space.id)!!.adminId)
        assertEquals(old.id, store.chat(chat.id)!!.ownerId)
        assertEquals(old.id, store.device(old.id)!!.accountId)
    }

    @Test fun mergeKeepsRolesAndMaxReadAndNoDuplicates() = relayTest {
        val alice = createAccount("alice")
        val a = alice.account.id
        assertNotEquals(alice.deviceId, a)
        val (old, token) = legacy()
        // The old device is admin of the space and owner of a private chat; the account is a member of both.
        val space = store.createSpace(old.id, "Home", clock.now)
        clock.now += 1000
        store.addMember(space.id, a, clock.now)
        val chat = store.createChat(space.id, old.id, "plans", clock.now)!!
        store.addChatMember(chat.id, a, clock.now)
        val gen = general(space.id)
        val fromOld = store.postMessage(gen.id, old.id, "from old", clock.now)!!
        store.postMessage(gen.id, a, "from new", clock.now)
        store.postMessage(chat.id, old.id, "plan 1", clock.now)
        val planRev = store.postMessage(chat.id, a, "plan 2", clock.now)!!.rev
        // The old device read further in general, the account further in the private chat.
        val genTop = store.chat(gen.id)!!.rev
        store.markRead(gen.id, old.id, genTop, clock.now)
        store.markRead(gen.id, a, 1, clock.now)
        store.markRead(chat.id, old.id, 1, clock.now)
        store.markRead(chat.id, a, planRev, clock.now)

        moveOver("alice", old, token)

        assertEquals(listOf(a), store.members(space.id).map { it.id })
        assertEquals(a, store.space(space.id)!!.adminId)
        assertEquals(a, store.chat(chat.id)!!.ownerId)
        assertEquals(listOf(a), store.chatMembers(chat.id).map { it.id })
        assertEquals(listOf(a), store.chatMembers(gen.id).map { it.id })
        assertEquals(genTop, store.readRev(gen.id, a))
        assertEquals(planRev, store.readRev(chat.id, a))
        assertEquals(listOf(space.id), store.spacesOf(a).map { it.id })
        assertTrue(store.spacesOf(old.id).isEmpty())
        // Messages written on the old device show as the person; nothing is left under the device id.
        val genMessages = messages(gen.id)
        assertEquals(a, genMessages.single { it.id == fromOld.id }.authorId)
        assertTrue((genMessages + messages(chat.id)).none { it.authorId == old.id })
        assertTrue(store.voiceRoomsIn(space.id).all { it.creatorId == a })
    }

    @Test fun mergeEmitsSpaceAndChatChanged() = relayTest {
        val alice = createAccount("alice")
        val bob = register("Bob")
        val b = accountOf(bob)
        val (old, token) = legacy()
        val space = store.createSpace(b, "Home", clock.now)
        store.addMember(space.id, old.id, clock.now)
        val gen = general(space.id)
        withEvents(bob) {
            moveOver("alice", old, token)
            val seen = buildList { repeat(2) { add(next()) } }
            assertTrue(RelayEvent.SpaceChanged(space.id) in seen, "$seen")
            assertTrue(seen.any { it is RelayEvent.ChatChanged && it.chatId == gen.id && it.rev == store.chat(gen.id)!!.rev }, "$seen")
        }
        assertEquals(setOf(b, alice.account.id), store.members(space.id).map { it.id }.toSet())
    }

    @Test fun mergeRewritesMentionsAndEvents() = relayTest {
        val alice = createAccount("alice")
        val a = alice.account.id
        val bob = register("Bob")
        val b = accountOf(bob)
        val (old, token) = legacy()
        val space = store.createSpace(b, "Home", clock.now)
        store.addMember(space.id, old.id, clock.now) // records member_joined(old) in general
        val gen = general(space.id)
        val chat = store.createChat(space.id, b, "plans", clock.now)!!
        store.addChatMember(chat.id, old.id, clock.now)
        store.transferChatOwner(chat.id, b, old.id, clock.now) // owner_changed(old)
        val m1 = store.postMessage(gen.id, b, "hey old", clock.now, mentions = listOf(old.id))!!
        store.addMember(space.id, a, clock.now)
        val m2 = store.postMessage(gen.id, b, "hey both", clock.now, mentions = listOf(a, old.id))!!
        val revBefore = store.chat(gen.id)!!.rev

        moveOver("alice", old, token)

        val all = messages(gen.id) + messages(chat.id)
        assertTrue(all.none { it.event?.toString()?.contains(old.id) == true }, "$all")
        assertTrue(all.none { old.id in it.mentions })
        assertTrue(all.none { it.authorId == old.id })
        assertTrue(all.any { it.event == ChatEvent.MemberJoined(a) && it.authorId == a })
        assertTrue(all.any { it.event == ChatEvent.OwnerChanged(a) })
        val after = messages(gen.id)
        assertEquals(listOf(a), after.single { it.id == m1.id }.mentions)
        assertEquals(listOf(a), after.single { it.id == m2.id }.mentions)
        // The rewritten entries come again on a sync from where clients were.
        val newRev = store.chat(gen.id)!!.rev
        assertTrue(newRev > revBefore)
        assertTrue(store.sync(gen.id, revBefore).first.map { it.id }.containsAll(listOf(m1.id, m2.id)))
        assertEquals(a, store.chat(chat.id)!!.ownerId)
    }

    @Test fun firstDeviceSignInIsNoOp() = relayTest {
        val (old, token) = legacy()
        val space = store.createSpace(old.id, "Home", clock.now)
        val chat = store.createChat(space.id, old.id, "plans", clock.now)!!
        store.postMessage(chat.id, old.id, "hi", clock.now)
        assertEquals(HttpStatusCode.Created, createAccountResponse("alice", bearer = token).status)
        val before = snapshot(old.id, space.id)

        // Signing in again with the first device's own token merges nothing into itself.
        assertEquals(HttpStatusCode.OK, signInResponse("alice", bearer = token).status)
        assertEquals(before, snapshot(old.id, space.id))
        // Nor does a direct merge of the device into the account it lent its id to.
        val result = store.mergeLegacyDevice(old.id, old.id)
        assertEquals(MergeResult(), result)
        assertEquals(before, snapshot(old.id, space.id))
        assertEquals(old.id, store.device(old.id)!!.accountId)
    }

    @Test fun sameAccountLinkDropped() = relayTest {
        val alice = createAccount("alice")
        val (old, token) = legacy()
        store.link(old.id, alice.deviceId)
        moveOver("alice", old, token)
        assertFalse(store.areLinked(old.id, alice.deviceId))
        assertTrue(store.takeNotices(old.id).isEmpty())
        assertTrue(store.takeNotices(alice.deviceId).isEmpty())
    }

    private fun notices(store: Store, deviceId: String) =
        store.takeNotices(deviceId).map { MjolnirJson.decodeFromString(RelayEvent.serializer(), it) }

    @Test fun crossPersonLinkDroppedWithNoticeBothSides() = relayTest {
        createAccount("alice", displayName = "Alice")
        val bob = register("Bob")
        val (old, token) = legacy()
        store.link(old.id, bob.deviceId)
        moveOver("alice", old, token)
        assertFalse(store.areLinked(old.id, bob.deviceId))
        assertEquals(listOf(RelayEvent.LinkRemoved("Bob")), notices(store, old.id))
        assertEquals(listOf(RelayEvent.LinkRemoved("Alice")), notices(store, bob.deviceId))
    }

    @Test fun linkWaitsForTheOtherSideToMoveOver() = relayTest {
        createAccount("alice", displayName = "Alice")
        createAccount("carol", displayName = "Carol")
        val (old, token) = legacy()
        val (other, otherToken) = legacy("Other PC")
        store.link(old.id, other.id)
        moveOver("alice", old, token)
        assertTrue(store.areLinked(old.id, other.id))
        assertTrue(store.takeNotices(old.id).isEmpty())
        moveOver("carol", other, otherToken)
        assertFalse(store.areLinked(old.id, other.id))
        assertEquals(listOf(RelayEvent.LinkRemoved("Alice")), notices(store, other.id))
        assertEquals(listOf(RelayEvent.LinkRemoved("Carol")), notices(store, old.id))
    }

    @Test fun adoptDropsLinksToOtherAccounts() = relayTest {
        val bob = register("Bob")
        val (old, token) = legacy()
        store.link(old.id, bob.deviceId)
        assertEquals(HttpStatusCode.Created, createAccountResponse("alice", displayName = "Alice", bearer = token).status)
        assertFalse(store.areLinked(old.id, bob.deviceId))
        assertEquals(listOf(RelayEvent.LinkRemoved("Bob")), notices(store, old.id))
        assertEquals(listOf(RelayEvent.LinkRemoved("Alice")), notices(store, bob.deviceId))
    }

    @Test fun guestLinkKept() = relayTest {
        createAccount("alice")
        val (old, token) = legacy()
        val guest = store.createDevice("Guest", DeviceKind.GUEST, sha256Hex(newToken()), clock.now)
        store.link(old.id, guest.id)
        moveOver("alice", old, token)
        assertTrue(store.areLinked(old.id, guest.id))
        assertTrue(store.takeNotices(old.id).isEmpty())
        assertTrue(store.takeNotices(guest.id).isEmpty())
    }

    @Test fun noticeDeliveredOnceOnConnect() = relayTest {
        createAccount("alice", displayName = "Alice")
        val bob = register("Bob")
        val (old, token) = legacy()
        store.link(old.id, bob.deviceId)
        moveOver("alice", old, token)
        val oldDevice = RegisterResponse(old.id, token)
        withEvents(oldDevice) { assertEquals(RelayEvent.LinkRemoved("Bob"), next()) }
        withEvents(bob) { assertEquals(RelayEvent.LinkRemoved("Alice"), next()) }
        withEvents(oldDevice) { assertEquals(null, nextOrNull(300)) }
        withEvents(bob) { assertEquals(null, nextOrNull(300)) }
        assertEquals(0, store.rowCount("notices"))
    }

    @Test fun mergeKeepsMutedIfEither() = relayTest {
        val alice = createAccount("alice")
        val a = alice.account.id
        val (old, token) = legacy()
        val space = store.createSpace(old.id, "Home", clock.now)
        store.addMember(space.id, a, clock.now)
        val gen = general(space.id)
        val chat = store.createChat(space.id, old.id, "plans", clock.now)!!
        store.addChatMember(chat.id, a, clock.now)
        val quiet = store.createChat(space.id, old.id, "quiet", clock.now)!!
        store.addChatMember(quiet.id, a, clock.now)
        store.setMuted(gen.id, old.id, true) // only the old device
        store.setMuted(chat.id, a, true) // only the account
        moveOver("alice", old, token)
        assertTrue(store.isMuted(gen.id, a))
        assertTrue(store.isMuted(chat.id, a))
        assertFalse(store.isMuted(quiet.id, a))
    }

    @Test fun mergeMovesVoiceRoomCreator() = relayTest {
        val alice = createAccount("alice")
        val a = alice.account.id
        val (old, token) = legacy()
        val space = store.createSpace(old.id, "Home", clock.now) // its Lounge is the old device's
        store.createVoiceRoom(space.id, old.id, "Gaming", clock.now)
        moveOver("alice", old, token)
        val rooms = store.voiceRoomsIn(space.id)
        assertEquals(2, rooms.size)
        assertTrue(rooms.all { it.creatorId == a }, "$rooms")
    }

    @Test fun mergeAddsNoJoinEvents() = relayTest {
        val alice = createAccount("alice")
        val a = alice.account.id
        val (old, token) = legacy()
        val space = store.createSpace(old.id, "Home", clock.now)
        store.addMember(space.id, a, clock.now)
        val chat = store.createChat(space.id, old.id, "plans", clock.now)!!
        store.addChatMember(chat.id, a, clock.now)
        val gen = general(space.id)
        val counts = listOf(gen.id, chat.id).map { messages(it).size }
        val total = store.rowCount("chat_messages")
        moveOver("alice", old, token)
        assertEquals(counts, listOf(gen.id, chat.id).map { messages(it).size })
        assertEquals(total, store.rowCount("chat_messages"))
        assertEquals(1, messages(chat.id).count { it.event == ChatEvent.MemberJoined(a) }) // the one from before
    }

    @Test fun mergeIntoFullSpaceDoesNotExceedLimit() = relayTest(limits = RelayLimits(maxMembersPerSpace = 2)) {
        val alice = createAccount("alice")
        val a = alice.account.id
        val bob = register("Bob")
        val b = accountOf(bob)
        val (old, token) = legacy()
        // Full with the account and the old device; and full with the old device and Bob (the account not in it).
        val both = store.createSpace(old.id, "Both", clock.now)
        store.addMember(both.id, a, clock.now)
        val withBob = store.createSpace(b, "Bob's", clock.now)
        store.addMember(withBob.id, old.id, clock.now)
        moveOver("alice", old, token)
        assertEquals(listOf(a), store.members(both.id).map { it.id })
        assertEquals(setOf(b, a), store.members(withBob.id).map { it.id }.toSet())
        assertEquals(2, store.members(withBob.id).size)
    }

    @Test fun mergeOverSpacesPerAccountLimitKeepsAll() = relayTest(limits = RelayLimits(maxSpacesPerAccount = 2)) {
        val alice = createAccount("alice")
        val a = alice.account.id
        val bob = register("Bob")
        val b = accountOf(bob)
        val (old, token) = legacy()
        store.createSpace(a, "One", clock.now)
        store.createSpace(a, "Two", clock.now)
        store.createSpace(old.id, "Three", clock.now)
        moveOver("alice", old, token)
        assertEquals(setOf("One", "Two", "Three"), store.spacesOf(a).map { it.name }.toSet())
        // Over the limit: no new space until under it again.
        val fourth = store.createSpace(b, "Four", clock.now)
        val code = store.createPairing(b, "ABCDEF", clock.now, CodeKind.SPACE_INVITE, fourth.id)
        store.claimPairing(code.code, a, clock.now)!!
        assertEquals(
            Store.Resolved.SPACE_LIMIT,
            store.resolvePairing(code.id, b, accept = true, clock.now, maxSpaces = deps.limits.maxSpacesPerAccount),
        )
        assertEquals(3, store.spacesOf(a).size)
    }

    @Test fun mergeCollapsesInvitesAndReceiptMarks() = relayTest {
        val alice = createAccount("alice")
        val a = alice.account.id
        val bob = register("Bob")
        val b = accountOf(bob)
        val (old, token) = legacy()
        val space = store.createSpace(b, "Home", clock.now)
        store.addMember(space.id, old.id, clock.now)
        store.addMember(space.id, a, clock.now)
        val chat = store.createChat(space.id, b, "plans", clock.now)!!
        // Bob invited both the old device and the account: one invite remains, for the account, the live one.
        val toOld = store.createInvite(chat.id, old.id, b, clock.now)!!
        val toA = store.createInvite(chat.id, a, b, clock.now)!!
        assertEquals(InviteState.APPROVED, toOld.state)
        assertTrue(store.setInviteState(toA.id, InviteState.APPROVED, InviteState.DECLINED, clock.now))
        // A chat both read to the same rev: one mark per rev, the earliest.
        val gen = general(space.id)
        store.postMessage(gen.id, b, "hi", clock.now)
        val rev = store.chat(gen.id)!!.rev
        store.markRead(gen.id, old.id, rev, clock.now)
        clock.now += 5000
        store.markRead(gen.id, a, rev, clock.now)
        val firstRead = clock.now - 5000

        moveOver("alice", old, token)

        val invites = store.inviteParties(chat.id)
        assertFalse(old.id in invites)
        // The live APPROVED invite beats the DECLINED one.
        assertEquals(null, store.chatInvite(toA.id))
        assertEquals(InviteState.APPROVED, store.chatInvite(toOld.id)!!.state)
        assertEquals(a, store.chatInvite(toOld.id)!!.inviteeId)
        assertEquals(listOf(toOld.id), store.invitesFor(a, clock.now).map { it.id })
        assertEquals(firstRead, store.messageReceipts(gen.id, rev).single { it.deviceId == a }.readAtEpochMs)
        assertTrue(store.messageReceipts(gen.id, rev).none { it.deviceId == old.id })
    }

    @Test fun mergeKeepsTheFinishedInviteOverAnExpiredOne() = relayTest {
        val alice = createAccount("alice")
        val a = alice.account.id
        val b = accountOf(register("Bob"))
        val (old, token) = legacy()
        val space = store.createSpace(b, "Home", clock.now)
        store.addMember(space.id, old.id, clock.now)
        store.addMember(space.id, a, clock.now)
        val chat = store.createChat(space.id, b, "plans", clock.now)!!
        val toOld = store.createInvite(chat.id, old.id, b, clock.now)!! // APPROVED, then expires
        clock.now += Limits.CHAT_INVITE_TTL_MS + 1
        val toA = store.createInvite(chat.id, a, b, clock.now)!!
        assertTrue(store.setInviteState(toA.id, InviteState.APPROVED, InviteState.DECLINED, clock.now))

        moveOver("alice", old, token)

        // Neither is live, so the more advanced state (DECLINED) is kept.
        assertEquals(null, store.chatInvite(toOld.id))
        assertEquals(InviteState.DECLINED, store.chatInvite(toA.id)!!.state)
    }

    private val dbFile = kotlin.io.path.createTempFile("moveover", ".db").toFile().also { it.deleteOnExit() }

    @Test fun mergeCollapsesInvitesOfAThirdPerson() = relayTest(store = Store("jdbc:sqlite:${dbFile.absolutePath}")) {
        val alice = createAccount("alice")
        val a = alice.account.id
        val b = accountOf(register("Bob"))
        val c = accountOf(register("Carol"))
        val (old, token) = legacy()
        val space = store.createSpace(b, "Home", clock.now)
        listOf(old.id, a, c).forEach { store.addMember(space.id, it, clock.now) }
        val chat = store.createChat(space.id, b, "plans", clock.now)!!
        store.addChatMember(chat.id, old.id, clock.now)
        store.addChatMember(chat.id, a, clock.now)
        // The old device invited Carol (pending, live). createInvite keeps one invite per invitee and chat, so the
        // account's own (finished, newer) invite of her is written directly, as two people's invites would have been.
        val byOld = store.createInvite(chat.id, c, old.id, clock.now)!!
        java.sql.DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
            conn.prepareStatement("INSERT INTO chat_invites(id,chat_id,invitee_id,inviter_id,state,created_at) VALUES(?,?,?,?,?,?)").use {
                it.setString(1, "by-account"); it.setString(2, chat.id); it.setString(3, c); it.setString(4, a)
                it.setString(5, InviteState.DENIED.name); it.setLong(6, clock.now + 1000)
                it.executeUpdate()
            }
        }

        moveOver("alice", old, token)

        // One invite of Carol remains: the live one (now the account's), over the newer, more advanced DENIED one.
        assertEquals(null, store.chatInvite("by-account"))
        val kept = store.chatInvite(byOld.id)!!
        assertEquals(InviteState.PENDING_APPROVAL, kept.state)
        assertEquals(a, kept.inviterId)
        assertEquals(listOf(byOld.id), store.invitesFor(b, clock.now).map { it.id })
    }

    @Test fun wrongPinWithLegacyBearerMergesNothing() = relayTest {
        val alice = createAccount("alice")
        val a = alice.account.id
        val (old, token) = legacy()
        val space = store.createSpace(old.id, "Home", clock.now)
        store.addMember(space.id, a, clock.now)
        store.postMessage(general(space.id).id, old.id, "hi", clock.now)
        val before = snapshot(old.id, space.id)

        val r = signInResponse("alice", pin = "246801", bearer = token)
        assertEquals(HttpStatusCode.Unauthorized, r.status)

        assertEquals(null, store.device(old.id)!!.accountId)
        assertEquals(before, snapshot(old.id, space.id))
        assertEquals(old.id, store.space(space.id)!!.adminId)
        assertEquals(setOf(old.id, a), store.members(space.id).map { it.id }.toSet())
    }

    @Test fun adoptEmitsSpaceChangedToCoMembers() = relayTest {
        val bob = register("Bob")
        val b = accountOf(bob)
        val (old, token) = legacy()
        val space = store.createSpace(b, "Home", clock.now)
        store.addMember(space.id, old.id, clock.now)
        withEvents(bob) {
            assertEquals(HttpStatusCode.Created, createAccountResponse("alice", deviceName = "PC", kind = DeviceKind.PC, bearer = token).status)
            assertEquals(RelayEvent.SpaceChanged(space.id), next())
        }
    }

    @Test fun doubleTappedLegacyCreateNever500s() {
        // Both requests hash at the same time, so both passed every check before either wrote.
        val barrier = CyclicBarrier(2)
        val pins = object : PinHasher(ByteArray(32) { it.toByte() }) {
            override fun derive(pin: String, salt: ByteArray): ByteArray {
                if (pin == "246802") barrier.await(10, TimeUnit.SECONDS)
                return super.derive(pin, salt)
            }
        }
        relayTest(pins = pins) {
            val (old, token) = legacy()
            val statuses = coroutineScope {
                listOf("alice", "alicia").map { name ->
                    async { createAccountResponse(name, pin = "246802", deviceName = "PC", kind = DeviceKind.PC, bearer = token).status }
                }.awaitAll()
            }
            assertEquals(setOf(HttpStatusCode.Created, HttpStatusCode.Conflict), statuses.toSet(), "$statuses")
            assertEquals(1, store.rowCount("accounts"))
            assertEquals(old.id, store.device(old.id)!!.accountId)
        }
    }
}
