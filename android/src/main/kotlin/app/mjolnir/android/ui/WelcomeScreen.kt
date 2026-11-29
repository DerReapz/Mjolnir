package app.mjolnir.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.mjolnir.client.AccountRules
import app.mjolnir.client.AccountState
import app.mjolnir.client.Messages
import app.mjolnir.client.RelayUrls
import app.mjolnir.client.accountError
import app.mjolnir.protocol.Account
import app.mjolnir.protocol.Limits

/** The digits of [typed] (a paste keeps its digits), at most six. */
internal fun pinDigits(typed: String): String = typed.filter { it in '0'..'9' }.take(Limits.PIN_LENGTH)

/** The hint under a new PIN and its confirmation, or null: an obvious PIN, then two complete PINs that differ. */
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

/** A PIN as six digit boxes showing dots; the numeric keypad opens on a tap (`NumberPassword`). */
@Composable
fun PinField(value: String, onChange: (String) -> Unit, label: String, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = Forge.Muted)
        BasicTextField(
            value = value,
            onValueChange = { onChange(pinDigits(it)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
            modifier = Modifier.semantics { contentDescription = label },
            decorationBox = { inner ->
                Box {
                    // The real field stays (for the cursor and the keyboard) but draws nothing.
                    Box(Modifier.size(1.dp)) { inner() }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (i in 0 until Limits.PIN_LENGTH) {
                            val filled = i < value.length
                            val current = i == value.length
                            Box(
                                Modifier.size(44.dp).background(Forge.Surface, RoundedCornerShape(10.dp))
                                    .border(1.dp, if (current) Forge.Accent else Forge.Border, RoundedCornerShape(10.dp)),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (filled) Box(Modifier.size(10.dp).background(Forge.Text, RoundedCornerShape(5.dp)))
                            }
                        }
                    }
                }
            },
        )
    }
}

