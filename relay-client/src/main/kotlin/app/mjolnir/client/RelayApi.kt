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
import app.mjolnir.protocol.MessageReceipt
import app.mjolnir.protocol.ClaimResponse
import app.mjolnir.protocol.CodeKind
import app.mjolnir.protocol.Space
import app.mjolnir.protocol.Delivery
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.PairingCodeResponse
import app.mjolnir.protocol.PairingStatus
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.RegisterResponse
import app.mjolnir.protocol.RelayUpdateStatus
import app.mjolnir.protocol.RoomResponse
import app.mjolnir.protocol.RoomStatus
import app.mjolnir.protocol.SendResponse
import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.Tab
import app.mjolnir.protocol.FileRef
import app.mjolnir.protocol.UploadStatus
import app.mjolnir.protocol.VoiceRoom
import app.mjolnir.protocol.VoiceRoster
import app.mjolnir.protocol.Category
import app.mjolnir.protocol.CreateRoleRequest
import app.mjolnir.protocol.Invite
import app.mjolnir.protocol.InviteCode
import app.mjolnir.protocol.Role
import app.mjolnir.protocol.UpdateRoleRequest
import app.mjolnir.protocol.Access
import app.mjolnir.protocol.CallResponse
import app.mjolnir.protocol.FriendsView
import app.mjolnir.client.voice.VoiceLink
import kotlinx.coroutines.flow.Flow
import java.io.File

/**
 * RELAY_OUTDATED: a 404 without the relay's JSON error body, i.e. a route an older relay doesn't have.
 * APP_OUTDATED: a 426 (any body), a relay that needs a newer app; retried like a network error, so queued sends survive
 * the update.
 */
enum class RelayErrorKind { UNAUTHORIZED, NOT_PAIRED, INVALID, NOT_FOUND, RATE_LIMITED, TOO_LARGE, STORAGE_FULL, ALREADY_SENT, SERVER, NETWORK, RELAY_OUTDATED, APP_OUTDATED }

/** [userMessage], when set, is a ready-made reason for the user (e.g. "Couldn't read a.jpg") that beats the kind's generic one. */
class RelayException(
    val kind: RelayErrorKind,
    message: String,
    cause: Throwable? = null,
    val userMessage: String? = null,
    /** The relay's `detail` for the error, e.g. the space name for already_member. */
    val detail: String? = null,
    /**
     * The answer came from a relay older than this app (its `Mjolnir-Relay-Version` is lower). Copy that would otherwise
     * be generic says the relay needs updating instead; see [needsRelayUpdate].
     */
    val fromOlderRelay: Boolean = false,
    /** For `locked` (too many wrong PINs): the minutes until the account may try again; see [Messages.accountError]. */
    val retryAfterMinutes: Int? = null,
) : Exception(message, cause)

/**
 * The relay wants an account first: `sign_in_required` (a device from before accounts on an accounts relay) or
 * `pin_change_required` (the account's PIN was reset). Calls refused this way work again after signing in, so queued
 * sends wait for that rather than failing.
 */
val RelayException.needsSignIn: Boolean
    get() = kind == RelayErrorKind.NOT_PAIRED && (message == AUTH_SIGN_IN_REQUIRED || message == AUTH_PIN_CHANGE_REQUIRED)

/** True when this error should show [Messages.RELAY_OUTDATED] in place of a generic error. */
val RelayException.needsRelayUpdate: Boolean get() = kind == RelayErrorKind.RELAY_OUTDATED || fromOlderRelay

/** How a category, chat or voice room's lock changes: left as it is, removed, or set to [Lock.access]. */
sealed interface AccessUpdate {
    data object Keep : AccessUpdate
    data object Unlock : AccessUpdate
    data class Lock(val access: Access) : AccessUpdate
}

/** How to fetch a file straight from the relay (e.g. for a streaming player): its [url] and the [headers] to send. */
data class FileRequest(val url: String, val headers: Map<String, String>)

interface RelayApi {
    /** The relay's mode ([probeRelayMode]); anything but the relay's own answer keeps [last]. An implementation that can't ask keeps [last]. */
    suspend fun relayMode(last: RelayMode): RelayMode = last

