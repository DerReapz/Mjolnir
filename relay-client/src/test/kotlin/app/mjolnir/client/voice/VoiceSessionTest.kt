package app.mjolnir.client.voice

import app.mjolnir.client.ClientTestScope
import app.mjolnir.client.TestDevice
import app.mjolnir.client.clientTest
import app.mjolnir.protocol.CodeKind
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.server.RelayDeps
import app.mjolnir.server.RelayLimits
import app.mjolnir.server.Store
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Two sessions with fake audio over the real relay's voice socket. Timeouts are generous: CI is slow. */
class VoiceSessionTest {
    private val loudRms = 2_000.0 // the test tone is about 5 600 RMS
    private val quietRms = 100.0

    private class Party(val device: TestDevice, val mic: FakeMic, val speaker: FakeSpeaker, val session: VoiceSession, val sent: AtomicInteger)

    private suspend fun ClientTestScope.room(): Triple<TestDevice, TestDevice, String> {
        val a = newDevice("A", DeviceKind.PC); val b = newDevice("B", DeviceKind.PHONE)
        val space = a.api.createSpace("Friends")
        val claim = b.api.claimPairingCode(a.api.createInvite(space.id).code, CodeKind.SPACE_INVITE)
        a.api.acceptPairing(claim.pairingId)
        return Triple(a, b, a.api.voiceRooms(space.id).single { it.name == "Lounge" }.id)
    }

    private fun party(
        d: TestDevice, roomId: String, scope: CoroutineScope, openMic: Boolean, loud: Boolean = false,
        reconnectLimitMs: Long = 30_000, links: VoiceLinkFactory? = null,
    ): Party {
        val mic = FakeMic(loud); val speaker = FakeSpeaker(); val sent = AtomicInteger()
        val real = VoiceLinkFactory { onRoster, onFrame -> d.api.openVoice(roomId, onRoster, onFrame) }
        val counting = VoiceLinkFactory { onRoster, onFrame ->
            val link = (links ?: real).open(onRoster, onFrame)
            object : VoiceLink by link {
                override fun send(seq: Int, opus: ByteArray) { sent.incrementAndGet(); link.send(seq, opus) }
            }
        }
        val session = VoiceSession(counting, mic, speaker, scope, selfId = d.id, reconnectLimitMs = reconnectLimitMs)
        session.openMic = openMic
        return Party(d, mic, speaker, session, sent)
    }

    private suspend fun eventually(what: String, timeoutMs: Long = 15_000, cond: () -> Boolean) {
        withTimeoutOrNull(timeoutMs) { while (!cond()) delay(20) }
        assertTrue(cond(), what)
    }

    private suspend fun VoiceSession.awaitState(s: VoiceState) = withTimeout(15_000) { state.first { it == s } }

    private fun voiceTest(
        deps: RelayDeps = RelayDeps(store = Store("jdbc:sqlite::memory:"), version = "1.0.0"),
        block: suspend ClientTestScope.(CoroutineScope) -> Unit,
    ) = clientTest(deps) {
        val scope = CoroutineScope(SupervisorJob())
        try { block(scope) } finally { scope.cancel() }
    }

    @Test fun toneReachesTheOtherSideAndShowsAsSpeaking() = voiceTest { scope ->
        val (a, b, room) = room()
        val pa = party(a, room, scope, openMic = false, loud = true)
        val pb = party(b, room, scope, openMic = true)
        try {
            pa.session.awaitState(VoiceState.Live); pb.session.awaitState(VoiceState.Live)
            pa.session.setTalking(true)
            eventually("A's tone reaches B") { pb.speaker.recentRms() > loudRms }
            eventually("B sees A speaking") { a.id in pb.session.speaking.value }
            eventually("A sees itself speaking") { a.id in pa.session.speaking.value }
            assertTrue(b.id !in pb.session.speaking.value, "B is silent")
            assertTrue(pa.speaker.recentRms() < quietRms, "A hears nothing of its own")
        } finally { pa.session.leave(); pb.session.leave() }
    }

