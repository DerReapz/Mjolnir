package app.mjolnir.android.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.mjolnir.android.ui.Forge

/**
 * The Send tab: today's Send screen with its neighbours one tap away (Received, Devices, Guest room), the screens
 * themselves unchanged. [guestOpen] marks the Guest room chip while a room is open.
 */
@Composable
fun SendTab(section: SendSection, onSection: (SendSection) -> Unit, modifier: Modifier = Modifier, guestOpen: Boolean = false, content: @Composable (SendSection) -> Unit) {
    Column(modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 12.dp).selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (s in SendSection.entries) {
                val on = s == section
                Box(
                    Modifier.heightIn(min = 44.dp).clip(RoundedCornerShape(22.dp)).background(if (on) Forge.Accent else Forge.Selected)
                        .selectable(on, role = Role.Tab) { onSection(s) }.padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (s == SendSection.GUEST && guestOpen) "${s.label} ●" else s.label,
                        color = if (on) Forge.OnAccent else Forge.Text, fontSize = 14.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1,
                    )
                }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) { content(section) }
    }
}
