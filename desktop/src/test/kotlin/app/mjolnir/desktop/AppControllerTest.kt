@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package app.mjolnir.desktop

import app.mjolnir.client.*
import app.mjolnir.protocol.*
import java.io.File
import kotlin.test.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir

class AppControllerTest {
    private val phone = Peer("ph", "Pixel 8", DeviceKind.PHONE)
    @TempDir lateinit var dir: File

    private fun TestScope.controller(
        api: RelayApi, urls: MutableList<String> = mutableListOf(),
        launchAtLogin: (Boolean) -> Boolean = { false }, sendTo: (Boolean) -> Boolean = { false },
        shareMenu: (Boolean, Boolean) -> ShareMenuResult = { _, _ -> ShareMenuResult.FAILED },
        config: String = """{"relayUrl":"https://a.example","deviceId":"old-id","token":"old-token","deviceName":"PC","saveDir":"${File(dir, "save").path.replace("\\", "\\\\")}"}""",
        voiceAudio: (() -> app.mjolnir.client.voice.clarity.VoiceClaritySettings, (String) -> Unit) -> app.mjolnir.client.voice.VoiceAudioFactory = { s, f -> app.mjolnir.desktop.voice.DesktopAudioFactory(s, f) },
    ): Pair<AppController, CoroutineScope> {
        File(dir, "config.json").writeText(config)
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        return AppController(dir, scope, launchAtLoginSetter = launchAtLogin, sendToSetter = sendTo, shareMenuSetter = shareMenu, newUpdater = { offlineUpdater(dir, it) }, newVoiceAudio = voiceAudio) { url, _ -> urls += url; api } to scope
    }

    private fun TestScope.notes(c: AppController): MutableList<String> {
        val notes = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { c.notifications.collect { notes += it } }
        return notes
    }

    // the accept call outlives the dialog's scope; the request clears only after the relay answered
    @Test fun acceptCompletesAfterWindowScopeIsCancelled() = runTest {
        val fake = FakeRelayApi().apply { peers += phone }
        val gate = CompletableDeferred<Unit>()
        val api = object : RelayApi by fake {
            override suspend fun acceptPairing(pairingId: String) { gate.await(); fake.acceptPairing(pairingId) }
        }
        val (c, scope) = controller(api)
        val notes = notes(c)
        val req = RelayEvent.PairRequested("pair-1", phone)
        c.onPairRequested(req)

        val window = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        window.launch { c.answerPairRequest(req, accept = true) }; runCurrent()
        assertEquals(req, c.pairRequest.value) // still showing while the call is in flight
        assertNull(c.answerPairRequest(req, accept = true)) // a second click is ignored
        window.cancel() // the dialog leaves the composition
        gate.complete(Unit); runCurrent()

        assertEquals(listOf("pair-1"), fake.accepted)
        assertNull(c.pairRequest.value)
        assertEquals(listOf(phone), c.peers.value)
        assertEquals(listOf("Paired with Pixel 8"), notes)
        scope.cancel()
    }

    // a failed answer still clears the request and says what went wrong in a sentence
    @Test fun failedRejectClearsRequestWithSentence() = runTest {
        val fake = FakeRelayApi()
        val api = object : RelayApi by fake {
            override suspend fun rejectPairing(pairingId: String) = throw RelayException(RelayErrorKind.NETWORK, "offline")
        }
        val (c, scope) = controller(api)
        val notes = notes(c)
        val req = RelayEvent.PairRequested("pair-1", phone)
        c.onPairRequested(req)
        c.answerPairRequest(req, accept = false); runCurrent()
        assertNull(c.pairRequest.value)
        assertEquals(listOf("Couldn't answer the request: no connection."), notes)
        scope.cancel()
    }

    // accepting with no target yet makes the new device the target; an existing target is kept
    @Test fun acceptRemembersTheNewDeviceOnlyWhenNoTarget() = runTest {
        val fake = FakeRelayApi().apply { peers += phone }
        val (c, scope) = controller(fake)
        assertNull(c.config.value.lastPhoneId)
        val req = RelayEvent.PairRequested("pair-1", phone)
        c.onPairRequested(req)
        c.answerPairRequest(req, accept = true); runCurrent()
        assertEquals("ph", c.config.value.lastPhoneId)

        val other = Peer("ph2", "Pixel 6", DeviceKind.PHONE)
        val req2 = RelayEvent.PairRequested("pair-2", other)
        c.onPairRequested(req2)
        c.answerPairRequest(req2, accept = true); runCurrent()
        assertEquals("ph", c.config.value.lastPhoneId)
        scope.cancel()
    }

    // the claim used the code up, so a reject asks the pair window for a fresh one; an accept does not
    @Test fun rejectAsksForAFreshCode() = runTest {
        val fake = FakeRelayApi()
        val (c, scope) = controller(fake)
        var fresh = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { c.codeUsedUp.collect { fresh++ } }
        val req = RelayEvent.PairRequested("pair-1", phone)
        c.onPairRequested(req)
        c.answerPairRequest(req, accept = false); runCurrent()
        assertEquals(listOf("pair-1"), fake.rejected)
        assertEquals(1, fresh)
        val req2 = RelayEvent.PairRequested("pair-2", phone)
        c.onPairRequested(req2)
        c.answerPairRequest(req2, accept = true); runCurrent()
        assertEquals(1, fresh)
        scope.cancel()
    }

    // a failed accept can't be retried (the dialog is gone) and the claim used the code up: ask for a fresh one
    @Test fun failedAcceptAsksForAFreshCode() = runTest {
        val fake = FakeRelayApi()
        val api = object : RelayApi by fake {
            override suspend fun acceptPairing(pairingId: String) = throw RelayException(RelayErrorKind.NETWORK, "offline")
        }
        val (c, scope) = controller(api)
        val notes = notes(c)
        var fresh = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { c.codeUsedUp.collect { fresh++ } }
        val req = RelayEvent.PairRequested("pair-1", phone)
        c.onPairRequested(req)
        c.answerPairRequest(req, accept = true); runCurrent()
        assertEquals(1, fresh)
        assertEquals(listOf("Couldn't answer the request: no connection."), notes)
        assertNull(c.config.value.lastPhoneId)
        scope.cancel()
    }

    // changing the relay runs in the controller's scope, clears credentials and registers on the new relay
    @Test fun changeRelayReRegistersOnNewRelay() = runTest {
        val fake = FakeRelayApi(); val urls = mutableListOf<String>()
        val (c, scope) = controller(fake, urls)
        val window = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        window.launch { c.changeRelay("https://b.example") }
        runCurrent(); window.cancel(); runCurrent()
        assertEquals("https://b.example", c.config.value.relayUrl)
        assertEquals("tok-1", c.config.value.token); assertEquals("dev-1", c.config.value.deviceId)
        assertEquals(listOf("PC" to DeviceKind.PC), fake.registerCalls)
        assertEquals("https://b.example", urls.last())
        scope.cancel()
    }

    // a hand-edited config with plain http to a remote host never gets a client
    @Test fun plainHttpToRemoteRelayGetsNoClient() = runTest {
        File(dir, "config.json").writeText(
            """{"relayUrl":"http://relay.example.com","deviceName":"PC","saveDir":"${File(dir, "save").path.replace("\\", "\\\\")}"}"""
        )
        val urls = mutableListOf<String>()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val c = AppController(dir, scope, newUpdater = { offlineUpdater(dir, it) }) { url, _ -> urls += url; FakeRelayApi() }
        assertNull(c.api())
        c.start(); runCurrent()
        assertTrue(urls.isEmpty())
        scope.cancel()
    }

    // a file that cannot be read says so instead of blaming the relay
    @Test fun unreadableFileNotificationNamesTheFile() = runTest {
        val fake = FakeRelayApi()
        val (c, scope) = controller(fake)
        val notes = notes(c)
        val gone = File(dir, "gone.txt")
        c.send(phone, emptyList(), listOf(LocalUpload(gone.absolutePath, "gone.txt", "text/plain", 4)))
        val deadline = System.currentTimeMillis() + 5_000 // the read itself runs on Dispatchers.IO
        while (notes.none { it.startsWith("Not sent") } && System.currentTimeMillis() < deadline) { runCurrent(); Thread.sleep(10) }
        assertTrue("Not sent: Couldn't read gone.txt." in notes, notes.toString())
        assertTrue(fake.sent.isEmpty())
        scope.cancel()
    }

    @Test fun pairingSentences() {
        assertEquals("Couldn't get a code: no connection.", couldntGetCode("no connection"))
        assertEquals("Couldn't answer the request: the relay had a problem.", couldntAnswer("the relay had a problem"))
    }

    @Test fun queueSurvivesWindowClose() = runTest {
        val (c, _) = controller(FakeRelayApi())
        c.updateSend { it.withText("https://a.com") }
        c.openWindow(); c.openWindow()
        assertEquals(listOf("https://a.com"), c.send.value.links)
    }

