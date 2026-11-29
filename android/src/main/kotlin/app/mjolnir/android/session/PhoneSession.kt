package app.mjolnir.android.session

import kotlinx.coroutines.CancellationException
import java.io.IOException
import app.mjolnir.client.RelayException
import app.mjolnir.android.data.PhoneConfig
import app.mjolnir.client.AccountController
import app.mjolnir.client.AccountState
import app.mjolnir.client.JsonFileStore
import app.mjolnir.client.Nicknames
import app.mjolnir.client.RelayApi
import app.mjolnir.client.SavedSession
import app.mjolnir.client.SignOutTransition
import app.mjolnir.client.TokenStore
import app.mjolnir.protocol.DeviceKind
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import app.mjolnir.client.ChatController
import app.mjolnir.client.voice.VoiceController
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * [PhoneSession.reset] after the relay rejected this device's token, never throwing: a failure to register again
 * (relay or local config I/O) is left for the next use. Cancellation still propagates.
 */
suspend fun resetQuietly(session: PhoneSession) {
    try {
        session.reset()
    } catch (e: CancellationException) {
        throw e
    } catch (e: RelayException) {
    } catch (e: IOException) {
    }
}

/**
 * The phone's [TokenStore]: the token, device id and [SavedSession] live in [PhoneConfig]. Every write is one
 * [JsonFileStore.update] that copies only its own fields, so it is serialised with every other config write (voice
 * settings, Settings, pairing): a settings save running at the same moment can't put back an old token (ruling C16).
 * Reads that fail answer "nothing saved"; writes throw, and the account controller reports the failure.
 */
class PhoneTokenStore(private val config: JsonFileStore<PhoneConfig>) : TokenStore {
    private fun <T> readOr(default: T, field: (PhoneConfig) -> T): T = try { field(config.read()) } catch (e: IOException) { default }

    override fun token(): String? = readOr(null) { it.token }
    override fun save(deviceId: String, token: String?) {
        config.update { it.copy(deviceId = deviceId, token = token ?: it.token) }
    }
    override fun clear() {
        config.update { it.copy(token = null) }
    }
    override fun deviceId(): String? = readOr(null) { it.deviceId }
    override fun session(): SavedSession = readOr(SavedSession()) { it.session }
    /**
     * A previous token is only recorded if it is the token saved right now (or already the previous one): a revoke that
     * read the token just before a relay change ([PhoneSession.moveToRelay]) can't carry it over to the new relay.
     */
    override fun saveSession(session: SavedSession) {
        config.update {
            val previous = session.previousToken
            val kept = if (previous == null || previous == it.token || previous == it.session.previousToken) session else session.copy(previousToken = it.session.previousToken)
            it.copy(session = kept)
        }
    }
}

/**
 * What the app forgets when the account signs out (from any cause): it leaves the voice room (the VoiceService stops
 * with it, its notification too) and drops the cached chats and the files staged for sharing. Queued sends stay (ruling
 * R-F-A1): they go once the same account signs in again; [PhoneSession] drops them on *Sign out of this device* or when
 * a different account signs in. [fromDeviceMode] (a relay that now wants accounts): the chats stay too, they move to
 * the account this phone signs in to. Safe to run twice.
 */
fun signedOutCleanup(voice: VoiceController, chats: ChatController, exportDir: File): (fromDeviceMode: Boolean) -> Unit = { fromDeviceMode ->
    voice.leave()
    if (!fromDeviceMode) chats.clear(keepQueue = true)
    exportDir.deleteRecursively()
}

/**
 * This phone's place on the relay. In device mode (a relay from before accounts) it registers once and again after a
 * reset, as it always has. On an accounts relay it never registers: [account] signs in (Welcome), and a refused token
 * is the account's business ([AccountController.onAuthError], wired into the relay client), never a new device.
 */
