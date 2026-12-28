package app.mjolnir.client

import app.mjolnir.protocol.Account
import app.mjolnir.protocol.Attachment
import app.mjolnir.protocol.ChangePinRequest
import app.mjolnir.protocol.CreateAccountRequest
import app.mjolnir.protocol.MyDevice
import app.mjolnir.protocol.SessionResponse
import app.mjolnir.protocol.SignInRequest
import app.mjolnir.protocol.ChatInvite
import app.mjolnir.protocol.ChatMessage
import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.ChatSync
import app.mjolnir.protocol.Receipt
import app.mjolnir.protocol.ClaimResponse
import app.mjolnir.protocol.CodeKind
import app.mjolnir.protocol.Delivery
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.PairingCodeResponse
import app.mjolnir.protocol.PairingState
import app.mjolnir.protocol.PairingStatus
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.RegisterResponse
import app.mjolnir.protocol.RelayUpdateStatus
import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.RoomResponse
import app.mjolnir.protocol.RoomStatus
import app.mjolnir.protocol.SendRequest
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.SendResponse
import app.mjolnir.protocol.Space
import app.mjolnir.protocol.Tab
import app.mjolnir.protocol.FileRef
import app.mjolnir.protocol.UploadStatus
import app.mjolnir.protocol.VoiceRoom
import app.mjolnir.protocol.VoiceRoster
import app.mjolnir.protocol.Access
import app.mjolnir.protocol.Category
import app.mjolnir.protocol.CreateRoleRequest
import app.mjolnir.protocol.Invite
import app.mjolnir.protocol.InviteCode
import app.mjolnir.protocol.Permission
import app.mjolnir.protocol.Role
import app.mjolnir.protocol.UpdateRoleRequest
import app.mjolnir.client.voice.VoiceLink
import app.mjolnir.protocol.safeFileName
import app.mjolnir.protocol.safeRelativePath
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow

class FakeRelayApi : RelayApi {
    var registerResult = RegisterResponse("dev-1", "tok-1")
    val registerCalls = mutableListOf<Pair<String, DeviceKind>>()
    /**
     * Who this fake's caller is in spaces, chats and voice: the person (an account id on an accounts relay). [me] answers
     * with it too, unless [myDeviceId] gives the device a different id, as a device signed in to an account has.
     */
    var me = Peer("dev-1", "Me", DeviceKind.PC)
    /** This device's own id when it differs from the person's ([me]'s): what [me] answers. */
    var myDeviceId: String? = null
    val peers = mutableListOf<Peer>()
    val unpaired = mutableListOf<String>()
    val inbox = mutableListOf<Delivery>()
    val acked = mutableListOf<String>()
    val sent = mutableListOf<SendRequest>()
    var pairingCodeResult = PairingCodeResponse("ABC123", Long.MAX_VALUE)
    var onSend: suspend (SendRequest) -> SendResponse = { SendResponse("del-${sent.size}") }
    var onClaim: suspend (String) -> ClaimResponse = { ClaimResponse("pair-1", Peer("owner", "Owner", DeviceKind.PC)) }
    val claimExpects = mutableListOf<CodeKind>()
    val statuses = ArrayDeque<PairingStatus>()
    val accepted = mutableListOf<String>()
    val rejected = mutableListOf<String>()
    val pushTokens = mutableListOf<String>()
    val events = MutableSharedFlow<RelayEvent>(extraBufferCapacity = 64)
    var failAllWith: RelayException? = null

    /** Finished files by id; [downloadFile] serves from here. */
    val blobs: MutableMap<String, ByteArray> = mutableMapOf()
    /** Open upload sessions by upload id. */
    val sessions: MutableMap<String, ByteArrayOutputStream> = mutableMapOf()
    /** Completed uploads, in order. */
    val uploads: MutableList<FileRef> = mutableListOf()
    /** Every [chatFileRange] call (file id, from, to), in order. */
    val chatRanges: MutableList<Triple<String, Long, Long>> = java.util.Collections.synchronizedList(mutableListOf())
    /** Pins by space, as the relay holds them for [me]. */
    val spacePins: MutableMap<String, List<String>> = mutableMapOf()
    /** What the relay keeps of a [setPins] (the real one drops what the person can't see). */
    var pinsFilter: (List<String>) -> List<String> = { it }
    /** The file id of every [downloadChatFile] call, in order. */
    val chatDownloads: MutableList<String> = mutableListOf()
    /** Thrown by every [uploadChunk] while set. */
    var failUploadsWith: RelayException? = null
    private val sessionMeta = mutableMapOf<String, Triple<String, String, Long>>()
    private var nextUpload = 0

    /** Stores [bytes] as a finished file and returns its ref with the correct size and SHA-256. */
    fun putBlob(id: String, relativePath: String, bytes: ByteArray): FileRef {
        val path = safeRelativePath(relativePath)
        blobs[id] = bytes
        return FileRef(id, safeFileName(path), bytes.size.toLong(), "application/octet-stream", sha256(bytes), path)
    }

    /** Forgets finished file or open session [id], as the relay does after its unsent-file / session TTL. */
    fun expire(id: String) {
        blobs.remove(id); uploads.removeAll { it.id == id }; sessions.remove(id)
    }

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun complete(id: String): FileRef {
        val (path, mime, _) = sessionMeta.getValue(id)
        val bytes = sessions.remove(id)!!.toByteArray()
        val ref = putBlob(id, path, bytes).copy(mimeType = mime)
        uploads += ref
        return ref
    }

    private fun check() { failAllWith?.let { throw it } }

