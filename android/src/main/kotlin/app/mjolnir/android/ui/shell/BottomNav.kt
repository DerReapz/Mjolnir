package app.mjolnir.android.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.mjolnir.android.ui.Forge

/**
 * The bottom navigation per the artboards: Servers, Messages, Send, You (You is the profile's avatar with its status dot).
 * [badges] are red counts by tab (unread in servers; unread DMs + friend requests on Messages).
 */
@Composable
fun BottomNav(
    tabs: List<PhoneTab>, current: PhoneTab, onSelect: (PhoneTab) -> Unit, you: YouProfile, youId: String,
    modifier: Modifier = Modifier, badges: Map<PhoneTab, Int> = emptyMap(),
) {
    Row(
        modifier.fillMaxWidth().background(Forge.Column)
            .drawBehind { drawLine(Forge.Border, Offset.Zero, Offset(size.width, 0f), 1.dp.toPx()) }
            .navigationBarsPadding().padding(top = 6.dp, bottom = 8.dp).selectableGroup(),
    ) {
        for (tab in tabs) {
            val active = tab == current
            val color = if (active) Forge.Accent else Forge.Muted
            val badge = badges[tab] ?: 0
            Column(
                Modifier.weight(1f).heightIn(min = 52.dp)
                    .selectable(active, role = Role.Tab) { onSelect(tab) }
                    .semantics(mergeDescendants = true) { if (badge > 0) contentDescription = "${tab.label}, $badge unread" },
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
            ) {
                Box {
                    when (tab) {
                        PhoneTab.YOU -> Avatar(youId, you.initials, 24.dp, dot = youDotColor(you.dot), ring = Forge.Column)
                        else -> Icon(
                            when (tab) { PhoneTab.SERVERS -> ShellIcons.servers; PhoneTab.MESSAGES -> ShellIcons.chat; else -> ShellIcons.send },
                            contentDescription = null, tint = color, modifier = Modifier.size(22.dp),
                        )
                    }
                    if (badge > 0) CountBadge(badge, Modifier.align(Alignment.TopEnd).offset(10.dp, (-6).dp), ring = Forge.Column)
                }
                Text(tab.label, color = color, fontSize = 12.sp, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1)
            }
        }
    }
}
