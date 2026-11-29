package app.mjolnir.desktop.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.mjolnir.client.AccountRules
import app.mjolnir.client.AccountState
import app.mjolnir.client.Messages
import app.mjolnir.client.RelayUrls
import app.mjolnir.client.accountError
import app.mjolnir.desktop.USE_HTTPS
import app.mjolnir.protocol.Account
import app.mjolnir.protocol.Limits

/** The hint under a PIN and its confirmation, or null: an obvious PIN, then two complete PINs that differ. */
internal fun pinHint(pin: String, confirm: String?): String? = when {
    AccountRules.isWeakPin(pin) -> Messages.accountError("weak_pin")
    confirm != null && confirm.length == Limits.PIN_LENGTH && pin.length == Limits.PIN_LENGTH && confirm != pin -> Messages.PIN_MISMATCH
    else -> null
}

/** A new PIN that may be sent: six digits, not obvious, typed the same twice. */
internal fun newPinReady(pin: String, confirm: String): Boolean =
    AccountRules.isValidPin(pin) && !AccountRules.isWeakPin(pin) && confirm == pin

/** The username field's hint, or null: characters the relay refuses (the length waits for the button). */
internal fun usernameHint(username: String): String? =
    if (username.isNotEmpty() && !username.all { it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '_' || it == '-' }) Messages.accountError("invalid_name") else null

/**
 * Welcome, shown instead of the app while this PC isn't signed in to an accounts relay: *Create account* (username,
 * optional display name, PIN twice) or *Sign in* (username and PIN), and the relay address with *Change…*.
 * [error] is the last refusal as a sentence; [busy] while a call runs; [upgrading] for a device from before accounts
 * (its data moves over), which shows the upgrade banner. A reset PIN ([AccountState.SignedOut.resetBy]) is announced.
 */
@Composable
fun WelcomeScreen(
    state: AccountState,
    relayUrl: String,
    onCreate: (String, String?, String) -> Unit,
    onSignIn: (String, String) -> Unit,
    onChangeRelay: () -> Unit,
    error: String? = null,
    busy: Boolean = false,
    upgrading: Boolean = false,
) {
    var creating by remember { mutableStateOf(true) }
    var username by remember { mutableStateOf("") }
    var displayName by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    val validName = AccountRules.isValidUsername(username)
    val ready = !busy && validName && if (creating) newPinReady(pin, confirm) && AccountRules.isValidDisplayName(displayName) else AccountRules.isValidPin(pin)
    fun submit() {
        if (!ready) return
        if (creating) onCreate(username, displayName.trim().ifEmpty { null }, pin) else onSignIn(username, pin)
    }

    AccountPage {
        Text(Messages.WELCOME, style = MaterialTheme.typography.headlineMedium.copy(color = Forge.text))
        if (upgrading) AccountNotice(Messages.ACCOUNTS_AVAILABLE, Forge.accent)
        (state as? AccountState.SignedOut)?.resetBy?.let { AccountNotice(Messages.pinResetBy(it), Forge.accent) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ModeTab(Messages.CREATE_ACCOUNT, creating, "mode-create") { creating = true; pin = ""; confirm = "" }
            ModeTab(Messages.SIGN_IN, !creating, "mode-signin") { creating = false; pin = ""; confirm = "" }
        }
        Label(Messages.USERNAME)
        ForgeInput(
            username, { username = AccountRules.username(it).take(Limits.MAX_USERNAME_LENGTH) },
            Modifier.fillMaxWidth().testTag("username"), isError = usernameHint(username) != null, onEnter = ::submit,
        )
        usernameHint(username)?.let { AccountHint(it, Forge.error) }
        if (creating) {
            Label(Messages.DISPLAY_NAME_OPTIONAL)
            ForgeInput(displayName, { displayName = it.take(Limits.MAX_DISPLAY_NAME_LENGTH) }, Modifier.fillMaxWidth().testTag("display-name"), placeholder = username, onEnter = ::submit)
        }
        PinField(pin, { pin = it }, Messages.PIN)
        if (creating) PinField(confirm, { confirm = it }, Messages.CONFIRM_PIN)
        (if (creating) pinHint(pin, confirm) else null)?.let { AccountHint(it, Forge.error) }
        error?.let { AccountHint(it, Forge.error) }
        ForgePrimaryButton(if (creating) Messages.CREATE_ACCOUNT else Messages.SIGN_IN, onClick = ::submit, enabled = ready, big = true, modifier = Modifier.fillMaxWidth().testTag("welcome-submit"))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(Messages.relayLine(relayUrl), Modifier.weight(1f), style = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 12.sp, color = Forge.muted), maxLines = 1)
            ForgeTextButton(Messages.CHANGE_RELAY, onClick = onChangeRelay, modifier = Modifier.testTag("change-relay"))
        }
    }
}

