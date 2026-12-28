package app.mjolnir.protocol

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json

/** GUEST: a browser in a guest room, linked only to the room's owner and gone when the room ends. */
@Serializable(with = DeviceKindSerializer::class) enum class DeviceKind { PHONE, PC, GUEST }

/** Decodes leniently: a kind this version doesn't know (a newer relay's) reads as PC rather than failing the whole message. */
object DeviceKindSerializer : KSerializer<DeviceKind> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("app.mjolnir.protocol.DeviceKind", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: DeviceKind) = encoder.encodeString(value.name)
    override fun deserialize(decoder: Decoder): DeviceKind {
        val name = decoder.decodeString()
        return DeviceKind.entries.firstOrNull { it.name == name } ?: DeviceKind.PC
    }
}
@Serializable data class Tab(val url: String, val title: String? = null)
@Serializable data class SpaceRef(val id: String, val name: String)
/**
 * [online], [lastSeenMs], [away], [activeAtMs] and [voiceRoomId] are filled only in [Space.members] and
 * [FriendsView.friends]; every other Peer keeps the defaults. [voiceRoomId] is the voice room the person is in ("in
 * voice"), set only when the viewer may see that room (in [Space.members], only a room of that space).
 */
@Serializable data class Peer(
    val deviceId: String,
    val name: String,
    val kind: DeviceKind,
    val space: SpaceRef? = null,
    val online: Boolean = false,
    val lastSeenMs: Long? = null,
    val voiceRoomId: String? = null,
    val username: String? = null,
    val accountId: String? = null,
    /** Set only in [Space.members]: online, but every connected device idle and not in voice. */
    val away: Boolean = false,
    /** While [away]: when the last of their devices became idle. */
    val activeAtMs: Long? = null,
)
@Serializable data class CreateAccountRequest(
    val username: String,
    val displayName: String? = null,
    val pin: String,
    val deviceName: String,
    val kind: DeviceKind,
)
@Serializable data class SignInRequest(val username: String, val pin: String, val deviceName: String, val kind: DeviceKind)
/** [pinResetBy] is the display name of the admin who reset the PIN. */
@Serializable data class Account(
    val id: String,
    val username: String,
    val displayName: String,
    val mustChangePin: Boolean = false,
    val pinResetBy: String? = null,
    /** This account runs the relay and may update it (`POST /v1/relay/update`); false on relays that aren't set up for it. */
    val relayAdmin: Boolean = false,
)
/** The relay's own update: [IDLE] none since the relay started, [RUNNING], [UP_TO_DATE] nothing newer, or [FAILED]. One that finds a newer version restarts the relay, so it ends in [IDLE] with a newer [RelayUpdateStatus.version]. */
@Serializable enum class RelayUpdateState { IDLE, RUNNING, UP_TO_DATE, FAILED }
/** [version] is the relay's running version. */
@Serializable data class RelayUpdateStatus(val state: RelayUpdateState, val version: String)
/** [token] is null when the device keeps the token it already has (a device from before accounts that moved over). */
@Serializable data class SessionResponse(val deviceId: String, val token: String?, val account: Account)
/** [currentPin] is required unless the account must change its PIN. */
@Serializable data class ChangePinRequest(val currentPin: String? = null, val newPin: String)
@Serializable data class RenameAccountRequest(val displayName: String)
@Serializable data class MyDevice(val deviceId: String, val name: String, val kind: DeviceKind, val lastSeenEpochMs: Long, val current: Boolean)
@Serializable data class LockedResponse(val error: String = "locked", val retryAfterMinutes: Int)
@Serializable data class RegisterRequest(val name: String, val kind: DeviceKind)
@Serializable data class RegisterResponse(val deviceId: String, val token: String)
@Serializable data class RenameRequest(val name: String)
@Serializable data class PushTokenRequest(val token: String)
@Serializable data class PairingCodeResponse(val code: String, val expiresAtEpochMs: Long)
@Serializable enum class CodeKind { PAIRING, SPACE_INVITE }
@Serializable data class ClaimRequest(val code: String, val expect: CodeKind = CodeKind.PAIRING)
@Serializable data class ClaimResponse(
    val pairingId: String,
    val owner: Peer,
    val kind: CodeKind = CodeKind.PAIRING,
    val space: SpaceRef? = null,
)
@Serializable enum class PairingState { PENDING, CLAIMED, ACCEPTED, REJECTED, EXPIRED }
@Serializable data class PairingStatus(val state: PairingState, val peer: Peer? = null, val space: SpaceRef? = null)
@Serializable data class FileRef(
    val id: String,
    val name: String,
    val sizeBytes: Long,
    val mimeType: String,
    val sha256: String,
    val relativePath: String = name,
)
@Serializable data class CreateUploadRequest(val relativePath: String, val mimeType: String, val sizeBytes: Long)
@Serializable data class UploadStatus(val uploadId: String, val offset: Long, val file: FileRef? = null)
@Serializable data class SendRequest(
    val to: String,
    val tabs: List<Tab> = emptyList(),
    val fileIds: List<String> = emptyList(),
    val spaceId: String? = null,
)
@Serializable data class SendResponse(val deliveryId: String)
@Serializable data class Delivery(
    val id: String,
    val from: Peer,
    val tabs: List<Tab>,
    val sentAtEpochMs: Long,
    val files: List<FileRef> = emptyList(),
    val space: SpaceRef? = null,
)
@Serializable data class Space(
    val id: String,
    val name: String,
    val adminId: String,
    val members: List<Peer>,
    /** True when the admin has not connected for over 30 days and is not connected now (the exact time is not shared). */
    val adminSilent: Boolean = false,
    /** Notices every member sees, such as an admin's PIN reset in this space (for 7 days after it). */
    val notices: List<SpaceNotice> = emptyList(),
    /** The categories the viewer can see (one holding something they can see, or not locked away from them), in order. */
    val categories: List<Category> = emptyList(),
    /** Every role of the space, top first: the Admin role, then the admin-ordered roles, then @everyone. */
    val roles: List<Role> = emptyList(),
    /** What the viewer may do here: the union of their roles and @everyone (every permission for the admin). */
    @Serializable(with = PermissionSetSerializer::class) val myPermissions: Set<Permission> = emptySet(),
    /** Person id -> the role ids they hold, top first (the admin holds the Admin role; @everyone is implicit and never listed). */
    val memberRoles: Map<String, List<String>> = emptyMap(),
)

