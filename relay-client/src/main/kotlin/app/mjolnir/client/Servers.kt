package app.mjolnir.client

import app.mjolnir.protocol.Access
import app.mjolnir.protocol.Category
import app.mjolnir.protocol.ChatKind
import app.mjolnir.protocol.ChatMessage
import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.Invite
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.Permission
import app.mjolnir.protocol.Role
import app.mjolnir.protocol.Space
import app.mjolnir.protocol.VoiceRoom
import java.time.ZoneId

/*
 * Servers (protocol 3): what this person may do in a space, how its categories, channels and voice rooms are laid out,
 * and how its member list is grouped. Shared by desktop and Android; the relay remains the judge of every action.
 * Every id here is a person id (the account on an accounts relay).
 */

/** [RelayException.message] of a join refused here, before the relay: the text names no invite code or link. */
const val NOT_AN_INVITE_CODE = "not_an_invite"

/** The relay's code for an invite that is expired, used up or revoked ([RelayApi.joinServerInvite] gives it for an unknown one too). */
const val INVITE_EXPIRED_CODE = "invite_expired"

/** The built-in roles' [Role.builtIn]. */
const val BUILT_IN_ADMIN = "admin"
const val BUILT_IN_EVERYONE = "everyone"

/**
 * What a lock editor may save in [space]: a [AccessUpdate.Lock] keeps only roles that still exist and people who are still
 * members. Someone who left can't be shown ticked, so can't be unticked either, and the relay refuses non-members. When
 * nobody is left it stays locked to nobody (Ruling R-SR5): filtering never unlocks.
 */
fun AccessUpdate.forMembersOf(space: Space): AccessUpdate {
    if (this !is AccessUpdate.Lock) return this
    val roleIds = space.roles.mapTo(HashSet()) { it.id }
    val memberIds = space.members.mapTo(HashSet()) { it.deviceId }
    val kept = Access(access.roleIds.filter { it in roleIds }, access.personIds.filter { it in memberIds })
    return if (kept == access) this else AccessUpdate.Lock(kept)
}

/**
 * What a lock editor's Save sends for an item locked to [current] (null: open), with [roleIds] and [personIds] ticked.
 * Ruling R-SR5: Save never unlocks. A locked item saved with nothing ticked stays locked to nobody (the admin and Manage
 * channels still see it); an open one stays open. Only the editor's explicit Unlock opens an item.
 */
fun lockEditorSave(space: Space, current: Access?, roleIds: Collection<String>, personIds: Collection<String>): AccessUpdate = when {
    roleIds.isNotEmpty() || personIds.isNotEmpty() -> AccessUpdate.Lock(Access(roleIds.toList(), personIds.toList())).forMembersOf(space)
    current == null -> AccessUpdate.Keep
    else -> AccessUpdate.Lock(Access())
}

/** Permission rules mirrored from the relay, for showing only what a person may do. */
object Permissions {
    fun isAdmin(space: Space, selfId: String?): Boolean = selfId != null && selfId == space.adminId

    /**
     * Whether the viewer may [permission] in [space]: its [Space.myPermissions] (the viewer's, as the relay sent them),
     * or being the admin ([selfId]), who holds them all even on a relay that sends no permissions.
     */
    fun can(space: Space, permission: Permission, selfId: String? = null): Boolean =
        isAdmin(space, selfId) || permission in space.myPermissions

    /**
     * Making a channel or voice room (Ruling R-SR1): Manage channels, which the admin always holds. A relay from before
     * servers sends no roles; there any member may, as before.
     */
    fun canCreateChannels(space: Space, selfId: String?): Boolean =
        space.roles.isEmpty() || can(space, Permission.MANAGE_CHANNELS, selfId)

    /** The position of [personId]'s highest role (lower is higher): 0 for the admin, @everyone's for someone with no role. */
    fun rank(space: Space, personId: String): Int {
        if (personId == space.adminId) return 0
        val byId = space.roles.associateBy { it.id }
        return space.memberRoles[personId].orEmpty().mapNotNull { byId[it]?.position }.minOrNull()
            ?: space.roles.firstOrNull { it.builtIn == BUILT_IN_EVERYONE }?.position ?: Int.MAX_VALUE
    }

