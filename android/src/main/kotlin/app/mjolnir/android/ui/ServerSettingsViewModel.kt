package app.mjolnir.android.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mjolnir.client.AccessUpdate
import app.mjolnir.client.forMembersOf
import app.mjolnir.client.CategoryItems
import app.mjolnir.client.Messages
import app.mjolnir.client.Nicknames
import app.mjolnir.client.RelayApi
import app.mjolnir.client.RelayErrorKind
import app.mjolnir.client.RelayException
import app.mjolnir.client.ServerSettingsTab
import app.mjolnir.client.categoryTree
import app.mjolnir.client.serverSettingsTabs
import app.mjolnir.protocol.Category
import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.CreateRoleRequest
import app.mjolnir.protocol.Invite
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.Role
import app.mjolnir.protocol.Space
import app.mjolnir.protocol.UpdateRoleRequest
import app.mjolnir.protocol.VoiceRoom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** *Server settings* for one server, as the viewer may use it. */
data class ServerSettingsUi(
    /** The server, as last fetched; null before the first fetch (or when the viewer is no longer in it). */
    val space: Space? = null,
    val selfId: String? = null,
    /** The tabs the viewer may use ([serverSettingsTabs]); empty: nothing to show. */
    val tabs: List<ServerSettingsTab> = emptyList(),
    /** The tab shown: the one picked when the viewer has it, else the first. */
    val tab: ServerSettingsTab? = null,
    /** The server's categories in order, each with its channels and voice rooms (the Categories tab). */
    val tree: List<CategoryItems> = emptyList(),
    /** The active invite links the viewer may see (all with Manage channels, else their own), newest first. */
    val invites: List<Invite> = emptyList(),
    /** The invite link just made, to copy. */
    val createdLink: String? = null,
    /** The last refused action, in the server copy; shown inside Server settings until dismissed. */
    val notice: String? = null,
    val nicknames: Map<String, String> = emptyMap(),
) {
    fun nameOf(peer: Peer): String = nicknames[peer.deviceId] ?: peer.name
}

private data class Core(
    val spaceId: String? = null,
    val space: Space? = null,
    val selfId: String? = null,
    val picked: ServerSettingsTab? = null,
    val invites: List<Invite> = emptyList(),
    val createdLink: String? = null,
    val notice: String? = null,
)

/**
 * Server settings on the phone (the twin of the desktop's settings dialog): Categories (create, rename, reorder, lock,
 * delete, and move or lock each channel and voice room), Roles (create, edit, reorder, delete), Invites (make a link,
 * list, revoke) and Members (roles, kick). Every action refetches the server and calls [onChanged] (the Spaces list,
 * the chats and the voice rooms refresh); a refusal becomes [ServerSettingsUi.notice], shown inside the screen.
 */
