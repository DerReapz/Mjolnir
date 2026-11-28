package app.mjolnir.android.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.mjolnir.client.Messages
import app.mjolnir.client.voice.clarity.VoiceClaritySettings
import kotlin.math.roundToInt

/**
 * The Voice section of Settings: noise removal, echo reduction (only where the phone has no echo canceller of its own),
 * and the microphone check. Everything applies at once, in a call too.
 */
@Composable
fun VoiceSettingsSection(vm: VoiceSettingsViewModel, modifier: Modifier = Modifier) {
    val ui by vm.ui.collectAsState()
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { vm.onMicPermission(it) }
    LaunchedEffect(vm) { vm.permissionRequests.collect { permission.launch(Manifest.permission.RECORD_AUDIO) } }
    DisposableEffect(vm) { onDispose { vm.stopMicrophoneCheck() } } // leaving Settings frees the microphone

    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionLabel(Messages.VOICE)
        AmountRow(
            title = Messages.NOISE_REMOVAL, auto = ui.settings.noiseAuto, label = ui.noiseLabel,
            value = ui.settings.noiseStrength, range = 0..VoiceClaritySettings.MAX_STRENGTH, pausedText = ui.noisePausedText,
            onAuto = vm::setNoiseAuto, onValue = vm::setNoiseStrength,
        )
        if (ui.showEcho) {
            AmountRow(
                title = Messages.ECHO_REDUCTION, auto = ui.settings.echoAuto, label = ui.echoLabel,
                value = ui.settings.echoAmountDb, range = 0..VoiceClaritySettings.MAX_ECHO_DB, pausedText = null,
                onAuto = vm::setEchoAuto, onValue = vm::setEchoAmount,
            )
        }
        OutlinedButton(onClick = vm::testMicrophone, enabled = ui.canTestMicrophone, shape = ButtonShape, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(Messages.TEST_MICROPHONE)
        }
        ui.micLevels?.let { (mine, others) ->
            Meter(Messages.YOUR_MICROPHONE, mine)
            Meter(Messages.WHAT_OTHERS_HEAR, others)
        }
    }
}

/** One Auto switch with the slider under it (greyed while Auto is on), or [pausedText] where the slider was. */
@Composable
private fun AmountRow(
    title: String, auto: Boolean, label: String, value: Int, range: IntRange, pausedText: String?,
    onAuto: (Boolean) -> Unit, onValue: (Int) -> Unit,
) {
    Column {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
                Text(label, color = Forge.Muted, fontSize = 13.sp)
            }
            Text(Messages.AUTO, color = Forge.Muted, fontSize = 13.sp)
            Switch(
                checked = auto, onCheckedChange = onAuto,
                modifier = Modifier.semantics { contentDescription = "$title: ${Messages.AUTO}" },
            )
        }
        if (pausedText != null) {
            Text(pausedText, color = Forge.Accent, fontSize = 13.sp)
        } else {
            Slider(
                value = value.toFloat(), onValueChange = { onValue(it.roundToInt()) }, enabled = !auto,
                valueRange = range.first.toFloat()..range.last.toFloat(),
                colors = SliderDefaults.colors(
                    thumbColor = Forge.Accent, activeTrackColor = Forge.Accent, inactiveTrackColor = Forge.Border,
                    disabledThumbColor = Forge.Muted, disabledActiveTrackColor = Forge.Border, disabledInactiveTrackColor = Forge.Border,
                ),
                modifier = Modifier.semantics { contentDescription = "$title: ${Messages.STRENGTH}" },
            )
        }
    }
}

/** A level bar for [db] dBFS (−60 and below empty, 0 full), named [label]. */
@Composable
private fun Meter(label: String, db: Float) {
    val fraction = ((db + 60f) / 60f).coerceIn(0f, 1f)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, color = Forge.Muted, fontSize = 13.sp)
        LinearProgressIndicator(
            progress = { fraction }, color = Forge.Accent, trackColor = Forge.Border,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "$label, ${db.roundToInt()} dB" },
        )
    }
}
