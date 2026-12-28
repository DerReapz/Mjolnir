package app.mjolnir.desktop

import app.mjolnir.client.AccessUpdate
import app.mjolnir.client.ClaimOutcome
import app.mjolnir.client.Messages
import app.mjolnir.protocol.CreateRoleRequest
import app.mjolnir.protocol.Invite
import app.mjolnir.protocol.UpdateRoleRequest
import app.mjolnir.client.RelayApi
import app.mjolnir.client.RelayErrorKind
import app.mjolnir.client.RelayException
import app.mjolnir.client.claimAndAwait
import app.mjolnir.client.spaceErrorCopy
import app.mjolnir.protocol.ClaimResponse
import app.mjolnir.protocol.CodeKind
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.Space
import app.mjolnir.protocol.SpaceRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** An invite code for [spaceId]; [expiresAtMs] is on the controller's clock (counted from when the code arrived). */
data class InviteUi(val spaceId: String, val code: String, val expiresAtMs: Long)

/** The join flow as the dialog shows it. */
sealed interface JoinUi {
    data object Idle : JoinUi
    /** The code was claimed; the admin has to accept (the old join codes, on a relay without servers). */
    data class Waiting(val adminName: String) : JoinUi
    data class Joined(val spaceName: String) : JoinUi
    data class Failed(val message: String) : JoinUi
}

private const val NO_CONNECTION = "Can't reach the relay. Check your connection."
private const val GENERIC = "Something went wrong. Try again."

/**
 * The Spaces section's logic: the list of spaces this device is in, the admin's invite code, the join flow, and the
 * member and admin actions. Every action runs in [scope]; a failure appears in [notice].
 * [onPeersAffected] runs after a change that alters who this device can send to; [onUnauthorized] when the relay
 * rejected this device's token.
 */
