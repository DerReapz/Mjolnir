package app.mjolnir.server

import app.mjolnir.protocol.*
import io.ktor.client.call.body
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.*
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.test.*

private const val NEW_PIN = "246813"
private const val DAY_MS = 24L * 60 * 60_000
private const val HOUR_MS = 60L * 60_000

/** An admin resets a member's PIN: the member is signed out everywhere and must choose a new PIN; the space shows a notice for 7 days. */
class PinResetTest {
    private fun RelayTestScope.spaceOf(admin: RegisterResponse, vararg members: RegisterResponse, name: String = "Friends"): String {
        val s = store.createSpace(accountOf(admin), name, clock.now)
        members.forEach { store.addMember(s.id, accountOf(it), clock.now) }
        return s.id
    }

    private suspend fun RelayTestScope.reset(by: RegisterResponse, spaceId: String, personId: String, pin: String = NEW_PIN): HttpResponse =
        client.post("/v1/spaces/$spaceId/members/$personId/reset-pin") {
            bearerAuth(by.token); contentType(ContentType.Application.Json); setBody(ResetPinRequest(pin))
        }

    private suspend fun HttpResponse.error(): String = body<ErrorResponse>().error

    private suspend fun RelayTestScope.space(viewer: String, spaceId: String): Space =
        client.get("/v1/spaces") { bearerAuth(viewer) }.body<List<Space>>().single { it.id == spaceId }

    private suspend fun RelayTestScope.events(d: RegisterResponse): DefaultClientWebSocketSession {
        val ws = client.webSocketSession("/v1/ws") { bearerAuth(d.token) }
        withTimeout(5_000) { while (!deps.hub.isConnected(d.deviceId)) delay(10) }
        return ws
    }

    private suspend fun DefaultClientWebSocketSession.closedWith(): CloseReason? = withTimeout(5_000) { closeReason.await() }

    private suspend fun RelayTestScope.signInAfterReset(username: String, oldToken: String?): SessionResponse {
        val r = signInResponse(username, pin = NEW_PIN, bearer = oldToken)
        check(r.status == HttpStatusCode.OK) { "sign-in failed: ${r.status} ${r.bodyAsText()}" }
        return r.body()
    }

    @Test fun canResetPinRules() {
        val store = Store("jdbc:sqlite::memory:")
        listOf("acc-admin", "acc-member", "acc-outsider").forEach { store.createAccount(it, it.removePrefix("acc-"), it, "x", 0) }
        val s = store.createSpace("acc-admin", "Friends", 0)
        store.addMember(s.id, "acc-member", 0)
        assertEquals(ResetCheck.OK, store.canResetPin("acc-admin", "acc-member", s.id))
        assertEquals(ResetCheck.NOT_ADMIN, store.canResetPin("acc-member", "acc-admin", s.id))
        assertEquals(ResetCheck.NOT_ADMIN, store.canResetPin("acc-outsider", "acc-member", s.id))
        assertEquals(ResetCheck.NOT_ADMIN, store.canResetPin("acc-admin", "acc-member", "no-such-space"))
        assertEquals(ResetCheck.NOT_MEMBER, store.canResetPin("acc-admin", "acc-outsider", s.id))
        assertEquals(ResetCheck.SELF, store.canResetPin("acc-admin", "acc-admin", s.id))
    }

