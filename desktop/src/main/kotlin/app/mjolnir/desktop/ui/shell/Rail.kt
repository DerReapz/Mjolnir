package app.mjolnir.desktop.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.mjolnir.client.Messages
import app.mjolnir.desktop.ui.Forge
import app.mjolnir.desktop.ui.ForgeFonts
import app.mjolnir.desktop.ui.ForgeIcon

/** What the rail marks as open. */
sealed interface RailSelection {
    data object Home : RailSelection
    data class Server(val id: String) : RailSelection
    data object Send : RailSelection
    /** Settings: nothing on the rail is marked. */
    data object None : RailSelection
}

/** A server's rail icon: its name (initials shown) and its unread count. */
data class RailServer(val id: String, val name: String, val unread: Int = 0)

val RAIL_WIDTH = 72.dp

/**
 * The server rail (the DesktopServer and DesktopHome artboards): Home (chat bubble, with [homeBadge]: unread DMs plus
 * friend requests) only with [home] (protocol 4), a divider, one round icon per server (initials, unread count, a left
 * pill: tall for the open one, short for one with unread), then "+" (Add or join a server), and Send at the bottom.
 */
@Composable
fun Rail(
    home: Boolean, homeBadge: Int, servers: List<RailServer>, selected: RailSelection,
    onHome: () -> Unit, onServer: (String) -> Unit, onAdd: () -> Unit, onSend: () -> Unit,
    /** The Guest room's countdown while one is open, shown on Send. */
    sendBadge: String? = null,
) {
    Column(
        Modifier.width(RAIL_WIDTH).fillMaxHeight().background(Forge.rail).padding(vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (home) {
                val on = selected == RailSelection.Home
                // Home's count hides while Home is open: its column shows each request and unread DM.
                RailIcon(
                    label = Messages.HOME_RAIL, selected = on, unread = if (on) 0 else homeBadge, onClick = onHome,
                    fill = if (on) Forge.accent else Forge.surface, round = false, pill = false,
                ) { ForgeIcon(ShellIcons.chat, if (on) Forge.onAccent else Forge.text, 22.dp) }
                Box(Modifier.width(32.dp).height(2.dp).background(Forge.border, RoundedCornerShape(1.dp)))
            }
            for (server in servers) {
                val on = selected == RailSelection.Server(server.id)
                val (fill, ink) = avatarColors(server.id)
                RailIcon(
                    label = Messages.railServer(server.name, server.unread), selected = on, unread = server.unread,
                    onClick = { onServer(server.id) }, fill = if (on) Forge.accent else fill, round = !on,
                ) { Text(initials(server.name, oneWord = 1), style = shellText(15, if (on) Forge.onAccent else ink, ForgeFonts.grotesk700), maxLines = 1) }
            }
            Box(
                Modifier.size(48.dp).clip(CircleShape).background(Forge.surface, CircleShape).border(1.dp, Forge.dashed, CircleShape)
                    .semantics { contentDescription = Messages.ADD_OR_JOIN_A_SERVER; role = Role.Button }.clickable(onClick = onAdd),
                contentAlignment = Alignment.Center,
            ) { ForgeIcon(ShellIcons.plus, Forge.online, 20.dp) }
        }
        Spacer(Modifier.height(10.dp))
        val sendOn = selected == RailSelection.Send
        RailIcon(
            label = Messages.SEND_TO_MY_DEVICES, selected = sendOn, unread = 0, onClick = onSend,
            fill = if (sendOn) Forge.accent else Forge.surface, round = !sendOn, badgeText = sendBadge,
        ) { ForgeIcon(ShellIcons.send, if (sendOn) Forge.onAccent else Forge.muted, 20.dp) }
    }
}

/** One 48 px rail button: rounded square when [selected] (or [round] false), a circle otherwise; pill on the left. */
@Composable
private fun RailIcon(
    label: String, selected: Boolean, unread: Int, onClick: () -> Unit, fill: Color, round: Boolean,
    badgeText: String? = null, pill: Boolean = true, content: @Composable () -> Unit,
) {
    val shape = if (round) CircleShape else RoundedCornerShape(if (selected) 14.dp else 16.dp)
    Box(Modifier.width(RAIL_WIDTH).height(48.dp), contentAlignment = Alignment.Center) {
        // The pill: tall beside the open one, short beside one with something unread.
        if (selected || (pill && unread > 0)) Box(
            Modifier.align(Alignment.CenterStart).width(4.dp).height(if (selected) 36.dp else 8.dp)
                .background(Forge.text, RoundedCornerShape(topEnd = 4.dp, bottomEnd = 4.dp)),
        )
        Box(
            Modifier.size(48.dp).clip(shape).background(fill, shape)
                .semantics(mergeDescendants = true) { contentDescription = label; role = Role.Button; this.selected = selected }
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) { content() }
        if (unread > 0) UnreadBadge(unread, Modifier.align(Alignment.Center).offset(17.dp, 17.dp), ring = Forge.rail)
        else if (badgeText != null) Box(Modifier.align(Alignment.Center).offset(14.dp, 18.dp)) {
            Text(
                badgeText, style = shellText(10, Forge.onAccent, ForgeFonts.inter600), maxLines = 1,
                modifier = Modifier.background(Forge.accent, RoundedCornerShape(6.dp)).padding(horizontal = 4.dp),
            )
        }
    }
}
