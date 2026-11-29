package app.mjolnir.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.mjolnir.client.AccountRules
import app.mjolnir.client.Messages
import app.mjolnir.protocol.Account
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.MyDevice

/**
 * The Account card of Settings: the display name (editable, [onRename]) and the username (read-only), *Change PIN*
 * (current PIN, then the new one twice: [onChangePin] gets current and new, and calls its `onDone` with the relay's
 * refusal as a sentence, or null once the PIN changed; the form stays open with what was typed until then), *My
 * devices* with *Sign out* on each other device, and *Sign out of this device*. [message] is the last action's outcome.
 */
@Composable
fun AccountSection(
    account: Account,
    devices: List<MyDevice>,
    onRename: (String) -> Unit,
    onChangePin: (current: String, new: String, onDone: (error: String?) -> Unit) -> Unit,
    onSignOutDevice: (MyDevice) -> Unit,
    onSignOut: () -> Unit,
    message: String? = null,
    modifier: Modifier = Modifier,
) {
    var name by remember(account.displayName) { mutableStateOf(account.displayName) }
    var changing by remember { mutableStateOf(false) }
    Column(
        modifier.fillMaxWidth().background(Forge.surface, Forge.cardShape).border(1.dp, Forge.border, Forge.cardShape).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ForgeSectionLabel(Messages.ACCOUNT)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                FieldText(Messages.DISPLAY_NAME)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val trimmed = name.trim()
                    val canSave = trimmed.isNotEmpty() && trimmed != account.displayName && AccountRules.isValidDisplayName(trimmed)
                    ForgeInput(name, { name = it.take(Limits.MAX_DISPLAY_NAME_LENGTH) }, Modifier.weight(1f).testTag("display-name"), onEnter = { if (canSave) onRename(trimmed) })
                    ForgeSecondaryButton(Messages.SAVE_NAME, onClick = { onRename(trimmed) }, enabled = canSave, modifier = Modifier.testTag("display-name-save"))
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                FieldText(Messages.USERNAME)
                Text(account.username, Modifier.heightIn(min = 40.dp).padding(top = 10.dp), style = TextStyle(fontFamily = ForgeFonts.inter500, fontSize = 14.sp, color = Forge.text))
            }
        }
        if (changing) {
            ChangePinForm(onCancel = { changing = false }, onChangePin = { current, new, done -> onChangePin(current, new) { error -> done(error); if (error == null) changing = false } })
        } else {
            Row { ForgeSecondaryButton(Messages.CHANGE_PIN, onClick = { changing = true }, modifier = Modifier.testTag("change-pin-open")) }
        }
        message?.let { AccountHint(it, Forge.muted) }
        MyDevicesList(devices, onSignOutDevice)
        Row { ForgeSecondaryButton(Messages.SIGN_OUT_OF_THIS_DEVICE, onClick = onSignOut) }
    }
}

/**
 * Change PIN: the current PIN, then the new one twice; the button waits until all three are good, and while the relay
 * answers. A refusal is shown here and keeps the three PINs.
 */
@Composable
private fun ChangePinForm(onCancel: () -> Unit, onChangePin: (current: String, new: String, onDone: (String?) -> Unit) -> Unit) {
    var current by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val ready = !busy && AccountRules.isValidPin(current) && newPinReady(pin, confirm)
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        PinField(current, { current = it; error = null }, Messages.CURRENT_PIN)
        PinField(pin, { pin = it; error = null }, Messages.NEW_PIN)
        PinField(confirm, { confirm = it; error = null }, Messages.CONFIRM_PIN)
        (error ?: pinHint(pin, confirm))?.let { AccountHint(it, Forge.error) }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ForgePrimaryButton(
                Messages.CHANGE_PIN,
                onClick = {
                    if (ready) {
                        busy = true; error = null
                        onChangePin(current, pin) { refusal -> busy = false; error = refusal }
                    }
                },
                enabled = ready, modifier = Modifier.testTag("change-pin-submit"),
            )
            ForgeSecondaryButton(Messages.CANCEL, onClick = onCancel)
        }
    }
}

/**
 * *My devices*: every device signed in to this account, this one marked *This device*, the others with *Sign out*
 * (a lost phone, say). The hint says how to add one: there is no pairing on an accounts relay.
 */
@Composable
fun MyDevicesList(devices: List<MyDevice>, onSignOutDevice: (MyDevice) -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ForgeSectionLabel(Messages.MY_DEVICES)
        for (device in devices) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).forgeCard(selected = false).padding(horizontal = 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(device.name, style = TextStyle(fontFamily = ForgeFonts.inter600, fontSize = 14.sp, color = Forge.text), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val kind = when (device.kind) { DeviceKind.PHONE -> "Phone"; DeviceKind.PC -> "PC"; DeviceKind.GUEST -> "Guest" }
                    Text(if (device.current) "$kind · ${Messages.THIS_DEVICE}" else kind, style = MaterialTheme.typography.bodySmall.copy(color = Forge.muted))
                }
                if (!device.current) ForgeSecondaryButton(Messages.SIGN_OUT, onClick = { onSignOutDevice(device) }, modifier = Modifier.testTag("sign-out:${device.deviceId}"))
            }
        }
        AccountHint(Messages.MY_DEVICES_HINT, Forge.muted)
    }
}

@Composable
private fun FieldText(text: String) = Text(text, style = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 13.sp, color = Forge.text))
