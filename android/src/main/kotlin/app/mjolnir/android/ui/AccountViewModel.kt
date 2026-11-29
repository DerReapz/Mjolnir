package app.mjolnir.android.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mjolnir.android.session.PhoneSession
import app.mjolnir.client.AccountState
import app.mjolnir.client.Messages
import app.mjolnir.client.RelayException
import app.mjolnir.client.RelayUrls
import java.io.IOException
import app.mjolnir.client.accountError
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.MyDevice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the account screens show beside the [AccountState]. */
data class AccountUi(
    /** True while an account call runs (its button is disabled). */
    val busy: Boolean = false,
    /** The last refusal as a sentence ([Messages.accountError]); null once dismissed or after a success. */
    val error: String? = null,
    /** A short result for the Settings Account section ("Saved", "PIN changed"). */
    val message: String? = null,
    /** A phone from before accounts on Welcome: its token is kept, so the upgrade banner shows and its data moves over. */
    val upgrading: Boolean = false,
    /** The relay address, shown on Welcome with *Change…*. */
    val relayUrl: String = "",
)

/** Which screen replaces the app while it can't be used: Welcome, or Change PIN after an admin's reset. */
enum class AccountGate { WELCOME, CHANGE_PIN }

/** The gate for [state]; null shows the app (device mode, or signed in). */
fun accountGate(state: AccountState): AccountGate? = when (state) {
    is AccountState.SignedOut -> AccountGate.WELCOME
    is AccountState.MustChangePin -> AccountGate.CHANGE_PIN
    AccountState.DeviceMode, is AccountState.SignedIn -> null
}

internal const val SAVED = Messages.SAVED
internal const val PIN_CHANGED = Messages.PIN_CHANGED

/**
 * The phone's account screens: Welcome (*Create account*, *Sign in*), Change PIN after a reset, and the Settings
 * Account section (display name, Change PIN, My devices, Sign out). The account itself is the session's
 * [app.mjolnir.client.AccountController]; this adds the busy flag, the refusal copy and the device list.
 */
class AccountViewModel(
    private val session: PhoneSession,
    /** Called after a new relay address was written, so the cached relay client is rebuilt. */
    private val onRelayUrlChanged: () -> Unit = {},
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val account = session.account

    val state: StateFlow<AccountState> = account.state

    /** One-time notices (a removed link). */
    val notices: StateFlow<List<String>> = account.notices

    private val _ui = MutableStateFlow(AccountUi())
    val ui: StateFlow<AccountUi> = _ui.asStateFlow()

    private val _devices = MutableStateFlow<List<MyDevice>>(emptyList())
    /** My devices, this phone first ([MyDevice.current]); filled by [loadDevices]. */
    val devices: StateFlow<List<MyDevice>> = _devices.asStateFlow()

    init {
        viewModelScope.launch { readRelayUrl() }
        viewModelScope.launch {
            account.state.collect { s ->
                val upgrading = s is AccountState.SignedOut && withContext(io) { session.tokens.token() } != null
                _ui.update { it.copy(upgrading = upgrading) }
                if (s !is AccountState.SignedIn) _devices.value = emptyList()
            }
        }
    }

    /** Creates an account and signs this phone in; a blank [displayName] leaves it to the relay (the username). */
    fun create(username: String, displayName: String?, pin: String, confirm: String) {
        if (pin != confirm) return fail(Messages.PIN_MISMATCH)
        call { account.create(username, displayName, pin, session.deviceName(), DeviceKind.PHONE) }
    }

    fun signIn(username: String, pin: String) = call { account.signIn(username, pin, session.deviceName(), DeviceKind.PHONE) }

    /** [current] is null on the Change PIN screen after a reset (the relay asks for no current PIN then). */
    fun changePin(current: String?, new: String, confirm: String) {
        if (new != confirm) return fail(Messages.PIN_MISMATCH)
        call(done = PIN_CHANGED) { account.changePin(current, new) }
    }

    fun rename(name: String) = call(done = SAVED) { account.rename(name) }

    /** Signs this phone out (best effort on the relay) and shows Welcome. */
    fun signOut() {
        viewModelScope.launch {
            val error = try {
                session.signOut()
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) { // the session couldn't be written (disk full, say): reported, not a crash
                Messages.accountError("")
            }
            _ui.update { it.copy(error = error, message = null) }
        }
    }

    /** Signs [device] out of the account; this phone itself is [signOut]. */
    fun signOutDevice(device: MyDevice) {
        if (device.current) return signOut()
        call {
            session.api.signOutDevice(device.deviceId)
            // The sign-out worked; a list that fails to reload is not a refusal (the next visit loads it).
            try { loadDevicesNow() } catch (e: CancellationException) { throw e } catch (_: RelayException) { }
            Result.success(Unit)
        }
    }

    /** Fetches My devices (Settings shows them while signed in). */
    fun loadDevices() {
        viewModelScope.launch {
            try {
                loadDevicesNow()
            } catch (e: CancellationException) {
                throw e
            } catch (e: RelayException) {
                _ui.update { it.copy(error = Messages.accountError(e)) }
            }
        }
    }

    private suspend fun loadDevicesNow() {
        _devices.value = session.api.myDevices().sortedByDescending { it.current }
    }

    /**
     * *Change…* on Welcome: a new relay address forgets this phone's session (token, account, previous token) and asks
     * the new relay its mode; an invalid address is ignored.
     */
    fun changeRelay(input: String) {
        val url = RelayUrls.normalize(input) ?: return
        viewModelScope.launch {
            try {
                session.moveToRelay(url) ?: return@launch
                onRelayUrlChanged()
                readRelayUrl()
                session.relayChanged()
            } catch (e: CancellationException) {
                throw e
            } catch (e: RelayException) {
                _ui.update { it.copy(error = Messages.accountError(e)) }
            } catch (e: IOException) {
                _ui.update { it.copy(error = "Couldn't save the setting.") }
            }
        }
    }

    private suspend fun readRelayUrl() {
        val url = try { session.relayUrl() } catch (e: IOException) { return }
        _ui.update { it.copy(relayUrl = url) }
    }

    fun dismissError() = _ui.update { it.copy(error = null) }
    fun dismissMessage() = _ui.update { it.copy(message = null) }
    fun dismissNotice(text: String) = account.dismissNotice(text)

    private fun fail(error: String) = _ui.update { it.copy(error = error, message = null) }

    /** Runs one account call at a time; its refusal becomes [AccountUi.error], its success [done] (if any). */
    private fun call(done: String? = null, block: suspend () -> Result<Unit>) {
        if (_ui.value.busy) return
        _ui.update { it.copy(busy = true, error = null, message = null) }
        viewModelScope.launch {
            val result = try {
                withContext(io) { block() } // the session is saved to the config file: off the main thread
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            val error = result.exceptionOrNull()?.let { e -> if (e is RelayException) Messages.accountError(e) else Messages.accountError("") }
            _ui.update { it.copy(busy = false, error = error, message = if (error == null) done else null) }
        }
    }
}
