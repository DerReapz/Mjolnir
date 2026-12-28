package app.mjolnir.server

import app.mjolnir.protocol.Account
import app.mjolnir.protocol.ErrorResponse
import app.mjolnir.protocol.RegisterResponse
import app.mjolnir.protocol.RelayUpdateState
import app.mjolnir.protocol.RelayUpdateStatus
import app.mjolnir.protocol.RenameAccountRequest
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.sun.net.httpserver.HttpServer
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

private const val SECRET = "a-long-random-secret-0123456789"

/** The relay admin asks for the relay's own update; the relay passes it on to Watchtower. */
class RelayUpdateTest {
    private class FakeUpdater : RelayUpdater {
        val calls = AtomicInteger()
        @Volatile var answer = CompletableDeferred<RelayUpdateState>()
        override suspend fun update(): RelayUpdateState { calls.incrementAndGet(); return answer.await() }
    }

    private val updater = FakeUpdater()

    private suspend fun RelayTestScope.start(token: String?): HttpResponse =
        client.post("/v1/relay/update") { token?.let { bearerAuth(it) } }

    private suspend fun RelayTestScope.status(token: String?): HttpResponse =
        client.get("/v1/relay/update") { token?.let { bearerAuth(it) } }

    private suspend fun RelayTestScope.settled(token: String): RelayUpdateStatus = withTimeout(5_000) {
        var s = status(token).body<RelayUpdateStatus>()
        while (s.state == RelayUpdateState.RUNNING) { delay(10); s = status(token).body() }
        s
    }

    private suspend fun RelayTestScope.me(token: String): Account = client.get("/v1/accounts/me") { bearerAuth(token) }.body()

    @Test fun theAdminStartsAnUpdateAndReadsItsOutcome() = relayTest(version = "1.0.7", relayUpdates = RelayUpdates("boss", updater)) {
        val admin = createAccount("boss").token!!
        assertEquals(RelayUpdateStatus(RelayUpdateState.IDLE, "1.0.7"), status(admin).body())
        val started = start(admin)
        assertEquals(HttpStatusCode.Accepted, started.status)
        assertEquals(RelayUpdateStatus(RelayUpdateState.RUNNING, "1.0.7"), started.body())
        assertEquals(RelayUpdateState.RUNNING, status(admin).body<RelayUpdateStatus>().state)
        updater.answer.complete(RelayUpdateState.UP_TO_DATE)
        assertEquals(RelayUpdateStatus(RelayUpdateState.UP_TO_DATE, "1.0.7"), settled(admin))
    }

    @Test fun aSecondRequestJoinsTheRunningOneAndALaterOneRunsAgain() = relayTest(relayUpdates = RelayUpdates("boss", updater)) {
        val admin = createAccount("boss").token!!
        start(admin)
        assertEquals(HttpStatusCode.Accepted, start(admin).status)
        updater.answer.complete(RelayUpdateState.FAILED)
        assertEquals(RelayUpdateState.FAILED, settled(admin).state)
        assertEquals(1, updater.calls.get())
        updater.answer = CompletableDeferred(RelayUpdateState.UP_TO_DATE)
        start(admin)
        assertEquals(RelayUpdateState.UP_TO_DATE, settled(admin).state)
        assertEquals(2, updater.calls.get())
    }

    @Test fun anUpdaterThatThrowsIsAFailedUpdate() = relayTest(relayUpdates = RelayUpdates("boss", object : RelayUpdater {
        override suspend fun update(): RelayUpdateState = error("no")
    })) {
        val admin = createAccount("boss").token!!
        start(admin)
        assertEquals(RelayUpdateState.FAILED, settled(admin).state)
    }

    @Test fun nobodyElseMayAskOrLook() = relayTest(relayUpdates = RelayUpdates("boss", updater)) {
        createAccount("boss")
        val other = createAccount("other") // the admin of a server of their own: still not the relay's
        store.createSpace(other.account.id, "Mine", clock.now)
        for (r in listOf(start(other.token), status(other.token))) {
            assertEquals(HttpStatusCode.NotFound, r.status)
            assertEquals("not_found", r.body<ErrorResponse>().error)
        }
        assertEquals(HttpStatusCode.Unauthorized, start(null).status)
        assertEquals(HttpStatusCode.Unauthorized, status(null).status)
        val (_, guest) = guestOf(RegisterResponse(other.deviceId, other.token!!))
        assertEquals(HttpStatusCode.Forbidden, start(guest.token).status)
        assertEquals(0, updater.calls.get())
    }

    @Test fun aRelayWithoutItAnswersNotFoundToEveryone() = relayTest {
        val admin = createAccount("boss").token!!
        assertEquals(HttpStatusCode.NotFound, start(admin).status)
        assertEquals("not_found", status(admin).body<ErrorResponse>().error)
        assertFalse(me(admin).relayAdmin)
    }

    @Test fun theAccountSaysWhoTheAdminIsWhateverTheCase() = relayTest(relayUpdates = RelayUpdates("Boss", updater)) {
        val admin = createAccount("boss")
        assertTrue(admin.account.relayAdmin)
        assertTrue(signInResponse("boss").body<app.mjolnir.protocol.SessionResponse>().account.relayAdmin)
        assertTrue(me(admin.token!!).relayAdmin)
        val renamed = client.patch("/v1/accounts/me") {
            bearerAuth(admin.token!!); contentType(ContentType.Application.Json); setBody(RenameAccountRequest("The boss"))
        }.body<Account>()
        assertTrue(renamed.relayAdmin)
        // A display name is free text: it makes nobody the admin.
        val other = createAccount("other", displayName = "Boss2")
        assertFalse(other.account.relayAdmin)
        assertFalse(me(other.token!!).relayAdmin)
    }

