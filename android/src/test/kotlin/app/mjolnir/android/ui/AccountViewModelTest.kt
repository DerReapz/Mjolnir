package app.mjolnir.android.ui

import app.mjolnir.android.MainDispatcherRule
import app.mjolnir.android.data.PhoneConfig
import app.mjolnir.android.session.PhoneSession
import app.mjolnir.client.AUTH_SIGN_IN_REQUIRED
import app.mjolnir.client.AUTH_UNAUTHORIZED
import app.mjolnir.client.AccountState
import app.mjolnir.client.FakeRelayApi
import app.mjolnir.client.JsonFileStore
import app.mjolnir.client.Messages
import app.mjolnir.client.RelayApi
import app.mjolnir.client.RelayClient
import app.mjolnir.client.RelayErrorKind
import app.mjolnir.client.RelayException
import app.mjolnir.client.RelayMode
import app.mjolnir.client.SavedSession
import app.mjolnir.client.voice.clarity.VoiceClaritySettings
import app.mjolnir.protocol.Account
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.MyDevice
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.serializer
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class AccountViewModelTest {
    @get:Rule val main = MainDispatcherRule(UnconfinedTestDispatcher())
    @get:Rule val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val api = FakeRelayApi().apply { relayMode = RelayMode.ACCOUNTS }

    @After fun tearDown() = scope.cancel()

    private fun config(initial: PhoneConfig = PhoneConfig("https://relay.example", deviceName = "Pixel 8")) =
        JsonFileStore(File(tmp.root, "config.json"), serializer<PhoneConfig>()) { initial }

    private suspend fun eventually(what: String, cond: () -> Boolean) {
        withTimeout(10_000) { while (!cond()) delay(10) }
        assertTrue(cond(), what)
    }

    @Test fun createThenSignedIn() = runBlocking {
        val config = config()
        val session = PhoneSession(api, config, scope = scope)
        val vm = AccountViewModel(session)
        session.ensureRegistered() // an accounts relay: no registration, Welcome
        assertEquals(AccountGate.WELCOME, accountGate(vm.state.value))
        assertTrue(api.registerCalls.isEmpty(), "never registers on an accounts relay")
        assertFalse(vm.ui.value.upgrading)

        vm.create("Fred", "Fred F", "246810", "246801")
        assertEquals(Messages.PIN_MISMATCH, vm.ui.value.error)
        assertTrue(api.creates.isEmpty())

        vm.create("Fred", "Fred F", "246810", "246810")
        eventually("signed in") { vm.state.value is AccountState.SignedIn }
        eventually("done") { !vm.ui.value.busy }
        assertNull(vm.ui.value.error)
        assertNull(accountGate(vm.state.value))
        assertEquals("fred", api.creates.single().username, "lower-cased as typed")
        assertEquals("Pixel 8", api.creates.single().deviceName)
        assertEquals(DeviceKind.PHONE, api.creates.single().kind)
        val saved = config.read()
        assertEquals("tok-acct", saved.token)
        assertEquals("dev-9", saved.deviceId)
        assertEquals(RelayMode.ACCOUNTS, saved.session.mode)
        assertEquals("acct-1", saved.session.account?.id)
        assertEquals("acct-1", session.selfId(), "me is the person, not the device")
    }

    @Test fun wrongPinMessage() = runBlocking {
        val session = PhoneSession(api, config(), scope = scope)
        val vm = AccountViewModel(session)
        session.refresh()
        api.failSignInWith = RelayException(RelayErrorKind.UNAUTHORIZED, "wrong_username_or_pin")
        vm.signIn("sam", "135792")
        eventually("refused") { vm.ui.value.error != null }
        assertEquals("Wrong username or PIN", vm.ui.value.error)
        assertFalse(vm.ui.value.busy)
        assertEquals(AccountGate.WELCOME, accountGate(vm.state.value))
    }

    @Test fun lockedMinutes() = runBlocking {
        val session = PhoneSession(api, config(), scope = scope)
        val vm = AccountViewModel(session)
        session.refresh()
        api.failSignInWith = RelayException(RelayErrorKind.RATE_LIMITED, "locked", retryAfterMinutes = 15)
        vm.signIn("sam", "135792")
        eventually("refused") { vm.ui.value.error != null }
        assertEquals("Too many tries. Try again in 15 min.", vm.ui.value.error)
    }

    @Test fun mustChangePinGate() = runBlocking {
        val config = config()
        val session = PhoneSession(api, config, scope = scope)
        val vm = AccountViewModel(session)
        session.refresh()
        api.accountOnSignIn = Account("acct-1", "sam", "Sam", mustChangePin = true, pinResetBy = "Fred")
        vm.signIn("sam", "135792")
        eventually("must change") { vm.state.value is AccountState.MustChangePin }
        eventually("idle") { !vm.ui.value.busy } // one account call at a time (the buttons are disabled meanwhile)
        assertEquals(AccountGate.CHANGE_PIN, accountGate(vm.state.value))
        assertEquals("Fred", (vm.state.value as AccountState.MustChangePin).account.pinResetBy)
        assertEquals("Your PIN was reset by Fred. Choose a new PIN to continue.", Messages.pinResetBy("Fred"))

        vm.changePin(null, "975310", "975311")
        assertEquals(Messages.PIN_MISMATCH, vm.ui.value.error)
        vm.changePin(null, "975310", "975310")
        eventually("signed in") { vm.state.value is AccountState.SignedIn }
        assertNull(accountGate(vm.state.value))
        assertNull(api.pinChanges.single().currentPin)
        eventually("said so") { vm.ui.value.message == PIN_CHANGED }
    }

    @Test fun deviceModeShowsNoWelcome() = runBlocking {
        api.relayMode = RelayMode.DEVICE
        val config = config()
        val session = PhoneSession(api, config, scope = scope)
        val vm = AccountViewModel(session)
        val registered = session.ensureRegistered()
        assertEquals(AccountState.DeviceMode, vm.state.value)
        assertNull(accountGate(vm.state.value))
        assertEquals(listOf("Pixel 8" to DeviceKind.PHONE), api.registerCalls, "registers as it always has")
        assertEquals("tok-1", registered.token)
        assertEquals("dev-1", session.selfId())
        assertTrue(session.deviceMode)
    }

    @Test fun signInRequiredMovesToWelcome() = runBlocking {
        // A phone from before accounts; the relay updated, and now refuses its token with 403 sign_in_required.
        val config = config(PhoneConfig("https://relay.example", "dev-1", "legacy-tok", "Pixel 8"))
        val http = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/version" -> respond("""{"version":"1.0.999","protocol":2}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                else -> respond("""{"error":"sign_in_required"}""", HttpStatusCode.Forbidden, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        })
        lateinit var session: PhoneSession
        val client = RelayClient(http, "https://relay.example", "1.0.999", onAuthError = { session.account.onAuthError(it) }, token = { config.read().token })
        session = PhoneSession(client, config, scope = scope)
        val vm = AccountViewModel(session)
        assertEquals(AccountState.DeviceMode, vm.state.value)

        val refused = runCatching { client.spaces() }.exceptionOrNull() as RelayException
        assertEquals("sign_in_required", refused.message)
        assertEquals(AccountGate.WELCOME, accountGate(vm.state.value))
        eventually("upgrade banner") { vm.ui.value.upgrading }
        assertEquals("legacy-tok", config.read().token, "the token is kept so the data moves over")
        assertNull(session.selfId())
        assertEquals("legacy-tok", session.reset().token, "never registers again on an accounts relay")
    }

    @Test fun signInTokenSurvivesConcurrentSettingsSave() = runBlocking {
        // Ruling C16 on the phone: every config write is one update of its own fields, so a voice-settings save racing
        // the sign-in never puts the old token back.
        val config = config(PhoneConfig("https://relay.example", "dev-1", "old-tok", "Pixel 8"))
        val session = PhoneSession(api, config, scope = scope)
        session.refresh()
        val savers = (1..4).map { n ->
            Thread {
                repeat(200) { i -> config.update { it.copy(voice = VoiceClaritySettings(noiseAuto = false, noiseStrength = (n * 7 + i) % 100)) } }
            }.apply { start() }
        }
        assertTrue(session.account.signIn("sam", "135792", "Pixel 8", DeviceKind.PHONE).isSuccess)
        savers.forEach { it.join() }
        assertEquals("tok-acct", config.read().token)
        assertEquals("acct-1", config.read().session.account?.id)
    }

    @Test fun relayChangeForgetsTheSession() = runBlocking {
        val config = config(
            PhoneConfig(
                "https://relay.example", "dev-9", "tok-acct", "Pixel 8", targetPcId = "pc1",
                session = SavedSession(RelayMode.ACCOUNTS, Account("acct-1", "sam", "Sam"), previousToken = "old-tok"),
            ),
        )
        val session = PhoneSession(api, config, scope = scope)
        assertTrue(session.account.state.value is AccountState.SignedIn)
        config.update { it.copy(relayUrl = "https://other.example") }
        session.relayChanged()
        val saved = config.read()
        assertNull(saved.token)
        assertNull(saved.deviceId)
        assertNull(saved.targetPcId)
        assertNull(saved.session.previousToken)
        assertNull(saved.session.account)
        assertEquals(AccountState.SignedOut(), session.account.state.value)
        assertTrue(api.registerCalls.isEmpty())
    }

    @Test fun myDevicesAndSignOut() = runBlocking {
        val config = config()
        val session = PhoneSession(api, config, scope = scope)
        val vm = AccountViewModel(session)
        session.refresh()
        vm.signIn("sam", "135792")
        eventually("signed in") { vm.state.value is AccountState.SignedIn }
        api.myDevicesList += MyDevice("pc-1", "Desk PC", DeviceKind.PC, 0, current = false)
        api.myDevicesList += MyDevice("dev-9", "Pixel 8", DeviceKind.PHONE, 0, current = true)
        vm.loadDevices()
        eventually("listed") { vm.devices.value.size == 2 }
        eventually("this phone first") { vm.devices.value.first().current }
        eventually("idle") { !vm.ui.value.busy }
        vm.signOutDevice(vm.devices.value.last())
        eventually("other signed out") { api.signedOutDevices == listOf("pc-1") }
        eventually("list reloaded") { vm.devices.value.map { it.deviceId } == listOf("dev-9") }
        eventually("idle again") { !vm.ui.value.busy }
        vm.rename("Sammy")
        eventually("renamed") { (vm.state.value as? AccountState.SignedIn)?.account?.displayName == "Sammy" }
        eventually("saved") { vm.ui.value.message == SAVED }

        vm.signOutDevice(vm.devices.value.single()) // this phone: Sign out
        eventually("welcome") { vm.state.value is AccountState.SignedOut }
        // The sign-out's cleanup (token, device list) runs on the IO scope after the state flips: wait for it.
        eventually("both signed out") { api.signedOutDevices == listOf("pc-1", "dev-9") }
        eventually("token cleared") { config.read().token == null }
        eventually("device list cleared") { vm.devices.value.isEmpty() }
    }

    /**
     * A voice room joined, a chat listed and a send with a file queued (its upload refused while [Joined.offline]), all on
     * their own fake relay, and the app's sign-out cleanup over them.
     */
    private class Joined(
        val other: FakeRelayApi, val voice: app.mjolnir.client.voice.VoiceController, val chats: app.mjolnir.client.ChatController,
        val outbox: app.mjolnir.client.ChatOutbox, val exportDir: File,
    ) {
        val cleanup = app.mjolnir.android.session.signedOutCleanup(voice, chats, exportDir)
        fun online() { other.failUploadsWith = null }
    }

    private suspend fun joinedVoiceAndChats(): Joined {
        val other = FakeRelayApi()
        val space = other.createSpace("Crew")
        val chat = other.createChat(space.id, "General")
        val voice = app.mjolnir.android.voice.phoneVoiceController(other, scope, SilentAudio(), selfId = { other.me.deviceId }, audioDispatcher = Dispatchers.IO)
        val outbox = app.mjolnir.client.ChatOutbox(tmp.newFolder("chat-outbox"))
        val chats = app.mjolnir.client.ChatController(
            { other }, app.mjolnir.client.ChatStore(tmp.newFolder("chats")), scope, outbox = outbox,
        ) { other.me.deviceId }
        chats.refresh()
        other.failUploadsWith = RelayException(RelayErrorKind.NETWORK, "down")
        chats.send(chat.id, "hi", listOf(File(tmp.root, "a.txt").apply { writeText("hello") }), app.mjolnir.client.ImageIoThumbnailer)
        eventually("queued") { chats.pendingSends.value.size == 1 && outbox.pending().size == 1 }
        voice.join(other.addVoiceRoom(space.id, "Lounge"))
        eventually("in voice") { voice.active.value != null }
        assertEquals(listOf("General"), chats.chats.value.map { it.name })
        return Joined(other, voice, chats, outbox, tmp.newFolder("chat-export").also { File(it, "a.jpg").writeText("x") })
    }

    private fun refusingClient(config: JsonFileStore<PhoneConfig>, status: HttpStatusCode, error: String, session: () -> PhoneSession) = RelayClient(
        HttpClient(MockEngine { request ->
            if (request.url.encodedPath == "/version") respond("""{"version":"1.0.999","protocol":2}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            else respond("""{"error":"$error"}""", status, headersOf(HttpHeaders.ContentType, "application/json"))
        }),
        "https://relay.example", "1.0.999", onAuthError = { session().account.onAuthError(it) }, token = { config.read().token },
    )

    @Test fun aRevokedTokenLeavesVoiceAndClearsChats() = runBlocking {
        // Signed in; then signed out from another device (or an admin reset the PIN): the next call is a 401.
        val config = config(
            PhoneConfig("https://relay.example", "dev-9", "tok-acct", "Pixel 8", session = SavedSession(RelayMode.ACCOUNTS, Account("acct-1", "sam", "Sam"))),
        )
        val joined = joinedVoiceAndChats()
        lateinit var session: PhoneSession
        val client = refusingClient(config, HttpStatusCode.Unauthorized, "unauthorized") { session }
        session = PhoneSession(client, config, scope = scope, onSignOut = joined.cleanup)
        try {
            assertTrue(session.account.state.value is AccountState.SignedIn)
            runCatching { client.spaces() }
            assertEquals(AccountGate.WELCOME, accountGate(session.account.state.value))
            eventually("voice left (the VoiceService stops with it)") { joined.voice.active.value == null }
            eventually("chats cleared") { joined.chats.chats.value.isEmpty() }
            eventually("staged files gone") { !joined.exportDir.exists() }
            assertEquals("tok-acct", config.read().session.previousToken)
            assertEquals(1, joined.chats.pendingSends.value.size, "the queued send stays (ruling R-F-A1)")
            assertEquals(1, joined.outbox.pending().size)
        } finally { joined.voice.leave() }
    }

    @Test fun signInRequiredLeavesVoiceAndKeepsChatsAndQueue() = runBlocking {
        // A phone from before accounts, in a voice room; the relay updates and answers 403 sign_in_required.
        val config = config(PhoneConfig("https://relay.example", "dev-1", "legacy-tok", "Pixel 8"))
        val joined = joinedVoiceAndChats()
        lateinit var session: PhoneSession
        val client = refusingClient(config, HttpStatusCode.Forbidden, "sign_in_required") { session }
        var cleanups = 0
        session = PhoneSession(client, config, scope = scope, onSignOut = { cleanups++; joined.cleanup(it) })
        try {
            assertEquals(AccountState.DeviceMode, session.account.state.value)
            runCatching { client.spaces() }
            runCatching { client.spaces() } // a second refusal: still one cleanup
            assertEquals(AccountGate.WELCOME, accountGate(session.account.state.value))
            eventually("voice left") { joined.voice.active.value == null }
            assertEquals(1, cleanups)
            // The chats and the queue move to the account the device signs in to.
            assertEquals(listOf("General"), joined.chats.chats.value.map { it.name })
            assertEquals(1, joined.outbox.pending().size)
            assertEquals("legacy-tok", config.read().token, "the token is kept so the data moves over")
        } finally { joined.voice.leave() }
    }

    private fun signedInConfig() = config(
        PhoneConfig(
            "https://relay.example", "dev-9", "tok-acct", "Pixel 8",
            session = SavedSession(RelayMode.ACCOUNTS, Account("acct-1", "sam", "Sam"), lastAccountId = "acct-1"),
        ),
    )

    // C1 / ruling R-F-A1: a queued chat send survives a 401 and a 403 sign_in_required, and goes once the same account is back.
    @Test fun aQueuedChatSendSurvivesForcedSignOutsAndGoesForTheSameAccount() = runBlocking {
        val config = signedInConfig()
        val joined = joinedVoiceAndChats()
        val session = PhoneSession(
            api, config, scope = scope, onSignOut = joined.cleanup,
            onDropQueue = { joined.chats.dropQueuedSends() },
        )
        try {
            session.account.onAuthError(AUTH_UNAUTHORIZED) // revoked: a reset, or a sign-out from another device
            eventually("chats cleared") { joined.chats.chats.value.isEmpty() }
            assertEquals(1, joined.outbox.pending().size, "kept through the 401")
            assertTrue(session.account.signIn("sam", "135792", "Pixel 8", DeviceKind.PHONE).isSuccess)
            joined.chats.refresh()
            session.account.onAuthError(AUTH_SIGN_IN_REQUIRED)
            eventually("chats cleared again") { joined.chats.chats.value.isEmpty() }
            assertEquals(1, joined.outbox.pending().size, "kept through sign_in_required")
            assertEquals(1, joined.chats.pendingSends.value.size, "and still shown")
            assertTrue(session.account.signIn("sam", "135792", "Pixel 8", DeviceKind.PHONE).isSuccess)
            joined.online()
            joined.chats.resumeSends().join()
            eventually("sent") { joined.other.postCalls == 1 && joined.chats.pendingSends.value.isEmpty() }
            assertTrue(joined.outbox.pending().isEmpty())
        } finally { joined.voice.leave() }
    }

    // Ruling R-F-A1: a different account signing in on this phone drops the queue.
    @Test fun aDifferentAccountSigningInDropsTheQueue() = runBlocking {
        val config = signedInConfig()
        val joined = joinedVoiceAndChats()
        val session = PhoneSession(
            api, config, scope = scope, onSignOut = joined.cleanup,
            onDropQueue = { joined.chats.dropQueuedSends() },
        )
        try {
            session.account.onAuthError(AUTH_UNAUTHORIZED)
            eventually("chats cleared") { joined.chats.chats.value.isEmpty() }
            assertEquals(1, joined.outbox.pending().size)
            api.accountOnSignIn = Account("acct-2", "ann", "Ann")
            assertTrue(session.account.signIn("ann", "135792", "Pixel 8", DeviceKind.PHONE).isSuccess)
            assertTrue(joined.outbox.pending().isEmpty(), "Sam's send never goes out as Ann")
            assertTrue(joined.chats.pendingSends.value.isEmpty())
        } finally { joined.voice.leave() }
    }

    // M5 and R-F-A1: Sign out of this device leaves voice before the relay hears of it, and drops the queue.
    @Test fun signOutLeavesVoiceFirstAndDropsTheQueue() = runBlocking {
        val config = signedInConfig()
        val order = java.util.Collections.synchronizedList(mutableListOf<String>())
        val recording = object : RelayApi by api {
            override suspend fun signOutDevice(deviceId: String) { order += "relay"; api.signOutDevice(deviceId) }
        }
        api.account = Account("acct-1", "sam", "Sam")
        val session = PhoneSession(
            recording, config, scope = scope, beforeSignOut = { order += "leave voice" },
            onDropQueue = { order += "drop queue" }, onSignOut = { order += "cleanup" },
        )
        session.signOut()
        assertEquals(listOf("leave voice", "drop queue", "relay", "cleanup"), order.toList())
        assertNull(config.read().session.lastAccountId)
    }

    // M1: a refresh that started on the old relay can't put the old account back after the relay changed.
    @Test fun aLateRefreshFromTheOldRelayCannotRestoreTheOldAccount() = runBlocking {
        val config = signedInConfig()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val asked = kotlinx.coroutines.CompletableDeferred<Unit>()
        api.account = Account("acct-1", "sam", "Sam")
        val slow = object : RelayApi by api {
            override suspend fun account(): Account { asked.complete(Unit); gate.await(); return api.account() }
        }
        val session = PhoneSession(slow, config, scope = scope)
        assertTrue(session.account.state.value is AccountState.SignedIn)
        val late = scope.launch { session.refresh() }
        asked.await()
        assertTrue(session.moveToRelay("https://other.example") != null)
        gate.complete(Unit); late.join()
        assertFalse(session.account.state.value is AccountState.SignedIn, "the old account is not shown again")
        assertNull(config.read().session.account)
    }

    @Test fun relayChangeNeverSendsTheOldTokenToTheNewRelay() = runBlocking {
        val config = config(
            PhoneConfig(
                "https://relay.example", "dev-9", "tok-acct", "Pixel 8",
                session = SavedSession(RelayMode.ACCOUNTS, Account("acct-1", "sam", "Sam"), previousToken = "old-revoked"),
            ),
        )
        val bearers = java.util.Collections.synchronizedList(mutableListOf<String?>())
        var current: RelayApi = api
        lateinit var session: PhoneSession
        session = PhoneSession(object : RelayApi by api {
            override suspend fun relayMode(last: RelayMode) = current.relayMode(last)
            override suspend fun account() = current.account()
            override suspend fun me() = current.me()
            override suspend fun register(name: String, kind: DeviceKind) = current.register(name, kind)
        }, config, scope = scope)
        assertTrue(session.moveToRelay("https://other.example") != null)
        // The app rebuilds its client now (onRelayUrlChanged); it reads the token live, and every request is recorded.
        current = RelayClient(
            HttpClient(MockEngine { request ->
                bearers += request.headers[HttpHeaders.Authorization]
                if (request.url.encodedPath == "/version") respond("""{"version":"1.0.999","protocol":2}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                else respond("""{"error":"unauthorized"}""", HttpStatusCode.Unauthorized, headersOf(HttpHeaders.ContentType, "application/json"))
            }),
            "https://other.example", "1.0.999", onAuthError = { session.account.onAuthError(it) }, token = { config.read().token },
        )
        assertNull(config.read().token, "the old token went in the same write as the new address")
        session.relayChanged()
        runCatching { current.spaces() }
        assertTrue(bearers.isNotEmpty())
        assertTrue(bearers.none { it != null && ("tok-acct" in it || "old-revoked" in it) }, "no old token reached the new relay: $bearers")
        assertNull(config.read().session.previousToken)
        assertEquals(AccountGate.WELCOME, accountGate(session.account.state.value))

        // A revoke that read the old token just before the change can't carry it over as the previous token.
        session.tokens.saveSession(config.read().session.copy(previousToken = "tok-acct"))
        assertNull(config.read().session.previousToken)
    }
}
