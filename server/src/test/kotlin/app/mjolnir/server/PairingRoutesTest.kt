package app.mjolnir.server

import app.mjolnir.protocol.*
import io.ktor.client.call.body
import io.ktor.client.request.*
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlin.test.*

/** The code flow, which since accounts only space invites use (device pairing went). */
class PairingRoutesTest {
    private suspend fun RelayTestScope.space(admin: RegisterResponse): Space =
        client.post("/v1/spaces") { bearerAuth(admin.token); contentType(ContentType.Application.Json); setBody(CreateSpaceRequest("Friends")) }.body()

    private suspend fun RelayTestScope.inviteCode(admin: RegisterResponse, spaceId: String): PairingCodeResponse =
        client.post("/v1/spaces/$spaceId/invites") { bearerAuth(admin.token) }.body()

    /** A new space of [admin] and an invite code to it. */
    private suspend fun RelayTestScope.createCode(admin: RegisterResponse): String = inviteCode(admin, space(admin).id).code

    private suspend fun RelayTestScope.claimStatus(device: RegisterResponse, code: String): HttpStatusCode =
        client.post("/v1/pairings/claim") {
            bearerAuth(device.token); contentType(ContentType.Application.Json); setBody(ClaimRequest(code, CodeKind.SPACE_INVITE))
        }.status

    private suspend fun RelayTestScope.claim(device: RegisterResponse, code: String): ClaimResponse =
        client.post("/v1/pairings/claim") {
            bearerAuth(device.token); contentType(ContentType.Application.Json); setBody(ClaimRequest(code, CodeKind.SPACE_INVITE))
        }.body()

    private suspend fun RelayTestScope.memberIds(device: RegisterResponse): Set<String> =
        client.get("/v1/spaces") { bearerAuth(device.token) }.body<List<Space>>().flatMap { s -> s.members.map { it.deviceId } }.toSet()

