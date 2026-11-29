package app.mjolnir.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NamesTest {
    @Test fun usernameRules() {
        assertEquals("fred", Names.username("Fred"))
        assertNull(Names.username("fr"))
        assertNull(Names.username("a b"))
        assertNull(Names.username("a".repeat(25)))
        assertEquals("a".repeat(24), Names.username("a".repeat(24)))
        assertEquals("fred.s_1-x", Names.username("fred.s_1-x"))
        assertNull(Names.username("fréd"))
    }

    @Test fun displayNameTrimsAndCollapses() {
        assertEquals("Fred Smith", Names.displayName("  Fred \t  Smith "))
        assertEquals("a", Names.displayName("a"))
        assertNull(Names.displayName("   "))
        assertNull(Names.displayName(""))
        assertEquals("x".repeat(40), Names.displayName("x".repeat(40)))
        assertNull(Names.displayName("x".repeat(41)))
    }

    @Test fun bidiAndInvisibleRefused() {
        for (cp in listOf(0x200B, 0x200F, 0x202A, 0x202E, 0x2060, 0x2069, 0xFEFF)) {
            assertNull(Names.displayName("fr${String(Character.toChars(cp))}ed"), cp.toString(16))
        }
    }

    @Test fun keyIsCaseAndSpaceInsensitive() {
        assertEquals(Names.key("Fred  Smith "), Names.key(" fred smith"))
        assertEquals("fred smith", Names.key("FRED   SMITH"))
    }
}
