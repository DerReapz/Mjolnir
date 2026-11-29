package app.mjolnir.client

import app.mjolnir.protocol.Account
import app.mjolnir.protocol.ChangePinRequest
import app.mjolnir.protocol.CodeKind
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.PairingState
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.Space
import app.mjolnir.server.sha256Hex
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

class AccountsTest {
    /** A fake accounts relay where this device ("dev-9") signs in to the person "acct-1". */
    private fun accountsFake() = FakeRelayApi().apply {
        relayMode = RelayMode.ACCOUNTS
        me = Peer("acct-1", "Sam", DeviceKind.PHONE)
        myDeviceId = "dev-9"
    }

    private suspend fun ClientTestScope.join(admin: TestDevice, spaceId: String, guest: TestDevice) {
        val claim = guest.api.claimPairingCode(admin.api.createInvite(spaceId).code, CodeKind.SPACE_INVITE)
        admin.api.acceptPairing(claim.pairingId)
        assertEquals(PairingState.ACCEPTED, guest.api.pairingStatus(claim.pairingId).state)
    }

    @Test fun createSavesTokenAndSignsIn() = clientTest {
        val tokens = MemoryTokenStore()
        val api = client { tokens.token() }
        val c = AccountController(api, tokens, this)
        c.refresh()
        assertEquals(AccountState.SignedOut(), c.state.value, "an accounts relay and no token: Welcome")
        assertNull(c.selfId.value)

        assertTrue(c.create(" Sam.K ", "", TEST_PIN, "DESKTOP-4F2K", DeviceKind.PC).isSuccess)
        val signedIn = assertIs<AccountState.SignedIn>(c.state.value)
        assertEquals("sam.k", signedIn.account.username, "lower-cased and trimmed as typed")
        assertEquals("sam.k", signedIn.account.displayName, "no display name: the username")
        assertNotNull(tokens.token()); assertNotNull(tokens.deviceId())
        // The saved token is the one the client now sends.
        assertEquals(signedIn.account, api.account())
        assertEquals(tokens.deviceId(), api.me().deviceId)
        assertEquals(signedIn.account.id, c.selfId.value)
        // A second account with that name is refused with the relay's code.
        val other = AccountController(client { null }, MemoryTokenStore(), this)
        val taken = other.create("sam.k", null, TEST_PIN, "Pixel 8", DeviceKind.PHONE).exceptionOrNull() as RelayException
        assertEquals("That name is taken", Messages.accountError(taken.message!!))
    }

    @Test fun signInWithLegacyBearerKeepsToken() = runTest {
        val fake = accountsFake().apply { sessionDeviceId = "dev-legacy"; sessionToken = null }
        val tokens = MemoryTokenStore("legacy-tok", "dev-legacy")
        val c = AccountController(fake, tokens, this)
        c.refresh()
        assertEquals(AccountState.SignedOut(), c.state.value, "a device from before accounts must sign in")
        assertEquals("legacy-tok", tokens.token(), "kept: signing in carries it, so the device's data moves over")
        assertTrue(c.signIn("Sam", TEST_PIN, "Pixel 8", DeviceKind.PHONE).isSuccess)
        assertEquals("sam", fake.signIns.single().username)
        assertEquals("legacy-tok", tokens.token())
        assertEquals("dev-legacy", tokens.deviceId())
        assertIs<AccountState.SignedIn>(c.state.value)
    }

    @Test fun mustChangePinStateThenSignedIn() = runTest {
        val fake = accountsFake().apply { accountOnSignIn = Account("acct-1", "sam", "Sam", mustChangePin = true, pinResetBy = "Ann") }
        val tokens = MemoryTokenStore()
        val c = AccountController(fake, tokens, this)
        c.refresh()
        assertTrue(c.signIn("sam", "246813", "Pixel 8", DeviceKind.PHONE).isSuccess)
        val must = assertIs<AccountState.MustChangePin>(c.state.value)
        assertEquals("Your PIN was reset by Ann. Choose a new PIN to continue.", Messages.pinResetBy(must.account.pinResetBy!!))
        assertEquals("acct-1", c.selfId.value)
        assertEquals("tok-acct", tokens.token())
        assertTrue(c.changePin(null, "975318").isSuccess)
        assertEquals(listOf(ChangePinRequest(null, "975318")), fake.pinChanges)
        val signedIn = assertIs<AccountState.SignedIn>(c.state.value)
        assertFalse(signedIn.account.mustChangePin); assertNull(signedIn.account.pinResetBy)
    }