    override suspend fun register(name: String, kind: DeviceKind): RegisterResponse {
        check(); registerCalls += name to kind; return registerResult
    }
    override suspend fun me(): Peer { check(); return myDeviceId?.let { me.copy(deviceId = it) } ?: me }
    override suspend fun rename(name: String): Peer { check(); me = me.copy(name = name); return me }
    override suspend fun setPushToken(pushToken: String) { check(); pushTokens += pushToken }
    override suspend fun createPairingCode(): PairingCodeResponse { check(); return pairingCodeResult }
    override suspend fun claimPairingCode(code: String, expect: CodeKind): ClaimResponse { check(); claimExpects += expect; return onClaim(code) }
    override suspend fun pairingStatus(pairingId: String): PairingStatus {
        check()
        if (statuses.isEmpty()) return PairingStatus(PairingState.PENDING)
        return if (statuses.size > 1) statuses.removeFirst() else statuses.first()
    }
    override suspend fun acceptPairing(pairingId: String) { check(); accepted += pairingId }
    override suspend fun rejectPairing(pairingId: String) { check(); rejected += pairingId }
    override suspend fun peers(): List<Peer> { check(); return peers.toList() }
    override suspend fun unpair(deviceId: String) { check(); unpaired += deviceId; peers.removeAll { it.deviceId == deviceId } }
    override suspend fun send(to: String, tabs: List<Tab>, fileIds: List<String>, spaceId: String?): SendResponse {
        check()
        val request = SendRequest(to, tabs, fileIds, spaceId)
        sent += request
        return onSend(request)
    }
    /** In-memory spaces, each with [me] as a member unless removed; the fake enforces the relay's rules for them. */
    val spaceList = mutableListOf<Space>()
    private var nextSpace = 0

    /** Puts [peer] into space [spaceId] (test setup, as if they had joined). */
    fun addMember(spaceId: String, peer: Peer) = updateSpace(spaceId) { it.copy(members = it.members + peer) }

    /** Test setup: a space [id] administered by [admin], where [me] is a plain member. */
    fun asMemberOf(id: String, admin: Peer, adminSilent: Boolean = false, name: String = "Space $id") {
        spaceList += Space(id, name, admin.deviceId, listOf(admin, me), adminSilent)
    }

    private fun err(kind: RelayErrorKind, code: String) = RelayException(kind, code)

    // ---- Accounts ----

    /** What [relayMode] answers. */
    var relayMode: RelayMode = RelayMode.DEVICE
    /** The signed-in account; null: [account] answers 403 sign_in_required, as for a device from before accounts. */
    var account: Account? = null
    /** The account a [signIn] signs in to. */
    var accountOnSignIn = Account("acct-1", "sam", "Sam")
    /** The session's device id and token; a null token: the device keeps its own (a device from before accounts). */
    var sessionDeviceId = "dev-9"
    var sessionToken: String? = "tok-acct"
    /** Thrown by [signIn] and [createAccount] while set. */
    var failSignInWith: RelayException? = null
    val creates = mutableListOf<CreateAccountRequest>()
    val signIns = mutableListOf<SignInRequest>()
    val pinChanges = mutableListOf<ChangePinRequest>()
    val myDevicesList = mutableListOf<MyDevice>()
    val signedOutDevices = mutableListOf<String>()
    /** `(spaceId, personId, pin)` of every [resetPin]. */
    val pinResets = mutableListOf<Triple<String, String, String>>()

    /** The `previousToken` of every [createAccount] and [signIn], in order (failed ones too). */
    val sessionBearers = mutableListOf<String?>()

    override suspend fun relayMode(last: RelayMode): RelayMode = relayMode

    override suspend fun createAccount(req: CreateAccountRequest, previousToken: String?): SessionResponse {
        check(); sessionBearers += previousToken; failSignInWith?.let { throw it }
        creates += req
        val a = Account("acct-1", req.username, req.displayName ?: req.username)
        account = a
        return SessionResponse(sessionDeviceId, sessionToken, a)
    }

    override suspend fun signIn(req: SignInRequest, previousToken: String?): SessionResponse {
        check(); sessionBearers += previousToken; failSignInWith?.let { throw it }
        signIns += req
        account = accountOnSignIn
        return SessionResponse(sessionDeviceId, sessionToken, accountOnSignIn)
    }

    private fun signedIn(): Account = account ?: throw err(RelayErrorKind.NOT_PAIRED, "sign_in_required")

    override suspend fun account(): Account { check(); return signedIn() }

    override suspend fun renameAccount(name: String): Account {
        check(); return signedIn().copy(displayName = name.trim()).also { account = it }
    }

    override suspend fun changePin(req: ChangePinRequest) {
        check(); val a = signedIn()
        pinChanges += req
        account = a.copy(mustChangePin = false, pinResetBy = null)
    }

    override suspend fun myDevices(): List<MyDevice> { check(); signedIn(); return myDevicesList.toList() }

    override suspend fun signOutDevice(id: String) { check(); signedOutDevices += id; myDevicesList.removeAll { it.deviceId == id } }

    override suspend fun resetPin(spaceId: String, personId: String, pin: String) { check(); pinResets += Triple(spaceId, personId, pin) }

    /** What [updateRelay] and [relayUpdateStatus] answer. */
    var relayUpdate: () -> RelayUpdateStatus = { throw RelayException(RelayErrorKind.NOT_FOUND, "not_found") }
    var relayUpdatesStarted = 0
    override suspend fun updateRelay(): RelayUpdateStatus { check(); return relayUpdate().also { relayUpdatesStarted++ } }
    override suspend fun relayUpdateStatus(): RelayUpdateStatus { check(); return relayUpdate() }

    private fun updateSpace(id: String, change: (Space) -> Space): Space {
        val index = spaceList.indexOfFirst { it.id == id }
        require(index >= 0) { "no such fake space $id" }
        return change(spaceList[index]).also { spaceList[index] = it }
    }

