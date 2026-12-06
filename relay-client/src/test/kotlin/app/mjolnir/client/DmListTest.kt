package app.mjolnir.client

import app.mjolnir.protocol.ChatKind
import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.Peer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The DM list, as in the owner's reference: rows, their second lines, the group avatar and the search. */
class DmListTest {
    private val now = 1_700_000_000_000L
    private val ann = Peer("ann", "Ann", DeviceKind.PC)
    private val bo = Peer("bo", "Bo", DeviceKind.PHONE)
    private val cy = Peer("cy", "Cy", DeviceKind.PC)
    private val di = Peer("di", "Di", DeviceKind.PC)

    private fun chat(id: String, kind: ChatKind) = ChatSummary(id, "", "", "", "", 1, 0, true, null, kind = kind)

    @Test fun copy() {
        assertEquals("Find or start a conversation", Messages.FIND_OR_START_CONVERSATION)
        assertEquals("3 Members", Messages.groupMembers(3))
        assertEquals("1 Member", Messages.groupMembers(1))
        assertEquals("Message Bo", Messages.messagePerson("Bo"))
    }

    @Test fun secondLineOnlyWhenThereIsOne() {
        val rooms = mapOf("r1" to "Lounge")
        // In voice wins; away says since when; online and offline have none.
        assertEquals("In voice: Lounge", dmRowLine(Presence(true, null, voiceRoomId = "r1"), rooms::get, now))
        assertEquals("Away · active 12m ago", dmRowLine(Presence(true, null, away = true, activeAtMs = now - 12 * 60_000), rooms::get, now))
        assertNull(dmRowLine(Presence(true, null), rooms::get, now))
        assertNull(dmRowLine(Presence(false, now - 60_000), rooms::get, now))
        assertNull(dmRowLine(null, rooms::get, now))
        assertNull(dmRowLine(Presence(true, null, voiceRoomId = "unknown"), rooms::get, now), "a room this device can't name says nothing")
    }

    @Test fun groupAvatarIsTwoOtherMembers() {
        assertEquals(listOf(bo, cy), groupFaces(listOf(ann, bo, cy, di), "ann"))
        assertEquals(listOf(bo), groupFaces(listOf(ann, bo), "ann"))
        assertEquals(emptyList(), groupFaces(emptyList(), "ann"))
    }

    @Test fun findFiltersDmsAndOffersNewOnes() {
        val dmBo = chat("d1", ChatKind.DM)
        val group = chat("g1", ChatKind.GROUP_DM)
        val labelled = listOf(dmBo to "Bo", group to "Bo, Cy")
        val friends = listOf(bo, cy, di)
        // Everything, with no query: the conversations only.
        assertEquals(listOf<ConversationMatch>(ConversationMatch.Open(dmBo, "Bo"), ConversationMatch.Open(group, "Bo, Cy")),
            findConversations("", labelled, friends, dmPartners = setOf("bo")) { it.name })
        // "c": the group (Cy is in it) and a new DM with Cy, who has none yet.
        assertEquals(listOf(ConversationMatch.Open(group, "Bo, Cy"), ConversationMatch.Start(cy, "Cy")),
            findConversations("c", labelled, friends, dmPartners = setOf("bo")) { it.name })
        // Bo already has a DM: it is found, not offered again.
        assertEquals(listOf<ConversationMatch>(ConversationMatch.Open(dmBo, "Bo"), ConversationMatch.Open(group, "Bo, Cy")),
            findConversations("bo", labelled, friends, dmPartners = setOf("bo")) { it.name })
        assertEquals(listOf<ConversationMatch>(ConversationMatch.Start(di, "Di")), findConversations(" DI ", labelled, friends, setOf("bo")) { it.name })
    }
}
