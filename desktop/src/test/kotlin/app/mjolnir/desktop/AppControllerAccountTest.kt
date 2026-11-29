@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package app.mjolnir.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import app.mjolnir.client.*
import app.mjolnir.client.voice.clarity.VoiceClaritySettings
import app.mjolnir.desktop.ui.DevicesTabContent
import app.mjolnir.desktop.ui.MjolnirTheme
import app.mjolnir.desktop.ui.MyDevicesList
import app.mjolnir.desktop.ui.SpaceDialog
import app.mjolnir.desktop.ui.SpacesActions
import app.mjolnir.desktop.ui.SpacesSection
import app.mjolnir.protocol.*
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.test.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir

class AppControllerAccountTest {
    @TempDir lateinit var dir: File

    private fun config(token: String? = null, extra: String = "") =
        """{"relayUrl":"https://a.example",${if (token != null) "\"deviceId\":\"old-id\",\"token\":\"$token\"," else ""}"deviceName":"PC","saveDir":"${File(dir, "save").path.replace("\\", "\\\\")}"$extra}"""

    private fun TestScope.controller(api: RelayApi, config: String = config()): Pair<AppController, CoroutineScope> {
        File(dir, "config.json").writeText(config)
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        return AppController(dir, scope, newUpdater = { offlineUpdater(dir, it) }) { _, _ -> api } to scope
    }

    private fun disk() = JsonFileStore(File(dir, "config.json"), DesktopConfig.serializer()) { error("no config") }.read()

