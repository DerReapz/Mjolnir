package app.mjolnir.client

import app.mjolnir.protocol.Attachment
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.BitSet
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Chat media (files, thumbnails, poster frames) in [dir], one file per relay file id, kept to [capBytes] by evicting the
 * least recently used. A pinned id (a bubble on screen, a video playing) is never evicted, even when it alone is over the
 * cap; it goes as soon as it is unpinned while the cache is over the cap (ruling CV-P1). Survives restarts.
 *
 * A clip can also be streamed ([readRange]): only the chunks a player reads are fetched from the relay, with ranged
 * requests, and kept as they arrive (`{id}.stream` plus its chunk map `{id}.chunks`), so a replay or a seek back is local.
 * Streamed bytes count against the cap like whole files; once every chunk is there the clip becomes a whole file. Players
 * reach it over HTTP through [ChatMediaServer].
 *
 * [clear] (sign-out, account switch) empties everything, what is in use included, and bumps [generation]: a fetch started
 * before it keeps none of its bytes (each chunk write and the final promote check the generation under the cache's lock)
 * and fails with NETWORK "cleared", so the previous person's bytes never land back on disk. [clearUnused] (Settings →
 * *Clear clips*) keeps what is pinned or being fetched.
 */
class ChatMediaCache(
    private val dir: File,
    capBytes: Long = DEFAULT_CAP_BYTES,
    /** Deletes a cached file, false when it couldn't (on Windows, a file still open). Injectable for tests. */
    private val delete: (File) -> Boolean = File::delete,
    /** The streaming unit: ranges are fetched and kept in whole chunks of this many bytes. */
    private val chunkBytes: Int = STREAM_CHUNK_BYTES,
) {
    init { require(chunkBytes > 0) { "chunkBytes must be positive" } }

    /** The most the cache keeps (pinned files aside); [setCapBytes] changes it (Settings → Keep recent clips). */
    @Volatile var capBytes: Long = capBytes
        private set

    private val lock = Any()
    /** id → bytes on disk (a streamed clip's chunks so far), least recently used first. */
    private val entries = LinkedHashMap<String, Long>(16, 0.75f, true)
    /** The clips streamed in part: id → what is there. */
    private val partials = HashMap<String, Partial>()
    private val pins = HashMap<String, Int>()
    /** Ids being fetched right now: never evicted under the fetch. */
    private val active = HashMap<String, Int>()
    private val downloads = ConcurrentHashMap<String, Mutex>()

    /** Bumped by [clear]: what a fetch from an older generation fetched is dropped, not kept. */
    @Volatile var generation: Long = 0L
        private set

    /** A clip of [total] bytes streamed in part: [filled] marks the chunks on disk. */
    private inner class Partial(val total: Long, val filled: BitSet = BitSet()) {
        val chunks: Int get() = ((total + chunkBytes - 1) / chunkBytes).toInt()
        fun chunkLength(i: Int): Long = minOf(chunkBytes.toLong(), total - i.toLong() * chunkBytes)
        val filledBytes: Long get() {
            var sum = 0L
            var i = filled.nextSetBit(0)
            while (i in 0 until chunks) { sum += chunkLength(i); i = filled.nextSetBit(i + 1) }
            return sum
        }
        val complete: Boolean get() = filled.cardinality() >= chunks
    }

    init {
        dir.mkdirs()
        val files = dir.listFiles().orEmpty().filter { it.isFile }
        files.filter { it.name.endsWith(PART) }.forEach { delete(it) } // an interrupted download
        synchronized(lock) {
            val found = ArrayList<Pair<File, Pair<String, Long>>>()
            for (f in files) {
                when {
                    f.name.endsWith(PART) -> Unit
                    f.name.endsWith(CHUNKS) -> {
                        val id = f.name.removeSuffix(CHUNKS)
                        val data = File(dir, id + STREAM)
                        val p = if (File(dir, id).isFile || !data.isFile) null else readChunkMap(f)
                        if (p == null) { delete(f); delete(data); continue }
                        partials[id] = p
                        found += data to (id to p.filledBytes)
                    }
                    f.name.endsWith(STREAM) -> if (!File(dir, f.name.removeSuffix(STREAM) + CHUNKS).isFile) delete(f) // no map: unusable
                    // Every whole file is counted, so one an earlier run couldn't delete is trimmed with the rest.
                    else -> found += f to (f.name to f.length())
                }
            }
            found.sortedBy { it.first.lastModified() }.forEach { (_, e) -> entries[e.first] = e.second }
            evict(keep = null)
        }
    }

    /**
     * The attachment's file, downloaded first unless cached, reporting (bytes so far, [Attachment.sizeBytes]) to
     * [onProgress] while it downloads. A clip streamed in part is completed with ranges, never fetched whole again.
     * Throws the [RelayException] of a failed download (NOT_FOUND: its message was deleted), and NETWORK
     * "incomplete_download" when fewer or more bytes than the attachment's size arrived.
     */
    suspend fun get(att: Attachment, api: RelayApi, onProgress: (Long, Long) -> Unit = { _, _ -> }): File =
        file(att.fileId, api, att.sizeBytes) { onProgress(it, att.sizeBytes) }

    /** The attachment's thumbnail (null when it has none), downloaded first unless cached. */
    suspend fun thumbnail(att: Attachment, api: RelayApi): File? = att.thumbFileId?.let { file(it, api, null) {} }

    /** The attachment's poster frame (null when it has none), downloaded first unless cached. */
    suspend fun poster(att: Attachment, api: RelayApi): File? = att.posterFileId?.let { file(it, api, null) {} }

    /** Bytes [from]..[to] (inclusive) of the attachment's file: see [readRange]. */
    suspend fun readRange(att: Attachment, from: Long, to: Long, api: RelayApi): ByteArray = readRange(att.fileId, att.sizeBytes, from, to, api)

    /**
     * Bytes [from]..[to] (inclusive) of chat file [fileId] of [sizeBytes] bytes. What is cached is read from disk; the
     * missing chunks are fetched from the relay ([RelayApi.chatFileRange], one request per gap) and kept, so the same
     * bytes never come over the network twice while they stay cached. Throws the relay's [RelayException] (NOT_FOUND:
     * deleted), keeping every chunk that arrived before it; IllegalArgumentException for a range outside the file.
     */
    suspend fun readRange(fileId: String, sizeBytes: Long, from: Long, to: Long, api: RelayApi): ByteArray {
        checkId(fileId)
        require(from in 0..to && to < sizeBytes) { "range $from-$to is outside a file of $sizeBytes bytes" }
        require(to - from < Int.MAX_VALUE) { "range too long" }
        return withFile(fileId) {
            val gen = generation
            val whole = File(dir, fileId)
            if (synchronized(lock) { entries[fileId] != null && partials[fileId] == null } && whole.isFile) {
                return@withFile readBytes(whole, from, to, gen)
            }
            val p = partialFor(fileId, sizeBytes, gen)
            fill(fileId, p, (from / chunkBytes).toInt(), (to / chunkBytes).toInt(), api, gen) {}
            if (p.complete) promote(fileId, p, gen)
            readBytes(if (p.complete) whole else File(dir, fileId + STREAM), from, to, gen)
        }
    }

    /** How many bytes of [fileId] are on this device: all of it once cached whole, the chunks so far while streaming. */
    fun cachedBytes(fileId: String): Long = synchronized(lock) {
        partials[fileId]?.filledBytes ?: if (entries.containsKey(fileId)) File(dir, fileId).length() else 0L
    }

    /** True when all of [fileId] is on this device. */
    fun isCached(fileId: String): Boolean = synchronized(lock) {
        entries.containsKey(fileId) && partials[fileId] == null && File(dir, fileId).isFile
    }

    /** What everything cached takes on disk. */
    fun totalBytes(): Long = synchronized(lock) { entries.values.sum() }

    /** Changes the cap; lowering it evicts at once (least recently used first, never what is pinned). */
    fun setCapBytes(bytes: Long) {
        require(bytes >= 0) { "cap must not be negative" }
        synchronized(lock) {
            capBytes = bytes
            evict(keep = null)
        }
    }

    /** Keeps [fileId] from being evicted until a matching [unpin]; pins count, so two bubbles can show the same file. */
    fun pin(fileId: String) = synchronized(lock) { pins[fileId] = (pins[fileId] ?: 0) + 1 }

    fun unpin(fileId: String) = synchronized(lock) {
        val n = (pins[fileId] ?: return@synchronized) - 1
        if (n > 0) pins[fileId] = n
        else {
            pins.remove(fileId)
            evict(keep = null) // a pinned video over the cap goes now
        }
    }

    /**
     * Deletes everything cached, what is pinned or being fetched included (sign-out, account switch, another relay, a
     * reset), and bumps [generation] so a fetch already under way keeps nothing and fails with NETWORK "cleared". A file
     * that can't be deleted yet (still open) stays counted, so a later eviction or clear deletes it.
     */
    fun clear() = synchronized(lock) {
        generation++
        dir.listFiles().orEmpty().forEach { f -> delete(f) }
        partials.keys.retainAll { File(dir, it + STREAM).exists() }
        entries.keys.retainAll { File(dir, it).exists() || it in partials }
    }

    /**
     * Settings → *Clear clips*: deletes everything cached except what is in use, a pinned id (a bubble on screen, the clip
     * playing) or one being fetched right now, which stays whole and consistent. Use [clear] to wipe all of it.
     */
    fun clearUnused() = synchronized(lock) {
        val keep = pins.filterValues { it > 0 }.keys + active.keys
        dir.listFiles().orEmpty().forEach { f -> if (f.name.substringBefore('.') !in keep) delete(f) }
        partials.keys.retainAll { it in keep || File(dir, it + STREAM).exists() }
        entries.keys.retainAll { it in keep || File(dir, it).exists() || it in partials }
    }

    /** Throws NETWORK "cleared" when [clear] ran since generation [gen] (or [p] is no longer [id]'s partial). Holding [lock]. */
    private fun checkCurrent(id: String, gen: Long, p: Partial? = null) {
        if (gen != generation || (p != null && partials[id] !== p)) throw RelayException(RelayErrorKind.NETWORK, "cleared")
    }

    private fun checkId(id: String) =
        require(id.isNotEmpty() && id.all { it.isLetterOrDigit() || it == '-' || it == '_' }) { "unexpected file id $id" }

    /** Runs [block] holding [id]'s lock, with [id] safe from eviction meanwhile. */
    private suspend fun <T> withFile(id: String, block: suspend () -> T): T =
        downloads.computeIfAbsent(id) { Mutex() }.withLock {
            synchronized(lock) { active[id] = (active[id] ?: 0) + 1 }
            try {
                block()
            } finally {
                synchronized(lock) { val n = (active[id] ?: 1) - 1; if (n > 0) active[id] = n else active.remove(id) }
            }
        }

    /** [id]'s file, downloaded unless cached; a download must come to [expectedBytes] when that is known. */
    private suspend fun file(id: String, api: RelayApi, expectedBytes: Long?, onProgress: (Long) -> Unit): File {
        checkId(id)
        val target = File(dir, id)
        return withFile(id) {
            val gen = generation
            val hit = synchronized(lock) { entries[id] != null && partials[id] == null && target.isFile } // the lookup marks it used
            if (hit) {
                target.setLastModified(System.currentTimeMillis()) // the order after a restart
                return@withFile target
            }
            // Streamed in part: fetch only the rest.
            synchronized(lock) { partials[id] }?.let { p ->
                if (expectedBytes == null || p.total == expectedBytes) {
                    fill(id, p, 0, p.chunks - 1, api, gen, onProgress)
                    promote(id, p, gen)
                    return@withFile target
                }
            }
            val part = File(dir, id + PART)
            try {
                api.downloadChatFile(id, part, onProgress)
                withContext(Dispatchers.IO) {
                    if (expectedBytes != null && part.length() != expectedBytes) {
                        throw RelayException(RelayErrorKind.NETWORK, "incomplete_download")
                    }
                    synchronized(lock) {
                        checkCurrent(id, gen) // cleared meanwhile: the download is someone else's now
                        Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                        dropPartial(id)
                        entries[id] = target.length()
                        evict(keep = id)
                    }
                }
            } catch (e: Throwable) {
                withContext(NonCancellable) { part.delete() }
                throw e
            }
            target
        }
    }

    /** [id]'s partial of [total] bytes, a new one (starting over) when there is none or it was for another size. */
    private suspend fun partialFor(id: String, total: Long, gen: Long): Partial {
        synchronized(lock) { partials[id] }?.let { if (it.total == total) return it }
        return withContext(Dispatchers.IO) {
            synchronized(lock) {
                checkCurrent(id, gen)
                val p = Partial(total)
                File(dir, id + STREAM).delete()
                writeChunkMap(id, p)
                partials[id] = p
                entries[id] = 0L
                p
            }
        }
    }

    /** Fetches the chunks of [p] in [first]..[last] that are missing, a request per gap, keeping each as it arrives. */
    private suspend fun fill(id: String, p: Partial, first: Int, last: Int, api: RelayApi, gen: Long, onProgress: (Long) -> Unit) {
        val maxRun = maxOf(1, MAX_RUN_BYTES / chunkBytes)
        var i = first
        onProgress(p.filledBytes)
        while (i <= last) {
            if (p.filled[i]) { i++; continue }
            var end = i
            while (end + 1 <= last && !p.filled[end + 1] && end + 1 - i < maxRun) end++
            val from = i.toLong() * chunkBytes
            val to = minOf((end + 1).toLong() * chunkBytes, p.total) - 1
            val bytes = api.chatFileRange(id, from, to)
            if (bytes.size.toLong() != to - from + 1) throw RelayException(RelayErrorKind.NETWORK, "incomplete_download")
            // Written under the lock after checking the generation, so a clear() can't slip in between and leave a
            // chunk map claiming chunks it deleted (or the previous person's bytes back on disk).
            withContext(Dispatchers.IO + NonCancellable) {
                synchronized(lock) {
                    checkCurrent(id, gen, p)
                    RandomAccessFile(File(dir, id + STREAM), "rw").use { raf -> raf.seek(from); raf.write(bytes) }
                    p.filled.set(i, end + 1)
                    writeChunkMap(id, p)
                    entries[id] = p.filledBytes
                    evict(keep = id)
                }
            }
            onProgress(p.filledBytes)
            i = end + 1
        }
    }

    /** Turns [id]'s finished stream into its whole file. */
    private suspend fun promote(id: String, p: Partial, gen: Long) = withContext(Dispatchers.IO + NonCancellable) {
        synchronized(lock) {
            checkCurrent(id, gen, p)
            Files.move(File(dir, id + STREAM).toPath(), File(dir, id).toPath(), StandardCopyOption.REPLACE_EXISTING)
            delete(File(dir, id + CHUNKS))
            partials.remove(id)
            entries[id] = p.total
            evict(keep = id)
        }
    }

    /** Forgets [id]'s partial and deletes its files (it was replaced by the whole file). */
    private fun dropPartial(id: String) {
        if (partials.remove(id) == null) return
        delete(File(dir, id + STREAM))
        delete(File(dir, id + CHUNKS))
    }

    /** Bytes [from]..[to] of [file]; NETWORK "cleared" when [clear] took it away since generation [gen]. */
    private suspend fun readBytes(file: File, from: Long, to: Long, gen: Long): ByteArray = withContext(Dispatchers.IO) {
        try {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(from)
                ByteArray((to - from + 1).toInt()).also { raf.readFully(it) }
            }
        } catch (e: java.io.IOException) {
            if (gen != generation) throw RelayException(RelayErrorKind.NETWORK, "cleared", e)
            throw e
        }
    }

    /** The chunk map of a stream: its size, the chunk size it was made with, then the chunks there. */
    private fun writeChunkMap(id: String, p: Partial) {
        val bits = synchronized(lock) { p.filled.toByteArray() }
        val tmp = File(dir, "$id$CHUNKS.tmp$PART")
        DataOutputStream(tmp.outputStream().buffered()).use { out ->
            out.writeLong(p.total); out.writeInt(chunkBytes); out.writeInt(bits.size); out.write(bits)
        }
        Files.move(tmp.toPath(), File(dir, id + CHUNKS).toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    /** The [Partial] [file] describes, or null when it is unreadable or was made with another chunk size. */
    private fun readChunkMap(file: File): Partial? = try {
        DataInputStream(file.inputStream().buffered()).use { inp ->
            val total = inp.readLong()
            val chunk = inp.readInt()
            val bits = ByteArray(inp.readInt()).also { inp.readFully(it) }
            if (total <= 0 || chunk != chunkBytes) null else Partial(total, BitSet.valueOf(bits))
        }
    } catch (e: Exception) {
        null
    }

    /**
     * Deletes the least recently used unpinned entries (never [keep], nor one being fetched) until the cache fits its cap.
     * One that can't be deleted (still open) stays counted, to go at a later eviction.
     */
    private fun evict(keep: String?) {
        var total = entries.values.sum()
        val it = entries.entries.iterator()
        while (total > capBytes && it.hasNext()) {
            val (id, size) = it.next()
            if (id == keep || (pins[id] ?: 0) > 0 || id in active) continue
            if (id in partials) {
                val data = File(dir, id + STREAM)
                if (!delete(data) && data.exists()) continue
                delete(File(dir, id + CHUNKS))
                partials.remove(id)
            } else {
                val file = File(dir, id)
                if (!delete(file) && file.exists()) continue
            }
            it.remove()
            total -= size
        }
    }

    companion object {
        /** Settings' default for Keep recent clips: 1 GB. */
        const val DEFAULT_CAP_BYTES: Long = 1L shl 30
        /** What Settings → Keep recent clips offers ([Messages.clipCap] names each). */
        val CAP_CHOICES: List<Long> = listOf(256L shl 20, 512L shl 20, 1L shl 30, 2L shl 30, 5L shl 30)
        /** Streaming fetches and keeps clips in chunks of 256 KiB. */
        const val STREAM_CHUNK_BYTES: Int = 256 * 1024
        /** One ranged request fetches at most this much (a long gap goes as several). */
        private const val MAX_RUN_BYTES = 4 * 1024 * 1024
        private const val PART = ".part"
        private const val STREAM = ".stream"
        private const val CHUNKS = ".chunks"
    }
}