class PhoneSession(
    val api: RelayApi,
    private val config: JsonFileStore<PhoneConfig>,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Runs when the registration is reset (relay change, or the relay forgot this phone): its pairings are gone. */
    private val onReset: () -> Unit = {},
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    nicknames: Nicknames? = null,
    /**
     * Runs once each time the account moves into SignedOut, whatever the cause: Sign out here, a token the relay revoked
     * (signed out from another device, an admin's PIN reset), or a relay that now wants accounts (`fromDeviceMode`).
     * What the last person had (a voice room and its service, the chats) goes, the queued sends stay; see
     * [signedOutCleanup].
     */
    private val onSignOut: (fromDeviceMode: Boolean) -> Unit = {},
    /** Runs first on *Sign out of this device*: leaves voice, so the relay's seat removal isn't shown as "You were removed". */
    private val beforeSignOut: () -> Unit = {},
    /** Drops the queued sends: *Sign out of this device*, or a different account signed in on this phone (ruling R-F-A1). */
    private val onDropQueue: () -> Unit = {},
) {
    private val lock = Mutex()

    val tokens = PhoneTokenStore(config)

    /** Accounts: the relay's mode, Welcome or signed in, and who "me" is. */
    val account = AccountController({ api }, tokens, scope, nicknames, onOtherAccount = onDropQueue)

    private val cleanupLock = Any()
    /** The [AccountController.signOuts] count [onSignOut] last ran for. */
    private var cleanedUp = account.signOuts.value.count

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { account.signOuts.collect(::cleanUpOnce) }
    }

    /** [onSignOut], once per move into SignedOut (the button and the state change both ask for it). */
    private fun cleanUpOnce(t: SignOutTransition) {
        val run = synchronized(cleanupLock) { if (t.count <= cleanedUp) false else { cleanedUp = t.count; true } }
        if (run) onSignOut(t.fromDeviceMode)
    }

    /** True while the relay is one from before accounts (the app as it has always been: registration and pairing). */
    val deviceMode: Boolean get() = account.state.value == AccountState.DeviceMode

    /** Whether the relay's mode was asked in this process; until then [ensureRegistered] asks before registering. */
    @Volatile private var probed = false

    /** The phone's name, as sent at registration and sign-in. */
    suspend fun deviceName(): String = withContext(io) { config.read().deviceName }

    /**
     * Who "me" is in spaces, chats, voice and presence: in device mode this phone's registered id (from the config, so a
     * re-registration is seen at once), otherwise the account ([AccountController.selfId]; null while signed out).
     */
    fun selfId(): String? =
        if (deviceMode) try { config.read().deviceId } catch (e: IOException) { null } else account.selfId.value

    /**
     * Moves to the relay at [url] when it differs from the saved one (null when it was the same): the new address and
     * the forgotten session (token, device id, chosen PC, revoked token, mode and account; ruling R-A1d) are one write,
     * so no client built for the new address can ever read the old token. Rebuild the client after this, then call
     * [relayChanged].
     */
    suspend fun moveToRelay(url: String): PhoneConfig? = withContext(io) {
        var moved = false
        val after = config.update {
            if (it.relayUrl == url) it
            else {
                moved = true
                it.copy(relayUrl = url, deviceId = null, token = null, targetPcId = null, targetSpaceId = null, session = SavedSession())
            }
        }
        if (moved) account.forget() // a refresh still running against the old relay can't bring its account back
        after.takeIf { moved }
    }

    suspend fun relayUrl(): String = withContext(io) { config.read().relayUrl }

    /** Asks the relay its mode now (app start); a reconnect asks again through the account's events. */
    suspend fun refresh() {
        account.refresh()
        probed = true
    }

    /**
     * Device mode: registers this phone unless it already has a token. On an accounts relay nothing is registered (the
     * phone signs in on Welcome); the config is answered as it is.
     */
    suspend fun ensureRegistered(): PhoneConfig = lock.withLock {
        val current = withContext(io) { config.read() }
        if (!probed && current.token == null) refresh()
        if (!deviceMode || (current.token != null && current.deviceId != null)) current else registerLocked()
    }

    /**
     * The relay refused this phone's token. Device mode: forgets the credentials and the chosen PC, then registers again.
     * On an accounts relay this does nothing: the refusal already moved the account to Welcome, and signing in again
     * brings this phone back as itself.
     */
    suspend fun reset(): PhoneConfig = lock.withLock {
        if (!deviceMode) return@withLock withContext(io) { config.read() }
        withContext(io) { config.update { it.copy(deviceId = null, token = null, targetPcId = null, targetSpaceId = null) } }
        onReset()
        registerLocked()
    }

    /**
     * The relay address changed ([moveToRelay], and the client was rebuilt): forgets the token, device id,
     * chosen PC and the whole account session (the revoked token, the mode and the account; ruling R-A1d), asks the new
     * relay its mode, then registers if it is from before accounts.
     */
    suspend fun relayChanged(): PhoneConfig = lock.withLock {
        withContext(io) {
            config.update { it.copy(deviceId = null, token = null, targetPcId = null, targetSpaceId = null, session = SavedSession()) }
        }
        account.forget()
        onReset()
        refresh()
        if (deviceMode) registerLocked() else withContext(io) { config.read() }
    }

    /**
     * *Sign out of this device*: leaves voice first, drops the queued sends (ruling R-F-A1: someone else may sign in
     * next), signs out (best effort on the relay) and shows Welcome.
     */
    suspend fun signOut() = withContext(io) {
        beforeSignOut()
        onDropQueue()
        account.signOut()
        cleanUpOnce(account.signOuts.value) // at once, rather than when the collector gets to it
    }

    private suspend fun registerLocked(): PhoneConfig {
        val name = withContext(io) { config.read().deviceName }
        val response = api.register(name, DeviceKind.PHONE)
        return withContext(io) { config.update { it.copy(deviceId = response.deviceId, token = response.token) } }
    }
}
