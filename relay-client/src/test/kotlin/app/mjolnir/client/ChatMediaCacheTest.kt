package app.mjolnir.client

import app.mjolnir.protocol.Attachment
import app.mjolnir.protocol.AttachmentKind
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest

class ChatMediaCacheTest {
    private val dir = createTempDirectory("media-cache").toFile()
    private val api = FakeRelayApi()

    private fun att(id: String, size: Int, thumb: String? = null): Attachment {
        api.blobs[id] = ByteArray(size) { (it + id.hashCode()).toByte() }
        return Attachment(id, AttachmentKind.FILE, "$id.bin", size.toLong(), "application/octet-stream", thumbFileId = thumb)
    }

    @Test fun getDownloadsOnce() = runTest {
        val a = att("f1", 10)
        val cache = ChatMediaCache(dir)
        val files = (1..3).map { async { cache.get(a, api) } }.awaitAll() + cache.get(a, api)
        assertEquals(listOf("f1"), api.chatDownloads)
        assertTrue(files.all { it == files.first() })
        assertEquals(api.blobs.getValue("f1").toList(), files.first().readBytes().toList())
        // Still cached after a restart.
        assertEquals(files.first(), ChatMediaCache(dir).get(a, api))
        assertEquals(listOf("f1"), api.chatDownloads)
        // A thumbnail is cached the same way, under its own id.
        api.blobs["t1"] = byteArrayOf(1, 2, 3)
        val withThumb = a.copy(thumbFileId = "t1")
        assertEquals(listOf<Byte>(1, 2, 3), cache.thumbnail(withThumb, api)!!.readBytes().toList())
        cache.thumbnail(withThumb, api)
        assertEquals(listOf("f1", "t1"), api.chatDownloads)
        assertEquals(null, cache.thumbnail(a, api))
    }

    @Test fun cacheEvictsLruNotPinned() = runTest {
        val cache = ChatMediaCache(dir, capBytes = 30)
        val a = att("a", 10); val b = att("b", 10); val c = att("c", 10); val d = att("d", 10); val e = att("e", 10)
        cache.pin("a") // on screen
        cache.get(a, api); cache.get(b, api); cache.get(c, api)
        cache.get(b, api) // b is now more recent than c
        cache.get(d, api) // 40 bytes: the least recently used unpinned entry (c) goes, never the pinned a
        assertEquals(setOf("a", "b", "d"), cachedIds())
        cache.unpin("a")
        cache.get(e, api) // a is the least recently used and no longer pinned
        assertEquals(setOf("b", "d", "e"), cachedIds())
        // Pins count: two bubbles showing the same file keep it until both are gone.
        cache.pin("b"); cache.pin("b"); cache.unpin("b")
        cache.get(a, api); cache.get(c, api)
        assertTrue("b" in cachedIds())
        assertEquals(30L, dir.listFiles()!!.filter { it.isFile }.sumOf { it.length() })
    }

    @Test fun failedDownloadLeavesNothing() = runTest {
        val cache = ChatMediaCache(dir)
        val gone = Attachment("nope", AttachmentKind.FILE, "x", 5, "application/octet-stream")
        val error = assertFailsWith<RelayException> { cache.get(gone, api) }
        assertEquals(RelayErrorKind.NOT_FOUND, error.kind)
        assertTrue(dir.listFiles()!!.isEmpty(), dir.listFiles()!!.map { it.name }.toString())
        assertFalse(File(dir, "nope").exists())
    }

    @Test fun getReportsProgressAgainstTheAttachmentSize() = runTest {
        val cache = ChatMediaCache(dir)
        val a = att("v1", 40)
        val seen = mutableListOf<Pair<Long, Long>>()
        cache.get(a, api) { done, total -> seen += done to total }
        assertEquals(40L to 40L, seen.last())
        assertTrue(seen.all { it.second == 40L })
    }

