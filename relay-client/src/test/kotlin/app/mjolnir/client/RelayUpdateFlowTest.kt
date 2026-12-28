package app.mjolnir.client

import app.mjolnir.protocol.Account
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.RelayUpdateState
import app.mjolnir.protocol.RelayUpdateState.FAILED
import app.mjolnir.protocol.RelayUpdateState.IDLE
import app.mjolnir.protocol.RelayUpdateState.RUNNING
import app.mjolnir.protocol.RelayUpdateState.UP_TO_DATE
import app.mjolnir.protocol.RelayUpdateStatus
import app.mjolnir.server.RelayDeps
import app.mjolnir.server.RelayUpdater
import app.mjolnir.server.RelayUpdates
import app.mjolnir.server.Store
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val OLD = "1.0.254"
private const val NEW = "1.0.255"
private const val FAILED_TEXT = "Couldn't update the relay. Check Watchtower on your relay host."

class RelayUpdateFlowTest {
    private val fake = FakeRelayApi().apply { relayUpdate = { RelayUpdateStatus(RUNNING, OLD) } }
    private var api: RelayApi? = fake
    private fun TestScope.flow() = RelayUpdateFlow({ api }, backgroundScope) { currentTime }

    private fun answers(state: RelayUpdateState, version: String = OLD) { fake.relayUpdate = { RelayUpdateStatus(state, version) } }
    private fun fails(kind: RelayErrorKind) { fake.relayUpdate = { throw RelayException(kind, "x") } }

    /** Lets the flow look at the relay once more. */
    private fun TestScope.nextLook() { advanceTimeBy(RelayUpdateFlow.POLL_MS); runCurrent() }

    @Test fun nothingNew() = runTest {
        val f = flow()
        assertNull(f.state.value.message)
        f.update(); runCurrent()
        assertEquals(RelayUpdateUi(OLD, "Checking for a relay update…", busy = true), f.state.value)
        nextLook()
        assertEquals("Checking for a relay update…", f.state.value.message)
        answers(UP_TO_DATE); nextLook()
        assertEquals(RelayUpdateUi(OLD, "The relay is up to date ($OLD)", busy = false), f.state.value)
        assertEquals(1, fake.relayUpdatesStarted)
    }

    @Test fun aNewVersion() = runTest {
        val f = flow()
        f.update(); runCurrent()
        fails(RelayErrorKind.NETWORK); nextLook()
        assertEquals(RelayUpdateUi(OLD, "The relay is restarting…", busy = true), f.state.value)
        fails(RelayErrorKind.SERVER); nextLook() // the reverse proxy's 502 while the relay is away
        assertEquals("The relay is restarting…", f.state.value.message)
        answers(IDLE, NEW); nextLook()
        assertEquals(RelayUpdateUi(NEW, "Relay updated to $NEW", busy = false), f.state.value)
    }

    @Test fun aRestartTooQuickToNoticeIsStillAnUpdate() = runTest {
        val f = flow()
        f.update(); runCurrent()
        answers(IDLE, NEW); nextLook()
        assertEquals("Relay updated to $NEW", f.state.value.message)
    }

    @Test fun aHiccupIsNotARestart() = runTest {
        val f = flow()
        f.update(); runCurrent()
        fails(RelayErrorKind.NETWORK); nextLook()
        answers(RUNNING); nextLook()
        assertEquals("Checking for a relay update…", f.state.value.message)
        answers(UP_TO_DATE); nextLook()
        assertEquals("The relay is up to date ($OLD)", f.state.value.message)
    }

    @Test fun watchtowerFailed() = runTest {
        val f = flow()
        f.update(); runCurrent()
        answers(FAILED); nextLook()
        assertEquals(RelayUpdateUi(OLD, FAILED_TEXT, busy = false), f.state.value)
    }

