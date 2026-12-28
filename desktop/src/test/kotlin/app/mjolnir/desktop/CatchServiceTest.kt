@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package app.mjolnir.desktop

import app.mjolnir.client.*
import app.mjolnir.protocol.*
import kotlin.test.*
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class CatchServiceTest {
    private val phone = Peer("ph", "Pixel 8", DeviceKind.PHONE)

    // a Connected event drains the inbox
    @Test fun drainsOnConnect() = runTest {
        val api = FakeRelayApi().apply { inbox += delivery("d1") }; val handled = mutableListOf<String>()
        val svc = CatchService(api, InboxDrainer(api, MemorySeen()) { handled += it.id }, {}, {})
        val job = launch { svc.run() }; runCurrent()
        api.events.emit(RelayEvent.Connected); runCurrent()
        assertEquals(listOf("d1"), handled); job.cancel()
    }
    // a DeliveryArrived event drains the inbox
    @Test fun drainsOnDeliveryEvent() = runTest {
        val api = FakeRelayApi(); val handled = mutableListOf<String>()
        val svc = CatchService(api, InboxDrainer(api, MemorySeen()) { handled += it.id }, {}, {})
        val job = launch { svc.run() }; runCurrent()
        val d = delivery("d2"); api.inbox += d
        api.events.emit(RelayEvent.DeliveryArrived(d)); runCurrent()
        assertEquals(listOf("d2"), handled); job.cancel()
    }
    // pair requests reach the callback
    @Test fun forwardsPairRequests() = runTest {
        val api = FakeRelayApi(); val got = mutableListOf<RelayEvent.PairRequested>()
        val svc = CatchService(api, InboxDrainer(api, MemorySeen()) {}, { got += it }, {})
        val job = launch { svc.run() }; runCurrent()
        val ev = RelayEvent.PairRequested("p1", phone)
        api.events.emit(ev); runCurrent()
        assertEquals(listOf(ev), got); job.cancel()
    }
    // Paired and Unpaired both refresh the peer list
    @Test fun refreshesPeersOnPairedAndUnpaired() = runTest {
        val api = FakeRelayApi(); var changed = 0
        val svc = CatchService(api, InboxDrainer(api, MemorySeen()) {}, {}, { changed++ })
        val job = launch { svc.run() }; runCurrent()
        api.events.emit(RelayEvent.Paired(phone)); api.events.emit(RelayEvent.Unpaired("ph")); runCurrent()
        assertEquals(2, changed); job.cancel()
    }
    // the chat controller gets connects, space changes and the chat events
    @Test fun forwardsChatEvents() = runTest {
        val api = FakeRelayApi(); val got = mutableListOf<RelayEvent>()
        val svc = CatchService(api, InboxDrainer(api, MemorySeen()) {}, {}, {}, onChatEvent = { got += it })
        val job = launch { svc.run() }; runCurrent()
        val events = listOf(
            RelayEvent.Connected, RelayEvent.SpaceChanged("s1"), RelayEvent.ChatChanged("c1", 3),
            RelayEvent.ChatDeleted("c1"), RelayEvent.ChatInvitesChanged,
        )
        events.forEach { api.events.emit(it); runCurrent() }
        assertEquals(events, got); job.cancel()
    }
    // live presence reaches the chat controller: the member list's dots follow PresenceChanged
    @Test fun presenceChangesReachTheChatController() = runTest {
        val api = FakeRelayApi()
        val dir = kotlin.io.path.createTempDirectory("catch-presence").toFile()
        val chats = ChatController({ api }, ChatStore(dir), this) { api.me.deviceId }
        val svc = CatchService(api, InboxDrainer(api, MemorySeen()) {}, {}, {}, onChatEvent = chats::onEvent)
        val job = launch { svc.run() }; runCurrent()
        api.events.emit(RelayEvent.PresenceChanged("ph", online = true, lastSeenMs = 5L)); runCurrent()
        assertEquals(Presence(true, 5L), chats.presence.value["ph"])
        job.cancel(); dir.deleteRecursively()
    }
    // personal pins: every event reaches the PinsController (PinsChanged from another device, deletions, reconnects)
    @Test fun pinsEventsReachThePinsController() = runTest {
        val api = FakeRelayApi()
        val pins = PinsController({ api }, this)
        val svc = CatchService(api, InboxDrainer(api, MemorySeen()) {}, {}, {}, onPinsEvent = pins::onEvent)
        val job = launch { svc.run() }; runCurrent()
        api.events.emit(RelayEvent.PinsChanged("s1", listOf("c2", "v1"))); runCurrent()
        assertEquals(listOf("c2", "v1"), pins.pinsOf("s1"))
        api.events.emit(RelayEvent.ChatDeleted("c2")); runCurrent()
        assertEquals(listOf("v1"), pins.pinsOf("s1"))
        job.cancel()
    }
    // R15: a rejected token ends run() with UNAUTHORIZED so Main can re-register
    @Test fun unauthorizedFromEventsPropagates() = runTest {
        val fake = FakeRelayApi()
        val api = object : RelayApi by fake {
            override fun events(): Flow<RelayEvent> = flow { throw RelayException(RelayErrorKind.UNAUTHORIZED, "unauthorized") }
        }
        val svc = CatchService(api, InboxDrainer(api, MemorySeen()) {}, {}, {})
        val e = assertFailsWith<RelayException> { svc.run() }
        assertEquals(RelayErrorKind.UNAUTHORIZED, e.kind)
    }
    // R15: any drain failure ends run() too (Main restarts it after a backoff)
    @Test fun drainFailurePropagates() = runTest {
        val fake = FakeRelayApi()
        val api = object : RelayApi by fake {
            override suspend fun inbox(): List<Delivery> = throw RelayException(RelayErrorKind.NETWORK, "offline")
        }
        val svc = CatchService(api, InboxDrainer(api, MemorySeen()) {}, {}, {})
        val result = async { runCatching { svc.run() } }; runCurrent()
        fake.events.emit(RelayEvent.Connected); runCurrent()
        assertEquals(RelayErrorKind.NETWORK, (result.await().exceptionOrNull() as RelayException).kind)
    }
    // each drain is followed by afterDrain; Connected also calls onConnected without waiting for the drain
    @Test fun afterDrainAndOnConnectedHooks() = runTest {
        val api = FakeRelayApi().apply { inbox += delivery("d1") }; val log = mutableListOf<String>()
        val svc = CatchService(api, InboxDrainer(api, MemorySeen()) { log += "handle ${it.id}" }, {}, {},
            afterDrain = { log += "afterDrain" }, onConnected = { log += "connected" })
        val job = launch { svc.run() }; runCurrent()
        api.events.emit(RelayEvent.Connected); runCurrent()
        api.events.emit(RelayEvent.DeliveryArrived(delivery("d1"))); runCurrent()
        assertEquals(listOf("connected", "handle d1", "afterDrain", "afterDrain"), log); job.cancel()
    }
    // a huge download never holds up the other events (a ringing call, chats); a delivery that came meanwhile follows it
    @Test fun aLongDownloadDoesNotBlockEvents() = runTest {
        val api = FakeRelayApi().apply { inbox += delivery("d1") }
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>(); val handled = mutableListOf<String>(); val chat = mutableListOf<RelayEvent>()
        val svc = CatchService(api, InboxDrainer(api, MemorySeen()) { gate.await(); handled += it.id }, {}, {}, onChatEvent = { chat += it })
        val job = launch { svc.run() }; runCurrent()
        api.events.emit(RelayEvent.Connected); runCurrent()
        api.events.emit(RelayEvent.ChatChanged("c1", 3)); runCurrent()
        assertEquals(listOf(RelayEvent.Connected, RelayEvent.ChatChanged("c1", 3)), chat)
        val d2 = delivery("d2"); api.inbox += d2
        api.events.emit(RelayEvent.DeliveryArrived(d2)); runCurrent()
        assertEquals(emptyList(), handled)
        gate.complete(Unit); runCurrent()
        assertEquals(listOf("d1", "d2"), handled); job.cancel()
    }
    // the connection callback follows Connected and Disconnected, and goes false when the stream ends
    @Test fun reportsConnectionChanges() = runTest {
        val api = FakeRelayApi(); val states = mutableListOf<Boolean>()
        val svc = CatchService(api, InboxDrainer(api, MemorySeen()) {}, {}, {}, onConnectionChange = { states += it })
        val job = launch { svc.run() }; runCurrent()
        api.events.emit(RelayEvent.Connected); runCurrent()
        api.events.emit(RelayEvent.Disconnected); runCurrent()
        api.events.emit(RelayEvent.Connected); runCurrent()
        assertEquals(listOf(true, false, true), states); job.cancel()
    }
    // an Unpaired event tells the app which device went away
    @Test fun reportsWhoUnpaired() = runTest {
        val api = FakeRelayApi(); val gone = mutableListOf<String>()
        val svc = CatchService(api, InboxDrainer(api, MemorySeen()) {}, {}, {}, onUnpaired = { gone += it })
        val job = launch { svc.run() }; runCurrent()
        api.events.emit(RelayEvent.Paired(phone)); api.events.emit(RelayEvent.Unpaired("ph")); runCurrent()
        assertEquals(listOf("ph"), gone); job.cancel()
    }

    // space events reach their callbacks and still refresh the peer list
    @Test fun forwardsSpaceEvents() = runTest {
        val api = FakeRelayApi(); val log = mutableListOf<String>()
        val svc = CatchService(
            api, InboxDrainer(api, MemorySeen()) {}, {}, { log += "peers" },
            onSpaceChanged = { log += "changed $it" }, onSpaceDeleted = { log += "deleted ${it.space.name}" },
        )
        val job = launch { svc.run() }; runCurrent()
        api.events.emit(RelayEvent.SpaceChanged("s1")); runCurrent()
        api.events.emit(RelayEvent.SpaceDeleted(SpaceRef("s1", "Friends"))); runCurrent()
        assertEquals(listOf("changed s1", "peers", "deleted Friends", "peers"), log); job.cancel()
    }

    // guest room events reach the room, and a joining guest or an ended room also refreshes the peer list
    @Test fun routesGuestRoomEvents() = runTest {
        val api = FakeRelayApi(); val got = mutableListOf<RelayEvent>(); var changed = 0
        val svc = CatchService(api, InboxDrainer(api, MemorySeen()) {}, {}, { changed++ }, onGuestRoomEvent = { got += it })
        val job = launch { svc.run() }; runCurrent()
        val joined = RelayEvent.GuestJoined("r1", Peer("g", "Guest", DeviceKind.GUEST)); val down = RelayEvent.Downloaded("d", listOf("f"))
        api.events.emit(joined); api.events.emit(down); api.events.emit(RelayEvent.RoomEnded("r1")); runCurrent()
        assertEquals(listOf(joined, down, RelayEvent.RoomEnded("r1")), got); assertEquals(2, changed); job.cancel()
    }
}
