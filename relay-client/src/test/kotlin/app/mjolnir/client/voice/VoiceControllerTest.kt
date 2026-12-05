package app.mjolnir.client.voice

import app.mjolnir.client.FakeRelayApi
import app.mjolnir.client.FakeVoiceLink
import app.mjolnir.client.Messages
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.VoiceRoom
import app.mjolnir.client.voice.clarity.NoiseRemover
import app.mjolnir.client.voice.clarity.VoiceClaritySettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.Collections
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VoiceControllerTest {
    private val admin = Peer("adm", "Admin", DeviceKind.PC)

    private class Audio(private val aec: Boolean = false) : VoiceAudioFactory {
        val mics: MutableList<FakeMic> = Collections.synchronizedList(mutableListOf())
        val speakers: MutableList<FakeSpeaker> = Collections.synchronizedList(mutableListOf())
        /** When each microphone was asked for (the apps' fallback and its notice run on this open), in ms. */
        val inputAt: MutableList<Long> = Collections.synchronizedList(mutableListOf())
        @Volatile var key = "Speakers"
        @Volatile var outputFails = false
        /** Every microphone opened from now on is already unplugged. */
        @Volatile var micsLost = false
        override fun input(): AudioInput {
            inputAt += System.nanoTime() / 1_000_000
            return FakeMic(lost = micsLost).also { mics += it }
        }
        override fun output(): AudioOutput { if (outputFails) error("no speaker"); return FakeSpeaker().also { speakers += it } }
        override fun hasPlatformEchoCanceller(): Boolean = aec
        override fun deviceKey(): String = key
    }

    private fun test(
        audio: Audio = Audio(),
        newNoiseRemover: () -> NoiseRemover = { NoiseRemover() },
        block: suspend CoroutineScope.(FakeRelayApi, VoiceController, Audio) -> Unit,
    ) = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        // Signed in on a second device: the person ("acct-1", what rosters carry) is not this device ("dev-9").
        val fake = FakeRelayApi().apply { me = Peer("acct-1", "Me", DeviceKind.PC); myDeviceId = "dev-9" }
        fake.asMemberOf("s1", admin); fake.asMemberOf("s2", admin)
        val controller = VoiceController(fake, scope, audio, selfId = { "acct-1" }, newNoiseRemover = newNoiseRemover)
        try { withTimeout(20_000) { block(fake, controller, audio) } } finally { scope.cancel() }
    }

    private suspend fun eventually(what: String, cond: () -> Boolean) {
        withTimeout(10_000) { while (!cond()) delay(10) }
        assertTrue(cond(), what)
    }

    @Test fun roomsLoadPerSpace() = test { fake, c, _ ->
        fake.addVoiceRoom("s1", "Lounge"); fake.addVoiceRoom("s2", "Lounge"); fake.addVoiceRoom("s2", "Games")
        c.refresh(fake.spaces())
        assertEquals(listOf("Lounge"), c.rooms.value["s1"]!!.map { it.name })
        assertEquals(listOf("Lounge", "Games"), c.rooms.value["s2"]!!.map { it.name })
        assertTrue(c.supported.value)
    }

    @Test fun eventsUpdateTheLists() = test { fake, c, _ ->
        val lounge = fake.addVoiceRoom("s1", "Lounge")
        c.refresh(fake.spaces())
        val games = VoiceRoom("r-games", "s1", "Games", admin.deviceId)
        c.onEvent(RelayEvent.VoiceRoomChanged(games))
        assertEquals(listOf("Lounge", "Games"), c.rooms.value["s1"]!!.map { it.name })
        c.onEvent(RelayEvent.VoiceRoomChanged(lounge.copy(name = "Den", participants = listOf(admin))))
        assertEquals(listOf("Den", "Games"), c.rooms.value["s1"]!!.map { it.name })
        assertEquals(listOf(admin), c.rooms.value["s1"]!!.first().participants)
        c.onEvent(RelayEvent.VoiceRoomDeleted("s1", "r-games"))
        assertEquals(listOf("Den"), c.rooms.value["s1"]!!.map { it.name })
        // On (re)connect the lists are fetched again.
        fake.addVoiceRoom("s1", "Late")
        c.onEvent(RelayEvent.Connected)
        eventually("refetched") { c.rooms.value["s1"]?.map { it.name } == listOf("Lounge", "Late") }
    }

    @Test fun createRenameDeleteUpdateTheList() = test { fake, c, _ ->
        fake.addVoiceRoom("s1", "Lounge")
        c.refresh(fake.spaces())
        val games = c.createRoom("s1", "Games")
        assertEquals(listOf("Lounge", "Games"), c.rooms.value["s1"]!!.map { it.name })
        c.renameRoom(games.id, "Cards")
        assertEquals(listOf("Lounge", "Cards"), c.rooms.value["s1"]!!.map { it.name })
        c.deleteRoom(games.id)
        assertEquals(listOf("Lounge"), c.rooms.value["s1"]!!.map { it.name })
    }

    @Test fun joinAndLeaveChangeActive() = test { fake, c, audio ->
        val lounge = fake.addVoiceRoom("s1", "Lounge"); val games = fake.addVoiceRoom("s1", "Games")
        c.refresh(fake.spaces())
        assertNull(c.active.value)
        c.join(lounge)
        assertEquals(lounge.id, c.active.value?.roomId)
        assertEquals("Lounge", c.active.value?.roomName)
        assertEquals(VoiceState.Connecting, c.active.value?.state)
        assertFalse(c.active.value!!.openMic, "push to talk by default on PC")
        val link = fake.voiceLinks.single()
        link.roster(listOf(fake.me.deviceId))
        eventually("live") { c.active.value?.state == VoiceState.Live }
        c.setMuted(true); assertTrue(c.active.value!!.muted)
        c.setTalking(true); assertTrue(c.active.value!!.talking)
        c.setOpenMic(true); assertTrue(c.active.value!!.openMic)
        // Joining another room leaves the first.
        c.join(games)
        assertTrue(link.closed, "the first room was left")
        assertEquals(games.id, c.active.value?.roomId)
        assertTrue(c.active.value!!.openMic, "the talking mode carries over")
        assertFalse(c.active.value!!.muted, "a new room starts unmuted")
        c.leave()
        assertNull(c.active.value)
        assertTrue(fake.voiceLinks.last().closed)
        eventually("audio stopped") { audio.mics.all { it.stopped } && audio.speakers.all { it.stopped } }
    }

    @Test fun deafenMutesTooAndUndeafenRestoresTheMute() = test { fake, c, _ ->
        val lounge = fake.addVoiceRoom("s1", "Lounge")
        c.refresh(fake.spaces())
        c.setDeafened(true) // outside a room: nothing to deafen
        assertNull(c.active.value)
        c.join(lounge)
        fake.voiceLinks.single().roster(listOf(fake.me.deviceId))
        eventually("live") { c.active.value?.state == VoiceState.Live }
        c.setDeafened(true)
        assertTrue(c.active.value!!.deafened); assertTrue(c.active.value!!.muted, "deafened people are muted too")
        c.setDeafened(false)
        assertFalse(c.active.value!!.deafened); assertFalse(c.active.value!!.muted, "the mic comes back as it was")
        c.setMuted(true); c.setDeafened(true); c.setDeafened(false)
        assertTrue(c.active.value!!.muted, "muted before deafening: still muted after")
        c.setDeafened(true); c.setMuted(false)
        assertFalse(c.active.value!!.deafened, "unmuting undeafens")
        c.leave()
    }

    @Test fun relayEndingTheSessionClearsActiveWithANotice() = test { fake, c, _ ->
        val lounge = fake.addVoiceRoom("s1", "Lounge")
        c.refresh(fake.spaces())
        val notice = async(start = CoroutineStart.UNDISPATCHED) { c.notices.first() }
        c.join(lounge)
        fake.voiceLinks.single().roster(listOf(fake.me.deviceId))
        eventually("live") { c.active.value?.state == VoiceState.Live }
        fake.voiceLinks.single().drop("room_deleted")
        eventually("ended") { c.active.value == null }
        assertEquals(Messages.voiceEnded("room_deleted", "Lounge"), notice.await())
    }

    @Test fun roomFullNoticeUsesTheRelaysLimit() = test { fake, c, _ ->
        val lounge = fake.addVoiceRoom("s1", "Lounge")
        c.refresh(fake.spaces())
        val others = List(4) { Peer("p$it", "P$it", DeviceKind.PHONE) }
        c.onEvent(RelayEvent.VoiceRoomChanged(lounge.copy(participants = others, maxParticipants = 4)))
        val notice = async(start = CoroutineStart.UNDISPATCHED) { c.notices.first() }
        c.join(lounge)
        fake.voiceLinks.single().drop("room_full")
        assertEquals("Lounge is full (4/4)", notice.await())
        // A room the controller has not listed: never "0/0".
        val other = VoiceRoom("unlisted", "s2", "Den", admin.deviceId)
        val second = async(start = CoroutineStart.UNDISPATCHED) { c.notices.first() }
        c.join(other)
        fake.voiceLinks.last().drop("room_full")
        assertEquals("Den is full (8/8)", second.await())
    }

    @Test fun sessionsUseTheGivenAudioThreads() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val count = AtomicInteger()
        val pool = Executors.newFixedThreadPool(2) { r -> Thread(r, "voice-audio-${count.incrementAndGet()}").apply { isDaemon = true } }
        try {
            val fake = FakeRelayApi(); fake.asMemberOf("s1", admin)
            val audio = Audio()
            val c = VoiceController(fake, scope, audio, audioDispatcher = pool.asCoroutineDispatcher())
            c.join(fake.addVoiceRoom("s1", "Lounge"))
            eventually("capture started") { audio.mics.single().startThread != null }
            assertTrue(audio.mics.single().startThread!!.startsWith("voice-audio-"), audio.mics.single().startThread)
            c.leave()
        } finally { scope.cancel(); pool.shutdownNow() }
    }

    @Test fun oldRelayHidesVoice() = test { fake, c, _ ->
        fake.addVoiceRoom("s1", "Lounge")
        c.refresh(fake.spaces())
        assertTrue(c.supported.value)
        fake.voiceRoomsOutdated = true
        c.refresh(fake.spaces())
        assertFalse(c.supported.value)
        assertTrue(c.rooms.value.isEmpty())
    }

    /** Until the first room list arrives the relay may be an old one: nothing for voice shows meanwhile. */
    @Test fun voiceIsHiddenUntilTheRoomsLoad() = test { fake, c, _ ->
        fake.addVoiceRoom("s1", "Lounge")
        assertFalse(c.supported.value, "unknown before the first load")
        fake.voiceRoomsOutdated = true
        c.refresh(fake.spaces())
        assertFalse(c.supported.value)
        fake.voiceRoomsOutdated = false
        c.refresh(fake.spaces())
        assertTrue(c.supported.value)
    }

    @Test fun voiceIsHiddenWhileNoListLoaded() = test { fake, c, _ ->
        fake.addVoiceRoom("s1", "Lounge")
        val spaces = fake.spaces()
        fake.failAllWith = app.mjolnir.client.RelayException(app.mjolnir.client.RelayErrorKind.NETWORK, "down")
        c.refresh(spaces)
        assertFalse(c.supported.value, "no answer yet: still unknown")
        fake.failAllWith = null
        c.refresh(spaces)
        assertTrue(c.supported.value)
        // Once known, a failed refresh keeps it.
        fake.failAllWith = app.mjolnir.client.RelayException(app.mjolnir.client.RelayErrorKind.NETWORK, "down")
        c.refresh(spaces)
        assertTrue(c.supported.value)
    }

    @Test fun theRostersParticipantsAreShownEvenForACallRoom() = test { fake, c, _ ->
        // A DM call's room is in no server's room list: who is in it comes only from the session's roster.
        c.join(VoiceRoom("call-1", "", "Call", fake.me.deviceId))
        val link = fake.voiceLinks.single()
        assertEquals(emptyList(), c.active.value!!.participants, "nobody known before the roster")
        link.roster(listOf(fake.me.deviceId, "sam"))
        eventually("both shown") { c.active.value?.participants == listOf(fake.me.deviceId, "sam") }
        link.roster(listOf(fake.me.deviceId))
        eventually("Sam left") { c.active.value?.participants == listOf(fake.me.deviceId) }
        c.leave()
    }

    @Test fun mutesAreSentAndShown() = test { fake, c, _ ->
        val lounge = fake.addVoiceRoom("s1", "Lounge")
        c.refresh(fake.spaces())
        c.join(lounge)
        val link = fake.voiceLinks.single()
        link.roster(listOf(fake.me.deviceId, "p1"), muted = listOf("p1"))
        eventually("p1 shows muted") { c.active.value?.mutedIds == setOf("p1") }
        assertTrue(link.mutes.isEmpty(), "nothing sent while unmuted")
        c.setMuted(true)
        assertEquals(listOf(true), link.mutes)
        eventually("self shows muted") { c.active.value?.mutedIds == setOf("p1", fake.me.deviceId) }
        // The relay's roster still lists this device unmuted (an older roster): the state is said again.
        link.roster(listOf(fake.me.deviceId, "p1"), muted = listOf("p1"))
        eventually("said again") { link.mutes == listOf(true, true) }
        assertTrue(fake.me.deviceId in c.active.value!!.mutedIds, "local state wins for self")
        // A reconnect while muted says so on the new link.
        link.drop()
        eventually("reconnected") { fake.voiceLinks.size == 2 }
        val again = fake.voiceLinks[1]
        eventually("mute said on the new link") { again.mutes == listOf(true) }
        again.roster(listOf(fake.me.deviceId, "p1"), muted = listOf(fake.me.deviceId))
        eventually("p1 no longer muted") { c.active.value?.mutedIds == setOf(fake.me.deviceId) }
        c.setMuted(false)
        assertEquals(listOf(true, false), again.mutes)
        eventually("self unmuted") { c.active.value?.mutedIds?.isEmpty() == true }
        assertEquals("dev-9", fake.me().deviceId)
        assertFalse(c.active.value!!.showsMuted("dev-9", "acct-1"), "the device id is not me")
        c.leave()
    }

    @Test fun leaveAndWaitClosesTheLink() = test { fake, c, _ ->
        val lounge = fake.addVoiceRoom("s1", "Lounge")
        c.refresh(fake.spaces())
        assertTrue(c.leaveAndWait(500), "nothing to leave")
        c.join(lounge)
        fake.voiceLinks.single().roster(listOf(fake.me.deviceId))
        eventually("live") { c.active.value?.state == VoiceState.Live }
        assertTrue(c.leaveAndWait(5_000))
        assertTrue(fake.voiceLinks.single().closed)
        assertNull(c.active.value)
    }

    @Test fun whoShowsMuted() {
        val a = ActiveVoice("r", "Lounge", VoiceState.Live, emptySet(), muted = false, talking = false, openMic = true, mutedIds = setOf("p1", "acct-1"))
        assertTrue(a.showsMuted("p1", "acct-1"), "another person, as the relay says")
        assertFalse(a.showsMuted("p2", "acct-1"))
        assertFalse(a.showsMuted("acct-1", "acct-1"), "this device as set here (the relay's view may lag)")
        assertTrue(a.copy(muted = true, mutedIds = emptySet()).showsMuted("acct-1", "acct-1"))
    }

    @Test fun phoneDefaultsToOpenMic() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        try {
            val fake = FakeRelayApi(); fake.asMemberOf("s1", admin)
            val c = VoiceController(fake, scope, Audio(), openMicByDefault = true)
            c.join(fake.addVoiceRoom("s1", "Lounge"))
            assertTrue(c.active.value!!.openMic)
            c.leave()
        } finally { scope.cancel() }
    }

    // ---- Clarity ----

    @Test fun setClarityReachesTheLiveSession() = test { fake, c, _ ->
        val lounge = fake.addVoiceRoom("s1", "Lounge")
        c.setClarity(VoiceClaritySettings(noiseAuto = false, noiseStrength = 0, echoAuto = false, echoAmountDb = 5))
        c.join(lounge)
        fake.voiceLinks.single().roster(listOf(fake.me.deviceId))
        eventually("the starting settings apply") { c.clarityStatus.value?.let { it.noiseStrength == 0 && it.echoAmountDb == 5 } == true }
        c.setClarity(VoiceClaritySettings(noiseAuto = false, noiseStrength = 80, echoAuto = false, echoAmountDb = 25))
        eventually("live changes apply") { c.clarityStatus.value?.let { it.noiseStrength == 80 && it.echoAmountDb == 25 } == true }
        c.leave()
    }

    @Test fun clarityStatusOnlyInVoice() = test { fake, c, _ ->
        val lounge = fake.addVoiceRoom("s1", "Lounge")
        assertNull(c.clarityStatus.value)
        c.join(lounge)
        assertTrue(c.clarityStatus.value != null, "in voice")
        val status = c.clarityStatus.value!!
        assertFalse(status.noisePaused)
        assertEquals(12, status.echoAmountDb, "Auto starts at 12 dB")
        c.leave()
        assertNull(c.clarityStatus.value, "after leaving")
        // A session the relay ends clears it too.
        c.join(lounge)
        assertTrue(c.clarityStatus.value != null)
        fake.voiceLinks.last().drop("room_deleted")
        eventually("cleared") { c.clarityStatus.value == null }
    }

    @Test fun noEchoReductionWithThePlatformsCanceller() = test(audio = Audio(aec = true)) { fake, c, _ ->
        c.join(fake.addVoiceRoom("s1", "Lounge"))
        assertNull(c.clarityStatus.value!!.echoAmountDb)
        c.leave()
    }

    /** A device far too slow for the model (each frame "takes" 15 ms) pauses noise removal, and says so once. */
    @Test fun pausedNoiseRemovalNoticeOnce() {
        var t = 0L
        val slow = { NoiseRemover(clock = { t += 15_000_000; t }) }
        test(newNoiseRemover = slow) { fake, c, _ ->
            val notices = Collections.synchronizedList(mutableListOf<String>())
            val collector = launch { c.notices.collect { notices += it } }
            c.join(fake.addVoiceRoom("s1", "Lounge"))
            fake.voiceLinks.single().roster(listOf(fake.me.deviceId))
            eventually("paused") { c.clarityStatus.value?.noisePaused == true }
            eventually("noticed") { Messages.NOISE_REMOVAL_PAUSED in notices }
            delay(600) // several more status updates
            assertEquals(listOf(Messages.NOISE_REMOVAL_PAUSED), notices.toList())
            assertEquals("Noise removal paused to keep your audio smooth.", Messages.NOISE_REMOVAL_PAUSED)
            collector.cancel()
            c.leave()
        }
    }

    @Test fun switchDevicesKeepsTheSession() = test { fake, c, audio ->
        c.join(fake.addVoiceRoom("s1", "Lounge"))
        val link = fake.voiceLinks.single()
        link.roster(listOf(fake.me.deviceId))
        eventually("live") { c.active.value?.state == VoiceState.Live }
        eventually("capture started") { audio.mics.single().started }
        audio.key = "Headset"
        c.switchDevices()
        eventually("new devices") { audio.mics.size == 2 && audio.mics[1].started && audio.speakers[1].started }
        eventually("old devices stopped") { audio.mics[0].stopped && audio.speakers[0].stopped }
        assertEquals(1, fake.voiceLinks.size, "same link")
        assertFalse(link.closed)
        assertEquals(VoiceState.Live, c.active.value?.state)
        c.leave()
    }

    /** The capture thread's remember never waits on the app's store; the store gets the writes later, latest winning. */
    @Test fun echoMemoryWritesLeaveTheAudioThread() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val release = java.util.concurrent.CountDownLatch(1)
        val stored = java.util.concurrent.ConcurrentHashMap<String, Float>()
        val slowStore = object : app.mjolnir.client.voice.clarity.EchoMemory {
            override fun leakDb(speakerKey: String): Float? = stored[speakerKey] ?: -30f
            override fun remember(speakerKey: String, leakDb: Float) { release.await(); stored[speakerKey] = leakDb }
        }
        try {
            val memory = OffThreadEchoMemory(slowStore, scope)
            assertEquals(-30f, memory.leakDb("Speakers"), "starts from the store")
            val start = System.nanoTime()
            memory.remember("Speakers", -20f)
            memory.remember("Speakers", -18f)
            assertTrue((System.nanoTime() - start) / 1_000_000 < 500, "remember didn't wait for the store")
            assertEquals(-18f, memory.leakDb("Speakers"), "known at once")
            assertTrue(stored.isEmpty())
            release.countDown()
            eventually("the store has the latest") { stored["Speakers"] == -18f }
            delay(100)
            assertEquals(-18f, stored["Speakers"])
        } finally { scope.cancel() }
    }

    /** A speaker that can't be opened: the new microphone is closed again and the call stays on its old devices. */
    @Test fun failedSwitchClosesTheNewMicAndKeepsTheOldDevices() = test { fake, c, audio ->
        c.join(fake.addVoiceRoom("s1", "Lounge"))
        fake.voiceLinks.single().roster(listOf(fake.me.deviceId))
        eventually("live") { c.active.value?.state == VoiceState.Live }
        eventually("capture started") { audio.mics.single().started }
        audio.outputFails = true
        assertFalse(c.switchDevices(), "not switched")
        assertEquals(2, audio.mics.size)
        assertTrue(audio.mics[1].stopped, "the new microphone was closed")
        assertFalse(audio.mics[1].started)
        delay(200)
        assertFalse(audio.mics[0].stopped, "still on the old microphone")
        assertFalse(audio.speakers[0].stopped, "and the old speaker")
        assertEquals(VoiceState.Live, c.active.value?.state)
        audio.outputFails = false
        assertTrue(c.switchDevices())
        c.leave()
    }

    /** A microphone unplugged mid-call: its reads fail, the devices are opened again (the apps fall back there) and the call goes on. */
    @Test fun aLostMicrophoneReopensTheDevices() = test { fake, c, audio ->
        c.join(fake.addVoiceRoom("s1", "Lounge"))
        val link = fake.voiceLinks.single()
        link.roster(listOf(fake.me.deviceId))
        eventually("live") { c.active.value?.state == VoiceState.Live }
        eventually("capture started") { audio.mics.single().started }
        audio.mics[0].lost = true
        eventually("devices opened again") { audio.mics.size == 2 && audio.mics[1].started && audio.speakers.size == 2 && audio.speakers[1].started }
        eventually("old devices stopped") { audio.mics[0].stopped && audio.speakers[0].stopped }
        delay(300)
        assertEquals(2, audio.mics.size, "one reopen")
        assertEquals(VoiceState.Live, c.active.value?.state)
        assertEquals(1, fake.voiceLinks.size, "same link")
        assertFalse(link.closed)
        c.leave()
    }

    @Test fun aLostSpeakerReopensTheDevices() = test { fake, c, audio ->
        c.join(fake.addVoiceRoom("s1", "Lounge"))
        fake.voiceLinks.single().roster(listOf(fake.me.deviceId))
        eventually("live") { c.active.value?.state == VoiceState.Live }
        eventually("playout started") { audio.speakers.single().started }
        audio.speakers[0].lost = true
        eventually("devices opened again") { audio.mics.size == 2 && audio.speakers.size == 2 && audio.speakers[1].started }
        assertEquals(VoiceState.Live, c.active.value?.state)
        c.leave()
    }

    /** A device that keeps failing is retried at most once a second, and after a few tries the call ends as an audio error. */
    @Test fun aDeviceThatKeepsFailingEndsTheCallAsAnAudioError() = test { fake, c, audio ->
        val lounge = fake.addVoiceRoom("s1", "Lounge")
        c.refresh(fake.spaces())
        val notice = async(start = CoroutineStart.UNDISPATCHED) { c.notices.first() }
        audio.micsLost = true
        c.join(lounge)
        fake.voiceLinks.single().roster(listOf(fake.me.deviceId))
        eventually("ended") { c.active.value == null }
        assertEquals(Messages.voiceEnded(VoiceSession.AUDIO_ERROR, "Lounge"), notice.await())
        val opens = audio.inputAt.toList()
        assertTrue(opens.size in 2..5, "opened ${opens.size} times")
        // The first reopen is at once; each one after waits a second.
        for (i in 2 until opens.size) assertTrue(opens[i] - opens[i - 1] >= 900, "retried after ${opens[i] - opens[i - 1]} ms")
    }

    /** The noise model's weights load on the audio threads when the controller is made, not on the caller's (UI) thread at the first join. */
    @Test fun theNoiseModelLoadsOffTheCallersThread() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val pool = Executors.newFixedThreadPool(1) { r -> Thread(r, "voice-audio-warm").apply { isDaemon = true } }
        val loadedOn = java.util.concurrent.CompletableFuture<String>()
        try {
            val fake = FakeRelayApi(); fake.asMemberOf("s1", admin)
            VoiceController(fake, scope, Audio(), audioDispatcher = pool.asCoroutineDispatcher(), warmUp = { loadedOn.complete(Thread.currentThread().name) })
            val thread = loadedOn.get(10, java.util.concurrent.TimeUnit.SECONDS)
            assertTrue(thread.startsWith("voice-audio-warm"), "loaded on $thread") // coroutine debug mode appends the coroutine
        } finally { scope.cancel(); pool.shutdown() }
    }
}