    @Test fun downloadOfTheWrongLengthIsDropped() = runTest {
        val cache = ChatMediaCache(dir)
        val a = att("v1", 40).copy(sizeBytes = 50) // the relay sent less than the message says
        val error = assertFailsWith<RelayException> { cache.get(a, api) }
        assertEquals(RelayErrorKind.NETWORK, error.kind)
        assertEquals("incomplete_download", error.message)
        assertTrue(cachedIds().isEmpty(), cachedIds().toString())
        // A good copy later is kept.
        cache.get(a.copy(sizeBytes = 40), api)
        assertEquals(setOf("v1"), cachedIds())
    }

    @Test fun pinnedEntryOverTheCapStaysUntilUnpinned() = runTest {
        val cache = ChatMediaCache(dir, capBytes = 30)
        val small = att("s", 10); val other = att("o", 10); val video = att("v", 50)
        cache.get(small, api); cache.get(other, api)
        cache.pin("v") // playing
        cache.get(video, api) // alone over the cap: every unpinned entry goes, the video stays
        assertEquals(setOf("v"), cachedIds())
        cache.get(small, api) // the one just fetched is kept beside the pinned video
        assertEquals(setOf("v", "s"), cachedIds())
        cache.unpin("v") // stopped: over the cap, so the video goes
        assertEquals(setOf("s"), cachedIds())
    }

    /** Files [stuck] names can't be deleted (Windows: JavaFX still holds them open). */
    private val stuck = mutableSetOf<String>()
    private val deleter: (File) -> Boolean = { f -> f.name !in stuck && f.delete() }

    @Test fun fileThatCantBeDeletedStaysTrackedAndGoesLater() = runTest {
        val cache = ChatMediaCache(dir, capBytes = 30, delete = deleter)
        val a = att("a", 10); val b = att("b", 10); val c = att("c", 10); val d = att("d", 10); val e = att("e", 10)
        cache.get(a, api); cache.get(b, api); cache.get(c, api)
        stuck += "a"
        cache.get(d, api) // over the cap: a can't go, so b goes instead
        assertEquals(setOf("a", "c", "d"), cachedIds())
        stuck.clear()
        cache.get(e, api) // a is still counted, and goes now
        assertEquals(setOf("c", "d", "e"), cachedIds())
    }

    @Test fun clearKeepsTrackOfWhatItCouldNotDelete() = runTest {
        val cache = ChatMediaCache(dir, capBytes = 20, delete = deleter)
        val a = att("a", 10); val b = att("b", 10); val c = att("c", 10); val d = att("d", 10)
        cache.get(a, api); cache.get(b, api)
        stuck += "a"
        cache.clear()
        assertEquals(setOf("a"), cachedIds())
        stuck.clear()
        cache.get(c, api); cache.get(d, api) // the left-over a still counts against the cap
        assertEquals(setOf("c", "d"), cachedIds())
        cache.clear()
        assertEquals(emptySet(), cachedIds())
    }

    @Test fun startTrimsWhatAnEarlierRunCouldNotDelete() {
        for ((i, id) in listOf("old", "mid", "new").withIndex()) {
            File(dir, id).apply { writeBytes(ByteArray(10)); setLastModified(1_000_000_000_000L + i * 1000L) }
        }
        File(dir, "x.part").writeBytes(ByteArray(3)) // an interrupted download
        ChatMediaCache(dir, capBytes = 20)
        assertEquals(setOf("mid", "new"), cachedIds())
    }

    // Ruling m2: a video saved through Download (pinned only while it is copied) doesn't stay over the cap.
    @Test fun savedVideoOverTheCapGoesAfterTheCopy() = runTest {
        val cache = ChatMediaCache(dir, capBytes = 30)
        val small = att("s", 10); val big = att("big", 50)
        cache.get(small, api)
        cache.pin("big") // ChatController.download
        cache.get(big, api).copyTo(File(dir.parentFile, "saved-${dir.name}.bin"), overwrite = true)
        cache.unpin("big")
        assertEquals(emptySet(), cachedIds())
        // Fetched without a pin, it is still handed back whole, then goes at the next eviction.
        val file = cache.get(big, api)
        assertEquals(50L, file.length())
        cache.get(small, api)
        assertEquals(setOf("s"), cachedIds())
    }

    /** The ids with anything in the cache: a whole file, or the part of one streamed so far (its data and chunk map). */
    private fun cachedIds() = dir.listFiles()!!.filter { it.isFile }.map { it.name.removeSuffix(".stream").removeSuffix(".chunks") }.toSet()

