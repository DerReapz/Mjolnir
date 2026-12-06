package app.mjolnir.client

import app.mjolnir.protocol.Category
import app.mjolnir.protocol.ChatKind
import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.SpaceRef
import app.mjolnir.protocol.VoiceRoom
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

/** Item 3 on the client: personal pins, their state, and the Pinned group. */
class PinsClientTest {
    @Test fun pinsGoThroughTheRelayAndFollowTheAccount() = clientTest {
        val admin = newDevice("Admin", DeviceKind.PC)
        val ann = newDevice("Ann", DeviceKind.PC)
        val annPhone = secondDevice(ann, "Pixel 8", DeviceKind.PHONE)
        val space = admin.api.createSpace("Crew")
        joinSpace(admin, space.id, ann)
        val general = admin.api.chats(space.id).single { it.name == "general" }
        val room = admin.api.voiceRooms(space.id).first()
        val scope = CoroutineScope(SupervisorJob())
        try {
            val pc = PinsController({ ann.api }, scope)
            val phone = PinsController({ annPhone.api }, scope)
            pc.refresh(space.id)
            assertEquals(emptyList(), pc.pinsOf(space.id))
            pc.pin(space.id, room.id)
            pc.pin(space.id, general.id)
            pc.pin(space.id, room.id) // already pinned: stays where it is
            assertEquals(listOf(room.id, general.id), pc.pinsOf(space.id))
            assertTrue(pc.isPinned(space.id, general.id))
            phone.refresh(space.id)
            assertEquals(listOf(room.id, general.id), phone.pinsOf(space.id))
            phone.reorder(space.id, listOf(general.id, room.id))
            phone.unpin(space.id, room.id)
            pc.refresh(space.id)
            assertEquals(listOf(general.id), pc.pinsOf(space.id))
            assertFalse(pc.isPinned(space.id, room.id))
            // Someone else's pins are their own.
            val adminPins = PinsController({ admin.api }, scope)
            adminPins.refresh(space.id)
            assertEquals(emptyList(), adminPins.pinsOf(space.id))
            assertTrue(pc.available.value)
        } finally {
            scope.cancel()
        }
    }

    @Test fun stateFollowsEventsAndActionsAreOptimistic() = runTest {
        val api = FakeRelayApi()
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        val pins = PinsController({ api }, scope)
        api.spacePins["s1"] = listOf("c1")
        pins.refresh("s1")
        assertEquals(mapOf("s1" to listOf("c1")), pins.pins.value)
        // Another device of the same person changed them.
        pins.onEvent(RelayEvent.PinsChanged("s1", listOf("r1", "c1")))
        assertEquals(listOf("r1", "c1"), pins.pinsOf("s1"))
        // A deleted channel or room leaves at once, before the relay says so.
        pins.onEvent(RelayEvent.ChatDeleted("c1"))
        assertEquals(listOf("r1"), pins.pinsOf("s1"))
        pins.onEvent(RelayEvent.VoiceRoomDeleted("s1", "r1"))
        assertEquals(emptyList(), pins.pinsOf("s1"))
        // A refused change puts back what was there and throws.
        api.spacePins["s1"] = listOf("c2")
        pins.refresh("s1")
        api.failAllWith = RelayException(RelayErrorKind.NETWORK, "offline")
        assertFailsWith<RelayException> { pins.pin("s1", "c3") }
        assertEquals(listOf("c2"), pins.pinsOf("s1"))
        api.failAllWith = null
        // The relay's answer is what stays (it drops what this person can't see).
        api.pinsFilter = { ids -> ids - "hidden" }
        pins.pin("s1", "hidden")
        assertEquals(listOf("c2"), pins.pinsOf("s1"))
        // A reconnect re-reads every server it knows; a deleted server is forgotten.
        api.spacePins["s1"] = listOf("c9")
        pins.onEvent(RelayEvent.Connected)
        assertEquals(listOf("c9"), pins.pinsOf("s1"))
        pins.onEvent(RelayEvent.SpaceDeleted(SpaceRef("s1", "Crew")))
        assertEquals(emptyMap(), pins.pins.value)
        pins.refresh("s1")
        pins.clear()
        assertEquals(emptyMap(), pins.pins.value)
    }

    @Test fun anOlderRelayHasNoPins() = runTest {
        val api = object : RelayApi by FakeRelayApi() {
            override suspend fun pins(spaceId: String): List<String> = throw RelayException(RelayErrorKind.NOT_FOUND, "HTTP 404")
        }
        val pins = PinsController({ api }, CoroutineScope(UnconfinedTestDispatcher(testScheduler)))
        assertTrue(pins.available.value)
        pins.refresh("s1")
        assertFalse(pins.available.value) // the apps hide Pin to top
        assertEquals(emptyList(), pins.pinsOf("s1"))
        // Not being a member of a server (the relay's own not_found) says nothing about pins.
        val member = object : RelayApi by FakeRelayApi() {
            override suspend fun pins(spaceId: String): List<String> = throw RelayException(RelayErrorKind.NOT_FOUND, "not_found")
        }
        val p2 = PinsController({ member }, CoroutineScope(UnconfinedTestDispatcher(testScheduler)))
        p2.refresh("s1")
        assertTrue(p2.available.value)
    }

    private fun chat(id: String, cat: String?) = ChatSummary(id, "s1", "Crew", id, "owner", 0, 0, true, null, ChatKind.OPEN, categoryId = cat)
    private fun room(id: String, cat: String?) = VoiceRoom(id, "s1", id, "owner", emptyList(), categoryId = cat)

    @Test fun pinnedGroupInPinOrderAndOutOfItsCategory() {
        val chats = listOf(chat("c1", "k1"), chat("c2", "k1"), chat("c3", "k2"))
        val rooms = listOf(room("r1", "k1"), room("r2", "k2"))
        val items = pinnedItems(listOf("r2", "gone", "c3", "c1"), chats, rooms)
        assertEquals(listOf("r2", "c3", "c1"), items.map { it.id })
        assertEquals(PinnedItem.Room(rooms[1]), items[0])
        assertEquals(PinnedItem.Channel(chats[2]), items[1])
        val tree = listOf(
            CategoryItems(Category("k1", "A", 0), listOf(chats[0], chats[1]), listOf(rooms[0])),
            CategoryItems(Category("k2", "B", 1), listOf(chats[2]), listOf(rooms[1])),
        )
        val rest = withoutPinned(tree, setOf("c1", "r2"))
        assertEquals(listOf(listOf("c2"), listOf("c3")), rest.map { c -> c.chats.map { it.id } })
        assertEquals(listOf(listOf("r1"), emptyList()), rest.map { c -> c.rooms.map { it.id } })
        assertEquals(listOf("k1", "k2"), rest.map { it.category?.id }) // a category emptied by pins still shows
    }
}
