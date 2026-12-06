package app.mjolnir.desktop.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.mjolnir.client.ChannelMenuItem
import app.mjolnir.client.ChannelMenuTarget
import app.mjolnir.client.Messages
import app.mjolnir.desktop.ui.Forge
import app.mjolnir.desktop.ui.ForgeFonts

/** The channel list's area (the empty space is a right-click target too), for tests. */
internal const val CHANNEL_LIST_TAG = "channel-list"
/** The click-away layer under the channel menu, for tests. */
internal const val MENU_SCRIM_TAG = "channel-menu-scrim"
/** The *New channel* link under the categories, for tests. */
internal const val NEW_CHANNEL_LINK_TAG = "new-channel-link"

/** The channel menu of one server's column: the row a right-click went to, and the menu open with where it opened. */
internal class ChannelMenuState {
    /** Set by a row as a right-click passes through it (rows see the press before the list does). */
    var pending: ChannelMenuTarget? = null
    var open by mutableStateOf<Pair<ChannelMenuTarget, Offset>?>(null)
}

/** A right-click on this row (a channel, voice channel or heading) opens the menu for [target]. */
internal fun Modifier.channelMenuTarget(state: ChannelMenuState, target: ChannelMenuTarget): Modifier = pointerInput(target) {
    awaitPointerEventScope {
        while (true) {
            val e = awaitPointerEvent(PointerEventPass.Main)
            if (e.type == PointerEventType.Press && e.buttons.isSecondaryPressed) state.pending = target
        }
    }
}

/** The list's own handler: opens the menu where the right-click was, for the row it went through (else the empty space). */
internal fun Modifier.channelMenuArea(state: ChannelMenuState): Modifier = pointerInput(state) {
    awaitPointerEventScope {
        while (true) {
            val e = awaitPointerEvent(PointerEventPass.Main)
            if (e.type == PointerEventType.Press && e.buttons.isSecondaryPressed) {
                val target = state.pending ?: ChannelMenuTarget.Empty
                state.pending = null
                state.open = target to (e.changes.firstOrNull()?.position ?: Offset.Zero)
                e.changes.forEach { it.consume() }
            }
        }
    }
}

/**
 * The channel menu at [at] (kept inside the list), over a click-away layer: [items] in order, a danger item in red.
 * Its accessible name is [Messages.CHANNEL_OPTIONS].
 */
@Composable
internal fun ChannelContextMenu(items: List<ChannelMenuItem>, at: Offset, onClose: () -> Unit, onPick: (ChannelMenuItem) -> Unit) {
    Box(
        Modifier.fillMaxSize().testTag(MENU_SCRIM_TAG)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClose)
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val e = awaitPointerEvent()
                        if (e.type == PointerEventType.Press && e.buttons.isSecondaryPressed) { e.changes.forEach { it.consume() }; onClose() }
                    }
                }
            },
    )
    Layout(content = {
        val shape = RoundedCornerShape(8.dp)
        Column(
            Modifier.widthIn(min = 180.dp, max = 232.dp).shadow(8.dp, shape).background(Forge.rail, shape).border(1.dp, Forge.border, shape).padding(6.dp)
                .semantics { contentDescription = Messages.CHANNEL_OPTIONS },
        ) {
            for (item in items) {
                Text(
                    item.label, style = shellText(13, if (item.danger) Forge.danger else Forge.text, ForgeFonts.inter400),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 32.dp).clip(RoundedCornerShape(4.dp))
                        .clickable(role = Role.Button) { onPick(item) }.padding(horizontal = 10.dp, vertical = 7.dp),
                )
            }
        }
    }, modifier = Modifier.fillMaxSize()) { measurables, constraints ->
        val menu = measurables.single().measure(constraints.copy(minWidth = 0, minHeight = 0))
        layout(constraints.maxWidth, constraints.maxHeight) {
            // Below and right of the pointer; flipped up or left where it would leave the list.
            val x = at.x.toInt().let { if (it + menu.width > constraints.maxWidth) (it - menu.width).coerceAtLeast(0) else it }
            val y = at.y.toInt().let { if (it + menu.height > constraints.maxHeight) (it - menu.height).coerceAtLeast(0) else it }
            menu.place(x, y)
        }
    }
}

/** Item 1: *New channel* under the categories; it opens the New channel dialog (Text channel | Voice channel). */
@Composable
internal fun NewChannelLink(onClick: () -> Unit) = Text(
    Messages.NEW_CHANNEL, style = shellText(13, Forge.accent, ForgeFonts.inter600),
    modifier = Modifier.fillMaxWidth().heightIn(min = 34.dp).clip(Forge.rowShape).testTag(NEW_CHANNEL_LINK_TAG)
        .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 10.dp, vertical = 8.dp),
)