    /** The space if [me] is a member (else NOT_FOUND). */
    private fun memberSpace(id: String): Space =
        spaceList.find { it.id == id && it.members.any { m -> m.deviceId == me.deviceId } } ?: throw err(RelayErrorKind.NOT_FOUND, "not_found")

    private fun adminSpace(id: String): Space =
        memberSpace(id).also { if (it.adminId != me.deviceId) throw err(RelayErrorKind.NOT_PAIRED, "not_admin") }

    private fun validName(raw: String): String =
        raw.trim().takeIf { it.isNotEmpty() && it.length <= Limits.MAX_SPACE_NAME_LENGTH && it.none(Char::isISOControl) }
            ?: throw err(RelayErrorKind.INVALID, "invalid_name")

    override suspend fun createSpace(name: String): Space {
        check()
        val valid = validName(name)
        return Space("space-${++nextSpace}", valid, me.deviceId, listOf(me), false).also { spaceList += it }
    }

    override suspend fun spaces(): List<Space> { check(); return spaceList.filter { s -> s.members.any { it.deviceId == me.deviceId } } }

    override suspend fun renameSpace(id: String, name: String): Space {
        check(); adminSpace(id)
        val valid = validName(name)
        return updateSpace(id) { it.copy(name = valid) }
    }

    override suspend fun deleteSpace(id: String) { check(); adminSpace(id); spaceList.removeAll { it.id == id }; chatState.onSpaceDeleted(id) }

    // ---- Servers ----

    /** Active invite links, newest last. Each gets [pairingCodeResult]'s code while no active one has it, else `INV00002`, ... */
    val invitesList = mutableListOf<Invite>()
    val revokedInvites = mutableListOf<String>()
    /** What [joinServerInvite] joins, by invite code (test setup: [offerInvite]). */
    val joinable = mutableMapOf<String, Space>()
    /** The codes [joinServerInvite] was given (extracted from links), in order. */
    val joinedCodes = mutableListOf<String>()
    /** Every [setIdle], in order. */
    val idleReports: MutableList<Boolean> = java.util.Collections.synchronizedList(mutableListOf())
    /** The last-input time of every [setIdle] (null when none was sent), in order. */
    val idleLastActive: MutableList<Long?> = java.util.Collections.synchronizedList(mutableListOf())
    /** The relay's clock for invites. */
    var invitesNowMs = 0L
    private var nextInvite = 0
    private var nextCategory = 0
    private var nextRole = 0

    /** Test setup: invite [code] joins [space] (adding [me] to it). */
    fun offerInvite(code: String, space: Space) { joinable[code] = space }

    private fun permitted(space: Space, p: Permission) {
        if (!Permissions.can(space, p, me.deviceId)) throw err(RelayErrorKind.NOT_PAIRED, "missing_permission")
    }

    override suspend fun createInvite(spaceId: String, expiresInMinutes: Int?, maxUses: Int?): Invite {
        check()
        val space = memberSpace(spaceId)
        permitted(space, Permission.CREATE_INVITES)
        if (invitesList.count { it.spaceId == spaceId } >= Limits.MAX_ACTIVE_INVITES_PER_SPACE) throw err(RelayErrorKind.ALREADY_SENT, "too_many_invites")
        nextInvite++
        val code = if (invitesList.none { it.code == pairingCodeResult.code }) pairingCodeResult.code else "INV%05d".format(nextInvite)
        return Invite(code, spaceId, me, 0, maxUses, expiresInMinutes?.let { invitesNowMs + it * 60_000L }, invitesNowMs).also { invitesList += it }
    }

    /** Every space [createJoinCode] was asked for, in order: the old 5-minute code flow. */
    val joinCodeSpaces = mutableListOf<String>()

    override suspend fun createJoinCode(spaceId: String): String {
        check()
        memberSpace(spaceId)
        joinCodeSpaces += spaceId
        return pairingCodeResult.code
    }

    override suspend fun invites(spaceId: String): List<Invite> {
        check()
        val space = memberSpace(spaceId)
        val all = invitesList.filter { it.spaceId == spaceId }
        return if (Permissions.can(space, Permission.MANAGE_CHANNELS, me.deviceId)) all.reversed() else all.filter { it.createdBy.deviceId == me.deviceId }.reversed()
    }

    override suspend fun revokeInvite(code: String) {
        check()
        val invite = invitesList.find { it.code == code } ?: throw err(RelayErrorKind.NOT_FOUND, "not_found")
        if (!Permissions.canRevoke(memberSpace(invite.spaceId), me.deviceId, invite)) throw err(RelayErrorKind.NOT_PAIRED, "missing_permission")
        invitesList.remove(invite); revokedInvites += code
    }

    override suspend fun joinServerInvite(codeOrLink: String): Space {
        check()
        val code = InviteCode.extract(codeOrLink) ?: throw err(RelayErrorKind.INVALID, NOT_AN_INVITE_CODE)
        joinedCodes += code
        val offered = joinable[code] ?: throw err(RelayErrorKind.INVALID, INVITE_EXPIRED_CODE)
        val existing = spaceList.find { it.id == offered.id }
        if (existing == null) spaceList += offered.copy(members = offered.members.filter { it.deviceId != me.deviceId } + me)
        else if (existing.members.none { it.deviceId == me.deviceId }) updateSpace(offered.id) { it.copy(members = it.members + me) }
        return spaceList.first { it.id == offered.id }
    }

    override suspend fun setIdle(idle: Boolean, lastActiveAtMs: Long?) { check(); idleReports += idle; idleLastActive += lastActiveAtMs }

    override fun inviteLink(code: String): String = "$fileRequestBase/i/$code"

    override suspend fun createCategory(spaceId: String, name: String): Category {
        check(); val space = memberSpace(spaceId); permitted(space, Permission.MANAGE_CHANNELS)
        val c = Category("cat-${++nextCategory}", validName(name), space.categories.size)
        updateSpace(spaceId) { it.copy(categories = it.categories + c) }
        return c
    }

