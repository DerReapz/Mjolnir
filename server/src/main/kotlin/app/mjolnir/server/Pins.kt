package app.mjolnir.server

import app.mjolnir.protocol.Limits
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Semaphore
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private const val MEMORY_KIB = 19456
private const val ITERATIONS = 2
private const val PARALLELISM = 1
private const val SALT_BYTES = 16
private const val HASH_BYTES = 32
private const val PREFIX = "argon2id\$v=19\$m=$MEMORY_KIB,t=$ITERATIONS,p=$PARALLELISM\$"

/** Each derivation holds about 19 MiB; this many at once at most, so a burst of sign-ins cannot exhaust the heap. */
const val MAX_CONCURRENT_ARGON2 = 2

/**
 * Argon2id over `HMAC-SHA256(pepper, pin)`. A PIN is never logged. At most [MAX_CONCURRENT_ARGON2] derivations run at
 * once across [hash], [verify] and [verifyDummy]; further callers (already on `Dispatchers.IO`) wait their turn.
 */
open class PinHasher(private val pepper: ByteArray) {
    private val random = SecureRandom()
    private val permits = Semaphore(MAX_CONCURRENT_ARGON2, true)
    private val b64 = Base64.getEncoder().withoutPadding()
    private val dummyHash: String by lazy { hash("000000") }

    private fun limitedDerive(pin: String, salt: ByteArray): ByteArray {
        permits.acquire()
        try {
            return derive(pin, salt)
        } finally {
            permits.release()
        }
    }

    /** One raw derivation; always called through [limitedDerive]. Open for tests. */
    protected open fun derive(pin: String, salt: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(pepper, "HmacSHA256")) }
        val input = mac.doFinal(pin.toByteArray(Charsets.UTF_8))
        val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withMemoryAsKB(MEMORY_KIB).withIterations(ITERATIONS).withParallelism(PARALLELISM)
            .withSalt(salt).build()
        val out = ByteArray(HASH_BYTES)
        Argon2BytesGenerator().apply { init(params) }.generateBytes(input, out)
        return out
    }

    fun hash(pin: String): String {
        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        return PREFIX + b64.encodeToString(salt) + "\$" + b64.encodeToString(limitedDerive(pin, salt))
    }

    fun verify(pin: String, stored: String): Boolean {
        if (!stored.startsWith(PREFIX)) return false
        val parts = stored.removePrefix(PREFIX).split('$')
        if (parts.size != 2) return false
        return try {
            val dec = Base64.getDecoder()
            val salt = dec.decode(parts[0])
            val expected = dec.decode(parts[1])
            expected.size == HASH_BYTES && MessageDigest.isEqual(limitedDerive(pin, salt), expected)
        } catch (e: IllegalArgumentException) {
            false
        }
    }

    /** Costs one verify, for a sign-in with an unknown username, so the timing matches. */
    open fun verifyDummy() {
        verify("000000", dummyHash)
    }
}

/**
 * `MJOLNIR_PIN_PEPPER` (at least 32 characters) if set, else 32 random bytes kept in `<dataDir>/pin-pepper`, created on
 * the first start. When the file is missing but [accountsExist], a new pepper would silently break every PIN, so this
 * refuses ([IllegalStateException]) unless the owner opted in with [regenerate].
 */
fun loadPepper(env: String?, dataDir: File, accountsExist: Boolean = false, regenerate: Boolean = false): ByteArray {
    if (!env.isNullOrBlank()) {
        require(env.length >= 32) { "MJOLNIR_PIN_PEPPER must be at least 32 characters" }
        return env.toByteArray(Charsets.UTF_8)
    }
    val file = File(dataDir, "pin-pepper")
    if (!file.exists()) {
        check(!accountsExist || regenerate) {
            "The PIN pepper file ${file.absolutePath} is missing, but this database has accounts. A new pepper would make " +
                "every PIN stop working. Restore the pin-pepper file from your backup (or set MJOLNIR_PIN_PEPPER to the " +
                "pepper the relay used). Only if the old pepper is lost for good, start once with " +
                "MJOLNIR_PIN_PEPPER_REGENERATE=1 to make a new one, then reset each person's PIN with --reset-pin."
        }
        dataDir.mkdirs()
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val path = file.toPath()
        try {
            Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        } catch (e: UnsupportedOperationException) {
            // No POSIX permissions here: narrow them as far as the OS allows.
            Files.createFile(path)
            file.setReadable(false, false); file.setReadable(true, true)
            file.setWritable(false, false); file.setWritable(true, true)
        }
        Files.write(path, bytes)
    }
    val bytes = file.readBytes()
    check(bytes.size >= 32) { "${file.path} is too short; delete it only if you accept that every PIN is invalidated" }
    return bytes
}

/** Six ASCII digits. */
fun validPinFormat(pin: String): Boolean = pin.length == Limits.PIN_LENGTH && pin.all { it in '0'..'9' }

/** All the same digit, or a straight run of six consecutive digits up or down. */
fun weakPin(pin: String): Boolean {
    if (!validPinFormat(pin)) return false
    val steps = pin.zipWithNext { a, b -> b - a }
    return steps.all { it == 0 } || steps.all { it == 1 } || steps.all { it == -1 }
}

/** The pepper for `main` and `--reset-pin`: [loadPepper], refusing a silent new pepper when [store] has accounts. */
fun startupPepper(store: Store, dataDir: File, getenv: (String) -> String?): ByteArray =
    loadPepper(
        getenv("MJOLNIR_PIN_PEPPER"),
        dataDir,
        accountsExist = store.rowCount("accounts") > 0,
        regenerate = getenv("MJOLNIR_PIN_PEPPER_REGENERATE") == "1",
    )
