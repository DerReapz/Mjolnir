package app.mjolnir.client

import app.mjolnir.protocol.Attachment
import app.mjolnir.protocol.AttachmentKind
import app.mjolnir.protocol.DeviceKind
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.net.URI
import java.net.http.HttpClient as JdkHttp
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Item 2 on the client: reading parts of a chat clip from the relay, and the local media server players stream from. */
class ChatStreamingTest {
    @Test fun chatFileRangeReadsAnyPartFromTheRelay() = clientTest {
        val admin = newDevice("Admin", DeviceKind.PC)
        val ann = newDevice("Ann", DeviceKind.PHONE)
        val stranger = newDevice("Stranger", DeviceKind.PHONE)
        val space = admin.api.createSpace("Crew")
        joinSpace(admin, space.id, ann)
        val general = admin.api.chats(space.id).single { it.name == "general" }
        val bytes = Random(7).nextBytes(5_000)
        val ref = uploadResumable(admin.api, LocalUpload("mem", "clip.mp4", "video/mp4", bytes.size.toLong()),
            { off -> bytes.inputStream().apply { skip(off) } }, {}, chunkBytes = 1_048_576)
        admin.api.postMessage(general.id, null, attachments = listOf(Attachment(ref.id, AttachmentKind.VIDEO, "clip.mp4", 5_000, "video/mp4")))
        assertContentEquals(bytes.copyOfRange(100, 200), ann.api.chatFileRange(ref.id, 100, 199))
        assertContentEquals(bytes.copyOfRange(4_990, 5_000), ann.api.chatFileRange(ref.id, 4_990, 4_999))
        assertContentEquals(bytes.copyOfRange(0, 1), ann.api.chatFileRange(ref.id, 0, 0))
        assertKind(RelayErrorKind.NOT_FOUND) { stranger.api.chatFileRange(ref.id, 0, 9) }
        // Through the cache: the bytes land on disk and the second read stays local.
        val cache = ChatMediaCache(createTempDirectory("stream").toFile(), chunkBytes = 1_024)
        val att = Attachment(ref.id, AttachmentKind.VIDEO, "clip.mp4", 5_000, "video/mp4")
        assertContentEquals(bytes.copyOfRange(1_000, 3_000), cache.readRange(att, 1_000, 2_999, ann.api))
        assertEquals(3_072L, cache.cachedBytes(ref.id)) // chunks 0..2 (bytes 0..3071)
    }

