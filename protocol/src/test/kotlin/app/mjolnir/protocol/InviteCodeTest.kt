package app.mjolnir.protocol

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InviteCodeTest {
    @Test fun generatesEightFromTheAlphabet() {
        assertEquals("ABCDEFGHJKLMNPQRSTUVWXYZ23456789", InviteCode.ALPHABET)
        repeat(200) {
            val c = InviteCode.generate(Random(it))
            assertEquals(8, c.length); assertTrue(c.all { ch -> ch in InviteCode.ALPHABET }, c)
        }
    }

    @Test fun extractsFromCodeOrLink() {
        assertEquals("ABCD2345", InviteCode.extract("ABCD2345"))
        assertEquals("ABCD2345", InviteCode.extract("  abcd-2345 "))
        assertEquals("ABCD2345", InviteCode.extract("https://relay.example.com/i/ABCD2345"))
        assertEquals("ABCD2345", InviteCode.extract("http://relay.example.com:8080/i/abcd2345/?x=1#y"))
        assertEquals("ABCD2345", InviteCode.extract("relay.example.com/i/ABCD2345"))
        assertNull(InviteCode.extract(""))
        assertNull(InviteCode.extract("ABCD234"))   // too short
        assertNull(InviteCode.extract("ABCD23450")) // too long
        assertNull(InviteCode.extract("ABCD2341"))  // 1 is not in the alphabet
        assertNull(InviteCode.extract("https://relay.example.com/g/ABCD2345"))
    }

    @Test fun requestDefaultsAndNewPresenceFields() {
        assertEquals(CreateInviteRequest(10080, null), MjolnirJson.decodeFromString(CreateInviteRequest.serializer(), "{}"))
        assertEquals(CreateInviteRequest(null, 5), MjolnirJson.decodeFromString(CreateInviteRequest.serializer(), """{"expiresInMinutes":null,"maxUses":5}"""))
        val old = MjolnirJson.decodeFromString(RelayEvent.serializer(), """{"type":"presence","deviceId":"a","online":true}""") as RelayEvent.PresenceChanged
        assertEquals(false, old.away); assertNull(old.activeAtMs)
        val peer = MjolnirJson.decodeFromString(Peer.serializer(), """{"deviceId":"a","name":"A","kind":"PC"}""")
        assertEquals(false, peer.away); assertNull(peer.activeAtMs)
    }
}