    // ---- Accounts (an accounts relay only; see [AccountController]). Errors carry the relay's code as the message. ----

    /**
     * Creates an account and signs this device in; a bearer from before accounts moves that device (and its data) over.
     * With no live token, [previousToken] (a revoked one) is sent as the bearer instead (see [signIn]).
     */
    suspend fun createAccount(req: CreateAccountRequest, previousToken: String? = null): SessionResponse
    /**
     * Signs in; [SessionResponse.token] null means: keep the token you have (a device from before accounts moved over).
     * With no live token, [previousToken] is sent as the bearer: a device signed out by an admin's PIN reset then comes
     * back as itself (an unknown bearer just makes a new device).
     */
    suspend fun signIn(req: SignInRequest, previousToken: String? = null): SessionResponse
    /** The signed-in account (403 sign_in_required for a device without one). */
    suspend fun account(): Account
    suspend fun renameAccount(name: String): Account
    /** [ChangePinRequest.currentPin] may be null only while the account must change its PIN. */
    suspend fun changePin(req: ChangePinRequest)
    /** This account's signed-in devices, this one marked [MyDevice.current]. */
    suspend fun myDevices(): List<MyDevice>
    /** Signs device [id] of this account out (this device too). */
    suspend fun signOutDevice(id: String)
    /** A space admin sets [personId]'s PIN; they are signed out everywhere and must change it at next sign-in. */
    suspend fun resetPin(spaceId: String, personId: String, pin: String)

    /** The relay admin only (NOT_FOUND to anyone else): starts the relay's own update, or joins the running one. See [RelayUpdateFlow]. */
    suspend fun updateRelay(): RelayUpdateStatus
    /** The relay admin only: how the relay's update went, and the version it runs. */
    suspend fun relayUpdateStatus(): RelayUpdateStatus

    suspend fun register(name: String, kind: DeviceKind): RegisterResponse
    suspend fun me(): Peer
    suspend fun rename(name: String): Peer
    suspend fun setPushToken(pushToken: String)
    suspend fun createPairingCode(): PairingCodeResponse
    /** [expect] is the kind of code the caller believes this is; the relay answers 400 wrong_kind_* when it differs. */
    suspend fun claimPairingCode(code: String, expect: CodeKind = CodeKind.PAIRING): ClaimResponse
    suspend fun pairingStatus(pairingId: String): PairingStatus
    suspend fun acceptPairing(pairingId: String)
    suspend fun rejectPairing(pairingId: String)
    suspend fun peers(): List<Peer>
    suspend fun unpair(deviceId: String)
    suspend fun send(to: String, tabs: List<Tab>, fileIds: List<String> = emptyList(), spaceId: String? = null): SendResponse

    suspend fun createSpace(name: String): Space
    suspend fun spaces(): List<Space>
    suspend fun renameSpace(id: String, name: String): Space
    suspend fun deleteSpace(id: String)
    /**
     * An invite link to [spaceId] (needs Create invites): [expiresInMinutes] one of [InviteCode.EXPIRY_MINUTES] (null:
     * never), [maxUses] one of [InviteCode.MAX_USES] (null: unlimited). 409 `too_many_invites` past 50 active links.
     */
    suspend fun createInvite(spaceId: String, expiresInMinutes: Int? = InviteCode.DEFAULT_EXPIRY_MINUTES, maxUses: Int? = null): Invite
    /**
     * The old 5-minute join code to [spaceId] (device mode and protocol-2 relays, whose invite route answers
     * `{code, expiresAtMs}`). Only the code is read, so a protocol-3 relay's [Invite] reply works too.
     */
    suspend fun createJoinCode(spaceId: String): String
    /** Admin removes [deviceId]; a member removing themselves is leaving. */
    suspend fun removeMember(spaceId: String, deviceId: String)
    suspend fun transferAdmin(spaceId: String, deviceId: String): Space
    suspend fun takeOverAdmin(spaceId: String): Space
    /**
     * Leaves [spaceId]: [removeMember] of [selfId], the person (the account id when signed in, see
     * [AccountController.selfId]). Without one it names this device, as on a relay from before accounts;
     * [RelayClient] names its signed-in account instead.
     */
    suspend fun leaveSpace(spaceId: String, selfId: String? = null) = removeMember(spaceId, selfId ?: me().deviceId)

