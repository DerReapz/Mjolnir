package app.mjolnir.server

import app.mjolnir.protocol.Access
import app.mjolnir.protocol.ChatKind
import app.mjolnir.protocol.Permission
import app.mjolnir.protocol.RelayEvent

/**
 * Who may see and do what in a space: permissions from roles, the role hierarchy, and locks.
 *
 * - Effective permissions are the union of a person's roles plus @everyone; the admin holds every permission.
 * - A person's rank is the position of their highest role (lower is higher): the admin ranks 0 (the Admin role), someone
 *   with no role ranks with @everyone (last). "Below" means a strictly larger position.
 * - A chat or voice room's effective lock is its own [Access], else its category's. An item is visible to the admin,
 *   to people with [Permission.MANAGE_CHANNELS], to people on its effective list (by role, @everyone included, or by
 *   person), and to everyone when there is no effective lock. On top of that a chat is only ever visible to members of its
 *   space, and a private chat only to its members and the space admin (as before servers).
 * - A DM or group DM is in no space: it is visible to its members and nobody else. No role, lock, admin or kick reaches it.
 *
 * Every id here is a person (account) id.
 */
class AccessService(private val store: Store) {
    /** One space's roles, holdings and categories, read once for many checks. */
    inner class SpaceContext(val space: SpaceRow) {
        val roles: List<RoleRow> = store.rolesIn(space.id)
        val everyone: RoleRow? = roles.firstOrNull { it.builtIn == ROLE_EVERYONE }
        val held: Map<String, List<String>> = store.memberRoles(space.id)
        val members: Set<String> = store.members(space.id).mapTo(LinkedHashSet()) { it.id }
        val categories: Map<String, CategoryRow> = store.categoriesIn(space.id).associateBy { it.id }
        private val byId = roles.associateBy { it.id }

        fun isAdmin(personId: String) = personId == space.adminId

        fun permissions(personId: String): Set<Permission> = when {
            isAdmin(personId) -> Permission.entries.toSet()
            personId !in members -> emptySet()
            else -> (listOfNotNull(everyone) + held[personId].orEmpty().mapNotNull { byId[it] }).flatMapTo(LinkedHashSet()) { it.permissions }
        }

        /** The position of [personId]'s highest role: 0 for the admin, @everyone's for someone with no role. */
        fun rank(personId: String): Int =
            if (isAdmin(personId)) 0
            else held[personId].orEmpty().mapNotNull { byId[it]?.position }.minOrNull() ?: (everyone?.position ?: Int.MAX_VALUE)

        /** Whether [personId] passes [access] (null: open), before the admin and Manage channels exceptions. */
        private fun onList(access: Access?, personId: String): Boolean {
            if (access == null) return true
            if (personId in access.personIds) return true
            val mine = held[personId].orEmpty().toSet() + listOfNotNull(everyone?.id)
            return access.roleIds.any { it in mine }
        }

        /** Whether [personId], a member, sees an item whose effective lock is [access]. */
        fun passes(access: Access?, personId: String): Boolean =
            personId in members && (isAdmin(personId) || Permission.MANAGE_CHANNELS in permissions(personId) || onList(access, personId))

        fun effective(own: Access?, categoryId: String?): Access? = own ?: categoryId?.let { categories[it]?.access }

        fun canSeeChat(chat: ChatRow, personId: String): Boolean {
            if (personId !in members) return false
            if (chat.kind != ChatKind.OPEN && !isAdmin(personId) && !store.isChatMember(chat.id, personId)) return false
            return passes(effective(chat.access, chat.categoryId), personId)
        }

        fun canSeeRoom(room: VoiceRoomRow, personId: String): Boolean = passes(effective(room.access, room.categoryId), personId)

        /** A category is listed for someone who passes its own lock, or sees anything in it. */
        fun canSeeCategory(category: CategoryRow, personId: String, chats: List<ChatRow>, rooms: List<VoiceRoomRow>): Boolean =
            passes(category.access, personId) ||
                chats.any { it.categoryId == category.id && canSeeChat(it, personId) } ||
                rooms.any { it.categoryId == category.id && canSeeRoom(it, personId) }
    }

    fun context(spaceId: String): SpaceContext? = store.space(spaceId)?.let { SpaceContext(it) }

    fun permissions(spaceId: String, personId: String): Set<Permission> = context(spaceId)?.permissions(personId) ?: emptySet()

    fun canSeeChat(chatId: String, personId: String): Boolean {
        val chat = store.chat(chatId) ?: return false
        val spaceId = chat.spaceId ?: return store.isChatMember(chat.id, personId)
        return context(spaceId)?.canSeeChat(chat, personId) ?: false
    }

    fun canSeeRoom(roomId: String, personId: String): Boolean {
        val room = store.voiceRoom(roomId) ?: return false
        return context(room.spaceId)?.canSeeRoom(room, personId) ?: false
    }

    /** The chats of [spaceId] that [personId] sees, in order (category, then position). */
    fun visibleChats(spaceId: String, personId: String): List<ChatRow> {
        val ctx = context(spaceId) ?: return emptyList()
        return store.chatsOf(spaceId, personId, isAdmin = true).filter { ctx.canSeeChat(it, personId) }
    }

