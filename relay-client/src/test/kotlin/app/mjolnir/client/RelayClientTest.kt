package app.mjolnir.client

import app.mjolnir.protocol.APP_VERSION_HEADER
import app.mjolnir.protocol.PROTOCOL_HEADER
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.Tab
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RelayClientTest {
    @Test fun phoneThrowsToPcRoundTrip() = clientTest {
        val (pc, phone) = pairedDevices() // one person's two devices
        phone.api.send(pc.id, listOf(Tab("https://a.com", "A")))
        val d = pc.api.inbox().single(); assertEquals("Pixel 8", d.from.name)
        pc.api.ack(d.id); assertTrue(pc.api.inbox().isEmpty())
        // Device pairing codes are gone.
        assertEquals("pairing_removed", runCatching { pc.api.createPairingCode() }.exceptionOrNull()?.message)
    }

    @Test fun mapsHttpErrorsToKinds() = clientTest {
        val phone = newDevice("P", DeviceKind.PHONE); val pc = newDevice("C", DeviceKind.PC)
        assertKind(RelayErrorKind.UNAUTHORIZED) { anonymousApi.me() }
        assertKind(RelayErrorKind.NOT_PAIRED) { phone.api.send(pc.id, listOf(Tab("https://a.com"))) }
        assertKind(RelayErrorKind.NOT_FOUND) { phone.api.renameSpace("nope", "X") }
        // Codes are claimed no more: every claim is expired (410 reads as INVALID, with the relay's code).
        val e = runCatching { phone.api.claimPairingCode("ZZZZZZ") }.exceptionOrNull() as RelayException
        assertEquals(RelayErrorKind.INVALID, e.kind); assertEquals("invite_expired", e.message)
    }

    @Test fun chatFileRequestPointsAtTheRelayWithTheBearer() {
        var token: String? = "tok-9"
        val client = RelayClient.create("https://relay.example/", "1.0.0") { token }
        client.use {
            assertEquals(
                FileRequest("https://relay.example/v1/files/f1", mapOf(APP_VERSION_HEADER to "1.0.0", PROTOCOL_HEADER to "4", "Authorization" to "Bearer tok-9")),
                it.chatFileRequest("f1"),
            )
            token = null // read live: no token, no bearer; the app's version and protocol still go
            assertEquals(
                FileRequest("https://relay.example/v1/files/f1", mapOf(APP_VERSION_HEADER to "1.0.0", PROTOCOL_HEADER to "4")),
                it.chatFileRequest("f1"),
            )
        }
    }

    @Test fun unreachableRelayIsNetworkError() = runTest {
        assertKind(RelayErrorKind.NETWORK) { RelayClient.create("http://127.0.0.1:1", "1.0.0") { null }.register("x", DeviceKind.PC) }
    }
}
