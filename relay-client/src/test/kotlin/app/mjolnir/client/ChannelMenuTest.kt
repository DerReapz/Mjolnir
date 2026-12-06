package app.mjolnir.client

import app.mjolnir.protocol.Category
import app.mjolnir.protocol.ChatKind
import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.Permission
import app.mjolnir.protocol.Role
import app.mjolnir.protocol.Space
import app.mjolnir.protocol.VoiceRoom
import kotlin.test.Test
import kotlin.test.assertEquals

class ChannelMenuTest {
    private val ann = Peer("ann", "Ann", DeviceKind.PC)
    private val dee = Peer("dee", "Dee", DeviceKind.PC)
    private val tabletop = Category("t", "Tabletop", 0)
    private val general = Category("g", "General", 1)
    private val everyone = Role("r-every", "@everyone", "amber", 9, false, emptySet(), builtIn = BUILT_IN_EVERYONE)

    private fun server(perms: Set<Permission>, admin: String = "ann") = Space(
        "s1", "Friends", admin, listOf(ann, dee), categories = listOf(general, tabletop),
        roles = listOf(everyone), myPermissions = perms,
    )

    private val chat = ChatSummary("c1", "s1", "Friends", "general", "ann", 1, 1, true, null, kind = ChatKind.OPEN, categoryId = "g")
    private val room = VoiceRoom("v1", "s1", "Lounge", "ann", categoryId = "t")

    private fun menu(
        target: ChannelMenuTarget, perms: Set<Permission>, self: String = "dee", voice: Boolean = true, pins: Boolean = true, pinned: Boolean = false,
    ) = channelMenu(target, server(perms), self, voiceSupported = voice, pinsAvailable = pins, pinned = pinned)

    @Test fun memberWithoutPermissionsGetsOnlyPinOnItems() {
        assertEquals(listOf(ChannelMenuItem.PIN_TO_TOP), menu(ChannelMenuTarget.Channel(chat), emptySet()))
        assertEquals(listOf(ChannelMenuItem.UNPIN), menu(ChannelMenuTarget.Room(room), emptySet(), pinned = true))
        // Nothing at all on a header or empty space: the menu doesn't open.
        assertEquals(emptyList(), menu(ChannelMenuTarget.Category(tabletop, empty = true), emptySet()))
        assertEquals(emptyList(), menu(ChannelMenuTarget.Empty, emptySet()))
    }

    @Test fun inviteNeedsCreateInvites() {
        assertEquals(listOf(ChannelMenuItem.INVITE_PEOPLE), menu(ChannelMenuTarget.Empty, setOf(Permission.CREATE_INVITES)))
        assertEquals(
            listOf(ChannelMenuItem.INVITE_PEOPLE, ChannelMenuItem.PIN_TO_TOP),
            menu(ChannelMenuTarget.Channel(chat), setOf(Permission.CREATE_INVITES)),
        )
    }

    @Test fun manageChannelsGetsNewAndEditItems() {
        val all = setOf(Permission.MANAGE_CHANNELS, Permission.CREATE_INVITES)
        assertEquals(
            listOf(ChannelMenuItem.NEW_CATEGORY, ChannelMenuItem.NEW_TEXT_CHANNEL, ChannelMenuItem.NEW_VOICE_CHANNEL, ChannelMenuItem.INVITE_PEOPLE),
            menu(ChannelMenuTarget.Empty, all),
        )
        assertEquals(
            listOf(
                ChannelMenuItem.NEW_CATEGORY, ChannelMenuItem.NEW_TEXT_CHANNEL, ChannelMenuItem.NEW_VOICE_CHANNEL, ChannelMenuItem.INVITE_PEOPLE,
                ChannelMenuItem.PIN_TO_TOP, ChannelMenuItem.EDIT_CHANNEL,
            ),
            menu(ChannelMenuTarget.Channel(chat), all),
        )
        assertEquals(
            listOf(
                ChannelMenuItem.NEW_CATEGORY, ChannelMenuItem.NEW_TEXT_CHANNEL, ChannelMenuItem.NEW_VOICE_CHANNEL, ChannelMenuItem.INVITE_PEOPLE,
                ChannelMenuItem.EDIT_CATEGORY, ChannelMenuItem.DELETE_CATEGORY,
            ),
            menu(ChannelMenuTarget.Category(tabletop, empty = true), all),
        )
        // Delete category only when it holds nothing.
        assertEquals(false, ChannelMenuItem.DELETE_CATEGORY in menu(ChannelMenuTarget.Category(tabletop, empty = false), all))
        // The admin holds every permission.
        assertEquals(menu(ChannelMenuTarget.Channel(chat), all), menu(ChannelMenuTarget.Channel(chat), emptySet(), self = "ann"))
    }

