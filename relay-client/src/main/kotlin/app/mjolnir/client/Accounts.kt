package app.mjolnir.client

import app.mjolnir.protocol.Account
import app.mjolnir.protocol.ChangePinRequest
import app.mjolnir.protocol.CreateAccountRequest
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.SessionResponse
import app.mjolnir.protocol.SignInRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

/** 403: a device from before accounts on an accounts relay; it must create an account or sign in. */
const val AUTH_SIGN_IN_REQUIRED = "sign_in_required"
/** 403: the account's PIN was reset; it must change it before anything else. */
const val AUTH_PIN_CHANGE_REQUIRED = "pin_change_required"
/** A 401 other than a wrong PIN: the token was revoked (signed out from another device, or a PIN reset). */
const val AUTH_UNAUTHORIZED = "unauthorized"

/** The [AccountController.onAuthError] code of a refused call with HTTP [status] and relay error [code], or null for any other refusal. */
internal fun authCodeOf(status: Int, code: String?): String? = when {
    status == 401 && code != "wrong_username_or_pin" -> AUTH_UNAUTHORIZED
    status == 403 && (code == AUTH_SIGN_IN_REQUIRED || code == AUTH_PIN_CHANGE_REQUIRED) -> code
    else -> null
}

/**
 * What [AccountController] remembers across restarts beside the token, so a signed-in device that starts offline (or
 * while its relay restarts) stays signed in rather than falling back to device mode.
 */
@Serializable
data class SavedSession(
    /** The relay's mode, as last answered by the relay itself. */
    val mode: RelayMode = RelayMode.DEVICE,
    /** The signed-in account as last heard; null when signed out or in device mode. */
    val account: Account? = null,
    /**
     * The token a 401 revoked (an admin's PIN reset, a sign-out from another device), kept until the next successful
     * sign-in, which sends it as the bearer so this device comes back as itself.
     */
    val previousToken: String? = null,
    /**
     * The account last signed in on this device, kept through forced sign-outs (a revoke, a relay that wants a sign-in)
     * and forgotten by *Sign out of this device*. Queued sends are this account's: a different account signing in drops
     * them ([AccountController] calls its `onOtherAccount`); the same one, or the first from device mode, sends them.
     */
    val lastAccountId: String? = null,
)

/** Where an app keeps this device's session (its settings file). Every write must be persisted before it returns. */
interface TokenStore {
    fun token(): String?
    /** Saves the session of [deviceId]; a null [token] keeps the token already saved (a device from before accounts moved over). */
    fun save(deviceId: String, token: String?)
    /** Forgets the token (revoked, or signed out). */
    fun clear()
    /** This device's id, when the app knows it (device mode: the id it registered with). */
    fun deviceId(): String? = null
    /** The rest of the session ([SavedSession]); a store that never saved one answers `SavedSession()`. */
    fun session(): SavedSession
    fun saveSession(session: SavedSession)
}

/** Where the app is with accounts: what it shows (the usual app, Welcome, Change PIN, or the signed-in app). */
sealed interface AccountState {
    /** A relay from before accounts: the app works as it always has, with no account screens. */
    data object DeviceMode : AccountState
    /** Welcome: Create account or Sign in. [resetBy] names the admin who reset the PIN, when that is known already. */
    data class SignedOut(val resetBy: String? = null) : AccountState
    /** Signed in, but the PIN was reset ([Account.pinResetBy] by whom): Change PIN before anything else. */
    data class MustChangePin(val account: Account) : AccountState
    data class SignedIn(val account: Account) : AccountState
}

/**
 * The [count]th move into [AccountState.SignedOut] (from any cause: Sign out, a revoke, a relay that now wants accounts),
 * and whether it came from device mode (where the device's spaces and chats move to the account it signs in to).
 */
data class SignOutTransition(val count: Int, val fromDeviceMode: Boolean)

/** The relay's field rules, mirrored for instant hints (the relay remains the judge). */
object AccountRules {
    /** A username as typed: trimmed and lower-cased. */
    fun username(typed: String): String = typed.trim().lowercase()