class ServerSettingsViewModel(
    private val api: RelayApi,
    private val nicknames: Nicknames,
    /** Who "me" is: the account when signed in. */
    private val selfId: suspend () -> String?,
    /** This phone's chats (the chat controller's list). */
    chats: StateFlow<List<ChatSummary>>,
    /** The voice rooms of every space, by space id. */
    rooms: StateFlow<Map<String, List<VoiceRoom>>>,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onChanged: () -> Unit = {},
    /** The relay refused this phone's token (must not throw). */
    private val onUnauthorized: suspend () -> Unit = {},
) : ViewModel() {
    private val core = MutableStateFlow(Core())

    val state: StateFlow<ServerSettingsUi> = combine(core, chats, rooms, nicknames.changes) { c, chatList, roomMap, names ->
        val space = c.space
        val tabs = space?.let { serverSettingsTabs(it, c.selfId) }.orEmpty()
        ServerSettingsUi(
            space, c.selfId, tabs, c.picked?.takeIf { it in tabs } ?: tabs.firstOrNull(),
            space?.let { categoryTree(it, chatList, roomMap[it.id].orEmpty()) }.orEmpty(),
            c.invites, c.createdLink, c.notice, names,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ServerSettingsUi())

    /** The current time, for an invite's time left. */
    fun now(): Long = clock()

    /** Opens the settings of [spaceId], at [tab] when the viewer has it. */
    fun open(spaceId: String, tab: ServerSettingsTab? = null) {
        val same = core.value.spaceId == spaceId
        core.value = Core(spaceId, space = core.value.space?.takeIf { same }, selfId = core.value.selfId, picked = tab)
        viewModelScope.launch {
            if (!guarded { refetch() }) return@launch
            val c = core.value
            if (c.space != null && ServerSettingsTab.INVITES in serverSettingsTabs(c.space, c.selfId)) act { loadInvites(it) }
        }
    }

    fun close() { core.value = Core() }

    fun pickTab(tab: ServerSettingsTab) {
        core.update { it.copy(picked = tab) }
        if (tab == ServerSettingsTab.INVITES) viewModelScope.launch { act { loadInvites(it) } }
    }

    fun dismissNotice() = core.update { it.copy(notice = null) }

    fun dismissCreatedLink() = core.update { it.copy(createdLink = null) }

    // ---- Categories and placement ----
    // Every lock keeps only current members and roles ([forMembersOf]): someone who left can't be resent.

    fun createCategory(name: String) = change { api.createCategory(it.id, name.trim()) }
    fun renameCategory(category: Category, name: String) = change { api.updateCategory(it.id, category.id, name = name.trim()) }
    fun lockCategory(category: Category, access: AccessUpdate) = change { api.updateCategory(it.id, category.id, access = access.forMembersOf(it)) }
    fun deleteCategory(category: Category) = change { api.deleteCategory(it.id, category.id) }

    /** Moves [category] [delta] places (-1 up, +1 down) among the server's categories. */
    fun moveCategory(category: Category, delta: Int) = change { space ->
        val ordered = space.categories.sortedBy { it.position }
        val to = ordered.indexOfFirst { it.id == category.id } + delta
        if (ordered.any { it.id == category.id } && to in ordered.indices) api.updateCategory(space.id, category.id, position = ordered[to].position)
    }

    fun moveChat(chat: ChatSummary, categoryId: String) = change { api.placeChat(chat.id, categoryId = categoryId) }
    fun lockChat(chat: ChatSummary, access: AccessUpdate) = change { api.placeChat(chat.id, access = access.forMembersOf(it)) }
    fun moveRoom(room: VoiceRoom, categoryId: String) = change { api.placeRoom(room.id, categoryId = categoryId) }
    fun lockRoom(room: VoiceRoom, access: AccessUpdate) = change { api.placeRoom(room.id, access = access.forMembersOf(it)) }

    /** *Delete* on a channel's row: shown as the relay allows it ([canDeleteChannel], [canDeleteVoiceChannel]). */
    fun canDelete(chat: ChatSummary): Boolean = app.mjolnir.client.canDeleteChannel(chat, core.value.selfId, core.value.space)
    fun canDelete(room: VoiceRoom): Boolean = app.mjolnir.client.canDeleteVoiceChannel(room, core.value.selfId, core.value.space)
    /** What *Delete* asks first (the existing confirmations). */
    fun deleteConfirm(chat: ChatSummary): String = Messages.deleteChannelConfirm(chat.name, core.value.space?.name ?: chat.spaceName)
    fun deleteConfirm(room: VoiceRoom): String = Messages.deleteVoiceRoomConfirm(room.name)
    /** Deletes the channel; people in a voice channel are disconnected by the relay (`room_deleted`). */
    /** The channel menu's Edit channel: a new name for a text or voice channel. */
    fun renameChat(chat: ChatSummary, name: String) = change { api.renameChat(chat.id, name.trim()) }
    fun renameRoom(room: VoiceRoom, name: String) = change { api.renameVoiceRoom(room.id, name.trim()) }

    fun deleteChat(chat: ChatSummary) = change { api.deleteChat(chat.id) }
    fun deleteRoom(room: VoiceRoom) = change { api.deleteVoiceRoom(room.id) }

    // ---- Roles and members ----

    fun createRole(req: CreateRoleRequest) = change { api.createRole(it.id, req) }
    fun updateRole(role: Role, req: UpdateRoleRequest) = change { api.updateRole(it.id, role.id, req) }
    fun deleteRole(role: Role) = change { api.deleteRole(it.id, role.id) }

    /** Moves one of the server's own roles [delta] places (-1 up, +1 down); the Admin role and @everyone keep theirs. */
    fun moveRole(role: Role, delta: Int) = change { space ->
        val own = space.roles.filter { it.builtIn == null }.sortedBy { it.position }.map { it.id }.toMutableList()
        val at = own.indexOf(role.id)
        val to = at + delta
        if (at >= 0 && to in own.indices) {
            own.add(to, own.removeAt(at))
            api.orderRoles(space.id, own)
        }
    }

    /** Gives [member] [role], or takes it away when they hold it (the built-in roles are never sent). */
    fun toggleMemberRole(member: Peer, role: Role) = change { space ->
        val own = space.memberRoles[member.deviceId].orEmpty().filter { id -> space.roles.firstOrNull { it.id == id }?.builtIn == null }
        api.setMemberRoles(space.id, member.deviceId, if (role.id in own) own - role.id else own + role.id)
    }

    /** Removes [member] from the server. */
    fun kick(member: Peer) = change { api.removeMember(it.id, member.deviceId) }

    // ---- Invites ----

    fun createInvite(expiresInMinutes: Int?, maxUses: Int?) {
        viewModelScope.launch {
            act { space ->
                val invite = api.createInvite(space.id, expiresInMinutes, maxUses)
                core.update { it.copy(createdLink = linkOf(invite)) }
                loadInvites(space)
            }
        }
    }

    /** The whole link of [invite], to show and copy; the bare code when there is no relay address. */
    fun linkOf(invite: Invite): String = api.inviteLink(invite.code) ?: invite.code

    fun revokeInvite(invite: Invite) { viewModelScope.launch { act { api.revokeInvite(invite.code); loadInvites(it) } } }

    // ---- Plumbing ----

    private suspend fun loadInvites(space: Space) {
        val list = api.invites(space.id)
        core.update { if (it.spaceId == space.id) it.copy(invites = list) else it }
    }

    private suspend fun refetch() {
        val id = core.value.spaceId ?: return
        val me = selfId()
        val fresh = api.spaces().firstOrNull { it.id == id }
        core.update { if (it.spaceId == id) it.copy(space = fresh, selfId = me) else it }
    }

    /** A change to the server: on success the server is fetched again and [onChanged] runs. */
    private fun change(block: suspend (Space) -> Unit) {
        viewModelScope.launch {
            if (act(block)) {
                guarded { refetch() }
                onChanged()
            }
        }
    }

    /** Runs [block] for the open server (fetched first if not yet); see [guarded]. */
    private suspend fun act(block: suspend (Space) -> Unit): Boolean = guarded {
        val space = core.value.space ?: run { refetch(); core.value.space }
            ?: throw RelayException(RelayErrorKind.NOT_FOUND, "not_found") // no longer in it
        block(space)
    }

    /** Runs [block] for an action the user started; a refusal becomes the notice, in the server copy. Returns whether it worked. */
    private suspend fun guarded(block: suspend () -> Unit): Boolean {
        try {
            block()
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: RelayException) {
            core.update { it.copy(notice = Messages.serverError(e)) }
            if (e.kind == RelayErrorKind.UNAUTHORIZED) {
                try { onUnauthorized() } catch (e: CancellationException) { throw e } catch (_: Exception) { }
            }
            return false
        }
    }
}