    @Test fun noVoiceNoPinsOnAnOlderRelay() {
        val items = menu(ChannelMenuTarget.Channel(chat), setOf(Permission.MANAGE_CHANNELS), voice = false, pins = false)
        assertEquals(listOf(ChannelMenuItem.NEW_CATEGORY, ChannelMenuItem.NEW_TEXT_CHANNEL, ChannelMenuItem.EDIT_CHANNEL), items)
    }

    @Test fun itemsHaveTheirCopy() {
        assertEquals(
            listOf(
                Messages.NEW_CATEGORY, Messages.NEW_TEXT_CHANNEL, Messages.NEW_VOICE_CHANNEL, Messages.INVITE_PEOPLE, Messages.PIN_TO_TOP, Messages.UNPIN,
                Messages.EDIT_CHANNEL, Messages.EDIT_CATEGORY, Messages.DELETE_CATEGORY,
            ),
            ChannelMenuItem.entries.map { it.label },
        )
        assertEquals(setOf(ChannelMenuItem.DELETE_CATEGORY), ChannelMenuItem.entries.filter { it.danger }.toSet())
    }

    @Test fun eachItemOpensWithItsDefaults() {
        val s = server(setOf(Permission.MANAGE_CHANNELS))
        // New text / voice channel go in the clicked category: the header's, the item's own, else the first one (Tabletop).
        assertEquals(ChannelMenuOpen.NewChannel("t", NewChannelKind.TEXT), channelMenuOpen(ChannelMenuItem.NEW_TEXT_CHANNEL, ChannelMenuTarget.Category(tabletop, false), s))
        assertEquals(ChannelMenuOpen.NewChannel("g", NewChannelKind.VOICE), channelMenuOpen(ChannelMenuItem.NEW_VOICE_CHANNEL, ChannelMenuTarget.Channel(chat), s))
        assertEquals(ChannelMenuOpen.NewChannel("t", NewChannelKind.TEXT), channelMenuOpen(ChannelMenuItem.NEW_TEXT_CHANNEL, ChannelMenuTarget.Room(room), s))
        assertEquals(ChannelMenuOpen.NewChannel("t", NewChannelKind.VOICE), channelMenuOpen(ChannelMenuItem.NEW_VOICE_CHANNEL, ChannelMenuTarget.Empty, s))
        assertEquals(ChannelMenuOpen.NewCategory, channelMenuOpen(ChannelMenuItem.NEW_CATEGORY, ChannelMenuTarget.Empty, s))
        assertEquals(ChannelMenuOpen.Invite, channelMenuOpen(ChannelMenuItem.INVITE_PEOPLE, ChannelMenuTarget.Channel(chat), s))
        assertEquals(ChannelMenuOpen.Pin("c1"), channelMenuOpen(ChannelMenuItem.PIN_TO_TOP, ChannelMenuTarget.Channel(chat), s))
        assertEquals(ChannelMenuOpen.Unpin("v1"), channelMenuOpen(ChannelMenuItem.UNPIN, ChannelMenuTarget.Room(room), s))
        assertEquals(ChannelMenuOpen.EditChat(chat), channelMenuOpen(ChannelMenuItem.EDIT_CHANNEL, ChannelMenuTarget.Channel(chat), s))
        assertEquals(ChannelMenuOpen.EditRoom(room), channelMenuOpen(ChannelMenuItem.EDIT_CHANNEL, ChannelMenuTarget.Room(room), s))
        assertEquals(ChannelMenuOpen.EditCategory(tabletop), channelMenuOpen(ChannelMenuItem.EDIT_CATEGORY, ChannelMenuTarget.Category(tabletop, true), s))
        assertEquals(ChannelMenuOpen.DeleteCategory(tabletop), channelMenuOpen(ChannelMenuItem.DELETE_CATEGORY, ChannelMenuTarget.Category(tabletop, true), s))
    }

    @Test fun addChannelLabelSaysChannel() {
        // A category's "+" opens New channel (Text | Voice), so it no longer says "text channel".
        assertEquals("Add a channel to General", Messages.addChannelTo("General"))
    }
}
