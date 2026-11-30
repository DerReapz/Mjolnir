package app.mjolnir.client.voice

import app.mjolnir.client.ClientTestScope
import app.mjolnir.client.joinSpace
import app.mjolnir.client.TestDevice
import app.mjolnir.client.clientTest
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.server.RelayDeps
import app.mjolnir.server.RelayLimits
import app.mjolnir.server.Store
import app.mjolnir.client.voice.clarity.ClarityChain
import app.mjolnir.client.voice.clarity.ClarityTestAudio
import app.mjolnir.client.voice.clarity.EchoReducer
import app.mjolnir.client.voice.clarity.FarEndReference
import app.mjolnir.client.voice.clarity.InMemoryEchoMemory
import app.mjolnir.client.voice.clarity.NoiseRemover
import app.mjolnir.client.voice.clarity.VoiceClaritySettings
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
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Two sessions with fake audio over the real relay's voice socket. Timeouts are generous: CI is slow. */
class VoiceSessionTest {
    private val loudRms = 2_000.0 // the test tone is about 5 600 RMS
    private val quietRms = 100.0

    private class Party(
        val device: TestDevice, val mic: FakeMic, val speaker: FakeSpeaker, val session: VoiceSession, val sent: AtomicInteger,
        /** Links opened: one per relay join. */
        val opens: AtomicInteger,
        /** For each frame sent, how many frames the [ClipMic] (when given) had read by then. */
        val sentAtRead: MutableList<Int>,
    )

    private suspend fun ClientTestScope.room(): Triple<TestDevice, TestDevice, String> {
        val a = newDevice("A", DeviceKind.PC); val b = newDevice("B", DeviceKind.PHONE)
        val space = a.api.createSpace("Friends")
        joinSpace(a, space.id, b)
        return Triple(a, b, a.api.voiceRooms(space.id).single { it.name == "Lounge" }.id)
    }

    private fun party(
        d: TestDevice, roomId: String, scope: CoroutineScope, openMic: Boolean, loud: Boolean = false,
        reconnectLimitMs: Long = 30_000, links: VoiceLinkFactory? = null,
        input: ClipMic? = null, clarity: ClarityChain? = null, settings: () -> VoiceClaritySettings = { VoiceClaritySettings() },
    ): Party {
        val mic = FakeMic(loud); val speaker = FakeSpeaker(); val sent = AtomicInteger(); val opens = AtomicInteger()
        val sentAtRead = Collections.synchronizedList(mutableListOf<Int>())
        val real = VoiceLinkFactory { onRoster, onFrame -> d.api.openVoice(roomId, onRoster, onFrame) }
        val counting = VoiceLinkFactory { onRoster, onFrame ->
            val link = (links ?: real).open(onRoster, onFrame)
            opens.incrementAndGet()
            object : VoiceLink by link {
                override fun send(seq: Int, opus: ByteArray) {
                    sent.incrementAndGet(); input?.let { sentAtRead += it.reads }; link.send(seq, opus)
                }
            }
        }
        val session = VoiceSession(
            counting, input ?: mic, speaker, scope, selfId = d.accountId, reconnectLimitMs = reconnectLimitMs,
            clarity = clarity, claritySettings = settings,
        )
        session.openMic = openMic
        return Party(d, mic, speaker, session, sent, opens, sentAtRead)
    }

    private fun chain(): ClarityChain {
        val far = FarEndReference()
        return ClarityChain(far, EchoReducer(InMemoryEchoMemory(), far), NoiseRemover(), echoEnabled = true)
    }