    @Test fun deviceCodesAreGone() = relayTest {
        val pc = register("PC", DeviceKind.PC)
        val r = client.post("/v1/pairings") { bearerAuth(pc.token) }
        assertEquals(HttpStatusCode.Gone, r.status); assertEquals("pairing_removed", r.body<ErrorResponse>().error)
    }
    @Test fun codeExpiresInFiveMinutes() = relayTest {
        val pc = register("DESKTOP-4F2K", DeviceKind.PC)
        val code = inviteCode(pc, space(pc).id)
        assertEquals(clock.now + 300_000, code.expiresAtEpochMs); assertNotNull(PairingCode.normalize(code.code))
    }
    @Test fun claimNotifiesOwnerAndAcceptAddsThePerson() = relayTest {
        val pc = register("DESKTOP-4F2K", DeviceKind.PC); val phone = register("Pixel 8")
        val code = createCode(pc)
        withEvents(pc) {
            val claim = claim(phone, PairingCode.display(code).lowercase())
            assertEquals("DESKTOP-4F2K", claim.owner.name); assertEquals(accountOf(pc), claim.owner.deviceId)
            val req = next() as RelayEvent.PairRequested
            assertEquals(claim.pairingId, req.pairingId); assertEquals("Pixel 8", req.from.name); assertEquals(accountOf(phone), req.from.deviceId)
            assertEquals(HttpStatusCode.NoContent, client.post("/v1/pairings/${req.pairingId}/accept") { bearerAuth(pc.token) }.status)
            assertIs<RelayEvent.SpaceChanged>(next())
            assertEquals(
                PairingStatus(PairingState.ACCEPTED, Peer(accountOf(pc), "DESKTOP-4F2K", DeviceKind.PC, username = usernameOf(pc), accountId = accountOf(pc)), claim.space),
                status(phone, claim.pairingId),
            )
        }
        assertEquals(setOf(accountOf(pc), accountOf(phone)), memberIds(phone))
    }
    @Test fun rejectLeavesThePersonOut() = relayTest {
        val pc = register("PC", DeviceKind.PC); val phone = register()
        val claim = claim(phone, createCode(pc))
        assertEquals(HttpStatusCode.NoContent, client.post("/v1/pairings/${claim.pairingId}/reject") { bearerAuth(pc.token) }.status)
        assertEquals(PairingState.REJECTED, status(phone, claim.pairingId).state)
        assertTrue(memberIds(phone).isEmpty()); assertEquals(setOf(accountOf(pc)), memberIds(pc))
    }
    @Test fun newCodeReplacesPreviousCode() = relayTest {
        val pc = register("PC", DeviceKind.PC); val phone = register()
        val s = space(pc)
        val first = inviteCode(pc, s.id).code; inviteCode(pc, s.id)
        assertEquals(HttpStatusCode.NotFound, claimStatus(phone, first))
    }
    @Test fun expiredCodeCannotBeClaimed() = relayTest {
        val pc = register("PC", DeviceKind.PC); val phone = register()
        val code = createCode(pc)
        clock.now += 300_001
        assertEquals(HttpStatusCode.NotFound, claimStatus(phone, code))
    }
    @Test fun unansweredClaimExpires() = relayTest {
        val pc = register("PC", DeviceKind.PC); val phone = register()
        val claim = claim(phone, createCode(pc))
        clock.now += 300_001
        assertEquals(PairingState.EXPIRED, status(phone, claim.pairingId).state)
        assertEquals(HttpStatusCode.NotFound, client.post("/v1/pairings/${claim.pairingId}/accept") { bearerAuth(pc.token) }.status)
    }
    @Test fun cannotClaimOwnCode() = relayTest {
        val pc = register("PC", DeviceKind.PC); val phone = secondDevice(pc, "Phone", DeviceKind.PHONE)
        val code = createCode(pc)
        assertEquals(HttpStatusCode.BadRequest, claimStatus(pc, code))
        assertEquals(HttpStatusCode.BadRequest, claimStatus(phone, code)) // the same person
    }
    @Test fun staleDevicePairingCodeIsDead() = relayTest {
        val pc = register("PC", DeviceKind.PC); val phone = register()
        val code = PairingCode.generate()
        store.createPairing(pc.deviceId, code, clock.now) // a PAIRING code left from before accounts
        assertEquals(HttpStatusCode.NotFound, claimStatus(phone, code))
    }
    @Test fun codeIsSingleUse() = relayTest {
        val pc = register("PC", DeviceKind.PC); val a = register("A"); val b = register("B")
        val code = createCode(pc)
        assertEquals(HttpStatusCode.Accepted, claimStatus(a, code))
        assertEquals(HttpStatusCode.NotFound, claimStatus(b, code))
    }
    @Test fun onlyOwnerCanAcceptOrReject() = relayTest {
        val pc = register("PC", DeviceKind.PC); val phone = register()
        val claim = claim(phone, createCode(pc))
        assertEquals(HttpStatusCode.Forbidden, client.post("/v1/pairings/${claim.pairingId}/accept") { bearerAuth(phone.token) }.status)
        assertEquals(HttpStatusCode.Forbidden, client.post("/v1/pairings/${claim.pairingId}/reject") { bearerAuth(phone.token) }.status)
    }
    @Test fun strangersCannotReadPairingStatus() = relayTest {
        val pc = register("PC", DeviceKind.PC); val phone = register(); val other = register("Other")
        val claim = claim(phone, createCode(pc))
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/pairings/${claim.pairingId}") { bearerAuth(other.token) }.status)
        // The claimer's other device is the same person.
        assertEquals(PairingState.CLAIMED, status(secondDevice(phone), claim.pairingId).state)
    }
    @Test fun claimsAreRateLimited() = relayTest {
        val phone = register()
        repeat(10) { assertEquals(HttpStatusCode.NotFound, claimStatus(phone, "ZZZZZZ")) }
        assertEquals(HttpStatusCode.TooManyRequests, claimStatus(phone, "ZZZZZZ"))
    }
    @Test fun onlyAGuestCanBeUnpaired() = relayTest {
        val (pc, phone) = pairedPcAndPhone()
        assertEquals(HttpStatusCode.NotFound, client.delete("/v1/peers/${pc.deviceId}") { bearerAuth(phone.token) }.status)
        assertEquals(listOf(pc.deviceId), peers(phone).map { it.deviceId })
    }
    @Test fun secondAcceptEmitsNoSecondChange() = relayTest {
        val pc = register("PC", DeviceKind.PC); val phone = register()
        val claim = claim(phone, createCode(pc))
        withEvents(pc) {
            repeat(2) {
                assertEquals(HttpStatusCode.NoContent, client.post("/v1/pairings/${claim.pairingId}/accept") { bearerAuth(pc.token) }.status)
            }
            assertTrue(next() is RelayEvent.SpaceChanged)
            assertTrue(next() is RelayEvent.ChatChanged) // the joiner's entry in #general
            assertNull(nextOrNull(300))
        }
    }
    @Test fun rejectAfterAcceptKeepsAccepted() = relayTest {
        val pc = register("PC", DeviceKind.PC); val phone = register()
        val claim = claim(phone, createCode(pc))
        client.post("/v1/pairings/${claim.pairingId}/accept") { bearerAuth(pc.token) }
        assertEquals(HttpStatusCode.NotFound, client.post("/v1/pairings/${claim.pairingId}/reject") { bearerAuth(pc.token) }.status)
        assertEquals(PairingState.ACCEPTED, status(phone, claim.pairingId).state)
    }
    @Test fun regeneratingCodeDoesNotCancelWaitingClaim() = relayTest {
        val pc = register("PC", DeviceKind.PC); val phone = register()
        val s = space(pc)
        val claim = claim(phone, inviteCode(pc, s.id).code)
        inviteCode(pc, s.id)
        assertEquals(HttpStatusCode.NoContent, client.post("/v1/pairings/${claim.pairingId}/accept") { bearerAuth(pc.token) }.status)
        assertEquals(PairingState.ACCEPTED, status(phone, claim.pairingId).state)
        assertEquals(setOf(accountOf(pc), accountOf(phone)), memberIds(phone))
    }
    @Test fun purgeDeletesUnacceptedPairingsExpiredOverADayAgo() = relayTest {
        val pc = register("PC", DeviceKind.PC); val phone = register(); val other = register("Other")
        createCode(register("Third"))               // PENDING, never claimed
        claim(phone, createCode(other))             // CLAIMED, never answered
        val accepted = claim(pc, createCode(other)) // ACCEPTED
        client.post("/v1/pairings/${accepted.pairingId}/accept") { bearerAuth(other.token) }
        val day = 86_400_000L
        clock.now += 300_000 + day - 1_000          // expired, but under a day ago
        purge(deps)
        assertEquals(3, store.rowCount("pairings"))
        clock.now += 2_000                          // now expired over a day ago
        purge(deps)
        assertEquals(1, store.rowCount("pairings")) // only the ACCEPTED row is kept
        assertEquals(setOf(accountOf(other), accountOf(pc)), memberIds(pc))
    }
}