    /**
     * Review Focus 4 (ruling C16), deterministic: an echo-memory write is held after its disk write (still with the old
     * token) while a sign-in runs. With the one lock the sign-in waits, and its token is the one adopted last; without it,
     * the held write would be adopted after the sign-in and put the old token back in memory.
     */
    @Test fun signInTokenSurvivesConcurrentSettingsSave() {
        val fake = FakeRelayApi().apply { relayMode = RelayMode.ACCOUNTS; sessionToken = "new-token" }
        File(dir, "config.json").writeText(config(token = "old-token"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val c = AppController(dir, scope, newUpdater = { offlineUpdater(dir, it) }) { _, _ -> fake }
            runBlocking { c.account.applyMode(RelayMode.ACCOUNTS) }
            val held = CountDownLatch(1)
            val release = CountDownLatch(1)
            c.afterStoreWrite = { disk ->
                if (Thread.currentThread().name == "echo-writer" && disk.token == "old-token") { held.countDown(); release.await() }
            }
            val writer = thread(name = "echo-writer") { c.echoMemory.remember("speaker", -30f) }
            held.await()
            val signedIn = CountDownLatch(1)
            var result: Result<Unit>? = null
            val signer = thread { result = runBlocking { c.account.signIn("sam", "482913", "PC", DeviceKind.PC) }; signedIn.countDown() }
            signedIn.await(300, java.util.concurrent.TimeUnit.MILLISECONDS) // with the lock it can't finish while the write is held
            release.countDown()
            writer.join(); signer.join()
            assertTrue(result!!.isSuccess, result.toString())
            assertEquals("new-token", c.config.value.token, "the held write must not be adopted after the sign-in")
            assertEquals(-30f, c.config.value.echoLeaks["speaker"])
            assertEquals("new-token", disk().token)
        } finally {
            scope.cancel()
        }
    }

    // A smoke check beside it: free-running voice saves, flushes, echo writes and re-reads around a sign-in
    @Test fun settingsSavesRacingSignInSmoke() {
        val fake = FakeRelayApi().apply { relayMode = RelayMode.ACCOUNTS; sessionToken = "new-token" }
        File(dir, "config.json").writeText(config(token = "old-token"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val c = AppController(dir, scope, newUpdater = { offlineUpdater(dir, it) }) { _, _ -> fake }
            runBlocking { c.account.applyMode(RelayMode.ACCOUNTS) } // a device from before accounts: Welcome, token kept
            assertIs<AccountState.SignedOut>(c.account.state.value)
            val go = CountDownLatch(1)
            val midway = CountDownLatch(4) // every saver is busy when the sign-in lands
            val running = java.util.concurrent.atomic.AtomicInteger(4)
            val savers = (0 until 4).map { t ->
                thread {
                    go.await()
                    repeat(100) { i ->
                        if (i == 25) midway.countDown()
                        when ((i + t) % 4) {
                            0 -> c.setVoiceSettings(VoiceClaritySettings(noiseAuto = false, noiseStrength = i % 90))
                            1 -> c.flushVoiceSettings()
                            2 -> c.echoMemory.remember("spk-$t-$i", -i.toFloat()) // a store write, then adoptFromDisk
                            else -> c.reloadConfigFromDisk() // adoptFromDisk of a fresh read
                        }
                    }
                    running.decrementAndGet()
                }
            }
            go.countDown()
            midway.await()
            val result = runBlocking { c.account.signIn("sam", "482913", "PC", DeviceKind.PC) }
            // Once the sign-in returned, the token in memory is the new one and stays so while the saves go on.
            val seen = mutableSetOf<String?>()
            while (running.get() > 0) seen += c.config.value.token
            savers.forEach { it.join() }
            assertEquals(setOf<String?>("new-token"), seen + c.config.value.token)
            assertTrue(result.isSuccess, result.toString())
            assertEquals("new-token", disk().token)
            assertEquals("dev-9", disk().deviceId)
            assertEquals("new-token", c.config.value.token)
            assertEquals("acct-1", disk().session.account?.id)
            assertEquals(RelayMode.ACCOUNTS, c.config.value.session.mode)
            c.flushVoiceSettings()
            assertEquals("new-token", disk().token)
        } finally {
            scope.cancel()
        }
    }

    // an old relay: the app registers and pairs as it always has, and "me" is this device
    @Test fun deviceModeKeepsRegistration() = runTest {
        val fake = FakeRelayApi()
        val (c, scope) = controller(fake)
        c.start(); runCurrent()
        assertEquals(listOf("PC" to DeviceKind.PC), fake.registerCalls)
        assertEquals(AccountState.DeviceMode, c.account.state.value)
        assertEquals("tok-1", disk().token)
        assertEquals("dev-1", c.currentSelfId())
        assertEquals("dev-1", c.selfId.value)
        scope.cancel()
    }

    // an accounts relay: no registration, Welcome; signing in starts the app as the person
    @Test fun accountsRelayShowsWelcomeThenSignsIn() = runTest {
        val fake = FakeRelayApi().apply { relayMode = RelayMode.ACCOUNTS; myDeviceId = "dev-9"; me = Peer("acct-1", "Sam", DeviceKind.PC) }
        val (c, scope) = controller(fake)
        c.start(); runCurrent()
        assertTrue(fake.registerCalls.isEmpty())
        assertIs<AccountState.SignedOut>(c.account.state.value)
        var error: String? = "unset"
        c.signIn("Sam", "482913") { error = it }.join(); runCurrent()
        assertNull(error)
        assertIs<AccountState.SignedIn>(c.account.state.value)
        assertEquals("tok-acct", disk().token)
        assertEquals("acct-1", c.currentSelfId()) // the account, never the device
        assertEquals("acct-1", c.selfId.value)
        assertTrue(fake.registerCalls.isEmpty())
        // a wrong PIN is said in the shared copy
        fake.failSignInWith = RelayException(RelayErrorKind.UNAUTHORIZED, "wrong_username_or_pin")
        c.signIn("sam", "000001") { error = it }.join()
        assertEquals("Wrong username or PIN", error)
        scope.cancel()
    }

    // ruling R-A1d: a new relay address forgets the token, the previous token, the mode and the account
    @Test fun relayChangeForgetsTheSession() = runTest {
        val fake = FakeRelayApi().apply { relayMode = RelayMode.ACCOUNTS; account = Account("acct-1", "sam", "Sam") }
        val saved = ""","session":{"mode":"ACCOUNTS","account":{"id":"acct-1","username":"sam","displayName":"Sam"},"previousToken":"revoked"}"""
        val (c, scope) = controller(fake, config(token = "tok", extra = saved))
        assertIs<AccountState.SignedIn>(c.account.state.value)
        c.changeRelay("https://b.example").join()
        assertNull(disk().token)
        assertNull(disk().deviceId)
        assertNull(disk().session.account)
        assertNull(disk().session.previousToken)
        scope.cancel()
    }

    /**
     * A [RelayApi] over [fake] whose events stream answers [script] per call (counted in [eventsCalls]); refusals first go to
     * [onAuthError], as RelayClient's one error mapping does, and uploads are counted.
     */
    private class ScriptedApi(val fake: FakeRelayApi, val script: (call: Int) -> kotlinx.coroutines.flow.Flow<RelayEvent>) : RelayApi by fake {
        val eventsCalls = java.util.concurrent.atomic.AtomicInteger()
        val uploadAttempts = java.util.concurrent.atomic.AtomicInteger()
        override fun events() = script(eventsCalls.incrementAndGet())
        override suspend fun uploadChunk(uploadId: String, start: Long, total: Long, bytes: ByteArray, length: Int): UploadStatus {
            uploadAttempts.incrementAndGet(); return fake.uploadChunk(uploadId, start, total, bytes, length)
        }
    }

    private fun TestScope.waitFor(what: String, check: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000 // file reads run on Dispatchers.IO
        while (!check() && System.currentTimeMillis() < deadline) { runCurrent(); Thread.sleep(10) }
        assertTrue(check(), what)
    }

    // Review Focus 1: the relay updates under a device-mode PC; its events socket gets 403 sign_in_required
    @Test fun signInRequiredMidSessionShowsWelcomeKeepsQueueAndRestartsEvents() = runTest {
        val fake = FakeRelayApi().apply { peers += Peer("ph", "Pixel 8", DeviceKind.PHONE) }
        val relayUpdated = kotlinx.coroutines.CompletableDeferred<Unit>()
        lateinit var c: AppController
        val api = ScriptedApi(fake) { call ->
            if (call == 1) kotlinx.coroutines.flow.flow {
                emit(RelayEvent.Connected)
                relayUpdated.await()
                fake.relayMode = RelayMode.ACCOUNTS
                c.account.onAuthError(AUTH_SIGN_IN_REQUIRED)
                throw RelayException(RelayErrorKind.NOT_PAIRED, AUTH_SIGN_IN_REQUIRED)
            } else fake.events
        }
        val (ctl, scope) = controller(api, config(token = "old-token"))
        c = ctl
        c.start(); runCurrent()
        assertEquals(AccountState.DeviceMode, c.account.state.value)
        assertEquals(1, api.eventsCalls.get())

        relayUpdated.complete(Unit); runCurrent()
        // A send queued now is refused the same way: it waits in the queue for the sign-in.
        fake.failUploadsWith = RelayException(RelayErrorKind.NOT_PAIRED, AUTH_SIGN_IN_REQUIRED)
        val file = File(dir, "a.txt").apply { writeText("hello") }
        c.send(Peer("ph", "Pixel 8", DeviceKind.PHONE), emptyList(), listOf(LocalUpload(file.absolutePath, "a.txt", "text/plain", 5)))
        waitFor("the upload was tried") { api.uploadAttempts.get() > 0 }
        advanceTimeBy(5 * 60_000L); runCurrent()

        assertIs<AccountState.SignedOut>(c.account.state.value, "Welcome")
        assertEquals(1, api.eventsCalls.get(), "no can't-reach-relay retry loop while on Welcome")
        assertTrue(fake.registerCalls.isEmpty(), "never a new device")
        assertEquals("old-token", disk().token, "kept, so signing in moves this device's data over")
        assertTrue(File(dir, "outbox.json").readText().contains("a.txt"), "the queued send is kept")

        // Signing in (the device keeps its token) starts the events stream again.
        fake.sessionToken = null
        fake.failUploadsWith = null
        c.signIn("sam", "482913").join(); runCurrent()
        assertIs<AccountState.SignedIn>(c.account.state.value)
        assertEquals("old-token", disk().token)
        assertEquals(2, api.eventsCalls.get(), "events() restarted after the sign-in")
        assertEquals(listOf<String?>(null), fake.sessionBearers, "a live token is the bearer itself, no previous one")
        scope.cancel()
    }

    // Review Focus 3: signed out elsewhere (a 401 on the revoked token): Welcome; the next sign-in sends that token (R-A1a)
    @Test fun revokedTokenShowsWelcomeAndTheNextSignInSendsIt() = runTest {
        val fake = FakeRelayApi().apply { relayMode = RelayMode.ACCOUNTS; account = Account("acct-1", "sam", "Sam") }
        val revoke = kotlinx.coroutines.CompletableDeferred<Unit>()
        lateinit var c: AppController
        val api = ScriptedApi(fake) { call ->
            if (call == 1) kotlinx.coroutines.flow.flow {
                emit(RelayEvent.Connected)
                revoke.await()
                fake.account = null
                c.account.onAuthError(AUTH_UNAUTHORIZED)
                throw RelayException(RelayErrorKind.UNAUTHORIZED, AUTH_UNAUTHORIZED)
            } else fake.events
        }
        val saved = ""","session":{"mode":"ACCOUNTS","account":{"id":"acct-1","username":"sam","displayName":"Sam"}}"""
        val (ctl, scope) = controller(api, config(token = "tok-1", extra = saved))
        c = ctl
        c.start(); runCurrent()
        assertIs<AccountState.SignedIn>(c.account.state.value)
        assertEquals(1, api.eventsCalls.get())

        revoke.complete(Unit); runCurrent()
        advanceTimeBy(5 * 60_000L); runCurrent()
        assertIs<AccountState.SignedOut>(c.account.state.value, "Welcome")
        assertNull(disk().token)
        assertEquals("tok-1", disk().session.previousToken)
        assertTrue(fake.registerCalls.isEmpty(), "an accounts relay never re-registers")
        assertEquals(1, api.eventsCalls.get(), "no retry loop on a revoked token")

        fake.sessionDeviceId = "old-id"; fake.sessionToken = "tok-2"
        c.signIn("sam", "482913").join(); runCurrent()
        assertEquals(listOf<String?>("tok-1"), fake.sessionBearers, "this device comes back as itself")
        assertIs<AccountState.SignedIn>(c.account.state.value)
        assertEquals("tok-2", disk().token)
        assertNull(disk().session.previousToken)
        assertEquals(2, api.eventsCalls.get(), "events() restarted after the sign-in")
        scope.cancel()
    }

    // Reset PIN… is on the other members' cards, for the space's admin only, and only on an accounts relay
    @Test fun resetPinCardActionOnlyForAdmin() = runComposeUiTest {
        val me = Peer("acct-me", "Me", DeviceKind.PC, username = "me")
        val fred = Peer("acct-fred", "Fred", DeviceKind.PHONE, username = "fred")
        val notice = SpaceNotice(adminName = "Alex", personName = "Fred", atEpochMs = 1L)
        var adminId by mutableStateOf("acct-me")
        var accounts by mutableStateOf(true)
        val dialogs = mutableListOf<SpaceDialog>()
        setContent {
            MjolnirTheme {
                SpacesSection(
                    listOf(Space("s1", "Friends", adminId, listOf(me, fred), notices = listOf(notice))), "acct-me", { it.name }, null, null,
                    { dialogs += it }, SpacesActions(), accounts = accounts,
                )
            }
        }
        onAllNodesWithText(Messages.RESET_PIN).assertCountEquals(1) // Fred's card, not mine
        onNodeWithText(Messages.pinResetNotice("Alex", "Fred")).assertExists()
        onNodeWithText("Fred (fred)").assertExists() // display name (username) in member lists
        onNodeWithText(Messages.RESET_PIN).performClick()
        val d = assertIs<SpaceDialog.ResetPin>(dialogs.single())
        assertEquals("acct-fred", d.member.deviceId)
        adminId = "acct-fred"
        onAllNodesWithText(Messages.RESET_PIN).assertCountEquals(0)
        adminId = "acct-me"; accounts = false
        onAllNodesWithText(Messages.RESET_PIN).assertCountEquals(0)
    }

    // on an accounts relay there is no pairing: My devices, with the hint, instead
    @Test fun pairingHiddenInAccountMode() = runComposeUiTest {
        var accountMode by mutableStateOf(true)
        val devices = listOf(MyDevice("dev-9", "DESKTOP-4F2K", DeviceKind.PC, 0, current = true), MyDevice("dev-2", "Pixel 8", DeviceKind.PHONE, 0, current = false))
        setContent {
            MjolnirTheme {
                DevicesTabContent(
                    emptyList(), emptyMap(), {}, {}, {}, accountMode = accountMode,
                    myDevices = { MyDevicesList(devices, onSignOutDevice = {}) },
                )
            }
        }
        onAllNodesWithText("Pair a device").assertCountEquals(0)
        onAllNodesWithText("No devices are paired yet.").assertCountEquals(0)
        onNodeWithText(Messages.MY_DEVICES_HINT).assertExists()
        onNodeWithText("Pixel 8").assertExists()
        accountMode = false
        onNodeWithText("Pair a device").assertExists()
        onAllNodesWithText(Messages.MY_DEVICES_HINT).assertCountEquals(0)
    }
}
