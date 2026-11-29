package app.mjolnir.server

import app.mjolnir.protocol.Limits
import java.util.Locale

object Names {
    private val usernameRe = Regex("[a-z0-9._-]{${Limits.MIN_USERNAME_LENGTH},${Limits.MAX_USERNAME_LENGTH}}")
    private val spaces = Regex("[\\s\\p{Z}]+")

    /** Invisible and bidi-control characters refused in display names. */
    private fun invisible(cp: Int) =
        cp in 0x200B..0x200F || cp in 0x202A..0x202E || cp in 0x2060..0x2069 || cp == 0xFEFF

    /** The lower-case username, or null when [raw] is not 3-24 characters of `a-z 0-9 . _ -` (case aside). */
    fun username(raw: String): String? = raw.lowercase(Locale.ROOT).takeIf { usernameRe.matches(it) }

    /** [raw] trimmed with inner whitespace collapsed to one space, or null when empty, too long or holding invisible characters. */
    fun displayName(raw: String): String? {
        if (raw.codePoints().anyMatch { invisible(it) }) return null
        val s = raw.replace(spaces, " ").trim()
        return s.takeIf { it.isNotEmpty() && it.codePointCount(0, it.length) <= Limits.MAX_DISPLAY_NAME_LENGTH }
    }

    /** Comparison key: lower-case, trimmed, whitespace collapsed. */
    fun key(s: String): String = s.replace(spaces, " ").trim().lowercase(Locale.ROOT)
}
