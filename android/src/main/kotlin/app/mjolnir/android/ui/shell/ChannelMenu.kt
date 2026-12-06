package app.mjolnir.android.ui.shell

import app.mjolnir.android.ui.ServerItem
import app.mjolnir.client.ChannelMenuTarget

/** What a long-press on [item] opens the channel menu for (the same targets as the PC's right-click); null for none. */
fun menuTarget(item: ServerItem): ChannelMenuTarget? = when (item) {
    ServerItem.PinnedHeading -> null
    is ServerItem.Heading -> ChannelMenuTarget.Category(item.category, item.empty)
    is ServerItem.Chat -> ChannelMenuTarget.Channel(item.row.chat)
    is ServerItem.Room -> ChannelMenuTarget.Room(item.room)
}