/** What a role allows. Effective permissions are the union of a person's roles plus @everyone; the admin holds all. */
@Serializable enum class Permission { MANAGE_CHANNELS, MANAGE_ROLES, CREATE_INVITES, KICK_MEMBERS, DELETE_MESSAGES }

/** Decodes leniently: a permission this version doesn't know (a newer relay's) is skipped rather than failing the whole message. */
object PermissionSetSerializer : KSerializer<Set<Permission>> {
    private val names = ListSerializer(String.serializer())
    override val descriptor: SerialDescriptor = names.descriptor
    override fun serialize(encoder: Encoder, value: Set<Permission>) =
        names.serialize(encoder, Permission.entries.filter { it in value }.map { it.name })
    override fun deserialize(decoder: Decoder): Set<Permission> =
        names.deserialize(decoder).mapNotNullTo(LinkedHashSet()) { n -> Permission.entries.firstOrNull { it.name == n } }
}

/**
 * Who may see a locked category, channel or voice room: people holding any of [roleIds], and [personIds]; the admin and
 * people with [Permission.MANAGE_CHANNELS] always may. An item with no access (null) is open to every member.
 */
@Serializable data class Access(val roleIds: List<String> = emptyList(), val personIds: List<String> = emptyList())

/** A category of a space: a name (1–40 characters) and its [position] among the space's categories (0 first). */
@Serializable data class Category(val id: String, val name: String, val position: Int, val access: Access? = null)

/**
 * A role of a space. [color] is one of [ROLE_COLORS]; [position] 0 is the top (the Admin role, always first), @everyone is
 * always last. [builtIn] is `"admin"`, `"everyone"` or null for a role the space made.
 */
@Serializable data class Role(
    val id: String,
    val name: String,
    val color: String,
    val position: Int,
    val showSeparately: Boolean,
    @Serializable(with = PermissionSetSerializer::class) val permissions: Set<Permission>,
    val builtIn: String? = null,
)

/**
 * An invite link to [spaceId] (see [InviteCode]). [maxUses] null is unlimited; [expiresAtMs] null never expires.
 * [createdBy] is the person who made it.
 */