    @Test fun lockedShowsMinutes() = clientTest {
        val sam = newDevice("Sam", DeviceKind.PC)
        val heard = mutableListOf<String>()
        val c = AccountController(client({ heard += it }) { null }, MemoryTokenStore(), this)
        c.refresh()
        repeat(4) {
            val wrong = c.signIn(sam.username, "864209", "Pixel 8", DeviceKind.PHONE).exceptionOrNull() as RelayException
            assertEquals("Wrong username or PIN", Messages.accountError(wrong.message!!, wrong.retryAfterMinutes))
        }
        val locked = c.signIn(sam.username, "864209", "Pixel 8", DeviceKind.PHONE).exceptionOrNull() as RelayException
        assertEquals("locked", locked.message); assertEquals(15, locked.retryAfterMinutes)
        assertEquals("Too many tries. Try again in 15 min.", Messages.accountError(locked.message!!, locked.retryAfterMinutes))
        assertEquals(AccountState.SignedOut(), c.state.value)
        assertEquals(emptyList(), heard, "a wrong PIN is no revoked token")
    }

    @Test fun selfIdIsAccountWhenSignedIn() = clientTest {
        val admin = newDevice("Admin", DeviceKind.PC); val sam = newDevice("Sam", DeviceKind.PC)
        val space = admin.api.createSpace("Friends")
        join(admin, space.id, sam)
        // Sam signs in on a second device: its device id is not the person's.
        val tokens = MemoryTokenStore()
        val api = client { tokens.token() }
        val c = AccountController(api, tokens, this)
        c.refresh()
        assertTrue(c.signIn(sam.username, TEST_PIN, "Pixel 8", DeviceKind.PHONE).isSuccess)
        val self = c.selfId.value
        assertEquals(sam.accountId, self)
        assertNotEquals(tokens.deviceId(), self); assertNotEquals(api.me().deviceId, self)
        assertTrue(api.spaces().single().members.any { it.deviceId == self }, "a member, by the person's id")
        // Own messages, chat ownership: the person.
        val chat = api.createChat(space.id, "plans")
        val message = api.postMessage(chat.id, "hi")
        assertEquals(self, message.author.deviceId)
        assertEquals(message.id, latestOwnMessage(listOf(message), self)?.id)
        assertTrue(canManage(chat, self, isSpaceAdmin = false))
        assertNull(latestOwnMessage(listOf(message), tokens.deviceId()), "the device id is not me")
        // Leaving names the person, not this device.
        api.leaveSpace(space.id)
        assertTrue(api.spaces().isEmpty())
    }

    @Test fun selfIdIsDeviceInDeviceMode() = runTest {
        val fake = FakeRelayApi()
        val c = AccountController(fake, MemoryTokenStore("tok-1", "dev-1"), this)
        c.refresh()
        assertEquals(AccountState.DeviceMode, c.state.value)
        assertEquals("dev-1", c.selfId.value)
        // Without a saved id, the relay says who this device is.
        val unknown = AccountController(FakeRelayApi().apply { me = Peer("dev-7", "Me", DeviceKind.PC) }, MemoryTokenStore("tok-7"), this)
        unknown.refresh()
        assertEquals("dev-7", unknown.selfId.value)
    }

