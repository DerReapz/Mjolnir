package app.mjolnir.client

import app.mjolnir.protocol.CodeKind
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.Tab
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Each space call against the real relay routes: paths, bodies and error mapping. */
class RelayClientSpacesTest {
    private suspend fun ClientTestScope.join(admin: TestDevice, spaceId: String, guest: TestDevice) = joinSpace(admin, spaceId, guest)

    @Test fun createListRenameDelete() = clientTest {
        val admin = newDevice("Admin", DeviceKind.PC)
        val space = admin.api.createSpace("Friends")
        assertEquals("Friends", space.name); assertEquals(admin.accountId, space.adminId)
        assertEquals(listOf(space.id), admin.api.spaces().map { it.id })
        assertEquals("Crew", admin.api.renameSpace(space.id, "Crew").name)
        assertEquals("Crew", admin.api.spaces().single().name)
        admin.api.deleteSpace(space.id)
        assertTrue(admin.api.spaces().isEmpty())
    }

    @Test fun invalidNameAndNotFound() = clientTest {
        val admin = newDevice("Admin", DeviceKind.PC)
        assertKind(RelayErrorKind.INVALID) { admin.api.createSpace("  ") }
        assertKind(RelayErrorKind.NOT_FOUND) { admin.api.renameSpace("nope", "X") }
    }

    @Test fun inviteJoinSendAndPeers() = clientTest {
        val admin = newDevice("Admin", DeviceKind.PC); val guest = newDevice("Sam", DeviceKind.PHONE)
        val space = admin.api.createSpace("Friends")
        join(admin, space.id, guest)
        assertEquals(setOf(admin.accountId, guest.accountId), admin.api.spaces().single().members.map { it.deviceId }.toSet())
        val entry = guest.api.peers().single()
        assertEquals(admin.id, entry.deviceId); assertEquals(space.id, entry.space?.id)
        guest.api.send(admin.id, listOf(Tab("https://a.com")), spaceId = space.id)
        assertEquals("Friends", admin.api.inbox().single().space?.name)
        assertKind(RelayErrorKind.NOT_PAIRED) { guest.api.send(admin.id, listOf(Tab("https://a.com"))) }
    }

    @Test fun claimingAnyCodeIsInvalidWithInviteExpired() = clientTest {
        val guest = newDevice("Sam", DeviceKind.PHONE)
        for (expect in CodeKind.entries) {
            val e = runCatching { guest.api.claimPairingCode("ABC234", expect) }.exceptionOrNull() as RelayException
            assertEquals(RelayErrorKind.INVALID, e.kind); assertEquals("invite_expired", e.message)
        }
        // The old join flow ends at once, as a code that is not found or expired.
        assertEquals(ClaimOutcome.Failed("Code not found or expired. Get a new code on the other device."),
            claimAndAwait(guest.api, "ABC234", {}, expect = CodeKind.SPACE_INVITE))
    }

    @Test fun createInviteReadsTheInviteLink() = clientTest {
        val admin = newDevice("Admin", DeviceKind.PC)
        val space = admin.api.createSpace("Friends")
        val before = System.currentTimeMillis()
        val inv = admin.api.createInvite(space.id)
        val after = System.currentTimeMillis()
        assertEquals(8, inv.code.length)
        assertTrue(inv.expiresAtEpochMs in (before + 10_080 * 60_000L)..(after + 10_080 * 60_000L), "7 days by default")
    }

    @Test fun removeMemberLeaveAndAdminRules() = clientTest {
        val admin = newDevice("Admin", DeviceKind.PC); val a = newDevice("A", DeviceKind.PHONE); val b = newDevice("B", DeviceKind.PHONE)
        val space = admin.api.createSpace("Friends")
        join(admin, space.id, a); join(admin, space.id, b)
        // A plain member cannot remove another member (403 -> NOT_PAIRED).
        assertKind(RelayErrorKind.NOT_PAIRED) { a.api.removeMember(space.id, b.accountId) }
        admin.api.removeMember(space.id, b.accountId)
        assertTrue(b.api.spaces().isEmpty())
        // The admin cannot just leave (409 admin_must_transfer).
        val e = runCatching { admin.api.removeMember(space.id, admin.accountId) }.exceptionOrNull() as RelayException
        assertEquals("admin_must_transfer", e.message)
        assertEquals(a.accountId, admin.api.transferAdmin(space.id, a.accountId).adminId)
        // Members are people: leaving names the account, not this device.
        admin.api.leaveSpace(space.id)
        assertTrue(admin.api.spaces().isEmpty())
        // The admin was seen just now, so taking over is refused.
        val t = runCatching { a.api.takeOverAdmin(space.id) }.exceptionOrNull() as RelayException
        assertEquals("admin_active", t.message)
    }
}