    // ---- Streaming (item 2): ranges read through the cache, filling it as bytes arrive ----

    /** A 40-byte clip in 4-byte chunks: chunk n holds bytes 4n..4n+3. */
    private fun clip(id: String = "clip", size: Int = 40) = att(id, size)

    private fun streamCache(cap: Long = 1L shl 30) = ChatMediaCache(dir, capBytes = cap, chunkBytes = 4)

    private fun bytesOf(id: String, from: Int, to: Int) = api.blobs.getValue(id).copyOfRange(from, to + 1).toList()

    @Test fun defaultCapIsOneGigabyteAndCanChange() = runTest {
        assertEquals(1L shl 30, ChatMediaCache.DEFAULT_CAP_BYTES)
        val cache = ChatMediaCache(dir)
        assertEquals(1L shl 30, cache.capBytes)
        cache.get(att("a", 10), api); cache.get(att("b", 10), api); cache.get(att("c", 10), api)
        cache.setCapBytes(25) // lowering it trims at once, least recently used first
        assertEquals(25L, cache.capBytes)
        assertEquals(setOf("b", "c"), cachedIds())
        assertFailsWith<IllegalArgumentException> { cache.setCapBytes(-1) }
    }

    @Test fun aPartialReadFetchesOnlyWhatIsMissingAndFillsTheCache() = runTest {
        val a = clip()
        val cache = streamCache()
        assertEquals(bytesOf("clip", 5, 9), cache.readRange(a, 5, 9, api).toList())
        assertEquals(listOf(Triple("clip", 4L, 11L)), api.chatRanges) // whole chunks: 4..7 and 8..11 in one request
        assertEquals(8L, cache.cachedBytes("clip"))
        assertFalse(cache.isCached("clip"))
        // Inside what is there: no network.
        assertEquals(bytesOf("clip", 4, 11), cache.readRange(a, 4, 11, api).toList())
        assertEquals(1, api.chatRanges.size)
        // Overlapping: only the missing chunks are fetched, each gap on its own.
        assertEquals(bytesOf("clip", 0, 19), cache.readRange(a, 0, 19, api).toList())
        assertEquals(listOf(Triple("clip", 0L, 3L), Triple("clip", 12L, 19L)), api.chatRanges.drop(1))
        // The last chunk may be short.
        assertEquals(bytesOf("clip", 38, 39), cache.readRange(a, 38, 39, api).toList())
        assertEquals(Triple("clip", 36L, 39L), api.chatRanges.last())
        assertTrue(api.chatDownloads.isEmpty())
    }

    @Test fun onceEveryByteHasStreamedReplayIsLocalEvenAfterARestart() = runTest {
        val a = clip()
        val cache = streamCache()
        cache.readRange(a, 0, 19, api)
        cache.readRange(a, 20, 39, api)
        assertTrue(cache.isCached("clip"))
        assertEquals(40L, cache.cachedBytes("clip"))
        val calls = api.chatRanges.size
        // A full replay, by range or as a whole file, touches no network.
        assertEquals(api.blobs.getValue("clip").toList(), cache.readRange(a, 0, 39, api).toList())
        assertEquals(api.blobs.getValue("clip").toList(), cache.get(a, api).readBytes().toList())
        assertEquals(calls, api.chatRanges.size)
        assertTrue(api.chatDownloads.isEmpty())
        // And after a restart: both the finished clip and a half-streamed one are still there.
        val b = clip("half")
        cache.readRange(b, 0, 7, api)
        val again = streamCache()
        assertTrue(again.isCached("clip"))
        assertEquals(8L, again.cachedBytes("half"))
        assertEquals(bytesOf("half", 0, 7), again.readRange(b, 0, 7, api).toList())
        assertEquals(calls + 1, api.chatRanges.size)
    }