    @Test fun sendSelectedKeepsUnchecked() = runTest {
        val fake = FakeRelayApi().apply { peers += phone }
        val (c, _) = controller(fake)
        c.refreshPeers()
        c.updateSend { it.withTargets(listOf(phone), null).withText("https://a.com https://b.com").toggle("https://b.com") }
        c.sendSelected().join()
        assertEquals(listOf("https://b.com"), c.send.value.links)
        assertTrue(c.send.value.selected.isEmpty())
    }

    @Test fun handOffOpensSendTabOnce() = runTest {
        val (c, _) = controller(FakeRelayApi())
        val opened = mutableListOf<MainTab>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { c.openRequests.collect { opened += it } }
        val f1 = File(dir, "one.txt").apply { writeText("1") }
        val f2 = File(dir, "two.txt").apply { writeText("2") }
        c.handOff(listOf(f1)).join()
        c.handOff(listOf(f2)).join()
        assertEquals(listOf(MainTab.SEND, MainTab.SEND), opened)
        assertEquals(2, c.send.value.files.size)
    }

    // The Windows Share panel: the link joins the queue, next to what is there, and nothing is sent.
    @Test fun sharedLinkJoinsTheQueue() = runTest {
        val fake = FakeRelayApi().apply { peers += phone }
        val (c, _) = controller(fake)
        c.refreshPeers()
        val opened = mutableListOf<MainTab>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { c.openRequests.collect { opened += it } }
        c.updateSend { it.withText("https://a.com https://b.com").copy(selected = setOf("https://a.com")) }
        c.onLaunchedAgain(emptyList(), MainTab.DEVICES, "https://new.example/x")!!.join()
        assertEquals(listOf("https://a.com", "https://b.com", "https://new.example/x"), c.send.value.links)
        assertEquals(setOf("https://a.com", "https://new.example/x"), c.send.value.selected) // an unticked link stays unticked
        assertEquals(listOf(MainTab.SEND), opened)
        assertTrue(fake.sent.isEmpty())
    }

    @Test fun sharedTextWithoutALinkSaysSo() = runTest {
        val (c, _) = controller(FakeRelayApi())
        c.updateSend { it.withText("https://a.com") }
        c.handOff(emptyList(), "just words").join()
        assertEquals(Messages.NO_LINKS, c.send.value.notice)
        assertEquals("https://a.com", c.send.value.text)
    }

    @Test fun shareMenuSettingFollowsWhatWindowsAccepted() = runTest {
        var answer = ShareMenuResult.DECLINED; val asked = mutableListOf<Pair<Boolean, Boolean>>()
        val (c, scope) = controller(FakeRelayApi(), shareMenu = { on, mayAsk -> asked += on to mayAsk; answer })
        val on = c.config.value.toDraft().copy(shareMenu = true)
        assertEquals(SHARE_MENU_DECLINED, c.applySettings(on)); assertFalse(c.config.value.shareMenu)
        answer = ShareMenuResult.FAILED
        assertEquals(SHARE_MENU_FAILED, c.applySettings(on)); assertFalse(c.config.value.shareMenu)
        assertNull(c.ensureShareMenu()) // off: nothing to keep up
        answer = ShareMenuResult.OK
        assertNull(c.applySettings(on)); assertTrue(c.config.value.shareMenu)
        c.ensureShareMenu()!!.join() // at start, after an update: never an administrator prompt
        assertNull(c.applySettings(c.config.value.toDraft().copy(shareMenu = false))); assertFalse(c.config.value.shareMenu)
        assertEquals(listOf(true to true, true to true, true to true, true to false, false to true), asked)
        scope.cancel()
    }

    @Test fun uncheckedFileStaysAfterSend() = runTest {
        val fake = FakeRelayApi().apply { peers += phone }
        val (c, _) = controller(fake)
        c.refreshPeers()
        val a = File(dir, "a.txt").apply { writeText("a") }
        val b = File(dir, "b.txt").apply { writeText("b") }
        c.updateSend { it.withTargets(listOf(phone), null).withFiles(listOf(a, b)) }
        val keyB = uploadUnitKey(c.send.value.files.single { it.relativePath == "b.txt" })
        c.updateSend { it.toggle(keyB) }
        c.sendSelected().join()
        assertEquals(listOf("b.txt"), c.send.value.files.map { it.relativePath })
    }

    @Test fun sendNoticeGoesToTrayOnlyWhileWindowHidden() = runTest {
        val fake = FakeRelayApi().apply { peers += phone }
        val (c, _) = controller(fake)
        c.refreshPeers()
        val notes = notes(c)
        c.updateSend { it.withTargets(listOf(phone), null).withText("https://a.com") }
        c.mainWindowVisible = true
        c.sendSelected().join()
        assertTrue(notes.isEmpty()); assertNotNull(c.send.value.notice)
        c.mainWindowVisible = false
        c.updateSend { it.withText("https://b.com") }
        c.sendSelected().join()
        assertEquals(1, notes.size)
    }

    @Test fun sendingClearsSelectedRowOfSentItem() = runTest {
        val fake = FakeRelayApi().apply { peers += phone }
        val (c, _) = controller(fake)
        c.refreshPeers()
        c.updateSend { it.withTargets(listOf(phone), null).withText("https://a.com").selectRow("https://a.com") }
        c.sendSelected().join()
        assertNull(c.send.value.selectedRow)
    }
    // ---- M5 ----------------------------------------------------------------------------------------------------

    @Test fun saveAppliesAllFields() = runTest {
        val fake = FakeRelayApi()
        val launched = mutableListOf<Boolean>(); val sendTos = mutableListOf<Boolean>()
        val (c, scope) = controller(fake, launchAtLogin = { launched += it; true }, sendTo = { sendTos += it; true })
        val draft = SettingsDraft(
            relayUrl = "https://b.example/", deviceName = " Desk ", saveDir = File(dir, "elsewhere").path,
            openLinksOnArrival = false, launchAtLogin = true, sendToMenu = false, keepInTray = false,
        )
        var result: String? = "unset"
        c.saveSettings(draft) { result = it }.join(); runCurrent()
        assertNull(result)
        val cfg = c.config.value
        assertEquals("https://b.example", cfg.relayUrl)
        assertEquals("Desk", cfg.deviceName)
        assertEquals(File(dir, "elsewhere").path, cfg.saveDir)
        assertFalse(cfg.openLinksOnArrival); assertFalse(cfg.keepInTray)
        assertTrue(cfg.launchAtLogin); assertFalse(cfg.sendToMenu)
        assertEquals(listOf(true), launched); assertEquals(listOf(false), sendTos)
        assertEquals("tok-1", cfg.token) // the relay switch registered anew
        assertEquals("Desk", fake.registerCalls.last().first) // under the new name
        scope.cancel()
    }

    @Test fun saveLeavesUnchangedOsSettingsAlone() = runTest {
        val (c, scope) = controller(
            FakeRelayApi(), launchAtLogin = { fail("not touched") }, sendTo = { fail("not touched") },
            config = """{"relayUrl":"https://a.example","deviceId":"d","token":"t","deviceName":"PC"}""",
        )
        val draft = c.config.value.toDraft().copy(deviceName = "Desk")
        assertNull(c.applySettings(draft))
        assertEquals("Desk", c.config.value.deviceName)
        assertNull(c.config.value.saveDir) // the shown default is not stored as a custom folder
        scope.cancel()
    }

    @Test fun saveRejectsAnInvalidDraftWithoutChangingAnything() = runTest {
        val (c, scope) = controller(FakeRelayApi())
        val before = c.config.value
        assertEquals(USE_HTTPS, c.applySettings(before.toDraft().copy(relayUrl = "http://x.example.com")))
        assertEquals(NAME_REQUIRED, c.applySettings(before.toDraft().copy(deviceName = " ")))
        assertEquals(before, c.config.value)
        scope.cancel()
    }

    @Test fun saveReportsAnOsSettingThatFailed() = runTest {
        val (c, scope) = controller(FakeRelayApi(), launchAtLogin = { false })
        val error = c.applySettings(c.config.value.toDraft().copy(launchAtLogin = true))
        assertNotNull(error)
        assertFalse(c.config.value.launchAtLogin)
        scope.cancel()
    }

    @Test fun unpairRemovesNickname() = runTest {
        val fake = FakeRelayApi().apply { peers += phone }
        val (c, scope) = controller(fake)
        c.refreshPeers()
        c.nicknames.set("ph", "Dad's phone")
        c.unpair(phone)
        assertEquals(listOf("ph"), fake.unpaired)
        assertNull(c.nicknames.get("ph"))
        scope.cancel()
    }

    @Test fun failedUnpairKeepsNickname() = runTest {
        val fake = FakeRelayApi().apply { peers += phone }
        val api = object : RelayApi by fake {
            override suspend fun unpair(deviceId: String) = throw RelayException(RelayErrorKind.NETWORK, "offline")
        }
        val (c, scope) = controller(api)
        c.nicknames.set("ph", "Dad's phone")
        c.unpair(phone)
        assertEquals("Dad's phone", c.nicknames.get("ph"))
        scope.cancel()
    }