    // ---- Servers (a relay of protocol 3 or later: [RelayMode.SERVERS]). Errors carry the relay's code as the message
    // (missing_permission, hierarchy, category_not_empty, too_many_roles, invite_expired, ...; see [Messages.serverError]).

    /** A new category at the end of [spaceId]'s (needs Manage channels). */
    suspend fun createCategory(spaceId: String, name: String): Category
    /** Renames, moves ([position], 0 first) or locks a category; only what is given changes. */
    suspend fun updateCategory(
        spaceId: String, categoryId: String, name: String? = null, position: Int? = null, access: AccessUpdate = AccessUpdate.Keep,
    ): Category
    /** Only an empty category can go (409 `category_not_empty`). */
    suspend fun deleteCategory(spaceId: String, categoryId: String)
    /** Moves chat [chatId] to another category or place, or locks it; only what is given changes. */
    suspend fun placeChat(chatId: String, categoryId: String? = null, position: Int? = null, access: AccessUpdate = AccessUpdate.Keep): ChatSummary
    /** As [placeChat], for voice room [roomId]. */
    suspend fun placeRoom(roomId: String, categoryId: String? = null, position: Int? = null, access: AccessUpdate = AccessUpdate.Keep): VoiceRoom
    /** A new role just above @everyone (needs Manage roles; 409 `too_many_roles` past 25). */
    suspend fun createRole(spaceId: String, req: CreateRoleRequest): Role
    /** Only the fields set in [req] change. */
    suspend fun updateRole(spaceId: String, roleId: String, req: UpdateRoleRequest): Role
    suspend fun deleteRole(spaceId: String, roleId: String)
    /** The space's own roles, top first (Admin and @everyone keep their places); answers every role in its new order. */
    suspend fun orderRoles(spaceId: String, roleIds: List<String>): List<Role>
    /** Replaces the roles [personId] holds; answers the space as it now is. */
    suspend fun setMemberRoles(spaceId: String, personId: String, roleIds: List<String>): Space
    /** The active invite links of [spaceId] this person may see: all of them with Manage channels, else their own. */
    suspend fun invites(spaceId: String): List<Invite>
    /** Revokes invite [code]: its maker, or anyone with Manage channels. */
    suspend fun revokeInvite(code: String)
    /**
     * Joins the server of an invite link or bare code (410 `invite_expired` when expired, used up or revoked); a member
     * gets the space without using the invite. Named apart from the chat invites' [joinInvite].
     */
    suspend fun joinServerInvite(codeOrLink: String): Space
    /** Tells the relay this device is idle (no input for 10 minutes, or a phone in the background) or in use again. */
    /** This device is idle (or in use again); [lastActiveAtMs] (with [idle]) is when it last had input, by this device's clock. */
    suspend fun setIdle(idle: Boolean, lastActiveAtMs: Long? = null)
    /** The shareable link of invite [code] on this relay (`https://{relay}/i/{code}`), or null when there is no relay address. */
    fun inviteLink(code: String): String? = null

    // ---- Friends, DMs and calls (a relay of protocol 4 or later: [RelayMode.FRIENDS]). Errors carry the relay's code as
    // the message (no_such_user, already_friends, not_friends, group_full, too_many_friends, ...; see [Messages.friendError]).
    // Every id is a person id. Each friends call answers the caller's fresh [FriendsView].