class SpacesController(
    private val api: () -> RelayApi?,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onPeersAffected: () -> Unit = {},
    private val onUnauthorized: () -> Unit = {},
    /** Runs with every space this device is in each time the list is (re)loaded. */
    private val onSpacesLoaded: (List<Space>) -> Unit = {},
    /** A relay with servers (protocol 3): joining takes an invite link or code; else the old join-code flow. */
    private val serverFeatures: () -> Boolean = { false },
) {
    private val _spaces = MutableStateFlow<List<Space>>(emptyList())
    val spaces: StateFlow<List<Space>> = _spaces.asStateFlow()

    private val _invite = MutableStateFlow<InviteUi?>(null)
    val invite: StateFlow<InviteUi?> = _invite.asStateFlow()

    private val _join = MutableStateFlow<JoinUi>(JoinUi.Idle)
    val join: StateFlow<JoinUi> = _join.asStateFlow()

    private val _notice = MutableStateFlow<String?>(null)
    /** The last failure of an action, as a sentence; null once dismissed. */
    val notice: StateFlow<String?> = _notice.asStateFlow()

    private var joinJob: Job? = null

    private val _serverInvites = MutableStateFlow<Map<String, List<Invite>>>(emptyMap())
    /** The active invite links of each server whose Invites tab was opened, by space id. */
    val serverInvites: StateFlow<Map<String, List<Invite>>> = _serverInvites.asStateFlow()

    private val _createdLink = MutableStateFlow<String?>(null)
    /** The invite link just made (to copy), until another is made or it is dismissed. */
    val createdLink: StateFlow<String?> = _createdLink.asStateFlow()

    /** Spaces this device deleted itself: their [onSpaceDeleted] event needs no "was deleted" notice. */
    private val deletedHere = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

    /** Background refresh: a failure keeps the last list and stays silent (the next connect or event retries). */
    fun refresh(): Job = scope.launch { quietly { fetch() } }

    fun create(name: String): Job = scope.launch { if (guarded { requireApi().createSpace(name) }) { quietly { fetch() }; onPeersAffected() } }

    fun invite(spaceId: String): Job = scope.launch { guarded { fetchInvite(spaceId) } }

    fun dismissInvite() { _invite.value = null }

    /**
     * The request to join [spaceId] was answered. The code is used up either way: after a reject or a failed accept a
     * fresh one is shown; after a successful accept the invite closes.
     */
    fun onJoinRequestHandled(spaceId: String, accepted: Boolean): Job = scope.launch {
        if (_invite.value?.spaceId == spaceId) {
            _invite.value = null // used up; a failed fetch must not leave the dead code showing
            if (!accepted) guarded { fetchInvite(spaceId) }
        }
        quietly { fetch() }
    }

    /**
     * On a relay with servers, joins by invite link or code at once; else claims [code] as a space invite and waits for
     * the admin. An active attempt is not restarted.
     */
    fun join(code: String): Job? {
        if (joinJob?.isActive == true) return null
        _join.value = JoinUi.Idle
        if (serverFeatures()) return scope.launch { joinServer(code) }.also { joinJob = it }
        return scope.launch {
            val api = api()
            if (api == null) { _join.value = JoinUi.Failed(NO_CONNECTION); return@launch }
            var claimed: SpaceRef? = null
            // The claim answer names the space; claimAndAwait only hands back the admin.
            val recording = object : RelayApi by api {
                override suspend fun claimPairingCode(code: String, expect: CodeKind): ClaimResponse =
                    api.claimPairingCode(code, expect).also { claimed = it.space }
            }
            val outcome = claimAndAwait(recording, code, onWaiting = { _join.value = JoinUi.Waiting(it.name) }, expect = CodeKind.SPACE_INVITE)
            when (outcome) {
                is ClaimOutcome.Paired -> {
                    quietly { fetch() }; onPeersAffected()
                    val name = claimed?.name ?: _spaces.value.find { it.adminId == outcome.peer.deviceId }?.name ?: "the server"
                    _join.value = JoinUi.Joined(name)
                }
                is ClaimOutcome.Failed -> {
                    _join.value = JoinUi.Failed(outcome.message)
                    if (outcome.kind == RelayErrorKind.UNAUTHORIZED) onUnauthorized()
                }
            }
        }.also { joinJob = it }
    }

    private suspend fun joinServer(input: String) {
        val api = api()
        if (api == null) { _join.value = JoinUi.Failed(NO_CONNECTION); return }
        try {
            val space = api.joinServerInvite(input.trim())
            quietly { fetch() }; onPeersAffected()
            _join.value = JoinUi.Joined(space.name)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RelayException) {
            _join.value = JoinUi.Failed(Messages.serverError(e))
            if (e.kind == RelayErrorKind.UNAUTHORIZED) onUnauthorized()
        }
    }

    // ---- Servers: invites, categories, placement, roles (each refreshes the list; a refusal becomes the notice) ----

    fun loadInvites(spaceId: String): Job = scope.launch { serverAction { fetchInvites(it, spaceId) } }

    private suspend fun fetchInvites(api: RelayApi, spaceId: String) {
        val list = api.invites(spaceId)
        _serverInvites.value = _serverInvites.value + (spaceId to list)
    }

    fun createInvite(spaceId: String, expiresInMinutes: Int?, maxUses: Int?): Job = scope.launch {
        serverAction { api ->
            val invite = api.createInvite(spaceId, expiresInMinutes, maxUses)
            _createdLink.value = inviteLink(invite.code)
            fetchInvites(api, spaceId)
        }
    }

    /** The whole link of an invite [code], to show and copy; the bare code when there is no relay address. */
    fun inviteLink(code: String): String = api()?.inviteLink(code) ?: code

    fun dismissCreatedLink() { _createdLink.value = null }

    fun revokeInvite(spaceId: String, code: String): Job = scope.launch { serverAction { it.revokeInvite(code); fetchInvites(it, spaceId) } }

    fun createCategory(spaceId: String, name: String): Job = serverChange { it.createCategory(spaceId, name) }
    fun renameCategory(spaceId: String, categoryId: String, name: String): Job = serverChange { it.updateCategory(spaceId, categoryId, name = name) }
    /** Moves a category [delta] places (-1 up, +1 down) among the space's. */
    fun moveCategory(space: Space, categoryId: String, delta: Int): Job = serverChange { api ->
        val ordered = space.categories.sortedBy { it.position }
        val at = ordered.indexOfFirst { it.id == categoryId }
        val to = at + delta
        if (at >= 0 && to in ordered.indices) api.updateCategory(space.id, categoryId, position = ordered[to].position)
    }
    fun lockCategory(spaceId: String, categoryId: String, access: AccessUpdate): Job = serverChange { it.updateCategory(spaceId, categoryId, access = access) }
    fun deleteCategory(spaceId: String, categoryId: String): Job = serverChange { it.deleteCategory(spaceId, categoryId) }
    fun placeChat(chatId: String, categoryId: String? = null, position: Int? = null, access: AccessUpdate = AccessUpdate.Keep): Job =
        serverChange { it.placeChat(chatId, categoryId, position, access) }
    fun placeRoom(roomId: String, categoryId: String? = null, position: Int? = null, access: AccessUpdate = AccessUpdate.Keep): Job =
        serverChange { it.placeRoom(roomId, categoryId, position, access) }
    fun createRole(spaceId: String, req: CreateRoleRequest): Job = serverChange { it.createRole(spaceId, req) }
    fun updateRole(spaceId: String, roleId: String, req: UpdateRoleRequest): Job = serverChange { it.updateRole(spaceId, roleId, req) }
    fun deleteRole(spaceId: String, roleId: String): Job = serverChange { it.deleteRole(spaceId, roleId) }
    /** Moves one of the space's own roles [delta] places (-1 up, +1 down); the Admin role and @everyone keep theirs. */
    fun moveRole(space: Space, roleId: String, delta: Int): Job = serverChange { api ->
        val own = space.roles.filter { it.builtIn == null }.sortedBy { it.position }.map { it.id }.toMutableList()
        val at = own.indexOf(roleId)
        val to = at + delta
        if (at >= 0 && to in own.indices) {
            own.add(to, own.removeAt(at))
            api.orderRoles(space.id, own)
        }
    }
    fun setMemberRoles(spaceId: String, personId: String, roleIds: List<String>): Job = serverChange { it.setMemberRoles(spaceId, personId, roleIds) }

    private fun serverChange(action: suspend (RelayApi) -> Unit): Job = scope.launch {
        if (serverAction(action)) quietly { fetch() }
    }

    /** Runs a server action the user started; a refusal becomes the [notice] in the server copy ([Messages.serverError]). */
    private suspend fun serverAction(block: suspend (RelayApi) -> Unit): Boolean {
        try {
            block(requireApi())
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: RelayException) {
            _notice.value = Messages.serverError(e)
            if (e.kind == RelayErrorKind.UNAUTHORIZED) onUnauthorized()
            return false
        }
    }

    fun dismissJoin() { if (joinJob?.isActive != true) _join.value = JoinUi.Idle }

    fun remove(spaceId: String, deviceId: String): Job = change { it.removeMember(spaceId, deviceId) }
    fun leave(spaceId: String): Job = change { it.leaveSpace(spaceId) }
    fun rename(spaceId: String, name: String): Job = change { it.renameSpace(spaceId, name) }
    fun makeAdmin(spaceId: String, deviceId: String): Job = change { it.transferAdmin(spaceId, deviceId) }
    fun takeOver(spaceId: String): Job = change { it.takeOverAdmin(spaceId) }
    fun delete(spaceId: String): Job = change {
        deletedHere += spaceId
        try { it.deleteSpace(spaceId) } catch (e: Exception) { deletedHere -= spaceId; throw e }
    }

    /** The relay says [space] is gone (this device deleted it, or its admin did). Returns whether to tell the user. */
    fun onSpaceDeleted(space: SpaceRef): Boolean {
        if (_invite.value?.spaceId == space.id) _invite.value = null
        _spaces.value = _spaces.value.filter { it.id != space.id }
        refresh()
        return !deletedHere.remove(space.id)
    }

    /** Forgets everything (the registration was reset or the relay changed). */
    fun clear() {
        _spaces.value = emptyList(); _invite.value = null; _join.value = JoinUi.Idle; _notice.value = null
        _serverInvites.value = emptyMap(); _createdLink.value = null
    }

    fun dismissNotice() { _notice.value = null }

    /** Shows a refusal of a server action taken elsewhere (the channel menu's pins) as the notice. */
    fun report(e: RelayException) { _notice.value = Messages.serverError(e) }

    private fun change(action: suspend (RelayApi) -> Unit): Job = scope.launch {
        if (guarded { action(requireApi()) }) { quietly { fetch() }; onPeersAffected() }
    }

    private fun requireApi(): RelayApi = api() ?: throw RelayException(RelayErrorKind.NETWORK, "no relay configured")

    private suspend fun fetch() {
        val list = requireApi().spaces()
        _spaces.value = list
        onSpacesLoaded(list)
        if (_invite.value?.let { inv -> list.none { it.id == inv.spaceId } } == true) _invite.value = null
    }

    private suspend fun fetchInvite(spaceId: String) {
        val code = requireApi().createJoinCode(spaceId)
        // Counted down locally from the moment the code arrived, so a skewed PC clock cannot shorten it.
        _invite.value = InviteUi(spaceId, code, clock() + Limits.PAIRING_TTL_MS)
    }

    /** Runs [block] for a refresh nobody asked for: no notice on failure, only a rejected token is passed on. */
    private suspend fun quietly(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: RelayException) {
            if (e.kind == RelayErrorKind.UNAUTHORIZED) onUnauthorized()
        }
    }

    /** Runs [block] for an action the user started; a failure becomes the [notice]. Returns whether it worked. */
    private suspend fun guarded(block: suspend () -> Unit): Boolean {
        try {
            block()
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: RelayException) {
            _notice.value = spaceErrorCopy(e) ?: if (e.kind == RelayErrorKind.NETWORK) NO_CONNECTION else GENERIC
            if (e.kind == RelayErrorKind.UNAUTHORIZED) onUnauthorized()
            return false
        }
    }
}