    @Test fun renameNicknameUpdatesSendCards() = runTest {
        val fake = FakeRelayApi().apply { peers += phone }
        val (c, scope) = controller(fake)
        c.refreshPeers()
        val peer = c.send.value.groups.single().peers.single()
        assertEquals("Pixel 8", c.nicknames.displayName(peer))
        c.nicknames.set("ph", "Dad's phone")
        assertEquals("Dad's phone", c.nicknames.displayName(c.send.value.groups.single().peers.single()))
        c.nicknames.set("ph", "")
        assertEquals("Pixel 8", c.nicknames.displayName(peer))
        scope.cancel()
    }

    @Test fun sendMessagesUseTheNickname() = runTest {
        val fake = FakeRelayApi().apply { peers += phone }
        val (c, scope) = controller(fake)
        val notes = notes(c)
        c.nicknames.set("ph", "Dad's phone")
        assertEquals("Sent 1 tab to Dad's phone", c.send(phone, listOf(Tab("https://a.com")), emptyList()).message)
        assertTrue(notes.isEmpty())
        scope.cancel()
    }

    @Test fun relayStatusFollowsTheEventsStream() = runTest {
        val fake = FakeRelayApi()
        val (c, scope) = controller(fake)
        val seen = mutableListOf<RelayStatus>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { c.relayStatus.collect { seen += it } }
        runCurrent()
        assertEquals(RelayStatus.CONNECTING, c.relayStatus.value) // registered, nothing connected yet
        c.start(); runCurrent()
        assertEquals(RelayStatus.CONNECTING, c.relayStatus.value) // the stream is open but has not said Connected
        fake.events.emit(RelayEvent.Connected); runCurrent()
        assertEquals(RelayStatus.CONNECTED, c.relayStatus.value)
        fake.events.emit(RelayEvent.Disconnected); runCurrent()
        assertEquals(RelayStatus.CONNECTING, c.relayStatus.value)
        fake.events.emit(RelayEvent.Connected); runCurrent()
        assertEquals(RelayStatus.CONNECTED, c.relayStatus.value)
        assertEquals(listOf(RelayStatus.CONNECTING, RelayStatus.CONNECTED, RelayStatus.CONNECTING, RelayStatus.CONNECTED), seen)
        assertEquals("Relay connected", RelayStatus.CONNECTED.label)
        assertEquals("Connecting…", RelayStatus.CONNECTING.label)
        assertEquals("Relay not set", RelayStatus.NOT_SET.label)
        scope.cancel()
    }

    @Test fun relayStatusIsNotSetWithoutAValidAddress() = runTest {
        val (c, scope) = controller(FakeRelayApi(), config = """{"relayUrl":"","deviceName":"PC"}""")
        runCurrent()
        assertEquals(RelayStatus.NOT_SET, c.relayStatus.value)
        scope.cancel()
    }

    @Test fun relayStatusDropsToConnectingWhenTheServiceStops() = runTest {
        val fake = FakeRelayApi()
        val (c, scope) = controller(fake)
        c.start(); runCurrent()
        fake.events.emit(RelayEvent.Connected); runCurrent()
        assertEquals(RelayStatus.CONNECTED, c.relayStatus.value)
        c.changeRelay("https://b.example"); runCurrent()
        assertEquals(RelayStatus.CONNECTING, c.relayStatus.value) // the old stream is gone, the new one has not connected
        scope.cancel()
    }

    @Test fun sendResultIsNotifiedUnlessTheSendTabIsShowing() = runTest {
        val fake = FakeRelayApi().apply { peers += phone }
        val (c, _) = controller(fake)
        c.refreshPeers()
        val notes = notes(c)
        c.mainWindowVisible = true
        c.mainWindowTab = MainTab.SEND
        c.updateSend { it.withTargets(listOf(phone), null).withText("https://a.com") }
        c.sendSelected().join()
        assertTrue(notes.isEmpty())
        c.mainWindowTab = MainTab.DEVICES // the window shows another tab: the result must still be seen
        c.updateSend { it.withText("https://b.com") }
        c.sendSelected().join()
        assertEquals(1, notes.size)
        assertNotNull(c.send.value.notice)
    }

    // ---- M5 fix round 1 ----------------------------------------------------------------------------------------

    @Test fun checkboxSaveWithTrailingSlashRelayDoesNotSwitch() = runTest {
        val fake = FakeRelayApi().apply { peers += phone }
        val (c, scope) = controller(
            fake, config = """{"relayUrl":"https://a.example/","deviceId":"old-id","token":"old-token","deviceName":"PC"}""",
        )
        val draft = c.config.value.toDraft().copy(openLinksOnArrival = false)
        assertFalse(draft.relayChanged(c.config.value))
        assertNull(c.applySettings(draft)); runCurrent()
        assertTrue(fake.registerCalls.isEmpty())
        assertEquals("old-token", c.config.value.token); assertEquals("old-id", c.config.value.deviceId)
        assertEquals("https://a.example/", c.config.value.relayUrl)
        assertFalse(c.config.value.openLinksOnArrival)
        scope.cancel()
    }

    @Test fun relayAndNameChangeWorksWhenOldRelayDown() = runTest {
        val fake = FakeRelayApi()
        val api = object : RelayApi by fake {
            override suspend fun rename(name: String): Peer = throw RelayException(RelayErrorKind.NETWORK, "offline")
        }
        val (c, scope) = controller(api)
        val draft = c.config.value.toDraft().copy(relayUrl = "https://b.example", deviceName = "Desk")
        assertNull(c.applySettings(draft)); runCurrent()
        assertEquals("Desk", c.config.value.deviceName)
        assertEquals("https://b.example", c.config.value.relayUrl)
        assertEquals("Desk", fake.registerCalls.last().first) // registered anew under the new name
        scope.cancel()
    }

    // ---- final review fixes ------------------------------------------------------------------------------------

    @Test fun secondLaunchWithoutPathsOpensTheWindowOnTheLastTab() = runTest {
        val (c, scope) = controller(FakeRelayApi())
        val opened = mutableListOf<MainTab>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { c.openRequests.collect { opened += it } }
        c.onLaunchedAgain(emptyList(), MainTab.RECEIVED)?.join()
        assertEquals(listOf(MainTab.RECEIVED), opened)
        assertTrue(c.send.value.files.isEmpty())
        scope.cancel()
    }

    @Test fun secondLaunchWithPathsQueuesThemOnTheSendTab() = runTest {
        val (c, scope) = controller(FakeRelayApi())
        val opened = mutableListOf<MainTab>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { c.openRequests.collect { opened += it } }
        c.onLaunchedAgain(listOf(File(dir, "one.txt").apply { writeText("1") }), MainTab.RECEIVED)?.join()
        assertEquals(listOf(MainTab.SEND), opened)
        assertEquals(1, c.send.value.files.size)
        scope.cancel()
    }

    @Test fun aSendInFlightBlocksASecondOne() = runTest {
        val fake = FakeRelayApi().apply { peers += phone }
        val gate = CompletableDeferred<Unit>()
        val api = object : RelayApi by fake {
            override suspend fun send(to: String, tabs: List<Tab>, fileIds: List<String>, spaceId: String?): SendResponse { gate.await(); return fake.send(to, tabs, fileIds, spaceId) }
        }
        val (c, scope) = controller(api)
        c.refreshPeers()
        c.updateSend { it.withTargets(listOf(phone), null).withText("https://a.com") }
        val first = c.sendSelected(); runCurrent()
        assertTrue(c.send.value.sending)
        c.sendSelected().join() // ignored while the first runs
        gate.complete(Unit); first.join()
        assertEquals(1, fake.sent.size)
        assertFalse(c.send.value.sending)
        scope.cancel()
    }

    @Test fun remoteUnpairRemovesTheNickname() = runTest {
        val fake = FakeRelayApi()
        val (c, scope) = controller(fake)
        c.nicknames.set("ph", "Dad's phone")
        c.refreshAfterSpaceChange() // what the unpaired event leads to: the relay no longer lists the device
        assertNull(c.nicknames.get("ph"))
        scope.cancel()
    }

    @Test fun changingRelayClearsAllNicknames() = runTest {
        val (c, scope) = controller(FakeRelayApi())
        c.nicknames.set("ph", "Dad's phone")
        c.changeRelay("https://b.example"); runCurrent()
        assertTrue(c.nicknames.changes.value.isEmpty())
        scope.cancel()
    }

    @Test fun queuedFilesKeepTheRealNameAndNotifyWithTheNickname() = runTest {
        val fake = FakeRelayApi().apply { peers += phone }
        val (c, scope) = controller(fake)
        c.nicknames.set("ph", "Dad's phone")
        val f = File(dir, "a.txt").apply { writeText("a") }
        val up = LocalUpload(f.absolutePath, "a.txt", "text/plain", 1)
        assertTrue("Dad's phone" in c.send(phone, emptyList(), listOf(up)).message)
        assertTrue("\"toName\":\"Pixel 8\"" in File(dir, "outbox.json").readText(), File(dir, "outbox.json").readText())
        scope.cancel()
    }

