package app.mjolnir.server

import app.mjolnir.protocol.CreateUploadRequest
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.FileRef
import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.topFolder
import app.mjolnir.protocol.ErrorResponse
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.UploadStatus
import app.mjolnir.protocol.safeRelativePath
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.AuthenticationStrategy
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.RandomAccessFile
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

private val CONTENT_RANGE = Regex("""^bytes (\d{1,18})-(\d{1,18})/(\d{1,18})$""")
private val BYTE_RANGE = Regex("""^bytes=(\d{0,18})-(\d{0,18})$""")

/** Files never change once uploaded, so a client may keep what it fetched for a year without asking again. */
const val FILE_CACHE_CONTROL = "private, max-age=31536000, immutable"

/** What a `Range` header asks of a file: all of it, bytes [start]..[end] (inclusive), or nothing it has. */
sealed interface ByteRange {
    data object Whole : ByteRange
    data class Part(val start: Long, val end: Long) : ByteRange
    data object Unsatisfiable : ByteRange
}

/**
 * Reads one `Range` header against a file of [size] bytes: `bytes=a-b` (b clipped to the file), `bytes=a-` and the
 * suffix `bytes=-n` (the last n bytes; the whole file when n is larger). A start at or past the end, or `bytes=-0`, is
 * [ByteRange.Unsatisfiable]. Anything else (no header, another unit, several ranges, b before a) is ignored as RFC 9110
 * allows: [ByteRange.Whole].
 */
fun parseByteRange(header: String?, size: Long): ByteRange {
    val m = header?.trim()?.let { BYTE_RANGE.matchEntire(it) } ?: return ByteRange.Whole
    val (a, b) = m.destructured
    return when {
        a.isEmpty() && b.isEmpty() -> ByteRange.Whole
        a.isEmpty() -> {
            val n = b.toLong()
            if (n == 0L || size == 0L) ByteRange.Unsatisfiable else ByteRange.Part(maxOf(0L, size - n), size - 1)
        }
        else -> {
            val start = a.toLong()
            val last = if (b.isEmpty()) null else b.toLong()
            when {
                last != null && last < start -> ByteRange.Whole
                start >= size -> ByteRange.Unsatisfiable
                else -> ByteRange.Part(start, minOf(last ?: (size - 1), size - 1))
            }
        }
    }
}

/** Whether an `If-None-Match` header matches [etag] (`*`, or one of its tags, compared weakly as RFC 9110 says). */
fun ifNoneMatchHits(header: String?, etag: String): Boolean {
    if (header == null) return false
    fun bare(t: String) = t.trim().removePrefix("W/")
    return header.split(',').any { val t = it.trim(); t == "*" || bare(t) == bare(etag) }
}

/** True for the chunk-upload route, which bounds its own body to the Content-Range length instead of the JSON limit. */
fun isChunkUpload(method: String, path: String): Boolean =
    method == "PUT" && path.startsWith("/v1/uploads/")

/** Runs every purge rule and deletes the blobs the store hands back. */
suspend fun purge(deps: RelayDeps) {
    val ids = deps.store.purgeExpired(deps.clock.nowMs())
    withContext(Dispatchers.IO) { ids.forEach(deps.files::delete) }
}

/** Deletes the blobs of chat messages, chats and spaces whose deletion has committed (see [Store.takeFreedBlobs]). */
suspend fun freeChatBlobs(deps: RelayDeps) {
    val ids = deps.store.takeFreedBlobs()
    if (ids.isNotEmpty()) withContext(Dispatchers.IO) { ids.forEach(deps.files::delete) }
}

