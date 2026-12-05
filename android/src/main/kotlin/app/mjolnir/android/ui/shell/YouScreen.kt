package app.mjolnir.android.ui.shell

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.mjolnir.android.ui.Forge
import app.mjolnir.android.ui.SpaceGrotesk
import app.mjolnir.client.Messages

/**
 * The You tab: the profile (avatar with its status dot, name, status line), then Account, Voice settings, Send settings,
 * Check for updates (it runs the check here; its line shows the result) and About. Each other row opens its part of
 * today's Settings ([page], shown by the caller).
 */
@Composable
fun YouScreen(profile: YouProfile, profileId: String, updateCheck: String?, onOpen: (YouItem) -> Unit, onCheckUpdates: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 20.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Avatar(profileId, profile.initials, 64.dp, dot = youDotColor(profile.dot))
            Column(Modifier.weight(1f)) {
                Text(profile.name, fontFamily = SpaceGrotesk, fontWeight = FontWeight.Bold, fontSize = 22.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (profile.status.isNotEmpty()) Text(profile.status, color = Forge.Muted, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Column(Modifier.padding(top = 12.dp)) {
            for (item in YouItem.entries) {
                val sub = if (item == YouItem.UPDATES) updateCheck else null
                val checking = item == YouItem.UPDATES && updateCheck == Messages.CHECKING_FOR_UPDATES
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 12.dp).clip(RoundedCornerShape(10.dp))
                        .clickable(enabled = !checking, role = Role.Button) { if (item == YouItem.UPDATES) onCheckUpdates() else onOpen(item) }
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                        Text(item.label, fontSize = 16.sp)
                        sub?.let { Text(it, color = Forge.Muted, fontSize = 13.sp) }
                    }
                    if (item != YouItem.UPDATES) Icon(ShellIcons.chevronRight, contentDescription = null, tint = Forge.Muted, modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}

/** You's dot colour: green online, yellow away, grey offline; none while unknown. */
internal fun youDotColor(dot: YouDot?): androidx.compose.ui.graphics.Color? = when (dot) {
    YouDot.ONLINE -> Forge.Online
    YouDot.AWAY -> Forge.Away
    YouDot.OFFLINE -> Forge.Muted
    null -> null
}