    private val full = VoiceClaritySettings(noiseAuto = false, noiseStrength = 100)
    private val off = VoiceClaritySettings(noiseAuto = false, noiseStrength = 0)
    private val low = VoiceClaritySettings(noiseAuto = false, noiseStrength = 15)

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
            eventually("B sees A speaking") { a.accountId in pb.session.speaking.value }
            eventually("A sees itself speaking") { a.accountId in pa.session.speaking.value }
            assertTrue(b.accountId !in pb.session.speaking.value, "B is silent")
            assertTrue(pa.speaker.recentRms() < quietRms, "A hears nothing of its own")
        } finally { pa.session.leave(); pb.session.leave() }
    }

    @Test fun deafenSilencesWhatThisSideHears() = voiceTest { scope ->
        val (a, b, room) = room()
        val pa = party(a, room, scope, openMic = true, loud = true)
        val pb = party(b, room, scope, openMic = true)
        try {
            eventually("A's tone reaches B") { pb.speaker.recentRms() > loudRms }
            pb.session.deafened = true
            eventually("deafened: B plays silence") { pb.speaker.recentRms() < quietRms }
            eventually("deafened: B still sees A speaking") { a.accountId in pb.session.speaking.value }
            pb.session.deafened = false
            eventually("undeafened: back") { pb.speaker.recentRms() > loudRms }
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
            eventually("muted: A no longer speaking for B") { a.accountId !in pb.session.speaking.value }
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
            eventually("released: not speaking") { a.accountId !in pb.session.speaking.value }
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
        assertTrue(b.accountId.isNotEmpty())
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
            eventually("the relay removed A at once", timeoutMs = 5_000) { deps.voice.participants(room) == listOf(b.accountId) }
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
            deps.voice.linkOf(a.accountId)!!.session.cancel() // the relay side of A's link goes away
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
            assertTrue(a.accountId in pa.session.mutedIds.value, "A shows itself muted at once")
            eventually("B sees A muted") { pb.session.mutedIds.value == setOf(a.accountId) }
            pa.session.setMuted(false)
            eventually("B sees A unmuted") { pb.session.mutedIds.value.isEmpty() }
            // Muted before a reconnect that the relay sees as a new join: the new link says so again.
            pa.session.setMuted(true)
            eventually("B sees A muted again") { pb.session.mutedIds.value == setOf(a.accountId) }
            deps.voice.linkOf(a.accountId)!!.session.cancel()
            pa.session.awaitState(VoiceState.Reconnecting); pa.session.awaitState(VoiceState.Live)
            eventually("still muted after the reconnect") { deps.voice.mutedIn(room) == listOf(a.accountId) && pb.session.mutedIds.value == setOf(a.accountId) }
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
            deps.voice.linkOf(a.accountId)!!.session.cancel()
            pa.session.awaitState(VoiceState.Reconnecting)
            pa.session.awaitState(VoiceState.Ended("connection_lost"))
            eventually("audio stops") { pa.mic.stopped && pa.speaker.stopped }
        } finally { pa.session.leave() }
    }

    // ---- Clarity ----

    /** A fan with clicks (about −28 dBFS, well over the level detector's −45) never opens an open mic at 100%. */
    @Test fun noiseAloneDoesNotOpenTheMic() = voiceTest { scope ->
        val (a, b, room) = room()
        val clip = ClipMic(ClarityTestAudio.clip("noise_only"))
        val pa = party(a, room, scope, openMic = true, input = clip, clarity = chain(), settings = { full })
        val pb = party(b, room, scope, openMic = true)
        try {
            pa.session.awaitState(VoiceState.Live); pb.session.awaitState(VoiceState.Live)
            val from = clip.reads
            // 3 s of noise (the whole clip), watching A's own speaking ring meanwhile.
            while (clip.reads < from + 150) {
                assertTrue(a.accountId !in pa.session.speaking.value, "A's ring stays off")
                delay(20)
            }
            assertEquals(0, pa.sent.get(), "noise alone is not sent")
            assertTrue(a.accountId !in pb.session.speaking.value)
        } finally { pa.session.leave(); pb.session.leave() }
    }

    @Test fun speechOverAFanIsSent() = voiceTest { scope ->
        val (a, b, room) = room()
        val pa = party(a, room, scope, openMic = true, input = ClipMic(ClarityTestAudio.clip("speech_fan")), clarity = chain(), settings = { full })
        val pb = party(b, room, scope, openMic = true)
        try {
            pa.session.awaitState(VoiceState.Live); pb.session.awaitState(VoiceState.Live)
            eventually("A's speech is sent") { pa.sent.get() > 10 }
            eventually("B hears it") { pb.speaker.frames.any { Signals.rms(it) > 300 } }
        } finally { pa.session.leave(); pb.session.leave() }
    }

    /**
     * Measured in frames of audio read, on the capture thread: a change is in force within 10 frames (200 ms) of the
     * frame that first reads it. The strength itself then ramps at 1 dB per 10 ms (Task 2's rule), so the audio follows
     * over the ramp. Each count is taken in the settings provider, which the capture loop calls once per frame, so a
     * slow test thread noticing late doesn't count as delay.
     */
    @Test fun settingsChangeMidCall() = voiceTest { scope ->
        val (a, b, room) = room()
        val clip = ClipMic(ClarityTestAudio.clip("noise_only"))
        val settings = AtomicReference(full)
        val c = chain()
        // Each settings value as the capture loop got it, with the read count then; and when the strength first moved.
        val half = full.copy(noiseStrength = 50)
        val seen = Collections.synchronizedList(mutableListOf<Pair<VoiceClaritySettings, Int>>())
        val movedAt = AtomicInteger(-1)
        val provider = {
            val s = settings.get()
            if (seen.lastOrNull()?.first != s) seen += s to clip.reads
            if (s == half && c.noise.effectiveStrength < 100) movedAt.compareAndSet(-1, clip.reads)
            s
        }
        fun readWhenGot(s: VoiceClaritySettings): Int = synchronized(seen) { seen.last { it.first == s }.second }
        val pa = party(a, room, scope, openMic = true, input = clip, clarity = c, settings = provider)
        val pb = party(b, room, scope, openMic = true)
        try {
            pa.session.awaitState(VoiceState.Live); pb.session.awaitState(VoiceState.Live)
            val from = clip.reads
            eventually("a second of noise") { clip.reads >= from + 50 }
            assertEquals(0, pa.sent.get())
            assertEquals(100, c.noise.effectiveStrength)
            // A new strength is in force from the next frame or so: it starts ramping.
            settings.set(half)
            eventually("the strength moves") { movedAt.get() >= 0 }
            val changed = readWhenGot(half)
            assertTrue(movedAt.get() - changed <= 10, "in force after ${movedAt.get() - changed} frames")
            eventually("down to 50") { c.noise.effectiveStrength == 50 }
            assertEquals(0, pa.sent.get(), "still no voice in it")
            // Off: the level detector alone decides, so the fan opens the mic once the floor has ramped up.
            settings.set(off)
            eventually("sent once noise removal is off") { pa.sent.get() > 0 }
            val turnedOff = readWhenGot(off)
            val firstSent = pa.sentAtRead.first()
            assertTrue(firstSent - turnedOff <= 10 + 25, "opened after ${firstSent - turnedOff} frames")
            // Back on: the mic closes again (after the detector's existing 300 ms release).
            settings.set(full)
            eventually("full in force") { seen.lastOrNull()?.first == full }
            val turnedOn = readWhenGot(full)
            eventually("quiet again") { clip.reads >= turnedOn + 50 }
            val lastSent = pa.sentAtRead.last()
            assertTrue(lastSent - turnedOn <= 10 + 15, "closed after ${lastSent - turnedOn} frames")
            assertEquals(VoiceState.Live, pa.session.state.value)
        } finally { pa.session.leave(); pb.session.leave() }
    }

    @Test fun switchDevicesKeepsTheLink() = voiceTest { scope ->
        val (a, b, room) = room()
        val pa = party(a, room, scope, openMic = false, loud = true)
        val pb = party(b, room, scope, openMic = true)
        val states = Collections.synchronizedList(mutableListOf<VoiceState>())
        scope.launch { pa.session.state.collect { states += it } }
        val mic2 = FakeMic(loud = true); val speaker2 = FakeSpeaker()
        try {
            pa.session.awaitState(VoiceState.Live); pb.session.awaitState(VoiceState.Live)
            pa.session.setTalking(true)
            eventually("A's tone reaches B") { pb.speaker.recentRms() > loudRms }
            pa.session.switchDevices(mic2, speaker2)
            eventually("the old devices stop") { pa.mic.stopped && pa.speaker.stopped }
            eventually("the new ones start") { mic2.started && speaker2.started }
            pb.speaker.frames.clear()
            eventually("B keeps hearing A") { pb.speaker.recentRms() > loudRms }
            pb.mic.loud = true
            eventually("A hears B on the new speaker") { speaker2.recentRms() > loudRms }
            assertEquals(1, pa.opens.get(), "no new relay join")
            assertTrue(VoiceState.Reconnecting !in states, "the link never dropped: $states")
            assertEquals(VoiceState.Live, pa.session.state.value)
            assertEquals(setOf(a.accountId, b.accountId), deps.voice.participants(room).toSet())
        } finally { pa.session.leave(); pb.session.leave() }
        eventually("the new devices stop on leave") { mic2.stopped && speaker2.stopped }
    }

    @Test fun playoutFeedsTheFarEndReference() = voiceTest { scope ->
        val (a, b, room) = room()
        val c = chain()
        val pa = party(a, room, scope, openMic = true, clarity = c, settings = { full })
        val pb = party(b, room, scope, openMic = true, loud = true)
        try {
            pa.session.awaitState(VoiceState.Live); pb.session.awaitState(VoiceState.Live)
            eventually("A plays B") { pa.speaker.recentRms() > loudRms }
            // What played in the last 200 ms, on the session's clock.
            fun recentFar(): Float { val now = System.nanoTime() / 1_000_000; return (0..200 step 5).maxOf { c.far.levelAt(now - it) } }
            eventually("the echo chain sees B's audio") { recentFar() > -30f }
        } finally { pa.session.leave(); pb.session.leave() }
    }

    /**
     * At a low strength (15%: a −6 dB floor) the cleaned fan stays well above the level detector's −45 dBFS, so only
     * the voice probability keeps it out: this fails if the open-mic probability gate is removed.
     */
    @Test fun lowStrengthNoiseIsKeptOutByTheVoiceGate() = voiceTest { scope ->
        val (a, b, room) = room()
        val clip = ClipMic(ClarityTestAudio.clip("noise_only"))
        val c = chain()
        val pa = party(a, room, scope, openMic = true, input = clip, clarity = c, settings = { low })
        val pb = party(b, room, scope, openMic = true)
        try {
            pa.session.awaitState(VoiceState.Live); pb.session.awaitState(VoiceState.Live)
            val from = clip.reads
            val levels = mutableListOf<Float>()
            while (clip.reads < from + 150) {
                assertTrue(a.accountId !in pa.session.speaking.value, "A's ring stays off")
                levels += c.outputLevelDb
                delay(20)
            }
            assertTrue(levels.average() > -40, "the cleaned fan is over the level threshold: ${levels.average()} dBFS")
            assertEquals(0, pa.sent.get(), "noise alone is not sent")
        } finally { pa.session.leave(); pb.session.leave() }
    }

    @Test fun lowStrengthSpeechIsSent() = voiceTest { scope ->
        val (a, b, room) = room()
        val pa = party(a, room, scope, openMic = true, input = ClipMic(ClarityTestAudio.clip("speech_fan")), clarity = chain(), settings = { low })
        val pb = party(b, room, scope, openMic = true)
        try {
            pa.session.awaitState(VoiceState.Live); pb.session.awaitState(VoiceState.Live)
            eventually("A's speech is sent") { pa.sent.get() > 10 }
            eventually("A shows speaking") { a.accountId in pb.session.speaking.value }
        } finally { pa.session.leave(); pb.session.leave() }
    }

    /** A microphone whose read takes [readMs] and ignores stop (a device mid-read); records when reads end. */
    private class SlowMic(private val readMs: Long) : AudioInput {
        @Volatile var startedAt = -1L
        @Volatile var lastReadEnd = -1L
        @Volatile var stopped = false
        override fun start() { startedAt = System.nanoTime() }
        override fun read(into: ShortArray): Int {
            if (stopped) return -1
            Thread.sleep(readMs)
            into.fill(0)
            lastReadEnd = System.nanoTime()
            return into.size
        }
        override fun stop() { stopped = true }
    }

    /** A speaker whose write takes [writeMs]; records when it started and stopped. */
    private class SlowSpeaker(private val writeMs: Long) : AudioOutput {
        @Volatile var startedAt = -1L
        @Volatile var stoppedAt = -1L
        override fun start() { startedAt = System.nanoTime() }
        override fun write(pcm: ShortArray) { Thread.sleep(writeMs) }
        override fun stop() { if (stoppedAt < 0) stoppedAt = System.nanoTime() }
    }

    /** Two switches back to back: each loop waits for the whole chain before it, so devices never overlap. */
    /** Links that are live at once, with no relay; each sent frame's sequence number goes into [sent]. */
    private fun localLinks(sent: MutableList<Int>? = null) = VoiceLinkFactory { onRoster, _ ->
        object : VoiceLink {
            val reason = CompletableDeferred<String?>()
            override fun send(seq: Int, opus: ByteArray) { sent?.add(seq) }
            override fun close() { reason.complete(null) }
            override val closeReason: Deferred<String?> = reason
        }.also { onRoster(app.mjolnir.protocol.VoiceRoster(participants = listOf("me"))) }
    }

    @Test fun quickSwitchesNeverOverlap() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val links = localLinks()
        val mic1 = SlowMic(300); val speaker1 = SlowSpeaker(300)
        try {
            val session = VoiceSession(links, mic1, speaker1, scope, selfId = "me", clarity = chain(), claritySettings = { full })
            session.awaitState(VoiceState.Live)
            eventually("the first devices are busy") { mic1.startedAt > 0 && speaker1.startedAt > 0 }
            delay(50) // mid-read and mid-write
            val mic2 = SlowMic(20); val speaker2 = SlowSpeaker(20)
            val mic3 = SlowMic(20); val speaker3 = SlowSpeaker(20)
            session.switchDevices(mic2, speaker2)
            session.switchDevices(mic3, speaker3)
            eventually("the last devices start") { mic3.startedAt > 0 && speaker3.startedAt > 0 }
            assertTrue(mic2.startedAt < 0 && speaker2.startedAt < 0, "the skipped devices never start")
            assertTrue(mic1.lastReadEnd in 1..mic3.startedAt, "the old capture loop ended before the newest started")
            assertTrue(speaker1.stoppedAt in 1..speaker3.startedAt, "the old playout loop ended before the newest started")
            delay(200)
            assertEquals(VoiceState.Live, session.state.value, "nothing threw")
            session.leave()
        } finally { scope.cancel() }
    }

    /**
     * Open mic with noise removal (Auto): the voice probability lags a frame or two behind the level, and the detector's
     * 100 ms hold comes on top, so the pre-roll must reach back further than with the level alone, or word starts are cut.
     * The clip's first syllable starts at 0.25 s (tools/rnnoise-ref/gen_clips.c), in frame 12; the session's sequence
     * numbers count the clip's frames from 0.
     */
    @Test fun openMicWithNoiseRemovalSendsTheStartOfTheFirstWord() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val sent = Collections.synchronizedList(mutableListOf<Int>())
        val onset = (0.25 * 48_000).toInt() / OpusCodec.FRAME_SAMPLES
        try {
            val session = VoiceSession(localLinks(sent), ClipMic(ClarityTestAudio.clip("speech_fan")), FakeSpeaker(), scope, selfId = "me",
                clarity = chain(), claritySettings = { VoiceClaritySettings() })
            session.openMic = true
            eventually("speech is sent") { sent.size >= 10 }
            val first = sent.first()
            println("VoiceSessionTest first sent frame $first, voice onset in frame $onset")
            assertTrue(first <= onset, "the first frame sent is $first, after the voice onset in frame $onset")
            session.leave()
        } finally { scope.cancel() }
    }

    /** A microphone unplugged mid-call: the session says so (the controller reopens the devices) and stays in the room. */
    @Test fun aLostMicrophoneIsReported() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val lost = AtomicInteger()
        val mic = FakeMic()
        try {
            val session = VoiceSession(localLinks(), mic, FakeSpeaker(), scope, selfId = "me", onDeviceLost = { lost.incrementAndGet() })
            session.awaitState(VoiceState.Live)
            eventually("capture runs") { mic.started }
            delay(100)
            mic.lost = true
            eventually("reported") { lost.get() == 1 }
            delay(200)
            assertEquals(1, lost.get(), "once")
            assertEquals(VoiceState.Live, session.state.value)
            session.leave()
        } finally { scope.cancel() }
    }

    /** With no one to tell, a lost device ends the call as an audio error, never a silently dead mic. */
    @Test fun aLostDeviceWithNoOneToTellEndsAsAnAudioError() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val mic = FakeMic()
        try {
            val session = VoiceSession(localLinks(), mic, FakeSpeaker(), scope, selfId = "me")
            session.awaitState(VoiceState.Live)
            eventually("capture runs") { mic.started }
            mic.lost = true
            session.awaitState(VoiceState.Ended(VoiceSession.AUDIO_ERROR))
            Unit
        } finally { scope.cancel() }
    }
}