    /** The roles [selfId] may hand out or take away: the space's own roles strictly below their highest (all for the admin). */
    fun assignableRoles(space: Space, selfId: String?): List<Role> {
        if (selfId == null || !can(space, Permission.MANAGE_ROLES, selfId)) return emptyList()
        val mine = rank(space, selfId)
        return space.roles.filter { it.builtIn == null && (isAdmin(space, selfId) || it.position > mine) }.sortedBy { it.position }
    }

    /**
     * Giving [role] to someone (themselves included): only when it carries no permission [selfId] lacks (Ruling R-SR3);
     * the admin always may. Taking it away is not limited by this.
     */
    fun canGive(space: Space, selfId: String?, role: Role): Boolean =
        isAdmin(space, selfId) || space.myPermissions.containsAll(role.permissions)

    /** Editing or deleting [role]: Manage roles and the role below the editor's highest; the Admin role never changes. */
    fun canEditRole(space: Space, selfId: String?, role: Role): Boolean =
        selfId != null && role.builtIn != BUILT_IN_ADMIN && can(space, Permission.MANAGE_ROLES, selfId) &&
            (isAdmin(space, selfId) || role.position > rank(space, selfId))

    /** Changing [personId]'s roles: Manage roles, and someone below (or themselves); never the admin's. */
    fun canSetRolesOf(space: Space, selfId: String?, personId: String): Boolean =
        selfId != null && personId != space.adminId && can(space, Permission.MANAGE_ROLES, selfId) &&
            (isAdmin(space, selfId) || personId == selfId || rank(space, personId) > rank(space, selfId))

    /** Kicking [personId]: the admin, or Kick members and a target whose highest role is below the kicker's. */
    fun canKick(space: Space, selfId: String?, personId: String): Boolean =
        selfId != null && personId != selfId && personId != space.adminId &&
            (isAdmin(space, selfId) || (can(space, Permission.KICK_MEMBERS, selfId) && rank(space, personId) > rank(space, selfId)))

    /** Revoking [invite]: its maker, the admin, or anyone with Manage channels. */
    fun canRevoke(space: Space, selfId: String?, invite: Invite): Boolean =
        selfId != null && (invite.createdBy.deviceId == selfId || can(space, Permission.MANAGE_CHANNELS, selfId))
}

/** The tabs of Server settings. */
enum class ServerSettingsTab {
    CATEGORIES, ROLES, INVITES, MEMBERS;

    val label: String get() = when (this) {
        CATEGORIES -> Messages.CATEGORIES
        ROLES -> Messages.ROLES
        INVITES -> Messages.INVITES
        MEMBERS -> Messages.MEMBERS
    }
}

/**
 * The tabs of Server settings that [selfId] may use, in order: Categories with Manage channels, Roles with Manage roles,
 * Invites with Create invites (or Manage channels, which revokes any), Members with Manage roles or Kick members.
 * Empty: the server has no settings for them.
 */
fun serverSettingsTabs(space: Space, selfId: String?): List<ServerSettingsTab> {
    fun can(p: Permission) = Permissions.can(space, p, selfId)
    return buildList {
        if (can(Permission.MANAGE_CHANNELS)) add(ServerSettingsTab.CATEGORIES)
        if (can(Permission.MANAGE_ROLES)) add(ServerSettingsTab.ROLES)
        if (can(Permission.CREATE_INVITES) || can(Permission.MANAGE_CHANNELS)) add(ServerSettingsTab.INVITES)
        if (can(Permission.MANAGE_ROLES) || can(Permission.KICK_MEMBERS)) add(ServerSettingsTab.MEMBERS)
    }
}

/** Rename and delete: the chat's owner (a channel's creator), the space admin, or Manage channels for an open channel. */
fun canManage(chat: ChatSummary, selfId: String?, space: Space?): Boolean =
    (selfId != null && chat.ownerId == selfId) ||
        (space != null && (Permissions.isAdmin(space, selfId) || (chat.kind == ChatKind.OPEN && Permissions.can(space, Permission.MANAGE_CHANNELS, selfId))))