    @Test fun sendFromASpaceCardCarriesThatSpace() = runTest {
        val fred = Peer("f", "Fred", DeviceKind.PC, SpaceRef("s2", "Work"))
        val fake = FakeRelayApi().apply { peers += listOf(Peer("f", "Fred", DeviceKind.PC, SpaceRef("s1", "Friends")), fred) }
        val (c, scope) = controller(fake)
        c.refreshPeers()
        c.updateSend { it.selectTarget(DestinationKey("f", "s2")).withText("https://a.com") }
        c.sendSelected().join()
        assertEquals(listOf("s2"), fake.sent.map { it.spaceId })
        assertEquals("f", c.config.value.lastPhoneId) // the persisted last-used stays the device id
        scope.cancel()
    }

    @Test fun fileSendFromASpaceCardNamesTheSpaceInTheNotification() = runTest {
        val fred = Peer("f", "Fred", DeviceKind.PC, SpaceRef("s2", "Work"))
        val fake = FakeRelayApi().apply { peers += fred }
        val (c, scope) = controller(fake)
        val f = File(dir, "a.txt").apply { writeText("a") }
        val up = LocalUpload(f.absolutePath, "a.txt", "text/plain", 1)
        val result = c.send(fred, listOf(Tab("https://a.com")), listOf(up))
        assertTrue("Sent 1 tab to Fred · Work" in result.message, result.message)
        assertTrue("\"spaceName\":\"Work\"" in File(dir, "outbox.json").readText(), File(dir, "outbox.json").readText())
        scope.cancel()
    }

    @Test fun spaceDeletedEventNotifiesAndRefreshes() = runTest {
        val fake = FakeRelayApi()
        val (c, scope) = controller(fake)
        val notes = notes(c)
        c.onSpaceDeleted(SpaceRef("s1", "Friends")); runCurrent()
        assertEquals(listOf("Friends was deleted."), notes)
        scope.cancel()
    }

    @Test fun joinRequestForASpaceKeepsTheLastDeviceAndAcceptsOnce() = runTest {
        val fake = FakeRelayApi()
        val (c, scope) = controller(fake)
        val notes = notes(c)
        val req = RelayEvent.PairRequested("pair-1", phone, SpaceRef("s1", "Friends"))
        c.onPairRequested(req)
        c.answerPairRequest(req, accept = true); runCurrent()
        assertEquals(listOf("pair-1"), fake.accepted)
        assertNull(c.config.value.lastPhoneId) // joining a space is not a pairing
        assertTrue(notes.isEmpty())
        scope.cancel()
    }

    /** A relay that lists [phone] once, as paired when [paired], else under each of [spaceIds], like /v1/peers does. */
    private inner class DedupingRelay(var paired: Boolean, var spaceIds: Set<String>) : RelayApi by FakeRelayApi() {
        override suspend fun peers(): List<Peer> =
            if (paired) listOf(phone) else spaceIds.sorted().map { phone.copy(space = SpaceRef(it, "Space $it")) }
        override suspend fun unpair(deviceId: String) { paired = false }
    }

    @Test fun unpairKeepsNicknameWhileASharedSpaceLinksTheDevice() = runTest {
        val relay = DedupingRelay(paired = true, spaceIds = setOf("s1"))
        val (c, scope) = controller(relay)
        c.refreshPeers()
        assertNull(c.peers.value.single().space) // listed once, as paired
        c.nicknames.set("ph", "Dad's phone")
        c.unpair(phone)
        assertEquals(listOf("s1"), c.peers.value.map { it.space?.id }) // reappears as a space entry
        assertEquals("Dad's phone", c.nicknames.get("ph"))
        scope.cancel()
    }

    @Test fun unpairRemovesNicknameWhenNothingElseLinks() = runTest {
        val relay = DedupingRelay(paired = true, spaceIds = emptySet())
        val (c, scope) = controller(relay)
        c.refreshPeers()
        c.nicknames.set("ph", "Dad's phone")
        c.unpair(phone)
        assertTrue(c.peers.value.isEmpty())
        assertNull(c.nicknames.get("ph"))
        scope.cancel()
    }

    @Test fun remoteLeaveOrRemovalPrunesNicknameWhenNothingLinks() = runTest {
        val fake = FakeRelayApi()
        val relay = DedupingRelay(paired = false, spaceIds = setOf("s1"))
        val api = object : RelayApi by relay { override fun events() = fake.events }
        val (c, scope) = controller(api)
        c.start(); runCurrent()
        c.nicknames.set("ph", "Dad's phone")
        relay.spaceIds = emptySet() // the phone left, or was removed
        fake.events.emit(RelayEvent.SpaceChanged("s1")); runCurrent()
        assertTrue(c.peers.value.isEmpty())
        assertNull(c.nicknames.get("ph"))
        scope.cancel()
    }

    @Test fun sharedSpaceKeepsNicknameAfterOtherSpaceIsDeleted() = runTest {
        val relay = DedupingRelay(paired = false, spaceIds = setOf("s1", "s2"))
        val (c, scope) = controller(relay)
        c.refreshPeers()
        c.nicknames.set("ph", "Dad's phone")
        relay.spaceIds = setOf("s1")
        c.onSpaceDeleted(SpaceRef("s2", "Space s2")); runCurrent()
        assertEquals("Dad's phone", c.nicknames.get("ph"))
        relay.spaceIds = emptySet()
        c.onSpaceDeleted(SpaceRef("s1", "Space s1")); runCurrent()
        assertNull(c.nicknames.get("ph"))
        scope.cancel()
    }

    @Test fun ownDeleteShowsNoDeletedNotice() = runTest {
        val fake = FakeRelayApi()
        val (c, scope) = controller(fake)
        val notes = notes(c)
        c.spaces.create("Friends"); runCurrent()
        val space = c.spaces.spaces.value.single()
        c.spaces.delete(space.id); runCurrent()
        c.onSpaceDeleted(SpaceRef(space.id, space.name)); runCurrent() // the relay's echo of our own delete
        assertTrue(notes.isEmpty())
        c.onSpaceDeleted(SpaceRef("other", "Other")); runCurrent() // someone else's delete is announced
        assertEquals(listOf("Other was deleted."), notes)
        scope.cancel()
    }

    @Test fun acceptAtTheMemberLimitSaysTheSpaceIsFull() = runTest {
        val fake = FakeRelayApi()
        val api = object : RelayApi by fake {
            override suspend fun acceptPairing(pairingId: String) = throw RelayException(RelayErrorKind.ALREADY_SENT, "member_limit")
        }
        val (c, scope) = controller(api)
        val notes = notes(c)
        val req = RelayEvent.PairRequested("pair-1", phone, SpaceRef("s1", "Friends"))
        c.onPairRequested(req)
        c.answerPairRequest(req, accept = true); runCurrent()
        assertEquals(listOf("This server is full (50 devices)."), notes)
        scope.cancel()
    }

    @Test fun acceptAtTheSpaceLimitSaysSo() = runTest {
        val fake = FakeRelayApi()
        val api = object : RelayApi by fake {
            override suspend fun acceptPairing(pairingId: String) = throw RelayException(RelayErrorKind.ALREADY_SENT, "space_limit")
        }
        val (c, scope) = controller(api)
        val notes = notes(c)
        val req = RelayEvent.PairRequested("pair-1", phone, SpaceRef("s1", "Friends"))
        c.onPairRequested(req)
        c.answerPairRequest(req, accept = true); runCurrent()
        assertEquals(listOf("You're in the most servers allowed (50)."), notes)
        scope.cancel()
    }

    @Test fun failedPeerRefreshKeepsEveryNickname() = runTest {
        val relay = DedupingRelay(paired = false, spaceIds = setOf("s1"))
        var down = false
        val api = object : RelayApi by relay {
            override suspend fun peers(): List<Peer> = if (down) throw RelayException(RelayErrorKind.NETWORK, "offline") else relay.peers()
        }
        val (c, scope) = controller(api)
        c.refreshPeers()
        c.nicknames.set("ph", "Dad's phone")
        down = true
        assertFalse(c.refreshPeers())
        c.refreshAfterSpaceChange()
        assertEquals("Dad's phone", c.nicknames.get("ph"))
        scope.cancel()
    }

    @Test fun emptyPeerListFromAFailedFirstRefreshDoesNotPrune() = runTest {
        val fake = FakeRelayApi()
        val api = object : RelayApi by fake {
            override suspend fun peers(): List<Peer> = throw RelayException(RelayErrorKind.NETWORK, "offline")
        }
        val (c, scope) = controller(api)
        c.nicknames.set("ph", "Dad's phone") // nothing loaded yet: _peers is still empty
        c.refreshAfterSpaceChange()
        assertEquals("Dad's phone", c.nicknames.get("ph"))
        scope.cancel()
    }

