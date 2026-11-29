package app.mjolnir.server

import app.mjolnir.protocol.Account
import app.mjolnir.protocol.ChangePinRequest
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.ErrorResponse
import app.mjolnir.protocol.LockedResponse
import app.mjolnir.protocol.MyDevice
import app.mjolnir.protocol.PushTokenRequest
import app.mjolnir.protocol.RegisterRequest
import app.mjolnir.protocol.RenameAccountRequest
import app.mjolnir.protocol.RenameRequest
import app.mjolnir.protocol.SessionResponse
import io.ktor.client.call.body
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.websocket.CloseReason
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccountRoutesTest {
    private suspend fun RelayTestScope.me(token: String) = client.get("/v1/accounts/me") { bearerAuth(token) }

    private suspend fun RelayTestScope.rename(token: String, name: String) =
        client.patch("/v1/accounts/me") { bearerAuth(token); contentType(ContentType.Application.Json); setBody(RenameAccountRequest(name)) }

    private suspend fun RelayTestScope.changePin(token: String, current: String?, new: String) =
        client.post("/v1/accounts/me/pin") { bearerAuth(token); contentType(ContentType.Application.Json); setBody(ChangePinRequest(current, new)) }

    private suspend fun io.ktor.client.statement.HttpResponse.error() = body<ErrorResponse>().error

    @Test fun createThenSignInOnSecondDevice() = relayTest {
        val pc = createAccount("Alice", pin = "246810", deviceName = "DESKTOP", kind = DeviceKind.PC)
        assertNotNull(pc.token)
        assertEquals("alice", pc.account.username)
        assertEquals("alice", pc.account.displayName) // defaults to the username
        assertFalse(pc.account.mustChangePin)
        assertNotEquals(pc.deviceId, pc.account.id)

        val r = signInResponse("ALICE", "246810", deviceName = "Pixel 8", kind = DeviceKind.PHONE)
        assertEquals(HttpStatusCode.OK, r.status)
        val phone = r.body<SessionResponse>()
        assertNotEquals(pc.deviceId, phone.deviceId)
        assertEquals(pc.account, phone.account)
        assertEquals(pc.account, me(phone.token!!).body<Account>())

        val devices = client.get("/v1/accounts/me/devices") { bearerAuth(phone.token!!) }.body<List<MyDevice>>()
        assertEquals(setOf(pc.deviceId, phone.deviceId), devices.map { it.deviceId }.toSet())
        assertEquals(listOf(phone.deviceId), devices.filter { it.current }.map { it.deviceId })
        assertEquals("DESKTOP", devices.single { it.deviceId == pc.deviceId }.name)
        assertEquals(DeviceKind.PHONE, devices.single { it.deviceId == phone.deviceId }.kind)
        // Both devices act as the account.
        assertEquals(HttpStatusCode.OK, client.get("/v1/spaces") { bearerAuth(pc.token!!) }.status)
    }

    private val manyCreates = RelayLimits(registrationsPerHourPerIp = 100)

    @Test fun nameTakenOnCreateAndRename() = relayTest(limits = manyCreates) {
        val alice = createAccount("alice")
        assertEquals(HttpStatusCode.Conflict, createAccountResponse("ALICE").status)
        assertEquals("name_taken", createAccountResponse("Alice").error())
        // A display name equal to another account's username.
        val clash = createAccountResponse("bob", displayName = " Alice ")
        assertEquals(HttpStatusCode.Conflict, clash.status)
        assertEquals("name_taken", clash.error())
        val bob = createAccount("bob", displayName = "Bob")
        val r = rename(bob.token!!, "ALICE")
        assertEquals(HttpStatusCode.Conflict, r.status)
        assertEquals("name_taken", r.error())
        assertEquals("Bob B", rename(bob.token!!, "  Bob   B ").body<Account>().displayName)
        assertEquals("Bob B", me(bob.token!!).body<Account>().displayName)
        // One's own username is fine.
        assertEquals(HttpStatusCode.OK, rename(alice.token!!, "Alice").status)
        // Invisible and bidi characters are refused; so are bad usernames.
        val bidi = rename(bob.token!!, "Bob‮")
        assertEquals(HttpStatusCode.BadRequest, bidi.status)
        assertEquals("invalid_name", bidi.error())
        assertEquals("invalid_name", createAccountResponse("carol", displayName = "C​x").error())
        assertEquals("invalid_name", createAccountResponse("no spaces").error())
        assertEquals("invalid_name", createAccountResponse("ab").error())
    }

    @Test fun twoAccountsSameDisplayNameAllowed() = relayTest {
        val a = createAccount("sam1", displayName = "Sam")
        val b = createAccount("sam2", displayName = "Sam")
        assertEquals("Sam", a.account.displayName)
        assertEquals("Sam", b.account.displayName)
        assertNotEquals(a.account.id, b.account.id)
    }

    @Test fun weakPinRefused() = relayTest(limits = manyCreates) {
        for (pin in listOf("111111", "123456", "987654", "12345", "1234567", "12a456")) {
            val r = createAccountResponse("alice", pin = pin)
            assertEquals(HttpStatusCode.BadRequest, r.status, pin)
            assertEquals("weak_pin", r.error(), pin)
        }
        val alice = createAccount("alice")
        val r = changePin(alice.token!!, TEST_PIN, "000000")
        assertEquals(HttpStatusCode.BadRequest, r.status)
        assertEquals("weak_pin", r.error())
    }

    @Test fun wrongPinGenericError() = relayTest {
        createAccount("alice")
        val r = signInResponse("alice", "246810")
        assertEquals(HttpStatusCode.Unauthorized, r.status)
        assertEquals("wrong_username_or_pin", r.error())
        assertEquals(1, store.accountByUsername("alice")!!.failedPins)
    }

    @Test fun unknownUsernameSameErrorAndVerifies() {
        val dummies = AtomicInteger()
        val pins = object : PinHasher(ByteArray(32)) {
            override fun verifyDummy() { dummies.incrementAndGet(); super.verifyDummy() }
        }
        relayTest(pins = pins) {
            createAccount("alice")
            val r = signInResponse("nobody", TEST_PIN)
            assertEquals(HttpStatusCode.Unauthorized, r.status)
            assertEquals("wrong_username_or_pin", r.error())
            assertEquals(1, dummies.get())
            // A username that could never exist costs the same.
            assertEquals("wrong_username_or_pin", signInResponse("x", TEST_PIN).error())
            assertEquals(2, dummies.get())
        }
    }

    @Test fun fiveWrongLocksWithRetryAfter() = relayTest {
        createAccount("alice")
        repeat(4) { assertEquals(HttpStatusCode.Unauthorized, signInResponse("alice", "246810").status) }
        val fifth = signInResponse("alice", "246810")
        assertEquals(HttpStatusCode.TooManyRequests, fifth.status)
        assertEquals(LockedResponse(retryAfterMinutes = 15), fifth.body<LockedResponse>())
        // Locked: even the right PIN is refused, and the lock is not extended.
        clock.now += 60_001
        val locked = signInResponse("alice", TEST_PIN)
        assertEquals(HttpStatusCode.TooManyRequests, locked.status)
        assertEquals(LockedResponse(retryAfterMinutes = 14), locked.body<LockedResponse>()) // 13m59s, rounded up
        assertEquals(0, store.accountByUsername("alice")!!.failedPins)
        clock.now += 14 * 60_000
        assertEquals(HttpStatusCode.OK, signInResponse("alice", TEST_PIN).status)
    }

    @Test fun correctPinClearsFailures() = relayTest {
        createAccount("alice")
        repeat(4) { signInResponse("alice", "246810") }
        assertEquals(HttpStatusCode.OK, signInResponse("alice", TEST_PIN).status)
        assertEquals(0, store.accountByUsername("alice")!!.failedPins)
        repeat(4) { assertEquals(HttpStatusCode.Unauthorized, signInResponse("alice", "246810").status) }
        assertEquals(HttpStatusCode.OK, signInResponse("alice", TEST_PIN).status)
    }

    @Test fun perIpLimit() = relayTest {
        createAccount("alice") // creating counts too
        repeat(29) { assertEquals(HttpStatusCode.Unauthorized, signInResponse("nobody$it", TEST_PIN).status) }
        val r = signInResponse("alice", TEST_PIN)
        assertEquals(HttpStatusCode.TooManyRequests, r.status)
        assertEquals("rate_limited", r.error())
        // Another address is unaffected.
        assertEquals(HttpStatusCode.OK, signInResponse("alice", TEST_PIN, ip = "198.51.100.9").status)
    }

    @Test fun changePinNeedsCurrent() = relayTest {
        val alice = createAccount("alice")
        val missing = changePin(alice.token!!, null, "246810")
        assertEquals(HttpStatusCode.Unauthorized, missing.status)
        assertEquals("wrong_username_or_pin", missing.error())
        assertEquals("wrong_username_or_pin", changePin(alice.token!!, "975310", "246810").error())
        assertEquals(HttpStatusCode.NoContent, changePin(alice.token!!, TEST_PIN, "246810").status)
        assertEquals(HttpStatusCode.Unauthorized, signInResponse("alice", TEST_PIN).status)
        assertEquals(HttpStatusCode.OK, signInResponse("alice", "246810").status)
    }

    @Test fun mustChangePinAllowsOnlyThePinChange() = relayTest {
        val admin = createAccount("admin")
        val alice = createAccount("alice")
        store.setPin(alice.account.id, deps.pins.hash("975310"), mustChange = true)
        store.setPinReset(alice.account.id, byAccount = admin.account.id, spaceId = "s1", nowMs = clock.now)
        val s = signInResponse("alice", "975310").body<SessionResponse>()
        assertTrue(s.account.mustChangePin)
        assertEquals("admin", s.account.pinResetBy)
        val blocked = client.get("/v1/spaces") { bearerAuth(s.token!!) }
        assertEquals(HttpStatusCode.Forbidden, blocked.status)
        assertEquals("pin_change_required", blocked.error())
        assertEquals(HttpStatusCode.OK, me(s.token!!).status)
        assertEquals("pin_change_required", client.get("/v1/accounts/me/devices") { bearerAuth(s.token!!) }.error())
        // No current PIN needed now.
        assertEquals(HttpStatusCode.NoContent, changePin(s.token!!, null, "246810").status)
        val after = me(s.token!!).body<Account>()
        assertFalse(after.mustChangePin)
        assertNull(after.pinResetBy)
        val row = store.account(alice.account.id)!!
        assertNull(row.pinResetBy)
        assertNull(row.pinResetAt)
        assertEquals(HttpStatusCode.OK, client.get("/v1/spaces") { bearerAuth(s.token!!) }.status)
    }

    @Test fun signOutOtherDeviceRevokesTokenAndClosesSocket() = relayTest {
        val pc = createAccount("alice", deviceName = "PC", kind = DeviceKind.PC)
        val phone = signInResponse("alice", TEST_PIN, deviceName = "Pixel", kind = DeviceKind.PHONE).body<SessionResponse>()
        val other = createAccount("bob")
        var closed: CloseReason? = null
        client.webSocket("/v1/ws", request = { bearerAuth(phone.token!!) }) {
            withTimeout(5_000) { while (!deps.hub.isConnected(phone.deviceId)) delay(10) }
            // Not one of my devices.
            val foreign = client.delete("/v1/accounts/me/devices/${other.deviceId}") { bearerAuth(pc.token!!) }
            assertEquals(HttpStatusCode.NotFound, foreign.status)
            assertEquals(HttpStatusCode.NoContent, client.delete("/v1/accounts/me/devices/${phone.deviceId}") { bearerAuth(pc.token!!) }.status)
            closed = withTimeoutOrNull(5_000) { closeReason.await() }
        }
        assertNotNull(closed)
        assertEquals(HttpStatusCode.Unauthorized, me(phone.token!!).status)
        assertNull(store.device(phone.deviceId))
        assertNotNull(store.device(other.deviceId))
        val left = client.get("/v1/accounts/me/devices") { bearerAuth(pc.token!!) }.body<List<MyDevice>>()
        assertEquals(listOf(pc.deviceId), left.map { it.deviceId })
        // Signing out the current device is allowed too.
        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/accounts/me/devices/${pc.deviceId}") { bearerAuth(pc.token!!) }.status)
        assertEquals(HttpStatusCode.Unauthorized, me(pc.token!!).status)
        assertNotNull(store.account(pc.account.id))
    }

    @Test fun legacyRegisterGivesUpdateRequired() = relayTest {
        val r = client.post("/v1/devices") { contentType(ContentType.Application.Json); setBody(RegisterRequest("x", DeviceKind.PC)) }
        assertEquals(HttpStatusCode.UpgradeRequired, r.status)
        assertEquals("update_required", r.error())
        val dev = register()
        val rename = client.patch("/v1/devices/me") { bearerAuth(dev.token); contentType(ContentType.Application.Json); setBody(RenameRequest("y")) }
        assertEquals(HttpStatusCode.UpgradeRequired, rename.status)
        assertEquals("update_required", rename.error())
        // The push token stays.
        val push = client.put("/v1/devices/me/push-token") { bearerAuth(dev.token); contentType(ContentType.Application.Json); setBody(PushTokenRequest("fcm")) }
        assertEquals(HttpStatusCode.NoContent, push.status)
    }

    @Test fun legacyDeviceCreatesAccountWithItsOwnId() = relayTest {
        val token = newToken()
        val old = store.createDevice("Old PC", DeviceKind.PC, sha256Hex(token), clock.now)
        val r = createAccountResponse("alice", deviceName = "PC", kind = DeviceKind.PC, bearer = token)
        assertEquals(HttpStatusCode.Created, r.status)
        val s = r.body<SessionResponse>()
        assertEquals(old.id, s.deviceId)
        assertEquals(old.id, s.account.id)
        assertNull(s.token) // keeps its own
        assertEquals(old.id, store.device(old.id)!!.accountId)
        assertEquals(HttpStatusCode.OK, client.get("/v1/spaces") { bearerAuth(token) }.status)
    }

    @Test fun legacyDeviceSignInJoinsTheAccount() = relayTest {
        val alice = createAccount("alice")
        val token = newToken()
        val old = store.createDevice("Old phone", DeviceKind.PHONE, sha256Hex(token), clock.now)
        val s = signInResponse("alice", TEST_PIN, bearer = token).body<SessionResponse>()
        assertEquals(old.id, s.deviceId)
        assertNull(s.token)
        assertEquals(alice.account.id, store.device(old.id)!!.accountId)
        assertEquals(HttpStatusCode.OK, client.get("/v1/spaces") { bearerAuth(token) }.status)
    }
}