/** Deleting [message]: its author, the space admin, or Delete others' messages. */
fun canDeleteMessage(message: ChatMessage, selfId: String?, space: Space?): Boolean =
    (selfId != null && message.author.deviceId == selfId) || (space != null && Permissions.can(space, Permission.DELETE_MESSAGES, selfId))

/** Renaming and deleting a voice room: its creator, the space admin, or Manage channels. */
fun canManageRoom(room: VoiceRoom, selfId: String?, space: Space?): Boolean =
    (selfId != null && room.creatorId == selfId) || (space != null && Permissions.can(space, Permission.MANAGE_CHANNELS, selfId))

/** Server settings' *Delete* on a text channel: as the relay allows (its creator, the admin, Manage channels). */
fun canDeleteChannel(chat: ChatSummary, selfId: String?, space: Space?): Boolean = canManage(chat, selfId, space)

/** Server settings' *Delete* on a voice channel: as the relay allows (its creator, Manage channels, so the admin). */
fun canDeleteVoiceChannel(room: VoiceRoom, selfId: String?, space: Space?): Boolean = canManageRoom(room, selfId, space)

// ---- Categories ----

/** One category of a server as listed: its chats and voice rooms in order. [category] null holds items of no known category. */
data class CategoryItems(val category: Category?, val chats: List<ChatSummary>, val rooms: List<VoiceRoom>) {
    /** The category itself is locked (its heading shows the lock). */
    val locked: Boolean get() = category?.access != null
}

private val chatOrder = compareBy<ChatSummary>({ it.position }, { it.name.lowercase() })
private val roomOrder = compareBy<VoiceRoom>({ it.position }, { it.name.lowercase() })

/**
 * [space]'s categories in order, each with its chats and voice rooms in order (position, then name). Items whose category
 * the viewer doesn't have listed (none, from an older relay) come last under a null category, only when there are any.
 */
fun categoryTree(space: Space, chats: List<ChatSummary>, rooms: List<VoiceRoom>): List<CategoryItems> {
    val categories = space.categories.sortedBy { it.position }
    val known = categories.mapTo(HashSet()) { it.id }
    val mine = chats.filter { it.spaceId == space.id }
    val myRooms = rooms.filter { it.spaceId == space.id }
    val tree = categories.map { c ->
        CategoryItems(c, mine.filter { it.categoryId == c.id }.sortedWith(chatOrder), myRooms.filter { it.categoryId == c.id }.sortedWith(roomOrder))
    }
    val restChats = mine.filter { it.categoryId !in known }.sortedWith(chatOrder)
    val restRooms = myRooms.filter { it.categoryId !in known }.sortedWith(roomOrder)
    return if (restChats.isEmpty() && restRooms.isEmpty()) tree else tree + CategoryItems(null, restChats, restRooms)
}

/** [rooms] by category id, each in order: what the voice parts list under each category. */
fun roomsByCategory(rooms: List<VoiceRoom>): Map<String?, List<VoiceRoom>> =
    rooms.groupBy { it.categoryId }.mapValues { (_, list) -> list.sortedWith(roomOrder) }

/** Whether an item with its own lock [own] in [category] is locked: its own list replaces its category's. */
fun isLocked(own: Access?, category: Category?): Boolean = (own ?: category?.access) != null

/** The lock's note: `Only {roles and people} can see this channel.`, naming [access]'s roles and members of [space]. */
fun lockedNote(space: Space, access: Access): String {
    val roles = access.roleIds.mapNotNull { id -> space.roles.firstOrNull { it.id == id }?.name }
    val people = access.personIds.mapNotNull { id -> space.members.firstOrNull { it.deviceId == id }?.name }
    return Messages.lockedTo((roles + people).joinToString(", "))
}

/** What a server's *New channel* dialog makes: a text channel or a voice channel (a server has no private chats). */
enum class NewChannelKind {
    TEXT, VOICE;

    val label: String get() = when (this) {
        TEXT -> Messages.TEXT_CHANNEL
        VOICE -> Messages.VOICE_CHANNEL
    }
}

/** The *New channel* dialog's choices: Text channel, and Voice channel where the relay has voice. */
fun newChannelKinds(voiceSupported: Boolean): List<NewChannelKind> =
    if (voiceSupported) NewChannelKind.entries.toList() else listOf(NewChannelKind.TEXT)