    @Test fun backOnTheSameVersionIsAFailure() = runTest {
        val f = flow()
        f.update(); runCurrent()
        fails(RelayErrorKind.NETWORK); nextLook()
        answers(IDLE); nextLook()
        assertEquals(FAILED_TEXT, f.state.value.message)
    }

    @Test fun notBackAfterFiveMinutes() = runTest {
        val f = flow()
        f.update(); runCurrent()
        fails(RelayErrorKind.NETWORK); nextLook()
        advanceTimeBy(5 * 60_000 - 1); runCurrent()
        assertEquals("The relay is restarting…", f.state.value.message)
        nextLook()
        assertEquals(RelayUpdateUi(OLD, "The relay hasn't come back yet. Check your relay host.", busy = false), f.state.value)
    }

    @Test fun aRefusedStartSaysWhy() = runTest {
        val f = flow()
        for ((kind, text) in listOf(
            RelayErrorKind.RATE_LIMITED to "Too many attempts. Try again later.",
            RelayErrorKind.NETWORK to "Can't reach the relay. Check your connection.",
            RelayErrorKind.NOT_FOUND to FAILED_TEXT,
        )) {
            fails(kind)
            f.update().join()
            assertEquals(text, f.state.value.message)
            assertFalse(f.state.value.busy)
        }
    }

    @Test fun oneAtATimeThenAgain() = runTest {
        val f = flow()
        f.update(); f.update(); runCurrent(); f.update(); runCurrent()
        assertEquals(1, fake.relayUpdatesStarted)
        answers(UP_TO_DATE); nextLook()
        f.update(); runCurrent()
        assertEquals(2, fake.relayUpdatesStarted)
    }

    @Test fun loadShowsTheVersionQuietly() = runTest {
        val f = flow()
        fails(RelayErrorKind.NETWORK)
        f.load().join()
        assertEquals(RelayUpdateUi(), f.state.value)
        answers(IDLE)
        f.load().join()
        assertEquals(RelayUpdateUi(OLD), f.state.value)
        assertEquals(0, fake.relayUpdatesStarted)
    }

    @Test fun anotherRelayEndsItSilently() = runTest {
        val f = flow()
        f.update(); runCurrent()
        api = FakeRelayApi(); nextLook()
        assertEquals(RelayUpdateUi(), f.state.value)
    }

    @Test fun onlyASignedInRelayAdminIsOne() {
        val admin = Account("a", "sam", "Sam", relayAdmin = true)
        assertTrue(AccountState.SignedIn(admin).isRelayAdmin)
        assertFalse(AccountState.SignedIn(admin.copy(relayAdmin = false)).isRelayAdmin)
        assertFalse(AccountState.MustChangePin(admin).isRelayAdmin)
        assertFalse(AccountState.DeviceMode.isRelayAdmin)
        assertFalse(AccountState.SignedOut().isRelayAdmin)
    }

    @Test fun againstARealRelay() {
        val answer = CompletableDeferred<RelayUpdateState>()
        val updates = RelayUpdates("u001", object : RelayUpdater { override suspend fun update() = answer.await() })
        clientTest(RelayDeps(store = Store("jdbc:sqlite::memory:"), version = "1.0.0", relayUpdates = updates)) {
            val admin = newDevice("Boss", DeviceKind.PC)
            val other = newDevice("Other", DeviceKind.PC)
            assertTrue(admin.api.account().relayAdmin)
            assertFalse(other.api.account().relayAdmin)
            assertEquals(IDLE, admin.api.relayUpdateStatus().state)
            assertEquals(RUNNING, admin.api.updateRelay().state)
            assertEquals(RUNNING, admin.api.relayUpdateStatus().state)
            assertEquals(RelayErrorKind.NOT_FOUND, assertFailsWith<RelayException> { other.api.updateRelay() }.kind)
            assertEquals(RelayErrorKind.NOT_FOUND, assertFailsWith<RelayException> { other.api.relayUpdateStatus() }.kind)
        }
    }
}
