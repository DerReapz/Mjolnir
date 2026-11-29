package app.mjolnir.client

import app.mjolnir.protocol.CreateAccountRequest
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.PROTOCOL_HEADER
import app.mjolnir.protocol.PROTOCOL_VERSION
import app.mjolnir.protocol.SessionResponse
import io.ktor.client.call.body
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import app.mjolnir.server.RelayDeps
import app.mjolnir.server.Store
import app.mjolnir.server.relayModule
import io.ktor.client.HttpClient
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.fail

const val TEST_PIN = "135790"

class TestDevice(val id: String, val api: RelayClient)

class ClientTestScope(private val builder: ApplicationTestBuilder, val deps: RelayDeps, scope: CoroutineScope) : CoroutineScope by scope {
    private fun http(): HttpClient = builder.createClient { installMjolnirDefaults() }

    // No transfer socket timeout here: Ktor 3.3.0's test host races on it (its socket-timeout watchdog reads a
    // closed response channel and fails the test with ClosedWriteChannelException). Production keeps the timeout.
    private fun client(token: () -> String?) = RelayClient(http(), "http://localhost", "1.0.0", transferSocketTimeoutMs = null, token = token)

    val anonymousApi: RelayClient = client { null }

    fun apiWithToken(token: String): RelayClient = client { token }

    private var accounts = 0

    /**
     * Creates an account on the relay (username `u<n>`, zero-padded to the 3-character minimum, PIN [TEST_PIN], display
     * name and device name [name]) and returns its new device. The relay client itself has no account calls yet.
     */
    suspend fun createAccount(name: String, kind: DeviceKind): SessionResponse {
        val r = http().post("http://localhost/v1/accounts") {
            header(PROTOCOL_HEADER, PROTOCOL_VERSION.toString())
            contentType(ContentType.Application.Json)
            setBody(CreateAccountRequest("u%03d".format(++accounts), name, TEST_PIN, name, kind))
        }
        check(r.status == HttpStatusCode.Created) { "create account failed: ${r.status} ${r.bodyAsText()}" }
        return r.body()
    }

    suspend fun newDevice(name: String, kind: DeviceKind): TestDevice {
        val s = createAccount(name, kind)
        val token = s.token!!
        return TestDevice(s.deviceId, client { token })
    }
}

/** A registered PC and phone that are already paired: (pc, phone). */
suspend fun ClientTestScope.pairedDevices(): Pair<TestDevice, TestDevice> {
    val pc = newDevice("DESKTOP-4F2K", DeviceKind.PC)
    val phone = newDevice("Pixel 8", DeviceKind.PHONE)
    val claim = phone.api.claimPairingCode(pc.api.createPairingCode().code)
    pc.api.acceptPairing(claim.pairingId)
    return pc to phone
}

suspend fun ClientTestScope.awaitHubConnected(deviceId: String) {
    withTimeout(5_000) { while (!deps.hub.isConnected(deviceId)) delay(10) }
}

fun fakeWsTest(block: suspend (RelayClient) -> Unit) = testApplication {
    application {
        install(WebSockets)
        routing {
            webSocket("/v1/ws") {
                send(Frame.Text("""{"type":"future_thing"}"""))
                send(Frame.Text("""{"type":"unpaired","deviceId":"x"}"""))
                close()
            }
        }
    }
    val http = createClient { installMjolnirDefaults() }
    RelayClient(http, "http://localhost", "1.0.0", reconnectDelayMs = { 10L }) { "t" }.use { block(it) }
}

fun heartbeatOnlyWsTest(block: suspend (RelayClient) -> Unit) = testApplication {
    application {
        install(WebSockets)
        routing {
            webSocket("/v1/ws") {
                while (true) { send(Frame.Text("""{"type":"heartbeat"}""")); delay(50) }
            }
        }
    }
    val http = createClient { installMjolnirDefaults() }
    RelayClient(http, "http://localhost", "1.0.0", reconnectDelayMs = { 10L }, idleTimeoutMs = 200) { "t" }.use { block(it) }
}

fun silentWsTest(block: suspend (RelayClient) -> Unit) = testApplication {
    application {
        install(WebSockets)
        routing {
            webSocket("/v1/ws") {
                send(Frame.Text("""{"type":"unpaired","deviceId":"x"}"""))
                awaitCancellation()
            }
        }
    }
    val http = createClient { installMjolnirDefaults() }
    RelayClient(http, "http://localhost", "1.0.0", reconnectDelayMs = { 10L }, idleTimeoutMs = 200) { "t" }.use { block(it) }
}

fun clientTest(
    // Pinned to the clients' "1.0.0": CI builds the relay with a real 1.0.N, which would push UpdateAvailable to them.
    deps: RelayDeps = RelayDeps(store = Store("jdbc:sqlite::memory:"), version = "1.0.0"),
    block: suspend ClientTestScope.() -> Unit,
) = testApplication {
    application { relayModule(deps) }
    coroutineScope { ClientTestScope(this@testApplication, deps, this).block() }
}

suspend fun assertKind(kind: RelayErrorKind, block: suspend () -> Unit) {
    try {
        block()
    } catch (e: RelayException) {
        assertEquals(kind, e.kind, "unexpected error kind (${e.message})")
        return
    }
    fail("expected RelayException of kind $kind")
}