    @Test fun signInRequiredMidSessionShowsWelcomeAndKeepsQueue() = clientTest {
        // A device from before accounts, running in device mode while its relay updates under it.
        val token = "legacy-token"
        deps.store.createDevice("DESKTOP-4F2K", DeviceKind.PC, sha256Hex(token), 0, id = "dev-legacy")
        val tokens = MemoryTokenStore(token, "dev-legacy")
        lateinit var c: AccountController
        val api = client({ c.onAuthError(it) }) { tokens.token() }
        c = AccountController(api, tokens, this)
        c.applyMode(RelayMode.DEVICE)
        assertEquals(AccountState.DeviceMode, c.state.value)

        val dir = createTempDirectory("legacy").toFile()
        val file = File(dir, "a.bin").apply { writeBytes(ByteArray(10) { it.toByte() }) }
        val outbox = Outbox(JsonFileStore(File(dir, "outbox.json"), ListSerializer(OutgoingFiles.serializer())) { emptyList() }, { api },
            open = { u, off -> File(u.path).inputStream().apply { skip(off) } })
        outbox.enqueue(OutgoingFiles("o1", "pc1", "Desk PC", listOf(LocalUpload(file.path, "a.bin", "application/octet-stream", 10)), createdAtEpochMs = 1))
        assertEquals(OutboxResult.Retry, outbox.process("o1"))

        assertEquals(AccountState.SignedOut(), c.state.value, "Welcome, not a can't-reach-relay loop")
        assertEquals(listOf("o1"), outbox.pending().map { it.id }, "the queued send is kept")
        assertEquals(token, tokens.token(), "kept: Create account or Sign in carry it so the data moves over")
        // The event socket stops with the reason instead of reconnecting forever.
        val stopped = assertFailsWith<RelayException> { api.events().collect() }
        assertEquals("sign_in_required", stopped.message)
        assertTrue(stopped.needsSignIn)
    }

    @Test fun revokedTokenReturnsToWelcome() = clientTest {
        val admin = newDevice("Admin", DeviceKind.PC); val sam = newDevice("Sam", DeviceKind.PHONE)
        val space = admin.api.createSpace("Friends")
        join(admin, space.id, sam)
        val tokens = MemoryTokenStore()
        lateinit var c: AccountController
        val api = client({ c.onAuthError(it) }) { tokens.token() }
        c = AccountController(api, tokens, this)
        c.refresh()
        assertTrue(c.signIn(sam.username, TEST_PIN, "Pixel 8", DeviceKind.PHONE).isSuccess)
        assertIs<AccountState.SignedIn>(c.state.value)
        val device = tokens.deviceId()!!
        val revokedToken = tokens.token()!!

        // The admin resets Sam's PIN from another device while this one is open: the next call is refused.
        admin.api.resetPin(space.id, sam.accountId, "246813")
        assertKind(RelayErrorKind.UNAUTHORIZED) { api.spaces() }
        assertEquals(AccountState.SignedOut(), c.state.value)
        assertNull(tokens.token(), "the revoked token is no longer sent")
        assertEquals(revokedToken, tokens.session().previousToken, "but kept, so signing in brings this device back")
        assertNull(c.selfId.value)

        // Signing in again brings this same device back (no new device row) and shows who reset it.
        assertTrue(c.signIn(sam.username, "246813", "Pixel 8", DeviceKind.PHONE).isSuccess)
        assertEquals(device, tokens.deviceId(), "the same device, not a new one")
        assertNotEquals(revokedToken, tokens.token())
        assertNull(tokens.session().previousToken, "used up")
        val must = assertIs<AccountState.MustChangePin>(c.state.value)
        assertEquals("Your PIN was reset by Admin. Choose a new PIN to continue.", Messages.pinResetBy(must.account.pinResetBy!!))
        // Until the PIN is changed, the relay refuses the rest; the state stays.
        assertKind(RelayErrorKind.NOT_PAIRED) { api.spaces() }
        assertIs<AccountState.MustChangePin>(c.state.value)
        assertTrue(c.changePin(null, "975318").isSuccess)
        assertIs<AccountState.SignedIn>(c.state.value)
        assertEquals(1, api.spaces().size)
        assertEquals(listOf(device), api.myDevices().map { it.deviceId }, "no extra device row")
        // Everyone in the space sees the notice.
        val notice = admin.api.spaces().single().notices.single()
        assertEquals("Admin reset Sam's PIN", Messages.pinResetNotice(notice.adminName, notice.personName))
    }