    @Test fun anOlderRelayThatIgnoresTheRangeStillWorks() = kotlinx.coroutines.test.runTest {
        // A relay from before ranges answers bytes=a-b with the whole file (200): the client skips to what it asked for.
        val whole = ByteArray(100) { it.toByte() }
        val seen = mutableListOf<String?>()
        val http = HttpClient(MockEngine { req ->
            seen += req.headers[HttpHeaders.Range]
            respond(whole, HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, "100"))
        })
        val api = RelayClient(http, "http://relay.test", "1.0.0") { "tok" }
        assertContentEquals(whole.copyOfRange(40, 50), api.chatFileRange("f1", 40, 49))
        assertEquals(listOf<String?>("bytes=40-49"), seen)
        // And one that answers a different part than asked is refused rather than cached wrongly.
        val wrong = RelayClient(HttpClient(MockEngine {
            respond(ByteArray(10), HttpStatusCode.PartialContent, headersOf(HttpHeaders.ContentRange, "bytes 0-9/100"))
        }), "http://relay.test", "1.0.0") { "tok" }
        assertKind(RelayErrorKind.NETWORK) { wrong.chatFileRange("f1", 40, 49) }
    }

    /** A plain HTTP client, as a player is: no proxy, every header visible. */
    private val jdk = JdkHttp.newBuilder().proxy(JdkHttp.Builder.NO_PROXY).build()

    private fun get(url: String, range: String? = null, method: String = "GET"): HttpResponse<ByteArray> =
        jdk.send(HttpRequest.newBuilder(URI(url)).method(method, HttpRequest.BodyPublishers.noBody()).apply { range?.let { header("Range", it) } }.build(),
            HttpResponse.BodyHandlers.ofByteArray())

    @Test fun localServerStreamsRangesAndFillsTheCache() {
        val api = FakeRelayApi()
        val bytes = Random(3).nextBytes(3_000)
        api.blobs["v1"] = bytes
        val att = Attachment("v1", AttachmentKind.VIDEO, "clip.mp4", 3_000, "video/mp4")
        val cache = ChatMediaCache(createTempDirectory("served").toFile(), chunkBytes = 512)
        ChatMediaServer(cache) { api }.use { server ->
            val url = server.url(att)
            assertTrue(url.startsWith("http://127.0.0.1:"), url)
            // A player's first request: from the start, open-ended.
            val first = get(url, "bytes=0-")
            assertEquals(206, first.statusCode())
            assertEquals("bytes 0-2999/3000", first.headers().firstValue("Content-Range").orElse(null))
            assertEquals("video/mp4", first.headers().firstValue("Content-Type").orElse(null))
            assertEquals("bytes", first.headers().firstValue("Accept-Ranges").orElse(null))
            assertContentEquals(bytes, first.body())
            val fetched = api.chatRanges.size
            assertTrue(cache.isCached("v1"))
            // A seek, a suffix, a whole read and a HEAD: all local now.
            val seek = get(url, "bytes=1000-1499")
            assertEquals(206, seek.statusCode())
            assertContentEquals(bytes.copyOfRange(1_000, 1_500), seek.body())
            assertContentEquals(bytes.copyOfRange(2_900, 3_000), get(url, "bytes=-100").body())
            val whole = get(url)
            assertEquals(200, whole.statusCode())
            assertContentEquals(bytes, whole.body())
            val head = get(url, method = "HEAD")
            assertEquals(200, head.statusCode())
            assertEquals("3000", head.headers().firstValue("Content-Length").orElse(null))
            assertEquals(0, head.body().size)
            assertEquals(fetched, api.chatRanges.size)
            // Out of the file: 416.
            val past = get(url, "bytes=3000-")
            assertEquals(416, past.statusCode())
            assertEquals("bytes */3000", past.headers().firstValue("Content-Range").orElse(null))
        }
    }

    @Test fun localServerSeeksWithoutFetchingTheRest() {
        val api = FakeRelayApi()
        val bytes = Random(4).nextBytes(10_000)
        api.blobs["big"] = bytes
        val att = Attachment("big", AttachmentKind.VIDEO, "big.mp4", 10_000, "video/mp4")
        val cache = ChatMediaCache(createTempDirectory("seek").toFile(), chunkBytes = 1_000)
        ChatMediaServer(cache) { api }.use { server ->
            val r = get(server.url(att), "bytes=7000-7099")
            assertContentEquals(bytes.copyOfRange(7_000, 7_100), r.body())
            assertEquals(listOf(Triple("big", 7_000L, 7_999L)), api.chatRanges) // one chunk, not the clip
            assertEquals(1_000L, cache.cachedBytes("big"))
        }
    }

    @Test fun localServerRefusesWhatItWasNotGiven() {
        val api = FakeRelayApi()
        api.blobs["v1"] = ByteArray(10)
        val cache = ChatMediaCache(createTempDirectory("refuse").toFile())
        ChatMediaServer(cache) { api }.use { server ->
            val url = server.url(Attachment("v1", AttachmentKind.VIDEO, "a.mp4", 10, "video/mp4"))
            // Another file id, or the right one without the server's secret path: 404, and the relay is never asked.
            assertEquals(404, get(url.replace("/v1", "/v2")).statusCode())
            assertEquals(404, get(url.substringBeforeLast('/').substringBeforeLast('/') + "/v1").statusCode())
            assertTrue(api.chatRanges.isEmpty())
            // Deleted on the relay meanwhile: 404 too. No relay: 502.
            api.blobs.clear()
            assertEquals(404, get(url).statusCode())
            ChatMediaServer(cache) { null }.use { offline ->
                assertEquals(502, get(offline.url(Attachment("v9", AttachmentKind.VIDEO, "a.mp4", 10, "video/mp4"))).statusCode())
            }
            assertEquals(200, get(server.url(Attachment("e", AttachmentKind.VIDEO, "e.mp4", 0, "video/mp4"))).statusCode())
        }
    }

    @Test fun localServerForgetsEveryClipWhenTheCacheIsClearedForSignOut() {
        val api = FakeRelayApi()
        api.blobs["v1"] = ByteArray(10) { it.toByte() }
        val att = Attachment("v1", AttachmentKind.VIDEO, "a.mp4", 10, "video/mp4")
        val cache = ChatMediaCache(createTempDirectory("forget").toFile())
        ChatMediaServer(cache) { api }.use { server ->
            val url = server.url(att)
            assertEquals(200, get(url).statusCode())
            val asked = api.chatRanges.size
            cache.clear() // sign-out or account switch
            // The old address is dead, and the relay isn't asked for it.
            assertEquals(404, get(url).statusCode())
            assertEquals(asked, api.chatRanges.size)
            // The next person's clips get a fresh address (a new secret), which works.
            val again = server.url(att)
            assertTrue(again != url, again)
            assertEquals(200, get(again).statusCode())
            assertEquals(404, get(url).statusCode())
            // forget() does the same on its own.
            server.forget()
            assertEquals(404, get(again).statusCode())
        }
    }

    @Test fun signOutCutsAStreamShortAndKeepsNothingItFetched() {
        val api = FakeRelayApi()
        val size = 600 * 1024
        api.blobs["v1"] = Random(5).nextBytes(size)
        val att = Attachment("v1", AttachmentKind.VIDEO, "a.mp4", size.toLong(), "video/mp4")
        val dir = createTempDirectory("cut").toFile()
        val cache = ChatMediaCache(dir, chunkBytes = 64 * 1024)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val waiting = java.util.concurrent.CountDownLatch(1)
        // The first window comes at once; the next waits on the wire until the person has signed out.
        val slow = object : RelayApi by api {
            override suspend fun chatFileRange(fileId: String, from: Long, to: Long): ByteArray {
                if (from > 0) { waiting.countDown(); gate.await() }
                return api.chatFileRange(fileId, from, to)
            }
        }
        ChatMediaServer(cache) { slow }.use { server ->
            val response = jdk.sendAsync(HttpRequest.newBuilder(URI(server.url(att))).build(), HttpResponse.BodyHandlers.ofByteArray())
            assertTrue(waiting.await(10, java.util.concurrent.TimeUnit.SECONDS))
            cache.clear()
            gate.complete(Unit)
            val body = runCatching { response.get(10, java.util.concurrent.TimeUnit.SECONDS).body() }.getOrNull()
            assertTrue(body == null || body.size < size, "the stream was cut short, not finished: ${body?.size}")
            assertTrue(dir.listFiles()!!.isEmpty(), dir.listFiles()!!.map { it.name }.toString())
            assertEquals(1, api.chatRanges.count { it.second > 0 }, "no window after the sign-out")
        }
    }

    @Test fun localServerPassesARefusedTokenThroughAs403SoThePlayerStopsAtOnce() {
        val api = FakeRelayApi()
        api.blobs["v1"] = ByteArray(10)
        val att = Attachment("v1", AttachmentKind.VIDEO, "a.mp4", 10, "video/mp4")
        ChatMediaServer(ChatMediaCache(createTempDirectory("auth").toFile())) { api }.use { server ->
            val url = server.url(att)
            api.failAllWith = RelayException(RelayErrorKind.UNAUTHORIZED, "unauthorized") // a revoked token (401)
            assertEquals(403, get(url).statusCode())
            api.failAllWith = RelayException(RelayErrorKind.NOT_PAIRED, "HTTP 403")
            assertEquals(403, get(url).statusCode())
            api.failAllWith = RelayException(RelayErrorKind.NOT_FOUND, "not_found")
            assertEquals(404, get(url).statusCode())
            api.failAllWith = RelayException(RelayErrorKind.SERVER, "HTTP 500")
            assertEquals(502, get(url).statusCode())
        }
    }

    @Test fun aSendersMimeTypeIsSanitisedBeforeItBecomesAHeader() {
        val api = FakeRelayApi()
        api.blobs["v1"] = ByteArray(10)
        ChatMediaServer(ChatMediaCache(createTempDirectory("mime").toFile())) { api }.use { server ->
            fun typeOf(mime: String) = get(server.url(Attachment("v1", AttachmentKind.VIDEO, "a.mp4", 10, mime)))
            val evil = typeOf("video/mp4\r\nX-Injected: yes\r\n\r\nfake")
            assertEquals("application/octet-stream", evil.headers().firstValue("Content-Type").orElse(null))
            assertTrue(evil.headers().firstValue("X-Injected").isEmpty)
            assertEquals(10, evil.body().size)
            assertEquals("video/quicktime", typeOf("video/quicktime").headers().firstValue("Content-Type").orElse(null))
            assertEquals("application/octet-stream", typeOf("").headers().firstValue("Content-Type").orElse(null))
            assertEquals("application/octet-stream", typeOf("video mp4").headers().firstValue("Content-Type").orElse(null))
        }
    }
}