    @Test fun getCompletesAHalfStreamedClipWithRanges() = runTest {
        val a = clip()
        val cache = streamCache()
        cache.readRange(a, 0, 7, api)
        val seen = mutableListOf<Pair<Long, Long>>()
        val file = cache.get(a, api) { done, total -> seen += done to total }
        assertEquals(api.blobs.getValue("clip").toList(), file.readBytes().toList())
        assertTrue(api.chatDownloads.isEmpty()) // never the whole file again
        assertEquals(Triple("clip", 8L, 39L), api.chatRanges.last())
        assertEquals(40L to 40L, seen.last())
    }

    @Test fun streamedBytesCountAgainstTheCapAndFollowLruAndPins() = runTest {
        val cache = streamCache(cap = 24)
        val a = clip("a", 16); val b = clip("b", 16); val c = clip("c", 16)
        cache.readRange(a, 0, 7, api) // 8 bytes of a
        cache.readRange(b, 0, 7, api) // 8 of b
        cache.readRange(a, 8, 15, api) // a is whole now (16) and most recently used: 24 in all
        assertEquals(setOf("a", "b"), cachedIds())
        cache.pin("b")
        cache.readRange(c, 0, 7, api) // 32: a is the least recently used unpinned entry (b is pinned)
        assertEquals(setOf("b", "c"), cachedIds())
        assertFalse(dir.listFiles()!!.any { it.name.startsWith("a") }, dir.listFiles()!!.map { it.name }.toString())
        cache.unpin("b")
        cache.readRange(c, 8, 15, api) // b (8) + c (16) = 24 fits
        assertEquals(setOf("b", "c"), cachedIds())
        cache.readRange(a, 0, 3, api) // 28: b goes
        assertEquals(setOf("a", "c"), cachedIds())
    }

    @Test fun aFailedRangeKeepsWhatWasThereAndReportsTheError() = runTest {
        val a = clip()
        val cache = streamCache()
        cache.readRange(a, 0, 3, api)
        api.failAllWith = RelayException(RelayErrorKind.NETWORK, "offline")
        assertEquals(RelayErrorKind.NETWORK, assertFailsWith<RelayException> { cache.readRange(a, 0, 7, api) }.kind)
        assertEquals(4L, cache.cachedBytes("clip"))
        assertEquals(bytesOf("clip", 0, 3), cache.readRange(a, 0, 3, api).toList()) // still local, offline
        api.failAllWith = null
        api.blobs.remove("clip") // its message was deleted
        assertEquals(RelayErrorKind.NOT_FOUND, assertFailsWith<RelayException> { cache.readRange(a, 4, 7, api) }.kind)
        // A relay that answers short is a network error, and nothing of it is kept.
        api.blobs["short"] = ByteArray(5)
        val short = Attachment("short", AttachmentKind.VIDEO, "s", 40, "video/mp4")
        assertEquals("incomplete_download", assertFailsWith<RelayException> { cache.readRange(short, 0, 39, api) }.message)
        assertEquals(0L, cache.cachedBytes("short"))
        // Out-of-file reads are the caller's mistake.
        assertFailsWith<IllegalArgumentException> { cache.readRange(a, 10, 40, api) }
        assertFailsWith<IllegalArgumentException> { cache.readRange(a, 9, 8, api) }
    }

    @Test fun clearDropsStreamedPartsToo() = runTest {
        val cache = streamCache()
        cache.readRange(clip(), 0, 7, api)
        cache.clear()
        assertEquals(0L, cache.cachedBytes("clip"))
        assertTrue(dir.listFiles()!!.isEmpty(), dir.listFiles()!!.map { it.name }.toString())
    }

    /** [api], with each ranged read and whole download waiting for [gate] first (a request on the wire). */
    private fun slowApi(gate: CompletableDeferred<Unit>, started: CompletableDeferred<Unit> = CompletableDeferred()) = object : RelayApi by api {
        override suspend fun chatFileRange(fileId: String, from: Long, to: Long): ByteArray {
            started.complete(Unit); gate.await(); return api.chatFileRange(fileId, from, to)
        }
        override suspend fun downloadChatFile(fileId: String, target: File, onProgress: (Long) -> Unit) {
            started.complete(Unit); gate.await(); api.downloadChatFile(fileId, target, onProgress)
        }
    }