    @Test fun previousTokenIsTheBearerOfTheNextSignInOnly() = runTest {
        val fake = accountsFake()
        val tokens = MemoryTokenStore()
        val c = AccountController(fake, tokens, this)
        c.refresh()
        c.signIn("sam", TEST_PIN, "Pixel 8", DeviceKind.PHONE)
        assertEquals(listOf<String?>(null), fake.sessionBearers, "no previous token the first time")
        c.onAuthError(AUTH_UNAUTHORIZED)
        assertEquals(AccountState.SignedOut(), c.state.value)
        assertNull(tokens.token()); assertEquals("tok-acct", tokens.session().previousToken)
        assertNull(tokens.session().account)
        fake.sessionToken = "tok-new"
        val wrong = RelayException(RelayErrorKind.UNAUTHORIZED, "wrong_username_or_pin")
        fake.failSignInWith = wrong
        assertTrue(c.signIn("sam", "864209", "Pixel 8", DeviceKind.PHONE).isFailure)
        assertEquals("tok-acct", tokens.session().previousToken, "a failed sign-in keeps it")
        fake.failSignInWith = null
        c.create("sam2", null, TEST_PIN, "Pixel 8", DeviceKind.PHONE)
        assertEquals(listOf(null, "tok-acct", "tok-acct"), fake.sessionBearers)
        assertNull(tokens.session().previousToken)
        assertEquals("tok-new", tokens.token())
    }

    // Ruling R-F-A1: queued sends belong to the account last signed in here; only a different account drops them.
    @Test fun onlyADifferentAccountSigningInDropsTheQueue() = runTest {
        val fake = accountsFake()
        val tokens = MemoryTokenStore("legacy", "dev-1") // a device from before accounts: its queue moves to the account
        var dropped = 0
        val c = AccountController({ fake }, tokens, this, onOtherAccount = { dropped++ })
        c.refresh()
        assertTrue(c.signIn("sam", TEST_PIN, "Pixel 8", DeviceKind.PHONE).isSuccess)
        assertEquals(0, dropped, "device mode to the account it moves into")
        assertEquals("acct-1", tokens.session().lastAccountId)
        c.onAuthError(AUTH_UNAUTHORIZED) // revoked
        assertEquals("acct-1", tokens.session().lastAccountId, "kept through a forced sign-out")
        assertTrue(c.signIn("sam", TEST_PIN, "Pixel 8", DeviceKind.PHONE).isSuccess)
        assertEquals(0, dropped, "the same account again")
        c.onAuthError(AUTH_SIGN_IN_REQUIRED)
        fake.accountOnSignIn = Account("acct-2", "ann", "Ann")
        assertTrue(c.signIn("ann", TEST_PIN, "Pixel 8", DeviceKind.PHONE).isSuccess)
        assertEquals(1, dropped, "a different account")
        assertEquals("acct-2", tokens.session().lastAccountId)
        c.signOut() // the app drops the queue itself here
        assertNull(tokens.session().lastAccountId)
        fake.accountOnSignIn = Account("acct-1", "sam", "Sam")
        assertTrue(c.signIn("sam", TEST_PIN, "Pixel 8", DeviceKind.PHONE).isSuccess)
        assertEquals(1, dropped)
    }

    // Every move into SignedOut is counted, so an app's cleanup can't be skipped by StateFlow conflation (two equal SignedOut).
    @Test fun signOutsCountEveryMoveIntoSignedOut() = runTest {
        val fake = accountsFake()
        val c = AccountController(fake, MemoryTokenStore("legacy", "dev-1"), this)
        assertEquals(SignOutTransition(0, fromDeviceMode = false), c.signOuts.value)
        c.onAuthError(AUTH_SIGN_IN_REQUIRED) // device mode: the relay updated
        assertEquals(SignOutTransition(1, fromDeviceMode = true), c.signOuts.value)
        c.onAuthError(AUTH_SIGN_IN_REQUIRED) // already there: not counted
        assertEquals(1, c.signOuts.value.count)
        c.signIn("sam", TEST_PIN, "Pixel 8", DeviceKind.PHONE)
        c.onAuthError(AUTH_UNAUTHORIZED)
        assertEquals(SignOutTransition(2, fromDeviceMode = false), c.signOuts.value)
        c.signIn("sam", TEST_PIN, "Pixel 8", DeviceKind.PHONE)
        c.signOut()
        assertEquals(SignOutTransition(3, fromDeviceMode = false), c.signOuts.value)
    }

