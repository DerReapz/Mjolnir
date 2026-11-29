package app.mjolnir.server

import app.mjolnir.protocol.*
import io.ktor.client.call.body
import io.ktor.client.request.*
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlin.test.*

private const val DAY = 86_400_000L

class SpaceRoutesTest {
    private suspend fun RelayTestScope.createSpaceResponse(d: RegisterResponse, name: String): HttpResponse =
        client.post("/v1/spaces") { bearerAuth(d.token); contentType(ContentType.Application.Json); setBody(CreateSpaceRequest(name)) }

    private suspend fun RelayTestScope.createSpace(d: RegisterResponse, name: String = "Friends"): Space {
        val r = createSpaceResponse(d, name)
        check(r.status == HttpStatusCode.Created) { "create failed ${r.status}" }
        return r.body()
    }

    private suspend fun RelayTestScope.spaces(d: RegisterResponse): List<Space> =
        client.get("/v1/spaces") { bearerAuth(d.token) }.body()

    private suspend fun RelayTestScope.inviteCode(admin: RegisterResponse, spaceId: String): String = newInvite(admin, spaceId).code

    /** [admin] invites [joiner], who joins. */
    private suspend fun RelayTestScope.join(admin: RegisterResponse, space: Space, joiner: RegisterResponse) = joinSpace(admin, space.id, joiner)

    private suspend fun RelayTestScope.sendIn(from: RegisterResponse, to: String, spaceId: String?, url: String = "https://a.com"): HttpResponse =
        client.post("/v1/send") {
            bearerAuth(from.token); contentType(ContentType.Application.Json)
            setBody(SendRequest(to, listOf(Tab(url)), spaceId = spaceId))
        }

    @Test fun createListAndNameValidation() = relayTest {
        val a = register("A")
        assertEquals(HttpStatusCode.BadRequest, createSpaceResponse(a, "   ").status)
        assertEquals(HttpStatusCode.BadRequest, createSpaceResponse(a, "x".repeat(41)).status)
        val s = createSpace(a, " Friends ")
        assertEquals("Friends", s.name); assertEquals(accountOf(a), s.adminId)
        assertEquals(listOf(accountOf(a)), s.members.map { it.deviceId })
        assertEquals(listOf(s), spaces(a))
    }

    @Test fun nonAdminCannotRemoveRenameDeleteTransfer() = relayTest {
        val a = register("A"); val b = register("B"); val c = register("C")
        val s = createSpace(a); join(a, s, b); join(a, s, c)
        // Inviting is no longer the admin's alone: @everyone has Create invites.
        assertEquals(HttpStatusCode.Created, client.post("/v1/spaces/${s.id}/invites") { bearerAuth(b.token) }.status)
        assertEquals(HttpStatusCode.Forbidden, client.delete("/v1/spaces/${s.id}/members/${accountOf(c)}") { bearerAuth(b.token) }.status)
        assertEquals(HttpStatusCode.Forbidden, client.patch("/v1/spaces/${s.id}") {
            bearerAuth(b.token); contentType(ContentType.Application.Json); setBody(RenameSpaceRequest("Mine"))
        }.status)
        assertEquals(HttpStatusCode.Forbidden, client.delete("/v1/spaces/${s.id}") { bearerAuth(b.token) }.status)
        assertEquals(HttpStatusCode.Forbidden, client.post("/v1/spaces/${s.id}/admin") {
            bearerAuth(b.token); contentType(ContentType.Application.Json); setBody(TransferAdminRequest(accountOf(b)))
        }.status)
        val after = spaces(a).single()
        assertEquals("Friends", after.name); assertEquals(accountOf(a), after.adminId); assertEquals(3, after.members.size)
    }