/**
 * Who will see a new channel of [space] made in [categoryId] (null: the first category, as the relay picks for its
 * maker): the category's lock note, else `Everyone in {server} can see this channel.`
 */
fun newChannelHint(space: Space, categoryId: String?): String {
    val sorted = space.categories.sortedBy { it.position }
    val category = if (categoryId != null) sorted.firstOrNull { it.id == categoryId } else sorted.firstOrNull()
    return category?.access?.let { lockedNote(space, it) } ?: Messages.channelHint(space.name)
}

// ---- The member list ----

/** One heading of the member list (`ADMIN — 1`, `ONLINE — 3`, `OFFLINE — 2`) and its people in order. */
data class MemberGroup(val title: String, val members: List<Peer>)

/** [member]'s presence: what the tracker knows, else what the space listing said. */
fun presenceOf(member: Peer, presence: Map<String, Presence>): Presence =
    presence[member.deviceId] ?: Presence(member.online, member.lastSeenMs, member.away, member.activeAtMs, member.voiceRoomId)

/**
 * [space]'s members grouped for the member list: one heading per role shown separately (the Admin role always is), in
 * role order, holding each online or away person under their highest such role; then `ONLINE` for the rest of the online
 * and away people; then `OFFLINE`. Empty headings are left out; each heading's people are by shown name.
 */
fun memberGroups(space: Space, presence: Map<String, Presence>, shownName: (Peer) -> String = { it.name }): List<MemberGroup> {
    val byName = compareBy<Peer> { shownName(it).lowercase() }.thenBy { it.deviceId }
    val (online, offline) = space.members.partition { presenceOf(it, presence).online }
    val adminRole = space.roles.firstOrNull { it.builtIn == BUILT_IN_ADMIN }
    // Headings in role order; a relay without roles still heads the list with the admin.
    val separate = space.roles.filter { it.builtIn == BUILT_IN_ADMIN || (it.showSeparately && it.builtIn == null) }.sortedBy { it.position }
    fun headingOf(p: Peer): String? {
        if (p.deviceId == space.adminId) return adminRole?.id ?: BUILT_IN_ADMIN
        val held = space.memberRoles[p.deviceId].orEmpty().toSet()
        return separate.firstOrNull { it.builtIn == null && it.id in held }?.id
    }
    val placed = online.groupBy(::headingOf)
    val headings = if (adminRole == null) listOf(BUILT_IN_ADMIN to "Admin") + separate.map { it.id to it.name } else separate.map { it.id to it.name }
    return buildList {
        for ((id, name) in headings) placed[id]?.let { add(MemberGroup(Messages.memberGroup(name, it.size), it.sortedWith(byName))) }
        placed[null]?.let { add(MemberGroup(Messages.memberGroup(Messages.ONLINE_GROUP, it.size), it.sortedWith(byName))) }
        if (offline.isNotEmpty()) add(MemberGroup(Messages.memberGroup(Messages.OFFLINE_GROUP, offline.size), offline.sortedWith(byName)))
    }
}

/** The colour token ([app.mjolnir.protocol.ROLE_COLORS]) of [personId]'s highest role, or null for someone with none. */
fun memberColor(space: Space, personId: String): String? {
    if (personId == space.adminId) return space.roles.firstOrNull { it.builtIn == BUILT_IN_ADMIN }?.color
    val byId = space.roles.associateBy { it.id }
    return space.memberRoles[personId].orEmpty().mapNotNull { byId[it] }.filter { it.builtIn != BUILT_IN_EVERYONE }.minByOrNull { it.position }?.color
}

/**
 * A member's second line: `In voice: {room}` (a room [roomName] knows), else `Away · active 12m ago`, `Online` or
 * `Last seen …`; null while nothing is known.
 */
fun memberLine(presence: Presence?, nowMs: Long, zone: ZoneId = ZoneId.systemDefault(), roomName: (String) -> String? = { null }): String? {
    val room = presence?.takeIf { it.online }?.voiceRoomId?.let(roomName)
    if (room != null) return Messages.inVoice(room)
    return presenceDisplay(presence, nowMs, zone)?.text
}