    // A refresh that started on the old relay and ends after a relay change can't put the old account back.
    @Test fun aLateRefreshFromTheOldRelayCannotRestoreTheOldAccount() = runTest {
        val fake = accountsFake().apply { account = Account("acct-1", "sam", "Sam") }
        val gate = CompletableDeferred<Unit>()
        val slow = object : RelayApi by fake {
            override suspend fun account(): Account { gate.await(); return fake.account() }
        }
        val tokens = MemoryTokenStore("tok", "dev-9", SavedSession(RelayMode.ACCOUNTS, Account("acct-1", "sam", "Sam")))
        val c = AccountController(slow, tokens, this)
        c.onEvent(RelayEvent.LinkRemoved("Ann"))
        val late = launch { c.refresh() }
        yield() // the refresh now waits for the old relay's answer
        // The app moves to another relay: it forgets the session in its settings, then in the controller.
        tokens.clear(); tokens.deviceId = null; tokens.saveSession(SavedSession())
        c.forget()
        assertEquals(AccountState.DeviceMode, c.state.value)
        assertTrue(c.notices.value.isEmpty(), "the old relay's notices go too")
        gate.complete(Unit); late.join()
        assertEquals(AccountState.DeviceMode, c.state.value, "the old account is not shown again")
        assertNull(tokens.session().account)
        assertNull(c.selfId.value)
    }

    @Test fun coldStartOfflineKeepsTheSignedInAccount() = runTest {
        val account = Account("acct-1", "sam", "Sam")
        val tokens = MemoryTokenStore("tok", "dev-9", SavedSession(RelayMode.ACCOUNTS, account))
        val offline = RelayClient.create("http://127.0.0.1:1", "1.0.0") { tokens.token() }
        val c = AccountController(offline, tokens, this)
        assertEquals(AccountState.SignedIn(account), c.state.value, "known before the relay answers")
        assertEquals("acct-1", c.selfId.value)
        c.refresh()
        assertEquals(AccountState.SignedIn(account), c.state.value, "an unreachable relay changes nothing")
        assertEquals("acct-1", c.selfId.value)
        assertEquals(RelayMode.ACCOUNTS, tokens.session().mode)
        offline.close()
        // A device from before accounts that saw the accounts relay starts on Welcome, not in device mode.
        val legacy = AccountController(FakeRelayApi(), MemoryTokenStore("legacy", "dev-1", SavedSession(RelayMode.ACCOUNTS)), this)
        assertEquals(AccountState.SignedOut(), legacy.state.value)
    }

    @Test fun modeAndAccountArePersisted() = runTest {
        val fake = accountsFake()
        val tokens = MemoryTokenStore()
        val c = AccountController(fake, tokens, this)
        c.refresh()
        assertEquals(SavedSession(RelayMode.ACCOUNTS), tokens.session())
        c.signIn("sam", TEST_PIN, "Pixel 8", DeviceKind.PHONE)
        assertEquals("acct-1", tokens.session().account?.id)
        c.rename("Sammy")
        assertEquals("Sammy", tokens.session().account?.displayName)
        c.signOut()
        assertEquals(SavedSession(RelayMode.ACCOUNTS), tokens.session())
        // The relay went back to device mode (a definitive answer): so does the app.
        fake.relayMode = RelayMode.DEVICE
        c.refresh()
        assertEquals(AccountState.DeviceMode, c.state.value)
        assertEquals(RelayMode.DEVICE, tokens.session().mode)
    }