    @Test fun nonMemberGets404OnEverySpaceRoute() = relayTest {
        val a = register("A"); val out = register("Out")
        val s = createSpace(a)
        val json = ContentType.Application.Json
        assertEquals(HttpStatusCode.NotFound, client.post("/v1/spaces/${s.id}/invites") { bearerAuth(out.token) }.status)
        assertEquals(HttpStatusCode.NotFound, client.delete("/v1/spaces/${s.id}") { bearerAuth(out.token) }.status)
        assertEquals(HttpStatusCode.NotFound, client.delete("/v1/spaces/${s.id}/members/${accountOf(a)}") { bearerAuth(out.token) }.status)
        assertEquals(HttpStatusCode.NotFound, client.post("/v1/spaces/${s.id}/takeover") { bearerAuth(out.token) }.status)
        assertEquals(HttpStatusCode.NotFound, client.patch("/v1/spaces/${s.id}") {
            bearerAuth(out.token); contentType(json); setBody(RenameSpaceRequest("X"))
        }.status)
        assertEquals(HttpStatusCode.NotFound, client.post("/v1/spaces/${s.id}/admin") {
            bearerAuth(out.token); contentType(json); setBody(TransferAdminRequest(accountOf(out)))
        }.status)
        assertTrue(spaces(out).isEmpty())
    }

    @Test fun adminRenamesAndRemoves() = relayTest {
        val a = register("A"); val b = register("B")
        val s = createSpace(a); join(a, s, b)
        val renamed = client.patch("/v1/spaces/${s.id}") {
            bearerAuth(a.token); contentType(ContentType.Application.Json); setBody(RenameSpaceRequest("Crew"))
        }
        assertEquals(HttpStatusCode.OK, renamed.status); assertEquals("Crew", renamed.body<Space>().name)
        assertEquals(HttpStatusCode.BadRequest, client.patch("/v1/spaces/${s.id}") {
            bearerAuth(a.token); contentType(ContentType.Application.Json); setBody(RenameSpaceRequest(""))
        }.status)
        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/spaces/${s.id}/members/${accountOf(b)}") { bearerAuth(a.token) }.status)
        assertTrue(spaces(b).isEmpty())
        assertEquals(HttpStatusCode.NotFound, client.delete("/v1/spaces/${s.id}/members/${accountOf(b)}") { bearerAuth(a.token) }.status)
    }

    @Test fun memberCanLeaveItself() = relayTest {
        val a = register("A"); val b = register("B")
        val s = createSpace(a); join(a, s, b)
        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/spaces/${s.id}/members/${accountOf(b)}") { bearerAuth(b.token) }.status)
        assertEquals(listOf(accountOf(a)), spaces(a).single().members.map { it.deviceId })
    }

    @Test fun joinFlowAddsMemberAndNotifiesAll() = relayTest {
        val a = register("A", DeviceKind.PC); val b = register("B"); val c = register("C")
        val s = createSpace(a); join(a, s, b)
        val code = inviteCode(a, s.id)
        withEvents(a) { val ea = this; withEvents(b) { val eb = this; withEvents(c) { val ec = this
            val r = joinInvite(c, code)
            assertEquals(HttpStatusCode.OK, r.status)
            assertEquals(s.id, r.body<Space>().id)
            assertEquals(RelayEvent.SpaceChanged(s.id), ea.next())
            assertEquals(RelayEvent.SpaceChanged(s.id), eb.next())
            assertEquals(RelayEvent.SpaceChanged(s.id), ec.next())
        } } }
        assertEquals(setOf(accountOf(a), accountOf(b), accountOf(c)), spaces(c).single().members.map { it.deviceId }.toSet())
        // Joining a space does not pair the devices.
        assertFalse(store.areLinked(a.deviceId, c.deviceId))
    }

    @Test fun alreadyMember() = relayTest {
        val a = register("A"); val b = register("B")
        val s = createSpace(a); join(a, s, b)
        val r = joinInvite(b, inviteCode(a, s.id))
        assertEquals(HttpStatusCode.OK, r.status); assertEquals(s.id, r.body<Space>().id)
        // The admin with their own invite is a member too.
        assertEquals(HttpStatusCode.OK, joinInvite(a, inviteCode(a, s.id)).status)
        assertEquals(2, spaces(a).single().members.size)
    }

