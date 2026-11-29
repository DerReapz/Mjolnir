package app.mjolnir.server

import app.mjolnir.protocol.*
import io.ktor.client.call.body
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType.Application.Json
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlin.test.*

class DeviceRoutesTest {
    private fun create(username: String, deviceName: String = "x") = CreateAccountRequest(username, null, TEST_PIN, deviceName, DeviceKind.PC)

    @Test fun createAccountReturnsIdAndToken() = relayTest {
        val r = client.post("/v1/accounts") { contentType(Json); setBody(create("alice", "Pixel 8")) }
        assertEquals(HttpStatusCode.Created, r.status)
        val body = r.body<SessionResponse>(); assertTrue(body.deviceId.isNotBlank()); assertEquals(43, body.token!!.length)
    }
    @Test fun meReturnsTrimmedName() = relayTest {
        val dev = register(name = "  Pixel 8  ")
        assertEquals(Peer(dev.deviceId, "Pixel 8", DeviceKind.PHONE), client.get("/v1/devices/me") { bearerAuth(dev.token) }.body())
    }
    @Test fun rejectsBlankOrLongDeviceNames() = relayTest {
        listOf("   ", "x".repeat(65)).forEach { n ->
            val r = client.post("/v1/accounts") { contentType(Json); setBody(create("alice", n)) }
            assertEquals(HttpStatusCode.BadRequest, r.status)
            assertEquals("invalid_name", r.body<ErrorResponse>().error)
        }
    }
    @Test fun protectedRoutesNeedAValidToken() = relayTest {
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/devices/me").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/devices/me") { bearerAuth("nope") }.status)
    }
    @Test fun tokensAreStoredOnlyAsHashes() = relayTest {
        val dev = register()
        assertNull(store.deviceByTokenHash(dev.token)); assertNotNull(store.deviceByTokenHash(sha256Hex(dev.token)))
    }
    @Test fun accountCreationIsRateLimitedPerIp() = relayTest {
        repeat(5) { register() }
        val r = client.post("/v1/accounts") { contentType(Json); setBody(create("alice")) }
        assertEquals(HttpStatusCode.TooManyRequests, r.status)
        assertEquals("rate_limited", r.body<ErrorResponse>().error)
    }
    @Test fun spoofedForwardedForDoesNotBypassTheRegistrationLimit() = relayTest {
        // The client controls the first X-Forwarded-For entries; only the last hop (added by the proxy) counts.
        suspend fun reg(i: Int) = client.post("/v1/accounts") {
            header("X-Forwarded-For", "10.9.9.$i, 203.0.113.7"); contentType(Json); setBody(create("user$i"))
        }.status
        repeat(5) { assertEquals(HttpStatusCode.Created, reg(it)) }
        assertEquals(HttpStatusCode.TooManyRequests, reg(99))
        // A different last hop is a different client.
        assertEquals(HttpStatusCode.Created, client.post("/v1/accounts") {
            header("X-Forwarded-For", "10.9.9.1, 203.0.113.8"); contentType(Json); setBody(create("other"))
        }.status)
    }
    @Test fun flyClientIpIsTheRegistrationKeyWhenPresent() = relayTest {
        suspend fun reg(i: Int) = client.post("/v1/accounts") {
            header("Fly-Client-IP", "198.51.100.4"); header("X-Forwarded-For", "10.0.0.$i")
            contentType(Json); setBody(create("user$i"))
        }.status
        repeat(5) { assertEquals(HttpStatusCode.Created, reg(it)) }
        assertEquals(HttpStatusCode.TooManyRequests, reg(99))
    }
    @Test fun healthIsOpen() = relayTest { assertEquals("ok", client.get("/health").bodyAsText()) }
}