    @Test fun signOutAndPinChangeRequiredFromOtherDevices() = runTest {
        val fake = accountsFake()
        val tokens = MemoryTokenStore()
        val c = AccountController(fake, tokens, this)
        c.refresh()
        c.signIn("sam", TEST_PIN, "Pixel 8", DeviceKind.PHONE)
        c.onAuthError(AUTH_PIN_CHANGE_REQUIRED)
        assertIs<AccountState.MustChangePin>(c.state.value)
        assertTrue(c.changePin(null, "975318").isSuccess)
        assertTrue(c.rename("Sammy").isSuccess)
        assertEquals("Sammy", assertIs<AccountState.SignedIn>(c.state.value).account.displayName)
        c.signOut()
        assertEquals(listOf("dev-9"), fake.signedOutDevices)
        assertNull(tokens.token())
        assertEquals(AccountState.SignedOut(), c.state.value)
        // Device mode ignores a 401: the apps re-register as today.
        val d = AccountController(FakeRelayApi(), MemoryTokenStore("tok-1", "dev-1"), this)
        d.refresh(); d.onAuthError(AUTH_UNAUTHORIZED)
        assertEquals(AccountState.DeviceMode, d.state.value)
    }

    @Test fun linkRemovedNoticeShownOnce() = runTest {
        val c = AccountController(accountsFake(), MemoryTokenStore(), this)
        c.onEvent(RelayEvent.LinkRemoved("Ann"))
        c.onEvent(RelayEvent.LinkRemoved("Ann"))
        val text = "Your link with Ann was removed. Share a space to send to each other."
        assertEquals(listOf(text), c.notices.value)
        c.dismissNotice(text)
        assertEquals(emptyList(), c.notices.value)
        c.onEvent(RelayEvent.LinkRemoved("Ann"))
        assertEquals(emptyList(), c.notices.value, "already shown")
        c.onEvent(RelayEvent.LinkRemoved("Bo"))
        assertEquals(listOf("Your link with Bo was removed. Share a space to send to each other."), c.notices.value)
    }

    @Test fun movedCloseReasonCopy() {
        assertEquals("Moved to your other device", Messages.voiceEnded("moved", "Lounge"))
    }

    @Test fun accountErrorCopy() {
        assertEquals("That name is taken", Messages.accountError("name_taken"))
        assertEquals("That name has characters that aren't allowed", Messages.accountError("invalid_name"))
        assertEquals("Pick a less obvious PIN", Messages.accountError("weak_pin"))
        assertEquals("Wrong username or PIN", Messages.accountError("wrong_username_or_pin"))
        assertEquals("Too many tries. Try again in 3 min.", Messages.accountError("locked", 3))
        assertEquals("Too many attempts. Try again later.", Messages.accountError("locked"), "no minutes: no guess")
        assertEquals("Too many attempts. Try again later.", Messages.accountError("rate_limited"))
        assertEquals(Messages.APP_OUTDATED, Messages.accountError("update_required"))
        assertEquals("The PINs don't match", Messages.PIN_MISMATCH)
        assertEquals("Reset Sam's PIN? They'll be signed out everywhere and told you did it.", Messages.resetPinConfirm("Sam"))
        assertEquals("Your relay now supports accounts. Create one or sign in to keep your spaces and chats.", Messages.ACCOUNTS_AVAILABLE)
        assertEquals("Sign in with your account on another device to add it here.", Messages.MY_DEVICES_HINT)
        assertEquals("Up to date (1.0.7)", Messages.upToDate("1.0.7"))
        assertEquals("Couldn't check for updates", Messages.CHECK_FAILED)
        assertEquals(
            listOf("Welcome to Mjolnir", "Create account", "Sign in", "Username", "Display name (optional)", "PIN", "Confirm PIN",
                "New PIN", "Current PIN", "Change PIN", "My devices", "Sign out", "Sign out of this device", "This device"),
            with(Messages) {
                listOf(WELCOME, CREATE_ACCOUNT, SIGN_IN, USERNAME, DISPLAY_NAME_OPTIONAL, PIN, CONFIRM_PIN, NEW_PIN, CURRENT_PIN,
                    CHANGE_PIN, MY_DEVICES, SIGN_OUT, SIGN_OUT_OF_THIS_DEVICE, THIS_DEVICE)
            },
        )
        // A bare 429 from the relay reads as rate_limited.
        assertEquals("Too many attempts. Try again later.", Messages.accountError(RelayException(RelayErrorKind.RATE_LIMITED, "rate_limited").message!!))
    }

