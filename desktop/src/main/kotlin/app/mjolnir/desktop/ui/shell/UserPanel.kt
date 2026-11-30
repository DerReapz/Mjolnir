package app.mjolnir.desktop.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.mjolnir.client.Messages
import app.mjolnir.client.voice.ActiveVoice
import app.mjolnir.desktop.RelayStatus
import app.mjolnir.desktop.ui.Forge
import app.mjolnir.desktop.ui.ForgeFonts

/** Who is signed in here, for the user panel: [id] picks the avatar colours, [name] is shown. */
data class ProfileUi(val id: String = "", val name: String = "", val relay: RelayStatus = RelayStatus.CONNECTED)

/** The user panel's second line: the relay's state while it isn't connected, else `In voice: {room}`, else Online. */
internal fun panelStatus(profile: ProfileUi, voice: ActiveVoice?): String = when {
    profile.relay != RelayStatus.CONNECTED -> profile.relay.label
    voice != null -> Messages.inVoice(voice.roomName)
    else -> Messages.ONLINE
}

/** The status dot: green connected, amber while connecting, red with no relay. */
private fun panelDot(relay: RelayStatus): Color = when (relay) {
    RelayStatus.CONNECTED -> Forge.online
    RelayStatus.CONNECTING -> Forge.accent
    RelayStatus.NOT_SET -> Forge.danger
}

/**
 * The user panel at the bottom of the left column: avatar with status dot, name, status line, then mic (mute), headphones
 * (deafen) and the gear (Settings). Mute and deafen act on the voice room this PC is in, so they are dimmed outside one.
 * [joined] squares the top corners under the "Voice connected" bar.
 */
@Composable
fun UserPanel(
    profile: ProfileUi, voice: ActiveVoice?, onMute: (Boolean) -> Unit, onDeafen: (Boolean) -> Unit, onSettings: () -> Unit,
    joined: Boolean = false,
) {
    val shape = if (joined) RoundedCornerShape(bottomStart = 10.dp, bottomEnd = 10.dp) else RoundedCornerShape(10.dp)
    Row(
        Modifier.padding(start = 8.dp, end = 8.dp, bottom = 8.dp).fillMaxWidth().background(Forge.surface, shape).border(1.dp, Forge.border, shape)
            .padding(start = 8.dp, end = 0.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        Avatar(profile.id, profile.name, 32.dp, dot = panelDot(profile.relay), ring = Forge.surface)
        Column(Modifier.weight(1f).padding(start = 8.dp)) {
            Text(profile.name, style = shellText(13, family = ForgeFonts.inter600), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(panelStatus(profile, voice), style = shellText(12, Forge.muted), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        val inVoice = voice != null
        val muted = voice?.muted == true
        val deafened = voice?.deafened == true
        IconButton(
            if (muted) ShellIcons.micOff else ShellIcons.mic, if (muted) Messages.UNMUTE_MICROPHONE else Messages.MUTE_MICROPHONE,
            onClick = { onMute(!muted) }, tint = if (muted) Forge.danger else Forge.muted, width = 32.dp, iconSize = 17.dp, enabled = inVoice,
        )
        IconButton(
            if (deafened) ShellIcons.headphonesOff else ShellIcons.headphones, if (deafened) Messages.UNDEAFEN else Messages.DEAFEN,
            onClick = { onDeafen(!deafened) }, tint = if (deafened) Forge.danger else Forge.muted, width = 32.dp, iconSize = 17.dp, enabled = inVoice,
        )
        IconButton(ShellIcons.gear, Messages.SETTINGS, onClick = onSettings, width = 32.dp, iconSize = 17.dp)
    }
}
