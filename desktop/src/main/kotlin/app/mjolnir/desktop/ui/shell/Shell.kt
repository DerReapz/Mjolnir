package app.mjolnir.desktop.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.mjolnir.client.Messages
import app.mjolnir.desktop.MainTab
import app.mjolnir.desktop.RelayStatus
import app.mjolnir.desktop.ui.Forge
import app.mjolnir.desktop.ui.ForgeFonts
import app.mjolnir.desktop.ui.ForgeIcon
import app.mjolnir.desktop.ui.ForgePrimaryButton
import app.mjolnir.desktop.ui.ForgeSecondaryButton
import app.mjolnir.desktop.ui.STATUS_CONNECTED
import app.mjolnir.desktop.ui.VoiceActions
import app.mjolnir.desktop.ui.VoiceConnectedBar
import app.mjolnir.desktop.ui.VoiceUi

/** What fills the window right of the rail. */
sealed interface ShellArea {
    /** Send, Received, Devices, Guest room. */
    data object Send : ShellArea
    data object Settings : ShellArea
    /** Friends and DMs (protocol 4). */
    data object Home : ShellArea
    data class Server(val id: String) : ShellArea
    /** No Home (below protocol 4) and no server yet: create or join one. */
    data object NoServers : ShellArea
}

/** The area for [tab] with server [server] open on the rail (null: Home); without [friends] there is no Home. */
fun shellArea(tab: MainTab, server: String?, friends: Boolean): ShellArea = when (tab) {
    MainTab.SEND, MainTab.RECEIVED, MainTab.DEVICES, MainTab.GUEST -> ShellArea.Send
    MainTab.SETTINGS -> ShellArea.Settings
    MainTab.FRIENDS, MainTab.CHATS -> when {
        tab == MainTab.CHATS && server != null -> ShellArea.Server(server)
        friends -> ShellArea.Home
        server != null -> ShellArea.Server(server)
        else -> ShellArea.NoServers
    }
}

/** What the rail marks for [area]. */
fun railSelection(area: ShellArea): RailSelection = when (area) {
    ShellArea.Send -> RailSelection.Send
    ShellArea.Home -> RailSelection.Home
    is ShellArea.Server -> RailSelection.Server(area.id)
    ShellArea.Settings, ShellArea.NoServers -> RailSelection.None
}

private class SendNav(val tab: MainTab, val label: String, val icon: List<String>)

private val SEND_NAV = listOf(
    SendNav(MainTab.SEND, "Send", ShellIcons.send),
    SendNav(MainTab.RECEIVED, "Received", ShellIcons.received),
    SendNav(MainTab.DEVICES, "Devices", ShellIcons.devices),
    SendNav(MainTab.GUEST, "Guest room", ShellIcons.guest),
)

/**
 * The rail's Send: today's Send, Received, Devices and Guest room (with its countdown, [guestBadge]) in a left column
 * with the relay's state, the "Voice connected" bar and the user panel, and the chosen one's screen in [content].
 */
@Composable
fun SendArea(
    tab: MainTab, onTab: (MainTab) -> Unit, guestBadge: String?, relay: RelayStatus,
    profile: ProfileUi, voice: VoiceUi, voiceActions: VoiceActions, onSettings: () -> Unit,
    content: @Composable () -> Unit,
) {
    Row(Modifier.fillMaxSize().background(Forge.background)) {
        Column(Modifier.width(COLUMN_WIDTH).fillMaxHeight().background(Forge.panel)) {
            Row(
                Modifier.fillMaxWidth().height(52.dp).drawBehind { drawLine(Forge.border, Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx()) }
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) { Text(Messages.SEND_AREA, style = shellText(16, family = ForgeFonts.grotesk700), maxLines = 1) }
            Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                for (item in SEND_NAV) {
                    val on = item.tab == tab
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 40.dp).clip(Forge.rowShape).background(if (on) Forge.selected else Color.Transparent, Forge.rowShape)
                            .semantics(mergeDescendants = true) { role = Role.Tab; selected = on }.clickable { onTab(item.tab) }.padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        ForgeIcon(item.icon, if (on) Forge.accent else Forge.muted, 18.dp)
                        Text(item.label, Modifier.weight(1f), style = shellText(14, if (on) Forge.text else Forge.muted, if (on) ForgeFonts.inter600 else ForgeFonts.inter400))
                        if (item.tab == MainTab.GUEST && guestBadge != null) app.mjolnir.desktop.ui.ForgeBadge(guestBadge)
                    }
                }
                Spacer(Modifier.weight(1f))
                Row(Modifier.padding(start = 10.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val dot = when (relay) { RelayStatus.CONNECTED -> STATUS_CONNECTED; RelayStatus.NOT_SET -> Forge.error; else -> Forge.accent }
                    Box(Modifier.size(8.dp).background(dot, CircleShape))
                    Text(relay.label, style = shellText(12, Forge.muted))
                }
            }
            VoiceConnectedBar(voice, voice.activeRoom?.let { r -> voice.spaces.firstOrNull { it.id == r.spaceId }?.name }, voiceActions)
            UserPanel(profile, voice.active, onMute = voiceActions.onMute, onDeafen = voiceActions.onDeafen, onSettings = onSettings, joined = voice.active != null)
        }
        Box(Modifier.width(1.dp).fillMaxHeight().background(Forge.border))
        Box(Modifier.weight(1f).fillMaxHeight()) { content() }
    }
}

/** Settings (the user panel's gear) over the whole area right of the rail, with a way back. */
@Composable
fun SettingsArea(onClose: () -> Unit, content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize().background(Forge.background)) {
        content()
        IconButton(ShellIcons.cross, Messages.CLOSE_SETTINGS, onClick = onClose, modifier = Modifier.align(Alignment.TopEnd).padding(top = 10.dp, end = 12.dp), tint = Forge.text, iconSize = 16.dp)
    }
}

/** No server yet and no Home (below protocol 4, device mode): create or join one. */
@Composable
fun NoServersView(onCreate: () -> Unit, onJoin: () -> Unit) {
    Box(Modifier.fillMaxSize().background(Forge.background), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 420.dp).padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(Messages.NO_SERVERS_YET, style = shellText(14, Forge.muted))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ForgeSecondaryButton(Messages.JOIN_A_SERVER, onClick = onJoin)
                ForgePrimaryButton(Messages.CREATE_A_SERVER, onClick = onCreate)
            }
        }
    }
}
