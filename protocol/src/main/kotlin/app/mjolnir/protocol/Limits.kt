package app.mjolnir.protocol

/** Sent by every app request; the relay compares it with its own version. */
const val APP_VERSION_HEADER = "Mjolnir-App-Version"

/** Carried by every relay response. */
const val RELAY_VERSION_HEADER = "Mjolnir-Relay-Version"

/** Carried by every relay response: its per-file limit for a delivery, in bytes (`MJOLNIR_MAX_FILE_MB`). */
const val MAX_FILE_BYTES_HEADER = "Mjolnir-Max-File-Bytes"

/** Sent by every app request (sockets included); a relay with accounts answers 426 `update_required` without it. */
const val PROTOCOL_HEADER = "Mjolnir-Protocol"

/**
 * The protocol this build speaks: 2 is username + PIN accounts, 3 is servers (categories, roles, invite links, away),
 * 4 is friends (friend requests, blocks, DMs, group DMs and calls). Also reported by the relay's `/version`.
 */
const val PROTOCOL_VERSION = 4

object Limits {
    const val MAX_TABS_PER_SEND = 100
    const val MAX_URL_LENGTH = 8192
    const val MAX_TITLE_LENGTH = 300
    const val MAX_DEVICE_NAME_LENGTH = 64
    const val MAX_SPACE_NAME_LENGTH = 40
    const val MAX_CATEGORY_NAME_LENGTH = 40
    const val MAX_ROLE_NAME_LENGTH = 32
    /** Roles per space, the Admin role and @everyone included. */
    const val MAX_ROLES_PER_SPACE = 25
    /** Invites per space that still work (not expired, used up or revoked). */
    const val MAX_ACTIVE_INVITES_PER_SPACE = 50
    const val MIN_USERNAME_LENGTH = 3
    const val MAX_USERNAME_LENGTH = 24
    const val MAX_DISPLAY_NAME_LENGTH = 40
    const val PIN_LENGTH = 6
    const val MAX_CHAT_TEXT_LENGTH = 4000
    const val MAX_ATTACHMENTS_PER_MESSAGE = 20
    /** Channels and voice rooms one person may pin in one server. */
    const val MAX_PINS_PER_SPACE = 50
    /** A chat attachment's durationMs, when given, is 1..this (24 h). */
    const val MAX_MEDIA_DURATION_MS = 86_400_000L
    /** A chat attachment's width and height, when given, are 1..this. */
    const val MAX_MEDIA_SIDE_PX = 16_384
    const val CHAT_INVITE_TTL_MS = 7L * 24 * 60 * 60 * 1000
    const val ADMIN_SILENT_TAKEOVER_MS = 2_592_000_000L
    const val PAIRING_TTL_MS = 300_000L
    /** How long a delivery waits for its device unless `MJOLNIR_QUEUE_DAYS` says otherwise. */
    const val DELIVERY_TTL_MS = 604_800_000L
    const val MAX_BODY_BYTES = 1_048_576L
    const val MAX_FILES_PER_SEND = 1000
    /** The per-file limit unless `MJOLNIR_MAX_FILE_MB` says otherwise. */
    const val MAX_FILE_BYTES = 104_857_600L
    const val MAX_FILE_NAME_LENGTH = 200
    /** Uploaded but not sent yet: long enough for the rest of a send of huge files to finish uploading. */
    const val UNSENT_FILE_TTL_MS = 86_400_000L
    const val UPLOAD_CHUNK_BYTES = 8_388_608L
    const val INCOMPLETE_UPLOAD_TTL_MS = 86_400_000L
    const val MAX_PATH_DEPTH = 16
    const val GUEST_ROOM_TTL_MS = 3_600_000L
    const val DOWNLOAD_TICKET_TTL_MS = 60_000L
    const val MAX_RELATIVE_PATH_LENGTH = 1024
    /** Friends per person. */
    const val MAX_FRIENDS = 500
    /** Pending friend requests one person has sent. */
    const val MAX_OUTGOING_FRIEND_REQUESTS = 100
    /** Friend requests per person per hour. */
    const val FRIEND_REQUESTS_PER_HOUR = 30
    /** People in a group DM, its creator included: at least [MIN_GROUP_DM_PEOPLE], at most this. */
    const val MAX_GROUP_DM_PEOPLE = 10
    const val MIN_GROUP_DM_PEOPLE = 3
    /** How long a DM call rings before it is missed (and how long a group call may wait for its first person). */
    const val CALL_RING_MS = 30_000L
    /** People in a DM call. A group DM's call takes up to [MAX_GROUP_DM_PEOPLE]. */
    const val MAX_DM_CALL_PEOPLE = 2
}
