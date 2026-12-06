package app.mjolnir.protocol

/* HTTP byte ranges, read the same way by the relay's file downloads and the apps' local media server. */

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
