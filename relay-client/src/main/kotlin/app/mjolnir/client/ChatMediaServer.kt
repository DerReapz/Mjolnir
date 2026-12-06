package app.mjolnir.client

import app.mjolnir.protocol.Attachment
import app.mjolnir.protocol.ByteRange
import app.mjolnir.protocol.parseByteRange
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking

/**
 * A tiny HTTP server on 127.0.0.1 that lets a video player (VLCJ or JavaFX on the PC, ExoPlayer on the phone) stream a
 * chat clip as if from a web server: [url] gives the clip's address, the player asks for byte ranges as it plays and
 * seeks, and each range is read through [cache] ([ChatMediaCache.readRange]): from disk when it is there, else fetched
 * from the relay and kept. So playback starts after the first chunk, a seek fetches only where it lands, and a replay
 * touches no network.
 *
 * Only the clips handed to [url] are served, under a random path secret, so another program on the device can't read
 * chat files through it. Every response closes its connection. [api] is read per request (null: no relay, answered 502).
 *
 * When [cache] is cleared for a sign-out or an account switch ([ChatMediaCache.clear]), the server forgets every clip it
 * was given and takes a new secret, so the old addresses stop working, and a response under way stops at its next part.
 * [forget] does the same on its own.
 */
class ChatMediaServer(
    private val cache: ChatMediaCache,
    private val api: () -> RelayApi?,
) : AutoCloseable {
    private val random = SecureRandom()
    @Volatile private var secret = newSecret()
    private val files = ConcurrentHashMap<String, Attachment>()
    /** The cache generation [files] and [secret] belong to; a [ChatMediaCache.clear] since makes them stale. */
    @Volatile private var generation = cache.generation
    private val forgetLock = Any()
    private val server = ServerSocket(0, 50, InetAddress.getByName(HOST))
    private val pool: ExecutorService = Executors.newCachedThreadPool { r -> Thread(r, "chat-media-server").apply { isDaemon = true } }

    /** The port it listens on (127.0.0.1 only). */
    val port: Int = server.localPort

    init {
        thread(name = "chat-media-server-accept", isDaemon = true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (e: IOException) { break }
                try {
                    pool.execute { socket.use { serve(it) } }
                } catch (e: Exception) {
                    socket.close() // closing down
                }
            }
        }
    }

    /** The address a player streams [att]'s file from while this server runs. */
    fun url(att: Attachment): String {
        require(att.fileId.isNotEmpty() && att.fileId.all { it.isLetterOrDigit() || it == '-' || it == '_' }) { "unexpected file id ${att.fileId}" }
        return synchronized(forgetLock) {
            sync()
            files[att.fileId] = att
            "http://$HOST:$port/$secret/${att.fileId}"
        }
    }

    /** Forgets every clip handed to [url] and takes a new secret, so no address given out so far works any more. */
    fun forget() = synchronized(forgetLock) {
        files.clear()
        secret = newSecret()
    }

    /** Forgets everything when the cache was cleared (a sign-out) since [files] were handed out. */
    private fun sync() = synchronized(forgetLock) {
        val now = cache.generation
        if (now != generation) {
            forget()
            generation = now
        }
    }

    private fun newSecret(): String = ByteArray(16).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }

    override fun close() {
        server.close()
        pool.shutdownNow()
    }

    private class Request(val method: String, val path: String, val headers: Map<String, String>)

    private fun serve(socket: Socket) {
        try {
            socket.soTimeout = READ_TIMEOUT_MS
            val req = readRequest(socket.getInputStream()) ?: return
            val out = socket.getOutputStream().buffered()
            if (req.method != "GET" && req.method != "HEAD") return respond(out, 405, "Method Not Allowed")
            val parts = req.path.substringBefore('?').trim('/').split('/')
            sync()
            val att = if (parts.size == 2 && parts[0] == secret) files[parts[1]] else null
            att ?: return respond(out, 404, "Not Found")
            stream(out, req, att)
        } catch (e: SocketException) {
            // the player hung up (a seek, a stop)
        } catch (e: IOException) {
            // likewise
        }
    }

    private fun stream(out: OutputStream, req: Request, att: Attachment) {
        val size = att.sizeBytes
        val range = parseByteRange(req.headers["range"], size)
        if (range == ByteRange.Unsatisfiable) return respond(out, 416, "Range Not Satisfiable", "Content-Range" to "bytes */$size")
        val (start, end) = (range as? ByteRange.Part)?.let { it.start to it.end } ?: (0L to size - 1)
        val partial = range is ByteRange.Part
        val head = buildList {
            add("Content-Type" to safeMime(att.mime))
            add("Accept-Ranges" to "bytes")
            if (partial) add("Content-Range" to "bytes $start-$end/$size")
        }
        val status = if (partial) 206 else 200
        val reason = if (partial) "Partial Content" else "OK"
        if (req.method == "HEAD" || size == 0L) return respond(out, status, reason, *head.toTypedArray(), length = end - start + 1)
        // The first part is read before answering, so a deleted clip or a missing relay gets a real status.
        val gen = cache.generation
        val relay = api() ?: return respond(out, 502, "Bad Gateway")
        var pos = start
        var next = try {
            read(relay, att, pos, minOf(end, pos + FIRST_WINDOW - 1))
        } catch (e: RelayException) {
            // A refused token (401) or device (403) is final, so the player stops at once rather than retrying for a while.
            return when (e.kind) {
                RelayErrorKind.NOT_FOUND -> respond(out, 404, "Not Found")
                RelayErrorKind.UNAUTHORIZED, RelayErrorKind.NOT_PAIRED -> respond(out, 403, "Forbidden")
                else -> respond(out, 502, "Bad Gateway")
            }
        }
        writeHead(out, status, reason, head, end - start + 1)
        while (true) {
            out.write(next)
            pos += next.size
            if (pos > end) break
            if (cache.generation != gen) break // signed out: not another byte with the old relay
            // Mid-stream a failure can only cut the response short; the player asks again from where it stopped.
            next = try { read(relay, att, pos, minOf(end, pos + WINDOW - 1)) } catch (e: RelayException) { break }
        }
        out.flush()
    }

    private fun read(relay: RelayApi, att: Attachment, from: Long, to: Long): ByteArray =
        runBlocking { cache.readRange(att, from, to, relay) }

    /** A response with no body; [length] is what the body would be (a HEAD's, or 0). */
    private fun respond(out: OutputStream, status: Int, reason: String, vararg headers: Pair<String, String>, length: Long = 0) {
        writeHead(out, status, reason, headers.toList(), length)
        out.flush()
    }

    private fun writeHead(out: OutputStream, status: Int, reason: String, headers: List<Pair<String, String>>, length: Long) {
        val text = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            headers.forEach { (k, v) -> append("$k: $v\r\n") }
            append("Content-Length: $length\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(text.toByteArray(Charsets.ISO_8859_1))
    }

    /** The request line and headers (names lowercased), or null for a connection that sent no request. */
    private fun readRequest(input: InputStream): Request? {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n") && !head.endsWith("\n\n")) {
            val b = input.read()
            if (b < 0) return null
            head.append(b.toChar())
            if (head.length > MAX_HEAD_BYTES) return null
        }
        val lines = head.lines().map { it.trimEnd('\r') }.filter { it.isNotEmpty() }
        val first = lines.firstOrNull()?.split(' ') ?: return null
        if (first.size < 2) return null
        val headers = lines.drop(1).mapNotNull { line ->
            val i = line.indexOf(':')
            if (i <= 0) null else line.substring(0, i).trim().lowercase() to line.substring(i + 1).trim()
        }.toMap()
        return Request(first[0].uppercase(), first[1], headers)
    }

    private companion object {
        /** A plain `type/subtype` (no parameters, no spaces, no line breaks): the only mime types put in a header. */
        val SAFE_MIME = Regex("[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+")

        /** The sender's [mime] when it is a plain `type/subtype`, else `application/octet-stream`: it is the sender's text. */
        fun safeMime(mime: String): String = if (SAFE_MIME.matches(mime)) mime else "application/octet-stream"

        const val HOST = "127.0.0.1"
        /** The first part read for a response: small, so playback starts quickly. */
        const val FIRST_WINDOW = 256L * 1024
        /** Each later part read and written. */
        const val WINDOW = 1024L * 1024
        const val MAX_HEAD_BYTES = 16 * 1024
        const val READ_TIMEOUT_MS = 30_000
    }
}