    @Test fun inviteForDeletedSpaceIsNotFound() = relayTest {
        val a = register("A"); val b = register("B")
        val s = createSpace(a)
        val code = inviteCode(a, s.id)
        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/spaces/${s.id}") { bearerAuth(a.token) }.status)
        assertEquals(HttpStatusCode.NotFound, joinInvite(b, code).status)
    }

    @Test fun invitesSurviveAdminHandOver() = relayTest {
        val a = register("A"); val b = register("B"); val d = register("D")
        val s = createSpace(a); join(a, s, b)
        val code = inviteCode(a, s.id)
        assertEquals(HttpStatusCode.OK, client.post("/v1/spaces/${s.id}/admin") {
            bearerAuth(a.token); contentType(ContentType.Application.Json); setBody(TransferAdminRequest(accountOf(b)))
        }.status)
        // A is still a member, so their invite still works.
        assertEquals(HttpStatusCode.OK, joinInvite(d, code).status)
        assertEquals(3, spaces(d).single().members.size)
    }

    @Test fun peersListsEachDeviceOnceUnderItsFirstSpaceByName() = relayTest {
        val me = register("Me"); val mine = secondDevice(me, "My PC"); val x = register("X"); val y = register("Y"); val z = register("Z")
        val s1 = createSpace(me, "One"); val s2 = createSpace(me, "Two")
        join(me, s1, x); join(me, s2, x); join(me, s2, y)
        createSpace(z, "Other") // I am not in it
        val peers = peers(me)
        assertEquals(
            setOf(
                Peer(mine.deviceId, "My PC", DeviceKind.PC, username = usernameOf(me), accountId = accountOf(me)),
                Peer(x.deviceId, "X", DeviceKind.PHONE, SpaceRef(s1.id, "One"), username = usernameOf(x), accountId = accountOf(x)),
                Peer(y.deviceId, "Y", DeviceKind.PHONE, SpaceRef(s2.id, "Two"), username = usernameOf(y), accountId = accountOf(y)),
            ),
            peers.toSet(),
        )
        assertEquals(3, peers.size)
        assertTrue(peers.none { it.deviceId == me.deviceId || it.deviceId == z.deviceId })
    }

    @Test fun peersUseTheFirstSpaceByNameNotByCreationOrJoin() = relayTest {
        val me = register("Me"); val d = register("D")
        val b = createSpace(d, "B")          // created first
        clock.now += 1_000
        val a = createSpace(me, "A")         // created second, but I joined it first
        clock.now += 1_000
        join(me, a, d)
        join(d, b, me)
        assertEquals(listOf("A"), peers(me).map { it.space!!.name })
        assertEquals(listOf("B", "A"), spaces(me).map { it.name }) // spaces stay in creation order
    }

    @Test fun unpairSpaceOnlyPeerIs404() = relayTest {
        val a = register("A"); val b = register("B")
        val s = createSpace(a); join(a, s, b)
        assertEquals(HttpStatusCode.NotFound, client.delete("/v1/peers/${b.deviceId}") { bearerAuth(a.token) }.status)
        assertEquals(2, spaces(a).single().members.size)
        assertEquals(1, peers(a).size)
    }

    @Test fun sendWithSharedSpaceAllowed() = relayTest {
        val a = register("A"); val b = register("B")
        val s = createSpace(a); join(a, s, b)
        assertEquals(HttpStatusCode.Accepted, sendIn(b, a.deviceId, s.id).status)
        assertEquals(HttpStatusCode.Accepted, sendIn(a, b.deviceId, s.id).status)
    }

    @Test fun sendWithoutSharedSpaceIs403() = relayTest {
        val a = register("A"); val b = register("B"); val c = register("C")
        val s = createSpace(a); join(a, s, b)
        val other = createSpace(c, "Other")
        // Same space members, but no spaceId: space membership alone does not authorise a bare send.
        assertEquals(HttpStatusCode.Forbidden, sendIn(a, b.deviceId, null).status)
        // Claimed space that the sender is not in, or the recipient is not in.
        assertEquals(HttpStatusCode.Forbidden, sendIn(a, b.deviceId, other.id).status)
        assertEquals(HttpStatusCode.Forbidden, sendIn(a, c.deviceId, s.id).status)
        assertEquals(HttpStatusCode.Forbidden, sendIn(c, b.deviceId, s.id).status)
        assertEquals(HttpStatusCode.Forbidden, sendIn(a, b.deviceId, "no-such-space").status)
        assertTrue(inbox(b).isEmpty()); assertTrue(inbox(c).isEmpty())
    }