    @Test fun sendRemembersTheSpaceOfTheCardAndHandOffAimsAtIt() = runTest {
        val fake = FakeRelayApi().apply {
            peers += listOf(Peer("f", "Fred", DeviceKind.PC), Peer("f", "Fred", DeviceKind.PC, SpaceRef("s2", "Work")))
        }
        val (c, scope) = controller(fake)
        c.refreshPeers()
        c.updateSend { it.selectTarget(DestinationKey("f", "s2")).withText("https://a.com") }
        c.sendSelected().join()
        assertEquals("s2", c.config.value.lastSpaceId)
        c.updateSend { it.selectTarget(DestinationKey("f", null)) }
        c.handOff(emptyList()).join()
        assertEquals(DestinationKey("f", "s2"), c.send.value.targetKey)
        c.updateSend { it.selectTarget(DestinationKey("f", null)).withText("https://b.com") }
        c.sendSelected().join()
        assertNull(c.config.value.lastSpaceId) // a paired card clears it
        scope.cancel()
    }

    // files dropped on the Guest tab go to the guest through the outbox, show as YOU SENT, and never become the default target
    @Test fun sendToGuestListsTheFileAndMarksDownload() = runTest {
        val fake = FakeRelayApi()
        val (c, scope) = controller(fake)
        val guest = Peer("g1", "Guest 4F2A", DeviceKind.GUEST)
        fake.peers += guest
        c.guestRoom.open(); runCurrent()
        c.guestRoom.onEvent(RelayEvent.GuestJoined((c.guestRoom.state.value as GuestRoomUi.Open).roomId, guest))
        val file = File(dir, "Seating plan.pdf").apply { writeText("pdf") }

        c.sendToGuest(listOf(file)).join()
        repeat(200) { runCurrent(); if (fake.sent.isEmpty()) Thread.sleep(10) } // the upload reads the file on a real IO thread

        val row = c.guestRoom.exchanged.value.single()
        assertEquals("Seating plan.pdf", row.title); assertFalse(row.fromGuest); assertFalse(row.downloadedByGuest)
        assertNull(c.config.value.lastPhoneId)
        val fileId = fake.sent.single().fileIds.single()
        c.onGuestRoomEvent(RelayEvent.Downloaded("d1", listOf(fileId)))
        assertTrue(c.guestRoom.exchanged.value.single().downloadedByGuest)
        scope.cancel()
    }

    private suspend fun TestScope.openRoomWithGuest(c: AppController, fake: FakeRelayApi): Peer {
        val guest = Peer("g1", "Guest 4F2A", DeviceKind.GUEST)
        fake.peers += guest
        c.guestRoom.open(); runCurrent()
        return guest
    }

    private fun roomId(c: AppController) = (c.guestRoom.state.value as GuestRoomUi.Open).roomId

    @Test fun guestJoiningNotifiesOnceAndOnlyForTheOpenRoom() = runTest {
        val fake = FakeRelayApi()
        val (c, scope) = controller(fake)
        val notes = notes(c)
        val guest = openRoomWithGuest(c, fake)
        c.onGuestRoomEvent(RelayEvent.GuestJoined("some-other-room", guest))
        assertEquals(emptyList(), notes)
        c.onGuestRoomEvent(RelayEvent.GuestJoined(roomId(c), guest))
        c.onGuestRoomEvent(RelayEvent.GuestJoined(roomId(c), guest))
        assertEquals(listOf("Guest joined"), notes)
        scope.cancel()
    }

    @Test fun linksSentToTheGuestGetAYouSentRowEach() = runTest {
        val fake = FakeRelayApi()
        val (c, scope) = controller(fake)
        val guest = openRoomWithGuest(c, fake)
        c.guestRoom.onEvent(RelayEvent.GuestJoined(roomId(c), guest))
        c.send(guest, listOf(Tab("https://a.example", "A"), Tab("https://b.example")), emptyList())
        runCurrent()
        val rows = c.guestRoom.exchanged.value
        assertEquals(listOf("A", "https://b.example"), rows.map { it.title })
        assertTrue(rows.all { !it.fromGuest && it.detail == "Link" })
        scope.cancel()
    }

    @Test fun linksSentToADeviceAreNotListedInTheRoom() = runTest {
        val fake = FakeRelayApi().apply { peers += phone }
        val (c, scope) = controller(fake)
        val guest = openRoomWithGuest(c, fake)
        c.guestRoom.onEvent(RelayEvent.GuestJoined(roomId(c), guest))
        c.send(phone, listOf(Tab("https://a.example")), emptyList())
        runCurrent()
        assertEquals(emptyList(), c.guestRoom.exchanged.value)
        scope.cancel()
    }

    @Test fun failedSendToTheGuestEndsItsRowWithoutProgress() = runTest {
        val fake = FakeRelayApi().apply { failUploadsWith = app.mjolnir.client.RelayException(app.mjolnir.client.RelayErrorKind.TOO_LARGE, "too big") }
        val (c, scope) = controller(fake)
        val guest = openRoomWithGuest(c, fake)
        c.guestRoom.onEvent(RelayEvent.GuestJoined(roomId(c), guest))
        val file = File(dir, "big.bin").apply { writeText("data") }
        c.sendToGuest(listOf(file)).join()
        repeat(200) { runCurrent(); if (c.guestRoom.exchanged.value.singleOrNull()?.detail != "Couldn't send") Thread.sleep(10) }
        val row = c.guestRoom.exchanged.value.single()
        assertEquals("Couldn't send", row.detail)
        assertNull(row.progress)
        assertEquals("big.bin", row.title)
        scope.cancel()
    }

    // ---- chats ----

    private val fred = Peer("fred", "Fred's phone", DeviceKind.PHONE)
    private val chatConfig get() = """{"relayUrl":"https://a.example","deviceId":"dev-1","token":"tok-1","deviceName":"PC","saveDir":"${File(dir, "save").path.replace("\\", "\\\\")}"}"""

    /** A relay where this device and Fred are in the chat "Game night" of the space "Friends". */
    private fun chatRelay(): Pair<FakeRelayApi, String> {
        val fake = FakeRelayApi()
        fake.asMemberOf("s1", Peer("admin", "Admin", DeviceKind.PC), name = "Friends")
        fake.addMember("s1", fred)
        return fake to fake.addChat("s1", "Game night", owner = fake.me, members = listOf(fake.me, fred))
    }

    @Test fun newMessageNotifiesWhenChatNotOpen() = runTest {
        val (fake, chat) = chatRelay()
        val (c, scope) = controller(fake, config = chatConfig)
        val notes = notes(c)
        c.chats.refresh(); runCurrent()
        fake.incoming(chat, fred, "who's bringing snacks?")
        c.chats.sync(chat); runCurrent()
        assertEquals(listOf("Fred's phone in Game night: who's bringing snacks?"), notes)
        scope.cancel()
    }

    @Test fun notificationNamesTheAuthorByNickname() = runTest {
        val (fake, chat) = chatRelay()
        val (c, scope) = controller(fake, config = chatConfig)
        val notes = notes(c)
        c.nicknames.set("fred", "Freddie")
        c.chats.refresh(); runCurrent()
        fake.incoming(chat, fred, "hi")
        c.chats.sync(chat); runCurrent()
        assertEquals(listOf("Freddie in Game night: hi"), notes)
        scope.cancel()
    }

    @Test fun noNotificationForOpenChat() = runTest {
        val (fake, chat) = chatRelay()
        val (c, scope) = controller(fake, config = chatConfig)
        val notes = notes(c)
        c.chats.refresh(); runCurrent()
        c.chats.openChat.value = chat
        c.mainWindowVisible = true; c.mainWindowTab = MainTab.CHATS
        fake.incoming(chat, fred, "who's bringing snacks?")
        c.chats.sync(chat); runCurrent()
        assertEquals(emptyList(), notes)
        scope.cancel()
    }

    // the open chat only silences the tray while the window is showing the Chats tab
    @Test fun openChatInAHiddenOrOtherTabWindowStillNotifies() = runTest {
        val (fake, chat) = chatRelay()
        val (c, scope) = controller(fake, config = chatConfig)
        val notes = notes(c)
        val m = IncomingMessage(chat, "Game night", "fred", "Fred's phone", "hi")
        c.chats.openChat.value = chat
        c.mainWindowVisible = false; c.mainWindowTab = MainTab.CHATS
        c.onIncomingChatMessage(m)
        c.mainWindowVisible = true; c.mainWindowTab = MainTab.SEND
        c.onIncomingChatMessage(m)
        c.mainWindowTab = MainTab.CHATS
        c.onIncomingChatMessage(m)
        assertEquals(2, notes.size)
        scope.cancel()
    }

    @Test fun mentionNotifiesWithMentionCopyUnlessChatIsOpenHere() = runTest {
        val (fake, chat) = chatRelay()
        val (c, scope) = controller(fake, config = chatConfig)
        val notes = notes(c)
        c.nicknames.set("fred", "Freddy")
        val m = IncomingMessage(chat, "Game night", "fred", "Fred's phone", "hi @me", mentionedMe = true)
        c.onIncomingChatMessage(m)
        assertEquals(listOf("Freddy mentioned you in Game night: hi @me"), notes)
        c.chats.openChat.value = chat; c.mainWindowVisible = true; c.mainWindowTab = MainTab.CHATS
        c.onIncomingChatMessage(m)
        assertEquals(1, notes.size)
        scope.cancel()
    }

