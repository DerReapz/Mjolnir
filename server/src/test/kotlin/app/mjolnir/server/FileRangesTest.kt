package app.mjolnir.server

import app.mjolnir.protocol.*
import io.ktor.client.call.body
import io.ktor.client.request.*
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlin.test.*

/** Item 2: chat clips stream from the relay with byte ranges, and repeat requests are cheap. */
class FileRangesTest {
    private val ten = ByteArray(10) { (it + 1).toByte() } // 1..10

    private class Clip(val admin: RegisterResponse, val owner: RegisterResponse, val member: RegisterResponse, val outsider: RegisterResponse, val ref: FileRef, val chatId: String, val spaceId: String)

    /** A 10-byte clip posted by B in channel `clips` of a space with admin A, member C and D who can't see a locked channel later. */
    private suspend fun RelayTestScope.clip(): Clip {
        val a = register("A"); val b = register("B"); val c = register("C"); val d = register("D")
        val sid = spaceOf(a, b, c, d)
        val chat = withManageChannels(sid, a) { newChannelIn(a, sid, "clips") }
        val ref = upload(b, "clip.mp4", ten, "video/mp4")
        val r = client.post("/v1/chats/${chat.id}/messages") {
            bearerAuth(b.token); contentType(ContentType.Application.Json)
            setBody(PostMessageRequest(null, attachments = listOf(Attachment(ref.id, AttachmentKind.VIDEO, "clip.mp4", 10, "video/mp4"))))
        }
        check(r.status == HttpStatusCode.Created) { "post ${r.status}" }
        return Clip(a, b, c, d, ref, chat.id, sid)
    }

    private suspend fun RelayTestScope.ranged(d: RegisterResponse, id: String, range: String?, ifNoneMatch: String? = null): HttpResponse =
        client.get("/v1/files/$id") {
            bearerAuth(d.token)
            range?.let { header(HttpHeaders.Range, it) }
            ifNoneMatch?.let { header(HttpHeaders.IfNoneMatch, it) }
        }

    private suspend fun assertPartial(r: HttpResponse, contentRange: String, body: ByteArray) {
        assertEquals(HttpStatusCode.PartialContent, r.status, contentRange)
        assertEquals(contentRange, r.headers[HttpHeaders.ContentRange])
        assertEquals(body.size.toString(), r.headers[HttpHeaders.ContentLength], contentRange)
        assertContentEquals(body, r.readRawBytes(), contentRange)
    }

    @Test fun everyRangeFormIsServed() = relayTest {
        val k = clip()
        val id = k.ref.id
        assertPartial(ranged(k.member, id, "bytes=2-4"), "bytes 2-4/10", byteArrayOf(3, 4, 5))
        assertPartial(ranged(k.member, id, "bytes=0-0"), "bytes 0-0/10", byteArrayOf(1))
        assertPartial(ranged(k.member, id, "bytes=7-"), "bytes 7-9/10", byteArrayOf(8, 9, 10))
        assertPartial(ranged(k.member, id, "bytes=-3"), "bytes 7-9/10", byteArrayOf(8, 9, 10))
        // An end past the file is clipped to it; a suffix longer than the file is the whole file.
        assertPartial(ranged(k.member, id, "bytes=8-100"), "bytes 8-9/10", byteArrayOf(9, 10))
        assertPartial(ranged(k.member, id, "bytes=-50"), "bytes 0-9/10", ten)
        assertPartial(ranged(k.member, id, " bytes=1-1 "), "bytes 1-1/10", byteArrayOf(2))
        // No Range: the whole file, saying ranges are welcome.
        val whole = ranged(k.member, id, null)
        assertEquals(HttpStatusCode.OK, whole.status)
        assertEquals("bytes", whole.headers[HttpHeaders.AcceptRanges])
        assertContentEquals(ten, whole.readRawBytes())
    }

    @Test fun unsatisfiableRangesAre416() = relayTest {
        val k = clip()
        for (range in listOf("bytes=10-", "bytes=10-12", "bytes=99-100", "bytes=-0")) {
            val r = ranged(k.member, k.ref.id, range)
            assertEquals(HttpStatusCode.RequestedRangeNotSatisfiable, r.status, range)
            assertEquals("bytes */10", r.headers[HttpHeaders.ContentRange], range)
        }
    }

    @Test fun malformedOrMultipleRangesSendTheWholeFile() = relayTest {
        val k = clip()
        // RFC 9110 lets a server ignore a Range it doesn't take: these get the whole file, 200.
        for (range in listOf("bytes=4-2", "bytes=a-b", "items=0-1", "bytes=0-1,4-5", "bytes=-", "bytes=1-2-3")) {
            val r = ranged(k.member, k.ref.id, range)
            assertEquals(HttpStatusCode.OK, r.status, range)
            assertNull(r.headers[HttpHeaders.ContentRange], range)
            assertContentEquals(ten, r.readRawBytes(), range)
        }
    }