    @Test fun spaceIdOnOwnDeviceSendMustStillBeSharedSpace() = relayTest {
        val a = register("A"); val a2 = secondDevice(a); val c = register("C")
        val other = createSpace(c, "Other")
        assertEquals(HttpStatusCode.Forbidden, sendIn(a, a2.deviceId, other.id).status)
        assertEquals(HttpStatusCode.Accepted, sendIn(a, a2.deviceId, null).status)
    }

    @Test fun cannotSendToSelfThroughSpace() = relayTest {
        val a = register("A")
        val s = createSpace(a)
        assertEquals(HttpStatusCode.Forbidden, sendIn(a, a.deviceId, s.id).status)
    }

    @Test fun sendAfterRemovalIs403() = relayTest {
        val a = register("A"); val b = register("B")
        val s = createSpace(a); join(a, s, b)
        assertEquals(HttpStatusCode.Accepted, sendIn(b, a.deviceId, s.id).status)
        client.delete("/v1/spaces/${s.id}/members/${accountOf(b)}") { bearerAuth(a.token) }
        assertEquals(HttpStatusCode.Forbidden, sendIn(b, a.deviceId, s.id).status)
        assertEquals(HttpStatusCode.Forbidden, sendIn(a, b.deviceId, s.id).status)
    }

    @Test fun sendAfterSpaceDeletedIs403() = relayTest {
        val a = register("A"); val b = register("B")
        val s = createSpace(a); join(a, s, b)
        client.delete("/v1/spaces/${s.id}") { bearerAuth(a.token) }
        assertEquals(HttpStatusCode.Forbidden, sendIn(b, a.deviceId, s.id).status)
    }

    @Test fun deliveryCarriesSpace() = relayTest {
        val a = register("A", DeviceKind.PC); val b = register("B")
        val s = createSpace(a); join(a, s, b)
        val a2 = secondDevice(a)
        withEvents(a) {
            val sent = sendIn(b, a.deviceId, s.id).body<SendResponse>()
            val ev = assertIs<RelayEvent.DeliveryArrived>(next())
            assertEquals(SpaceRef(s.id, "Friends"), ev.delivery.space); assertEquals(sent.deliveryId, ev.delivery.id)
        }
        assertEquals(SpaceRef(s.id, "Friends"), inbox(a).single().space)
        // A send from one's own device carries no label.
        send(a2, a.deviceId, listOf(Tab("https://b.com")))
        assertEquals(listOf(SpaceRef(s.id, "Friends"), null), inbox(a).map { it.space })
        // The label is the name at send time and survives leaving and renaming.
        client.patch("/v1/spaces/${s.id}") { bearerAuth(a.token); contentType(ContentType.Application.Json); setBody(RenameSpaceRequest("Crew")) }
        client.delete("/v1/spaces/${s.id}/members/${accountOf(b)}") { bearerAuth(a.token) }
        assertEquals(SpaceRef(s.id, "Friends"), inbox(a).first().space)
    }

    @Test fun fileDeliveryCarriesSpace() = relayTest {
        val a = register("A"); val b = register("B")
        val s = createSpace(a); join(a, s, b)
        val f = upload(b, "x.txt", "hi".toByteArray())
        val r = client.post("/v1/send") {
            bearerAuth(b.token); contentType(ContentType.Application.Json)
            setBody(SendRequest(a.deviceId, fileIds = listOf(f.id), spaceId = s.id))
        }
        assertEquals(HttpStatusCode.Accepted, r.status)
        assertEquals(SpaceRef(s.id, "Friends"), inbox(a).single().space)
        val f2 = upload(b, "y.txt", "hi".toByteArray())
        assertEquals(HttpStatusCode.Forbidden, client.post("/v1/send") {
            bearerAuth(b.token); contentType(ContentType.Application.Json)
            setBody(SendRequest(register("Out").deviceId, fileIds = listOf(f2.id), spaceId = s.id))
        }.status)
    }