    private fun category(spaceId: String, categoryId: String): Category =
        memberSpace(spaceId).categories.find { it.id == categoryId } ?: throw err(RelayErrorKind.NOT_FOUND, "not_found")

    private fun Access?.after(change: AccessUpdate): Access? = when (change) {
        AccessUpdate.Keep -> this
        AccessUpdate.Unlock -> null
        is AccessUpdate.Lock -> change.access
    }

    override suspend fun updateCategory(spaceId: String, categoryId: String, name: String?, position: Int?, access: AccessUpdate): Category {
        check(); permitted(memberSpace(spaceId), Permission.MANAGE_CHANNELS)
        val c = category(spaceId, categoryId)
        val renamed = c.copy(name = name?.let(::validName) ?: c.name, access = c.access.after(access))
        updateSpace(spaceId) { s ->
            val others = s.categories.filter { it.id != categoryId }.sortedBy { it.position }.toMutableList()
            others.add((position ?: c.position).coerceIn(0, others.size), renamed)
            s.copy(categories = others.mapIndexed { i, cat -> cat.copy(position = i) })
        }
        return category(spaceId, categoryId)
    }

    override suspend fun deleteCategory(spaceId: String, categoryId: String) {
        check(); permitted(memberSpace(spaceId), Permission.MANAGE_CHANNELS)
        category(spaceId, categoryId)
        val used = chatState.list(spaceId).any { it.categoryId == categoryId } || voiceRoomsBySpace[spaceId].orEmpty().any { it.categoryId == categoryId }
        if (used) throw err(RelayErrorKind.ALREADY_SENT, "category_not_empty")
        updateSpace(spaceId) { s -> s.copy(categories = s.categories.filter { it.id != categoryId }.sortedBy { it.position }.mapIndexed { i, c -> c.copy(position = i) }) }
    }

    /** `(id, categoryId, position, access)` of every [placeChat] and [placeRoom], in order. */
    val placements = mutableListOf<Placement>()
    data class Placement(val id: String, val categoryId: String?, val position: Int?, val access: AccessUpdate)

    override suspend fun placeChat(chatId: String, categoryId: String?, position: Int?, access: AccessUpdate): ChatSummary {
        check(); placements += Placement(chatId, categoryId, position, access)
        return chatState.place(chatId, categoryId, position) { it.after(access) }
    }

    override suspend fun placeRoom(roomId: String, categoryId: String?, position: Int?, access: AccessUpdate): VoiceRoom {
        check(); placements += Placement(roomId, categoryId, position, access)
        val room = voiceRoom(roomId)
        permitted(memberSpace(room.spaceId), Permission.MANAGE_CHANNELS)
        val moved = room.copy(categoryId = categoryId ?: room.categoryId, position = position ?: room.position, access = room.access.after(access))
        val list = voiceRoomsBySpace.getValue(room.spaceId)
        list[list.indexOfFirst { it.id == roomId }] = moved
        return moved
    }

    private fun renumber(roles: List<Role>): List<Role> = roles.mapIndexed { i, r -> r.copy(position = i) }

    override suspend fun createRole(spaceId: String, req: CreateRoleRequest): Role {
        check(); val space = memberSpace(spaceId); permitted(space, Permission.MANAGE_ROLES)
        if (space.roles.size >= Limits.MAX_ROLES_PER_SPACE) throw err(RelayErrorKind.ALREADY_SENT, "too_many_roles")
        val role = Role("role-${++nextRole}", req.name.trim(), req.color, 0, req.showSeparately, req.permissions)
        val sorted = space.roles.sortedBy { it.position }
        val at = sorted.indexOfFirst { it.builtIn == BUILT_IN_EVERYONE }.takeIf { it >= 0 } ?: sorted.size
        val next = renumber(sorted.toMutableList().also { it.add(at, role) })
        updateSpace(spaceId) { it.copy(roles = next) }
        return next.first { it.id == role.id }
    }

    override suspend fun updateRole(spaceId: String, roleId: String, req: UpdateRoleRequest): Role {
        check(); val space = memberSpace(spaceId); permitted(space, Permission.MANAGE_ROLES)
        val role = space.roles.find { it.id == roleId } ?: throw err(RelayErrorKind.NOT_FOUND, "not_found")
        val changed = role.copy(
            name = req.name ?: role.name, color = req.color ?: role.color,
            permissions = req.permissions ?: role.permissions, showSeparately = req.showSeparately ?: role.showSeparately,
        )
        updateSpace(spaceId) { s -> s.copy(roles = s.roles.map { if (it.id == roleId) changed else it }) }
        return changed
    }

    override suspend fun deleteRole(spaceId: String, roleId: String) {
        check(); val space = memberSpace(spaceId); permitted(space, Permission.MANAGE_ROLES)
        updateSpace(spaceId) { s ->
            s.copy(roles = renumber(s.roles.filter { it.id != roleId }.sortedBy { it.position }), memberRoles = s.memberRoles.mapValues { (_, ids) -> ids - roleId })
        }
    }

    override suspend fun orderRoles(spaceId: String, roleIds: List<String>): List<Role> {
        check(); val space = memberSpace(spaceId); permitted(space, Permission.MANAGE_ROLES)
        val sorted = space.roles.sortedBy { it.position }
        val own = roleIds.mapNotNull { id -> sorted.find { it.id == id && it.builtIn == null } }
        val next = renumber(sorted.filter { it.builtIn == BUILT_IN_ADMIN } + own + sorted.filter { it.builtIn == null && it !in own } + sorted.filter { it.builtIn == BUILT_IN_EVERYONE })
        updateSpace(spaceId) { it.copy(roles = next) }
        return next
    }