/**
 * Must change PIN, shown instead of the app after a space admin reset this account's PIN: the notice naming the admin,
 * then a new PIN twice. [onSignOut] goes back to Welcome.
 */
@Composable
fun MustChangePinScreen(account: Account, onChangePin: (String) -> Unit, error: String? = null, busy: Boolean = false, onSignOut: () -> Unit = {}) {
    var pin by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    val ready = !busy && newPinReady(pin, confirm)
    AccountPage {
        Text(Messages.CHANGE_PIN, style = MaterialTheme.typography.headlineMedium.copy(color = Forge.text))
        account.pinResetBy?.let { AccountNotice(Messages.pinResetBy(it), Forge.accent) }
        PinField(pin, { pin = it }, Messages.NEW_PIN)
        PinField(confirm, { confirm = it }, Messages.CONFIRM_PIN)
        pinHint(pin, confirm)?.let { AccountHint(it, Forge.error) }
        error?.let { AccountHint(it, Forge.error) }
        ForgePrimaryButton(Messages.CHANGE_PIN, onClick = { if (ready) onChangePin(pin) }, enabled = ready, big = true, modifier = Modifier.fillMaxWidth().testTag("change-pin-submit"))
        ForgeTextButton(Messages.SIGN_OUT, muted = true, onClick = onSignOut)
    }
}

/** *Change…* on Welcome: a new relay address (https), applied on Save. */
@Composable
fun RelayAddressDialog(current: String, onSave: (String) -> Unit, onCancel: () -> Unit) {
    var text by remember { mutableStateOf(current) }
    val normalized = RelayUrls.normalize(text)
    ForgeModal(onDismiss = onCancel) {
        Text(Messages.RELAY_ADDRESS, style = MaterialTheme.typography.titleMedium)
        ForgeInput(text, { text = it }, Modifier.fillMaxWidth(), placeholder = "https://", isError = normalized == null && text.isNotBlank(), onEnter = { normalized?.let(onSave) })
        if (normalized == null && text.isNotBlank()) AccountHint(USE_HTTPS, Forge.error)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
            ForgeSecondaryButton(Messages.CANCEL, onClick = onCancel)
            ForgePrimaryButton(Messages.SAVE, enabled = normalized != null, onClick = { normalized?.let(onSave) })
        }
    }
}

/** The centred card the account screens share, with the hammer above it. */
@Composable
private fun AccountPage(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize().background(Forge.background).verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.padding(vertical = 40.dp, horizontal = 24.dp).widthIn(max = 420.dp).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Image(forgeHammer(), contentDescription = null, modifier = Modifier.size(40.dp))
            Column(
                Modifier.fillMaxWidth().background(Forge.surface, Forge.cardShape).border(1.dp, Forge.border, Forge.cardShape).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) { content() }
        }
    }
}

@Composable
private fun ModeTab(text: String, active: Boolean, tag: String, onClick: () -> Unit) {
    Box(
        Modifier.heightIn(min = 36.dp).background(if (active) Forge.accentGlow else Color.Transparent, Forge.buttonShape)
            .border(1.dp, if (active) Forge.accent else Forge.border, Forge.buttonShape)
            .clickable(onClick = onClick).padding(horizontal = 14.dp).testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = TextStyle(fontFamily = ForgeFonts.inter600, fontSize = 13.sp, color = if (active) Forge.accent else Forge.muted))
    }
}

@Composable
private fun Label(text: String) = Text(text, style = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 13.sp, color = Forge.text))

@Composable
internal fun AccountHint(text: String, color: Color) = Text(text, style = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 12.sp, color = color))

@Composable
internal fun AccountNotice(text: String, color: Color) =
    Text(text, Modifier.fillMaxWidth().background(Forge.panel, Forge.inputShape).padding(10.dp), style = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 13.sp, color = color))