    @Test fun adminLeaveRefused() = relayTest {
        val a = register("A"); val b = register("B")
        val s = createSpace(a); join(a, s, b)
        val r = client.delete("/v1/spaces/${s.id}/members/${accountOf(a)}") { bearerAuth(a.token) }
        assertEquals(HttpStatusCode.Conflict, r.status); assertEquals("admin_must_transfer", r.body<ErrorResponse>().error)
        assertEquals(2, spaces(a).single().members.size)
        // After handing over, the old admin can leave.
        val t = client.post("/v1/spaces/${s.id}/admin") {
            bearerAuth(a.token); contentType(ContentType.Application.Json); setBody(TransferAdminRequest(accountOf(b)))
        }
        assertEquals(accountOf(b), t.body<Space>().adminId)
        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/spaces/${s.id}/members/${accountOf(a)}") { bearerAuth(a.token) }.status)
        assertEquals(HttpStatusCode.Created, client.post("/v1/spaces/${s.id}/invites") { bearerAuth(b.token) }.status)
        assertEquals(HttpStatusCode.NotFound, client.post("/v1/spaces/${s.id}/invites") { bearerAuth(a.token) }.status)
    }

    @Test fun transferTargetMustBeMember() = relayTest {
        val a = register("A"); val out = register("Out")
        val s = createSpace(a)
        assertEquals(HttpStatusCode.NotFound, client.post("/v1/spaces/${s.id}/admin") {
            bearerAuth(a.token); contentType(ContentType.Application.Json); setBody(TransferAdminRequest(accountOf(out)))
        }.status)
        assertEquals(accountOf(a), spaces(a).single().adminId)
    }

    @Test fun takeoverOnlyAfter30Days() = relayTest {
        val a = register("A"); val b = register("B")
        val s = createSpace(a); join(a, s, b) // a is seen now
        val r = client.post("/v1/spaces/${s.id}/takeover") { bearerAuth(b.token) }
        assertEquals(HttpStatusCode.Conflict, r.status); assertEquals("admin_active", r.body<ErrorResponse>().error)
        clock.now += 30 * DAY // exactly 30 days is not "more than"
        assertEquals(HttpStatusCode.Conflict, client.post("/v1/spaces/${s.id}/takeover") { bearerAuth(b.token) }.status)
        clock.now += 61_000 // b's own touch refreshed b; a stays silent
        val ok = client.post("/v1/spaces/${s.id}/takeover") { bearerAuth(b.token) }
        assertEquals(HttpStatusCode.OK, ok.status); assertEquals(accountOf(b), ok.body<Space>().adminId)
        // The deposed admin is an ordinary member now.
        assertEquals(HttpStatusCode.Forbidden, client.patch("/v1/spaces/${s.id}") {
            bearerAuth(a.token); contentType(ContentType.Application.Json); setBody(RenameSpaceRequest("Mine"))
        }.status)
    }

    @Test fun adminCannotTakeOverItself() = relayTest {
        val a = register("A")
        val s = createSpace(a)
        clock.now += 40 * DAY
        assertEquals(HttpStatusCode.Conflict, client.post("/v1/spaces/${s.id}/takeover") { bearerAuth(a.token) }.status)
    }

    @Test fun spaceViewReportsAdminSilentNotLastSeen() = relayTest {
        val a = register("A"); val b = register("B")
        val s = createSpace(a); join(a, s, b)
        assertEquals(false, spaces(b).single().adminSilent)
        clock.now += 31 * DAY
        assertEquals(true, spaces(b).single().adminSilent) // b's own touch does not refresh a
        assertFalse(client.get("/v1/spaces") { bearerAuth(b.token) }.bodyAsText().contains("adminLastSeen"))
    }

