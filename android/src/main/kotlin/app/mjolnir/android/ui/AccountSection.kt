package app.mjolnir.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.mjolnir.client.AccountRules
import app.mjolnir.client.AccountState
import app.mjolnir.client.Messages
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.MyDevice

/**
 * The Settings Account section, while signed in: the display name (editable), the username (read-only), *Change PIN*
 * (current, new and confirm), My devices (each other device with *Sign out*) and *Sign out of this device*.
 */
@Composable
fun AccountSection(vm: AccountViewModel, modifier: Modifier = Modifier) {
    val state by vm.state.collectAsState()
    val account = (state as? AccountState.SignedIn)?.account ?: return
    val ui by vm.ui.collectAsState()
    val devices by vm.devices.collectAsState()
    LaunchedEffect(account.id) { vm.loadDevices() }
    var name by rememberSaveable(account.displayName) { mutableStateOf(account.displayName) }
    var changingPin by rememberSaveable { mutableStateOf(false) }
    var current by rememberSaveable { mutableStateOf("") }
    var pin by rememberSaveable { mutableStateOf("") }
    var confirm by rememberSaveable { mutableStateOf("") }
    // The form closes once the relay took the new PIN; a refusal keeps what was typed.
    LaunchedEffect(ui.message) { if (ui.message == PIN_CHANGED) { changingPin = false; current = ""; pin = ""; confirm = "" } }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionLabel(Messages.ACCOUNT)
        OutlinedTextField(
            shape = FieldShape, colors = forgeFieldColors(), value = name,
            onValueChange = { name = it.take(Limits.MAX_DISPLAY_NAME_LENGTH) },
            label = { Text(Messages.DISPLAY_NAME) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        )
        val trimmed = name.trim()
        if (trimmed.isNotEmpty() && trimmed != account.displayName && AccountRules.isValidDisplayName(trimmed)) {
            Button(onClick = { vm.rename(trimmed) }, enabled = !ui.busy, shape = ButtonShape) { Text(Messages.SAVE_NAME) }
        }
        Column {
            Text(Messages.USERNAME, style = MaterialTheme.typography.bodySmall, color = Forge.Muted)
            Text(account.username, style = MaterialTheme.typography.bodyLarge, color = Forge.Text)
        }
        if (!changingPin) {
            OutlinedButton(onClick = { changingPin = true; vm.dismissMessage() }, shape = ButtonShape, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.CHANGE_PIN) }
        } else {
            PinField(current, { current = it }, Messages.CURRENT_PIN)
            PinField(pin, { pin = it }, Messages.NEW_PIN)
            PinField(confirm, { confirm = it }, Messages.CONFIRM_PIN)
            pinHint(pin, confirm)?.let { AccountHint(it) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { vm.changePin(current, pin, confirm) },
                    enabled = !ui.busy && AccountRules.isValidPin(current) && newPinReady(pin, confirm), shape = ButtonShape,
                ) { Text(Messages.CHANGE_PIN) }
                TextButton(onClick = { changingPin = false; current = ""; pin = ""; confirm = "" }, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.CANCEL) }
            }
        }
        ui.error?.let { AccountHint(it) }
        ui.message?.let { AccountHint(it, Forge.Muted) }

        SectionLabel(Messages.MY_DEVICES)
        MyDevicesList(devices, onSignOutDevice = vm::signOutDevice)
        OutlinedButton(onClick = vm::signOut, shape = ButtonShape, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.SIGN_OUT_OF_THIS_DEVICE) }
    }
}

/** My devices: this phone marked *This device* (signed out with *Sign out of this device*), every other with *Sign out*. */
@Composable
fun MyDevicesList(devices: List<MyDevice>, onSignOutDevice: (MyDevice) -> Unit, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (device in devices) {
            ForgeCard {
                Column(Modifier.weight(1f)) {
                    Text(device.name, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val kind = when (device.kind) { DeviceKind.PC -> "PC"; DeviceKind.PHONE -> "Phone"; DeviceKind.GUEST -> "Guest" }
                    Text(if (device.current) "$kind · ${Messages.THIS_DEVICE}" else kind, style = MaterialTheme.typography.bodySmall, color = Forge.Muted)
                }
                if (!device.current) {
                    TextButton(onClick = { onSignOutDevice(device) }, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.SIGN_OUT) }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(Messages.MY_DEVICES_HINT, style = MaterialTheme.typography.bodySmall, color = Forge.Muted)
        }
    }
}