@Serializable data class Invite(
    val code: String,
    val spaceId: String,
    val createdBy: Peer,
    val uses: Int,
    val maxUses: Int?,
    val expiresAtMs: Long?,
    val createdAtMs: Long,
)
/** [expiresInMinutes] and [maxUses] take only the values in [InviteCode.EXPIRY_MINUTES] and [InviteCode.MAX_USES]; null is never / unlimited. */
@Serializable data class CreateInviteRequest(val expiresInMinutes: Int? = InviteCode.DEFAULT_EXPIRY_MINUTES, val maxUses: Int? = null)
/** [code] is a bare invite code or a full link; the relay extracts the code ([InviteCode.extract]). */
@Serializable data class JoinInviteRequest(val code: String)
/** One device saying it is idle (or in use again): no input for 10 minutes on a PC; backgrounded, or the screen off 10 minutes, on a phone. */
/**
 * A device's idle state for Away. With [idle], [lastActiveAtMs] is when it last had input (the PC) or went to the
 * background or screen off (the phone), and [sentAtMs] when it sent this, both by the device's own clock: the relay
 * takes the difference, so a device clock that is off doesn't matter. Without them the relay uses the time it hears.
 */
@Serializable data class IdleRequest(val idle: Boolean, val lastActiveAtMs: Long? = null, val sentAtMs: Long? = null)

/** The colour tokens a role may take (the theme's swatches). */
val ROLE_COLORS: List<String> = listOf("amber", "red", "orange", "yellow", "green", "teal", "blue", "indigo", "purple", "pink")

@Serializable data class CreateCategoryRequest(val name: String)
/**
 * Every field is optional and only the ones set are sent. A missing `access` leaves the lock as it is; the relay reads an
 * explicit `"access": null` as unlock, which this class never sends (send a JSON object with it, see [UNLOCK_JSON]).
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable data class UpdateCategoryRequest(
    @EncodeDefault(EncodeDefault.Mode.NEVER) val name: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val position: Int? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val access: Access? = null,
)
/** Moves or locks a chat or voice room; sent like [UpdateCategoryRequest] (only the fields set; unlock is [UNLOCK_JSON]). */
@OptIn(ExperimentalSerializationApi::class)
@Serializable data class PlacementRequest(
    @EncodeDefault(EncodeDefault.Mode.NEVER) val categoryId: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val position: Int? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val access: Access? = null,
)
/** The body that unlocks a category, chat or voice room (PATCH of a category, or a placement). */
const val UNLOCK_JSON = """{"access":null}"""
@Serializable data class CreateRoleRequest(
    val name: String,
    val color: String,
    @Serializable(with = PermissionSetSerializer::class) val permissions: Set<Permission> = emptySet(),
    val showSeparately: Boolean = false,
)
/** Only the fields set are sent and changed. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable data class UpdateRoleRequest(
    @EncodeDefault(EncodeDefault.Mode.NEVER) val name: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val color: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @Serializable(with = PermissionSetSerializer::class) val permissions: Set<Permission>? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val showSeparately: Boolean? = null,
)
/** The space's own roles, top first (the Admin role and @everyone keep their places and may be left out). */
@Serializable data class RoleOrderRequest(val roleIds: List<String>)
@Serializable data class MemberRolesRequest(val roleIds: List<String>)
/** [adminName] and [personName] are current display names; [atEpochMs] is when it happened. */
@Serializable data class SpaceNotice(val kind: String = "pin_reset", val adminName: String, val personName: String, val atEpochMs: Long)
/** An admin sets a member's PIN, which the member must change at next sign-in. */
@Serializable data class ResetPinRequest(val pin: String)
@Serializable data class CreateSpaceRequest(val name: String)
@Serializable data class RenameSpaceRequest(val name: String)
/** A voice room of a space; [participants] are the members currently in it (only space members ever see them). */
/** [maxParticipants]: the relay's per-room limit (`MJOLNIR_MAX_VOICE`); an older relay leaves it out (the default, 8). */
/** [mutedIds]: the device ids of [participants] that are muted (an older relay leaves it out: nobody shows as muted). */
@Serializable data class VoiceRoom(
    val id: String,
    val spaceId: String,
    val name: String,
    val creatorId: String,
    val participants: List<Peer> = emptyList(),
    val maxParticipants: Int = 8,
    val mutedIds: List<String> = emptyList(),
    /** The category it is in (null from an older relay). */
    val categoryId: String? = null,
    /** Its own lock, which replaces its category's (null: it follows its category). */
    val access: Access? = null,
    /** Its order among the voice rooms of its category (0 first). */
    val position: Int = 0,
)
/** [categoryId]: where a new room goes (default: the space's first category); ignored on rename. */
@Serializable data class CreateVoiceRoomRequest(val name: String, val categoryId: String? = null)
/**
 * The text frame on a voice socket (`/v1/voice/{roomId}`), sent on join and whenever the room's participants change.
 * [participants] are device ids; a device's index in the list is the speaker index on the audio frames it sends.
 */