    @Test fun adminOnWebSocketIsNotSilentAndCannotBeTakenOver() = relayTest(heartbeatMs = 50) {
        val a = register("A"); val b = register("B")
        val s = createSpace(a); join(a, s, b)
        withEvents(a) {
            clock.now += 31 * DAY
            // The heartbeat refreshes a's last_seen while the socket is open.
            withTimeout(5_000) { while (store.lastSeen(a.deviceId) < clock.now) delay(10) }
            assertEquals(false, spaces(b).single().adminSilent)
            val r = client.post("/v1/spaces/${s.id}/takeover") { bearerAuth(b.token) }
            assertEquals(HttpStatusCode.Conflict, r.status); assertEquals("admin_active", r.body<ErrorResponse>().error)
        }
        assertEquals(accountOf(a), spaces(b).single().adminId)
    }

    @Test fun liveConnectionBlocksTakeoverEvenWithStaleLastSeen() = relayTest {
        val a = register("A"); val b = register("B")
        val s = createSpace(a); join(a, s, b)
        withEvents(a) { // default heartbeat is far away; only the live connection protects a
            clock.now += 31 * DAY
            assertEquals(false, spaces(b).single().adminSilent)
            assertEquals(HttpStatusCode.Conflict, client.post("/v1/spaces/${s.id}/takeover") { bearerAuth(b.token) }.status)
        }
    }

    @Test fun memberLimit() = relayTest(limits = RelayLimits(maxMembersPerSpace = 2)) {
        val a = register("A"); val b = register("B"); val c = register("C")
        val s = createSpace(a); join(a, s, b)
        val code = inviteCode(a, s.id)
        val r = joinInvite(c, code)
        assertEquals(HttpStatusCode.Conflict, r.status); assertEquals("member_limit", r.body<ErrorResponse>().error)
        assertEquals(2, spaces(a).single().members.size)
        assertEquals(0, store.spaceInvite(code)!!.uses) // a refused join takes no use
    }

    @Test fun spaceLimit() = relayTest(limits = RelayLimits(maxSpacesPerAccount = 2)) {
        val a = register("A"); val b = register("B")
        createSpace(a, "1"); createSpace(a, "2")
        val r = createSpaceResponse(a, "3")
        assertEquals(HttpStatusCode.Conflict, r.status); assertEquals("space_limit", r.body<ErrorResponse>().error)
        // Joining counts too.
        val s1 = createSpace(b, "b1"); createSpace(b, "b2")
        val join = joinInvite(a, inviteCode(b, s1.id))
        assertEquals(HttpStatusCode.Conflict, join.status); assertEquals("space_limit", join.body<ErrorResponse>().error)
    }

    @Test fun deleteNotifiesMembers() = relayTest {
        val a = register("A"); val b = register("B")
        val s = createSpace(a); join(a, s, b)
        withEvents(b) {
            assertEquals(HttpStatusCode.NoContent, client.delete("/v1/spaces/${s.id}") { bearerAuth(a.token) }.status)
            assertEquals(RelayEvent.SpaceDeleted(SpaceRef(s.id, "Friends")), next())
        }
        assertTrue(spaces(a).isEmpty()); assertTrue(spaces(b).isEmpty())
    }

    @Test fun removeAndLeaveNotifyEveryone() = relayTest {
        val a = register("A"); val b = register("B"); val c = register("C")
        val s = createSpace(a); join(a, s, b); join(a, s, c)
        withEvents(b) { val eb = this; withEvents(c) { val ec = this
            client.delete("/v1/spaces/${s.id}/members/${accountOf(c)}") { bearerAuth(a.token) }
            assertEquals(RelayEvent.SpaceChanged(s.id), ec.next()) // the removed device itself
            assertEquals(RelayEvent.SpaceChanged(s.id), eb.next())
        } }
    }

    @Test fun spaceRoutesRequireAuth() = relayTest {
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/spaces").status)
    }