    @Test fun fieldRulesMirrorTheRelay() {
        assertEquals("sam.k-1_", AccountRules.username(" Sam.K-1_ "))
        assertTrue(AccountRules.isValidUsername("sam")); assertFalse(AccountRules.isValidUsername("sa"))
        assertFalse(AccountRules.isValidUsername("a".repeat(25))); assertFalse(AccountRules.isValidUsername("sam k"))
        assertTrue(AccountRules.isValidPin("135790")); assertFalse(AccountRules.isValidPin("13579")); assertFalse(AccountRules.isValidPin("13579a"))
        assertTrue(AccountRules.isValidDisplayName("")); assertFalse(AccountRules.isValidDisplayName("x".repeat(41)))
    }

    @Test fun accountCallsRoundTrip() = clientTest {
        val sam = newDevice("Sam", DeviceKind.PC)
        val tokens = MemoryTokenStore()
        val api = client { tokens.token() }
        val c = AccountController(api, tokens, this)
        c.refresh()
        assertTrue(c.signIn(sam.username, TEST_PIN, "Pixel 8", DeviceKind.PHONE).isSuccess)
        assertTrue(c.rename("Sammy").isSuccess)
        assertEquals("Sammy", api.account().displayName)
        val devices = api.myDevices()
        assertEquals(setOf(sam.id, tokens.deviceId()), devices.map { it.deviceId }.toSet())
        assertEquals(tokens.deviceId(), devices.single { it.current }.deviceId)
        api.signOutDevice(sam.id)
        assertEquals(listOf(tokens.deviceId()), api.myDevices().map { it.deviceId })
        assertKind(RelayErrorKind.UNAUTHORIZED) { sam.api.spaces() }
        val wrong = c.changePin("864209", "975318").exceptionOrNull() as RelayException
        assertEquals("Wrong username or PIN", Messages.accountError(wrong.message!!))
        assertIs<AccountState.SignedIn>(c.state.value, "a wrong current PIN signs nobody out")
        assertTrue(c.changePin(TEST_PIN, "975318").isSuccess)
        c.signOut()
        assertEquals(AccountState.SignedOut(), c.state.value)
        assertNull(tokens.token())
    }

    @Test fun nicknamesKeyedByPersonOnceSignedIn() = runTest {
        val file = File(createTempDirectory("nick").toFile(), "nicknames.json")
        val nicknames = Nicknames(JsonFileStore(file, MapSerializer(String.serializer(), String.serializer())) { emptyMap() })
        nicknames.set("dev-x", "Old phone")
        val fake = accountsFake()
        val c = AccountController({ fake }, MemoryTokenStore(), this, nicknames)
        c.signIn("sam", TEST_PIN, "Pixel 8", DeviceKind.PHONE)
        assertNull(nicknames.get("dev-x"), "device-keyed entries are dropped at sign-in")
        nicknames.set("acct-2", "Annie")
        c.signOut()
        c.signIn("sam", TEST_PIN, "Pixel 8", DeviceKind.PHONE)
        assertEquals("Annie", nicknames.get("acct-2"), "person-keyed ones stay")
        assertEquals(mapOf("acct-2" to "Annie"), nicknames.changes.value)
    }

    @Test fun offlinePresenceWithoutLastSeenKeepsTheLastKnown() {
        val t = PresenceTracker()
        t.seed(listOf(Space("s1", "Friends", "acct-1", listOf(Peer("acct-2", "Ann", DeviceKind.PHONE, lastSeenMs = 5)))))
        t.onEvent(RelayEvent.PresenceChanged("acct-2", online = true))
        t.onEvent(RelayEvent.PresenceChanged("acct-2", online = false, lastSeenMs = null))
        assertEquals(Presence(false, 5), t.presence.value["acct-2"])
        t.onEvent(RelayEvent.PresenceChanged("acct-2", online = false, lastSeenMs = 9))
        assertEquals(Presence(false, 9), t.presence.value["acct-2"])
    }
}