    /** `(spaceId, personId, roleIds)` of every [setMemberRoles]. */
    val memberRoleChanges = mutableListOf<Triple<String, String, List<String>>>()

    override suspend fun setMemberRoles(spaceId: String, personId: String, roleIds: List<String>): Space {
        check(); val space = memberSpace(spaceId); permitted(space, Permission.MANAGE_ROLES)
        memberRoleChanges += Triple(spaceId, personId, roleIds)
        return updateSpace(spaceId) { it.copy(memberRoles = it.memberRoles + (personId to roleIds)) }
    }

    override suspend fun removeMember(spaceId: String, deviceId: String) {
        check()
        val space = memberSpace(spaceId)
        if (deviceId != me.deviceId && space.adminId != me.deviceId && !Permissions.canKick(space, me.deviceId, deviceId)) throw err(RelayErrorKind.NOT_PAIRED, "not_admin")
        if (space.members.none { it.deviceId == deviceId }) throw err(RelayErrorKind.NOT_FOUND, "not_found")
        if (deviceId == space.adminId) throw err(RelayErrorKind.ALREADY_SENT, "admin_must_transfer")
        updateSpace(spaceId) { it.copy(members = it.members.filter { m -> m.deviceId != deviceId }) }
        chatState.onLeftSpace(spaceId, deviceId)
    }

    override suspend fun transferAdmin(spaceId: String, deviceId: String): Space {
        check(); val space = adminSpace(spaceId)
        if (space.members.none { it.deviceId == deviceId }) throw err(RelayErrorKind.NOT_FOUND, "not_found")
        return updateSpace(spaceId) { it.copy(adminId = deviceId, adminSilent = if (deviceId == me.deviceId) false else it.adminSilent) }
    }

    override suspend fun takeOverAdmin(spaceId: String): Space {
        check(); val space = memberSpace(spaceId)
        if (space.adminId == me.deviceId || !space.adminSilent) {
            throw err(RelayErrorKind.ALREADY_SENT, "admin_active")
        }
        return updateSpace(spaceId) { it.copy(adminId = me.deviceId, adminSilent = false) }
    }

    /** In-memory chats with the relay's rules and error codes, for the viewer [me]. */
    val chatState = FakeChats(this)
    /** `(chatId, sinceRev)` of every [syncChat] call. */
    val syncCalls get() = chatState.syncCalls
    val postCalls get() = chatState.postCalls
    /** The number of the [syncChat] call (1-based, counting all) that fails with a network error. */
    var failSyncOnCall: Int? by chatState::failSyncOnCall
    var failSeen: Boolean by chatState::failSeen

    /** Test setup: an open channel of [spaceId] created by [owner]; everyone in the space is in it. */
    fun addChannel(spaceId: String, name: String, owner: Peer = me): String = chatState.addChannel(spaceId, name, owner)
    /** Test setup: a chat in [spaceId] (rev 0) owned by [owner] with [members] (the owner is always one); returns its id. */
    fun addChat(spaceId: String, name: String, owner: Peer = me, members: List<Peer> = listOf(owner)): String = chatState.add(spaceId, name, owner, members)
    /** Test setup: [author] posts to [chatId] as someone other than the viewer. */
    fun incoming(chatId: String, author: Peer, text: String?, mentions: List<String> = emptyList(), attachments: List<Attachment> = emptyList()): ChatMessage =
        chatState.incoming(chatId, author, text, mentions, attachments)
    /** The returned receipt is what the relay's `ChatChanged(receipts)` event would carry. */
    fun incomingSeen(chatId: String, by: Peer, rev: Long): Receipt? = chatState.incomingSeen(chatId, by, rev)
    fun incomingRead(chatId: String, by: Peer, rev: Long): Receipt? = chatState.incomingRead(chatId, by, rev)
    /** What the viewer reported to the relay: `(chatId, rev)` per [markChatSeen] / [markChatRead] call, in order. */
    val seenCalls get() = chatState.seenCalls
    val readCalls get() = chatState.readCalls
    fun seenRevOf(chatId: String): Long = chatState.seenRev(chatId)
    fun incomingEdit(chatId: String, msgId: String, text: String, mentions: List<String>? = null) = chatState.incomingEdit(chatId, msgId, text, mentions)
    fun incomingDelete(chatId: String, msgId: String) = chatState.incomingDelete(chatId, msgId)
    /** Test setup: the chat disappears (someone deleted it). */
    fun dropChat(chatId: String) = chatState.drop(chatId)
    /** Test setup: member [by] invites [inviteeId] to [chatId]. */
    fun invitedBy(by: Peer, chatId: String, inviteeId: String): ChatInvite = chatState.invitedBy(by, chatId, inviteeId)
    /** The viewer's read marker in [chatId]. */
    fun readRevOf(chatId: String): Long = chatState.readRev(chatId)