@Composable
internal fun AccountHint(text: String, color: Color = Forge.Error) {
    Text(text, color = color, style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun AccountPage(content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxSize().background(Forge.Background).statusBarsPadding().imePadding()
            .verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) { content() }
}

/**
 * Welcome, shown instead of the app while this phone isn't signed in to an accounts relay: *Create account*
 * (username, optional display name, PIN twice) or *Sign in* (username and PIN), and the relay address with *Change…*.
 * [AccountUi.upgrading] (a phone from before accounts, whose data moves over) shows the upgrade banner.
 */
@Composable
fun WelcomeScreen(vm: AccountViewModel) {
    val state by vm.state.collectAsState()
    val ui by vm.ui.collectAsState()
    var creating by rememberSaveable { mutableStateOf(true) }
    var username by rememberSaveable { mutableStateOf("") }
    var displayName by rememberSaveable { mutableStateOf("") }
    var pin by rememberSaveable { mutableStateOf("") }
    var confirm by rememberSaveable { mutableStateOf("") }
    var changingRelay by rememberSaveable { mutableStateOf(false) }
    val relayUrl = ui.relayUrl
    val ready = !ui.busy && AccountRules.isValidUsername(username) &&
        if (creating) newPinReady(pin, confirm) && AccountRules.isValidDisplayName(displayName) else AccountRules.isValidPin(pin)

    AccountPage {
        Text(Messages.WELCOME, style = MaterialTheme.typography.headlineMedium, color = Forge.Text)
        if (ui.upgrading) AccountHint(Messages.ACCOUNTS_AVAILABLE, Forge.Accent)
        (state as? AccountState.SignedOut)?.resetBy?.let { AccountHint(Messages.pinResetBy(it), Forge.Accent) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ModeTab(Messages.CREATE_ACCOUNT, creating) { creating = true; pin = ""; confirm = ""; vm.dismissError() }
            ModeTab(Messages.SIGN_IN, !creating) { creating = false; pin = ""; confirm = ""; vm.dismissError() }
        }
        OutlinedTextField(
            shape = FieldShape, colors = forgeFieldColors(), value = username,
            onValueChange = { username = AccountRules.username(it).take(Limits.MAX_USERNAME_LENGTH) },
            label = { Text(Messages.USERNAME) }, singleLine = true, isError = usernameHint(username) != null,
            supportingText = usernameHint(username)?.let { { Text(it) } },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
            modifier = Modifier.fillMaxWidth(),
        )
        if (creating) OutlinedTextField(
            shape = FieldShape, colors = forgeFieldColors(), value = displayName,
            onValueChange = { displayName = it.take(Limits.MAX_DISPLAY_NAME_LENGTH) },
            label = { Text(Messages.DISPLAY_NAME_OPTIONAL) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        )
        PinField(pin, { pin = it }, Messages.PIN)
        if (creating) PinField(confirm, { confirm = it }, Messages.CONFIRM_PIN)
        (if (creating) pinHint(pin, confirm) else null)?.let { AccountHint(it) }
        ui.error?.let { AccountHint(it) }
        Button(
            onClick = { if (creating) vm.create(username, displayName.trim().ifEmpty { null }, pin, confirm) else vm.signIn(username, pin) },
            enabled = ready, shape = ButtonShape, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text(if (creating) Messages.CREATE_ACCOUNT else Messages.SIGN_IN) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(Messages.relayLine(relayUrl), Modifier.weight(1f), color = Forge.Muted, fontSize = 12.sp, maxLines = 1)
            TextButton(onClick = { changingRelay = true }, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.CHANGE_RELAY) }
        }
    }
    if (changingRelay) RelayAddressDialog(relayUrl, onSave = { vm.changeRelay(it); changingRelay = false }, onCancel = { changingRelay = false })
}

/** Must change PIN, shown instead of the app after a space admin reset this account's PIN: the notice, then a new PIN twice. */
@Composable
fun MustChangePinScreen(vm: AccountViewModel, account: Account) {
    val ui by vm.ui.collectAsState()
    var pin by rememberSaveable { mutableStateOf("") }
    var confirm by rememberSaveable { mutableStateOf("") }
    val ready = !ui.busy && newPinReady(pin, confirm)
    AccountPage {
        Text(Messages.CHANGE_PIN, style = MaterialTheme.typography.headlineMedium, color = Forge.Text)
        account.pinResetBy?.let { AccountHint(Messages.pinResetBy(it), Forge.Accent) }
        PinField(pin, { pin = it }, Messages.NEW_PIN)
        PinField(confirm, { confirm = it }, Messages.CONFIRM_PIN)
        pinHint(pin, confirm)?.let { AccountHint(it) }
        ui.error?.let { AccountHint(it) }
        Button(onClick = { vm.changePin(null, pin, confirm) }, enabled = ready, shape = ButtonShape, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(Messages.CHANGE_PIN)
        }
        TextButton(onClick = vm::signOut, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.SIGN_OUT) }
    }
}

@Composable
private fun ModeTab(label: String, selected: Boolean, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(label, color = if (selected) Forge.Accent else Forge.Muted, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
    }
}

/** *Change…* on Welcome: a new relay address (https), applied on Save. */
@Composable
private fun RelayAddressDialog(current: String, onSave: (String) -> Unit, onCancel: () -> Unit) {
    var text by rememberSaveable { mutableStateOf(current) }
    val normalized = RelayUrls.normalize(text)
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(Messages.RELAY_ADDRESS) },
        text = {
            OutlinedTextField(
                shape = FieldShape, colors = forgeFieldColors(), value = text, onValueChange = { text = it },
                placeholder = { Text("https://") }, singleLine = true, isError = normalized == null && text.isNotBlank(),
                supportingText = if (normalized == null && text.isNotBlank()) ({ Text("Use an https:// address") }) else null,
            )
        },
        confirmButton = { TextButton(onClick = { normalized?.let(onSave) }, enabled = normalized != null) { Text(Messages.SAVE) } },
        dismissButton = { TextButton(onClick = onCancel) { Text(Messages.CANCEL) } },
    )
}

/** Closeable one-time account notices (a removed link), shown above the screens. */
@Composable
fun AccountNotices(notices: List<String>, onDismiss: (String) -> Unit) {
    for (text in notices) {
        Row(
            Modifier.fillMaxWidth().background(Forge.Surface).padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text, Modifier.weight(1f), color = Forge.Text, style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = { onDismiss(text) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Close") }
        }
    }
}