/** [muted]: the device ids of [participants] that are muted (an older relay leaves it out). */
@Serializable data class VoiceRoster(val type: String = "roster", val participants: List<String>, val muted: List<String> = emptyList())
/**
 * The text frame a client sends on its voice socket whenever it mutes or unmutes (and after a reconnect while muted);
 * the relay shows it to the room. An older relay ignores it.
 */
@Serializable data class VoiceMute(val type: String = "mute", val muted: Boolean)
@Serializable data class TransferAdminRequest(val deviceId: String)
@Serializable data class RoomResponse(val roomId: String, val secret: String, val expiresAtEpochMs: Long)
/** [downloadedFileIds]: files sent to the room's guest that the guest has already downloaded, so an owner app that wasn't listening can catch up. */
@Serializable data class RoomStatus(
    val roomId: String,
    val expiresAtEpochMs: Long,
    val serverNowEpochMs: Long,
    val guest: Peer?,
    val downloadedFileIds: List<String> = emptyList(),
)
/** Either [fileId], or [deliveryId] with the top [folder] to download as one zip. */
@Serializable data class TicketRequest(val fileId: String? = null, val deliveryId: String? = null, val folder: String? = null)
@Serializable data class TicketResponse(val ticket: String)
@Serializable data class GuestJoinRequest(val secret: String)
@Serializable data class GuestJoinResponse(
    val deviceId: String,
    val token: String,
    val roomId: String,
    val owner: Peer,
    val expiresAtEpochMs: Long,
    val maxFileMb: Int,
)

@Serializable enum class InviteState { PENDING_APPROVAL, APPROVED, DENIED, DECLINED }
/** A membership or settings change shown inline in the chat; recorded as a body-less [ChatMessage] authored by the actor. */
@Serializable
sealed interface ChatEvent {
    @Serializable @SerialName("member_removed") data class MemberRemoved(val deviceId: String, val byAdmin: Boolean) : ChatEvent
    @Serializable @SerialName("member_left") data class MemberLeft(val deviceId: String) : ChatEvent
    @Serializable @SerialName("member_joined") data class MemberJoined(val deviceId: String) : ChatEvent
    @Serializable @SerialName("owner_changed") data class OwnerChanged(val deviceId: String) : ChatEvent
    @Serializable @SerialName("renamed") data class Renamed(val name: String) : ChatEvent
    /**
     * A call line, authored by whoever started the call. [outcome] MISSED (nobody answered in time, or the caller hung
     * up first) reads "Missed call" to the callee and "No answer" to the caller; DECLINED likewise; ENDED reads
     * "Call ended · {m:ss}" with [durationMs] (from the answer in a DM, from the first join in a group DM).
     */
    @Serializable @SerialName("call") data class Call(val outcome: CallOutcome, val durationMs: Long? = null) : ChatEvent
}

/** How a call went (see [ChatEvent.Call]). The relay stores MISSED, DECLINED and ENDED; NO_ANSWER is MISSED as the caller sees it. */
@Serializable enum class CallOutcome { MISSED, NO_ANSWER, DECLINED, ENDED }

/** The reasons of [RelayEvent.CallEnded]. */
object CallEndReason {
    /** The callee answered on another of their devices: this one stops ringing. */
    const val ANSWERED_ELSEWHERE = "answered_elsewhere"
    const val DECLINED = "declined"
    /** Nobody answered within [Limits.CALL_RING_MS], or the caller hung up while it rang. */
    const val MISSED = "missed"
    /** The call was over: hung up, emptied, never joined, or the two stopped being friends. */
    const val ENDED = "ended"
}