    @Test fun signOutClearDuringAStreamKeepsNoneOfItAndAReplayFetchesAfresh() = runTest {
        val a = clip()
        val cache = streamCache()
        cache.readRange(a, 0, 3, api) // the previous person's first chunk
        cache.pin("clip") // playing
        val gate = CompletableDeferred<Unit>(); val started = CompletableDeferred<Unit>()
        // The rest of the clip is in flight (the request that would complete it) when the person signs out.
        val read = async { runCatching { cache.readRange(a, 0, 39, slowApi(gate, started)) } }
        started.await()
        cache.clear()
        gate.complete(Unit)
        val error = read.await().exceptionOrNull()
        assertTrue(error is RelayException && error.kind == RelayErrorKind.NETWORK && error.message == "cleared", "$error")
        // Nothing of it landed back on disk: no stream, no chunk map claiming deleted chunks, no promoted file.
        assertTrue(dir.listFiles()!!.isEmpty(), dir.listFiles()!!.map { it.name }.toString())
        assertEquals(0L, cache.cachedBytes("clip"))
        assertFalse(cache.isCached("clip"))
        assertEquals(0L, cache.totalBytes())
        // A replay goes to the network for every byte and gets the right bytes, in this run and after a restart.
        val before = api.chatRanges.size
        assertEquals(api.blobs.getValue("clip").toList(), cache.readRange(a, 0, 39, api).toList())
        assertEquals(listOf(Triple("clip", 0L, 39L)), api.chatRanges.drop(before))
        assertEquals(api.blobs.getValue("clip").toList(), streamCache().get(a, api).readBytes().toList())
    }

    @Test fun signOutClearDuringAWholeDownloadKeepsNothing() = runTest {
        val a = att("doc", 10)
        val cache = ChatMediaCache(dir)
        val gate = CompletableDeferred<Unit>(); val started = CompletableDeferred<Unit>()
        val got = async { runCatching { cache.get(a, slowApi(gate, started)) } }
        started.await()
        cache.clear()
        gate.complete(Unit)
        assertEquals("cleared", got.await().exceptionOrNull()?.message)
        assertTrue(dir.listFiles()!!.isEmpty(), dir.listFiles()!!.map { it.name }.toString())
        assertFalse(cache.isCached("doc"))
    }

    @Test fun clearUnusedKeepsWhatIsPinnedOrStreamingAndClearWipesEverything() = runTest {
        val cache = streamCache()
        val shown = att("shown", 8); val old = att("old", 8); val playing = clip("playing")
        cache.get(shown, api); cache.get(old, api)
        cache.pin("shown")
        cache.readRange(playing, 0, 3, api)
        val gate = CompletableDeferred<Unit>(); val started = CompletableDeferred<Unit>()
        val read = async { cache.readRange(playing, 0, 39, slowApi(gate, started)) }
        started.await()
        cache.clearUnused() // Settings → Clear clips while a clip streams
        gate.complete(Unit)
        // The stream finishes whole and correct; what is on screen stays; the rest is gone.
        assertEquals(api.blobs.getValue("playing").toList(), read.await().toList())
        assertTrue(cache.isCached("playing"))
        assertEquals(api.blobs.getValue("playing").toList(), File(dir, "playing").readBytes().toList())
        assertTrue(cache.isCached("shown"))
        assertFalse(cache.isCached("old"))
        assertEquals(setOf("shown", "playing"), cachedIds())
        assertEquals(48L, cache.totalBytes())
        // Sign-out wipes all of it, the pinned file included.
        cache.clear()
        assertTrue(dir.listFiles()!!.isEmpty(), dir.listFiles()!!.map { it.name }.toString())
        assertEquals(0L, cache.totalBytes())
    }

    @Test fun posterIsCachedLikeTheThumbnail() = runTest {
        val cache = ChatMediaCache(dir)
        api.blobs["p1"] = byteArrayOf(9, 9)
        val a = clip().copy(posterFileId = "p1")
        assertEquals(listOf<Byte>(9, 9), cache.poster(a, api)!!.readBytes().toList())
        cache.poster(a, api)
        assertEquals(listOf("p1"), api.chatDownloads)
        assertEquals(null, cache.poster(clip(), api))
    }
}