    override suspend fun chats(spaceId: String): List<ChatSummary> { check(); return chatState.list(spaceId) }
    override suspend fun createChat(spaceId: String, name: String): ChatSummary { check(); return chatState.create(spaceId, name) }
    override suspend fun createChannel(spaceId: String, name: String): ChatSummary { check(); return chatState.createChannel(spaceId, name) }
    override suspend fun setChatMuted(chatId: String, muted: Boolean): ChatSummary { check(); return chatState.setMuted(chatId, muted) }
    override suspend fun renameChat(id: String, name: String): ChatSummary { check(); return chatState.rename(id, name) }
    override suspend fun deleteChat(id: String) { check(); chatState.delete(id) }
    override suspend fun inviteToChat(chatId: String, deviceId: String): ChatInvite { check(); return chatState.inviteTo(chatId, deviceId) }
    override suspend fun chatInvites(): List<ChatInvite> { check(); return chatState.invitesForMe() }
    override suspend fun approveInvite(id: String) { check(); chatState.approve(id) }
    override suspend fun denyInvite(id: String) { check(); chatState.deny(id) }
    override suspend fun joinInvite(id: String): ChatSummary { check(); return chatState.join(id) }
    override suspend fun declineInvite(id: String) { check(); chatState.decline(id) }
    override suspend fun transferChatOwner(chatId: String, deviceId: String): ChatSummary { check(); return chatState.transferOwner(chatId, deviceId) }
    override suspend fun removeChatMember(chatId: String, deviceId: String) { check(); chatState.removeMember(chatId, deviceId) }
    override suspend fun adminJoinChat(chatId: String): ChatSummary { check(); return chatState.adminJoin(chatId) }
    override suspend fun syncChat(chatId: String, sinceRev: Long): ChatSync { check(); return chatState.sync(chatId, sinceRev).also { chatState.syncGate?.await() } }
    override suspend fun postMessage(chatId: String, text: String?, mentions: List<String>, attachments: List<Attachment>): ChatMessage {
        check(); return chatState.post(chatId, text, mentions, attachments)
    }
    override suspend fun editMessage(chatId: String, msgId: String, text: String, mentions: List<String>): ChatMessage { check(); return chatState.edit(chatId, msgId, text, mentions) }
    override suspend fun deleteMessage(chatId: String, msgId: String) { check(); chatState.deleteMessage(chatId, msgId) }
    override suspend fun markChatRead(chatId: String, rev: Long) { check(); chatState.markRead(chatId, rev) }
    override suspend fun markChatSeen(chatId: String, rev: Long) { check(); chatState.markSeen(chatId, rev) }
    override suspend fun messageReceipts(chatId: String, msgId: String) = run { check(); chatState.messageReceipts(chatId, msgId) }

    // ---- Friends, DMs and calls ----

    /** The viewer's friends, requests and blocks: what [friends] answers. */
    val friendList = mutableListOf<Peer>()
    val incomingRequests = mutableListOf<app.mjolnir.protocol.FriendRequest>()
    val outgoingRequests = mutableListOf<app.mjolnir.protocol.FriendRequest>()
    val blockedList = mutableListOf<Peer>()
    /** People who accept friend requests, by username. */
    val people = mutableMapOf<String, Peer>()
    /** How many times [friends] and [dms] were asked. */
    var friendCalls = 0
        private set
    var dmListCalls = 0
        private set
    /** `(action, chatId)` of every call action: "start", "accept", "decline". */
    val callActions = mutableListOf<Pair<String, String>>()
    private var nextRequest = 0

    /** Test setup: [peer] is a friend of the viewer. */
    fun addFriend(peer: Peer) { friendList += peer }
    /** Test setup: [from] asks the viewer to be friends. */
    fun requestFrom(from: Peer): app.mjolnir.protocol.FriendRequest =
        app.mjolnir.protocol.FriendRequest("fr-${++nextRequest}", from, me, 0).also { incomingRequests += it }

    private fun view() = app.mjolnir.protocol.FriendsView(friendList.toList(), incomingRequests.toList(), outgoingRequests.toList(), blockedList.toList())

    override suspend fun friends(): app.mjolnir.protocol.FriendsView { check(); friendCalls++; return view() }
    override suspend fun sendFriendRequest(username: String): app.mjolnir.protocol.FriendsView {
        check()
        val to = people[username] ?: throw err(RelayErrorKind.NOT_FOUND, "no_such_user")
        if (friendList.any { it.deviceId == to.deviceId }) throw err(RelayErrorKind.ALREADY_SENT, "already_friends")
        val theirs = incomingRequests.firstOrNull { it.from.deviceId == to.deviceId }
        if (theirs != null) { incomingRequests -= theirs; friendList += to }
        else if (outgoingRequests.none { it.to.deviceId == to.deviceId }) outgoingRequests += app.mjolnir.protocol.FriendRequest("fr-${++nextRequest}", me, to, 0)
        return view()
    }
    override suspend fun acceptFriendRequest(requestId: String): app.mjolnir.protocol.FriendsView {
        check()
        val r = incomingRequests.firstOrNull { it.id == requestId } ?: throw err(RelayErrorKind.NOT_FOUND, "not_found")
        incomingRequests -= r; friendList += r.from
        return view()
    }
    override suspend fun declineFriendRequest(requestId: String): app.mjolnir.protocol.FriendsView {
        check(); if (!incomingRequests.removeAll { it.id == requestId }) throw err(RelayErrorKind.NOT_FOUND, "not_found"); return view()
    }
    override suspend fun cancelFriendRequest(requestId: String): app.mjolnir.protocol.FriendsView {
        check(); if (!outgoingRequests.removeAll { it.id == requestId }) throw err(RelayErrorKind.NOT_FOUND, "not_found"); return view()
    }
    override suspend fun unfriend(personId: String): app.mjolnir.protocol.FriendsView {
        check(); if (!friendList.removeAll { it.deviceId == personId }) throw err(RelayErrorKind.NOT_FOUND, "not_found"); return view()
    }
    override suspend fun block(personId: String): app.mjolnir.protocol.FriendsView {
        check()
        val who = (friendList + incomingRequests.map { it.from } + outgoingRequests.map { it.to } + people.values).firstOrNull { it.deviceId == personId }
            ?: throw err(RelayErrorKind.NOT_FOUND, "no_such_user")
        friendList.removeAll { it.deviceId == personId }
        incomingRequests.removeAll { it.from.deviceId == personId }; outgoingRequests.removeAll { it.to.deviceId == personId }
        if (blockedList.none { it.deviceId == personId }) blockedList += who
        return view()
    }
    override suspend fun unblock(personId: String): app.mjolnir.protocol.FriendsView {
        check(); if (!blockedList.removeAll { it.deviceId == personId }) throw err(RelayErrorKind.NOT_FOUND, "not_found"); return view()
    }
    override suspend fun dms(): List<ChatSummary> { check(); dmListCalls++; return chatState.dms() }
    override suspend fun openDm(personId: String): ChatSummary { check(); return chatState.openDm(personId) }
    override suspend fun createGroupDm(personIds: List<String>, name: String?): ChatSummary { check(); return chatState.createGroupDm(personIds, name) }
    override suspend fun addGroupDmMember(chatId: String, personId: String): ChatSummary { check(); return chatState.addGroupDmMember(chatId, personId) }
    override suspend fun startCall(chatId: String): app.mjolnir.protocol.CallResponse { check(); callActions += "start" to chatId; return app.mjolnir.protocol.CallResponse("call-$chatId") }
    override suspend fun acceptCall(chatId: String): app.mjolnir.protocol.CallResponse { check(); callActions += "accept" to chatId; return app.mjolnir.protocol.CallResponse("call-$chatId") }
    override suspend fun declineCall(chatId: String) { check(); callActions += "decline" to chatId }