    @Test fun cacheHeadersAndNotModified() = relayTest {
        val k = clip()
        val etag = "\"${k.ref.sha256}\""
        for (range in listOf(null, "bytes=0-1")) {
            val r = ranged(k.member, k.ref.id, range)
            assertEquals(etag, r.headers[HttpHeaders.ETag])
            assertEquals("private, max-age=31536000, immutable", r.headers[HttpHeaders.CacheControl])
        }
        // A matching validator: 304 with no body, whatever the Range.
        for (inm in listOf(etag, "\"other\", $etag", "*")) {
            val r = ranged(k.member, k.ref.id, "bytes=0-1", ifNoneMatch = inm)
            assertEquals(HttpStatusCode.NotModified, r.status, inm)
            assertEquals(etag, r.headers[HttpHeaders.ETag])
            assertEquals(0, r.readRawBytes().size)
        }
        assertEquals(HttpStatusCode.OK, ranged(k.member, k.ref.id, null, ifNoneMatch = "\"stale\"").status)
    }

    // Review U-10: a browser following a ticket link mustn't keep the file in its HTTP cache for a year (past a sign-out).
    @Test fun aTicketLinkIsNotCached() = relayTest {
        val owner = register("Desk", DeviceKind.PC)
        val (_, guest) = guestOf(owner)
        val a = upload(owner, "a.txt", "aaa".toByteArray())
        sendFiles(owner, guest.deviceId, listOf(a.id))
        val minted = client.post("/v1/guest/ticket") { bearerAuth(guest.token); contentType(ContentType.Application.Json); setBody(TicketRequest(fileId = a.id)) }
        val t = minted.body<TicketResponse>().ticket
        val r = client.get("/v1/files/${a.id}?t=$t")
        assertEquals(HttpStatusCode.OK, r.status)
        assertEquals("private, no-store", r.headers[HttpHeaders.CacheControl])
        // The app itself (a bearer token) still gets the long-lived header.
        assertEquals("private, max-age=31536000, immutable", client.get("/v1/files/${a.id}") { bearerAuth(guest.token) }.headers[HttpHeaders.CacheControl])
    }

    @Test fun rangesKeepEveryAccessRule() = relayTest {
        val k = clip()
        val stranger = register("Stranger")
        // Outside the space, or with no token: as before, with or without a range or validator.
        for (range in listOf(null, "bytes=0-1", "bytes=-2")) {
            assertEquals(HttpStatusCode.NotFound, ranged(stranger, k.ref.id, range).status, "$range")
            assertEquals(HttpStatusCode.NotFound, ranged(stranger, k.ref.id, range, ifNoneMatch = "*").status, "$range")
            assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/files/${k.ref.id}") { range?.let { header(HttpHeaders.Range, it) } }.status)
        }
        // Lock the channel to the poster's role: the member who can't see it now gets 404, never a range or a 304.
        val role = newRole(k.admin, k.spaceId, "Crew")
        grant(k.admin, k.spaceId, k.owner, role.id)
        lock(k.admin, "chats", k.chatId, roleIds = listOf(role.id))
        assertEquals(HttpStatusCode.NotFound, ranged(k.member, k.ref.id, "bytes=0-1").status)
        assertEquals(HttpStatusCode.NotFound, ranged(k.member, k.ref.id, "bytes=0-1", ifNoneMatch = "\"${k.ref.sha256}\"").status)
        assertPartial(ranged(k.owner, k.ref.id, "bytes=0-1"), "bytes 0-1/10", byteArrayOf(1, 2))
        // A device signed out of its account can't fetch either.
        val second = secondDevice(k.owner)
        assertPartial(ranged(second, k.ref.id, "bytes=-1"), "bytes 9-9/10", byteArrayOf(10))
        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/accounts/me/devices/${second.deviceId}") { bearerAuth(k.owner.token) }.status)
        assertEquals(HttpStatusCode.Unauthorized, ranged(second, k.ref.id, "bytes=-1").status)
        // Deleting the message: gone, ranges included.
        val msg = client.get("/v1/chats/${k.chatId}/sync?sinceRev=0") { bearerAuth(k.owner.token) }.body<ChatSync>().messages.single { it.attachments.isNotEmpty() }
        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/chats/${k.chatId}/messages/${msg.id}") { bearerAuth(k.owner.token) }.status)
        assertEquals(HttpStatusCode.NotFound, ranged(k.owner, k.ref.id, "bytes=0-1").status)
    }

    @Test fun aDmClipIsRangedForItsMembersOnly() = relayTest {
        val a = register("A"); val b = register("B"); val c = register("C")
        befriend(a, b)
        val dm = client.post("/v1/dms") {
            bearerAuth(a.token); contentType(ContentType.Application.Json); setBody(CreateDmRequest(accountOf(b)))
        }.body<ChatSummary>()
        val ref = upload(a, "clip.mp4", ten, "video/mp4")
        check(client.post("/v1/chats/${dm.id}/messages") {
            bearerAuth(a.token); contentType(ContentType.Application.Json)
            setBody(PostMessageRequest(null, attachments = listOf(Attachment(ref.id, AttachmentKind.VIDEO, "clip.mp4", 10, "video/mp4"))))
        }.status == HttpStatusCode.Created)
        assertPartial(ranged(b, ref.id, "bytes=5-"), "bytes 5-9/10", byteArrayOf(6, 7, 8, 9, 10))
        assertEquals(HttpStatusCode.NotFound, ranged(c, ref.id, "bytes=5-").status)
    }
}