/** `POST /v1/chats/{id}/call` (and `/call/accept`): the call's voice room, joined through `/v1/voice/{roomId}`. */
@Serializable data class CallResponse(val roomId: String)
@Serializable enum class AttachmentKind { IMAGE, GIF, VIDEO, FILE }
/**
 * A file attached to a chat message: [fileId] (and [thumbFileId], [posterFileId]) name relay files downloadable by the
 * chat's members.
 */
@Serializable data class Attachment(
    val fileId: String,
    val kind: AttachmentKind,
    val name: String,
    val sizeBytes: Long,
    val mime: String,
    val width: Int? = null,
    val height: Int? = null,
    val durationMs: Long? = null,
    val thumbFileId: String? = null,
    /** Path inside a sent folder (top folder first); null for a single file. */
    val relativePath: String? = null,
    /**
     * A video's poster frame: a small JPEG made on the sender's device and uploaded as its own file in the same send, so a
     * chat shows it before the clip plays. Seen by exactly who sees the clip, deleted with it. Null from older apps.
     */
    val posterFileId: String? = null,
)
@Serializable data class ChatMessage(
    val id: String,
    val chatId: String,
    val author: Peer,
    val rev: Long,
    val sentAtEpochMs: Long,
    val editedAtEpochMs: Long? = null,
    val deleted: Boolean = false,
    val deletedByAdmin: Boolean = false,
    val text: String? = null,
    val event: ChatEvent? = null,
    /** Device ids of the chat members this message mentions (always members when posted); never set on deleted messages. */
    val mentions: List<String> = emptyList(),
    /** The chat rev at which this message first appeared; edits and deletes change [rev] but never this. Receipts compare against it (null: use [rev]). */
    val createdRev: Long? = null,
    val attachments: List<Attachment> = emptyList(),
    /** Deleted by someone with Delete messages who is not the space admin ([deletedByAdmin] is the admin's own). */
    val deletedByModerator: Boolean = false,
)
/**
 * OPEN: every member of the space is a member of the chat, and it follows the space. PRIVATE: members are invited.
 * DM: two friends, in no space (no name, owner, invites or leave). GROUP_DM: 3 to [Limits.MAX_GROUP_DM_PEOPLE] people,
 * in no space; any member may add a friend, rename or leave. A space-less chat's [ChatSummary.spaceId],
 * [ChatSummary.spaceName] and [ChatSummary.ownerId] are empty, and so is its name while it has none.
 */
@Serializable(with = ChatKindSerializer::class) enum class ChatKind { PRIVATE, OPEN, DM, GROUP_DM }

/** Decodes leniently: a kind this version doesn't know (a newer relay's) reads as PRIVATE. */
object ChatKindSerializer : KSerializer<ChatKind> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("app.mjolnir.protocol.ChatKind", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: ChatKind) = encoder.encodeString(value.name)
    override fun deserialize(decoder: Decoder): ChatKind {
        val name = decoder.decodeString()
        return ChatKind.entries.firstOrNull { it.name == name } ?: ChatKind.PRIVATE
    }
}
@Serializable data class MuteRequest(val muted: Boolean)
@Serializable data class ChatSummary(
    val id: String,
    val spaceId: String,
    val spaceName: String,
    val name: String,
    val ownerId: String,
    val rev: Long,
    val readRev: Long,
    val member: Boolean,
    val lastMessage: ChatMessage?,
    val kind: ChatKind = ChatKind.PRIVATE,
    val muted: Boolean = false,
    /** The category it is in (null from an older relay). */
    val categoryId: String? = null,
    /** Its own lock, which replaces its category's (null: it follows its category). */
    val access: Access? = null,
    /** Its order among the chats of its category (0 first). */
    val position: Int = 0,
)
@Serializable data class ChatSync(
    val chatId: String,
    val rev: Long,
    val ownerId: String,
    val members: List<Peer>,
    val messages: List<ChatMessage>,
    val hasMore: Boolean,
    /** One per current member, never for a space admin who isn't in the chat. */
    val receipts: List<Receipt> = emptyList(),
    /** What the chat is now (null from an older relay): a DM becomes a group DM, in place, when someone is added. */
    val kind: ChatKind? = null,
)
/** When [deviceId] first saw and first read one message: the first mark at or above its rev. Null while it has not. */
@Serializable data class MessageReceipt(val deviceId: String, val seenAtEpochMs: Long? = null, val readAtEpochMs: Long? = null)
/** How far [deviceId] has got in a chat: [seenRev] reached its device, [readRev] was on screen. The times are null while the rev is 0. */
@Serializable data class Receipt(
    val deviceId: String,
    val seenRev: Long,
    val readRev: Long,
    val seenAtEpochMs: Long? = null,
    val readAtEpochMs: Long? = null,
)
@Serializable data class ChatInvite(
    val id: String,
    val chatId: String,
    val chatName: String,
    val spaceName: String,
    val invitee: Peer,
    val inviter: Peer,
    val state: InviteState,
)
/** [categoryId]: where the new chat goes (default: the space's first category). */
@Serializable data class CreateChatRequest(val name: String, val categoryId: String? = null)
@Serializable data class RenameChatRequest(val name: String)
@Serializable data class InviteRequest(val deviceId: String)
@Serializable data class TransferOwnerRequest(val deviceId: String)
@Serializable data class PostMessageRequest(
    val text: String? = null,
    val mentions: List<String> = emptyList(),
    val attachments: List<Attachment> = emptyList(),
)
@Serializable data class EditMessageRequest(val text: String, val mentions: List<String> = emptyList())
@Serializable data class ReadRequest(val rev: Long)
@Serializable data class SeenRequest(val rev: Long)
@Serializable data class ErrorResponse(val error: String, val detail: String? = null)