    suspend fun friends(): FriendsView
    /** Asks the person with [username] to be friends (a request they sent you is accepted instead). */
    suspend fun sendFriendRequest(username: String): FriendsView
    suspend fun acceptFriendRequest(requestId: String): FriendsView
    suspend fun declineFriendRequest(requestId: String): FriendsView
    /** The sender takes back request [requestId]. */
    suspend fun cancelFriendRequest(requestId: String): FriendsView
    suspend fun unfriend(personId: String): FriendsView
    /** Blocks [personId]: the friendship and requests both ways go. */
    suspend fun block(personId: String): FriendsView
    suspend fun unblock(personId: String): FriendsView
    /** This person's DMs and group DMs, newest activity first. */
    suspend fun dms(): List<ChatSummary>
    /** The DM with friend [personId]: the one there is, or a new one (403 `not_friends` otherwise). */
    suspend fun openDm(personId: String): ChatSummary
    /** A group DM of the caller and [personIds] (their friends; 3–10 people in all); [name] null leaves it unnamed. */
    suspend fun createGroupDm(personIds: List<String>, name: String? = null): ChatSummary
    /** Any member adds a friend of theirs to group DM [chatId] (409 `group_full` at 10); a DM becomes a group DM, in place. */
    suspend fun addGroupDmMember(chatId: String, personId: String): ChatSummary
    /** Starts the call of DM or group DM [chatId] (a DM rings the other person), or answers the one going on. */
    suspend fun startCall(chatId: String): CallResponse
    /** Answers the DM call ringing for this person in [chatId] (404 `no_call` once it isn't); then join its room. */
    suspend fun acceptCall(chatId: String): CallResponse
    suspend fun declineCall(chatId: String)

    // ---- Chats. Errors carry the relay's code as the exception message (not_owner, too_long, 429 as RATE_LIMITED, ...). ----

    /** The chats of [spaceId] that this device may see: its own, or all of them for the space's admin. */
    suspend fun chats(spaceId: String): List<ChatSummary>
    suspend fun createChat(spaceId: String, name: String): ChatSummary
    /** Creates an open channel everyone in the space is in; an older relay answers RELAY_OUTDATED. */
    suspend fun createChannel(spaceId: String, name: String): ChatSummary
    /** Mutes or unmutes [chatId] for this device (the relay's doorbell skips muted chats unless mentioned). */
    suspend fun setChatMuted(chatId: String, muted: Boolean): ChatSummary
    suspend fun renameChat(id: String, name: String): ChatSummary
    suspend fun deleteChat(id: String)

    /** Any member invites a space member; the owner's invites are approved at once. */
    suspend fun inviteToChat(chatId: String, deviceId: String): ChatInvite
    /** The invites this device can act on: approvals it owes as owner and its own approved invitations. */
    suspend fun chatInvites(): List<ChatInvite>
    suspend fun approveInvite(id: String)
    suspend fun denyInvite(id: String)
    suspend fun joinInvite(id: String): ChatSummary
    suspend fun declineInvite(id: String)

    suspend fun transferChatOwner(chatId: String, deviceId: String): ChatSummary
    /** The owner can't remove itself (owner_must_transfer); the space admin removes others; anyone else removes only themselves. */
    suspend fun removeChatMember(chatId: String, deviceId: String)
    /** The space admin joins a chat without approval. */
    suspend fun adminJoinChat(chatId: String): ChatSummary

    /** One page (200) of the messages with rev above [sinceRev], including edited and deleted ones; see [ChatSync.hasMore]. */
    suspend fun syncChat(chatId: String, sinceRev: Long): ChatSync
    /**
     * [mentions] are device ids of chat members (anyone else: 400 invalid_mention). [text] may be null when there are
     * [attachments] (at most 20): finished uploads of this device not yet used anywhere (else 400 invalid_files; a file
     * over the chat limit: TOO_LARGE). The relay fills in each attachment's size and mime from the upload.
     */
    suspend fun postMessage(chatId: String, text: String?, mentions: List<String> = emptyList(), attachments: List<Attachment> = emptyList()): ChatMessage
    suspend fun editMessage(chatId: String, msgId: String, text: String, mentions: List<String> = emptyList()): ChatMessage
    suspend fun deleteMessage(chatId: String, msgId: String)
    suspend fun markChatRead(chatId: String, rev: Long)
    /** Tells the relay that everything up to [rev] reached this device (members only: not_member otherwise). */
    suspend fun markChatSeen(chatId: String, rev: Long)
    /** When each member first saw and first read the message ([msgId]): what the message's Info shows. */
    suspend fun messageReceipts(chatId: String, msgId: String): List<MessageReceipt>

    // ---- Voice rooms. An older relay answers the list with RELAY_OUTDATED. ----

