package app.mjolnir.server

import app.mjolnir.protocol.*
import io.ktor.client.call.body
import io.ktor.client.request.*
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.test.*

private const val DAY = 86_400_000L

/** Spaces, chats and sending act as the person (the account), whichever of its devices makes the request. */
class PeopleRoutesTest {
    private suspend fun RelayTestScope.createSpace(d: RegisterResponse, name: String = "Friends"): Space {
        val r = client.post("/v1/spaces") { bearerAuth(d.token); contentType(ContentType.Application.Json); setBody(CreateSpaceRequest(name)) }
        check(r.status == HttpStatusCode.Created) { "create failed ${r.status}" }
        return r.body()
    }

    private suspend fun RelayTestScope.spaces(d: RegisterResponse): List<Space> =
        client.get("/v1/spaces") { bearerAuth(d.token) }.body()

    private suspend fun RelayTestScope.inviteCode(admin: RegisterResponse, spaceId: String): String {
        val r = client.post("/v1/spaces/$spaceId/invites") { bearerAuth(admin.token) }
        check(r.status == HttpStatusCode.Created) { "invite failed ${r.status}" }
        return r.body<PairingCodeResponse>().code
    }

    private suspend fun RelayTestScope.claimInvite(d: RegisterResponse, code: String): HttpResponse =
        client.post("/v1/pairings/claim") {
            bearerAuth(d.token); contentType(ContentType.Application.Json); setBody(ClaimRequest(code, CodeKind.SPACE_INVITE))
        }

    private suspend fun RelayTestScope.accept(owner: RegisterResponse, pairingId: String) =
        client.post("/v1/pairings/$pairingId/accept") { bearerAuth(owner.token) }.status

    private suspend fun RelayTestScope.join(admin: RegisterResponse, space: Space, joiner: RegisterResponse) {
        val claim = claimInvite(joiner, inviteCode(admin, space.id))
        check(claim.status == HttpStatusCode.Accepted) { "claim failed ${claim.status}" }
        check(accept(admin, claim.body<ClaimResponse>().pairingId) == HttpStatusCode.NoContent)
    }

    private suspend fun RelayTestScope.chats(d: RegisterResponse, spaceId: String): List<ChatSummary> =
        client.get("/v1/spaces/$spaceId/chats") { bearerAuth(d.token) }.body()

    private suspend fun RelayTestScope.general(d: RegisterResponse, spaceId: String): ChatSummary =
        chats(d, spaceId).single { it.kind == ChatKind.OPEN }

    private suspend fun RelayTestScope.say(d: RegisterResponse, chatId: String, text: String): ChatMessage {
        val r = client.post("/v1/chats/$chatId/messages") { bearerAuth(d.token); contentType(ContentType.Application.Json); setBody(PostMessageRequest(text)) }
        check(r.status == HttpStatusCode.Created) { "post ${r.status}" }
        return r.body()
    }

    private suspend fun RelayTestScope.sync(d: RegisterResponse, chatId: String): ChatSync =
        client.get("/v1/chats/$chatId/sync?sinceRev=0") { bearerAuth(d.token) }.body()

    private suspend fun eventually(block: () -> Unit) {
        withTimeout(5_000) {
            while (true) {
                try { block(); return@withTimeout } catch (e: AssertionError) { delay(20) }
            }
        }
    }

    @Test fun twoDevicesOneAccountAreOneMember() = relayTest {
        val a = register("A"); val a2 = secondDevice(a, "A's PC"); val b = register("B")
        assertNotEquals(a.deviceId, accountOf(a))
        val s = createSpace(a); join(a, s, b)
        assertEquals(accountOf(a), s.adminId)
        assertEquals(listOf(s.id), spaces(a2).map { it.id })
        val members = spaces(b).single().members
        assertEquals(setOf(accountOf(a), accountOf(b)), members.map { it.deviceId }.toSet())
        assertEquals(2, members.size)
        val me = members.single { it.deviceId == accountOf(a) }
        assertEquals("A", me.name); assertEquals(usernameOf(a), me.username); assertEquals(accountOf(a), me.accountId)
    }

    @Test fun chatMessagesFromEitherDeviceShowThePerson() = relayTest {
        val a = register("A"); val a2 = secondDevice(a); val b = register("B")
        val s = createSpace(a); join(a, s, b)
        val chat = general(a, s.id)
        val first = say(a, chat.id, "one")
        say(a2, chat.id, "two")
        val authors = sync(b, chat.id).messages.filter { it.event == null }.map { it.author }
        assertEquals(2, authors.size)
        authors.forEach {
            assertEquals(accountOf(a), it.deviceId); assertEquals("A", it.name); assertEquals(usernameOf(a), it.username)
        }
        // The person wrote it, so either of their devices may edit it.
        val edited = client.patch("/v1/chats/${chat.id}/messages/${first.id}") {
            bearerAuth(a2.token); contentType(ContentType.Application.Json); setBody(EditMessageRequest("uno"))
        }
        assertEquals(HttpStatusCode.OK, edited.status)
    }