    @Test fun memberSelfLeaveNotifiesRemainingAndLeaver() = relayTest {
        val a = register("A"); val b = register("B"); val c = register("C")
        val s = createSpace(a); join(a, s, b); join(a, s, c)
        withEvents(a) { val ea = this; withEvents(c) { val ec = this
            assertEquals(HttpStatusCode.NoContent, client.delete("/v1/spaces/${s.id}/members/${accountOf(c)}") { bearerAuth(c.token) }.status)
            assertEquals(RelayEvent.SpaceChanged(s.id), ec.next())
            assertEquals(RelayEvent.SpaceChanged(s.id), ea.next())
        } }
    }

    @Test fun joinerSpaceLimitCountsJoinedSpaces() = relayTest(limits = RelayLimits(maxSpacesPerAccount = 2)) {
        val a = register("A"); val b = register("B"); val j = register("J")
        val s1 = createSpace(a, "1"); val s2 = createSpace(a, "2"); val s3 = createSpace(b, "3")
        assertEquals(HttpStatusCode.OK, joinInvite(j, inviteCode(a, s1.id)).status)
        assertEquals(HttpStatusCode.OK, joinInvite(j, inviteCode(a, s2.id)).status)
        val r = joinInvite(j, inviteCode(b, s3.id))
        assertEquals(HttpStatusCode.Conflict, r.status); assertEquals("space_limit", r.body<ErrorResponse>().error)
        assertEquals(2, spaces(j).size)
    }

    @Test fun spaceNamesRejectControlCharacters() = relayTest {
        val a = register("A")
        assertEquals(HttpStatusCode.BadRequest, createSpaceResponse(a, "Fri\nends").status)
        assertEquals(HttpStatusCode.BadRequest, createSpaceResponse(a, "Fri\u0007ends").status)
        val s = createSpace(a)
        val r = client.patch("/v1/spaces/${s.id}") {
            bearerAuth(a.token); contentType(ContentType.Application.Json); setBody(RenameSpaceRequest("a\tb"))
        }
        assertEquals(HttpStatusCode.BadRequest, r.status); assertEquals("invalid_name", r.body<ErrorResponse>().error)
    }

    @Test fun joinerGetsOpenChatEvents() = relayTest {
        val a = register("A"); val b = register("B")
        val s = createSpace(a)
        val general = store.openChatsIn(s.id).single()
        assertEquals("general", general.name)
        withEvents(a) { val ea = this; withEvents(b) { val eb = this
            join(a, s, b)
            val rev = store.chat(general.id)!!.rev
            assertEquals(RelayEvent.SpaceChanged(s.id), eb.next())
            assertEquals(RelayEvent.ChatChanged(general.id, rev), eb.next())
            assertEquals(RelayEvent.SpaceChanged(s.id), ea.next())
            assertEquals(RelayEvent.ChatChanged(general.id, rev), ea.next())
        } }
        val listed = client.get("/v1/spaces/${s.id}/chats") { bearerAuth(b.token) }.body<List<ChatSummary>>().single()
        assertEquals(general.id, listed.id); assertEquals(ChatKind.OPEN, listed.kind); assertTrue(listed.member)
    }

    @Test fun relayStartBackfillsGeneral() {
        val file = kotlin.io.path.createTempDirectory().resolve("pre.db").toString()
        val st = Store("jdbc:sqlite:$file")
        val a = st.createDevice("A", DeviceKind.PC, sha256Hex("tok-a"), 1000L)
        st.createAccount("acct-a", "alice", "Alice", "unused", 1000L)
        st.setDeviceAccount(a.id, "acct-a")
        // A space from before open channels: no chats, default channel not made yet.
        java.sql.DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            c.createStatement().use {
                it.executeUpdate("INSERT INTO spaces(id,name,admin_id,created_at) VALUES('old','Old','acct-a',5)")
                it.executeUpdate("INSERT INTO space_members(space_id,device_id,joined_at) VALUES('old','acct-a',5)")
            }
        }
        relayTest(store = st) {
            val listed = client.get("/v1/spaces/old/chats") { bearerAuth("tok-a") }.body<List<ChatSummary>>()
            assertEquals(listOf("general"), listed.map { it.name })
            assertEquals(ChatKind.OPEN, listed.single().kind)
        }
    }
}
