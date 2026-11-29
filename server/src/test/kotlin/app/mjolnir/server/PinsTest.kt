package app.mjolnir.server

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PinsTest {
    private val pepper = ByteArray(32) { it.toByte() }

    @Test fun hashVerifiesAndRejectsWrong() {
        val h = PinHasher(pepper)
        val stored = h.hash("120943")
        assertTrue(h.verify("120943", stored))
        assertFalse(h.verify("120944", stored))
        assertFalse(h.verify("120943", "garbage"))
    }

    @Test fun hashFormatIsArgon2id() {
        val stored = PinHasher(pepper).hash("120943")
        assertTrue(stored.startsWith("argon2id\$v=19\$m=19456,t=2,p=1\$"), stored)
        assertEquals(5, stored.split('$').size)
        assertTrue(stored != PinHasher(pepper).hash("120943"), "salt must differ")
    }

    @Test fun differentPepperFailsVerify() {
        val stored = PinHasher(pepper).hash("120943")
        assertFalse(PinHasher(ByteArray(32) { 9 }).verify("120943", stored))
    }

    @Test fun weakPinsRefused() {
        for (p in listOf("000000", "999999", "123456", "012345", "456789", "987654", "543210")) assertTrue(weakPin(p), p)
        for (p in listOf("120943", "112233")) assertFalse(weakPin(p), p)
    }

    @Test fun pinFormat() {
        assertTrue(validPinFormat("120943"))
        for (p in listOf("12345", "1234567", "12a456", "", "١٢٣٤٥٦")) assertFalse(validPinFormat(p), p)
    }

    @Test fun pepperFileCreatedOnceAndReused() {
        val dir = createTempDirectory().toFile()
        val first = loadPepper(null, dir)
        assertEquals(32, first.size)
        assertTrue(File(dir, "pin-pepper").isFile)
        assertContentEquals(first, loadPepper(null, dir))
        assertContentEquals(first, loadPepper("  ", dir))
    }

    @Test fun envPepperUsedWhenLongEnough() {
        val dir = createTempDirectory().toFile()
        val env = "x".repeat(32)
        assertContentEquals(env.toByteArray(), loadPepper(env, dir))
        assertFalse(File(dir, "pin-pepper").exists())
    }

    @Test fun envPepperUnder32CharsRejected() {
        assertFailsWith<IllegalArgumentException> { loadPepper("short", createTempDirectory().toFile()) }
    }

    @Test fun verifyDummyDoesNotThrow() = PinHasher(pepper).verifyDummy()
}