    @Test fun onlyAdminOfThatSpaceForItsMembers() = relayTest {
        val alice = register("Alice"); val bob = register("Bob"); val carol = register("Carol"); val dave = register("Dave")
        val s1 = spaceOf(alice, bob, dave)
        val s2 = spaceOf(carol, bob, name = "Other")
        // A plain member is not the admin.
        reset(dave, s1, accountOf(bob)).let { assertEquals(HttpStatusCode.Forbidden, it.status); assertEquals("not_admin", it.error()) }
        // The admin of another space, even of one Bob is in, cannot reset through this one.
        assertTrue(reset(carol, s1, accountOf(bob)).status in setOf(HttpStatusCode.Forbidden, HttpStatusCode.NotFound))
        // Nor reset, through their own space, someone who is not in it.
        reset(carol, s2, accountOf(dave)).let { assertEquals(HttpStatusCode.NotFound, it.status); assertEquals("not_found", it.error()) }
        reset(alice, s1, accountOf(carol)).let { assertEquals(HttpStatusCode.NotFound, it.status); assertEquals("not_found", it.error()) }
        // A weak PIN is refused.
        reset(alice, s1, accountOf(bob), pin = "111111").let { assertEquals(HttpStatusCode.BadRequest, it.status); assertEquals("weak_pin", it.error()) }
        reset(alice, s1, accountOf(bob), pin = "12345").let { assertEquals(HttpStatusCode.BadRequest, it.status); assertEquals("weak_pin", it.error()) }
        assertFalse(store.account(accountOf(bob))!!.mustChangePin)
        // The admin of the space resets a member.
        assertEquals(HttpStatusCode.NoContent, reset(alice, s1, accountOf(bob)).status)
        assertTrue(store.account(accountOf(bob))!!.mustChangePin)
    }

    @Test fun cannotResetSelf() = relayTest {
        val alice = register("Alice"); val bob = register("Bob")
        val s = spaceOf(alice, bob)
        reset(alice, s, accountOf(alice)).let { assertEquals(HttpStatusCode.BadRequest, it.status); assertEquals("cannot_reset_self", it.error()) }
        assertFalse(store.account(accountOf(alice))!!.mustChangePin)
    }