    fun isValidUsername(username: String): Boolean =
        username.length in Limits.MIN_USERNAME_LENGTH..Limits.MAX_USERNAME_LENGTH &&
            username.all { it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '_' || it == '-' }

    /** Optional (empty is fine), up to 40 characters. */
    fun isValidDisplayName(name: String): Boolean = name.trim().length <= Limits.MAX_DISPLAY_NAME_LENGTH

    fun isValidPin(pin: String): Boolean = pin.length == Limits.PIN_LENGTH && pin.all { it in '0'..'9' }

    /** The relay's `weak_pin` rule: a valid PIN of one digit repeated, or a straight run up or down (`123456`, `654321`). */
    fun isWeakPin(pin: String): Boolean {
        if (!isValidPin(pin)) return false
        val steps = pin.zipWithNext { a, b -> b - a }
        return steps.all { it == 0 } || steps.all { it == 1 } || steps.all { it == -1 }
    }
}

/**
 * The account side of the client, shared by desktop and Android: which [RelayMode] the relay is in, whether this device
 * is signed in, and who "me" is ([selfId]). Account actions return a failed [Result] carrying the relay's
 * [RelayException] (its message is the relay's code: show it with [Messages.accountError]).
 *
 * The apps call [refresh] at start (it probes the relay's mode), pass [onEvent] the relay events (a reconnect probes
 * again; a [RelayEvent.LinkRemoved] becomes a [notices] entry) and give [onAuthError] to their [RelayClient], so a
 * refusal anywhere moves the state: Welcome rather than a can't-reach-relay loop. Queued sends are not touched here:
 * the outboxes keep what the relay refused with [needsSignIn] or as unauthorized for after signing in, and only a
 * different account signing in ([SavedSession.lastAccountId]) asks the app to drop them.
 */
