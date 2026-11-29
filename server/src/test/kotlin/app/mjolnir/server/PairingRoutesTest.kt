package app.mjolnir.server

import app.mjolnir.protocol.*
import io.ktor.client.call.body
import io.ktor.client.request.*
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlin.test.*

/**
 * What is left of the code flow: device pairing went with accounts, and space join codes went with invite links. Every
 * code claimed now is expired; rows from before only answer their status and are purged.
 */
class PairingRoutesTest {
    private suspend fun RelayTestScope.claimResponse(device: RegisterResponse, code: String, expect: CodeKind = CodeKind.SPACE_INVITE) =
        client.post("/v1/pairings/claim") {
            bearerAuth(device.token); contentType(ContentType.Application.Json); setBody(ClaimRequest(code, expect))
        }

    /** A join code of [admin]'s new space, as made before invite links, claimed by [claimer] when given. */
    private suspend fun RelayTestScope.oldJoinCode(admin: RegisterResponse, claimer: RegisterResponse? = null): PairingRow {
        val space = store.createSpace(accountOf(admin), "Friends", clock.now)
        val row = store.createPairing(accountOf(admin), PairingCode.generate(), clock.now, CodeKind.SPACE_INVITE, space.id)
        return if (claimer == null) row else store.claimPairing(row.code, accountOf(claimer), clock.now)!!
    }

    @Test fun deviceCodesAreGone() = relayTest {
        val pc = register("PC", DeviceKind.PC)
        val r = client.post("/v1/pairings") { bearerAuth(pc.token) }
        assertEquals(HttpStatusCode.Gone, r.status); assertEquals("pairing_removed", r.body<ErrorResponse>().error)
    }

    @Test fun everyClaimIsExpired() = relayTest {
        val pc = register("PC", DeviceKind.PC); val phone = register()
        val join = oldJoinCode(pc)
        val pairing = PairingCode.generate().also { store.createPairing(pc.deviceId, it, clock.now) } // from before accounts
        for (code in listOf(join.code, pairing, "ZZZZZZ")) for (expect in CodeKind.entries) {
            assertError(claimResponse(phone, code, expect), HttpStatusCode.Gone, "invite_expired", "$code $expect")
        }
        assertEquals(PairingState.PENDING, store.pairing(join.id)!!.state) // nothing was claimed
        assertTrue(store.members(join.spaceId!!).none { it.id == accountOf(phone) })
    }

    @Test fun waitingClaimCanNoLongerBeAccepted() = relayTest {
        val pc = register("PC", DeviceKind.PC); val phone = register(); val other = register("Other")
        val claim = oldJoinCode(pc, claimer = phone)
        assertError(client.post("/v1/pairings/${claim.id}/accept") { bearerAuth(pc.token) }, HttpStatusCode.Gone, "invite_expired", "owner")
        assertError(client.post("/v1/pairings/${claim.id}/accept") { bearerAuth(phone.token) }, HttpStatusCode.Gone, "invite_expired", "claimer")
        assertEquals(HttpStatusCode.NotFound, client.post("/v1/pairings/${claim.id}/accept") { bearerAuth(other.token) }.status)
        assertTrue(store.members(claim.spaceId!!).none { it.id == accountOf(phone) })
        // The owner may still turn it down, which changes nothing but its state.
        assertEquals(HttpStatusCode.NoContent, client.post("/v1/pairings/${claim.id}/reject") { bearerAuth(pc.token) }.status)
        assertEquals(PairingState.REJECTED, status(phone, claim.id).state)
    }

    @Test fun strangersCannotReadPairingStatus() = relayTest {
        val pc = register("PC", DeviceKind.PC); val phone = register(); val other = register("Other")
        val claim = oldJoinCode(pc, claimer = phone)
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/pairings/${claim.id}") { bearerAuth(other.token) }.status)
        // The claimer's other device is the same person.
        assertEquals(PairingState.CLAIMED, status(secondDevice(phone), claim.id).state)
    }

    @Test fun guestsCannotClaim() = relayTest {
        val owner = register("PC", DeviceKind.PC)
        val (_, guest) = guestOf(owner)
        assertError(claimResponse(guest, "ABC234"), HttpStatusCode.Forbidden, "guest", "guest")
    }

    @Test fun claimsAreRateLimited() = relayTest {
        val phone = register()
        repeat(10) { assertEquals(HttpStatusCode.Gone, claimResponse(phone, "ZZZZZZ").status) }
        assertEquals(HttpStatusCode.TooManyRequests, claimResponse(phone, "ZZZZZZ").status)
    }

    @Test fun onlyAGuestCanBeUnpaired() = relayTest {
        val (pc, phone) = pairedPcAndPhone()
        assertEquals(HttpStatusCode.NotFound, client.delete("/v1/peers/${pc.deviceId}") { bearerAuth(phone.token) }.status)
        assertEquals(listOf(pc.deviceId), peers(phone).map { it.deviceId })
    }

    @Test fun purgeDeletesUnacceptedPairingsExpiredOverADayAgo() = relayTest {
        val pc = register("PC", DeviceKind.PC); val phone = register(); val other = register("Other")
        oldJoinCode(register("Third"))                   // PENDING, never claimed
        oldJoinCode(other, claimer = phone)              // CLAIMED, never answered
        val accepted = oldJoinCode(other, claimer = pc)  // ACCEPTED
        store.setPairingState(accepted.id, PairingState.ACCEPTED)
        val day = 86_400_000L
        clock.now += 300_000 + day - 1_000               // expired, but under a day ago
        purge(deps)
        assertEquals(3, store.rowCount("pairings"))
        clock.now += 2_000                               // now expired over a day ago
        purge(deps)
        assertEquals(1, store.rowCount("pairings"))      // only the ACCEPTED row is kept
    }
}