    @Test fun sixUpdatesAnHour() = relayTest(relayUpdates = RelayUpdates("boss", updater)) {
        val admin = createAccount("boss").token!!
        repeat(6) { assertEquals(HttpStatusCode.Accepted, start(admin).status) }
        assertEquals(HttpStatusCode.TooManyRequests, start(admin).status)
        assertEquals(HttpStatusCode.OK, status(admin).status) // looking is not limited
    }

    // ---- The settings ----

    @Test fun itTakesAllThreeSettings() {
        val all = mapOf("MJOLNIR_ADMIN" to "boss", "MJOLNIR_UPDATER_URL" to "http://watchtower:8080", "MJOLNIR_UPDATER_TOKEN" to SECRET)
        assertEquals("boss", relayUpdatesFrom(all::get)?.adminUsername)
        for (k in all.keys) {
            assertNull(relayUpdatesFrom((all - k)::get), k)
            assertNull(relayUpdatesFrom((all + (k to " "))::get), k)
        }
        assertNull(relayUpdatesFrom { null })
    }

    // ---- Watchtower ----

    private data class Seen(val method: String, val uri: String, val auth: String?)

    /** Asks a stand-in that answers as Watchtower 1.26.0 did; [status] 0 never answers. */
    private fun ask(status: Int, body: String, timeoutMs: Long = 5_000, path: String = ""): Pair<RelayUpdateState, List<Seen>> {
        val seen = CopyOnWriteArrayList<Seen>()
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.createContext("/") { x ->
            seen += Seen(x.requestMethod, x.requestURI.toString(), x.requestHeaders.getFirst("Authorization"))
            if (status != 0) {
                x.sendResponseHeaders(status, body.toByteArray().size.toLong())
                x.responseBody.use { it.write(body.toByteArray()) }
            }
        }
        http.start()
        try {
            return runBlocking { WatchtowerUpdater("http://127.0.0.1:${http.address.port}$path", SECRET, timeoutMs).update() } to seen
        } finally {
            http.stop(0)
        }
    }

    private fun summary(scanned: Int = 1, updated: Int = 0, failed: Int = 0, skipped: Int = 0, stale: Int = 0, more: String = "") =
        """{"timestamp":"2026-12-28T19:26:34Z","api_version":"v1","timing":{"duration":"207ms","duration_ms":207},"summary":{"scanned":$scanned,"updated":$updated,"failed":$failed,"restarted":0,"skipped":$skipped,"stale":$stale$more}}"""

    @Test fun itAsksForTheRelaysContainerOnlyWithTheToken() {
        val (state, seen) = ask(200, summary())
        assertEquals(RelayUpdateState.UP_TO_DATE, state)
        assertEquals(listOf(Seen("POST", "/v1/update?container=mjolnir-relay", "Bearer $SECRET")), seen)
        assertEquals("/v1/update?container=mjolnir-relay", ask(200, summary(), path = "/").second.single().uri)
    }

    @Test fun anythingButACleanLookIsAFailure() {
        assertEquals(RelayUpdateState.FAILED, ask(200, summary(failed = 1)).first)
        assertEquals(RelayUpdateState.FAILED, ask(200, summary(scanned = 0)).first, "no container of that name")
        assertEquals(RelayUpdateState.FAILED, ask(200, summary(scanned = 0, skipped = 1)).first, "found a new image but could not use it")
        assertEquals(RelayUpdateState.FAILED, ask(200, summary(stale = 1)).first)
        assertEquals(RelayUpdateState.FAILED, ask(200, summary(more = ""","scan_failed":true""")).first)
        assertEquals(RelayUpdateState.FAILED, ask(200, summary(updated = 1)).first, "replaced a container, yet this relay still runs")
        assertEquals(RelayUpdateState.FAILED, ask(200, "not json").first)
        assertEquals(RelayUpdateState.FAILED, ask(401, """{"title":"Unauthorized","status":401}""").first)
        assertEquals(RelayUpdateState.FAILED, ask(503, "").first)
        assertEquals(RelayUpdateState.FAILED, ask(0, "", timeoutMs = 300).first, "no answer in time")
        runBlocking {
            assertEquals(RelayUpdateState.FAILED, WatchtowerUpdater("http://127.0.0.1:1", SECRET).update())
            assertEquals(RelayUpdateState.FAILED, WatchtowerUpdater("not a url", SECRET).update())
        }
    }

    @Test fun theSecretIsNeverLoggedOrAnswered() {
        val log = LoggerFactory.getLogger("app.mjolnir.server.RelayUpdate") as Logger
        val capture = ListAppender<ILoggingEvent>().apply { start() }
        log.addAppender(capture)
        try {
            ask(401, "Bearer $SECRET"); ask(200, SECRET)
            runBlocking { WatchtowerUpdater("not a url", SECRET).update(); WatchtowerUpdater("http://127.0.0.1:1", SECRET).update() }
            relayUpdatesFrom(mapOf("MJOLNIR_UPDATER_TOKEN" to SECRET)::get)
        } finally {
            log.detachAppender(capture)
        }
        assertEquals(5, capture.list.size, "each failure is logged")
        assertFalse(capture.list.any { it.formattedMessage.contains(SECRET) || it.throwableProxy != null })
        relayTest(relayUpdates = RelayUpdates("boss", WatchtowerUpdater("http://127.0.0.1:1", SECRET))) {
            val admin = createAccount("boss").token!!
            assertFalse(start(admin).bodyAsText().contains(SECRET))
            settled(admin)
            assertFalse(status(admin).bodyAsText().contains(SECRET))
        }
    }
}
