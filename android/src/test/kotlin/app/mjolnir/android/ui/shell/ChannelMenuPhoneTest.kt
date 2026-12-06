package app.mjolnir.android.ui.shell

import app.mjolnir.android.ui.ChatRow
import app.mjolnir.android.ui.ServerItem
import app.mjolnir.android.ui.serverItems
import app.mjolnir.client.ChannelMenuItem
import app.mjolnir.client.ChannelMenuTarget
import app.mjolnir.client.channelMenu
import app.mjolnir.protocol.Category
import app.mjolnir.protocol.ChatKind
import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.Permission
import app.mjolnir.protocol.Role
import app.mjolnir.protocol.Space
import app.mjolnir.protocol.VoiceRoom
import kotlin.test.assertEquals
import org.junit.Test

/** Item 3 on the phone: a long-press opens the same menu as the PC's right-click, and the Pinned group leads the list. */
class ChannelMenuPhoneTest {
    private val ann = Peer("ann", "Ann", DeviceKind.PC)
    private val dee = Peer("dee", "Dee", DeviceKind.PHONE)
    private val tabletop = Category("t", "Tabletop", 0)
    private val general = Category("g", "General", 1)
    private val empty = Category("e", "Empty", 2)
    private val everyone = Role("r-all", "@everyone", "blue", 1, false, setOf(Permission.CREATE_INVITES), "everyone")
    private fun server(perms: Set<Permission>) = Space("s1", "Friends", "ann", listOf(ann, dee), categories = listOf(general, tabletop, empty), roles = listOf(everyone), myPermissions = perms)

    private fun chat(id: String, name: String, cat: String, pos: Int = 0) =
        ChatSummary(id, "s1", "Friends", name, "ann", 1, 1, true, null, kind = ChatKind.OPEN, categoryId = cat, position = pos)

    private val rows = listOf(chat("c1", "general", "g"), chat("c2", "campaign", "t"), chat("c3", "staff", "g", 1)).map { ChatRow(it, 0, "", null) }
    private val rooms = listOf(VoiceRoom("v1", "s1", "Lounge", "ann", categoryId = "g"), VoiceRoom("v2", "s1", "Table", "ann", categoryId = "t"))

    private fun label(i: ServerItem) = when (i) {
        is ServerItem.PinnedHeading -> "PINNED"
        is ServerItem.Heading -> i.category.name + (if (i.empty) " (empty)" else "")
        is ServerItem.Chat -> i.row.chat.id + (if (i.pinned) " *" else "")
        is ServerItem.Room -> i.room.id + (if (i.pinned) " *" else "")
    }

    @Test fun pinnedGroupFirstInPinOrderAndOutOfItsCategory() {
        val items = serverItems(server(emptySet()), rows, rooms, emptySet(), pins = listOf("v2", "c3"))
        assertEquals(listOf("PINNED", "v2 *", "c3 *", "Tabletop", "c2", "General", "c1", "v1", "Empty (empty)"), items.map(::label))
        // No pins: no Pinned heading.
        assertEquals("Tabletop", label(serverItems(server(emptySet()), rows, rooms, emptySet()).first()))
        // A category whose only item is pinned still holds it: not offered for deleting.
        val onlyPinned = serverItems(server(emptySet()), rows, rooms, emptySet(), pins = listOf("c2", "v2"))
        assertEquals(false, onlyPinned.filterIsInstance<ServerItem.Heading>().single { it.category.id == "t" }.empty)
    }

    @Test fun longPressTargetsMatchThePcs() {
        val items = serverItems(server(emptySet()), rows, rooms, emptySet(), pins = listOf("v2"))
        assertEquals(null, menuTarget(items.first { it is ServerItem.PinnedHeading }))
        assertEquals(ChannelMenuTarget.Room(rooms[1]), menuTarget(items.first { it is ServerItem.Room && it.room.id == "v2" }))
        assertEquals(ChannelMenuTarget.Channel(rows[0].chat), menuTarget(items.first { it is ServerItem.Chat && it.row.chat.id == "c1" }))
        assertEquals(ChannelMenuTarget.Category(empty, true), menuTarget(items.first { it is ServerItem.Heading && it.category.id == "e" }))
        // The same items per permission as on the PC (the shared rules).
        val dee = channelMenu(menuTarget(items.first { it is ServerItem.Chat })!!, server(setOf(Permission.CREATE_INVITES)), "dee", voiceSupported = true, pinsAvailable = true, pinned = false)
        assertEquals(listOf(ChannelMenuItem.INVITE_PEOPLE, ChannelMenuItem.PIN_TO_TOP), dee)
    }
}