    @Test fun resetSignsOutEverywhereAndClosesSockets() = relayTest {
        val alice = register("Alice")
        val bob = register("Bob", DeviceKind.PC); val bobPhone = secondDevice(bob, "Phone", DeviceKind.PHONE)
        val s = spaceOf(alice, bob)
        val ws = events(bob)
        val wsPhone = events(bobPhone)
        assertEquals(HttpStatusCode.NoContent, reset(alice, s, accountOf(bob)).status)
        // Both open event sockets close at once.
        assertEquals("signed_out", ws.closedWith()?.message)
        assertEquals("signed_out", wsPhone.closedWith()?.message)
        assertFalse(deps.hub.isConnected(bob.deviceId)); assertFalse(deps.hub.isConnected(bobPhone.deviceId))
        // Neither token works any more, but the device rows stay (signed out) so they can come back.
        for (d in listOf(bob, bobPhone)) {
            assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/accounts/me") { bearerAuth(d.token) }.status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/spaces") { bearerAuth(d.token) }.status)
            assertTrue(store.device(d.deviceId)!!.signedOut)
        }
        // The admin is untouched.
        assertEquals(HttpStatusCode.OK, client.get("/v1/spaces") { bearerAuth(alice.token) }.status)
    }

    /** A download ticket minted before the reset dies with the device's sign-out (the row is kept, so the ticket must be refused). */
    @Test fun resetRevokesDownloadTickets() = relayTest {
        val alice = register("Alice")
        val bob = register("Bob", DeviceKind.PC); val bobPhone = secondDevice(bob, "Phone", DeviceKind.PHONE)
        val s = spaceOf(alice, bob)
        val file = upload(bob, "a.txt", "aaa".toByteArray())
        assertEquals(HttpStatusCode.Accepted, sendFiles(bob, bobPhone.deviceId, listOf(file.id)).status)
        suspend fun mint() = client.post("/v1/guest/ticket") {
            bearerAuth(bobPhone.token); contentType(ContentType.Application.Json); setBody(TicketRequest(fileId = file.id))
        }
        val before = mint().body<TicketResponse>().ticket
        val stale = mint().body<TicketResponse>().ticket
        // A ticket works before the reset.
        assertEquals(HttpStatusCode.OK, client.get("/v1/files/${file.id}?t=$before").status)
        assertEquals(HttpStatusCode.NoContent, reset(alice, s, accountOf(bob)).status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/files/${file.id}?t=$stale").status)
    }

    @Test fun signInAfterResetMustChangePinAndShowsWhoReset() = relayTest {
        val alice = register("Alice")
        val bob = register("Bob", DeviceKind.PC); val bobPhone = secondDevice(bob, "Phone", DeviceKind.PHONE)
        val s = spaceOf(alice, bob)
        assertEquals(HttpStatusCode.NoContent, reset(alice, s, accountOf(bob)).status)
        // The old PIN no longer works.
        assertEquals(HttpStatusCode.Unauthorized, signInResponse(usernameOf(bob)).status)
        // Signing in with the revoked token brings back that same device, with a new token.
        val back = signInAfterReset(usernameOf(bob), bob.token)
        assertEquals(bob.deviceId, back.deviceId)
        val token = assertNotNull(back.token)
        assertNotEquals(bob.token, token)
        assertTrue(back.account.mustChangePin)
        assertEquals("Alice", back.account.pinResetBy)
        assertFalse(store.device(bob.deviceId)!!.signedOut)
        val me = client.get("/v1/accounts/me") { bearerAuth(token) }
        assertEquals(HttpStatusCode.OK, me.status)
        // The name shown is the admin's current one.
        client.patch("/v1/accounts/me") { bearerAuth(alice.token); contentType(ContentType.Application.Json); setBody(RenameAccountRequest("Alice B")) }
        assertEquals("Alice B", client.get("/v1/accounts/me") { bearerAuth(token) }.body<Account>().pinResetBy)
        // The old token is spent: it neither authenticates nor brings the device back twice.
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/accounts/me") { bearerAuth(bob.token) }.status)
        val again = signInAfterReset(usernameOf(bob), bob.token)
        assertNotEquals(bob.deviceId, again.deviceId)
        // The other device is still signed out until it signs in too.
        assertTrue(store.device(bobPhone.deviceId)!!.signedOut)
        assertEquals(bobPhone.deviceId, signInAfterReset(usernameOf(bob), bobPhone.token).deviceId)
    }

    @Test fun otherRoutesGivePinChangeRequiredUntilChanged() = relayTest {
        val alice = register("Alice"); val bob = register("Bob")
        val s = spaceOf(alice, bob)
        assertEquals(HttpStatusCode.NoContent, reset(alice, s, accountOf(bob)).status)
        val token = signInAfterReset(usernameOf(bob), bob.token).token!!
        client.get("/v1/spaces") { bearerAuth(token) }.let {
            assertEquals(HttpStatusCode.Forbidden, it.status); assertEquals("pin_change_required", it.error())
        }
        val changed = client.post("/v1/accounts/me/pin") {
            bearerAuth(token); contentType(ContentType.Application.Json); setBody(ChangePinRequest(newPin = "975310"))
        }
        assertEquals(HttpStatusCode.NoContent, changed.status)
        assertEquals(HttpStatusCode.OK, client.get("/v1/spaces") { bearerAuth(token) }.status)
        val account = client.get("/v1/accounts/me") { bearerAuth(token) }.body<Account>()
        assertFalse(account.mustChangePin)
        assertNull(account.pinResetBy)
    }

    @Test fun changeClearsMustChangeButNoticeStays7Days() = relayTest {
        val alice = register("Alice"); val bob = register("Bob"); val carol = register("Carol")
        val s = spaceOf(alice, bob, carol)
        assertTrue(space(carol.token, s).notices.isEmpty())
        val at = clock.now
        assertEquals(HttpStatusCode.NoContent, reset(alice, s, accountOf(bob)).status)
        val token = signInAfterReset(usernameOf(bob), bob.token).token!!
        assertEquals(HttpStatusCode.NoContent, client.post("/v1/accounts/me/pin") {
            bearerAuth(token); contentType(ContentType.Application.Json); setBody(ChangePinRequest(newPin = "975310"))
        }.status)
        assertFalse(store.account(accountOf(bob))!!.mustChangePin)
        val expected = listOf(SpaceNotice("pin_reset", adminName = "Alice", personName = "Bob", atEpochMs = at))
        // Every member sees it: the admin, the person and the others.
        for (viewer in listOf(alice.token, token, carol.token)) assertEquals(expected, space(viewer, s).notices)
        clock.now = at + 7 * DAY_MS - HOUR_MS
        assertEquals(expected, space(carol.token, s).notices)
        clock.now = at + 7 * DAY_MS + HOUR_MS
        assertTrue(space(carol.token, s).notices.isEmpty())
    }

    @Test fun noticeOnlyInThatSpace() = relayTest {
        val alice = register("Alice"); val bob = register("Bob")
        val s1 = spaceOf(alice, bob)
        val s2 = spaceOf(alice, bob, name = "Other")
        assertEquals(HttpStatusCode.NoContent, reset(alice, s1, accountOf(bob)).status)
        assertEquals(1, space(alice.token, s1).notices.size)
        assertTrue(space(alice.token, s2).notices.isEmpty())
        // A later reset elsewhere adds its own notice and leaves the first.
        assertEquals(HttpStatusCode.NoContent, reset(alice, s2, accountOf(bob)).status)
        assertEquals(1, space(alice.token, s1).notices.size)
        assertEquals(1, space(alice.token, s2).notices.size)
    }

    @Test fun resetRateLimitedPerAdmin() = relayTest {
        val alice = register("Alice"); val bob = register("Bob"); val carol = register("Carol")
        val s = spaceOf(alice, bob, carol)
        val s2 = spaceOf(carol, bob, name = "Other")
        repeat(10) { assertEquals(HttpStatusCode.NoContent, reset(alice, s, accountOf(bob)).status, "reset ${it + 1}") }
        reset(alice, s, accountOf(bob)).let {
            assertEquals(HttpStatusCode.TooManyRequests, it.status); assertEquals("rate_limited", it.error())
        }
        // The limit is per admin.
        assertEquals(HttpStatusCode.NoContent, reset(carol, s2, accountOf(bob)).status)
    }

    @Test fun resetFreesVoiceSeatAndGoesOffline() = relayTest(voiceGraceMs = 60_000, presenceGraceMs = 1_000) {
        val alice = register("Alice"); val bob = register("Bob", DeviceKind.PC)
        val s = spaceOf(alice, bob)
        val lounge = store.voiceRoomsIn(s).single { it.name == "Lounge" }.id
        val pa = accountOf(alice); val person = accountOf(bob)
        withEvents(alice, presence = true) { val ea = this
            val ws = events(bob)
            val sa = client.webSocketSession("/v1/voice/$lounge") { bearerAuth(alice.token) }
            val sb = client.webSocketSession("/v1/voice/$lounge") { bearerAuth(bob.token) }
            withTimeout(5_000) { while (deps.voice.participants(lounge).toSet() != setOf(pa, person)) delay(10) }
            while (ea.nextOrNull(300) != null) Unit
            assertEquals(HttpStatusCode.NoContent, reset(alice, s, person).status)
            assertEquals(CloseReason(4000, "removed"), sb.closedWith())
            assertEquals("signed_out", ws.closedWith()?.message)
            // Off the roster at once.
            assertNull(deps.voice.roomOf(person))
            assertEquals(listOf(pa), deps.voice.participants(lounge))
            withTimeout(5_000) {
                while (true) {
                    val f = sa.incoming.receive() as? Frame.Text ?: continue
                    if (MjolnirJson.decodeFromString(VoiceRoster.serializer(), f.readText()).participants == listOf(pa)) break
                }
            }
            // After the presence grace, exactly one offline.
            val seen = mutableListOf<RelayEvent.PresenceChanged>()
            val until = System.currentTimeMillis() + 3_000
            while (System.currentTimeMillis() < until) {
                val e = ea.nextOrNull(until - System.currentTimeMillis()) ?: break
                if (e is RelayEvent.PresenceChanged) seen += e
            }
            val offline = seen.filter { !it.online }
            assertEquals(1, offline.size, "$seen")
            assertEquals(person, offline.single().deviceId)
            assertEquals(offline.single(), seen.last(), "nothing after the offline: $seen")
            assertFalse(space(alice.token, s).members.single { it.deviceId == person }.online)
            sa.close()
        }
    }
}