    /** In-memory voice rooms by space, in creation order. */
    val voiceRoomsBySpace: MutableMap<String, MutableList<VoiceRoom>> = mutableMapOf()
    /** While true, [voiceRooms] answers like a relay without voice rooms (a bare 404). */
    var voiceRoomsOutdated = false
    /** Every link [openVoice] opened, in order. */
    val voiceLinks: MutableList<FakeVoiceLink> = java.util.Collections.synchronizedList(mutableListOf())
    private var nextVoiceRoom = 0

    /** Test setup: a voice room in [spaceId] created by [creator]. */
    fun addVoiceRoom(spaceId: String, name: String, creator: Peer = me): VoiceRoom =
        VoiceRoom("vr-${++nextVoiceRoom}", spaceId, name, creator.deviceId).also { voiceRoomsBySpace.getOrPut(spaceId) { mutableListOf() } += it }

    private fun voiceRoom(id: String): VoiceRoom =
        voiceRoomsBySpace.values.flatten().find { it.id == id }?.also { memberSpace(it.spaceId) } ?: throw err(RelayErrorKind.NOT_FOUND, "not_found")

    private fun manageableVoiceRoom(id: String): VoiceRoom = voiceRoom(id).also { r ->
        if (!canManageRoom(r, me.deviceId, memberSpace(r.spaceId))) throw err(RelayErrorKind.NOT_PAIRED, "not_owner")
    }

    override suspend fun voiceRooms(spaceId: String): List<VoiceRoom> {
        check()
        if (voiceRoomsOutdated) throw err(RelayErrorKind.RELAY_OUTDATED, "HTTP 404")
        memberSpace(spaceId)
        return voiceRoomsBySpace[spaceId].orEmpty().toList()
    }

    override suspend fun createVoiceRoom(spaceId: String, name: String): VoiceRoom {
        check(); memberSpace(spaceId)
        return addVoiceRoom(spaceId, validName(name))
    }

    override suspend fun renameVoiceRoom(id: String, name: String): VoiceRoom {
        check()
        val room = manageableVoiceRoom(id)
        val renamed = room.copy(name = validName(name))
        val list = voiceRoomsBySpace.getValue(room.spaceId)
        list[list.indexOfFirst { it.id == id }] = renamed
        return renamed
    }

    override suspend fun deleteVoiceRoom(id: String) {
        check()
        val room = manageableVoiceRoom(id)
        voiceRoomsBySpace.getValue(room.spaceId).removeAll { it.id == id }
    }

    override fun openVoice(roomId: String, onRoster: (VoiceRoster) -> Unit, onFrame: (speakerIndex: Int, seq: Int, opus: ByteArray) -> Unit): VoiceLink =
        FakeVoiceLink(roomId, onRoster, onFrame).also { voiceLinks += it }

    /** The open guest room, if any (test setup may assign it directly). */
    var room: RoomResponse? = null
    /** The guest in [room]; shown by [currentRoom]. */
    var roomGuest: Peer? = null
    /** File ids [currentRoom] reports as downloaded by the guest. */
    var roomDownloaded: List<String> = emptyList()
    /** The relay's clock as [currentRoom] reports it. */
    var serverNowEpochMs = 0L
    val endedRooms = mutableListOf<String>()
    private var nextRoom = 0

    override suspend fun openRoom(): RoomResponse {
        check()
        if (room != null) throw err(RelayErrorKind.ALREADY_SENT, "room_open")
        return RoomResponse("room-${++nextRoom}", "secret-$nextRoom", serverNowEpochMs + Limits.GUEST_ROOM_TTL_MS).also { room = it }
    }

    /** While set, [currentRoom] answers with the room as it was when called, but only once this completes. */
    var currentRoomGate: CompletableDeferred<Unit>? = null

    override suspend fun currentRoom(): RoomStatus? {
        check()
        val r = room
        val status = r?.let { RoomStatus(it.roomId, it.expiresAtEpochMs, serverNowEpochMs, roomGuest, roomDownloaded) }
        currentRoomGate?.await()
        return status
    }

    override suspend fun endRoom(id: String) {
        check()
        if (room?.roomId != id) throw err(RelayErrorKind.NOT_FOUND, "not_found")
        endedRooms += id; room = null; roomGuest = null
    }

    override suspend fun inbox(): List<Delivery> { check(); return inbox.toList() }
    override suspend fun ack(deliveryId: String) { check(); acked += deliveryId; inbox.removeAll { it.id == deliveryId } }
    override fun events(): Flow<RelayEvent> = events

    /** The call-only events ([callEvents]); tests emit into it. */
    val callEventsFlow = MutableSharedFlow<RelayEvent>(extraBufferCapacity = 64)

    override fun callEvents(): Flow<RelayEvent> = callEventsFlow

