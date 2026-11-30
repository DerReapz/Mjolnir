package app.mjolnir.client

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class RelayModeTest {
    private val json = headersOf(HttpHeaders.ContentType, "application/json")
    private val asked = mutableListOf<String>()

    private fun http(handler: MockRequestHandler) = HttpClient(MockEngine { asked += it.url.toString(); handler(it) })

    @Test fun noProtocolFieldIsDeviceMode() = runTest {
        // An old relay's /version: JSON with its version and no protocol. The one answer that says DEVICE.
        val old = http { respond("""{"version":"1.0.150"}""", headers = json) }
        assertEquals(RelayMode.DEVICE, probeRelayMode(old, "https://relay.example/", last = RelayMode.ACCOUNTS))
        assertEquals(listOf("https://relay.example/version"), asked)
        val older = http { respond("""{"version":"1.0.100","protocol":1}""", headers = json) }
        assertEquals(RelayMode.DEVICE, probeRelayMode(older, "https://relay.example", last = RelayMode.ACCOUNTS))
    }

    @Test fun protocol2IsAccounts() = runTest {
        val relay = http { respond("""{"version":"1.0.200","protocol":2}""", headers = json) }
        assertEquals(RelayMode.ACCOUNTS, probeRelayMode(relay, "https://relay.example"))
        val newer = http { respond("""{"version":"1.0.300","protocol":3}""", headers = json) }
        val servers = probeRelayMode(newer, "https://relay.example")
        assertEquals(RelayMode.SERVERS, servers, "protocol 3 adds servers")
        assertTrue(servers.hasAccounts, "a later protocol still has accounts")
    }

    @Test fun unreachableKeepsLastMode() = runTest {
        val down = http { throw IOException("connection refused") }
        assertEquals(RelayMode.ACCOUNTS, probeRelayMode(down, "https://relay.example", last = RelayMode.ACCOUNTS))
        assertEquals(RelayMode.DEVICE, probeRelayMode(down, "https://relay.example", last = RelayMode.DEVICE))
    }

    @Test fun answersThatAreNotTheRelaysVersionKeepLastMode() = runTest {
        val answers = listOf(
            http { respond("<html>Sign in to the Wi-Fi</html>", headers = headersOf(HttpHeaders.ContentType, "text/html")) }, // captive portal
            http { respond("ok") },
            http { respond("", HttpStatusCode.NotFound) }, // a proxy's page while the relay restarts
            http { respond("", HttpStatusCode.ProxyAuthenticationRequired) },
            http { respond("", HttpStatusCode.Forbidden) },
            http { respond("", HttpStatusCode.TooManyRequests) },
            http { respond("", HttpStatusCode.BadGateway) },
            http { respond("""{"status":"ok"}""", headers = json) }, // JSON, but not a relay's version
            http { respond("""{"version":"1.0.150","protocol":"two"}""", headers = json) },
        )
        for (answer in answers) {
            assertEquals(RelayMode.ACCOUNTS, probeRelayMode(answer, "https://relay.example", last = RelayMode.ACCOUNTS))
            assertEquals(RelayMode.DEVICE, probeRelayMode(answer, "https://relay.example", last = RelayMode.DEVICE))
        }
    }

    @Test fun relayClientProbesTheRealRelay() = clientTest {
        assertEquals(RelayMode.FRIENDS, anonymousApi.relayMode(RelayMode.DEVICE))
    }
}