    @Test fun muteStopsIt() = voiceTest { scope ->
        val (a, b, room) = room()
        val pa = party(a, room, scope, openMic = true, loud = true)
        val pb = party(b, room, scope, openMic = true)
        try {
            eventually("A's tone reaches B") { pb.speaker.recentRms() > loudRms }
            pa.session.setMuted(true)
            eventually("muted: B hears silence") { pb.speaker.recentRms() < quietRms }
            eventually("muted: A no longer speaking for B") { a.id !in pb.session.speaking.value }
            val sent = pa.sent.get(); delay(400)
            assertEquals(sent, pa.sent.get(), "a muted mic sends nothing")
            pa.session.setMuted(false)
            eventually("unmuted: back") { pb.speaker.recentRms() > loudRms }
        } finally { pa.session.leave(); pb.session.leave() }
    }

    @Test fun pushToTalkOffStopsIt() = voiceTest { scope ->
        val (a, b, room) = room()
        val pa = party(a, room, scope, openMic = false, loud = true)
        val pb = party(b, room, scope, openMic = true)
        try {
            pa.session.awaitState(VoiceState.Live); pb.session.awaitState(VoiceState.Live)
            delay(400)
            assertEquals(0, pa.sent.get(), "push to talk not held: nothing sent")
            pa.session.setTalking(true)
            eventually("held: B hears A") { pb.speaker.recentRms() > loudRms }
            pa.session.setTalking(false)
            eventually("released: silence") { pb.speaker.recentRms() < quietRms }
            eventually("released: not speaking") { a.id !in pb.session.speaking.value }
        } finally { pa.session.leave(); pb.session.leave() }
    }

    @Test fun openMicSendsNoSilentFrames() = voiceTest { scope ->
        val (a, b, room) = room()
        val pa = party(a, room, scope, openMic = true, loud = false)
        val pb = party(b, room, scope, openMic = true)
        try {
            pa.session.awaitState(VoiceState.Live); pb.session.awaitState(VoiceState.Live)
            delay(600)
            assertEquals(0, pa.sent.get(), "silence on open mic is not sent")
            pa.mic.loud = true
            eventually("speech is") { pb.speaker.recentRms() > loudRms }
        } finally { pa.session.leave(); pb.session.leave() }
    }

    @Test fun roomFullEndsWithThatReason() = voiceTest(
        RelayDeps(store = Store("jdbc:sqlite::memory:"), version = "1.0.0", limits = RelayLimits(maxVoicePerRoom = 1)),
    ) { scope ->
        val (a, b, room) = room()
        val pa = party(a, room, scope, openMic = true)
        try {
            pa.session.awaitState(VoiceState.Live)
            val pb = party(b, room, scope, openMic = true)
            pb.session.awaitState(VoiceState.Ended("room_full"))
        } finally { pa.session.leave() }
    }

    @Test fun leaveEndsAndStopsTheAudio() = voiceTest { scope ->
        val (a, b, room) = room()
        val pa = party(a, room, scope, openMic = true)
        pa.session.awaitState(VoiceState.Live)
        pa.session.leave()
        assertEquals(VoiceState.Ended(null), pa.session.state.value)
        eventually("mic and speaker stop") { pa.mic.stopped && pa.speaker.stopped }
        eventually("the relay removed A at once (no grace)") { deps.voice.participants(room).isEmpty() }
        assertTrue(b.id.isNotEmpty())
    }

    @Test fun cancellingTheScopeLeaves() = voiceTest { scope ->
        val (a, b, room) = room()
        val scopeA = CoroutineScope(SupervisorJob())
        val pa = party(a, room, scopeA, openMic = true, loud = true)
        val pb = party(b, room, scope, openMic = true)
        try {
            pa.session.awaitState(VoiceState.Live); pb.session.awaitState(VoiceState.Live)
            scopeA.cancel() // no leave(): the app's scope just went away
            eventually("mic and speaker stop") { pa.mic.stopped && pa.speaker.stopped }
            assertEquals(VoiceState.Ended(null), pa.session.state.value)
            // Closed as a leave, so the relay drops A at once, well inside its 10 s grace.
            eventually("the relay removed A at once", timeoutMs = 5_000) { deps.voice.participants(room) == listOf(b.id) }
        } finally { pb.session.leave() }
    }