    override suspend fun createUpload(relativePath: String, mimeType: String, sizeBytes: Long): UploadStatus {
        check()
        val id = "up-${++nextUpload}"
        sessions[id] = ByteArrayOutputStream()
        sessionMeta[id] = Triple(relativePath, mimeType, sizeBytes)
        return UploadStatus(id, 0, if (sizeBytes == 0L) complete(id) else null)
    }

    override suspend fun uploadStatus(uploadId: String): UploadStatus {
        check()
        sessions[uploadId]?.let { return UploadStatus(uploadId, it.size().toLong()) }
        val ref = uploads.find { it.id == uploadId }?.takeIf { it.id in blobs }
            ?: throw RelayException(RelayErrorKind.NOT_FOUND, "not_found")
        return UploadStatus(uploadId, ref.sizeBytes, ref)
    }

    override suspend fun uploadChunk(uploadId: String, start: Long, total: Long, bytes: ByteArray, length: Int): UploadStatus {
        check()
        failUploadsWith?.let { throw it }
        val session = sessions[uploadId] ?: return uploadStatus(uploadId)
        if (start != session.size().toLong()) return UploadStatus(uploadId, session.size().toLong())
        session.write(bytes, 0, length)
        val offset = session.size().toLong()
        return UploadStatus(uploadId, offset, if (offset >= sessionMeta.getValue(uploadId).third) complete(uploadId) else null)
    }

    override suspend fun downloadFile(ref: FileRef, target: File, onProgress: (Long) -> Unit) {
        check()
        val bytes = blobs[ref.id] ?: throw RelayException(RelayErrorKind.NOT_FOUND, "not_found")
        target.absoluteFile.parentFile?.mkdirs()
        val have = if (target.isFile && target.length() <= ref.sizeBytes) target.length().toInt() else 0
        onProgress(have.toLong())
        if (have == 0) target.writeBytes(ByteArray(0))
        if (have < bytes.size) target.appendBytes(bytes.copyOfRange(minOf(have, bytes.size), bytes.size))
        onProgress(target.length())
        if (target.length() != ref.sizeBytes || sha256(target.readBytes()) != ref.sha256) {
            target.delete()
            throw RelayException(RelayErrorKind.INVALID, "hash mismatch")
        }
    }

    override suspend fun downloadChatFile(fileId: String, target: File, onProgress: (Long) -> Unit) {
        check()
        chatDownloads += fileId
        val bytes = blobs[fileId] ?: throw RelayException(RelayErrorKind.NOT_FOUND, "not_found")
        target.absoluteFile.parentFile?.mkdirs()
        target.writeBytes(bytes)
        onProgress(bytes.size.toLong())
    }

    override suspend fun chatFileRange(fileId: String, from: Long, to: Long): ByteArray {
        check()
        require(from in 0..to) { "bad range $from-$to" }
        chatRanges += Triple(fileId, from, to)
        val bytes = blobs[fileId] ?: throw RelayException(RelayErrorKind.NOT_FOUND, "not_found")
        if (from >= bytes.size) return ByteArray(0)
        return bytes.copyOfRange(from.toInt(), minOf(to + 1, bytes.size.toLong()).toInt())
    }

    override suspend fun pins(spaceId: String): List<String> { check(); return spacePins[spaceId].orEmpty() }

    override suspend fun setPins(spaceId: String, ids: List<String>): List<String> {
        check()
        val kept = pinsFilter(ids.distinct())
        spacePins[spaceId] = kept
        return kept
    }

    /** What [chatFileRequest] points at: the fake relay's address and token. */
    var fileRequestBase = "http://relay.test"
    var fileRequestToken: String? = "tok-1"

    override fun chatFileRequest(fileId: String): FileRequest {
        check()
        return FileRequest("$fileRequestBase/v1/files/$fileId", fileRequestToken?.let { mapOf("Authorization" to "Bearer $it") }.orEmpty())
    }
}

/** A voice link that records what is sent; the test plays the relay through [roster], [frame] and [drop]. */
class FakeVoiceLink(
    val roomId: String,
    private val onRoster: (VoiceRoster) -> Unit,
    private val onFrame: (speakerIndex: Int, seq: Int, opus: ByteArray) -> Unit,
) : VoiceLink {
    val sent: MutableList<Pair<Int, ByteArray>> = java.util.Collections.synchronizedList(mutableListOf())
    /** Every mute state [sendMuted] was given, in order. */
    val mutes: MutableList<Boolean> = java.util.Collections.synchronizedList(mutableListOf())
    @Volatile var closed = false
    private val reason = CompletableDeferred<String?>()
    override val closeReason: kotlinx.coroutines.Deferred<String?> = reason

    override fun send(seq: Int, opus: ByteArray) { if (!reason.isCompleted) sent += seq to opus }
    override fun sendMuted(muted: Boolean) { if (!reason.isCompleted) mutes += muted }
    override fun close() { closed = true; reason.complete(null) }

    fun roster(ids: List<String>, muted: List<String> = emptyList()) = onRoster(VoiceRoster(participants = ids, muted = muted))
    fun frame(speakerIndex: Int, seq: Int, opus: ByteArray) = onFrame(speakerIndex, seq, opus)
    /** The socket goes away: with a relay [reason], or dropped (null). */
    fun drop(reason: String? = null) { this.reason.complete(reason) }
}

fun delivery(
    id: String,
    from: Peer = Peer("ph", "Pixel 8", DeviceKind.PHONE),
    tabs: List<Tab> = listOf(Tab("https://example.com/$id")),
): Delivery = Delivery(id, from, tabs, 0)

class MemorySeen : SeenDeliveries {
    private val ids = mutableSetOf<String>()
    override fun contains(id: String) = id in ids
    override fun add(id: String) { ids += id }
}