fun Route.fileRoutes(deps: RelayDeps) {
    val store = deps.store
    val files = deps.files
    // One PUT at a time per upload, so offsets and completion never race.
    val inFlight: MutableSet<String> = ConcurrentHashMap.newKeySet()

    authenticate("device") {
        post("/v1/uploads") {
            val me = call.principal<DevicePrincipal>()!!
            val req = call.receive<CreateUploadRequest>()
            if (req.sizeBytes < 0) return@post call.respond(HttpStatusCode.BadRequest, ErrorResponse("bad_size"))
            // Only chat attachments may exceed the per-file limit (checked again when a file is attached to a delivery).
            val ceiling = if (me.kind == DeviceKind.GUEST) files.maxFileBytes else files.maxUploadBytes
            if (req.sizeBytes > ceiling) {
                return@post call.respond(HttpStatusCode.PayloadTooLarge, ErrorResponse("file_too_large"))
            }
            if (me.kind == DeviceKind.GUEST && store.roomBytes(me.deviceId) + req.sizeBytes > deps.roomCapBytes()) {
                return@post call.respond(HttpStatusCode.InsufficientStorage, ErrorResponse("relay_full"))
            }
            val id = newId()
            if (!files.create(id, req.sizeBytes)) {
                return@post call.respond(HttpStatusCode.InsufficientStorage, ErrorResponse("relay_full"))
            }
            val now = deps.clock.nowMs()
            try {
                store.createUpload(id, me.deviceId, safeRelativePath(req.relativePath), req.mimeType, req.sizeBytes, now)
            } catch (e: Exception) {
                files.delete(id)
                throw e
            }
            // An empty file has nothing to PUT, so it is complete on creation.
            val ref = if (req.sizeBytes == 0L) store.completeUpload(id, files.complete(id), now) else null
            call.respond(HttpStatusCode.Created, UploadStatus(id, 0, ref))
        }

        get("/v1/uploads/{id}") {
            val me = call.principal<DevicePrincipal>()!!
            val id = call.parameters["id"]!!
            val up = store.upload(id, me.deviceId)
            if (up != null) return@get call.respond(UploadStatus(id, up.offset))
            // The final chunk's response may have been lost: report the finished file.
            val ref = store.ownFile(id, me.deviceId)
                ?: return@get call.respond(HttpStatusCode.NotFound, ErrorResponse("not_found"))
            call.respond(UploadStatus(id, ref.sizeBytes, ref))
        }

        put("/v1/uploads/{id}") {
            val me = call.principal<DevicePrincipal>()!!
            val id = call.parameters["id"]!!
            val up = store.upload(id, me.deviceId)
            if (up == null) {
                val ref = store.ownFile(id, me.deviceId)
                    ?: return@put call.respond(HttpStatusCode.NotFound, ErrorResponse("not_found"))
                return@put call.respond(HttpStatusCode.Conflict, UploadStatus(id, ref.sizeBytes, ref))
            }
            val m = call.request.header(HttpHeaders.ContentRange)?.let { CONTENT_RANGE.matchEntire(it.trim()) }
                ?: return@put call.respond(HttpStatusCode.BadRequest, ErrorResponse("bad_content_range"))
            val (s, e, t) = m.destructured.toList().map { it.toLong() }
            val length = e - s + 1
            if (t != up.size || e < s || e >= t || length > Limits.UPLOAD_CHUNK_BYTES) {
                return@put call.respond(HttpStatusCode.BadRequest, ErrorResponse("bad_content_range"))
            }
            val declared = call.request.header(HttpHeaders.ContentLength)?.toLongOrNull()
            if (declared != null && declared != length) {
                return@put call.respond(HttpStatusCode.BadRequest, ErrorResponse("bad_content_length"))
            }
            if (!inFlight.add(id)) return@put call.respond(HttpStatusCode.Conflict, UploadStatus(id, up.offset))
            try {
                val current = store.upload(id, me.deviceId)
                    ?: return@put call.respond(HttpStatusCode.NotFound, ErrorResponse("not_found"))
                if (s != current.offset) return@put call.respond(HttpStatusCode.Conflict, UploadStatus(id, current.offset))
                val offset = files.append(id, s, call.receiveChannel(), length)
                if (offset < up.size) {
                    store.setUploadOffset(id, offset)
                    return@put call.respond(UploadStatus(id, offset))
                }
                val ref = finishUpload(deps, id)
                    ?: return@put call.respond(HttpStatusCode.NotFound, ErrorResponse("not_found"))
                call.respond(UploadStatus(id, offset, ref))
            } finally {
                inFlight.remove(id)
            }
        }
    }

    // Downloads also take a single-use ticket (`?t=`) in place of the bearer token, for plain browser links.
    authenticate("device", strategy = AuthenticationStrategy.Optional) {
        get("/v1/files/zip") {
            val deliveryId = call.request.queryParameters["delivery"]
            val folder = call.request.queryParameters["folder"]
            if (deliveryId == null || folder == null) return@get call.respond(HttpStatusCode.BadRequest, ErrorResponse("bad_request"))
            val me = call.downloader(deps, null, deliveryId, folder)
                ?: return@get call.respond(HttpStatusCode.Unauthorized, ErrorResponse("unauthorized"))
            val (delivery, refs) = store.folderOf(deliveryId, me.deviceId, folder)
                ?: return@get call.respond(HttpStatusCode.NotFound, ErrorResponse("not_found"))
            val blobs = refs.map { files.file(it.id) }
            if (blobs.any { !it.isFile }) return@get call.respond(HttpStatusCode.NotFound, ErrorResponse("not_found"))
            val entries = zipEntryNames(refs.map { it.relativePath }).zip(blobs)
            call.response.header(HttpHeaders.ContentDisposition, attachment("$folder.zip"))
            call.response.header("X-Content-Type-Options", "nosniff")
            call.respondOutputStream(ContentType.Application.Zip, HttpStatusCode.OK) {
                withContext(Dispatchers.IO) {
                    writeZip(this@respondOutputStream, entries)
                    flush()
                }
                // Reached only once the last byte has been handed to the response.
                markGuestDownload(deps, me, delivery, refs.map { it.id })
            }
        }

        get("/v1/files/{id}") {
            val id = call.parameters["id"]!!
            val me = call.downloader(deps, id, null, null)
                ?: return@get call.respond(HttpStatusCode.Unauthorized, ErrorResponse("unauthorized"))
            // A chat attachment also needs the chat's lock to let its person see the chat.
            val ref = store.fileForDownload(id, me.deviceId, me.personId)
                ?.takeIf { store.chatOfFile(id)?.let { chat -> deps.access.canSeeChat(chat, me.personId) } ?: true }
            val blob = files.file(id)
            if (ref == null || !blob.isFile) return@get call.respond(HttpStatusCode.NotFound, ErrorResponse("not_found"))
            val size = ref.sizeBytes
            val etag = "\"${ref.sha256}\""
            call.response.header(HttpHeaders.ETag, etag)
            call.response.header(HttpHeaders.CacheControl, FILE_CACHE_CONTROL)
            call.response.header(HttpHeaders.AcceptRanges, "bytes")
            call.response.header(HttpHeaders.ContentDisposition, attachment(ref.name))
            call.response.header("X-Content-Type-Options", "nosniff")
            // Checked only after every access rule above: a 304 tells nothing to someone who may not see the file.
            if (ifNoneMatchHits(call.request.header(HttpHeaders.IfNoneMatch), etag)) {
                return@get call.respond(HttpStatusCode.NotModified)
            }
            val range = parseByteRange(call.request.header(HttpHeaders.Range), size)
            if (range == ByteRange.Unsatisfiable) {
                call.response.header(HttpHeaders.ContentRange, "bytes */$size")
                return@get call.respond(HttpStatusCode.RequestedRangeNotSatisfiable, ErrorResponse("range_not_satisfiable"))
            }
            val (start, end) = (range as? ByteRange.Part)?.let { it.start to it.end } ?: (0L to size - 1)
            val status = if (range is ByteRange.Part) HttpStatusCode.PartialContent else HttpStatusCode.OK
            if (range is ByteRange.Part) call.response.header(HttpHeaders.ContentRange, "bytes $start-$end/$size")
            call.respondBytesWriter(ContentType.Application.OctetStream, status, end - start + 1) {
                var pos = start
                RandomAccessFile(blob, "r").use { raf ->
                    val ch = raf.channel
                    val buf = java.nio.ByteBuffer.allocate(64 * 1024)
                    while (pos <= end) {
                        buf.clear()
                        buf.limit(minOf(buf.capacity().toLong(), end - pos + 1).toInt())
                        val n = withContext(Dispatchers.IO) { ch.read(buf, pos) }
                        if (n <= 0) break
                        writeFully(buf.array(), 0, n)
                        pos += n
                    }
                }
                flush()
                // "Downloaded" means the last byte was served, whether by one request or a resumed (ranged) one.
                if (pos == size) store.deliveryOfFileFor(id, me.deviceId)?.let { markGuestDownload(deps, me, it, listOf(id)) }
            }
        }
    }
}

