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

/** Where an app keeps this device's session (its settings file). */
interface TokenStore {
    fun token(): String?
    /** Saves the session of [deviceId]; a null [token] keeps the token already saved (a device from before accounts moved over). */
    fun save(deviceId: String, token: String?)
    /** Forgets the token (revoked, or signed out): the next sign-in makes a new session. */
    fun clear()
    /** This device's id, when the app knows it (device mode: the id it registered with). */
    fun deviceId(): String? = null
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
}

/**
 * The account side of the client, shared by desktop and Android: which [RelayMode] the relay is in, whether this device
 * is signed in, and who "me" is ([selfId]). Account actions return a failed [Result] carrying the relay's
 * [RelayException] (its message is the relay's code: show it with [Messages.accountError]).
 *
 * The apps call [refresh] at start (it probes the relay's mode), pass [onEvent] the relay events (a reconnect probes
 * again; a [RelayEvent.LinkRemoved] becomes a [notices] entry) and give [onAuthError] to their [RelayClient], so a
 * refusal anywhere moves the state: Welcome rather than a can't-reach-relay loop. Queued sends are never touched here;
 * the outboxes keep what the relay refused with [needsSignIn] for after signing in.
 */
class AccountController(
    private val api: () -> RelayApi?,
    private val tokenStore: TokenStore,
    private val scope: CoroutineScope,
    /** Re-keyed by person at the first sign-in ([Nicknames.keyByPeople]). */
    private val nicknames: Nicknames? = null,
) {
    constructor(api: RelayApi, tokenStore: TokenStore, scope: CoroutineScope, nicknames: Nicknames? = null) :
        this({ api }, tokenStore, scope, nicknames)

    private val lock = Any()
    /** This device's own id: what [selfId] is in device mode. */
    @Volatile private var deviceId: String? = tokenStore.deviceId()

    private val _state = MutableStateFlow<AccountState>(AccountState.DeviceMode)
    /** DeviceMode until [refresh] has heard otherwise: the app behaves as today's until the relay says it has accounts. */
    val state: StateFlow<AccountState> = _state.asStateFlow()

    private val _selfId = MutableStateFlow(deviceId)
    /**
     * Who "me" is in spaces, chats, voice and presence: the account id when signed in (also while the PIN must change),
     * this device's id in device mode, null when signed out. Compare every member, author, owner and admin id with it.
     */
    val selfId: StateFlow<String?> = _selfId.asStateFlow()

    private val _notices = MutableStateFlow<List<String>>(emptyList())
    /** One-time notices to show (e.g. [Messages.linkRemoved]); [dismissNotice] removes one. */
    val notices: StateFlow<List<String>> = _notices.asStateFlow()
    private val shownNotices = mutableSetOf<String>()

    private fun set(s: AccountState) = synchronized(lock) {
        _state.value = s
        _selfId.value = when (s) {
            AccountState.DeviceMode -> deviceId
            is AccountState.SignedOut -> null
            is AccountState.MustChangePin -> s.account.id
            is AccountState.SignedIn -> s.account.id
        }
    }

    private fun Account.toState(): AccountState = if (mustChangePin) AccountState.MustChangePin(this) else AccountState.SignedIn(this)

    private fun signedInAccount(): Account? = when (val s = _state.value) {
        is AccountState.SignedIn -> s.account
        is AccountState.MustChangePin -> s.account
        else -> null
    }

    /** Probes the relay's mode ([RelayApi.relayMode]) and applies it ([applyMode]). Never throws for the relay's answers. */
    suspend fun refresh() {
        val a = api() ?: return
        applyMode(a.relayMode())
    }

    /**
     * DEVICE: [AccountState.DeviceMode]. ACCOUNTS: SignedOut without a token or with one from before accounts (kept,
     * so signing in moves the device's data over), else what the relay says of the account; a revoked token is cleared.
     */
    suspend fun applyMode(mode: RelayMode) {
        val a = api() ?: return
        if (mode == RelayMode.DEVICE) {
            if (deviceId == null) deviceId = tokenStore.deviceId() ?: quietly { a.me().deviceId }
            set(AccountState.DeviceMode)
            return
        }
        if (tokenStore.token() == null) return set(AccountState.SignedOut())
        try {
            set(a.account().toState())
        } catch (e: RelayException) {
            when {
                e.kind == RelayErrorKind.UNAUTHORIZED -> revoked()
                e.needsSignIn -> set(AccountState.SignedOut())
                // Unreachable for now: keep what is shown, the next reconnect asks again.
            }
        }
    }

    /** Creates an account and signs in; a blank [displayName] leaves it to the relay (the username). */
    suspend fun create(username: String, displayName: String?, pin: String, deviceName: String, kind: DeviceKind): Result<Unit> =
        session {
            it.createAccount(CreateAccountRequest(AccountRules.username(username), displayName?.trim()?.ifEmpty { null }, pin, deviceName.trim(), kind))
        }

    suspend fun signIn(username: String, pin: String, deviceName: String, kind: DeviceKind): Result<Unit> =
        session { it.signIn(SignInRequest(AccountRules.username(username), pin, deviceName.trim(), kind)) }

    /** Runs a create or sign-in: saves the session (a null token keeps the device's own) and moves to the account's state. */
    private suspend fun session(call: suspend (RelayApi) -> SessionResponse): Result<Unit> = action { a ->
        val r = call(a)
        tokenStore.save(r.deviceId, r.token)
        deviceId = r.deviceId
        nicknames?.keyByPeople()
        set(r.account.toState())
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
        tokenStore.clear()
        set(AccountState.SignedOut())
    }

    /**
     * A refusal from the relay that ends or changes the session; [RelayClient] calls it from the one place it maps
     * errors. [AUTH_SIGN_IN_REQUIRED] shows Welcome (in device mode too: the relay updated under the app), keeping the
     * token so signing in moves this device over. [AUTH_UNAUTHORIZED] (a revoked token) clears the token and shows
     * Welcome; device mode leaves it to the app, which registers again as it always has. [AUTH_PIN_CHANGE_REQUIRED]
     * asks for a new PIN.
     */
    fun onAuthError(code: String) {
        var reload = false
        synchronized(lock) {
            when (_state.value) {
                AccountState.DeviceMode ->
                    if (code == AUTH_SIGN_IN_REQUIRED || code == AUTH_PIN_CHANGE_REQUIRED) set(AccountState.SignedOut())
                is AccountState.SignedOut -> if (code == AUTH_UNAUTHORIZED) tokenStore.clear()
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

    private fun revoked() = synchronized(lock) {
        tokenStore.clear()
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
        } catch (e: RelayException) {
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