    @Test fun droppedLinkReconnects() = voiceTest { scope ->
        val (a, b, room) = room()
        val pa = party(a, room, scope, openMic = true, loud = true)
        val pb = party(b, room, scope, openMic = true)
        val states = Collections.synchronizedList(mutableListOf<VoiceState>())
        scope.launch { pa.session.state.collect { states += it } }
        try {
            eventually("A's tone reaches B") { pb.speaker.recentRms() > loudRms }
            deps.voice.linkOf(a.id)!!.session.cancel() // the relay side of A's link goes away
            eventually("A reconnects") { VoiceState.Reconnecting in states && pa.session.state.value == VoiceState.Live }
            pb.speaker.frames.clear()
            eventually("audio flows again") { pb.speaker.recentRms() > loudRms }
        } finally { pa.session.leave(); pb.session.leave() }
    }

    /** A link that neither gets a roster nor closes: the attempt is cut at the limit instead of hanging in Connecting. */
    @Test fun hangingAttemptNeverOverrunsTheLimit() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val opened = Collections.synchronizedList(mutableListOf<VoiceLink>())
        val closed = AtomicInteger()
        val hanging = VoiceLinkFactory { _, _ ->
            object : VoiceLink {
                val reason = CompletableDeferred<String?>()
                override fun send(seq: Int, opus: ByteArray) {}
                override fun close() { closed.incrementAndGet(); reason.complete(null) }
                override val closeReason: Deferred<String?> = reason
            }.also { opened += it }
        }
        val mic = FakeMic(); val speaker = FakeSpeaker()
        try {
            val start = System.nanoTime()
            val session = VoiceSession(hanging, mic, speaker, scope, reconnectLimitMs = 1_500)
            withTimeout(10_000) { session.state.first { it == VoiceState.Ended("connection_lost") } }
            val tookMs = (System.nanoTime() - start) / 1_000_000
            assertTrue(tookMs < 6_000, "ended after $tookMs ms")
            assertEquals(1, opened.size)
            // Ended is published before the link is closed: wait for the close rather than read it at once.
            eventually("the hanging link was closed") { closed.get() == 1 }
            assertEquals(1, closed.get())
        } finally { scope.cancel() }
    }

    /** A link factory that throws (no relay configured, say) ends the session instead of leaving the audio running. */
    @Test fun linkThatCannotBeOpenedEndsAsConnectionLost() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val throwing = VoiceLinkFactory { _, _ -> throw IllegalStateException("no relay") }
        val mic = FakeMic(); val speaker = FakeSpeaker()
        try {
            val session = VoiceSession(throwing, mic, speaker, scope)
            withTimeout(10_000) { session.state.first { it == VoiceState.Ended("connection_lost") } }
            eventually("audio stops") { mic.stopped && speaker.stopped }
        } finally { scope.cancel() }
    }

    /** Left before the audio loops were ever dispatched: they still run their cleanup, so the speaker is stopped. */
    @Test fun leaveBeforeTheAudioLoopsRunStillStopsTheDevices() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        val gate = java.util.concurrent.CountDownLatch(1)
        pool.execute { gate.await() } // the audio thread is busy until released
        val never = VoiceLinkFactory { _, _ ->
            object : VoiceLink {
                val reason = CompletableDeferred<String?>()
                override fun send(seq: Int, opus: ByteArray) {}
                override fun close() { reason.complete(null) }
                override val closeReason: Deferred<String?> = reason
            }
        }
        val mic = FakeMic(); val speaker = FakeSpeaker()
        try {
            val session = VoiceSession(never, mic, speaker, scope, audioDispatcher = pool.asCoroutineDispatcher())
            session.leave()
            gate.countDown()
            eventually("mic and speaker stopped") { mic.stopped && speaker.stopped }
            assertTrue(!speaker.started && !mic.started, "never started after the leave")
        } finally { scope.cancel(); pool.shutdownNow() }
    }

    /** An app quitting waits for the leave to reach the relay, but never longer than it allows. */
    @Test fun awaitLinkClosedWaitsForTheLeaveButNotForever() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val closes = Collections.synchronizedList(mutableListOf<CompletableDeferred<String?>>())
        var hang = false
        val links = VoiceLinkFactory { onRoster, _ ->
            object : VoiceLink {
                val reason = CompletableDeferred<String?>().also { closes += it }
                val h = hang
                override fun send(seq: Int, opus: ByteArray) {}
                override fun close() { if (!h) scope.launch { delay(100); reason.complete(null) } } // the close handshake takes a while
                override val closeReason: Deferred<String?> = reason
            }.also { onRoster(app.mjolnir.protocol.VoiceRoster(participants = listOf("me"))) }
        }
        try {
            val s1 = VoiceSession(links, FakeMic(), FakeSpeaker(), scope)
            s1.awaitState(VoiceState.Live)
            s1.leave()
            assertTrue(!closes.single().isCompleted, "the handshake is still running")
            assertTrue(s1.awaitLinkClosed(5_000), "waited for the handshake")
            assertTrue(closes.single().isCompleted)
            hang = true
            val s2 = VoiceSession(links, FakeMic(), FakeSpeaker(), scope)
            s2.awaitState(VoiceState.Live)
            s2.leave()
            val start = System.nanoTime()
            assertTrue(!s2.awaitLinkClosed(300), "a close that hangs is not waited for")
            assertTrue((System.nanoTime() - start) / 1_000_000 < 3_000)
        } finally { scope.cancel() }
    }

    @Test fun othersSeeTheMute() = voiceTest { scope ->
        val (a, b, room) = room()
        val pa = party(a, room, scope, openMic = true)
        val pb = party(b, room, scope, openMic = true)
        try {
            pa.session.awaitState(VoiceState.Live); pb.session.awaitState(VoiceState.Live)
            assertTrue(pb.session.mutedIds.value.isEmpty())
            pa.session.setMuted(true)
            assertTrue(a.id in pa.session.mutedIds.value, "A shows itself muted at once")
            eventually("B sees A muted") { pb.session.mutedIds.value == setOf(a.id) }
            pa.session.setMuted(false)
            eventually("B sees A unmuted") { pb.session.mutedIds.value.isEmpty() }
            // Muted before a reconnect that the relay sees as a new join: the new link says so again.
            pa.session.setMuted(true)
            eventually("B sees A muted again") { pb.session.mutedIds.value == setOf(a.id) }
            deps.voice.linkOf(a.id)!!.session.cancel()
            pa.session.awaitState(VoiceState.Reconnecting); pa.session.awaitState(VoiceState.Live)
            eventually("still muted after the reconnect") { deps.voice.mutedIn(room) == listOf(a.id) && pb.session.mutedIds.value == setOf(a.id) }
        } finally { pa.session.leave(); pb.session.leave() }
    }

    @Test fun linkThatNeverComesBackEndsAsConnectionLost() = voiceTest { scope ->
        val (a, _, room) = room()
        val failing = CompletableDeferred<String?>().apply { complete(null) }
        var first = true
        val links = VoiceLinkFactory { onRoster, onFrame ->
            if (first) { first = false; a.api.openVoice(room, onRoster, onFrame) } else object : VoiceLink {
                override fun send(seq: Int, opus: ByteArray) {}
                override fun close() {}
                override val closeReason: Deferred<String?> = failing
            }
        }
        val pa = party(a, room, scope, openMic = true, reconnectLimitMs = 1_500, links = links)
        try {
            pa.session.awaitState(VoiceState.Live)
            deps.voice.linkOf(a.id)!!.session.cancel()
            pa.session.awaitState(VoiceState.Reconnecting)
            pa.session.awaitState(VoiceState.Ended("connection_lost"))
            eventually("audio stops") { pa.mic.stopped && pa.speaker.stopped }
        } finally { pa.session.leave() }
    }
}
