package app.mjolnir.server

import app.mjolnir.protocol.CreateAccountRequest
import app.mjolnir.protocol.CreateUploadRequest
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.ErrorResponse
import app.mjolnir.protocol.GuestJoinRequest
import app.mjolnir.protocol.GuestJoinResponse
import app.mjolnir.protocol.RELAY_VERSION_HEADER
import app.mjolnir.protocol.PROTOCOL_HEADER
import app.mjolnir.protocol.PROTOCOL_VERSION
import io.ktor.client.request.header
import io.ktor.client.call.body
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.client.HttpClient
import io.ktor.http.content.OutgoingContent
import io.ktor.server.request.path
import io.ktor.server.response.ApplicationSendPipeline
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ProtocolGateTest {
    private suspend fun io.ktor.client.statement.HttpResponse.error() = body<ErrorResponse>().error

    /**
     * The status the relay answered a WebSocket upgrade of [path] with, when it refused it. The test engine only reports
     * "WebSocket connection failed", so the status is read on the server's send pipeline.
     */
    private suspend fun RelayTestScope.refusedUpgrade(c: HttpClient, path: String, token: String, protocol: String? = null): HttpStatusCode? {
        val status = CompletableDeferred<HttpStatusCode?>()
        application.sendPipeline.intercept(ApplicationSendPipeline.After) {
            if (context.request.path() == path) status.complete((subject as? OutgoingContent)?.status ?: context.response.status())
        }
        try {
            c.webSocketSession(path) { bearerAuth(token); protocol?.let { header(PROTOCOL_HEADER, it) } }.cancel()
            return null
        } catch (e: IllegalStateException) {
            return withTimeout(5_000) { status.await() }
        }
    }

    @Test fun missingHeaderGivesUpdateRequired() = relayTest(version = "1.0.42") {
        val dev = register()
        val r = rawClient.get("/v1/spaces") { bearerAuth(dev.token) }
        assertEquals(HttpStatusCode.UpgradeRequired, r.status)
        assertEquals("update_required", r.error())
        assertEquals("1.0.42", r.headers[RELAY_VERSION_HEADER])
        // Before auth: a bad token still learns it must update.
        assertEquals(HttpStatusCode.UpgradeRequired, rawClient.get("/v1/spaces") { bearerAuth("nope") }.status)
        val create = rawClient.post("/v1/accounts") {
            contentType(ContentType.Application.Json); setBody(CreateAccountRequest("alice", null, "246810", "PC", DeviceKind.PC))
        }
        assertEquals(HttpStatusCode.UpgradeRequired, create.status)
        assertEquals(HttpStatusCode.OK, client.get("/v1/spaces") { bearerAuth(dev.token) }.status)
    }

    @Test fun protocol3AppsGet426() = relayTest {
        assertEquals(4, PROTOCOL_VERSION)
        val dev = register()
        for (old in listOf("1", "2", "3", "two")) {
            val r = rawClient.get("/v1/spaces") { bearerAuth(dev.token); header(PROTOCOL_HEADER, old) }
            assertEquals(HttpStatusCode.UpgradeRequired, r.status, old)
            assertEquals("update_required", r.error(), old)
            assertEquals(HttpStatusCode.UpgradeRequired, refusedUpgrade(rawClient, "/v1/ws", dev.token, protocol = old), old)
        }
        for (now in listOf("4", "5")) {
            assertEquals(HttpStatusCode.OK, rawClient.get("/v1/spaces") { bearerAuth(dev.token); header(PROTOCOL_HEADER, now) }.status, now)
        }
        // The version and the invite page stay open to anyone.
        assertEquals("""{"version":"1.0.0","protocol":4}""", rawClient.get("/version") { header(PROTOCOL_HEADER, "2") }.bodyAsText())
        assertEquals(HttpStatusCode.OK, rawClient.get("/i/ABCD2345") { header(PROTOCOL_HEADER, "2") }.status)
    }

    @Test fun accountlessDeviceGetsSignInRequired() = relayTest {
        val token = newToken()
        store.createDevice("Old PC", DeviceKind.PC, sha256Hex(token), clock.now)
        for (path in listOf("/v1/spaces", "/v1/peers", "/v1/inbox", "/v1/devices/me", "/v1/accounts/me/devices")) {
            val r = client.get(path) { bearerAuth(token) }
            assertEquals(HttpStatusCode.Forbidden, r.status, path)
            assertEquals("sign_in_required", r.error(), path)
        }
        // GET /v1/accounts/me is allowed and says the same.
        val me = client.get("/v1/accounts/me") { bearerAuth(token) }
        assertEquals(HttpStatusCode.Forbidden, me.status)
        assertEquals("sign_in_required", me.error())
        // The event socket is refused too.
        assertEquals(HttpStatusCode.Forbidden, refusedUpgrade(client, "/v1/ws", token))
        // And signing in is allowed.
        createAccount("alice")
        assertEquals(HttpStatusCode.OK, signInResponse("alice", bearer = token).status)
    }

    @Test fun guestTrafficUnaffectedByProtocolGate() = relayTest {
        val owner = register("PC", DeviceKind.PC)
        val room = openRoom(owner)
        assertEquals(HttpStatusCode.OK, rawClient.get("/g/${room.secret}").status)
        val join = rawClient.post("/v1/guest/join") { contentType(ContentType.Application.Json); setBody(GuestJoinRequest(room.secret)) }
        assertEquals(HttpStatusCode.Created, join.status)
        val guest = join.body<GuestJoinResponse>()
        val up = rawClient.post("/v1/uploads") {
            bearerAuth(guest.token); contentType(ContentType.Application.Json); setBody(CreateUploadRequest("a.txt", "text/plain", 3))
        }
        assertEquals(HttpStatusCode.Created, up.status)
        assertEquals(HttpStatusCode.OK, rawClient.get("/v1/inbox") { bearerAuth(guest.token) }.status)
        rawClient.webSocket("/v1/ws", request = { bearerAuth(guest.token) }) {
            withTimeout(5_000) { while (!deps.hub.isConnected(guest.deviceId)) delay(10) }
        }
        // A guest token never reaches the account routes, header or not.
        for (c in listOf(client, rawClient)) {
            assertEquals(HttpStatusCode.Forbidden, c.get("/v1/accounts/me") { bearerAuth(guest.token) }.status)
        }
    }

    @Test fun voiceSocketGatedVersionOpen() = relayTest(version = "1.0.42") {
        val dev = register()
        val space = store.createSpace(accountOf(dev), "Friends", clock.now)
        val lounge = store.voiceRoomsIn(space.id).single().id
        for (path in listOf("/v1/voice/$lounge", "/v1/ws")) {
            assertEquals(HttpStatusCode.UpgradeRequired, refusedUpgrade(rawClient, path, dev.token), path)
        }
        // With the header both open.
        assertNull(refusedUpgrade(client, "/v1/ws", dev.token))
        assertEquals(HttpStatusCode.OK, rawClient.get("/health").status)
        val v = rawClient.get("/version")
        assertEquals(HttpStatusCode.OK, v.status)
        assertEquals("""{"version":"1.0.42","protocol":4}""", v.bodyAsText())
        assertEquals("1.0.42", v.headers[RELAY_VERSION_HEADER])
    }
}