    @Test fun sameNamedDevicesGetTheirOwnNickname() = runTest {
        val (fake, chat) = chatRelay()
        val twin = Peer("fred2", "Fred's phone", DeviceKind.PHONE)
        fake.addMember("s1", twin)
        val (c, scope) = controller(fake, config = chatConfig)
        val notes = notes(c)
        c.nicknames.set("fred", "Fred A"); c.nicknames.set("fred2", "Fred B")
        c.chats.refresh(); runCurrent()
        c.onIncomingChatMessage(IncomingMessage(chat, "Game night", "fred2", "Fred's phone", "hi"))
        assertEquals(listOf("Fred B in Game night: hi"), notes)
        scope.cancel()
    }

    @Test fun reRegisterClearsChats() = runTest {
        val (fake, chat) = chatRelay()
        val (c, scope) = controller(fake, config = chatConfig)
        c.chats.refresh(); fake.incoming(chat, fred, "hi"); c.chats.sync(chat); runCurrent()
        c.selectChat(chat); c.chats.openChat.value = chat
        assertTrue(File(dir, "chats").listFiles()!!.isNotEmpty())
        fake.failAllWith = RelayException(RelayErrorKind.UNAUTHORIZED, "unauthorized")
        c.refreshPeers()
        fake.failAllWith = null
        runCurrent()
        assertEquals(emptyList(), c.chats.chats.value)
        assertEquals(emptyList(), c.chats.messages(chat).value)
        assertEquals(emptyList(), File(dir, "chats").listFiles()!!.toList())
        assertNull(c.selectedChat.value); assertNull(c.chats.openChat.value)
        scope.cancel()
    }

    @Test fun changeRelayClearsChats() = runTest {
        val (fake, chat) = chatRelay()
        val (c, scope) = controller(fake, config = chatConfig)
        c.chats.refresh(); c.selectChat(chat); runCurrent()
        c.changeRelay("https://b.example"); runCurrent()
        assertEquals(emptyList(), c.chats.chats.value); assertNull(c.selectedChat.value)
        scope.cancel()
    }

    @Test fun playerCopiesAreDeletedAtStartAndOnReset() = runTest {
        val (fake, _) = chatRelay()
        File(dir, "config.json").writeText(chatConfig)
        val copies = File(dir, "player-copies").apply { File(this, "v1").mkdirs(); File(this, "v1/clip.mp4").writeText("x") }
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val c = AppController(dir, scope, playerCopies = copies) { _, _ -> fake }
        assertFalse(copies.exists(), "left by the last run")
        File(copies, "v2").mkdirs(); File(copies, "v2/other.mp4").writeText("y")
        c.changeRelay("https://b.example"); runCurrent()
        assertFalse(copies.exists(), "the chats they came from are gone")
        scope.cancel()
    }

    @Test fun minimisedWindowCountsAsNotVisible() = runTest {
        val (fake, chat) = chatRelay()
        val (c, scope) = controller(fake, config = chatConfig)
        val notes = notes(c)
        val m = IncomingMessage(chat, "Game night", "fred", "Fred's phone", "hi")
        c.chats.openChat.value = chat; c.mainWindowTab = MainTab.CHATS
        c.mainWindowVisible = true
        c.onIncomingChatMessage(m); assertEquals(0, notes.size)
        c.setWindowMinimized(true)
        assertFalse(c.mainWindowVisible); assertFalse(c.windowShowing.value)
        c.onIncomingChatMessage(m); assertEquals(1, notes.size)
        c.setWindowMinimized(false)
        assertTrue(c.windowShowing.value)
        c.mainWindowVisible = false; c.setWindowMinimized(true); c.setWindowMinimized(false)
        assertFalse(c.windowShowing.value) // restoring does not show a window that is hidden
        scope.cancel()
    }

    // ---- chat media ----

    @Test fun chatDownloadSavesIntoTheSaveFolder() = runTest {
        val (fake, chat) = chatRelay()
        File(dir, "config.json").writeText(chatConfig)
        val marked = mutableListOf<String>()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val c = AppController(dir, scope, markDownloaded = { marked += it.name }) { _, _ -> fake }
        val save = File(dir, "save").apply { mkdirs() }
        File(save, "itinerary.pdf").writeText("already here")
        File(save, "Holiday").mkdirs()
        fake.blobs["f1"] = "pdf".toByteArray(); fake.blobs["a"] = "aa".toByteArray(); fake.blobs["b"] = "bb".toByteArray()
        val pdf = Attachment("f1", AttachmentKind.FILE, "itinerary.pdf", 3, "application/pdf")
        val a = Attachment("a", AttachmentKind.FILE, "a.txt", 2, "text/plain", relativePath = "Holiday/a.txt")
        val b = Attachment("b", AttachmentKind.FILE, "b.txt", 2, "text/plain", relativePath = "Holiday/docs/b.txt")
        val m = fake.incoming(chat, fred, null, attachments = listOf(pdf, a, b))

        c.saveChatFiles(m, m.attachments)

        assertEquals("pdf", File(save, "itinerary (1).pdf").readText()) // a free name next to the existing file
        assertEquals("already here", File(save, "itinerary.pdf").readText())
        assertEquals("aa", File(save, "Holiday (1)/a.txt").readText()) // the folder under one free name
        assertEquals("bb", File(save, "Holiday (1)/docs/b.txt").readText())
        assertEquals(listOf("itinerary (1).pdf", "a.txt", "b.txt"), marked) // the Mark of the Web on each
        assertEquals("Saved to ${save.path}", c.chatInfo.value)
        assertNull(c.chatNotice.value)
        scope.cancel()
    }

    @Test fun chatDownloadOfADeletedMessageSaysSo() = runTest {
        val (fake, chat) = chatRelay()
        val (c, scope) = controller(fake, config = chatConfig)
        val gone = Attachment("gone", AttachmentKind.IMAGE, "IMG_2041.jpg", 10, "image/jpeg")
        val m = fake.incoming(chat, fred, null, attachments = listOf(gone)) // no blob: the relay answers 404

        c.saveChatFiles(m, m.attachments)

        assertEquals("Message deleted", c.chatNotice.value)
        assertNull(c.chatInfo.value)
        assertEquals(emptyList(), File(dir, "save").listFiles().orEmpty().map { it.name })
        scope.cancel()
    }

    @Test fun aSuccessfulDownloadClearsAnEarlierFailure() = runTest {
        val (fake, chat) = chatRelay()
        val (c, scope) = controller(fake, config = chatConfig)
        val gone = fake.incoming(chat, fred, null, attachments = listOf(Attachment("gone", AttachmentKind.FILE, "old.pdf", 3, "application/pdf")))
        c.saveChatFiles(gone, gone.attachments)
        assertEquals("Message deleted", c.chatNotice.value)
        fake.blobs["f1"] = "pdf".toByteArray()
        val m = fake.incoming(chat, fred, null, attachments = listOf(Attachment("f1", AttachmentKind.FILE, "new.pdf", 3, "application/pdf")))

        c.saveChatFiles(m, m.attachments)

        assertNull(c.chatNotice.value) // the stale failure no longer hides "Saved to"
        assertEquals("Saved to ${File(dir, "save").path}", c.chatInfo.value)
        scope.cancel()
    }

    @Test fun pastedFilesGoToTheOpenChatOnlyWithNoDialogOpen() = runTest {
        val (fake, chat) = chatRelay()
        val (c, scope) = controller(fake, config = chatConfig)
        c.chats.refresh(); runCurrent()
        assertNull(c.chatPasteTarget()) // no chat open
        c.selectChat(chat)
        assertEquals(chat, c.chatPasteTarget())
        c.chatOverlayOpen = true // New chat, Invite, Settings, Info or the image viewer is up
        assertNull(c.chatPasteTarget())
        c.chatOverlayOpen = false
        assertEquals(chat, c.chatPasteTarget())
        scope.cancel()
    }

    @Test fun aFileTooBigForTheRelayIsNamedInTheChatNotice() = runTest {
        val (fake, chat) = chatRelay()
        val api = object : RelayApi by fake {
            override suspend fun createUpload(relativePath: String, mimeType: String, sizeBytes: Long): UploadStatus {
                if (relativePath == "clip.mov") throw RelayException(RelayErrorKind.TOO_LARGE, "too_large")
                return fake.createUpload(relativePath, mimeType, sizeBytes)
            }
        }
        val (c, scope) = controller(api, config = chatConfig)
        c.chats.refresh(); runCurrent()
        val clip = File(dir, "clip.mov").apply { writeText("movie") }
        val notes = File(dir, "notes.txt").apply { writeText("notes") }
        c.sendChatFiles(chat, listOf(clip, notes))
        repeat(300) { runCurrent(); if (c.chatNotice.value == null || c.chats.pendingSends.value.isNotEmpty()) Thread.sleep(10) }
        assertEquals("clip.mov is too big for the relay", c.chatNotice.value)
        assertEquals(listOf(listOf("notes.txt")), fake.chatState.sync(chat, 0).messages.filter { it.author.deviceId == "dev-1" }.map { m -> m.attachments.map { it.name } })
        scope.cancel()
    }

    // ---- voice settings ----