    /** The voice rooms of [spaceId], each with who is in it. */
    suspend fun voiceRooms(spaceId: String): List<VoiceRoom>
    suspend fun createVoiceRoom(spaceId: String, name: String): VoiceRoom
    /** The room's creator or the space admin only (else NOT_PAIRED `not_owner`). */
    suspend fun renameVoiceRoom(id: String, name: String): VoiceRoom
    suspend fun deleteVoiceRoom(id: String)

    /**
     * This person's pins in server [spaceId]: channel and voice room ids, in pin order (`GET /v1/spaces/{id}/pins`).
     * NOT_FOUND "not_found" when they aren't a member; NOT_FOUND "HTTP 404" from a relay that has no pins (older).
     */
    suspend fun pins(spaceId: String): List<String>
    /** Replaces this person's pins in [spaceId] with [ids]; answers what the relay kept (only what they can see). */
    suspend fun setPins(spaceId: String, ids: List<String>): List<String>
    /**
     * Opens the voice socket of [roomId] in the background and returns at once; see [VoiceLink]. [onRoster] and [onFrame]
     * are called from the socket's reader, one at a time.
     */
    fun openVoice(roomId: String, onRoster: (VoiceRoster) -> Unit, onFrame: (speakerIndex: Int, seq: Int, opus: ByteArray) -> Unit): VoiceLink

    /** Opens the guest room (ALREADY_SENT when one is open: 409 room_open). */
    suspend fun openRoom(): RoomResponse
    /** The open room, or null (204). */
    suspend fun currentRoom(): RoomStatus?
    suspend fun endRoom(id: String)

    suspend fun inbox(): List<Delivery>
    suspend fun ack(deliveryId: String)

    /** Starts a resumable upload session (TOO_LARGE / STORAGE_FULL when the relay refuses it). */
    suspend fun createUpload(relativePath: String, mimeType: String, sizeBytes: Long): UploadStatus
    /** Current offset of an upload session, or the finished [UploadStatus.file]; NOT_FOUND once the session is gone. */
    suspend fun uploadStatus(uploadId: String): UploadStatus
    /** Sends `bytes[0 until length]` at [start]. A 409 (offset mismatch) returns the server's status instead of throwing. */
    suspend fun uploadChunk(uploadId: String, start: Long, total: Long, bytes: ByteArray, length: Int): UploadStatus
    /**
     * Downloads [ref] into [target], resuming from its length when it exists and is ≤ ref.sizeBytes (else starting over).
     * Checks size and SHA-256 at the end; a mismatch deletes [target] and throws RelayException(INVALID).
     * [onProgress] receives the number of bytes of [target] present so far.
     */
    suspend fun downloadFile(ref: FileRef, target: File, onProgress: (Long) -> Unit = {})
    /**
     * Downloads chat file [fileId] (an [Attachment.fileId] or [Attachment.thumbFileId]) whole into [target], replacing it.
     * NOT_FOUND once its message is deleted. On any failure [target] is deleted.
     */
    suspend fun downloadChatFile(fileId: String, target: File, onProgress: (Long) -> Unit = {})
    /**
     * Bytes [from]..[to] (inclusive, within the file) of chat file [fileId], with a ranged request. NOT_FOUND once its
     * message is deleted (or for someone who can't see it); NETWORK "incomplete_download" when the relay sent other bytes
     * than asked. A relay from before ranges sends the whole file: the bytes asked for are taken from it.
     */
    suspend fun chatFileRange(fileId: String, from: Long, to: Long): ByteArray
    /**
     * The request for chat file [fileId] on the relay (`GET /v1/files/{id}`, ranged requests allowed), with this device's
     * bearer token when it has one, for a player that streams it. Reads the current token, which may touch the disk:
     * call it off the main thread. The relay answers 401 for a rejected token and 404 once the message is deleted.
     */
    fun chatFileRequest(fileId: String): FileRequest

    /**
     * Cold flow of live events; reconnects with backoff. It throws and stops when the token is rejected
     * (RelayException(UNAUTHORIZED)) or the relay wants an account first ([needsSignIn]).
     */
    fun events(): Flow<RelayEvent>

    /**
     * Like [events], but call events only (`/v1/ws?mode=ring`): the phone's background ring listener. The relay replays
     * the calls going on when it connects; it never counts for presence or last seen and leaves stored notices alone.
     */
    fun callEvents(): Flow<RelayEvent>
}