    /** The voice rooms of [spaceId] that [personId] sees, in order. */
    fun visibleRooms(spaceId: String, personId: String): List<VoiceRoomRow> {
        val ctx = context(spaceId) ?: return emptyList()
        return store.voiceRoomsIn(spaceId).filter { ctx.canSeeRoom(it, personId) }
    }

    /** The categories of [spaceId] listed for [personId], in order. */
    fun visibleCategories(spaceId: String, personId: String): List<CategoryRow> {
        val ctx = context(spaceId) ?: return emptyList()
        val chats = store.chatsOf(spaceId, personId, isAdmin = true)
        val rooms = store.voiceRoomsIn(spaceId)
        return ctx.categories.values.sortedBy { it.position }.filter { ctx.canSeeCategory(it, personId, chats, rooms) }
    }

    /** The people who may see [chatId]: used for every event, push and mention about it (a DM's or group DM's: its members). */
    fun audience(chatId: String): Set<String> {
        val chat = store.chat(chatId) ?: return emptySet()
        val spaceId = chat.spaceId ?: return store.chatMembers(chat.id).mapTo(LinkedHashSet()) { it.id }
        val ctx = context(spaceId) ?: return emptySet()
        val candidates = store.chatMembers(chat.id).map { it.id } + ctx.space.adminId
        return candidates.filterTo(LinkedHashSet()) { ctx.canSeeChat(chat, it) }
    }

    /** The people who may see voice room [roomId] (and so who is in it). */
    fun roomAudience(roomId: String): Set<String> {
        val room = store.voiceRoom(roomId) ?: return emptySet()
        val ctx = context(room.spaceId) ?: return emptySet()
        return ctx.members.filterTo(LinkedHashSet()) { ctx.canSeeRoom(room, it) }
    }

    /** What each member of [spaceId] sees right now. */
    class Snapshot(val spaceId: String, val chats: Map<String, Set<String>>, val rooms: Map<String, Set<String>>)

    fun snapshot(spaceId: String): Snapshot {
        val ctx = context(spaceId) ?: return Snapshot(spaceId, emptyMap(), emptyMap())
        val chats = store.chatsOf(spaceId, ctx.space.adminId, isAdmin = true)
        val rooms = store.voiceRoomsIn(spaceId)
        return Snapshot(
            spaceId,
            ctx.members.associateWith { p -> chats.filter { ctx.canSeeChat(it, p) }.mapTo(HashSet()) { it.id } },
            ctx.members.associateWith { p -> rooms.filter { ctx.canSeeRoom(it, p) }.mapTo(HashSet()) { it.id } },
        )
    }
}

/**
 * Runs [change] (which may alter who sees what in [spaceId]: a lock, a role, a permission, the admin) and then tells
 * each person what they gained or lost: a chat they lost goes from their apps (`ChatDeleted`, to them only), a voice
 * room they lost too (`VoiceRoomDeleted`) and they leave it if seated (closed `removed`); a gained chat is announced with
 * `ChatChanged` and a gained room with `VoiceRoomChanged`. A lost item they had pinned is unpinned (`PinsChanged`).
 */
fun <T> RelayDeps.withAccessDiff(spaceId: String, change: () -> T): T {
    val before = access.snapshot(spaceId)
    val result = change()
    applyAccessDiff(before)
    return result
}

/** Compares [before] with now and tells each person their gains and losses (see [withAccessDiff]). */
fun RelayDeps.applyAccessDiff(before: AccessService.Snapshot) {
    val after = access.snapshot(before.spaceId)
    val people = before.chats.keys + after.chats.keys
    for (p in people) {
        val hadChats = before.chats[p].orEmpty(); val hasChats = after.chats[p].orEmpty()
        (hadChats - hasChats).forEach { emitToPeople(listOf(p), RelayEvent.ChatDeleted(it)) }
        (hasChats - hadChats).forEach { id -> store.chat(id)?.let { emitToPeople(listOf(p), RelayEvent.ChatChanged(id, it.rev)) } }
        val hadRooms = before.rooms[p].orEmpty(); val hasRooms = after.rooms[p].orEmpty()
        for (roomId in hadRooms - hasRooms) {
            emitToPeople(listOf(p), RelayEvent.VoiceRoomDeleted(before.spaceId, roomId))
            if (voice.leave(roomId, p)) {
                voice.onRemoved(roomId, listOf(p))
                store.voiceRoom(roomId)?.let { emitVoiceRoomChanged(this, it) }
            }
        }
        (hasRooms - hadRooms).forEach { id -> store.voiceRoom(id)?.let { emitToPeople(listOf(p), RelayEvent.VoiceRoomChanged(voiceRoomView(it))) } }
        // A pin on something they no longer see is cleared for good, not hidden: regaining sight doesn't bring it back.
        val lost = (hadChats - hasChats) + (hadRooms - hasRooms)
        if (lost.isNotEmpty() && store.unpin(before.spaceId, p, lost)) emitPins(this, before.spaceId, p)
    }
}
