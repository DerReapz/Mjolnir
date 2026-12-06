package app.mjolnir.client

import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.Permission
import app.mjolnir.protocol.Space
import app.mjolnir.protocol.VoiceRoom

/** Where the channel column's menu (PC right-click, phone long-press) was opened. */
sealed interface ChannelMenuTarget {
    /** The list's empty space (below or between the rows). */
    data object Empty : ChannelMenuTarget
    /** A category heading; [empty] when it holds no channel or voice channel the viewer sees (Delete category is offered then). */
    data class Category(val category: app.mjolnir.protocol.Category, val empty: Boolean) : ChannelMenuTarget
    data class Channel(val chat: ChatSummary) : ChannelMenuTarget
    data class Room(val room: VoiceRoom) : ChannelMenuTarget
}

/** One item of the channel column's menu, in the order shown. */
enum class ChannelMenuItem(val label: String, val danger: Boolean = false) {
    NEW_CATEGORY(Messages.NEW_CATEGORY),
    NEW_TEXT_CHANNEL(Messages.NEW_TEXT_CHANNEL),
    NEW_VOICE_CHANNEL(Messages.NEW_VOICE_CHANNEL),
    INVITE_PEOPLE(Messages.INVITE_PEOPLE),
    PIN_TO_TOP(Messages.PIN_TO_TOP),
    UNPIN(Messages.UNPIN),
    EDIT_CHANNEL(Messages.EDIT_CHANNEL),
    EDIT_CATEGORY(Messages.EDIT_CATEGORY),
    DELETE_CATEGORY(Messages.DELETE_CATEGORY, danger = true),
}

/**
 * The menu's items at [target] for [selfId] in [space] (a relay with servers), hidden (not greyed) when not allowed:
 * the New items and Edit need Manage channels, Invite people needs Create invites, Pin to top / Unpin is everyone's on a
 * channel or voice channel ([pinsAvailable] false: an older relay without pins). Empty space shows only the New items
 * and Invite; a category heading adds Edit category and, when [ChannelMenuTarget.Category.empty], Delete category.
 */
fun channelMenu(
    target: ChannelMenuTarget, space: Space, selfId: String?, voiceSupported: Boolean, pinsAvailable: Boolean, pinned: Boolean,
): List<ChannelMenuItem> {
    val manage = Permissions.can(space, Permission.MANAGE_CHANNELS, selfId)
    val invite = Permissions.can(space, Permission.CREATE_INVITES, selfId)
    val item = target is ChannelMenuTarget.Channel || target is ChannelMenuTarget.Room
    return buildList {
        if (manage) {
            add(ChannelMenuItem.NEW_CATEGORY)
            add(ChannelMenuItem.NEW_TEXT_CHANNEL)
            if (voiceSupported) add(ChannelMenuItem.NEW_VOICE_CHANNEL)
        }
        if (invite) add(ChannelMenuItem.INVITE_PEOPLE)
        if (item && pinsAvailable) add(if (pinned) ChannelMenuItem.UNPIN else ChannelMenuItem.PIN_TO_TOP)
        if (item && manage) add(ChannelMenuItem.EDIT_CHANNEL)
        if (target is ChannelMenuTarget.Category && manage) {
            add(ChannelMenuItem.EDIT_CATEGORY)
            if (target.empty) add(ChannelMenuItem.DELETE_CATEGORY)
        }
    }
}

/** What an item of the menu opens or does, with its defaults. */
sealed interface ChannelMenuOpen {
    data object NewCategory : ChannelMenuOpen
    /** The New channel dialog on [kind], placing the channel in [categoryId] (null: the relay's first). */
    data class NewChannel(val categoryId: String?, val kind: NewChannelKind) : ChannelMenuOpen
    /** The existing Invite window (make a link, list links). */
    data object Invite : ChannelMenuOpen
    data class Pin(val itemId: String) : ChannelMenuOpen
    data class Unpin(val itemId: String) : ChannelMenuOpen
    data class EditChat(val chat: ChatSummary) : ChannelMenuOpen
    data class EditRoom(val room: VoiceRoom) : ChannelMenuOpen
    data class EditCategory(val category: app.mjolnir.protocol.Category) : ChannelMenuOpen
    /** Asks first (the existing confirmation). */
    data class DeleteCategory(val category: app.mjolnir.protocol.Category) : ChannelMenuOpen
}

/** The category a New item from [target] goes in: the heading's, the item's own, else [space]'s first. */
fun channelMenuCategory(target: ChannelMenuTarget, space: Space): String? = when (target) {
    is ChannelMenuTarget.Category -> target.category.id
    is ChannelMenuTarget.Channel -> target.chat.categoryId
    is ChannelMenuTarget.Room -> target.room.categoryId
    ChannelMenuTarget.Empty -> null
} ?: space.categories.minByOrNull { it.position }?.id

/** What choosing [item] at [target] opens (see [ChannelMenuOpen]); null for an item that makes no sense there. */
fun channelMenuOpen(item: ChannelMenuItem, target: ChannelMenuTarget, space: Space): ChannelMenuOpen? = when (item) {
    ChannelMenuItem.NEW_CATEGORY -> ChannelMenuOpen.NewCategory
    ChannelMenuItem.NEW_TEXT_CHANNEL -> ChannelMenuOpen.NewChannel(channelMenuCategory(target, space), NewChannelKind.TEXT)
    ChannelMenuItem.NEW_VOICE_CHANNEL -> ChannelMenuOpen.NewChannel(channelMenuCategory(target, space), NewChannelKind.VOICE)
    ChannelMenuItem.INVITE_PEOPLE -> ChannelMenuOpen.Invite
    ChannelMenuItem.PIN_TO_TOP -> target.itemId()?.let { ChannelMenuOpen.Pin(it) }
    ChannelMenuItem.UNPIN -> target.itemId()?.let { ChannelMenuOpen.Unpin(it) }
    ChannelMenuItem.EDIT_CHANNEL -> when (target) {
        is ChannelMenuTarget.Channel -> ChannelMenuOpen.EditChat(target.chat)
        is ChannelMenuTarget.Room -> ChannelMenuOpen.EditRoom(target.room)
        else -> null
    }
    ChannelMenuItem.EDIT_CATEGORY -> (target as? ChannelMenuTarget.Category)?.let { ChannelMenuOpen.EditCategory(it.category) }
    ChannelMenuItem.DELETE_CATEGORY -> (target as? ChannelMenuTarget.Category)?.let { ChannelMenuOpen.DeleteCategory(it.category) }
}

private fun ChannelMenuTarget.itemId(): String? = when (this) {
    is ChannelMenuTarget.Channel -> chat.id
    is ChannelMenuTarget.Room -> room.id
    else -> null
}