    @Test fun eventsFanOutToAllMyDevices() = relayTest {
        val a = register("A"); val a2 = secondDevice(a); val b = register("B")
        val s = createSpace(a); join(a, s, b)
        val chat = general(a, s.id)
        withEvents(a) { val e1 = this; withEvents(a2) { val e2 = this
            val m = say(b, chat.id, "hi")
            assertEquals(RelayEvent.ChatChanged(chat.id, m.rev), e1.next())
            assertEquals(RelayEvent.ChatChanged(chat.id, m.rev), e2.next())
        } }
    }

    @Test fun readOnOneDeviceIsReadForThePerson() = relayTest {
        val a = register("A"); val a2 = secondDevice(a); val b = register("B")
        val s = createSpace(a); join(a, s, b)
        val chat = general(a, s.id)
        val m = say(b, chat.id, "hi")
        assertEquals(HttpStatusCode.NoContent, client.post("/v1/chats/${chat.id}/read") {
            bearerAuth(a.token); contentType(ContentType.Application.Json); setBody(ReadRequest(m.rev))
        }.status)
        assertEquals(m.rev, general(a2, s.id).readRev)
        val receipt = sync(b, chat.id).receipts.single { it.deviceId == accountOf(a) }
        assertEquals(m.rev, receipt.readRev)
    }

    @Test fun peersListsMyDevicesAndPeoplesDevicesOnce() = relayTest {
        val a = register("A"); val a2 = secondDevice(a, "A's PC")
        val b = register("B"); val b2 = secondDevice(b, "B's PC")
        // Made in this order so the first space by name is not the first made.
        val beta = createSpace(a, "Beta"); join(a, beta, b)
        val alpha = createSpace(a, "Alpha"); join(a, alpha, b)
        val peers = peers(a)
        assertEquals(setOf(a2.deviceId, b.deviceId, b2.deviceId), peers.map { it.deviceId }.toSet())
        assertEquals(3, peers.size)
        val mine = peers.single { it.deviceId == a2.deviceId }
        assertNull(mine.space); assertEquals(accountOf(a), mine.accountId); assertEquals("A's PC", mine.name)
        for ((device, name) in listOf(b to "B", b2 to "B's PC")) {
            val p = peers.single { it.deviceId == device.deviceId }
            assertEquals(SpaceRef(alpha.id, "Alpha"), p.space)
            assertEquals(accountOf(b), p.accountId); assertEquals(usernameOf(b), p.username); assertEquals(name, p.name)
        }
    }

    @Test fun sendToOwnDeviceAllowedWithoutPairing() = relayTest {
        val a = register("A"); val a2 = secondDevice(a)
        send(a, a2.deviceId, listOf(Tab("https://a.com")))
        assertEquals(listOf("https://a.com"), inbox(a2).single().tabs.map { it.url })
        val f = upload(a2, "x.txt", byteArrayOf(1, 2, 3))
        assertEquals(HttpStatusCode.Accepted, sendFiles(a2, a.deviceId, listOf(f.id)).status)
    }

    @Test fun sendToStrangerRefused() = relayTest {
        val a = register("A"); val b = register("B")
        val r = client.post("/v1/send") { bearerAuth(a.token); contentType(ContentType.Application.Json); setBody(SendRequest(b.deviceId, listOf(Tab("https://a.com")))) }
        assertEquals(HttpStatusCode.Forbidden, r.status)
        assertEquals("not_paired", r.body<ErrorResponse>().error)
        val f = upload(a, "x.txt", byteArrayOf(1))
        assertEquals(HttpStatusCode.Forbidden, sendFiles(a, b.deviceId, listOf(f.id)).status)
        assertTrue(inbox(b).isEmpty())
    }

    @Test fun pairingCodeGone() = relayTest {
        val a = register("A")
        val r = client.post("/v1/pairings") { bearerAuth(a.token) }
        assertEquals(HttpStatusCode.Gone, r.status)
        assertEquals("pairing_removed", r.body<ErrorResponse>().error)
    }

    @Test fun spaceInviteJoinShowsPerson() = relayTest {
        val a = register("A")
        val bob = createAccount("bob", displayName = "Bobby", deviceName = "Bob's phone")
        val b = RegisterResponse(bob.deviceId, bob.token!!)
        val s = createSpace(a)
        val code = inviteCode(a, s.id)
        withEvents(a) {
            val claim = claimInvite(b, code)
            assertEquals(HttpStatusCode.Accepted, claim.status)
            val owner = claim.body<ClaimResponse>().owner
            assertEquals(accountOf(a), owner.deviceId); assertEquals(usernameOf(a), owner.username); assertEquals("A", owner.name)
            val from = assertIs<RelayEvent.PairRequested>(next()).from
            assertEquals(bob.account.id, from.deviceId); assertEquals(bob.account.id, from.accountId)
            assertEquals("Bobby", from.name); assertEquals("bob", from.username)
        }
    }

