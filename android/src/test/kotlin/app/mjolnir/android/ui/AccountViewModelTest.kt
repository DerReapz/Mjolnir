package app.mjolnir.android.ui

import app.mjolnir.android.MainDispatcherRule
import app.mjolnir.android.data.PhoneConfig
import app.mjolnir.android.session.PhoneSession
import app.mjolnir.client.AccountState
import app.mjolnir.client.FakeRelayApi
import app.mjolnir.client.JsonFileStore
import app.mjolnir.client.Messages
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
        assertTrue(vm.devices.value.first().current, "this phone first")
        eventually("idle") { !vm.ui.value.busy }
        vm.signOutDevice(vm.devices.value.last())
        eventually("other signed out") { api.signedOutDevices == listOf("pc-1") }
        eventually("list reloaded") { vm.devices.value.map { it.deviceId } == listOf("dev-9") }
        vm.rename("Sammy")
        eventually("renamed") { (vm.state.value as? AccountState.SignedIn)?.account?.displayName == "Sammy" }
        eventually("saved") { vm.ui.value.message == SAVED }

        vm.signOutDevice(vm.devices.value.single()) // this phone: Sign out
        eventually("welcome") { vm.state.value is AccountState.SignedOut }
        assertEquals(listOf("pc-1", "dev-9"), api.signedOutDevices)
        assertNull(config.read().token)
        assertTrue(vm.devices.value.isEmpty())
    }
}