/** A pending friend request from [from] to [to] (people), sent at [atMs]. */
@Serializable data class FriendRequest(val id: String, val from: Peer, val to: Peer, val atMs: Long)
/**
 * The caller's friends (with presence and voice room, see [Peer]), the requests sent to them ([incoming]) and by them
 * ([outgoing]), and the people they blocked. Every id in it is a person id.
 */
@Serializable data class FriendsView(
    val friends: List<Peer>,
    val incoming: List<FriendRequest>,
    val outgoing: List<FriendRequest>,
    val blocked: List<Peer>,
)
/** `POST /v1/friends/requests`: ask the person with [username] to be friends. */
@Serializable data class SendFriendRequest(val username: String)
/** `POST /v1/dms`: the DM with friend [personId] (the existing one, or a new one). */
@Serializable data class CreateDmRequest(val personId: String)
/** `POST /v1/group-dms`: [personIds] are friends of the creator; [name] null leaves it unnamed. */
@Serializable data class CreateGroupDmRequest(val personIds: List<String>, val name: String? = null)
/** `PUT /v1/group-dms/{id}/members`: a member adds [personId], a friend of theirs. */
@Serializable data class AddGroupDmMemberRequest(val personId: String)

/**
 * `GET`/`PUT /v1/spaces/{id}/pins`: the channels and voice rooms this person pinned to the top of a server, in pin order.
 * Personal (only its person ever sees it) and per account, so it follows them to every device. The relay keeps only ids
 * the person can see, and clears one when it is deleted or the person loses sight of it or leaves.
 */
@Serializable data class SpacePins(val ids: List<String>)

@Serializable
sealed interface RelayEvent {
    @Serializable @SerialName("delivery") data class DeliveryArrived(val delivery: Delivery) : RelayEvent
    @Serializable @SerialName("pair_requested") data class PairRequested(val pairingId: String, val from: Peer, val space: SpaceRef? = null) : RelayEvent
    @Serializable @SerialName("paired") data class Paired(val peer: Peer) : RelayEvent
    @Serializable @SerialName("unpaired") data class Unpaired(val deviceId: String) : RelayEvent

    @Serializable @SerialName("space_changed") data class SpaceChanged(val spaceId: String) : RelayEvent
    @Serializable @SerialName("space_deleted") data class SpaceDeleted(val space: SpaceRef) : RelayEvent
    /** This person's pins in [spaceId] changed (see [SpacePins]): sent to their own devices only. Older apps ignore it. */
    @Serializable @SerialName("pins_changed") data class PinsChanged(val spaceId: String, val ids: List<String>) : RelayEvent

    /** A voice room was created, renamed, or its participants changed; sent to every member of its space. */
    @Serializable @SerialName("voice_room") data class VoiceRoomChanged(val room: VoiceRoom) : RelayEvent
    @Serializable @SerialName("voice_room_deleted") data class VoiceRoomDeleted(val spaceId: String, val roomId: String) : RelayEvent