class AccountController(
    private val api: () -> RelayApi?,
    private val tokenStore: TokenStore,
    private val scope: CoroutineScope,
    /** Re-keyed by person at the first sign-in ([Nicknames.keyByPeople]). */
    private val nicknames: Nicknames? = null,
    /**
     * Runs when an account other than [SavedSession.lastAccountId] signs in, before its state is shown: the app drops the
     * queued sends (ruling R-F-A1). A failure fails the sign-in here, so the previous person's sends never go out as the
     * new one.
     */
    private val onOtherAccount: () -> Unit = {},
) {
    constructor(api: RelayApi, tokenStore: TokenStore, scope: CoroutineScope, nicknames: Nicknames? = null, onOtherAccount: () -> Unit = {}) :
        this({ api }, tokenStore, scope, nicknames, onOtherAccount)

    private val lock = Any()
    /** This device's own id: what [selfId] is in device mode. */
    @Volatile private var deviceId: String? = tokenStore.deviceId()

    /** Bumped by every sign-in, sign-out and revoke: a [refresh] that started before one doesn't overwrite it. */
    @Volatile private var generation = 0

    /** The relay's accounts mode (ACCOUNTS or SERVERS) as last answered: what every account state saves. */
    @Volatile private var accountsMode: RelayMode = tokenStore.session().mode.takeIf { it.hasAccounts } ?: RelayMode.ACCOUNTS

    private val _state = MutableStateFlow(savedState())
    /**
     * Starts from the [SavedSession]: the account last signed in to, Welcome for an accounts relay without one, else
     * DeviceMode (the app behaves as today's until the relay says it has accounts). [refresh] then asks the relay.
     */
    val state: StateFlow<AccountState> = _state.asStateFlow()

    private fun savedState(): AccountState {
        val saved = tokenStore.session()
        return when {
            saved.mode == RelayMode.DEVICE -> AccountState.DeviceMode
            saved.account != null && tokenStore.token() != null -> saved.account.toState()
            else -> AccountState.SignedOut()
        }
    }

    private val _selfId = MutableStateFlow(selfOf(_state.value))
    /**
     * Who "me" is in spaces, chats, voice and presence: the account id when signed in (also while the PIN must change),
     * this device's id in device mode, null when signed out. Compare every member, author, owner and admin id with it.
     */
    val selfId: StateFlow<String?> = _selfId.asStateFlow()

    private val _serverFeatures = MutableStateFlow(featuresOf(_state.value))
    /**
     * Whether the apps show servers (categories, roles, locks, invite links, Away): a relay of protocol 3 or later
     * ([RelayMode.SERVERS]) and not device mode. Starts from the saved mode, like [state].
     */
    val serverFeatures: StateFlow<Boolean> = _serverFeatures.asStateFlow()

    private fun featuresOf(s: AccountState) = s != AccountState.DeviceMode && accountsMode.serverFeatures

    private val _friendFeatures = MutableStateFlow(friendsOf(_state.value))
    /**
     * Whether the apps show friends, DMs, group DMs and calls: a relay of protocol 4 or later ([RelayMode.FRIENDS]) and
     * not device mode. Starts from the saved mode, like [state]; below it every friend feature is hidden.
     */
    val friendFeatures: StateFlow<Boolean> = _friendFeatures.asStateFlow()

    private fun friendsOf(s: AccountState) = s != AccountState.DeviceMode && accountsMode.friendFeatures

    private val _notices = MutableStateFlow<List<String>>(emptyList())
    /** One-time notices to show (e.g. [Messages.linkRemoved]); [dismissNotice] removes one. */
    val notices: StateFlow<List<String>> = _notices.asStateFlow()
    private val shownNotices = mutableSetOf<String>()

    private fun selfOf(s: AccountState): String? = when (s) {
        AccountState.DeviceMode -> deviceId
        is AccountState.SignedOut -> null
        is AccountState.MustChangePin -> s.account.id
        is AccountState.SignedIn -> s.account.id
    }

    private val _signOuts = MutableStateFlow(SignOutTransition(0, fromDeviceMode = false))
    /**
     * Counts every move into SignedOut, so an app runs its sign-out cleanup for each one: two SignedOut states in a row
     * (signed in briefly between them) would look like one to a collector of [state].
     */
    val signOuts: StateFlow<SignOutTransition> = _signOuts.asStateFlow()

    /** Shows [s] and remembers it ([SavedSession.mode] and [SavedSession.account]; the previous token is left alone). */
    private fun set(s: AccountState) = synchronized(lock) {
        val before = _state.value
        if (s is AccountState.SignedOut && before !is AccountState.SignedOut) {
            _signOuts.value = SignOutTransition(_signOuts.value.count + 1, fromDeviceMode = before == AccountState.DeviceMode)
        }
        _state.value = s
        _selfId.value = selfOf(s)
        _serverFeatures.value = featuresOf(s)
        _friendFeatures.value = friendsOf(s)
        val saved = tokenStore.session()
        val next = when (s) {
            AccountState.DeviceMode -> saved.copy(mode = RelayMode.DEVICE, account = null)
            is AccountState.SignedOut -> saved.copy(mode = accountsMode, account = null)
            is AccountState.MustChangePin -> saved.copy(mode = accountsMode, account = s.account)
            is AccountState.SignedIn -> saved.copy(mode = accountsMode, account = s.account)
        }
        if (next != saved) tokenStore.saveSession(next)
    }

    /** [set], unless a sign-in, sign-out or revoke happened since [gen]. */
    private fun setIfStill(gen: Int, s: AccountState) = synchronized(lock) { if (gen == generation) set(s) }

    private fun Account.toState(): AccountState = if (mustChangePin) AccountState.MustChangePin(this) else AccountState.SignedIn(this)

    private fun signedInAccount(): Account? = when (val s = _state.value) {
        is AccountState.SignedIn -> s.account
        is AccountState.MustChangePin -> s.account
        else -> null
    }

    /**
     * Probes the relay's mode ([RelayApi.relayMode], keeping the saved one unless the relay itself answers) and applies
     * it ([applyMode]). Never throws for the relay's answers.
     */
    suspend fun refresh() {
        val a = api() ?: return
        applyMode(a.relayMode(tokenStore.session().mode))
    }

    /**
     * DEVICE: [AccountState.DeviceMode]. ACCOUNTS: SignedOut without a token or with one from before accounts (kept,
     * so signing in moves the device's data over), else what the relay says of the account; a revoked token is cleared.
     */
    suspend fun applyMode(mode: RelayMode) {
        val a = api() ?: return
        val gen = generation
        if (mode.hasAccounts) synchronized(lock) {
            accountsMode = mode
            _serverFeatures.value = featuresOf(_state.value)
            _friendFeatures.value = friendsOf(_state.value)
        }
        if (mode == RelayMode.DEVICE) {
            if (deviceId == null) deviceId = tokenStore.deviceId() ?: quietly { a.me().deviceId }
            setIfStill(gen, AccountState.DeviceMode)
            return
        }
        if (tokenStore.token() == null) return setIfStill(gen, AccountState.SignedOut())
        try {
            setIfStill(gen, a.account().toState())
        } catch (e: RelayException) {
            when {
                e.kind == RelayErrorKind.UNAUTHORIZED -> synchronized(lock) { if (gen == generation) revoked() }
                e.needsSignIn -> setIfStill(gen, AccountState.SignedOut())
                // Unreachable for now: keep what is shown (the saved account), the next reconnect asks again.
            }
        }
    }

    /** Creates an account and signs in; a blank [displayName] leaves it to the relay (the username). */
    suspend fun create(username: String, displayName: String?, pin: String, deviceName: String, kind: DeviceKind): Result<Unit> =
        session {
            a, previous -> a.createAccount(CreateAccountRequest(AccountRules.username(username), displayName?.trim()?.ifEmpty { null }, pin, deviceName.trim(), kind), previous)
        }

    suspend fun signIn(username: String, pin: String, deviceName: String, kind: DeviceKind): Result<Unit> =
        session { a, previous -> a.signIn(SignInRequest(AccountRules.username(username), pin, deviceName.trim(), kind), previous) }

    /**
     * Runs a create or sign-in, giving it the revoked token to send when there's no live one; on success saves the
     * session (a null token keeps the device's own), uses up the previous token and moves to the account's state.
     */
    private suspend fun session(call: suspend (RelayApi, previousToken: String?) -> SessionResponse): Result<Unit> = action { a ->
        val r = call(a, tokenStore.session().previousToken)
        // Nicknames are a convenience: a failure to re-key them must not fail a sign-in the relay already made.
        quietly { nicknames?.keyByPeople() }
        val last = tokenStore.session().lastAccountId
        if (last != null && last != r.account.id) onOtherAccount()
        synchronized(lock) {
            generation++
            tokenStore.save(r.deviceId, r.token)
            deviceId = r.deviceId
            tokenStore.session().let {
                if (it.previousToken != null || it.lastAccountId != r.account.id) tokenStore.saveSession(it.copy(previousToken = null, lastAccountId = r.account.id))
            }
            set(r.account.toState())
        }
    }

    /** [current] may be null only while the PIN must change (after a reset). */
    suspend fun changePin(current: String?, new: String): Result<Unit> = action { a ->
        a.changePin(ChangePinRequest(current?.ifEmpty { null }, new))
        synchronized(lock) { signedInAccount()?.let { set(AccountState.SignedIn(it.copy(mustChangePin = false, pinResetBy = null))) } }
    }

    suspend fun rename(name: String): Result<Unit> = action { a ->
        val account = a.renameAccount(name.trim())
        synchronized(lock) { if (signedInAccount() != null) set(account.toState()) }
    }

    /** Signs this device out on the relay (best effort: offline, it is signed out here all the same) and shows Welcome. */
    suspend fun signOut() {
        val a = api()
        if (a != null && tokenStore.token() != null) {
            quietly { a.signOutDevice(tokenStore.deviceId() ?: deviceId ?: a.me().deviceId) }
        }
        synchronized(lock) {
            generation++
            tokenStore.clear()
            tokenStore.saveSession(tokenStore.session().copy(previousToken = null, lastAccountId = null))
            set(AccountState.SignedOut())
        }
    }

    /**
     * The relay address changed: the app has forgotten the session in its store ([SavedSession] and token); this forgets
     * what is kept in memory (this device's id, the notices) and shows the saved state again (normally DeviceMode, until
     * the new relay is asked). A [refresh] or [applyMode] that started on the old relay can't overwrite it.
     */
    fun forget() = synchronized(lock) {
        generation++
        deviceId = tokenStore.deviceId()
        shownNotices.clear()
        _notices.value = emptyList()
        set(savedState())
    }

    /**
     * A refusal from the relay that ends or changes the session; [RelayClient] calls it from the one place it maps
     * errors. [AUTH_SIGN_IN_REQUIRED] shows Welcome (in device mode too: the relay updated under the app), keeping the
     * token so signing in moves this device over. [AUTH_UNAUTHORIZED] (a revoked token) moves the token to
     * [SavedSession.previousToken] (the next sign-in sends it, so this device comes back as itself) and shows Welcome;
     * device mode leaves it to the app, which registers again as it always has. [AUTH_PIN_CHANGE_REQUIRED]
     * asks for a new PIN.
     */
    fun onAuthError(code: String) {
        var reload = false
        synchronized(lock) {
            when (_state.value) {
                AccountState.DeviceMode ->
                    if (code == AUTH_SIGN_IN_REQUIRED || code == AUTH_PIN_CHANGE_REQUIRED) set(AccountState.SignedOut())
                is AccountState.SignedOut -> if (code == AUTH_UNAUTHORIZED) revoked()
                is AccountState.SignedIn, is AccountState.MustChangePin -> when (code) {
                    AUTH_UNAUTHORIZED -> revoked()
                    AUTH_SIGN_IN_REQUIRED -> set(AccountState.SignedOut())
                    AUTH_PIN_CHANGE_REQUIRED -> {
                        val account = signedInAccount()!!
                        if (!account.mustChangePin) {
                            set(AccountState.MustChangePin(account.copy(mustChangePin = true)))
                            reload = true
                        }
                    }
                }
            }
        }
        // The relay's account says who reset the PIN.
        if (reload) scope.launch {
            val account = quietly { api()?.account() } ?: return@launch
            synchronized(lock) { if (_state.value is AccountState.MustChangePin && account.mustChangePin) set(AccountState.MustChangePin(account)) }
        }
    }

    /** The token was revoked: keep it as the previous token (unless there is none to keep) and show Welcome. */
    private fun revoked() = synchronized(lock) {
        generation++
        tokenStore.token()?.let { revokedToken ->
            tokenStore.saveSession(tokenStore.session().copy(previousToken = revokedToken))
            tokenStore.clear()
        }
        set(AccountState.SignedOut())
    }

    /** A reconnect probes the relay's mode again; a removed link becomes a notice. */
    fun onEvent(event: RelayEvent) {
        when (event) {
            RelayEvent.Connected -> scope.launch { quietly { refresh() } }
            is RelayEvent.LinkRemoved -> addNotice(Messages.linkRemoved(event.name))
            else -> {}
        }
    }

    /** Each notice is shown once per run, however often the relay says it. */
    private fun addNotice(text: String) = synchronized(lock) {
        if (shownNotices.add(text)) _notices.update { it + text }
    }

    fun dismissNotice(text: String) = _notices.update { it - text }

    private suspend fun action(block: suspend (RelayApi) -> Unit): Result<Unit> {
        val a = api() ?: return Result.failure(RelayException(RelayErrorKind.NETWORK, "no relay configured"))
        return try {
            block(a)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RelayException) {
            Result.failure(e)
        } catch (e: Exception) {
            // A store that failed to save (disk full, say): reported, not thrown at the screen.
            Result.failure(e)
        }
    }

    private suspend fun <T> quietly(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}