    @Test fun takeoverUsesAccountActivity() = relayTest {
        val a = register("A"); val a2 = secondDevice(a); val b = register("B")
        val s = createSpace(a); join(a, s, b)
        val start = clock.now
        clock.now += 31 * DAY
        // The admin's PC was seen yesterday: the person is not silent, though the phone is.
        store.setLastSeen(a2.deviceId, clock.now - DAY)
        assertFalse(spaces(b).single().adminSilent)
        assertEquals(HttpStatusCode.Conflict, client.post("/v1/spaces/${s.id}/takeover") { bearerAuth(b.token) }.status)
        store.setLastSeen(a2.deviceId, start)
        assertTrue(spaces(b).single().adminSilent)
        val r = client.post("/v1/spaces/${s.id}/takeover") { bearerAuth(b.token) }
        assertEquals(HttpStatusCode.OK, r.status)
        assertEquals(accountOf(b), r.body<Space>().adminId)
    }

    @Test fun memberLimitCountsPeople() = relayTest(limits = RelayLimits(maxMembersPerSpace = 2)) {
        val a = register("A"); val a2 = secondDevice(a); val b = register("B"); val c = register("C")
        val s = createSpace(a)
        join(a, s, b) // two people, three devices
        assertEquals(2, spaces(a2).single().members.size)
        val r = claimInvite(c, inviteCode(a, s.id))
        assertEquals(HttpStatusCode.Conflict, r.status)
        assertEquals("member_limit", r.body<ErrorResponse>().error)
    }

    @Test fun generalChannelOnEveryDeviceOfAPerson() = relayTest {
        val a = register("A"); val b = register("B")
        val s = createSpace(a); join(a, s, b)
        val b2 = secondDevice(b) // signed in after joining: the membership is the person's
        val chat = general(b2, s.id)
        assertTrue(chat.member)
        say(b2, chat.id, "from the PC")
        assertEquals(setOf(accountOf(a), accountOf(b)), sync(b2, chat.id).members.map { it.deviceId }.toSet())
    }

    @Test fun muteOnOneDeviceMutesForThePerson() { val push = RecordingPush(); relayTest(push = push) {
        val a = register("A"); val b = register("B"); val b2 = secondDevice(b)
        setPushToken(b, "tb1"); setPushToken(b2, "tb2")
        val s = createSpace(a); join(a, s, b)
        val chat = general(a, s.id)
        val muted = client.put("/v1/chats/${chat.id}/mute") { bearerAuth(b.token); contentType(ContentType.Application.Json); setBody(MuteRequest(true)) }
        assertEquals(HttpStatusCode.OK, muted.status)
        assertTrue(general(b2, s.id).muted)
        say(a, chat.id, "quiet")
        delay(200)
        assertTrue(push.pinged.isEmpty(), "muted: ${push.pinged}")
        client.put("/v1/chats/${chat.id}/mute") { bearerAuth(b2.token); contentType(ContentType.Application.Json); setBody(MuteRequest(false)) }
        say(a, chat.id, "loud")
        eventually { assertEquals(setOf("tb1", "tb2"), push.pinged.toSet()) }
        // The author's own other device is not rung.
        push.pinged.clear()
        setPushToken(a, "ta1")
        say(b, chat.id, "mine")
        eventually { assertEquals(listOf("ta1"), push.pinged.toList()) }
        delay(200)
        assertEquals(listOf("ta1"), push.pinged.toList())
    } }

    @Test fun spaceInviteReachesAllMyDevices() = relayTest {
        val a = register("A"); val a2 = secondDevice(a); val b = register("B"); val b2 = secondDevice(b)
        val s = createSpace(a)
        val code = inviteCode(a, s.id)
        val pairingId = withEvents(a) { val e1 = this; withEvents(a2) { val e2 = this
            val claim = claimInvite(b, code).body<ClaimResponse>()
            assertIs<RelayEvent.PairRequested>(e1.next())
            assertIs<RelayEvent.PairRequested>(e2.next())
            claim.pairingId
        } }
        // Either device of the admin may approve.
        assertEquals(HttpStatusCode.NoContent, accept(a2, pairingId))
        val chat = client.post("/v1/spaces/${s.id}/chats") { bearerAuth(a.token); contentType(ContentType.Application.Json); setBody(CreateChatRequest("Trip")) }.body<ChatSummary>()
        withEvents(b) { val e1 = this; withEvents(b2) { val e2 = this
            val r = client.post("/v1/chats/${chat.id}/invites") { bearerAuth(a2.token); contentType(ContentType.Application.Json); setBody(InviteRequest(accountOf(b))) }
            assertEquals(HttpStatusCode.Created, r.status)
            assertEquals(RelayEvent.ChatInvitesChanged, e1.next())
            assertEquals(RelayEvent.ChatInvitesChanged, e2.next())
        } }
    }
}