    private class FakeVoiceAudio(
        val settings: () -> app.mjolnir.client.voice.clarity.VoiceClaritySettings, val onFallback: (String) -> Unit,
    ) : app.mjolnir.client.voice.VoiceAudioFactory {
        val inputs = java.util.concurrent.atomic.AtomicInteger()
        val mics = java.util.Collections.synchronizedList(mutableListOf<String?>())
        /** Every microphone opened, in order. */
        val opened = java.util.Collections.synchronizedList(mutableListOf<FakeMic>())
        @Volatile var failNext = false
        /** Devices unplugged: opening one falls back to the default and tells [onFallback], as [DesktopAudioFactory] does. */
        val unplugged: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        /** A microphone; while [lost] (unplugged mid-call) its reads fail. */
        class FakeMic(private val open: () -> Unit = {}) : app.mjolnir.client.voice.AudioInput {
            @Volatile var stopped = false
            @Volatile var started = false
            @Volatile var lost = false
            override fun start() { open(); started = true }
            override fun read(into: ShortArray): Int { if (stopped || lost) return -1; Thread.sleep(20); into.fill(0); return into.size }
            override fun stop() { stopped = true }
        }
        override fun input(): app.mjolnir.client.voice.AudioInput {
            if (failNext) error("no such microphone")
            inputs.incrementAndGet(); mics += settings().microphone
            return FakeMic { settings().microphone?.let { if (it in unplugged) onFallback(it) } }.also { opened += it }
        }
        override fun output(): app.mjolnir.client.voice.AudioOutput = object : app.mjolnir.client.voice.AudioOutput {
            override fun start() {}
            override fun write(pcm: ShortArray) {}
            override fun stop() {}
        }
    }

    private fun TestScope.voiceController(): Triple<AppController, CoroutineScope, () -> FakeVoiceAudio> {
        var audio: FakeVoiceAudio? = null
        val (c, scope) = controller(FakeRelayApi(), voiceAudio = { s, f -> FakeVoiceAudio(s, f).also { audio = it } })
        return Triple(c, scope) { audio!! }
    }

    /** What the controller's live session reads: the settings last given to `setClarity`. */
    private fun appliedClarity(c: AppController): app.mjolnir.client.voice.clarity.VoiceClaritySettings =
        app.mjolnir.client.voice.VoiceController::class.java.getDeclaredField("claritySettings").apply { isAccessible = true }
            .get(c.voice) as app.mjolnir.client.voice.clarity.VoiceClaritySettings

    @Test fun voiceSettingsReachTheCallAtOnceAndAreSavedOnceTheyStopChanging() = runTest {
        val (c, scope, _) = voiceController()
        val next = app.mjolnir.client.voice.clarity.VoiceClaritySettings(noiseAuto = false, noiseStrength = 35, echoAuto = false, echoAmountDb = 20)
        assertEquals(app.mjolnir.client.voice.clarity.VoiceClaritySettings(), appliedClarity(c))
        c.setVoiceSettings(next)
        assertEquals(next, c.config.value.voice)
        assertEquals(next, appliedClarity(c)) // live, per change
        // out of range is clamped on the way in
        c.setVoiceSettings(next.copy(noiseStrength = 500))
        assertEquals(100, appliedClarity(c).noiseStrength)
        assertEquals(100, c.config.value.voice.noiseStrength)
        scope.cancel()
    }

    @Test fun rapidVoiceChangesAreWrittenOnceAfterTheLastOne() = runTest {
        val (c, scope, _) = voiceController()
        val base = app.mjolnir.client.voice.clarity.VoiceClaritySettings()
        c.setVoiceSettings(base.copy(noiseAuto = false, noiseStrength = 10)); runCurrent()
        advanceTimeBy(200)
        c.setVoiceSettings(base.copy(noiseAuto = false, noiseStrength = 20)); runCurrent()
        advanceTimeBy(200) // 400 ms after the first change, 200 after the second: nothing written yet
        assertEquals(base, DesktopConfigStoreReader.read(dir).voice)
        advanceTimeBy(150); runCurrent()
        assertEquals(base.copy(noiseAuto = false, noiseStrength = 20), DesktopConfigStoreReader.read(dir).voice)
        scope.cancel()
    }

    @Test fun otherConfigChangesDoNotRevertUnsavedVoiceSettings() = runTest {
        val (c, scope, _) = voiceController()
        val next = app.mjolnir.client.voice.clarity.VoiceClaritySettings(noiseAuto = false, noiseStrength = 35)
        c.setVoiceSettings(next)
        c.saveSettings(c.config.value.toDraft().copy(keepInTray = false)); runCurrent()
        assertEquals(next, c.config.value.voice)
        scope.cancel()
    }

    @Test fun shuttingDownSavesPendingVoiceSettings() = runTest {
        val (c, scope, _) = voiceController()
        val next = app.mjolnir.client.voice.clarity.VoiceClaritySettings(noiseAuto = false, noiseStrength = 35)
        c.setVoiceSettings(next)
        c.shutdown()
        assertEquals(next, DesktopConfigStoreReader.read(dir).voice)
        scope.cancel()
    }

    @Test fun startMicCheckIsRefusedInACall() = runTest {
        val fake = FakeRelayApi().apply { asMemberOf("s1", Peer("admin", "Admin", DeviceKind.PC), name = "Friends") }
        val room = fake.addVoiceRoom("s1", "Lounge")
        val (c, scope) = controller(fake, voiceAudio = { s, f -> FakeVoiceAudio(s, f).also { lastAudio = it } })
        try {
            c.joinVoice(room)
            val a = audioOf(c)
            assertEquals(1, a.inputs.get())
            c.startMicCheck()
            assertEquals(1, a.inputs.get()) // no second microphone opened
        } finally { c.voice.leave(); scope.cancel() }
    }

    @Test fun startMicCheckOpensTheMicrophoneOutsideACall() = runTest {
        val (c, scope) = controller(FakeRelayApi(), voiceAudio = { s, f -> FakeVoiceAudio(s, f).also { lastAudio = it } })
        c.startMicCheck()
        assertEquals(1, audioOf(c).inputs.get())
        c.micCheck.stop(); scope.cancel()
    }

    @Test fun joiningStopsARunningMicCheck() = runTest {
        val fake = FakeRelayApi().apply { asMemberOf("s1", Peer("admin", "Admin", DeviceKind.PC), name = "Friends") }
        val room = fake.addVoiceRoom("s1", "Lounge")
        val (c, scope) = controller(fake, voiceAudio = { s, f -> FakeVoiceAudio(s, f).also { lastAudio = it } })
        try {
            c.startMicCheck()
            val check = audioOf(c).opened.single()
            assertFalse(check.stopped)
            c.joinVoice(room)
            assertTrue(check.stopped)
        } finally { c.voice.leave(); scope.cancel() }
    }

    @Test fun shutdownStopsARunningMicCheck() = runTest {
        val (c, scope) = controller(FakeRelayApi(), voiceAudio = { s, f -> FakeVoiceAudio(s, f).also { lastAudio = it } })
        c.startMicCheck()
        val check = audioOf(c).opened.single()
        assertFalse(check.stopped)
        c.shutdown()
        assertTrue(check.stopped)
        scope.cancel()
    }

    @Test fun changingTheMicrophoneInACallReopensTheDevices() = runTest {
        val fake = FakeRelayApi().apply { asMemberOf("s1", Peer("admin", "Admin", DeviceKind.PC), name = "Friends") }
        val room = fake.addVoiceRoom("s1", "Lounge")
        val (c2, scope2) = controller(fake, voiceAudio = { s, f -> FakeVoiceAudio(s, f).also { lastAudio = it } })
        try {
            c2.joinVoice(room)
            val a = audioOf(c2)
            assertEquals(1, a.inputs.get())
            c2.setVoiceSettings(c2.config.value.voice.copy(microphone = "USB Mic"))
            assertEquals(2, a.inputs.get())
            assertEquals(listOf<String?>(null, "USB Mic"), a.mics.toList())
            // a change that is not a device does not reopen them
            c2.setVoiceSettings(c2.config.value.voice.copy(noiseStrength = 10, noiseAuto = false))
            assertEquals(2, a.inputs.get())
            // the speaker too
            c2.setVoiceSettings(c2.config.value.voice.copy(speaker = "Speakers"))
            assertEquals(3, a.inputs.get())
        } finally {
            c2.voice.leave(); scope2.cancel()
        }
    }

    @Test fun aDeviceChangeOutsideACallJustSaves() = runTest {
        val (c, scope, audio) = voiceController()
        c.setVoiceSettings(c.config.value.voice.copy(microphone = "USB Mic"))
        assertEquals(0, audio().inputs.get())
        assertEquals("USB Mic", c.config.value.voice.microphone)
        scope.cancel()
    }

    @Test fun theEchoLeakIsSavedPerSpeakerName() = runTest {
        val (c, scope, _) = voiceController()
        c.echoMemory.remember("Speakers (Realtek)", -22.5f)
        c.echoMemory.remember("default", -30f)
        assertEquals(-22.5f, c.echoMemory.leakDb("Speakers (Realtek)"))
        assertNull(c.echoMemory.leakDb("Headset"))
        assertEquals(mapOf("Speakers (Realtek)" to -22.5f, "default" to -30f), DesktopConfigStoreReader.read(dir).echoLeaks)
        scope.cancel()
    }