    /**
     * Sent to a chat's members (and its space admin) when the chat's messages or members changed; [rev] is the chat's revision.
     * [mentioned] is set for a device a new message mentions; [receipts] carries the receipts that changed when only who has
     * seen or read moved (the rev stays), so receivers need no sync.
     */
    @Serializable @SerialName("chat_changed") data class ChatChanged(
        val chatId: String,
        val rev: Long,
        val mentioned: Boolean = false,
        val receipts: List<Receipt> = emptyList(),
    ) : RelayEvent
    @Serializable @SerialName("chat_deleted") data class ChatDeleted(val chatId: String) : RelayEvent
    /** Sent when the receiver's list of actionable chat invites changed. */
    @Serializable @SerialName("chat_invites_changed") data object ChatInvitesChanged : RelayEvent

    /** Sent to every device of both people when a friendship, friend request or block between them changed. */
    @Serializable @SerialName("friends_changed") data object FriendsChanged : RelayEvent

    /** A DM call rings: sent to every device of the callee (never of someone who blocked the caller). */
    @Serializable @SerialName("call_ringing") data class CallRinging(val chatId: String, val roomId: String, val from: Peer) : RelayEvent
    /**
     * The DM call was answered: sent to every device of both people but the one that answered (the callee's others stop
     * ringing; they also get [CallEnded] with [CallEndReason.ANSWERED_ELSEWHERE]).
     */
    @Serializable @SerialName("call_answered") data class CallAnswered(val chatId: String) : RelayEvent
    /** The chat's call (or its ringing) ended; [reason] is one of [CallEndReason]. Sent to every device of its members. */
    @Serializable @SerialName("call_ended") data class CallEnded(val chatId: String, val reason: String) : RelayEvent
    /**
     * A group DM's call and who is in it now: sent to every member when it starts and whenever that changes. [startedBy]
     * is the person who started it (their own devices don't announce it).
     */
    @Serializable @SerialName("call_in_progress") data class CallInProgress(
        val chatId: String,
        val roomId: String,
        val participants: List<Peer>,
        val startedBy: String? = null,
    ) : RelayEvent

    /** Sent to a room's owner when the guest redeems the invite. */
    @Serializable @SerialName("guest_joined") data class GuestJoined(val roomId: String, val guest: Peer) : RelayEvent
    /** Sent to a room's owner when the room ends (End room or expiry). */
    @Serializable @SerialName("room_ended") data class RoomEnded(val roomId: String) : RelayEvent
    /** Sent to the sender when the guest has been served the last byte of these files of [deliveryId]. */
    @Serializable @SerialName("downloaded") data class Downloaded(val deliveryId: String, val fileIds: List<String>) : RelayEvent

    /**
     * Sent to the devices sharing a space with [deviceId] when it connects ([online]) or, after a grace period with no
     * connection left, goes offline; [lastSeenMs] is then when it was last seen.
     */
    @Serializable @SerialName("presence") data class PresenceChanged(
        val deviceId: String,
        val online: Boolean,
        val lastSeenMs: Long? = null,
        val voiceRoomId: String? = null,
        /** Online, but every connected device idle and not in voice. */
        val away: Boolean = false,
        /** While [away]: when the last of their devices became idle. */
        val activeAtMs: Long? = null,
    ) : RelayEvent

    /**
     * A link from before accounts went when its devices moved onto accounts (they belong to different people now); [name]
     * is the other side's person display name, or its device name if that side has no account. Stored and delivered once,
     * on the device's next event-socket connect.
     */
    @Serializable @SerialName("link_removed") data class LinkRemoved(val name: String) : RelayEvent

    /** Sent once on connect when the app's version is older than the relay's; [version] is the relay's. */
    @Serializable @SerialName("update_available") data class UpdateAvailable(val version: String) : RelayEvent

    /** Emitted by RelayClient after every (re)connect; the server never sends it. */
    @Serializable @SerialName("connected") data object Connected : RelayEvent

    /** Emitted by RelayClient when an established connection drops (before it reconnects); the server never sends it. */
    @Serializable @SerialName("disconnected") data object Disconnected : RelayEvent
}

val MjolnirJson: Json = Json {
    ignoreUnknownKeys = true
    classDiscriminator = "type"
    encodeDefaults = true
}
