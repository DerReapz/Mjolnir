package app.mjolnir.server

import app.mjolnir.protocol.*
import io.ktor.client.call.body
import io.ktor.client.request.*
import kotlin.test.*

/** Long enough for a WebSocket reconnect under CI load; "nothing yet" windows stay well inside it. */
private const val GRACE = 1_000L

/** Presence belongs to a person: online while any of their devices is, reported under the account id. */
class PeoplePresenceTest {
    private fun RelayTestScope.spaceOf(admin: RegisterResponse, vararg members: RegisterResponse): String {
        val s = store.createSpace(accountOf(admin), "Friends", clock.now)
        members.forEach { store.addMember(s.id, accountOf(it), clock.now) }
        return s.id
    }

    /** The presence events that arrive within [ms]. */
    private suspend fun EventReader.presenceWithin(ms: Long): List<RelayEvent.PresenceChanged> {
        val got = mutableListOf<RelayEvent.PresenceChanged>()
        val until = System.currentTimeMillis() + ms
        while (true) {
            val left = until - System.currentTimeMillis()
            if (left <= 0) return got
            val e = nextOrNull(left) ?: return got
            if (e is RelayEvent.PresenceChanged) got += e
        }
    }

    private suspend fun RelayTestScope.memberView(viewer: RegisterResponse, spaceId: String, personId: String): Peer =
        client.get("/v1/spaces") { bearerAuth(viewer.token) }.body<List<Space>>().single { it.id == spaceId }.members.single { it.deviceId == personId }

    @Test fun personStaysOnlineWhileAnyDeviceIs() = relayTest(presenceGraceMs = GRACE) {
        val a = register("A")
        val pc = register("PC", DeviceKind.PC); val phone = secondDevice(pc, "Phone", DeviceKind.PHONE)
        val sid = spaceOf(a, pc)
        val person = accountOf(pc)
        withEvents(a, presence = true) { val ea = this
            withEvents(phone) {
                withEvents(pc) {
                    assertEquals(RelayEvent.PresenceChanged(person, true), ea.next())
                }
                // The PC dropped; the phone is still connected: no offline, not even after the grace.
                assertEquals(emptyList(), ea.presenceWithin(GRACE + 700))
                assertTrue(deps.isOnline(person))
                assertTrue(memberView(a, sid, person).online)
            }
            // The phone dropped too: one offline report, with the person id.
            assertEquals(listOf(RelayEvent.PresenceChanged(person, false, clock.now)), ea.presenceWithin(GRACE + 1_500))
            assertFalse(memberView(a, sid, person).online)
        }
    }

    @Test fun onlineSentOnceForFirstDevice() = relayTest(presenceGraceMs = GRACE) {
        val a = register("A")
        val pc = register("PC", DeviceKind.PC); val phone = secondDevice(pc, "Phone", DeviceKind.PHONE)
        spaceOf(a, pc)
        withEvents(a, presence = true) { val ea = this
            withEvents(pc) {
                assertEquals(RelayEvent.PresenceChanged(accountOf(pc), true), ea.next())
                withEvents(phone) {
                    assertEquals(emptyList(), ea.presenceWithin(500))
                }
            }
        }
    }

    @Test fun lastSeenIsLatestAcrossDevices() = relayTest(presenceGraceMs = GRACE) {
        val a = register("A")
        val pc = register("PC", DeviceKind.PC); val phone = secondDevice(pc, "Phone", DeviceKind.PHONE)
        val sid = spaceOf(a, pc)
        val person = accountOf(pc)
        val later = clock.now + 200_000; val earlier = clock.now + 100_000
        withEvents(a, presence = true) { val ea = this
            withEvents(phone) {
                withEvents(pc) { clock.now = later }
                kotlinx.coroutines.withTimeout(5_000) { while (deps.hub.isConnected(pc.deviceId)) kotlinx.coroutines.delay(10) }
                clock.now = earlier // the phone drops last, but at an earlier time than the PC
            }
            val off = ea.presenceWithin(GRACE + 1_500).filter { !it.online }
            assertEquals(listOf(RelayEvent.PresenceChanged(person, false, later)), off)
        }
        assertEquals(later, store.lastSeen(pc.deviceId))
        assertEquals(earlier, store.lastSeen(phone.deviceId))
        assertEquals(later, memberView(a, sid, person).lastSeenMs)
    }

    @Test fun presenceGoesOnlyToCoMembersPeople() = relayTest(presenceGraceMs = GRACE) {
        val a = register("A"); val a2 = secondDevice(a, "A's PC")
        val b = register("B"); val b2 = secondDevice(b, "B's PC")
        val c = register("C"); val d = register("D")
        spaceOf(a, b); spaceOf(c, d) // C shares no space with B
        val personB = accountOf(b)
        assertEquals(setOf(a.deviceId, a2.deviceId), deps.coMembers(personB))
        assertEquals(setOf(b.deviceId, b2.deviceId), deps.coMembers(accountOf(a)))
        assertFalse(b2.deviceId in deps.coMembers(personB)) // one's own devices hear nothing of oneself
        withEvents(a, presence = true) { val ea = this
            withEvents(a2, presence = true) { val ea2 = this
                withEvents(c, presence = true) { val ec = this
                    withEvents(b) {
                        assertEquals(RelayEvent.PresenceChanged(personB, true), ea.next())
                        assertEquals(RelayEvent.PresenceChanged(personB, true), ea2.next())
                        assertEquals(emptyList(), ec.presenceWithin(300))
                    }
                }
            }
        }
    }
}