    @Test fun theMissingDeviceNoticeAppearsOncePerDevice() = runTest {
        val (c, scope, audio) = voiceController()
        audio().onFallback("USB Mic")
        assertEquals("USB Mic isn't available — using the Windows default.", c.voiceNotice.value)
        c.dismissVoiceNotice()
        audio().onFallback("USB Mic")
        assertNull(c.voiceNotice.value)
        audio().onFallback("Headset")
        assertEquals("Headset isn't available — using the Windows default.", c.voiceNotice.value)
        scope.cancel()
    }

    @Test fun aSwitchThatCannotBeDoneKeepsTheCallAndNamesTheDevice() = runTest {
        val fake = FakeRelayApi().apply { asMemberOf("s1", Peer("admin", "Admin", DeviceKind.PC), name = "Friends") }
        val room = fake.addVoiceRoom("s1", "Lounge")
        val (c, scope) = controller(fake, voiceAudio = { s, f -> FakeVoiceAudio(s, f).also { lastAudio = it } })
        try {
            c.joinVoice(room)
            audioOf(c).failNext = true
            c.setVoiceSettings(c.config.value.voice.copy(microphone = "USB Mic"))
            assertEquals("Couldn't switch to USB Mic — still using your previous one.", c.voiceNotice.value)
            assertNotNull(c.voice.active.value) // still in the call
            // the default chosen, or both devices changed at once: no single device to name
            c.dismissVoiceNotice()
            c.setVoiceSettings(c.config.value.voice.copy(microphone = null))
            assertEquals("Couldn't switch devices — still using your previous ones.", c.voiceNotice.value)
            c.dismissVoiceNotice()
            c.setVoiceSettings(c.config.value.voice.copy(microphone = "Headset", speaker = "Speakers"))
            assertEquals("Couldn't switch devices — still using your previous ones.", c.voiceNotice.value)
            c.dismissVoiceNotice()
            c.setVoiceSettings(c.config.value.voice.copy(speaker = "Other"))
            assertEquals("Couldn't switch to Other — still using your previous one.", c.voiceNotice.value)
        } finally {
            c.voice.leave(); scope.cancel()
        }
    }

    /** Pumps the test scheduler while real audio threads work, until [cond] holds (or about 10 s pass). */
    private fun TestScope.pumpUntil(cond: () -> Boolean) {
        repeat(500) { runCurrent(); if (cond()) return; Thread.sleep(20) }
    }

    /** The chosen microphone unplugged mid-call: the call goes on, on the Windows default, and the notice says so. */
    @Test fun aMicrophoneUnpluggedMidCallFallsBackWithTheNotice() = runTest {
        val fake = FakeRelayApi().apply { asMemberOf("s1", Peer("admin", "Admin", DeviceKind.PC), name = "Friends") }
        val room = fake.addVoiceRoom("s1", "Lounge")
        val (c, scope) = controller(fake, voiceAudio = { s, f -> FakeVoiceAudio(s, f).also { lastAudio = it } })
        try {
            c.setVoiceSettings(c.config.value.voice.copy(microphone = "USB Mic"))
            c.joinVoice(room)
            val a = audioOf(c)
            pumpUntil { a.opened.singleOrNull()?.started == true }
            assertNull(c.voiceNotice.value)
            a.unplugged += "USB Mic"
            a.opened.single().lost = true
            pumpUntil { a.opened.size == 2 && a.opened[1].started }
            assertEquals(2, a.inputs.get(), "the devices were opened again")
            assertEquals("USB Mic isn't available — using the Windows default.", c.voiceNotice.value)
            assertNotNull(c.voice.active.value, "still in the call")
        } finally { c.voice.leave(); scope.cancel() }
    }

    /** A re-registration while a voice change waits to be saved keeps the change, and the debounced save still writes it. */
    @Test fun reRegisteringDuringTheVoiceSaveDelayKeepsThePendingSettings() = runTest {
        val fake = FakeRelayApi()
        val (c, scope) = controller(fake, voiceAudio = { s, f -> FakeVoiceAudio(s, f).also { lastAudio = it } })
        val next = app.mjolnir.client.voice.clarity.VoiceClaritySettings(noiseAuto = false, noiseStrength = 35)
        c.setVoiceSettings(next)
        fake.failAllWith = RelayException(RelayErrorKind.UNAUTHORIZED, "unauthorized")
        c.refreshPeers()
        fake.failAllWith = null
        runCurrent() // re-registers from the disk, within the 300 ms
        assertEquals("tok-1", c.config.value.token, "re-registered")
        assertEquals(next, c.config.value.voice, "the pending voice settings stay")
        advanceTimeBy(350); runCurrent()
        assertEquals(next, DesktopConfigStoreReader.read(dir).voice, "and are saved")
        scope.cancel()
    }

    /** An echo leak saved while a voice change waits to be saved keeps the change, and the debounced save still writes it. */
    @Test fun anEchoLeakSavedDuringTheVoiceSaveDelayKeepsThePendingSettings() = runTest {
        val (c, scope, _) = voiceController()
        val base = app.mjolnir.client.voice.clarity.VoiceClaritySettings(noiseAuto = false)
        // From another thread, as the voice engine saves leaks, while the slider moves.
        val writer = Thread { repeat(200) { c.echoMemory.remember("Speakers", -20f - it % 7) } }
        writer.start()
        for (i in 1..200) c.setVoiceSettings(base.copy(noiseStrength = i % 100 + 1))
        writer.join()
        val last = base.copy(noiseStrength = 200 % 100 + 1)
        assertEquals(last, c.config.value.voice, "the latest voice settings stay")
        advanceTimeBy(350); runCurrent()
        assertEquals(last, DesktopConfigStoreReader.read(dir).voice, "and are saved")
        scope.cancel()
    }

    private fun audioOf(c: AppController): FakeVoiceAudio = lastAudio ?: error("no audio")
    private var lastAudio: FakeVoiceAudio? = null

    // Item 3: Pin to top / Unpin go to the relay (personal, they follow the account) and show as this person's pins.
    @Test fun pinAndUnpinGoToTheRelay() = runTest {
        val fake = FakeRelayApi()
        val (c, scope) = controller(fake)
        c.pin("s1", "c1"); runCurrent()
        c.pin("s1", "v2"); runCurrent()
        assertEquals(listOf("c1", "v2"), fake.pins("s1"))
        assertEquals(listOf("c1", "v2"), c.pins.pinsOf("s1"))
        c.unpin("s1", "c1"); runCurrent()
        assertEquals(listOf("v2"), fake.pins("s1"))
        // Another device's change arrives as an event; refreshing reads the relay's list.
        c.pins.onEvent(RelayEvent.PinsChanged("s1", listOf("v2", "c3")))
        assertEquals(listOf("v2", "c3"), c.pins.pinsOf("s1"))
        scope.cancel()
    }

    // Item 2: Keep recent clips is saved, and applied to the media cache at start-up and on change.
    @Test fun keepRecentClipsIsSavedAndApplied() = runTest {
        val gb = 1L shl 30
        val (c, scope) = controller(
            FakeRelayApi(),
            config = """{"relayUrl":"https://a.example","deviceId":"d","token":"t","deviceName":"PC","clipCacheBytes":${2 * gb}}""",
        )
        assertEquals(2 * gb, c.clipCacheBytes.value)
        assertEquals(2 * gb, c.chatMediaCapBytes())
        c.setClipCacheBytes(512L shl 20); runCurrent()
        assertEquals(512L shl 20, c.chatMediaCapBytes())
        assertEquals(512L shl 20, c.config.value.clipCacheBytes)
        assertTrue(File(dir, "config.json").readText().contains("\"clipCacheBytes\":${512L shl 20}"))
        scope.cancel()
    }

    // Item 2: without a choice the cache keeps 1 GB.
    @Test fun keepRecentClipsDefaultsTo1Gb() = runTest {
        val (c, scope) = controller(FakeRelayApi())
        assertEquals(ChatMediaCache.DEFAULT_CAP_BYTES, c.chatMediaCapBytes())
        assertEquals(1L shl 30, c.clipCacheBytes.value)
        scope.cancel()
    }

    // Item 2: the player streams a clip from the local range server (backed by the cache), not a whole-file download.
    @Test fun videosPlayFromTheLocalStreamingUrl() = runTest {
        val (c, scope) = controller(FakeRelayApi())
        val att = Attachment("f1", AttachmentKind.VIDEO, "clip.mp4", 200L shl 20, "video/mp4")
        val url = c.chatMediaSource.streamUrl(att)
        assertNotNull(url)
        assertTrue(url.startsWith("http://127.0.0.1:") && url.endsWith("/f1"), url)
        c.shutdown()
        scope.cancel()
    }
}

private object DesktopConfigStoreReader {
    fun read(dir: File) = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }.decodeFromString(DesktopConfig.serializer(), File(dir, "config.json").readText())
}