/** Turns the fully written upload [id] into a file; null when it was purged meanwhile (its blob is then dropped too). */
internal suspend fun finishUpload(deps: RelayDeps, id: String): FileRef? {
    val sha = withContext(Dispatchers.IO) { deps.files.complete(id) }
    return try {
        deps.store.completeUpload(id, sha, deps.clock.nowMs())
    } catch (e: IllegalStateException) {
        // The upload row was purged meanwhile (e.g. its guest room ended): drop the blob it left behind.
        deps.files.delete(id)
        null
    }
}

/** The files of delivery [deliveryId] (addressed to [toId]) under top folder [folder], with the delivery; null when none. */
fun Store.folderOf(deliveryId: String, toId: String, folder: String): Pair<DeliveryRow, List<FileRef>>? {
    val delivery = deliveryFor(deliveryId, toId) ?: return null
    val refs = delivery.files.filter { topFolder(it.relativePath) == folder }
    return if (refs.isEmpty()) null else delivery to refs
}

/**
 * Who a download acts for: the bearer's device, else the device of a live ticket minted for exactly this file
 * ([fileId]) or folder zip ([deliveryId], [folder]). A ticket is spent by the attempt, matching or not.
 */
private fun ApplicationCall.downloader(deps: RelayDeps, fileId: String?, deliveryId: String?, folder: String?): DevicePrincipal? {
    principal<DevicePrincipal>()?.let { return it }
    val ticket = request.queryParameters["t"] ?: return null
    val grant = deps.tickets.redeem(ticket, deps.clock.nowMs()) ?: return null
    if (grant.fileId != fileId || grant.deliveryId != deliveryId || grant.folder != folder) return null
    val device = deps.store.device(grant.deviceId)?.takeIf { deps.deviceActive(it) } ?: return null
    return device.toPrincipal()
}

/** For a guest recipient: marks [fileIds] of [delivery] downloaded and tells the sender about the newly marked ones. */
private fun markGuestDownload(deps: RelayDeps, me: DevicePrincipal, delivery: DeliveryRow, fileIds: List<String>) {
    if (me.kind != DeviceKind.GUEST || delivery.toId != me.deviceId) return
    val now = deps.clock.nowMs()
    val marked = fileIds.filter { deps.store.markDownloaded(it, now) }
    if (marked.isNotEmpty()) deps.hub.emit(delivery.fromId, RelayEvent.Downloaded(delivery.id, marked))
}

/** `Content-Disposition: attachment` for [fileName] (already a safe name); non-ASCII names add an RFC 5987 form. */
internal fun attachment(fileName: String): String {
    fun plain(c: Char) = c.code in 0x20..0x7e && c != '"' && c != '\\'
    if (fileName.all(::plain)) return "attachment; filename=\"$fileName\""
    val fallback = fileName.map { if (plain(it)) it else '_' }.joinToString("")
    val encoded = URLEncoder.encode(fileName, Charsets.UTF_8).replace("+", "%20")
    return "attachment; filename=\"$fallback\"; filename*=UTF-8''$encoded"
}
