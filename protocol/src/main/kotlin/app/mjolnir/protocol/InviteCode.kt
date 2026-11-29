package app.mjolnir.protocol

import java.security.SecureRandom
import kotlin.random.Random
import kotlin.random.asKotlinRandom

/**
 * Invite links to a space: `https://<relay>/i/<CODE>`, where the code is 8 characters from [ALPHABET] (no 0/O, 1/I).
 * The choices an invite may be made with are [EXPIRY_MINUTES] (null: never) and [MAX_USES] (null: unlimited).
 */
object InviteCode {
    const val ALPHABET: String = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    const val LENGTH = 8
    const val DEFAULT_EXPIRY_MINUTES = 10080
    val EXPIRY_MINUTES: List<Int?> = listOf(30, 60, 360, 1440, 10080, null)
    val MAX_USES: List<Int?> = listOf(1, 5, 10, 25, 100, null)

    /** The path of an invite's page on the relay. */
    fun path(code: String): String = "/i/$code"

    fun generate(random: Random = SecureRandom().asKotlinRandom()): String =
        buildString { repeat(LENGTH) { append(ALPHABET[random.nextInt(ALPHABET.length)]) } }

    /**
     * The code in [input]: a bare code (any case, spaces and dashes ignored) or a link with `/i/<code>` in it (anything
     * after the code, like a query, is ignored). Null when there is none.
     */
    fun extract(input: String): String? {
        var s = input.trim()
        val at = s.lastIndexOf("/i/")
        if (at >= 0) {
            s = s.substring(at + 3)
            val end = s.indexOfFirst { it == '/' || it == '?' || it == '#' }
            if (end >= 0) s = s.substring(0, end)
        } else if ('/' in s) {
            return null
        }
        val code = s.uppercase().filter { it != ' ' && it != '-' }
        return code.takeIf { it.length == LENGTH && it.all { c -> c in ALPHABET } }
    }
}
