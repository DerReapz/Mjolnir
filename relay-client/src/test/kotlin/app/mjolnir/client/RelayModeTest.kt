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
import kotlinx.coroutines.test.runTest

class RelayModeTest {
    private val json = headersOf(HttpHeaders.ContentType, "application/json")
    private val asked = mutableListOf<String>()

    private fun http(handler: MockRequestHandler) = HttpClient(MockEngine { asked += it.url.toString(); handler(it) })

    @Test fun noProtocolFieldIsDeviceMode() = runTest {
        val old = http { respond("""{"version":"1.0.150"}""", headers = json) }
        assertEquals(RelayMode.DEVICE, probeRelayMode(old, "https://relay.example/", last = RelayMode.ACCOUNTS))
        assertEquals(listOf("https://relay.example/version"), asked)
        // Unparsable: not a number, not JSON at all, or a relay with no /version (its 404).
        val odd = http { respond("""{"version":"1.0.150","protocol":"two"}""", headers = json) }
        assertEquals(RelayMode.DEVICE, probeRelayMode(odd, "https://relay.example", last = RelayMode.ACCOUNTS))
        val text = http { respond("ok") }
        assertEquals(RelayMode.DEVICE, probeRelayMode(text, "https://relay.example", last = RelayMode.ACCOUNTS))
        val none = http { respond("", HttpStatusCode.NotFound) }
        assertEquals(RelayMode.DEVICE, probeRelayMode(none, "https://relay.example", last = RelayMode.ACCOUNTS))
    }

    @Test fun protocol2IsAccounts() = runTest {
        val relay = http { respond("""{"version":"1.0.200","protocol":2}""", headers = json) }
        assertEquals(RelayMode.ACCOUNTS, probeRelayMode(relay, "https://relay.example"))
        val newer = http { respond("""{"version":"1.0.300","protocol":3}""", headers = json) }
        assertEquals(RelayMode.ACCOUNTS, probeRelayMode(newer, "https://relay.example"))
        val older = http { respond("""{"version":"1.0.100","protocol":1}""", headers = json) }
        assertEquals(RelayMode.DEVICE, probeRelayMode(older, "https://relay.example", last = RelayMode.ACCOUNTS))
    }

    @Test fun unreachableKeepsLastMode() = runTest {
        val down = http { throw IOException("connection refused") }
        assertEquals(RelayMode.ACCOUNTS, probeRelayMode(down, "https://relay.example", last = RelayMode.ACCOUNTS))
        assertEquals(RelayMode.DEVICE, probeRelayMode(down, "https://relay.example", last = RelayMode.DEVICE))
        // A relay that is up but failing (or a proxy in front of a stopped one) says nothing about its mode either.
        val failing = http { respond("", HttpStatusCode.BadGateway) }
        assertEquals(RelayMode.ACCOUNTS, probeRelayMode(failing, "https://relay.example", last = RelayMode.ACCOUNTS))
    }

    @Test fun relayClientProbesTheRealRelay() = clientTest {
        assertEquals(RelayMode.ACCOUNTS, anonymousApi.relayMode())
    }
}
