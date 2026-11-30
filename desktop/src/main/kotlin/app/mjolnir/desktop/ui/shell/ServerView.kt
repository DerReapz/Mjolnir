package app.mjolnir.desktop.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.mjolnir.desktop.ui.ChatsActions
import app.mjolnir.desktop.ui.ChatsUi
import app.mjolnir.desktop.ui.Forge
import app.mjolnir.protocol.Space

/** [id]'s server as [ui] knows it: listed with its roles and categories, else named by its chats (an old relay's). */
internal fun serverOf(ui: ChatsUi, id: String): Space? =
    (ui.spaces + ui.voice.spaces).firstOrNull { it.id == id }
        ?: ui.chats.firstOrNull { it.spaceId == id && !app.mjolnir.client.isDirect(it) }?.let { Space(id, it.spaceName, "", emptyList()) }

/**
 * The server view (the DesktopServer artboard): the channel column, the conversation and the member pane, which shows
 * while [ChatsUi.showMembers] and the window is at least [WIDE_WINDOW] wide.
 */
@Composable
internal fun ServerView(server: Space, ui: ChatsUi, actions: ChatsActions, open: ServerOpeners, now: Long, conversation: @Composable () -> Unit) {
    var menu by remember(server.id) { mutableStateOf(false) }
    Row(Modifier.fillMaxSize().background(Forge.background)) {
        ChannelColumn(server, ui, actions, open, menuOpen = menu, onMenu = { menu = it })
        Box(Modifier.width(1.dp).fillMaxHeight().background(Forge.border))
        Box(Modifier.weight(1f).fillMaxHeight()) { conversation() }
        if (sidePaneShows(windowWidth(), ui.showMembers)) {
            val roomName = { id: String -> ui.voice.rooms.values.firstNotNullOfOrNull { list -> list.firstOrNull { it.id == id }?.name } }
            MemberPane(
                server, ui.presence, ui.nicknameOf, now, roomName,
                MemberOptions(server, ui.selfId, ui.servers, ui.accounts, actions.spaces, open.onSpaceDialog),
            )
        }
    }
}
