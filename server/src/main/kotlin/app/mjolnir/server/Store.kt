package app.mjolnir.server

import app.mjolnir.protocol.Access
import app.mjolnir.protocol.ChatKind
import app.mjolnir.protocol.Permission
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.CodeKind
import app.mjolnir.protocol.Attachment
import app.mjolnir.protocol.FileRef
import app.mjolnir.protocol.safeFileName
import app.mjolnir.protocol.safeRelativePath
import app.mjolnir.protocol.ChatEvent
import app.mjolnir.protocol.MessageReceipt
import app.mjolnir.protocol.Receipt
import app.mjolnir.protocol.InviteState
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.InviteCode
import app.mjolnir.protocol.MjolnirJson
import app.mjolnir.protocol.PairingState
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.Tab
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet

/** [accountId] is null for a guest, or a device from before accounts that has not signed in yet. */
data class DeviceRow(
    val id: String, val name: String, val kind: DeviceKind, val pushToken: String?, val accountId: String? = null,
    /** Signed out by an admin PIN reset: its token is revoked, but signing in with it brings this device back. */
    val signedOut: Boolean = false,
)

data class AccountRow(
    val id: String,
    val username: String,
    val displayName: String,
    val pinHash: String,
    val mustChangePin: Boolean,
    val pinResetBy: String?,
    val pinResetAt: Long?,
    val pinResetSpace: String?,
    val failedPins: Int,
    val lockedUntil: Long,
    val lockLevel: Int,
    val lastLockAt: Long,
    val createdAt: Long,
)

/** Whether an admin may reset a person's PIN in a space ([Store.canResetPin]). */
enum class ResetCheck { OK, NOT_ADMIN, NOT_MEMBER, SELF }

/** A fifth wrong PIN locks for [LOCK_BASE_MS]; each further lockout doubles it, up to [LOCK_MAX_MS]. */
const val PIN_FAILURES_BEFORE_LOCK = 5
const val LOCK_BASE_MS = 15L * 60_000
const val LOCK_MAX_MS = 24L * 60 * 60_000

/**
 * On the first start against a database from before accounts (a `devices` table but no `accounts` table), copies it to
 * `<dataDir>/mjolnir.pre-accounts.db` with `VACUUM INTO` (via a `.tmp` and an atomic rename) before any schema change.
 * Skipped if that file exists; a fresh database has no `devices` table and is never backed up.
 */
fun backupBeforeAccounts(conn: Connection, dataDir: File) {
    fun tableExists(name: String) = conn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?").use {
        it.setString(1, name)
        it.executeQuery().use { rs -> rs.next() }
    }
    if (tableExists("accounts") || !tableExists("devices")) return
    val target = File(dataDir, "mjolnir.pre-accounts.db")
    if (target.exists()) return
    dataDir.mkdirs()
    // Written to a .tmp and renamed, so a start killed mid-copy never leaves a partial file under the real name; a
    // leftover .tmp from such a start is thrown away and the copy redone.
    val tmp = File(dataDir, "mjolnir.pre-accounts.db.tmp")
    Files.deleteIfExists(tmp.toPath())
    conn.prepareStatement("VACUUM INTO ?").use {
        it.setString(1, tmp.absolutePath)
        it.execute()
    }
    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
}

/** The directory of a file database's URL, or null for an in-memory one. */
private fun dataDirOf(jdbcUrl: String): File? {
    val path = jdbcUrl.removePrefix("jdbc:sqlite:").substringBefore('?')
    if (path.isBlank() || path.startsWith(":memory:") || path.startsWith("file::memory:")) return null
    return File(path).absoluteFile.parentFile
}

data class PairingRow(
    val id: String,
    val code: String,
    val ownerId: String,
    val claimerId: String?,
    val state: PairingState,
    val expiresAtMs: Long,
    val kind: CodeKind = CodeKind.PAIRING,
    val spaceId: String? = null,
)

data class DeliveryRow(
    val id: String,
    val fromId: String,
    val toId: String,
    val tabs: List<Tab>,
    val sentAtMs: Long,
    val files: List<FileRef> = emptyList(),
    val spaceId: String? = null,
    val spaceName: String? = null,
)

data class SpaceRow(val id: String, val name: String, val adminId: String, val createdAtMs: Long)

data class UploadRow(
    val id: String,
    val ownerId: String,
    val relativePath: String,
    val mime: String,
    val size: Long,
    val offset: Long,
    val createdAtMs: Long,
)

enum class AttachResult { OK, ALREADY_SENT, INVALID, NOT_ALLOWED }

/** A guest room: open until [expiresAtMs] (or until ended, which deletes the row); [guestId] once redeemed. */
data class RoomRow(val id: String, val ownerId: String, val guestId: String?, val createdAtMs: Long, val expiresAtMs: Long)

/** What ending a room removed: the blobs in [fileIdsToDelete] are for the caller to delete from storage. */
data class EndedRoom(val ownerId: String, val guestId: String?, val fileIdsToDelete: List<String>)

/** Name of the open chat every space starts with. */
const val DEFAULT_CHANNEL = "general"
const val DEFAULT_VOICE_ROOM = "Lounge"

/** [categoryId] is null only before the servers migration ran; [access] is the room's own lock (null: its category's). */
data class VoiceRoomRow(
    val id: String, val spaceId: String, val name: String, val creatorId: String, val createdAtMs: Long,
    val categoryId: String? = null, val position: Int = 0, val access: Access? = null,
)

/** A pending friend request between two people. */
data class FriendRequestRow(val id: String, val fromId: String, val toId: String, val createdAtMs: Long)

/**
 * [categoryId] is null only before the servers migration ran; [access] is the chat's own lock (null: its category's).
 * [spaceId] is null for a DM or group DM (whose [ownerId] is empty: they have no owner, and [name] is empty while unnamed).
 */
data class ChatRow(
    val id: String, val spaceId: String?, val name: String, val ownerId: String, val createdAtMs: Long, val rev: Long,
    val kind: ChatKind = ChatKind.PRIVATE, val categoryId: String? = null, val position: Int = 0, val access: Access? = null,
)

/** A category of a space; [position] orders the space's categories (0 first); [access] null is open. */
data class CategoryRow(val id: String, val spaceId: String, val name: String, val position: Int, val access: Access?)

/** A role of a space; [position] 0 is the Admin role, @everyone is last; [builtIn] is [ROLE_ADMIN], [ROLE_EVERYONE] or null. */
data class RoleRow(
    val id: String, val spaceId: String, val name: String, val color: String, val position: Int,
    val showSeparately: Boolean, val permissions: Set<Permission>, val builtIn: String?,
)

const val ROLE_ADMIN = "admin"
const val ROLE_EVERYONE = "everyone"
const val DEFAULT_CATEGORY = "General"

/** What [Store.deleteCategory] did. */
enum class CategoryDelete { DELETED, NOT_EMPTY, NOT_FOUND }

/**
 * An invite link to a space. [uses] counts joins; [maxUses] null is unlimited; [expiresAtMs] null never expires;
 * [endedAtMs] is when it was revoked or used up (kept a while so its code answers "expired", then purged).
 */
data class SpaceInviteRow(
    val code: String,
    val spaceId: String,
    val createdBy: String,
    val uses: Int,
    val maxUses: Int?,
    val expiresAtMs: Long?,
    val revoked: Boolean,
    val createdAtMs: Long,
    val endedAtMs: Long?,
) {
    /** Not revoked, used up or expired (the inviter still being a member is checked by the store). */
    fun open(nowMs: Long): Boolean = !revoked && (maxUses == null || uses < maxUses) && (expiresAtMs == null || nowMs < expiresAtMs)
}

/** Dead invite rows (revoked, used up or expired) are kept this long, answering "expired", then purged. */
const val DEAD_INVITE_KEEP_MS = 30L * 24 * 60 * 60_000

private fun permissionsText(p: Set<Permission>): String = Permission.entries.filter { it in p }.joinToString(",") { it.name }
private fun permissionsOf(text: String?): Set<Permission> =
    text.orEmpty().split(',').mapNotNullTo(LinkedHashSet()) { n -> Permission.entries.firstOrNull { it.name == n } }
private fun accessText(a: Access?): String? = a?.let { MjolnirJson.encodeToString(Access.serializer(), it) }
private fun accessOf(text: String?): Access? = text?.let { MjolnirJson.decodeFromString(Access.serializer(), it) }

/**
 * On the first start against a database from before servers (a `spaces` table but no `categories` table), copies it to
 * `<dataDir>/mjolnir.pre-servers.db` the way [backupBeforeAccounts] does (`VACUUM INTO` a `.tmp`, then an atomic rename),
 * before any schema change. Skipped if that file exists; a database without spaces is never backed up. Returns whether
 * the database is from before servers (so the one-off steps of the move run).
 */
fun backupBeforeServers(conn: Connection, dataDir: File?): Boolean {
    fun tableExists(name: String) = conn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?").use {
        it.setString(1, name)
        it.executeQuery().use { rs -> rs.next() }
    }
    if (tableExists("categories") || !tableExists("spaces")) return false
    if (dataDir == null) return true
    val target = File(dataDir, "mjolnir.pre-servers.db")
    if (target.exists()) return true
    dataDir.mkdirs()
    val tmp = File(dataDir, "mjolnir.pre-servers.db.tmp")
    Files.deleteIfExists(tmp.toPath())
    conn.prepareStatement("VACUUM INTO ?").use {
        it.setString(1, tmp.absolutePath)
        it.execute()
    }
    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
    return true
}

/** The `meta` key set once private chats were moved to group DMs ([Store]'s friends migration). */
const val FRIENDS_MIGRATION_KEY = "friends_migration"

/**
 * On the first start against a database from before friends (it has a `chats` table but no [FRIENDS_MIGRATION_KEY] in
 * `meta`), copies it to `<dataDir>/mjolnir.pre-friends.db` the way [backupBeforeAccounts] does (`VACUUM INTO` a `.tmp`,
 * then an atomic rename), before any schema change. Skipped if that file exists; a new database (no `chats` table) and
 * one in memory are never backed up.
 */
fun backupBeforeFriends(conn: Connection, dataDir: File?) {
    fun tableExists(name: String) = conn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?").use {
        it.setString(1, name)
        it.executeQuery().use { rs -> rs.next() }
    }
    if (dataDir == null || !tableExists("chats")) return
    if (tableExists("meta")) {
        val migrated = conn.prepareStatement("SELECT 1 FROM meta WHERE key=?").use {
            it.setString(1, FRIENDS_MIGRATION_KEY)
            it.executeQuery().use { rs -> rs.next() }
        }
        if (migrated) return
    }
    val target = File(dataDir, "mjolnir.pre-friends.db")
    if (target.exists()) return
    dataDir.mkdirs()
    val tmp = File(dataDir, "mjolnir.pre-friends.db.tmp")
    Files.deleteIfExists(tmp.toPath())
    conn.prepareStatement("VACUUM INTO ?").use {
        it.setString(1, tmp.absolutePath)
        it.execute()
    }
    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
}

data class ChatInviteRow(
    val id: String,
    val chatId: String,
    val inviteeId: String,
    val inviterId: String,
    val state: InviteState,
    val createdAtMs: Long,
)

/** [text] is null once the message is [deleted]. */
data class ChatMessageRow(
    val id: String,
    val chatId: String,
    val authorId: String,
    val rev: Long,
    val sentAtMs: Long,
    val editedAtMs: Long?,
    val deleted: Boolean,
    val deletedByAdmin: Boolean,
    val text: String?,
    /** Set for system entries (membership and settings changes), which have no text; the author is the actor. */
    val event: ChatEvent? = null,
    /** Device ids this message mentions (validated against the chat's members by the route); empty once deleted. */
    val mentions: List<String> = emptyList(),
    /** The chat rev this entry was created at; edits and deletes change [rev], never this. */
    val createdRev: Long = rev,
    /** Files attached to this message (empty once deleted); their blobs go with the message. */
    val attachments: List<Attachment> = emptyList(),
    /** Deleted by someone with Delete messages who isn't the admin (the column holds 2; the admin's own delete 1). */
    val deletedByModerator: Boolean = false,
)

/** Who to notify after a device left a space: chat id to the device ids that should hear about it. */
data class LeftSpaceResult(
    val changed: Map<String, List<String>> = emptyMap(),
    val deleted: Map<String, List<String>> = emptyMap(),
    /** Owners, inviters and invitees of the invites that went with the leaver (to tell their invite lists changed). */
    val invites: Set<String> = emptySet(),
)

/** [result] of removing a space member, plus the chat fallout in [chats] (empty unless REMOVED). */
data class SpaceRemoval(val result: Store.Removed, val chats: LeftSpaceResult = LeftSpaceResult())

/** A deleted space: its [memberIds] and the chats that went with it (chat id to member ids). */
data class DeletedSpace(val memberIds: List<String>, val chats: Map<String, List<String>>, val invites: Set<String> = emptySet())

/** What `chat_messages.body_json` holds. */
@Serializable
private data class StoredChatBody(
    val text: String? = null,
    val mentions: List<String> = emptyList(),
    val attachments: List<Attachment> = emptyList(),
)

/** This event with person id [from] replaced by [to] wherever it names one. */
private fun ChatEvent.replacingPerson(from: String, to: String): ChatEvent = when (this) {
    is ChatEvent.MemberRemoved -> if (deviceId == from) copy(deviceId = to) else this
    is ChatEvent.MemberLeft -> if (deviceId == from) copy(deviceId = to) else this
    is ChatEvent.MemberJoined -> if (deviceId == from) copy(deviceId = to) else this
    is ChatEvent.OwnerChanged -> if (deviceId == from) copy(deviceId = to) else this
    is ChatEvent.Renamed -> this
    is ChatEvent.Call -> this
}

/** Thrown inside [Store.postMessage]'s transaction (rolling it back) when the attachments are unusable. */
class AttachmentsRejected(val tooLarge: Boolean) : RuntimeException(if (tooLarge) "too_large" else "invalid_files")

fun DeviceRow.toPeer(): Peer = Peer(id, name, kind)

/**
 * A person as spaces and chats see them: an account, [kind] being that of its most recently seen device. A device from
 * before accounts that is still a member under its own id shows as itself ([username] null) until it moves over.
 */
data class PersonRow(val id: String, val username: String?, val name: String, val kind: DeviceKind)

/** The person in the `Peer.deviceId`-shaped field: [Peer.deviceId] and [Peer.accountId] hold the account id. */
fun PersonRow.toPeer(): Peer = Peer(id, name, kind, username = username, accountId = id.takeIf { username != null })

/** A device of someone sharing a space with the caller, reached through [space] (the first such space by name). */
data class SharedDevice(val device: DeviceRow, val username: String?, val space: SpaceRow)

/** What [Store.mergeLegacyDevice] touched, for the events after its commit. */
data class MergeResult(
    val spaces: Set<String> = emptySet(),
    val chats: Set<String> = emptySet(),
    /** The parties of the chat invites that were rewritten (to tell their invite lists changed). */
    val inviteParties: Set<String> = emptySet(),
)

/** Unaccepted pairing and invite rows are kept this long past their expiry, then purged. */
private const val STALE_PAIRING_MS = 86_400_000L

class Store(
    jdbcUrl: String,
    dataDir: File? = dataDirOf(jdbcUrl),
    /** How long a delivery waits for its device (`MJOLNIR_QUEUE_DAYS`); null: until it is received. */
    private val deliveryTtlMs: Long? = Limits.DELIVERY_TTL_MS,
) {
    private val conn: Connection = DriverManager.getConnection(jdbcUrl)
    /** Blob ids staged by the running transaction, and those released by commits awaiting [takeFreedBlobs]. */
    private val stagedBlobs = ArrayList<String>()
    private val freedBlobs = ArrayList<String>()

    init {
        // First of all, so a database from before friends is copied untouched (before the chats table is rebuilt for
        // space-less chats and private chats move to group DMs).
        backupBeforeFriends(conn, dataDir)
        // Before any schema change, so a pre-accounts database is copied untouched.
        if (dataDir != null) backupBeforeAccounts(conn, dataDir)
        // Likewise for a database from before servers (categories and roles).
        val preServers = backupBeforeServers(conn, dataDir)
        conn.createStatement().use {
            it.executeUpdate(
                """CREATE TABLE IF NOT EXISTS devices(
                    id TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    kind TEXT NOT NULL,
                    token_hash TEXT NOT NULL UNIQUE,
                    push_token TEXT NULL,
                    created_at INTEGER NOT NULL)"""
            )
            it.executeUpdate(
                """CREATE TABLE IF NOT EXISTS pairings(
                    id TEXT PRIMARY KEY,
                    code TEXT NOT NULL,
                    owner_id TEXT NOT NULL,
                    claimer_id TEXT NULL,
                    state TEXT NOT NULL,
                    expires_at INTEGER NOT NULL)"""
            )
            it.executeUpdate(
                """CREATE TABLE IF NOT EXISTS links(
                    a TEXT NOT NULL,
                    b TEXT NOT NULL,
                    PRIMARY KEY(a, b))"""
            )
            it.executeUpdate(
                """CREATE TABLE IF NOT EXISTS deliveries(
                    id TEXT PRIMARY KEY,
                    from_id TEXT NOT NULL,
                    to_id TEXT NOT NULL,
                    tabs_json TEXT NOT NULL,
                    sent_at INTEGER NOT NULL)"""
            )
            it.executeUpdate(
                """CREATE TABLE IF NOT EXISTS uploads(
                    id TEXT PRIMARY KEY,
                    owner_id TEXT NOT NULL,
                    relative_path TEXT NOT NULL,
                    mime TEXT NOT NULL,
                    size INTEGER NOT NULL,
                    offset INTEGER NOT NULL,
                    created_at INTEGER NOT NULL)"""
            )
            it.executeUpdate(
                """CREATE TABLE IF NOT EXISTS files(
                    id TEXT PRIMARY KEY,
                    owner_id TEXT NOT NULL,
                    name TEXT NOT NULL,
                    relative_path TEXT NOT NULL,
                    mime TEXT NOT NULL,
                    size INTEGER NOT NULL,
                    sha256 TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    delivery_id TEXT NULL,
                    sent_to TEXT NULL,
                    acked_at INTEGER NULL)"""
            )
            it.executeUpdate("CREATE INDEX IF NOT EXISTS files_delivery ON files(delivery_id)")
            // Spaces and chats belong to people: `spaces.admin_id`, `space_members.device_id`, `voice_rooms.creator_id`,
            // `chats.owner_id`, `chat_members.device_id`, `chat_messages.author_id`, `chat_invites.invitee_id`/`inviter_id`
            // and `chat_receipt_marks.device_id` hold person (account) ids, whatever the column is called. Guest rooms
            // (`rooms`), links, deliveries, uploads and files stay per device.
            // admin_id: a person id.
            it.executeUpdate(
                """CREATE TABLE IF NOT EXISTS spaces(
                    id TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    admin_id TEXT NOT NULL,
                    created_at INTEGER NOT NULL)"""
            )
            it.executeUpdate(
                // device_id: a person id.
                """CREATE TABLE IF NOT EXISTS space_members(
                    space_id TEXT NOT NULL,
                    device_id TEXT NOT NULL,
                    joined_at INTEGER NOT NULL,
                    PRIMARY KEY(space_id, device_id))"""
            )
            it.executeUpdate("CREATE INDEX IF NOT EXISTS space_members_device ON space_members(device_id)")
            it.executeUpdate(
                // creator_id: a person id.
                """CREATE TABLE IF NOT EXISTS voice_rooms(
                    id TEXT PRIMARY KEY,
                    space_id TEXT NOT NULL,
                    name TEXT NOT NULL,
                    creator_id TEXT NOT NULL,
                    created_at INTEGER NOT NULL)"""
            )
            it.executeUpdate("CREATE INDEX IF NOT EXISTS voice_rooms_space ON voice_rooms(space_id)")
            it.executeUpdate(
                """CREATE TABLE IF NOT EXISTS rooms(
                    id TEXT PRIMARY KEY,
                    owner_id TEXT NOT NULL,
                    secret_hash TEXT NOT NULL UNIQUE,
                    guest_id TEXT NULL,
                    created_at INTEGER NOT NULL,
                    expires_at INTEGER NOT NULL)"""
            )
            it.executeUpdate("CREATE INDEX IF NOT EXISTS rooms_owner ON rooms(owner_id)")
            it.executeUpdate("CREATE INDEX IF NOT EXISTS rooms_guest ON rooms(guest_id)")
            it.executeUpdate(
                // owner_id: a person id.
                // space_id: NULL for a DM or group DM.
                """CREATE TABLE IF NOT EXISTS chats(
                    id TEXT PRIMARY KEY,
                    space_id TEXT NULL,
                    name TEXT NOT NULL,
                    owner_id TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    rev INTEGER NOT NULL DEFAULT 0)"""
            )
            it.executeUpdate("CREATE INDEX IF NOT EXISTS chats_space ON chats(space_id)")
            it.executeUpdate(
                // device_id: a person id; read, seen and muted are per person.
                """CREATE TABLE IF NOT EXISTS chat_members(
                    chat_id TEXT NOT NULL,
                    device_id TEXT NOT NULL,
                    joined_at INTEGER NOT NULL,
                    read_rev INTEGER NOT NULL DEFAULT 0,
                    seen_rev INTEGER NOT NULL DEFAULT 0,
                    seen_at INTEGER NULL,
                    read_at INTEGER NULL,
                    PRIMARY KEY(chat_id, device_id))"""
            )
            it.executeUpdate("CREATE INDEX IF NOT EXISTS chat_members_device ON chat_members(device_id)")
            it.executeUpdate(
                // invitee_id, inviter_id: person ids.
                """CREATE TABLE IF NOT EXISTS chat_invites(
                    id TEXT PRIMARY KEY,
                    chat_id TEXT NOT NULL,
                    invitee_id TEXT NOT NULL,
                    inviter_id TEXT NOT NULL,
                    state TEXT NOT NULL,
                    created_at INTEGER NOT NULL)"""
            )
            it.executeUpdate(
                // device_id: a person id.
                """CREATE TABLE IF NOT EXISTS chat_receipt_marks(
                    chat_id TEXT NOT NULL,
                    device_id TEXT NOT NULL,
                    kind TEXT NOT NULL,
                    rev INTEGER NOT NULL,
                    at INTEGER NOT NULL)"""
            )
            it.executeUpdate("CREATE INDEX IF NOT EXISTS chat_receipt_marks_chat ON chat_receipt_marks(chat_id, device_id, kind, rev)")
            it.executeUpdate("CREATE INDEX IF NOT EXISTS chat_invites_chat ON chat_invites(chat_id)")
            it.executeUpdate("CREATE INDEX IF NOT EXISTS chat_invites_invitee ON chat_invites(invitee_id)")
            it.executeUpdate(
                // author_id: a person id.
                """CREATE TABLE IF NOT EXISTS chat_messages(
                    id TEXT PRIMARY KEY,
                    chat_id TEXT NOT NULL,
                    author_id TEXT NOT NULL,
                    rev INTEGER NOT NULL,
                    sent_at INTEGER NOT NULL,
                    edited_at INTEGER NULL,
                    deleted INTEGER NOT NULL DEFAULT 0,
                    deleted_by_admin INTEGER NOT NULL DEFAULT 0,
                    body_json TEXT NOT NULL,
                    event_json TEXT NULL)"""
            )
            it.executeUpdate("CREATE INDEX IF NOT EXISTS chat_messages_chat_rev ON chat_messages(chat_id, rev)")
            it.executeUpdate(
                """CREATE TABLE IF NOT EXISTS accounts(
                    id TEXT PRIMARY KEY,
                    username TEXT NOT NULL UNIQUE,
                    display_name TEXT NOT NULL,
                    pin_hash TEXT NOT NULL,
                    must_change_pin INTEGER NOT NULL DEFAULT 0,
                    pin_reset_by TEXT NULL,
                    pin_reset_at INTEGER NULL,
                    pin_reset_space TEXT NULL,
                    failed_pins INTEGER NOT NULL DEFAULT 0,
                    locked_until INTEGER NOT NULL DEFAULT 0,
                    lock_level INTEGER NOT NULL DEFAULT 0,
                    last_lock_at INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL)"""
            )
        }
        conn.createStatement().use {
            // One-off events for a device, delivered on its next event-socket connect and then deleted.
            it.executeUpdate("CREATE TABLE IF NOT EXISTS notices(device_id TEXT NOT NULL, json TEXT NOT NULL, created_at INTEGER NOT NULL)")
            it.executeUpdate("CREATE INDEX IF NOT EXISTS notices_device ON notices(device_id)")
        }
        addColumnIfMissing("devices", "account_id", "TEXT NULL")
        conn.createStatement().use { it.executeUpdate("CREATE INDEX IF NOT EXISTS devices_account ON devices(account_id)") }
        addColumnIfMissing("devices", "last_seen", "INTEGER NOT NULL DEFAULT 0")
        // An admin PIN reset signs devices out but keeps them: the revoked token's hash brings the device back on sign-in.
        addColumnIfMissing("devices", "signed_out", "INTEGER NOT NULL DEFAULT 0")
        addColumnIfMissing("devices", "revoked_token_hash", "TEXT NULL")
        conn.createStatement().use {
            it.executeUpdate("CREATE INDEX IF NOT EXISTS devices_revoked_token ON devices(revoked_token_hash)")
            // Every admin PIN reset, for the space's notice (7 days); a later reset never overwrites an earlier one.
            it.executeUpdate("CREATE TABLE IF NOT EXISTS pin_resets(space_id TEXT NOT NULL, admin_id TEXT NOT NULL, person_id TEXT NOT NULL, at INTEGER NOT NULL)")
            it.executeUpdate("CREATE INDEX IF NOT EXISTS pin_resets_space ON pin_resets(space_id, at)")
        }
        addColumnIfMissing("pairings", "kind", "TEXT NOT NULL DEFAULT 'PAIRING'")
        addColumnIfMissing("pairings", "space_id", "TEXT NULL")
        addColumnIfMissing("deliveries", "space_id", "TEXT NULL")
        addColumnIfMissing("deliveries", "space_name", "TEXT NULL")
        addColumnIfMissing("files", "downloaded_at", "INTEGER NULL")
        addColumnIfMissing("files", "chat_message_id", "TEXT NULL")
        conn.createStatement().use { it.executeUpdate("CREATE INDEX IF NOT EXISTS files_chat_message ON files(chat_message_id)") }
        // Relays that already hold the chat tables from an earlier build of this feature.
        addColumnIfMissing("chat_messages", "deleted_by_admin", "INTEGER NOT NULL DEFAULT 0")
        addColumnIfMissing("chat_messages", "event_json", "TEXT NULL")
        addColumnIfMissing("chat_messages", "created_rev", "INTEGER NULL")
        conn.createStatement().use { it.executeUpdate("UPDATE chat_messages SET created_rev=rev WHERE created_rev IS NULL") } // rows from before: first seen at their rev
        addColumnIfMissing("chat_members", "seen_rev", "INTEGER NOT NULL DEFAULT 0")
        addColumnIfMissing("chat_members", "seen_at", "INTEGER NULL")
        addColumnIfMissing("chat_members", "read_at", "INTEGER NULL")
        addColumnIfMissing("chats", "kind", "TEXT NOT NULL DEFAULT 'PRIVATE'")
        addColumnIfMissing("chat_members", "muted", "INTEGER NOT NULL DEFAULT 0")
        addColumnIfMissing("spaces", "default_channel_done", "INTEGER NOT NULL DEFAULT 0")
        addColumnIfMissing("spaces", "default_voice_done", "INTEGER NOT NULL DEFAULT 0")
        // Databases created before tombstones existed lack acked_at.
        val hasAckedAt = conn.createStatement().use { st ->
            st.executeQuery("PRAGMA table_info(files)").use { rs ->
                var found = false
                while (rs.next()) if (rs.getString("name") == "acked_at") found = true
                found
            }
        }
        if (!hasAckedAt) conn.createStatement().use { it.executeUpdate("ALTER TABLE files ADD COLUMN acked_at INTEGER NULL") }
        // Servers: categories hold every chat and voice room; roles carry permissions; locks are an Access as JSON.
        conn.createStatement().use {
            it.executeUpdate(
                """CREATE TABLE IF NOT EXISTS categories(
                    id TEXT PRIMARY KEY,
                    space_id TEXT NOT NULL,
                    name TEXT NOT NULL,
                    position INTEGER NOT NULL,
                    access_json TEXT NULL,
                    created_at INTEGER NOT NULL)"""
            )
            it.executeUpdate("CREATE INDEX IF NOT EXISTS categories_space ON categories(space_id)")
            it.executeUpdate(
                // permissions: comma-separated Permission names; built_in: 'admin', 'everyone' or NULL.
                """CREATE TABLE IF NOT EXISTS roles(
                    id TEXT PRIMARY KEY,
                    space_id TEXT NOT NULL,
                    name TEXT NOT NULL,
                    color TEXT NOT NULL,
                    position INTEGER NOT NULL,
                    show_separately INTEGER NOT NULL DEFAULT 0,
                    permissions TEXT NOT NULL DEFAULT '',
                    built_in TEXT NULL,
                    created_at INTEGER NOT NULL)"""
            )
            it.executeUpdate("CREATE INDEX IF NOT EXISTS roles_space ON roles(space_id)")
            it.executeUpdate(
                // person_id: a person id. The Admin role is never stored here (it is the space's admin_id), nor @everyone.
                """CREATE TABLE IF NOT EXISTS member_roles(
                    space_id TEXT NOT NULL,
                    person_id TEXT NOT NULL,
                    role_id TEXT NOT NULL,
                    PRIMARY KEY(space_id, person_id, role_id))"""
            )
        }
        conn.createStatement().use {
            // Invite links. uses only ever grows, by one guarded UPDATE per join (never past max_uses).
            it.executeUpdate(
                """CREATE TABLE IF NOT EXISTS space_invites(
                    code TEXT PRIMARY KEY,
                    space_id TEXT NOT NULL,
                    created_by TEXT NOT NULL,
                    uses INTEGER NOT NULL DEFAULT 0,
                    max_uses INTEGER NULL,
                    expires_at INTEGER NULL,
                    revoked INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL,
                    ended_at INTEGER NULL)"""
            )
            it.executeUpdate("CREATE INDEX IF NOT EXISTS space_invites_space ON space_invites(space_id)")
        }
        for (t in listOf("chats", "voice_rooms")) {
            addColumnIfMissing(t, "category_id", "TEXT NULL")
            addColumnIfMissing(t, "position", "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing(t, "access_json", "TEXT NULL")
        }
        // DMs: dm_key is the two people's ids, sorted and joined by '|', so each pair has at most one DM.
        addColumnIfMissing("chats", "dm_key", "TEXT NULL")
        allowSpacelessChats()
        conn.createStatement().use {
            it.executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS chats_dm_key ON chats(dm_key) WHERE dm_key IS NOT NULL")
            // Friendships are stored both ways (one row per side), so each person's are one indexed lookup.
            it.executeUpdate(
                """CREATE TABLE IF NOT EXISTS friendships(
                    person_id TEXT NOT NULL,
                    friend_id TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    PRIMARY KEY(person_id, friend_id))"""
            )
            it.executeUpdate(
                """CREATE TABLE IF NOT EXISTS friend_requests(
                    id TEXT PRIMARY KEY,
                    from_id TEXT NOT NULL,
                    to_id TEXT NOT NULL,
                    created_at INTEGER NOT NULL)"""
            )
            it.executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS friend_requests_pair ON friend_requests(from_id, to_id)")
            it.executeUpdate("CREATE INDEX IF NOT EXISTS friend_requests_to ON friend_requests(to_id)")
            it.executeUpdate(
                """CREATE TABLE IF NOT EXISTS blocks(
                    blocker_id TEXT NOT NULL,
                    blocked_id TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    PRIMARY KEY(blocker_id, blocked_id))"""
            )
            it.executeUpdate("CREATE INDEX IF NOT EXISTS blocks_blocked ON blocks(blocked_id)")
            // One-off steps already done (key -> value).
            it.executeUpdate("CREATE TABLE IF NOT EXISTS meta(key TEXT PRIMARY KEY, value TEXT NOT NULL)")
            // Personal pins: person_id (an account) pinned item_id (a chat or voice room of space_id) at position.
            it.executeUpdate(
                """CREATE TABLE IF NOT EXISTS space_pins(
                    space_id TEXT NOT NULL,
                    person_id TEXT NOT NULL,
                    item_id TEXT NOT NULL,
                    position INTEGER NOT NULL,
                    PRIMARY KEY(space_id, person_id, item_id))"""
            )
            it.executeUpdate("CREATE INDEX IF NOT EXISTS space_pins_item ON space_pins(item_id)")
        }
        moveToServers(preServers, System.currentTimeMillis())
        moveToFriends()
    }

    /**
     * Once per database (flagged in `meta`): every private chat of a server becomes a group DM, out of its server
     * (no space, owner, category or lock), named "{name} (from {server})". Its members, messages, receipts, mutes and
     * files stay as they are; its invites go. A private chat of two is a group DM too, not a DM. No friendships are made.
     */
    private fun moveToFriends() = transaction {
        val done = conn.prepareStatement("SELECT 1 FROM meta WHERE key=?").use {
            it.setString(1, FRIENDS_MIGRATION_KEY)
            it.executeQuery().use { rs -> rs.next() }
        }
        if (done) return@transaction
        val chats = conn.createStatement().use { st ->
            st.executeQuery(
                "SELECT c.id, c.name, s.name FROM chats c LEFT JOIN spaces s ON s.id=c.space_id WHERE c.kind='PRIVATE' AND c.space_id IS NOT NULL"
            ).use { rs -> buildList { while (rs.next()) add(Triple(rs.getString(1), rs.getString(2), rs.getString(3))) } }
        }
        for ((id, name, server) in chats) {
            val newName = if (server != null) "$name (from $server)" else name
            update(
                "UPDATE chats SET kind=?, space_id=NULL, owner_id='', category_id=NULL, position=0, access_json=NULL, dm_key=NULL, name=? WHERE id=?",
                ChatKind.GROUP_DM.name, newName, id,
            )
            update("DELETE FROM chat_invites WHERE chat_id=?", id)
        }
        update("INSERT INTO meta(key,value) VALUES(?,?)", FRIENDS_MIGRATION_KEY, "done")
    }

    /**
     * Databases from before friends hold `chats.space_id NOT NULL`; DMs and group DMs have no space. Rebuilds the table
     * once (SQLite can't drop a NOT NULL), copying every row as it is, in one transaction. A new database never needs it.
     */
    private fun allowSpacelessChats() {
        val notNull = conn.createStatement().use { st ->
            st.executeQuery("PRAGMA table_info(chats)").use { rs ->
                var nn = false
                while (rs.next()) if (rs.getString("name") == "space_id") nn = rs.getInt("notnull") != 0
                nn
            }
        }
        if (!notNull) return
        val cols = "id,space_id,name,owner_id,created_at,rev,kind,category_id,position,access_json,dm_key"
        transaction {
            conn.createStatement().use {
                it.executeUpdate(
                    """CREATE TABLE chats_spaceless(
                        id TEXT PRIMARY KEY,
                        space_id TEXT NULL,
                        name TEXT NOT NULL,
                        owner_id TEXT NOT NULL,
                        created_at INTEGER NOT NULL,
                        rev INTEGER NOT NULL DEFAULT 0,
                        kind TEXT NOT NULL DEFAULT 'PRIVATE',
                        category_id TEXT NULL,
                        position INTEGER NOT NULL DEFAULT 0,
                        access_json TEXT NULL,
                        dm_key TEXT NULL)"""
                )
                it.executeUpdate("INSERT INTO chats_spaceless($cols) SELECT $cols FROM chats")
                it.executeUpdate("DROP TABLE chats")
                it.executeUpdate("ALTER TABLE chats_spaceless RENAME TO chats")
                it.executeUpdate("CREATE INDEX IF NOT EXISTS chats_space ON chats(space_id)")
            }
        }
    }

    /**
     * Gives every space its "General" category (holding every chat and voice room without one, in their old order), its
     * Admin role and its @everyone role (with Create invites), where missing; idempotent. A database from before servers
     * ([preServers]) also has its pending space join codes retired: they stop working.
     */
    private fun moveToServers(preServers: Boolean, nowMs: Long) = transaction {
        val spaces = conn.createStatement().use { st ->
            st.executeQuery("SELECT id FROM spaces ORDER BY created_at, id").use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }
        for (spaceId in spaces) {
            ensureServerDefaults(spaceId, nowMs)
            val general = firstCategoryId(spaceId)
            for (t in listOf("chats", "voice_rooms")) {
                val orphans = conn.prepareStatement("SELECT id FROM $t WHERE space_id=? AND category_id IS NULL ORDER BY created_at, id").use { st ->
                    st.setString(1, spaceId)
                    st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
                }
                if (orphans.isEmpty()) continue
                val start = nextPosition(t, general)
                orphans.forEachIndexed { i, id -> update("UPDATE $t SET category_id=?, position=? WHERE id=?", general, start + i, id) }
            }
        }
        if (preServers) update("DELETE FROM pairings WHERE kind='SPACE_INVITE' AND state IN ('PENDING','CLAIMED')")
    }

    /** Creates [spaceId]'s "General" category and its built-in roles, those that are missing. */
    private fun ensureServerDefaults(spaceId: String, nowMs: Long) {
        if (categoryRows("space_id=?", spaceId).isEmpty()) {
            update("INSERT INTO categories(id,space_id,name,position,access_json,created_at) VALUES(?,?,?,0,NULL,?)", newId(), spaceId, DEFAULT_CATEGORY, nowMs)
        }
        val roles = roleRows("space_id=?", spaceId)
        if (roles.none { it.builtIn == ROLE_ADMIN }) {
            update("UPDATE roles SET position=position+1 WHERE space_id=?", spaceId)
            update(
                "INSERT INTO roles(id,space_id,name,color,position,show_separately,permissions,built_in,created_at) VALUES(?,?,?,?,0,1,?,?,?)",
                newId(), spaceId, "Admin", "amber", permissionsText(Permission.entries.toSet()), ROLE_ADMIN, nowMs,
            )
        }
        if (roles.none { it.builtIn == ROLE_EVERYONE }) {
            val last = roleRows("space_id=?", spaceId).maxOf { it.position }
            update(
                "INSERT INTO roles(id,space_id,name,color,position,show_separately,permissions,built_in,created_at) VALUES(?,?,?,?,?,0,?,?,?)",
                newId(), spaceId, "@everyone", "blue", last + 1, permissionsText(setOf(Permission.CREATE_INVITES)), ROLE_EVERYONE, nowMs,
            )
        }
    }

    /** Additive upgrade for relays whose database predates [column]. */
    private fun addColumnIfMissing(table: String, column: String, definition: String) {
        val present = conn.createStatement().use { st ->
            st.executeQuery("PRAGMA table_info($table)").use { rs ->
                var found = false
                while (rs.next()) if (rs.getString("name") == column) found = true
                found
            }
        }
        if (!present) conn.createStatement().use { it.executeUpdate("ALTER TABLE $table ADD COLUMN $column $definition") }
    }

    private fun ResultSet.toPairing() = PairingRow(
        getString("id"), getString("code"), getString("owner_id"), getString("claimer_id"),
        PairingState.valueOf(getString("state")), getLong("expires_at"),
        CodeKind.valueOf(getString("kind")), getString("space_id"),
    )

    private fun ResultSet.toSpace() = SpaceRow(getString("id"), getString("name"), getString("admin_id"), getLong("created_at"))

    private fun ResultSet.toDevice() =
        DeviceRow(
            getString("id"), getString("name"), DeviceKind.valueOf(getString("kind")), getString("push_token"), getString("account_id"),
            getInt("signed_out") != 0,
        )

    private fun ResultSet.toAccount() = AccountRow(
        getString("id"), getString("username"), getString("display_name"), getString("pin_hash"),
        getInt("must_change_pin") != 0, getString("pin_reset_by"),
        getLong("pin_reset_at").takeUnless { wasNull() }, getString("pin_reset_space"),
        getInt("failed_pins"), getLong("locked_until"), getInt("lock_level"), getLong("last_lock_at"), getLong("created_at"),
    )

    @Synchronized
    fun usernameTaken(username: String): Boolean =
        conn.prepareStatement("SELECT 1 FROM accounts WHERE username=?").use {
            it.setString(1, Names.key(username))
            it.executeQuery().use { rs -> rs.next() }
        }

    /** True when [displayName] (by [Names.key]) equals the username of an account other than [exceptAccount]. */
    @Synchronized
    fun displayNameClashes(displayName: String, exceptAccount: String?): Boolean =
        conn.prepareStatement("SELECT 1 FROM accounts WHERE username=? AND id<>?").use {
            it.setString(1, Names.key(displayName))
            it.setString(2, exceptAccount ?: "")
            it.executeQuery().use { rs -> rs.next() }
        }

    /** Null when [username] is taken or [displayName] equals another account's username. [username] is already normalised. */
    @Synchronized
    fun createAccount(id: String, username: String, displayName: String, pinHash: String, nowMs: Long): AccountRow? =
        transaction {
            if (usernameTaken(username) || displayNameClashes(displayName, null)) return@transaction null
            conn.prepareStatement("INSERT INTO accounts(id,username,display_name,pin_hash,created_at) VALUES(?,?,?,?,?)").use {
                it.setString(1, id); it.setString(2, username); it.setString(3, displayName)
                it.setString(4, pinHash); it.setLong(5, nowMs)
                it.executeUpdate()
            }
            account(id)
        }

    /**
     * A new account and its first, new device, in one transaction: null (nothing written) when [username] is taken or
     * [displayName] equals another account's username; if the device insert fails, the account is rolled back too.
     */
    @Synchronized
    fun createAccountWithNewDevice(
        username: String, displayName: String, pinHash: String, deviceName: String, kind: DeviceKind, tokenHash: String, nowMs: Long,
    ): Pair<AccountRow, DeviceRow>? = transaction {
        val a = createAccount(newId(), username, displayName, pinHash, nowMs) ?: return@transaction null
        val d = createDevice(deviceName, kind, tokenHash, nowMs)
        setDeviceAccount(d.id, a.id)
        a to d.copy(accountId = a.id)
    }

    /**
     * A device from before accounts creates an account and becomes its first device, lending it its id
     * ([adoptLegacyDevice]) and taking the name [deviceName], in one transaction. Null (nothing written) when the names
     * clash as in [createAccount], or when [legacyId] is not an account-less, non-guest device or its id is already an
     * account (a second create from the same device, such as a double tap).
     */
    @Synchronized
    fun createAccountAdopting(legacyId: String, username: String, displayName: String, pinHash: String, deviceName: String, nowMs: Long): AccountRow? =
        transaction {
            val d = device(legacyId)
            if (d == null || d.kind == DeviceKind.GUEST || d.accountId != null || account(legacyId) != null) return@transaction null
            val a = createAccount(legacyId, username, displayName, pinHash, nowMs) ?: return@transaction null
            adoptLegacyDevice(legacyId, a, nowMs)
            rename(legacyId, deviceName)
            a
        }

    @Synchronized
    fun account(id: String): AccountRow? =
        conn.prepareStatement("SELECT * FROM accounts WHERE id=?").use {
            it.setString(1, id)
            it.executeQuery().use { rs -> if (rs.next()) rs.toAccount() else null }
        }

    @Synchronized
    fun accountByUsername(username: String): AccountRow? =
        conn.prepareStatement("SELECT * FROM accounts WHERE username=?").use {
            it.setString(1, Names.key(username))
            it.executeQuery().use { rs -> if (rs.next()) rs.toAccount() else null }
        }

    /** False when the account is missing or [name] equals another account's username. Display names need not be unique. */
    @Synchronized
    fun setDisplayName(id: String, name: String): Boolean = transaction {
        if (displayNameClashes(name, id)) return@transaction false
        conn.prepareStatement("UPDATE accounts SET display_name=? WHERE id=?").use {
            it.setString(1, name); it.setString(2, id)
            it.executeUpdate() > 0
        }
    }

    /** Sets the PIN. Without [mustChange] it is the person's own choice, so a pending admin reset is cleared too. */
    @Synchronized
    fun setPin(id: String, hash: String, mustChange: Boolean) {
        val sql = if (mustChange) "UPDATE accounts SET pin_hash=?, must_change_pin=1 WHERE id=?"
        else "UPDATE accounts SET pin_hash=?, must_change_pin=0, pin_reset_by=NULL, pin_reset_at=NULL WHERE id=?"
        conn.prepareStatement(sql).use {
            it.setString(1, hash); it.setString(2, id)
            it.executeUpdate()
        }
    }

    /**
     * The relay owner's `--reset-pin`: the new [hash] with `must_change_pin`, and the lockout lifted entirely (failure
     * count, lock and doubling level), so a person who locked themselves out can sign in with it at once.
     */
    @Synchronized
    fun ownerResetPin(id: String, hash: String) {
        update("UPDATE accounts SET pin_hash=?, must_change_pin=1, failed_pins=0, locked_until=0, lock_level=0 WHERE id=?", hash, id)
    }

    /**
     * The one rule for an admin PIN reset: [adminId] must be the admin of [spaceId] (else [ResetCheck.NOT_ADMIN], also
     * for a space that does not exist), [personId] must not be the admin themself ([ResetCheck.SELF]) and must be a
     * member of it ([ResetCheck.NOT_MEMBER]).
     */
    @Synchronized
    fun canResetPin(adminId: String, personId: String, spaceId: String): ResetCheck = when {
        space(spaceId)?.adminId != adminId -> ResetCheck.NOT_ADMIN
        personId == adminId -> ResetCheck.SELF
        !isSpaceMember(spaceId, personId) -> ResetCheck.NOT_MEMBER
        else -> ResetCheck.OK
    }

    /**
     * Admin [adminId] resets [personId]'s PIN in [spaceId], in one transaction: the new [hash] with `must_change_pin`,
     * who reset it, where and when (also kept in `pin_resets` for the space's notice), the lockout cleared, and every
     * device of the person signed out ([signOutAccount]). Returns the person's device ids, whose live sessions the caller
     * then ends. The caller has checked [canResetPin].
     */
    @Synchronized
    fun resetPin(personId: String, adminId: String, spaceId: String, hash: String, nowMs: Long): List<String> = transaction {
        update(
            "UPDATE accounts SET pin_hash=?, must_change_pin=1, pin_reset_by=?, pin_reset_at=?, pin_reset_space=?, failed_pins=0, locked_until=0 WHERE id=?",
            hash, adminId, nowMs, spaceId, personId,
        )
        update("INSERT INTO pin_resets(space_id, admin_id, person_id, at) VALUES(?,?,?,?)", spaceId, adminId, personId, nowMs)
        signOutAccount(personId)
    }

    /**
     * Signs out every device of [accountId] but keeps their rows: each token stops working at once (its hash is replaced
     * by an unusable value and kept as `revoked_token_hash`, see [reattachDevice]). Returns all the account's device ids.
     */
    @Synchronized
    fun signOutAccount(accountId: String): List<String> = transaction {
        devicesOf(accountId).map { it.id }.onEach { markSignedOut(it) }
    }

    /** Signs [deviceId] out keeping its row (see [signOutAccount]); one already signed out keeps its first revoked token. */
    @Synchronized
    fun markSignedOut(deviceId: String) {
        update(
            "UPDATE devices SET revoked_token_hash=token_hash, token_hash=?, signed_out=1 WHERE id=? AND signed_out=0",
            "revoked:" + newToken(), deviceId,
        )
    }

    /** The signed-out device whose token, before it was revoked, hashed to [hash]. */
    @Synchronized
    fun deviceByRevokedTokenHash(hash: String): DeviceRow? =
        conn.prepareStatement("SELECT * FROM devices WHERE revoked_token_hash=? AND signed_out=1").use {
            it.setString(1, hash)
            it.executeQuery().use { rs -> if (rs.next()) rs.toDevice() else null }
        }

    /** Brings signed-out [deviceId] back with a new token (hash [tokenHash]); the revoked token is spent. */
    @Synchronized
    fun reattachDevice(deviceId: String, tokenHash: String) {
        update("UPDATE devices SET token_hash=?, revoked_token_hash=NULL, signed_out=0 WHERE id=?", tokenHash, deviceId)
    }

    /** The admin PIN resets in [spaceId] at or after [sinceMs], oldest first: (admin id, person id, at). */
    @Synchronized
    fun pinResetsIn(spaceId: String, sinceMs: Long): List<Triple<String, String, Long>> =
        conn.prepareStatement("SELECT admin_id, person_id, at FROM pin_resets WHERE space_id=? AND at>=? ORDER BY at, rowid").use {
            it.setString(1, spaceId); it.setLong(2, sinceMs)
            it.executeQuery().use { rs -> buildList { while (rs.next()) add(Triple(rs.getString(1), rs.getString(2), rs.getLong(3))) } }
        }

    /** Records who reset the PIN of [id] (an admin's account id), where and when. */
    @Synchronized
    fun setPinReset(id: String, byAccount: String, spaceId: String, nowMs: Long) {
        update("UPDATE accounts SET pin_reset_by=?, pin_reset_at=?, pin_reset_space=? WHERE id=?", byAccount, nowMs, spaceId, id)
    }

    /**
     * Counts a wrong PIN. The [PIN_FAILURES_BEFORE_LOCK]th locks sign-in for 15 min, doubling with each further
     * lockout up to 24 h; returns the new `locked_until` then, else null. The doubling level starts over after 24 h
     * with no lockout (counted from when the last lock ended).
     */
    @Synchronized
    fun recordPinFailure(id: String, nowMs: Long): Long? = transaction {
        val a = account(id) ?: return@transaction null
        val level = if (a.lastLockAt > 0 && nowMs - maxOf(a.lastLockAt, a.lockedUntil) >= LOCK_MAX_MS) 0 else a.lockLevel
        val failures = a.failedPins + 1
        if (failures < PIN_FAILURES_BEFORE_LOCK) {
            conn.prepareStatement("UPDATE accounts SET failed_pins=?, lock_level=? WHERE id=?").use {
                it.setInt(1, failures); it.setInt(2, level); it.setString(3, id)
                it.executeUpdate()
            }
            return@transaction null
        }
        val lockMs = minOf(LOCK_BASE_MS shl minOf(level, 16), LOCK_MAX_MS)
        val until = nowMs + lockMs
        conn.prepareStatement("UPDATE accounts SET failed_pins=0, locked_until=?, lock_level=?, last_lock_at=? WHERE id=?").use {
            it.setLong(1, until); it.setInt(2, level + 1); it.setLong(3, nowMs); it.setString(4, id)
            it.executeUpdate()
        }
        until
    }

    @Synchronized
    fun clearPinFailures(id: String) {
        conn.prepareStatement("UPDATE accounts SET failed_pins=0 WHERE id=?").use {
            it.setString(1, id)
            it.executeUpdate()
        }
    }

    @Synchronized
    fun devicesOf(accountId: String): List<DeviceRow> =
        conn.prepareStatement("SELECT * FROM devices WHERE account_id=? ORDER BY created_at, id").use {
            it.setString(1, accountId)
            it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toDevice()) } }
        }

    /** The devices of person [personId]; an id that is no account (a guest, or a device from before accounts) is its own device. */
    @Synchronized
    fun deviceIdsOf(personId: String): List<String> = devicesOf(personId).map { it.id }.ifEmpty { listOf(personId) }

    /** Kind of [accountId]'s most recently seen device, if it has any. */
    private fun latestKind(accountId: String): DeviceKind? =
        conn.prepareStatement("SELECT kind FROM devices WHERE account_id=? ORDER BY last_seen DESC, created_at DESC, id LIMIT 1").use {
            it.setString(1, accountId)
            it.executeQuery().use { rs -> if (rs.next()) DeviceKind.valueOf(rs.getString(1)) else null }
        }

    /** Person [id] (see [PersonRow]); null when it is neither an account nor a device. */
    @Synchronized
    fun person(id: String): PersonRow? =
        account(id)?.let { PersonRow(it.id, it.username, it.displayName, latestKind(it.id) ?: device(it.id)?.kind ?: DeviceKind.PC) }
            ?: device(id)?.let { PersonRow(it.id, null, it.name, it.kind) }

    /** The latest `last_seen` over person [personId]'s devices (0 when never seen). */
    @Synchronized
    fun personLastSeen(personId: String): Long =
        conn.prepareStatement("SELECT COALESCE(MAX(last_seen),0) FROM devices WHERE account_id=? OR id=?").use {
            it.setString(1, personId); it.setString(2, personId)
            it.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
        }

    /**
     * The person of each row of `<table> m`, whose `m.device_id` holds a person id: [PersonRow] columns `pid`, `username`,
     * `pname`, `pkind`. Rows whose id is neither an account nor a device are skipped.
     */
    private fun personQuery(table: String, where: String, order: String) = """
        SELECT m.device_id AS pid, a.username AS username, COALESCE(a.display_name, d.name) AS pname,
          COALESCE((SELECT x.kind FROM devices x WHERE x.account_id=m.device_id ORDER BY x.last_seen DESC, x.created_at DESC, x.id LIMIT 1), d.kind, 'PC') AS pkind
        FROM $table m LEFT JOIN accounts a ON a.id=m.device_id LEFT JOIN devices d ON d.id=m.device_id
        WHERE $where AND (a.id IS NOT NULL OR d.id IS NOT NULL) ORDER BY $order"""

    private fun ResultSet.toPerson() = PersonRow(getString("pid"), getString("username"), getString("pname"), DeviceKind.valueOf(getString("pkind")))

    @Synchronized
    fun setDeviceAccount(deviceId: String, accountId: String) {
        conn.prepareStatement("UPDATE devices SET account_id=? WHERE id=?").use {
            it.setString(1, accountId); it.setString(2, deviceId)
            it.executeUpdate()
        }
    }

    /**
     * A device from before accounts became the first device of [account], whose id is the device's own: nothing is
     * rewritten, its data is already the person's. The device joins the account and its links are cleaned up
     * ([dropLinksOnMoveOver]); one transaction.
     */
    @Synchronized
    fun adoptLegacyDevice(deviceId: String, account: AccountRow, nowMs: Long = System.currentTimeMillis()) = transaction {
        require(deviceId == account.id) { "an adopted device lends the account its id" }
        setDeviceAccount(deviceId, account.id)
        dropLinksOnMoveOver(deviceId, account.id, nowMs)
    }

    /**
     * A device from before accounts signed in to [accountId]: in one transaction every person id equal to [deviceId] is
     * rewritten to [accountId], collapsing what the person then holds twice (see each step), the device joins the account
     * and its links are cleaned up ([dropLinksOnMoveOver]). Rows are rewritten, never re-joined: no chat event is added
     * and no limit is checked. Every touched chat's rev is bumped (each rewritten message moves to a new rev, as an
     * edit does, so clients re-sync it). Guest rooms, links, deliveries, uploads and files stay per device.
     * A no-op (beyond setting the account) when [deviceId] is [accountId]: the account's first device signing in again.
     */
    @Synchronized
    fun mergeLegacyDevice(deviceId: String, accountId: String, nowMs: Long = System.currentTimeMillis()): MergeResult = transaction {
        setDeviceAccount(deviceId, accountId)
        if (deviceId == accountId) return@transaction MergeResult()
        val d = deviceId
        val a = accountId
        fun ids(sql: String, vararg args: String): Set<String> = conn.prepareStatement(sql).use { st ->
            args.forEachIndexed { i, v -> st.setString(i + 1, v) }
            st.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getString(1)) } }
        }
        val spaces = LinkedHashSet<String>()
        val chats = LinkedHashSet<String>()

        // Spaces: one membership per (space, person), the earliest joined_at; the admin seat follows (admin beats member).
        spaces += ids("SELECT space_id FROM space_members WHERE device_id=?", d)
        spaces += ids("SELECT id FROM spaces WHERE admin_id=?", d)
        update(
            """UPDATE space_members SET joined_at=MIN(joined_at, (SELECT o.joined_at FROM space_members o WHERE o.space_id=space_members.space_id AND o.device_id=?))
               WHERE device_id=? AND space_id IN (SELECT space_id FROM space_members WHERE device_id=?)""", d, a, d,
        )
        update("DELETE FROM space_members WHERE device_id=? AND space_id IN (SELECT space_id FROM space_members WHERE device_id=?)", d, a)
        update("UPDATE space_members SET device_id=? WHERE device_id=?", a, d)
        update("UPDATE spaces SET admin_id=? WHERE admin_id=?", a, d)
        spaces += ids("SELECT space_id FROM voice_rooms WHERE creator_id=?", d)
        update("UPDATE voice_rooms SET creator_id=? WHERE creator_id=?", a, d)
        // Roles: held once per (space, person, role); locks naming the device name the person.
        update(
            """DELETE FROM member_roles WHERE person_id=? AND EXISTS (SELECT 1 FROM member_roles o
               WHERE o.space_id=member_roles.space_id AND o.role_id=member_roles.role_id AND o.person_id=?)""", d, a,
        )
        update("UPDATE member_roles SET person_id=? WHERE person_id=?", a, d)
        for (sp in spaces) rewriteAccess(sp) { x -> if (d in x.personIds) x.copy(personIds = x.personIds.map { if (it == d) a else it }.distinct()) else x }

        // Chat members: one row per (chat, person); earliest joined_at, the further read and seen markers, muted if either was.
        class Member(val chatId: String, val joinedAt: Long, val readRev: Long, val readAt: Long?, val seenRev: Long, val seenAt: Long?, val muted: Boolean)
        fun membersWhere(person: String): Map<String, Member> = conn.prepareStatement("SELECT * FROM chat_members WHERE device_id=?").use { st ->
            st.setString(1, person)
            st.executeQuery().use { rs ->
                buildMap {
                    while (rs.next()) {
                        val readAt = rs.getLong("read_at").takeIf { !rs.wasNull() }
                        val seenAt = rs.getLong("seen_at").takeIf { !rs.wasNull() }
                        val m = Member(rs.getString("chat_id"), rs.getLong("joined_at"), rs.getLong("read_rev"), readAt, rs.getLong("seen_rev"), seenAt, rs.getInt("muted") != 0)
                        put(m.chatId, m)
                    }
                }
            }
        }
        val accountRows = membersWhere(a)
        for (m in membersWhere(d).values) {
            chats += m.chatId
            val o = accountRows[m.chatId]
            if (o == null) {
                update("UPDATE chat_members SET device_id=? WHERE chat_id=? AND device_id=?", a, m.chatId, d)
                continue
            }
            val read = if (m.readRev > o.readRev) m else o
            val seen = if (m.seenRev > o.seenRev) m else o
            update(
                "UPDATE chat_members SET joined_at=?, read_rev=?, read_at=?, seen_rev=?, seen_at=?, muted=? WHERE chat_id=? AND device_id=?",
                minOf(m.joinedAt, o.joinedAt), read.readRev, read.readAt, seen.seenRev, seen.seenAt, if (m.muted || o.muted) 1 else 0, m.chatId, a,
            )
            update("DELETE FROM chat_members WHERE chat_id=? AND device_id=?", m.chatId, d)
        }
        chats += ids("SELECT id FROM chats WHERE owner_id=?", d)
        update("UPDATE chats SET owner_id=? WHERE owner_id=?", a, d)

        // Invites: rewritten; an invite of the person by themself, or to a chat they are now in, goes. Where one invitee
        // then holds several invites to one chat (both the device and the account invited, or invited the same third
        // person), one is kept: a live one (pending or approved, unexpired) before a finished or expired one, then the
        // most advanced state, then the newest.
        val inviteChats = ids("SELECT chat_id FROM chat_invites WHERE invitee_id=? OR inviter_id=?", d, d)
        update("UPDATE chat_invites SET invitee_id=? WHERE invitee_id=?", a, d)
        update("UPDATE chat_invites SET inviter_id=? WHERE inviter_id=?", a, d)
        val parties = LinkedHashSet<String>()
        for (chatId in inviteChats) {
            parties += inviteParties(chatId)
            chats += chatId
            update(
                """DELETE FROM chat_invites WHERE chat_id=? AND invitee_id=? AND
                   (inviter_id=invitee_id OR EXISTS (SELECT 1 FROM chat_members m WHERE m.chat_id=chat_invites.chat_id AND m.device_id=chat_invites.invitee_id))""",
                chatId, a,
            )
            val chat = chat(chatId) ?: continue
            val rows = conn.prepareStatement("SELECT * FROM chat_invites WHERE chat_id=?").use { st ->
                st.setString(1, chatId)
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toInvite()) } }
            }
            for (group in rows.groupBy { it.inviteeId }.values.filter { it.size > 1 }) {
                val keep = group.maxWithOrNull(compareBy<ChatInviteRow>(
                    { if (inviteLive(it, chat, nowMs)) 1 else 0 }, { inviteRank(it.state) }, { it.createdAtMs }, { it.id },
                ))
                group.filter { it != keep }.forEach { update("DELETE FROM chat_invites WHERE id=?", it.id) }
            }
        }
        if (inviteChats.isNotEmpty()) parties += a

        // Receipt marks: rewritten, one per (chat, person, kind, rev), the earliest.
        val markChats = ids("SELECT DISTINCT chat_id FROM chat_receipt_marks WHERE device_id=?", d)
        chats += markChats
        update("UPDATE chat_receipt_marks SET device_id=? WHERE device_id=?", a, d)
        if (markChats.isNotEmpty()) update(
            """DELETE FROM chat_receipt_marks WHERE device_id=? AND EXISTS (SELECT 1 FROM chat_receipt_marks o
               WHERE o.chat_id=chat_receipt_marks.chat_id AND o.device_id=chat_receipt_marks.device_id AND o.kind=chat_receipt_marks.kind
               AND o.rev=chat_receipt_marks.rev AND (o.at<chat_receipt_marks.at OR (o.at=chat_receipt_marks.at AND o.rowid<chat_receipt_marks.rowid)))""",
            a,
        )

        update("UPDATE pairings SET owner_id=? WHERE owner_id=?", a, d)
        update("UPDATE pairings SET claimer_id=? WHERE claimer_id=?", a, d)

        // Messages: the author, the person ids of system entries and the mentions; each rewritten one moves to a new rev.
        class Msg(val id: String, val chatId: String, val authorId: String, val body: String, val event: String?)
        val candidates = conn.prepareStatement(
            "SELECT id, chat_id, author_id, body_json, event_json FROM chat_messages WHERE author_id=? OR instr(body_json, ?)>0 OR instr(event_json, ?)>0 ORDER BY chat_id, rev, id",
        ).use { st ->
            st.setString(1, d); st.setString(2, d); st.setString(3, d)
            st.executeQuery().use { rs -> buildList { while (rs.next()) add(Msg(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5))) } }
        }
        val bumped = HashSet<String>()
        for (m in candidates) {
            val body = MjolnirJson.decodeFromString(StoredChatBody.serializer(), m.body)
            val newBody = if (d in body.mentions) {
                MjolnirJson.encodeToString(StoredChatBody.serializer(), body.copy(mentions = body.mentions.map { if (it == d) a else it }.distinct()))
            } else m.body
            val newEvent = m.event?.let { json ->
                val event = MjolnirJson.decodeFromString(ChatEvent.serializer(), json)
                val replaced = event.replacingPerson(d, a)
                if (replaced == event) json else MjolnirJson.encodeToString(ChatEvent.serializer(), replaced)
            }
            val newAuthor = if (m.authorId == d) a else m.authorId
            if (newAuthor == m.authorId && newBody == m.body && newEvent == m.event) continue
            chats += m.chatId
            bumped += m.chatId
            update("UPDATE chat_messages SET author_id=?, body_json=?, event_json=?, rev=? WHERE id=?", newAuthor, newBody, newEvent, nextRev(m.chatId), m.id)
        }
        // Chats touched only through members, invites or marks get one bump, so receivers re-sync them.
        chats.filter { it !in bumped }.forEach { if (chat(it) != null) nextRev(it) }

        dropLinksOnMoveOver(d, a, nowMs)
        MergeResult(spaces, chats.filterTo(LinkedHashSet()) { chat(it) != null }, parties)
    }

    /** A pending or approved invite that has not expired. */
    private fun inviteLive(inv: ChatInviteRow, chat: ChatRow, nowMs: Long): Boolean =
        (inv.state == InviteState.PENDING_APPROVAL || inv.state == InviteState.APPROVED) && !inviteExpired(inv, chat, nowMs)

    /** Lifecycle order of an invite's state, for keeping the most advanced of duplicates in the same class (live or not). */
    private fun inviteRank(state: InviteState): Int = when (state) {
        InviteState.PENDING_APPROVAL -> 0
        InviteState.APPROVED -> 1
        InviteState.DENIED, InviteState.DECLINED -> 2
    }

    /**
     * After [deviceId] joined [accountId]: its links whose other side already has an account go. A link within one
     * account just goes; one between two people goes with a [RelayEvent.LinkRemoved] notice stored for each side. A link
     * to a guest is kept, and one whose other side has no account yet waits until that side moves over.
     */
    private fun dropLinksOnMoveOver(deviceId: String, accountId: String, nowMs: Long) {
        for (other in linkedDevices(deviceId)) {
            if (other.kind == DeviceKind.GUEST) continue
            val otherAccount = other.accountId ?: continue
            unlink(deviceId, other.id)
            if (otherAccount == accountId) continue
            val mine = account(accountId)?.displayName ?: device(deviceId)?.name.orEmpty()
            val theirs = account(otherAccount)?.displayName ?: other.name
            addNotice(deviceId, RelayEvent.LinkRemoved(theirs), nowMs)
            addNotice(other.id, RelayEvent.LinkRemoved(mine), nowMs)
        }
    }

    internal fun addNotice(deviceId: String, event: RelayEvent, nowMs: Long) {
        update("INSERT INTO notices(device_id,json,created_at) VALUES(?,?,?)", deviceId, MjolnirJson.encodeToString(RelayEvent.serializer(), event), nowMs)
    }

    /** The stored notices of [deviceId] (encoded [RelayEvent]s, oldest first), removed as they are taken: each is delivered once. */
    @Synchronized
    fun takeNotices(deviceId: String): List<String> = transaction {
        val rows = conn.prepareStatement("SELECT json FROM notices WHERE device_id=? ORDER BY created_at, rowid").use { st ->
            st.setString(1, deviceId)
            st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }
        if (rows.isNotEmpty()) update("DELETE FROM notices WHERE device_id=?", deviceId)
        rows
    }

    @Synchronized
    fun createDevice(name: String, kind: DeviceKind, tokenHash: String, nowMs: Long, id: String = newId()): DeviceRow {
        conn.prepareStatement("INSERT INTO devices(id,name,kind,token_hash,created_at) VALUES(?,?,?,?,?)").use {
            it.setString(1, id); it.setString(2, name); it.setString(3, kind.name)
            it.setString(4, tokenHash); it.setLong(5, nowMs)
            it.executeUpdate()
        }
        return DeviceRow(id, name, kind, null)
    }

    @Synchronized
    fun deviceByTokenHash(hash: String): DeviceRow? =
        conn.prepareStatement("SELECT * FROM devices WHERE token_hash=?").use {
            it.setString(1, hash)
            it.executeQuery().use { rs -> if (rs.next()) rs.toDevice() else null }
        }

    @Synchronized
    fun device(id: String): DeviceRow? =
        conn.prepareStatement("SELECT * FROM devices WHERE id=?").use {
            it.setString(1, id)
            it.executeQuery().use { rs -> if (rs.next()) rs.toDevice() else null }
        }

    @Synchronized
    fun setPushToken(deviceId: String, token: String) {
        conn.prepareStatement("UPDATE devices SET push_token=? WHERE id=?").use {
            it.setString(1, token); it.setString(2, deviceId); it.executeUpdate()
        }
    }

    @Synchronized
    fun rename(id: String, name: String) {
        conn.prepareStatement("UPDATE devices SET name=? WHERE id=?").use {
            it.setString(1, name); it.setString(2, id); it.executeUpdate()
        }
    }

    /** Replaces only the owner's previous PENDING code of the same [kind] and [spaceId]. */
    @Synchronized
    fun createPairing(
        ownerId: String, code: String, nowMs: Long,
        kind: CodeKind = CodeKind.PAIRING, spaceId: String? = null,
    ): PairingRow {
        conn.prepareStatement(
            "DELETE FROM pairings WHERE owner_id=? AND state='PENDING' AND kind=? AND space_id IS ?"
        ).use {
            it.setString(1, ownerId); it.setString(2, kind.name); it.setString(3, spaceId); it.executeUpdate()
        }
        val row = PairingRow(newId(), code, ownerId, null, PairingState.PENDING, nowMs + Limits.PAIRING_TTL_MS, kind, spaceId)
        conn.prepareStatement(
            "INSERT INTO pairings(id,code,owner_id,claimer_id,state,expires_at,kind,space_id) VALUES(?,?,?,NULL,?,?,?,?)"
        ).use {
            it.setString(1, row.id); it.setString(2, row.code); it.setString(3, ownerId)
            it.setString(4, row.state.name); it.setLong(5, row.expiresAtMs)
            it.setString(6, kind.name); it.setString(7, spaceId)
            it.executeUpdate()
        }
        return row
    }

    /** The unexpired PENDING pairing holding [code], if any. */
    @Synchronized
    fun openPairingByCode(code: String, nowMs: Long): PairingRow? =
        conn.prepareStatement("SELECT * FROM pairings WHERE code=? AND state='PENDING' AND expires_at>=?").use {
            it.setString(1, code); it.setLong(2, nowMs)
            it.executeQuery().use { rs -> if (rs.next()) rs.toPairing() else null }
        }

    /** Atomically moves the open pairing for [code] to CLAIMED; null when none is open. */
    @Synchronized
    fun claimPairing(code: String, claimerId: String, nowMs: Long): PairingRow? {
        val open = openPairingByCode(code, nowMs) ?: return null
        conn.prepareStatement("UPDATE pairings SET state='CLAIMED', claimer_id=? WHERE id=? AND state='PENDING'").use {
            it.setString(1, claimerId); it.setString(2, open.id)
            if (it.executeUpdate() == 0) return null
        }
        return open.copy(claimerId = claimerId, state = PairingState.CLAIMED)
    }

    @Synchronized
    fun pairing(id: String): PairingRow? =
        conn.prepareStatement("SELECT * FROM pairings WHERE id=?").use {
            it.setString(1, id)
            it.executeQuery().use { rs -> if (rs.next()) rs.toPairing() else null }
        }

    @Synchronized
    fun setPairingState(id: String, state: PairingState) {
        conn.prepareStatement("UPDATE pairings SET state=? WHERE id=?").use {
            it.setString(1, state.name); it.setString(2, id); it.executeUpdate()
        }
    }

    @Synchronized
    fun link(a: String, b: String) {
        val (x, y) = if (a < b) a to b else b to a
        conn.prepareStatement("INSERT OR IGNORE INTO links(a,b) VALUES(?,?)").use {
            it.setString(1, x); it.setString(2, y); it.executeUpdate()
        }
    }

    @Synchronized
    fun areLinked(a: String, b: String): Boolean {
        val (x, y) = if (a < b) a to b else b to a
        return conn.prepareStatement("SELECT 1 FROM links WHERE a=? AND b=?").use {
            it.setString(1, x); it.setString(2, y)
            it.executeQuery().use { rs -> rs.next() }
        }
    }

    /** Devices linked to [deviceId]: since pairing went, only a guest and its room's owner are ever linked. */
    @Synchronized
    fun linkedDevices(deviceId: String): List<DeviceRow> =
        conn.prepareStatement(
            """SELECT d.* FROM devices d JOIN links l
               ON (l.a=? AND d.id=l.b) OR (l.b=? AND d.id=l.a) ORDER BY d.created_at, d.id"""
        ).use {
            it.setString(1, deviceId); it.setString(2, deviceId)
            it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toDevice()) } }
        }

    @Synchronized
    fun unlink(a: String, b: String) {
        val (x, y) = if (a < b) a to b else b to a
        conn.prepareStatement("DELETE FROM links WHERE a=? AND b=?").use {
            it.setString(1, x); it.setString(2, y); it.executeUpdate()
        }
    }

    enum class Resolved { NOT_FOUND, FORBIDDEN, WON, ALREADY_ACCEPTED, FULL, SPACE_LIMIT, GUEST }

    /**
     * One atomic CLAIMED -> ACCEPTED/REJECTED transition of a SPACE_INVITE by its owner (the admin, a person id in
     * [personId]); accepting adds the claimer (a person) to the space, provided the owner still administers it and it
     * has room (FULL, with the pairing left CLAIMED). A PAIRING code from before accounts is NOT_FOUND: pairing went.
     */
    @Synchronized
    fun resolvePairing(id: String, personId: String, accept: Boolean, nowMs: Long,
        maxMembers: Int = Int.MAX_VALUE, maxSpaces: Int = Int.MAX_VALUE,
    ): Resolved = transaction {
        val row = pairing(id)
        if (row == null || (row.ownerId != personId && row.claimerId != personId)) return@transaction Resolved.NOT_FOUND
        if (row.ownerId != personId) return@transaction Resolved.FORBIDDEN
        if (row.kind != CodeKind.SPACE_INVITE) return@transaction Resolved.NOT_FOUND
        val claimerId = row.claimerId
        if (accept && row.state == PairingState.ACCEPTED && claimerId != null &&
            row.spaceId?.let { shareSpace(row.ownerId, claimerId, it) } == true
        ) {
            return@transaction Resolved.ALREADY_ACCEPTED
        }
        if (row.state != PairingState.CLAIMED || nowMs > row.expiresAtMs || claimerId == null) return@transaction Resolved.NOT_FOUND
        // A guest is linked only to its room's owner, at join: it never joins a space.
        if (accept && device(claimerId)?.kind == DeviceKind.GUEST) return@transaction Resolved.GUEST
        val space = row.spaceId?.let { space(it) }
        if (space == null || space.adminId != row.ownerId) return@transaction Resolved.NOT_FOUND
        // A vanished person can neither be added nor approve anything.
        if (person(claimerId) == null || person(row.ownerId) == null) return@transaction Resolved.NOT_FOUND
        if (accept) {
            if (spacesOf(claimerId).size >= maxSpaces) return@transaction Resolved.SPACE_LIMIT
            if (members(space.id).size >= maxMembers) return@transaction Resolved.FULL
            addMember(space.id, claimerId, nowMs)
        }
        setPairingState(id, if (accept) PairingState.ACCEPTED else PairingState.REJECTED)
        Resolved.WON
    }

    @Synchronized
    fun createSpace(adminId: String, name: String, nowMs: Long): SpaceRow = transaction {
        val row = SpaceRow(newId(), name, adminId, nowMs)
        conn.prepareStatement("INSERT INTO spaces(id,name,admin_id,created_at) VALUES(?,?,?,?)").use {
            it.setString(1, row.id); it.setString(2, name); it.setString(3, adminId); it.setLong(4, nowMs)
            it.executeUpdate()
        }
        addMember(row.id, adminId, nowMs)
        ensureServerDefaults(row.id, nowMs)
        createChat(row.id, adminId, DEFAULT_CHANNEL, nowMs, ChatKind.OPEN)
        update("UPDATE spaces SET default_channel_done=1 WHERE id=?", row.id)
        createVoiceRoom(row.id, adminId, DEFAULT_VOICE_ROOM, nowMs)
        update("UPDATE spaces SET default_voice_done=1 WHERE id=?", row.id)
        row
    }

    /**
     * Creates `Lounge` in every space that has not had its default voice room yet (spaces from before voice rooms),
     * owned by the space admin, and marks them done so a deleted `Lounge` is never recreated. Returns how many it made.
     */
    @Synchronized
    fun ensureDefaultVoiceRooms(nowMs: Long): Int = transaction {
        val pending = conn.createStatement().use { st ->
            st.executeQuery("SELECT id, admin_id FROM spaces WHERE default_voice_done=0 ORDER BY created_at, id").use { rs ->
                buildList { while (rs.next()) add(rs.getString("id") to rs.getString("admin_id")) }
            }
        }
        var made = 0
        for ((spaceId, adminId) in pending) {
            if (createVoiceRoom(spaceId, adminId, DEFAULT_VOICE_ROOM, nowMs) != null) made++
            update("UPDATE spaces SET default_voice_done=1 WHERE id=?", spaceId)
        }
        made
    }

    // ---- Voice rooms ----

    private fun ResultSet.toVoiceRoom() = VoiceRoomRow(getString("id"), getString("space_id"), getString("name"), getString("creator_id"), getLong("created_at"),
        getString("category_id"), getInt("position"), accessOf(getString("access_json")))

    /**
     * Creates a voice room in [spaceId], last in [categoryId] (default: the space's first category); null unless
     * [creatorId] is a member of that space and the category is the space's.
     */
    @Synchronized
    fun createVoiceRoom(spaceId: String, creatorId: String, name: String, nowMs: Long, categoryId: String? = null): VoiceRoomRow? = transaction {
        if (!isSpaceMember(spaceId, creatorId)) return@transaction null
        val category = categoryId ?: firstCategoryId(spaceId)
        if (category(category)?.spaceId != spaceId) return@transaction null
        val row = VoiceRoomRow(newId(), spaceId, name, creatorId, nowMs, category, nextPosition("voice_rooms", category))
        update("INSERT INTO voice_rooms(id,space_id,name,creator_id,created_at,category_id,position) VALUES(?,?,?,?,?,?,?)",
            row.id, spaceId, name, creatorId, nowMs, category, row.position)
        row
    }

    @Synchronized
    fun voiceRoom(id: String): VoiceRoomRow? =
        conn.prepareStatement("SELECT * FROM voice_rooms WHERE id=?").use {
            it.setString(1, id)
            it.executeQuery().use { rs -> if (rs.next()) rs.toVoiceRoom() else null }
        }

    @Synchronized
    fun voiceRoomsIn(spaceId: String): List<VoiceRoomRow> =
        conn.prepareStatement(
            """SELECT r.* FROM voice_rooms r LEFT JOIN categories c ON c.id=r.category_id WHERE r.space_id=?
               ORDER BY c.position, r.position, r.created_at, r.id"""
        ).use {
            it.setString(1, spaceId)
            it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toVoiceRoom()) } }
        }

    @Synchronized
    fun renameVoiceRoom(id: String, name: String): Boolean = update("UPDATE voice_rooms SET name=? WHERE id=?", name, id) > 0

    @Synchronized
    fun deleteVoiceRoom(id: String): Boolean = transaction {
        update("DELETE FROM space_pins WHERE item_id=?", id)
        update("DELETE FROM voice_rooms WHERE id=?", id) > 0
    }

    // ---- Personal pins ----

    /** The ids person [personId] pinned in [spaceId], in pin order. */
    @Synchronized
    fun pins(spaceId: String, personId: String): List<String> =
        conn.prepareStatement("SELECT item_id FROM space_pins WHERE space_id=? AND person_id=? ORDER BY position").use {
            it.setString(1, spaceId); it.setString(2, personId)
            it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }

    /** Replaces [personId]'s pins in [spaceId] with [ids] (already checked and distinct), in that order. */
    @Synchronized
    fun setPins(spaceId: String, personId: String, ids: List<String>) = transaction {
        update("DELETE FROM space_pins WHERE space_id=? AND person_id=?", spaceId, personId)
        ids.forEachIndexed { i, id ->
            update("INSERT INTO space_pins(space_id,person_id,item_id,position) VALUES(?,?,?,?)", spaceId, personId, id, i)
        }
    }

    /** Takes [ids] out of [personId]'s pins in [spaceId]; true when any was pinned. */
    @Synchronized
    fun unpin(spaceId: String, personId: String, ids: Collection<String>): Boolean = transaction {
        ids.sumOf { update("DELETE FROM space_pins WHERE space_id=? AND person_id=? AND item_id=?", spaceId, personId, it) } > 0
    }

    /** The people who pinned [itemId] (a chat or voice room). */
    @Synchronized
    fun pinHolders(itemId: String): List<String> =
        conn.prepareStatement("SELECT person_id FROM space_pins WHERE item_id=?").use {
            it.setString(1, itemId); it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }

    /**
     * Creates `general` in every space that has not had its default channel yet (spaces from before open channels),
     * owned by the space admin, and marks them done so a deleted `general` is never recreated. Returns how many it made.
     */
    @Synchronized
    fun ensureDefaultChannels(nowMs: Long): Int = transaction {
        val pending = conn.createStatement().use { st ->
            st.executeQuery("SELECT id, admin_id FROM spaces WHERE default_channel_done=0 ORDER BY created_at, id").use { rs ->
                buildList { while (rs.next()) add(rs.getString("id") to rs.getString("admin_id")) }
            }
        }
        var made = 0
        for ((spaceId, adminId) in pending) {
            if (createChat(spaceId, adminId, DEFAULT_CHANNEL, nowMs, ChatKind.OPEN) != null) made++
            update("UPDATE spaces SET default_channel_done=1 WHERE id=?", spaceId)
        }
        made
    }

    @Synchronized
    fun space(id: String): SpaceRow? =
        conn.prepareStatement("SELECT * FROM spaces WHERE id=?").use {
            it.setString(1, id)
            it.executeQuery().use { rs -> if (rs.next()) rs.toSpace() else null }
        }

    /** The spaces person [personId] is a member of, oldest first. */
    @Synchronized
    fun spacesOf(personId: String): List<SpaceRow> =
        conn.prepareStatement(
            """SELECT s.* FROM spaces s JOIN space_members m ON m.space_id=s.id
               WHERE m.device_id=? ORDER BY s.created_at, s.id"""
        ).use {
            it.setString(1, personId)
            it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toSpace()) } }
        }

    /** Members (people) of [spaceId], earliest joiner first. */
    @Synchronized
    fun members(spaceId: String): List<PersonRow> =
        conn.prepareStatement(personQuery("space_members", "m.space_id=?", "m.joined_at, m.device_id")).use {
            it.setString(1, spaceId)
            it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toPerson()) } }
        }

    /**
     * The devices of the people sharing a space with [accountId] (not its own), each once, with the first shared space by
     * name (then by id); in that space order, then member order, then device order.
     */
    @Synchronized
    fun peersOf(accountId: String): List<SharedDevice> {
        val seen = HashSet<String>()
        return spacesOf(accountId).sortedWith(compareBy({ it.name }, { it.id })).flatMap { s ->
            members(s.id).filter { it.id != accountId }.flatMap { p ->
                devicesOf(p.id).filter { it.kind != DeviceKind.GUEST && !it.signedOut && seen.add(it.id) }.map { SharedDevice(it, p.username, s) }
            }
        }
    }

    /** Adds person [personId] to [spaceId] and to its open chats (so every device of theirs sees them); returns the chats joined. */
    @Synchronized
    fun addMember(spaceId: String, personId: String, nowMs: Long): List<String> = transaction {
        val deviceId = personId
        conn.prepareStatement("INSERT OR IGNORE INTO space_members(space_id,device_id,joined_at) VALUES(?,?,?)").use {
            it.setString(1, spaceId); it.setString(2, deviceId); it.setLong(3, nowMs); it.executeUpdate()
        }
        val joined = mutableListOf<String>()
        for (chat in openChatsIn(spaceId)) {
            val added = update(
                "INSERT OR IGNORE INTO chat_members(chat_id,device_id,joined_at) SELECT ?, device_id, joined_at FROM space_members WHERE space_id=? AND device_id=?",
                chat.id, spaceId, deviceId,
            )
            if (added > 0) {
                recordEvent(chat.id, deviceId, ChatEvent.MemberJoined(deviceId), nowMs)
                joined += chat.id
            }
        }
        joined
    }

    enum class Removed { REMOVED, NOT_MEMBER, NOT_ADMIN, ADMIN_MUST_TRANSFER }

    /**
     * Removes person [deviceId] on behalf of person [actingId]: one may remove oneself, the admin may remove others, and so
     * may anyone when [moderated] (the route checked Kick members and the role hierarchy).
     * The admin can never be removed, so a space always keeps an admin who is a member. Checked and written
     * under one lock, so a transfer racing a leave cannot orphan the admin seat.
     */
    @Synchronized
    fun removeMember(spaceId: String, deviceId: String, actingId: String, nowMs: Long, moderated: Boolean = false): SpaceRemoval = transaction {
        val space = space(spaceId) ?: return@transaction SpaceRemoval(Removed.NOT_MEMBER)
        if (deviceId == space.adminId) return@transaction SpaceRemoval(Removed.ADMIN_MUST_TRANSFER)
        if (actingId != deviceId && actingId != space.adminId && !moderated) return@transaction SpaceRemoval(Removed.NOT_ADMIN)
        val removed = conn.prepareStatement("DELETE FROM space_members WHERE space_id=? AND device_id=?").use {
            it.setString(1, spaceId); it.setString(2, deviceId); it.executeUpdate() > 0
        }
        update("DELETE FROM member_roles WHERE space_id=? AND person_id=?", spaceId, deviceId)
        update("DELETE FROM space_pins WHERE space_id=? AND person_id=?", spaceId, deviceId) // a comeback starts unpinned
        // And so do their places on access lists: coming back starts fresh, and the lists name only members (a lock stays
        // locked even when it then names nobody). The routes read the audiences before this.
        if (removed) rewriteAccess(spaceId) { it.copy(personIds = it.personIds - deviceId) }
        // Their invites go with them, and stay gone should they come back.
        if (removed) update("UPDATE space_invites SET revoked=1, ended_at=COALESCE(ended_at, ?) WHERE space_id=? AND created_by=?", nowMs, spaceId, deviceId)
        if (removed) SpaceRemoval(Removed.REMOVED, onLeftSpace(spaceId, deviceId, nowMs, actingId)) else SpaceRemoval(Removed.NOT_MEMBER)
    }

    /** Renames only when [actingId] is the current admin; false otherwise. */
    @Synchronized
    fun renameSpace(id: String, actingId: String, name: String): Boolean =
        conn.prepareStatement("UPDATE spaces SET name=? WHERE id=? AND admin_id=?").use {
            it.setString(1, name); it.setString(2, id); it.setString(3, actingId); it.executeUpdate() > 0
        }

    /** Deletes the space, its memberships, chats and invite codes when [actingId] is the admin; returns who to notify, or null. */
    @Synchronized
    fun deleteSpace(id: String, actingId: String): DeletedSpace? = transaction {
        if (space(id)?.adminId != actingId) return@transaction null
        val ids = members(id).map { it.id }
        val invites = chatsIn(id).flatMap { inviteParties(it.id) }.toSet()
        val chats = chatsIn(id).associate { it.id to deleteChat(it.id) }
        update("DELETE FROM voice_rooms WHERE space_id=?", id)
        conn.prepareStatement("DELETE FROM space_members WHERE space_id=?").use { it.setString(1, id); it.executeUpdate() }
        conn.prepareStatement("DELETE FROM pairings WHERE space_id=?").use { it.setString(1, id); it.executeUpdate() }
        update("DELETE FROM space_invites WHERE space_id=?", id)
        update("DELETE FROM categories WHERE space_id=?", id)
        update("DELETE FROM roles WHERE space_id=?", id)
        update("DELETE FROM member_roles WHERE space_id=?", id)
        update("DELETE FROM space_pins WHERE space_id=?", id)
        conn.prepareStatement("DELETE FROM spaces WHERE id=?").use { it.setString(1, id); it.executeUpdate() }
        DeletedSpace(ids, chats, invites)
    }


    // ---- Invite links ----

    private fun ResultSet.toSpaceInvite() = SpaceInviteRow(
        getString("code"), getString("space_id"), getString("created_by"), getInt("uses"),
        getInt("max_uses").takeIf { !wasNull() }, getLong("expires_at").takeIf { !wasNull() },
        getInt("revoked") != 0, getLong("created_at"), getLong("ended_at").takeIf { !wasNull() },
    )

    private fun inviteRows(where: String, vararg args: Any?): List<SpaceInviteRow> =
        conn.prepareStatement("SELECT * FROM space_invites WHERE $where ORDER BY created_at DESC, code").use { st ->
            args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
            st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toSpaceInvite()) } }
        }

    /** True while [row] lets people in: open, and its inviter still a member of the space. */
    private fun inviteUsable(row: SpaceInviteRow, nowMs: Long): Boolean = row.open(nowMs) && isSpaceMember(row.spaceId, row.createdBy)

    @Synchronized
    fun spaceInvite(code: String): SpaceInviteRow? = inviteRows("code=?", code).firstOrNull()

    /** [code]'s invite while it still lets people in, else null (unknown, revoked, used up, expired, or its inviter left). */
    @Synchronized
    fun usableSpaceInvite(code: String, nowMs: Long): SpaceInviteRow? = spaceInvite(code)?.takeIf { inviteUsable(it, nowMs) }

    /** The invites of [spaceId] that still let people in, newest first. */
    @Synchronized
    fun spaceInvitesIn(spaceId: String, nowMs: Long): List<SpaceInviteRow> = inviteRows("space_id=?", spaceId).filter { inviteUsable(it, nowMs) }

    /** A new invite with a fresh code; no limit applies (see [createSpaceInviteWithin]). */
    @Synchronized
    fun createSpaceInvite(spaceId: String, createdBy: String, nowMs: Long, expiresAtMs: Long?, maxUses: Int?): SpaceInviteRow = transaction {
        val code = generateSequence { InviteCode.generate() }.first { spaceInvite(it) == null }
        update(
            "INSERT INTO space_invites(code,space_id,created_by,uses,max_uses,expires_at,revoked,created_at,ended_at) VALUES(?,?,?,0,?,?,0,?,NULL)",
            code, spaceId, createdBy, maxUses, expiresAtMs, nowMs,
        )
        SpaceInviteRow(code, spaceId, createdBy, 0, maxUses, expiresAtMs, false, nowMs, null)
    }

    /** Like [createSpaceInvite], but null when [spaceId] already has [maxActive] invites that let people in (counted and written under one lock). */
    @Synchronized
    fun createSpaceInviteWithin(spaceId: String, createdBy: String, nowMs: Long, expiresAtMs: Long?, maxUses: Int?, maxActive: Int): SpaceInviteRow? = transaction {
        if (spaceInvitesIn(spaceId, nowMs).size >= maxActive) null
        else createSpaceInvite(spaceId, createdBy, nowMs, expiresAtMs, maxUses)
    }

    /** Revokes [code] (it keeps answering "expired" until purged); false when there is no such invite. Idempotent. */
    @Synchronized
    fun revokeSpaceInvite(code: String, nowMs: Long): Boolean =
        update("UPDATE space_invites SET revoked=1, ended_at=COALESCE(ended_at, ?) WHERE code=?", nowMs, code) > 0

    /** What joining with an invite came to. */
    sealed interface InviteJoin {
        data object NotFound : InviteJoin
        data object Expired : InviteJoin
        data object SpaceLimit : InviteJoin
        data object MemberLimit : InviteJoin
        data class AlreadyMember(val space: SpaceRow) : InviteJoin
        /** [chats] are the open chats the person was added to. */
        data class Joined(val space: SpaceRow, val chats: List<String>) : InviteJoin
    }

    /**
     * Person [personId] joins with invite [code], in one transaction: someone already in the space is told so (no use is
     * taken); otherwise the invite must still let people in and the limits allow it, and one use is taken by a single
     * `UPDATE … WHERE uses < max_uses` before the person is added. Two people on the last use: exactly one gets in.
     */
    @Synchronized
    fun joinSpaceInvite(code: String, personId: String, nowMs: Long, maxMembers: Int, maxSpaces: Int): InviteJoin = transaction {
        val row = spaceInvite(code) ?: return@transaction InviteJoin.NotFound
        val space = space(row.spaceId) ?: return@transaction InviteJoin.NotFound
        if (isSpaceMember(space.id, personId)) return@transaction InviteJoin.AlreadyMember(space)
        if (!inviteUsable(row, nowMs)) return@transaction InviteJoin.Expired
        if (spacesOf(personId).size >= maxSpaces) return@transaction InviteJoin.SpaceLimit
        if (members(space.id).size >= maxMembers) return@transaction InviteJoin.MemberLimit
        val taken = update(
            """UPDATE space_invites SET uses=uses+1,
                   ended_at=CASE WHEN max_uses IS NOT NULL AND uses+1>=max_uses THEN ? ELSE ended_at END
               WHERE code=? AND revoked=0 AND (max_uses IS NULL OR uses<max_uses) AND (expires_at IS NULL OR expires_at>?)""",
            nowMs, code, nowMs,
        )
        if (taken == 0) return@transaction InviteJoin.Expired
        InviteJoin.Joined(space, addMember(space.id, personId, nowMs))
    }

    // ---- Servers: categories, roles, placement and locks ----

    private fun ResultSet.toCategory() = CategoryRow(getString("id"), getString("space_id"), getString("name"), getInt("position"), accessOf(getString("access_json")))

    private fun ResultSet.toRole() = RoleRow(
        getString("id"), getString("space_id"), getString("name"), getString("color"), getInt("position"),
        getInt("show_separately") != 0, permissionsOf(getString("permissions")), getString("built_in"),
    )

    private fun categoryRows(where: String, vararg args: String): List<CategoryRow> =
        conn.prepareStatement("SELECT * FROM categories WHERE $where ORDER BY position, created_at, id").use { st ->
            args.forEachIndexed { i, a -> st.setString(i + 1, a) }
            st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toCategory()) } }
        }

    private fun roleRows(where: String, vararg args: String): List<RoleRow> =
        conn.prepareStatement("SELECT * FROM roles WHERE $where ORDER BY position, created_at, id").use { st ->
            args.forEachIndexed { i, a -> st.setString(i + 1, a) }
            st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toRole()) } }
        }

    /** The next free position at the end of [categoryId] in [table] (`chats` or `voice_rooms`). */
    private fun nextPosition(table: String, categoryId: String): Int =
        conn.prepareStatement("SELECT COALESCE(MAX(position)+1, 0) FROM $table WHERE category_id=?").use {
            it.setString(1, categoryId); it.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
        }

    /** The id of [spaceId]'s first category, made ("General") if it has none. */
    private fun firstCategoryId(spaceId: String): String {
        categoryRows("space_id=?", spaceId).firstOrNull()?.let { return it.id }
        ensureServerDefaults(spaceId, System.currentTimeMillis())
        return categoryRows("space_id=?", spaceId).first().id
    }

    /** Puts [ids] in that order at positions 0.. in [table]. */
    private fun renumber(table: String, ids: List<String>) {
        ids.forEachIndexed { i, id -> update("UPDATE $table SET position=? WHERE id=?", i, id) }
    }

    /** [list] with [id] moved to [index] (clamped). */
    private fun moved(list: List<String>, id: String, index: Int): List<String> {
        val rest = list.filter { it != id }
        return rest.toMutableList().apply { add(index.coerceIn(0, rest.size), id) }
    }

    /** The categories of [spaceId], in order. */
    @Synchronized
    fun categoriesIn(spaceId: String): List<CategoryRow> = categoryRows("space_id=?", spaceId)

    @Synchronized
    fun category(id: String): CategoryRow? = categoryRows("id=?", id).firstOrNull()

    /** Adds a category last in [spaceId]. */
    @Synchronized
    fun createCategory(spaceId: String, name: String, nowMs: Long): CategoryRow = transaction {
        val position = categoryRows("space_id=?", spaceId).size
        val row = CategoryRow(newId(), spaceId, name, position, null)
        update("INSERT INTO categories(id,space_id,name,position,access_json,created_at) VALUES(?,?,?,?,NULL,?)", row.id, spaceId, name, position, nowMs)
        row
    }

    @Synchronized
    fun renameCategory(id: String, name: String): Boolean = update("UPDATE categories SET name=? WHERE id=?", name, id) > 0

    /** Moves category [id] to [position] among its space's categories (clamped), renumbering the rest. */
    @Synchronized
    fun moveCategory(id: String, position: Int) = transaction {
        val row = category(id) ?: return@transaction
        renumber("categories", moved(categoryRows("space_id=?", row.spaceId).map { it.id }, id, position))
    }

    /** Locks category [id] to [access], or unlocks it (null). */
    @Synchronized
    fun setCategoryAccess(id: String, access: Access?): Boolean = update("UPDATE categories SET access_json=? WHERE id=?", accessText(access), id) > 0

    /** Deletes an empty category (no chat or voice room in it); the rest are renumbered. */
    @Synchronized
    fun deleteCategory(id: String): CategoryDelete = transaction {
        val row = category(id) ?: return@transaction CategoryDelete.NOT_FOUND
        val used = listOf("chats", "voice_rooms").any { t ->
            conn.prepareStatement("SELECT 1 FROM $t WHERE category_id=? LIMIT 1").use { it.setString(1, id); it.executeQuery().use { rs -> rs.next() } }
        }
        if (used) return@transaction CategoryDelete.NOT_EMPTY
        update("DELETE FROM categories WHERE id=?", id)
        renumber("categories", categoryRows("space_id=?", row.spaceId).map { it.id })
        CategoryDelete.DELETED
    }

    /**
     * Moves a chat ([table] `chats`) or voice room (`voice_rooms`) [id] to [categoryId] (null: stays) at [position]
     * (null: last when it changes category, else where it is), renumbering both categories. The caller checked that the
     * category is of the same space.
     */
    @Synchronized
    fun place(table: String, id: String, categoryId: String?, position: Int?) = transaction {
        require(table == "chats" || table == "voice_rooms")
        val (from, current) = conn.prepareStatement("SELECT category_id, position FROM $table WHERE id=?").use {
            it.setString(1, id); it.executeQuery().use { rs -> if (rs.next()) rs.getString(1) to rs.getInt(2) else return@transaction }
        }
        val to = categoryId ?: from ?: return@transaction
        fun idsIn(c: String) = conn.prepareStatement("SELECT id FROM $table WHERE category_id=? ORDER BY position, created_at, id").use {
            it.setString(1, c); it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }
        val target = idsIn(to)
        val index = position ?: if (to == from) current else target.size
        update("UPDATE $table SET category_id=? WHERE id=?", to, id)
        renumber(table, moved(target, id, index))
        if (from != null && from != to) renumber(table, idsIn(from))
    }

    /** Locks a chat or voice room ([table] as in [place]) to [access], or makes it follow its category (null). */
    @Synchronized
    fun setItemAccess(table: String, id: String, access: Access?): Boolean {
        require(table == "chats" || table == "voice_rooms")
        return update("UPDATE $table SET access_json=? WHERE id=?", accessText(access), id) > 0
    }

    /** The roles of [spaceId], top first: Admin, the space's own in their order, @everyone. */
    @Synchronized
    fun rolesIn(spaceId: String): List<RoleRow> = roleRows("space_id=?", spaceId)

    @Synchronized
    fun role(id: String): RoleRow? = roleRows("id=?", id).firstOrNull()

    /** Adds a role just above @everyone; null when [spaceId] already has [maxRoles] roles (built-ins included). */
    @Synchronized
    fun createRole(
        spaceId: String, name: String, color: String, permissions: Set<Permission>, showSeparately: Boolean, nowMs: Long,
        maxRoles: Int = Limits.MAX_ROLES_PER_SPACE,
    ): RoleRow? = transaction {
        val roles = roleRows("space_id=?", spaceId)
        if (roles.size >= maxRoles) return@transaction null
        val everyone = roles.firstOrNull { it.builtIn == ROLE_EVERYONE }
        val position = everyone?.position ?: (roles.maxOfOrNull { it.position + 1 } ?: 1)
        if (everyone != null) update("UPDATE roles SET position=? WHERE id=?", everyone.position + 1, everyone.id)
        val row = RoleRow(newId(), spaceId, name, color, position, showSeparately, permissions, null)
        update(
            "INSERT INTO roles(id,space_id,name,color,position,show_separately,permissions,built_in,created_at) VALUES(?,?,?,?,?,?,?,NULL,?)",
            row.id, spaceId, name, color, position, if (showSeparately) 1 else 0, permissionsText(permissions), nowMs,
        )
        row
    }

    /** Changes the given fields of role [id]; returns the role as it now is. */
    @Synchronized
    fun updateRole(id: String, name: String?, color: String?, permissions: Set<Permission>?, showSeparately: Boolean?): RoleRow? = transaction {
        name?.let { update("UPDATE roles SET name=? WHERE id=?", it, id) }
        color?.let { update("UPDATE roles SET color=? WHERE id=?", it, id) }
        permissions?.let { update("UPDATE roles SET permissions=? WHERE id=?", permissionsText(it), id) }
        showSeparately?.let { update("UPDATE roles SET show_separately=? WHERE id=?", if (it) 1 else 0, id) }
        role(id)
    }

    /** Deletes role [id]: nobody holds it any more and it leaves every access list of its space; the rest are renumbered. */
    @Synchronized
    fun deleteRole(id: String): Boolean = transaction {
        val row = role(id) ?: return@transaction false
        update("DELETE FROM roles WHERE id=?", id)
        update("DELETE FROM member_roles WHERE role_id=?", id)
        rewriteAccess(row.spaceId) { a -> a.copy(roleIds = a.roleIds - id) }
        renumber("roles", roleRows("space_id=?", row.spaceId).map { it.id })
        true
    }

    /** Puts the space's own roles in the order of [ids] (exactly those roles), between Admin and @everyone. */
    @Synchronized
    fun orderRoles(spaceId: String, ids: List<String>) = transaction {
        val roles = roleRows("space_id=?", spaceId)
        val admin = roles.filter { it.builtIn == ROLE_ADMIN }.map { it.id }
        val everyone = roles.filter { it.builtIn == ROLE_EVERYONE }.map { it.id }
        renumber("roles", admin + ids + everyone)
    }

    /** Person id -> the ids of the space's own roles they hold, top first (built-ins are never stored). */
    @Synchronized
    fun memberRoles(spaceId: String): Map<String, List<String>> =
        conn.prepareStatement(
            """SELECT m.person_id, m.role_id FROM member_roles m JOIN roles r ON r.id=m.role_id
               WHERE m.space_id=? ORDER BY r.position, r.id"""
        ).use {
            it.setString(1, spaceId)
            it.executeQuery().use { rs ->
                val out = LinkedHashMap<String, MutableList<String>>()
                while (rs.next()) out.getOrPut(rs.getString(1)) { mutableListOf() } += rs.getString(2)
                out
            }
        }

    /** The ids of the space's own roles [personId] holds, top first. */
    @Synchronized
    fun roleIdsOf(spaceId: String, personId: String): List<String> = memberRoles(spaceId)[personId].orEmpty()

    /** Replaces the roles [personId] holds in [spaceId] with [roleIds] (the space's own roles; the caller checked them). */
    @Synchronized
    fun setMemberRoles(spaceId: String, personId: String, roleIds: Collection<String>) = transaction {
        update("DELETE FROM member_roles WHERE space_id=? AND person_id=?", spaceId, personId)
        roleIds.toSet().forEach { update("INSERT INTO member_roles(space_id,person_id,role_id) VALUES(?,?,?)", spaceId, personId, it) }
    }

    /** Rewrites every lock in [spaceId] (categories, chats, voice rooms) through [change]. */
    private fun rewriteAccess(spaceId: String, change: (Access) -> Access) {
        for (t in listOf("categories", "chats", "voice_rooms")) {
            val rows = conn.prepareStatement("SELECT id, access_json FROM $t WHERE space_id=? AND access_json IS NOT NULL").use {
                it.setString(1, spaceId)
                it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1) to rs.getString(2)) } }
            }
            for ((id, json) in rows) {
                val before = accessOf(json) ?: continue
                val after = change(before)
                if (after != before) update("UPDATE $t SET access_json=? WHERE id=?", accessText(after), id)
            }
        }
    }

    /** The chat of the message that file [fileId] is attached to, if it is a chat attachment. */
    @Synchronized
    fun chatOfFile(fileId: String): String? =
        conn.prepareStatement("SELECT m.chat_id FROM files f JOIN chat_messages m ON m.id=f.chat_message_id WHERE f.id=?").use {
            it.setString(1, fileId); it.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }

    /** True when person [personId] is a member of [spaceId]. */
    @Synchronized
    fun isMember(spaceId: String, personId: String): Boolean = isSpaceMember(spaceId, personId)

    // ---- Chats ----

    private fun ResultSet.toChat() = ChatRow(getString("id"), getString("space_id"), getString("name"), getString("owner_id"), getLong("created_at"), getLong("rev"),
        getString("kind").let { v -> ChatKind.entries.firstOrNull { it.name == v } ?: ChatKind.PRIVATE },
        getString("category_id"), getInt("position"), accessOf(getString("access_json")))

    private fun ResultSet.toInvite() = ChatInviteRow(
        getString("id"), getString("chat_id"), getString("invitee_id"), getString("inviter_id"),
        InviteState.valueOf(getString("state")), getLong("created_at"),
    )

    private fun ResultSet.toChatMessage(): ChatMessageRow {
        val deleted = getInt("deleted") != 0
        val body = if (deleted) StoredChatBody() else MjolnirJson.decodeFromString<StoredChatBody>(getString("body_json"))
        val edited = getLong("edited_at").takeIf { !wasNull() }
        return ChatMessageRow(
            getString("id"), getString("chat_id"), getString("author_id"), getLong("rev"), getLong("sent_at"),
            edited, deleted, getInt("deleted_by_admin") == 1, body.text,
            getString("event_json")?.let { MjolnirJson.decodeFromString(ChatEvent.serializer(), it) },
            body.mentions,
            getLong("created_rev").takeIf { !wasNull() } ?: getLong("rev"),
            body.attachments,
            deletedByModerator = getInt("deleted_by_admin") == 2,
        )
    }

    private fun isSpaceMember(spaceId: String, deviceId: String): Boolean =
        conn.prepareStatement("SELECT 1 FROM space_members WHERE space_id=? AND device_id=?").use {
            it.setString(1, spaceId); it.setString(2, deviceId); it.executeQuery().use { rs -> rs.next() }
        }

    private fun chatsIn(spaceId: String): List<ChatRow> =
        conn.prepareStatement(
            """SELECT ch.* FROM chats ch LEFT JOIN categories c ON c.id=ch.category_id WHERE ch.space_id=?
               ORDER BY c.position, ch.position, ch.created_at, ch.id"""
        ).use {
            it.setString(1, spaceId); it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toChat()) } }
        }

    private fun update(sql: String, vararg args: Any?): Int = conn.prepareStatement(sql).use { st ->
        args.forEachIndexed { i, a -> when (a) { is String -> st.setString(i + 1, a); is Long -> st.setLong(i + 1, a); is Int -> st.setInt(i + 1, a); null -> st.setNull(i + 1, java.sql.Types.NULL); else -> error("arg") } }
        st.executeUpdate()
    }

    /**
     * Creates a chat in [spaceId] with [ownerId] as its first member, last in [categoryId] (default: the space's first
     * category); null unless [ownerId] is in that space and the category is the space's.
     */
    @Synchronized
    fun createChat(spaceId: String, ownerId: String, name: String, nowMs: Long, kind: ChatKind = ChatKind.PRIVATE, categoryId: String? = null): ChatRow? = transaction {
        if (!isSpaceMember(spaceId, ownerId)) return@transaction null
        val category = categoryId ?: firstCategoryId(spaceId)
        if (category(category)?.spaceId != spaceId) return@transaction null
        val row = ChatRow(newId(), spaceId, name, ownerId, nowMs, 0, kind, category, nextPosition("chats", category))
        update("INSERT INTO chats(id,space_id,name,owner_id,created_at,rev,kind,category_id,position) VALUES(?,?,?,?,?,0,?,?,?)",
            row.id, spaceId, name, ownerId, nowMs, kind.name, category, row.position)
        if (kind == ChatKind.OPEN) {
            // An open chat holds the whole space, silently: nobody "joined" it, it was there when they looked. Each member's
            // tenure is its time in the space (the creator's too), so owner hand-off follows who has been there longest.
            update(
                "INSERT OR IGNORE INTO chat_members(chat_id,device_id,joined_at) SELECT ?, device_id, joined_at FROM space_members WHERE space_id=?",
                row.id, spaceId,
            )
        } else {
            update("INSERT INTO chat_members(chat_id,device_id,joined_at) VALUES(?,?,?)", row.id, ownerId, nowMs)
        }
        row
    }

    /** The open chats of [spaceId], oldest first. */
    @Synchronized
    fun openChatsIn(spaceId: String): List<ChatRow> =
        conn.prepareStatement("SELECT * FROM chats WHERE space_id=? AND kind='OPEN' ORDER BY created_at, id").use {
            it.setString(1, spaceId); it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toChat()) } }
        }

    /** Sets [deviceId]'s mute flag on [chatId]; false when it is not a member. */
    @Synchronized
    fun setMuted(chatId: String, deviceId: String, muted: Boolean): Boolean =
        update("UPDATE chat_members SET muted=? WHERE chat_id=? AND device_id=?", if (muted) 1 else 0, chatId, deviceId) > 0

    @Synchronized
    fun isMuted(chatId: String, deviceId: String): Boolean =
        conn.prepareStatement("SELECT muted FROM chat_members WHERE chat_id=? AND device_id=?").use {
            it.setString(1, chatId); it.setString(2, deviceId)
            it.executeQuery().use { rs -> rs.next() && rs.getInt(1) != 0 }
        }

    @Synchronized
    fun chat(id: String): ChatRow? =
        conn.prepareStatement("SELECT * FROM chats WHERE id=?").use {
            it.setString(1, id); it.executeQuery().use { rs -> if (rs.next()) rs.toChat() else null }
        }

    /** Chats of [spaceId] that [deviceId] may see: its own, or every one when [isAdmin]. */
    @Synchronized
    fun chatsOf(spaceId: String, deviceId: String, isAdmin: Boolean): List<ChatRow> =
        if (isAdmin) chatsIn(spaceId)
        else conn.prepareStatement(
            """SELECT c.* FROM chats c JOIN chat_members m ON m.chat_id=c.id LEFT JOIN categories k ON k.id=c.category_id
               WHERE c.space_id=? AND m.device_id=? ORDER BY k.position, c.position, c.created_at, c.id"""
        ).use {
            it.setString(1, spaceId); it.setString(2, deviceId)
            it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toChat()) } }
        }

    @Synchronized
    fun isChatMember(chatId: String, deviceId: String): Boolean =
        conn.prepareStatement("SELECT 1 FROM chat_members WHERE chat_id=? AND device_id=?").use {
            it.setString(1, chatId); it.setString(2, deviceId); it.executeQuery().use { rs -> rs.next() }
        }

    /** Members (people) of [chatId], earliest joiner first. */
    @Synchronized
    fun chatMembers(chatId: String): List<PersonRow> =
        conn.prepareStatement(personQuery("chat_members", "m.chat_id=?", "m.joined_at, m.device_id")).use {
            it.setString(1, chatId)
            it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toPerson()) } }
        }

    @Synchronized
    fun renameChat(id: String, name: String, actorId: String, nowMs: Long): Boolean = transaction {
        if (update("UPDATE chats SET name=? WHERE id=?", name, id) == 0) return@transaction false
        recordEvent(id, actorId, ChatEvent.Renamed(name), nowMs)
        true
    }

    /** Deletes the chat with its messages, members and invites; returns the member ids that were in it (to notify). */
    @Synchronized
    fun deleteChat(id: String): List<String> = transaction {
        val ids = chatMembers(id).map { it.id }
        freeFiles("chat_message_id IN (SELECT id FROM chat_messages WHERE chat_id=?)", id)
        update("DELETE FROM chat_messages WHERE chat_id=?", id)
        update("DELETE FROM chat_receipt_marks WHERE chat_id=?", id)
        update("DELETE FROM chat_members WHERE chat_id=?", id)
        update("DELETE FROM chat_invites WHERE chat_id=?", id)
        update("DELETE FROM space_pins WHERE item_id=?", id)
        update("DELETE FROM chats WHERE id=?", id)
        ids
    }

    /** Adds [deviceId] to [chatId] when it is a member of the chat's space (so never a guest); false otherwise or if already in. */
    @Synchronized
    fun addChatMember(chatId: String, deviceId: String, nowMs: Long): Boolean = transaction {
        val chat = chat(chatId) ?: return@transaction false
        if (chat.spaceId == null || !isSpaceMember(chat.spaceId, deviceId)) return@transaction false
        if (update("INSERT OR IGNORE INTO chat_members(chat_id,device_id,joined_at) VALUES(?,?,?)", chatId, deviceId, nowMs) == 0) return@transaction false
        recordEvent(chatId, deviceId, ChatEvent.MemberJoined(deviceId), nowMs)
        true
    }

    enum class RemoveResult { REMOVED, NOT_MEMBER, OWNER_MUST_TRANSFER, LAST_MEMBER_DELETED }

    /**
     * Removes [deviceId] from the chat: a leave, or by [actorId] when [byAdmin]. An owner can't leave until ownership is
     * handed over, but the admin may remove the owner, which passes ownership to the longest-standing remaining member.
     * The last member going deletes the chat. The change is recorded as a chat event authored by [actorId].
     */
    @Synchronized
    fun removeChatMember(chatId: String, deviceId: String, byAdmin: Boolean, nowMs: Long, actorId: String = deviceId): RemoveResult = transaction {
        val chat = chat(chatId) ?: return@transaction RemoveResult.NOT_MEMBER
        if (!isChatMember(chatId, deviceId)) return@transaction RemoveResult.NOT_MEMBER
        if (chat.ownerId == deviceId && !byAdmin) return@transaction RemoveResult.OWNER_MUST_TRANSFER
        update("DELETE FROM chat_members WHERE chat_id=? AND device_id=?", chatId, deviceId)
        update("DELETE FROM chat_receipt_marks WHERE chat_id=? AND device_id=?", chatId, deviceId)
        update("DELETE FROM chat_invites WHERE chat_id=? AND invitee_id=?", chatId, deviceId)
        if (byAdmin) update("DELETE FROM chat_invites WHERE chat_id=? AND inviter_id=?", chatId, deviceId)
        if (afterMemberGone(chat, deviceId, byAdmin, actorId, nowMs)) RemoveResult.REMOVED else RemoveResult.LAST_MEMBER_DELETED
    }

    /** Record that [deviceId] is no longer in [chat] and hand over ownership if needed; deletes the chat and returns false if nobody is left. */
    private fun afterMemberGone(chat: ChatRow, deviceId: String, removed: Boolean, actorId: String, nowMs: Long): Boolean {
        val remaining = chatMembers(chat.id)
        if (remaining.isEmpty()) { deleteChat(chat.id); return false }
        recordEvent(chat.id, actorId, if (removed) ChatEvent.MemberRemoved(deviceId, byAdmin = true) else ChatEvent.MemberLeft(deviceId), nowMs)
        if (chat.ownerId == deviceId) {
            val next = remaining.first().id
            update("UPDATE chats SET owner_id=? WHERE id=?", next, chat.id)
            recordEvent(chat.id, actorId, ChatEvent.OwnerChanged(next), nowMs)
        }
        return true
    }

    /** One UPDATE guarded by the current owner and the target's membership; records the change. */
    @Synchronized
    fun transferChatOwner(chatId: String, from: String, to: String, nowMs: Long): Boolean = transaction {
        val changed = update(
            """UPDATE chats SET owner_id=? WHERE id=? AND owner_id=?
               AND EXISTS(SELECT 1 FROM chat_members WHERE chat_id=? AND device_id=?)""",
            to, chatId, from, chatId, to,
        ) > 0
        if (changed) recordEvent(chatId, from, ChatEvent.OwnerChanged(to), nowMs)
        changed
    }

    /**
     * Who should hear that invites of [chatId] changed: its owner plus the inviter and invitee of every invite, limited to
     * invites involving [involving] (as invitee, or also as inviter when [asInviter]) when given. Empty when none match.
     */
    @Synchronized
    fun inviteParties(chatId: String, involving: String? = null, asInviter: Boolean = true): Set<String> {
        val chat = chat(chatId) ?: return emptySet()
        val rows = conn.prepareStatement("SELECT * FROM chat_invites WHERE chat_id=?").use {
            it.setString(1, chatId); it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toInvite()) } }
        }.filter { involving == null || it.inviteeId == involving || (asInviter && it.inviterId == involving) }
        return if (rows.isEmpty()) emptySet() else rows.flatMapTo(linkedSetOf(chat.ownerId)) { listOf(it.inviterId, it.inviteeId) }
    }

    private fun inviteExpired(inv: ChatInviteRow, chat: ChatRow, nowMs: Long): Boolean =
        nowMs >= inv.createdAtMs + Limits.CHAT_INVITE_TTL_MS || chat.spaceId == null ||
            !isSpaceMember(chat.spaceId, inv.inviteeId) || !isSpaceMember(chat.spaceId, inv.inviterId)

    private fun invite(id: String): ChatInviteRow? =
        conn.prepareStatement("SELECT * FROM chat_invites WHERE id=?").use {
            it.setString(1, id); it.executeQuery().use { rs -> if (rs.next()) rs.toInvite() else null }
        }

    /**
     * An invite by chat member [inviterId] of space member [inviteeId]; APPROVED at once when the owner invites,
     * else PENDING_APPROVAL. Null when the chat is gone, the inviter is not in the chat, the invitee is not in the
     * space or is already in the chat or already has a live invite. Finished (denied, declined, expired) invites are replaced.
     */
    @Synchronized
    fun createInvite(chatId: String, inviteeId: String, inviterId: String, nowMs: Long): ChatInviteRow? = transaction {
        val chat = chat(chatId) ?: return@transaction null
        if (chat.spaceId == null || !isChatMember(chatId, inviterId) || !isSpaceMember(chat.spaceId, inviterId)) return@transaction null
        if (!isSpaceMember(chat.spaceId, inviteeId) || isChatMember(chatId, inviteeId)) return@transaction null
        val existing = conn.prepareStatement("SELECT * FROM chat_invites WHERE chat_id=? AND invitee_id=?").use {
            it.setString(1, chatId); it.setString(2, inviteeId)
            it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toInvite()) } }
        }
        val live = existing.any { (it.state == InviteState.PENDING_APPROVAL || it.state == InviteState.APPROVED) && !inviteExpired(it, chat, nowMs) }
        if (live) return@transaction null
        existing.forEach { update("DELETE FROM chat_invites WHERE id=?", it.id) }
        val state = if (chat.ownerId == inviterId) InviteState.APPROVED else InviteState.PENDING_APPROVAL
        val row = ChatInviteRow(newId(), chatId, inviteeId, inviterId, state, nowMs)
        update("INSERT INTO chat_invites(id,chat_id,invitee_id,inviter_id,state,created_at) VALUES(?,?,?,?,?,?)", row.id, chatId, inviteeId, inviterId, state.name, nowMs)
        row
    }

    @Synchronized
    fun chatInvite(id: String): ChatInviteRow? = invite(id)

    /** Invites [deviceId] can act on: approvals it owes as chat owner, and its own APPROVED invitations; never expired or stale ones. */
    @Synchronized
    fun invitesFor(deviceId: String, nowMs: Long): List<ChatInviteRow> =
        conn.prepareStatement(
            """SELECT i.* FROM chat_invites i JOIN chats c ON c.id=i.chat_id
               WHERE (i.state='PENDING_APPROVAL' AND c.owner_id=?) OR (i.state='APPROVED' AND i.invitee_id=?)
               ORDER BY i.created_at, i.id"""
        ).use {
            it.setString(1, deviceId); it.setString(2, deviceId)
            it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toInvite()) } }
        }.filter { inv ->
            val chat = chat(inv.chatId)
            chat != null && !inviteExpired(inv, chat, nowMs) && !isChatMember(inv.chatId, inv.inviteeId)
        }

    /**
     * Moves the invite from [from] to [to] only if it is still in [from], the move is allowed (PENDING_APPROVAL to
     * APPROVED or DENIED, APPROVED to DECLINED) and the invite has not expired.
     */
    @Synchronized
    fun setInviteState(id: String, from: InviteState, to: InviteState, nowMs: Long): Boolean = transaction {
        val allowed = (from == InviteState.PENDING_APPROVAL && (to == InviteState.APPROVED || to == InviteState.DENIED)) ||
            (from == InviteState.APPROVED && to == InviteState.DECLINED)
        if (!allowed) return@transaction false
        val inv = invite(id) ?: return@transaction false
        val chat = chat(inv.chatId) ?: return@transaction false
        if (inv.state != from || inviteExpired(inv, chat, nowMs)) return@transaction false
        update("UPDATE chat_invites SET state=? WHERE id=? AND state=?", to.name, id, from.name) > 0
    }

    /** Turns [deviceId]'s unexpired APPROVED invite into membership (and consumes it). */
    @Synchronized
    fun joinViaInvite(id: String, deviceId: String, nowMs: Long): Boolean = transaction {
        val inv = invite(id) ?: return@transaction false
        if (inv.inviteeId != deviceId || inv.state != InviteState.APPROVED) return@transaction false
        val chat = chat(inv.chatId) ?: return@transaction false
        if (inviteExpired(inv, chat, nowMs)) return@transaction false
        if (!addChatMember(chat.id, deviceId, nowMs)) return@transaction false
        update("DELETE FROM chat_invites WHERE id=?", id)
        true
    }

    /** Bumps and returns the chat's revision; call inside a transaction. */
    private fun nextRev(chatId: String): Long {
        update("UPDATE chats SET rev=rev+1 WHERE id=?", chatId)
        return conn.prepareStatement("SELECT rev FROM chats WHERE id=?").use {
            it.setString(1, chatId); it.executeQuery().use { rs -> check(rs.next()) { "no such chat" }; rs.getLong(1) }
        }
    }

    private fun bodyJson(text: String?, mentions: List<String> = emptyList(), attachments: List<Attachment> = emptyList()) =
        MjolnirJson.encodeToString(StoredChatBody.serializer(), StoredChatBody(text, mentions, attachments))

    /** Deletes the file rows matching [where] and stages their blob ids for [takeFreedBlobs] (released on commit). */
    private fun freeFiles(where: String, vararg args: String) {
        conn.prepareStatement("SELECT id FROM files WHERE $where").use { st ->
            args.forEachIndexed { i, a -> st.setString(i + 1, a) }
            st.executeQuery().use { rs -> while (rs.next()) stagedBlobs += rs.getString(1) }
        }
        conn.prepareStatement("DELETE FROM files WHERE $where").use { st ->
            args.forEachIndexed { i, a -> st.setString(i + 1, a) }
            st.executeUpdate()
        }
    }

    /**
     * Stamps the files of [attachments] (and their thumbnails and poster frames) onto message [messageId] and returns the attachments as
     * stored: name length, size and mime come from the file rows, not the client. Every file must be a complete, unsent
     * upload of [ownerId] not yet attached anywhere, used once; throws [AttachmentsRejected] otherwise (or when one is
     * larger than [maxFileBytes]). Call inside a transaction.
     */
    private fun attachToMessage(messageId: String, ownerId: String, attachments: List<Attachment>, maxFileBytes: Long): List<Attachment> {
        val used = HashSet<String>()
        fun claim(id: String): FileRef {
            if (!used.add(id)) throw AttachmentsRejected(false)
            val free = conn.prepareStatement(
                "SELECT * FROM files WHERE id=? AND owner_id=? AND delivery_id IS NULL AND acked_at IS NULL AND chat_message_id IS NULL",
            ).use {
                it.setString(1, id); it.setString(2, ownerId)
                it.executeQuery().use { rs -> if (rs.next()) rs.toFileRef() else null }
            } ?: throw AttachmentsRejected(false)
            if (free.sizeBytes > maxFileBytes) throw AttachmentsRejected(true)
            return free
        }
        val stored = attachments.map { a ->
            val file = claim(a.fileId)
            a.thumbFileId?.let { claim(it) }
            a.posterFileId?.let { claim(it) } // stamped like the thumbnail: seen with the clip, freed with it
            // A media's shape and length come from the sender: out-of-range values are dropped, never the message (ruling CV-R1).
            val sized = a.width in 1..Limits.MAX_MEDIA_SIDE_PX && a.height in 1..Limits.MAX_MEDIA_SIDE_PX
            a.copy(
                name = safeFileName(a.name), sizeBytes = file.sizeBytes, mime = file.mimeType,
                relativePath = a.relativePath?.let(::safeRelativePath),
                width = if (sized) a.width else null, height = if (sized) a.height else null,
                durationMs = a.durationMs?.takeIf { it in 1..Limits.MAX_MEDIA_DURATION_MS },
            )
        }
        for (id in used) update("UPDATE files SET chat_message_id=? WHERE id=?", messageId, id)
        return stored
    }

    /** Blob ids freed by committed transactions (deleted messages, chats and spaces) since the last call: delete them from storage. */
    @Synchronized
    fun takeFreedBlobs(): List<String> = freedBlobs.toList().also { freedBlobs.clear() }

    /** A real message (not a system entry) of [chatId]. */
    private fun chatMessage(chatId: String, id: String): ChatMessageRow? =
        conn.prepareStatement("SELECT * FROM chat_messages WHERE id=? AND chat_id=? AND event_json IS NULL").use {
            it.setString(1, id); it.setString(2, chatId); it.executeQuery().use { rs -> if (rs.next()) rs.toChatMessage() else null }
        }

    /** A real message (not a system entry) of [chatId], deleted or not. */
    @Synchronized
    fun message(chatId: String, id: String): ChatMessageRow? = chatMessage(chatId, id)

    /** The newest entry of [chatId] that is not deleted (a message or a system entry), for the chat list preview. */
    @Synchronized
    fun lastChatMessage(chatId: String): ChatMessageRow? =
        conn.prepareStatement("SELECT * FROM chat_messages WHERE chat_id=? AND deleted=0 ORDER BY created_rev DESC LIMIT 1").use {
            it.setString(1, chatId); it.executeQuery().use { rs -> if (rs.next()) rs.toChatMessage() else null }
        }

    /**
     * Appends a message at a new chat revision; null when the chat is gone or [authorId] (a person) is not a member. The
     * attachments must be uploads of device [uploaderId] (files stay per device).
     */
    @Synchronized
    fun postMessage(
        chatId: String, authorId: String, text: String?, nowMs: Long, mentions: List<String> = emptyList(),
        attachments: List<Attachment> = emptyList(), maxFileBytes: Long = Long.MAX_VALUE, uploaderId: String = authorId,
    ): ChatMessageRow? = transaction {
        if (!isChatMember(chatId, authorId)) return@transaction null
        val rev = nextRev(chatId)
        val id = newId()
        val stored = attachToMessage(id, uploaderId, attachments, maxFileBytes)
        update("INSERT INTO chat_messages(id,chat_id,author_id,rev,created_rev,sent_at,body_json) VALUES(?,?,?,?,?,?,?)", id, chatId, authorId, rev, rev, nowMs, bodyJson(text, mentions, stored))
        ChatMessageRow(id, chatId, authorId, rev, nowMs, null, false, false, text, mentions = mentions, attachments = stored)
    }

    /** Appends a system entry at a new revision, authored by [actorId]. */
    private fun recordEvent(chatId: String, actorId: String, event: ChatEvent, nowMs: Long) {
        val rev = nextRev(chatId)
        update(
            "INSERT INTO chat_messages(id,chat_id,author_id,rev,created_rev,sent_at,body_json,event_json) VALUES(?,?,?,?,?,?,?,?)",
            newId(), chatId, actorId, rev, rev, nowMs, bodyJson(null), MjolnirJson.encodeToString(ChatEvent.serializer(), event),
        )
    }

    /** Records a call line in [chatId], authored by [callerId] (who started the call); false when the chat is gone. */
    @Synchronized
    fun recordCall(chatId: String, callerId: String, event: ChatEvent.Call, nowMs: Long): Boolean = transaction {
        if (chat(chatId) == null) return@transaction false
        recordEvent(chatId, callerId, event, nowMs)
        true
    }

    /** Replaces the text of [authorId]'s own undeleted message in [chatId]; false when it is not theirs, deleted or missing. */
    @Synchronized
    fun editMessage(chatId: String, id: String, authorId: String, text: String, nowMs: Long, mentions: List<String> = emptyList()): Boolean = transaction {
        val m = chatMessage(chatId, id) ?: return@transaction false
        if (m.authorId != authorId || m.deleted) return@transaction false
        val rev = nextRev(m.chatId)
        update("UPDATE chat_messages SET rev=?, edited_at=?, body_json=? WHERE id=?", rev, nowMs, bodyJson(text, mentions, m.attachments), id)
        true
    }

    /**
     * Tombstones the message (row kept, body dropped) when [byDeviceId] wrote it, or [byAdmin] (the admin, or with
     * [asModerator] someone with Delete messages); false if missing or already deleted.
     */
    @Synchronized
    fun deleteMessage(chatId: String, id: String, byDeviceId: String, byAdmin: Boolean, asModerator: Boolean = false): Boolean = transaction {
        val m = chatMessage(chatId, id) ?: return@transaction false
        if (m.deleted || (m.authorId != byDeviceId && !byAdmin)) return@transaction false
        val rev = nextRev(m.chatId)
        update(
            "UPDATE chat_messages SET rev=?, deleted=1, deleted_by_admin=?, body_json=? WHERE id=?",
            rev, if (byAdmin && m.authorId != byDeviceId) (if (asModerator) 2 else 1) else 0, bodyJson(null), id,
        )
        freeFiles("chat_message_id=?", id)
        true
    }

    /** One page of [syncPage]: the rows, whether more remain, and the chat's rev as of the same moment as the rows. */
    class SyncPage(val rows: List<ChatMessageRow>, val hasMore: Boolean, val chatRev: Long)

    /**
     * Messages with rev above [sinceRev] (edits and deletes included), oldest rev first, at most [limit], with the chat's
     * rev read in the same synchronized call: a message posted in between can never be claimed by a rev it is not in.
     */
    @Synchronized
    fun syncPage(chatId: String, sinceRev: Long, limit: Int = 200): SyncPage {
        val rows = conn.prepareStatement("SELECT * FROM chat_messages WHERE chat_id=? AND rev>? ORDER BY rev LIMIT ?").use {
            it.setString(1, chatId); it.setLong(2, sinceRev); it.setInt(3, limit + 1)
            it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toChatMessage()) } }
        }
        return SyncPage(rows.take(limit), rows.size > limit, chat(chatId)?.rev ?: 0L)
    }

    /** Like [syncPage] without the rev. */
    fun sync(chatId: String, sinceRev: Long, limit: Int = 200): Pair<List<ChatMessageRow>, Boolean> =
        syncPage(chatId, sinceRev, limit).let { it.rows to it.hasMore }

    /**
     * Raises [deviceId]'s read marker in [chatId] to [rev] (never lowers it, never above the chat's rev); reading counts as
     * having seen. True when the marker moved.
     */
    @Synchronized
    fun markRead(chatId: String, deviceId: String, rev: Long, nowMs: Long): Boolean = transaction {
        val to = minOf(rev, chat(chatId)?.rev ?: return@transaction false)
        val seenBefore = receipts(chatId).firstOrNull { it.deviceId == deviceId }?.seenRev ?: 0L
        val moved = update(
            """UPDATE chat_members SET read_rev=?, read_at=?, seen_at=CASE WHEN ?>seen_rev THEN ? ELSE seen_at END,
               seen_rev=MAX(seen_rev, ?) WHERE chat_id=? AND device_id=? AND ?>read_rev""",
            to, nowMs, to, nowMs, to, chatId, deviceId, to,
        ) > 0
        if (moved) {
            mark(chatId, deviceId, "read", to, nowMs)
            if (to > seenBefore) mark(chatId, deviceId, "seen", to, nowMs)
        }
        moved
    }

    /** One more step of a member's marker: what lets a message tell when each member first saw or read it. */
    private fun mark(chatId: String, deviceId: String, kind: String, rev: Long, nowMs: Long) {
        update("INSERT INTO chat_receipt_marks(chat_id,device_id,kind,rev,at) VALUES(?,?,?,?,?)", chatId, deviceId, kind, rev, nowMs)
    }

    /** Raises [deviceId]'s seen marker in [chatId] to [rev] (never lowers it, never above the chat's rev). True when it moved. */
    @Synchronized
    fun markSeen(chatId: String, deviceId: String, rev: Long, nowMs: Long): Boolean = transaction {
        val to = minOf(rev, chat(chatId)?.rev ?: return@transaction false)
        val moved = update("UPDATE chat_members SET seen_rev=?, seen_at=? WHERE chat_id=? AND device_id=? AND ?>seen_rev", to, nowMs, chatId, deviceId, to) > 0
        if (moved) mark(chatId, deviceId, "seen", to, nowMs)
        moved
    }

    /** For each current member of [chatId], when it first saw and first read a message of revision [msgRev]: the first mark at or above it. */
    @Synchronized
    fun messageReceipts(chatId: String, msgRev: Long): List<MessageReceipt> = receipts(chatId).map { r ->
        fun first(kind: String): Long? = conn.prepareStatement("SELECT MIN(at) FROM chat_receipt_marks WHERE chat_id=? AND device_id=? AND kind=? AND rev>=?").use {
            it.setString(1, chatId); it.setString(2, r.deviceId); it.setString(3, kind); it.setLong(4, msgRev)
            it.executeQuery().use { rs -> rs.next(); rs.getLong(1).takeIf { _ -> !rs.wasNull() } }
        }
        MessageReceipt(r.deviceId, first("seen"), first("read"))
    }

    /** One receipt per current member of [chatId], earliest joiner first. */
    @Synchronized
    fun receipts(chatId: String): List<Receipt> =
        conn.prepareStatement("SELECT * FROM chat_members WHERE chat_id=? ORDER BY joined_at, device_id").use {
            it.setString(1, chatId)
            it.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        val seenAt = rs.getLong("seen_at").takeIf { !rs.wasNull() }
                        val readAt = rs.getLong("read_at").takeIf { !rs.wasNull() }
                        add(Receipt(rs.getString("device_id"), rs.getLong("seen_rev"), rs.getLong("read_rev"), seenAt, readAt))
                    }
                }
            }
        }

    @Synchronized
    fun readRev(chatId: String, deviceId: String): Long =
        conn.prepareStatement("SELECT read_rev FROM chat_members WHERE chat_id=? AND device_id=?").use {
            it.setString(1, chatId); it.setString(2, deviceId); it.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }

    /**
     * Cleans up after person [deviceId] stopped being a member of [spaceId] (by [actingId]: itself, or the admin): it leaves the
     * space's chats (ownership goes to the longest-standing remaining member, a chat left empty is deleted) and its invites
     * in them, as invitee or inviter, go. Returns who to notify about each changed or deleted chat.
     */
    @Synchronized
    fun onLeftSpace(spaceId: String, deviceId: String, nowMs: Long, actingId: String = deviceId): LeftSpaceResult = transaction {
        val changed = LinkedHashMap<String, List<String>>()
        val deleted = LinkedHashMap<String, List<String>>()
        val invites = linkedSetOf<String>()
        for (chat in chatsIn(spaceId)) {
            invites += inviteParties(chat.id, deviceId)
            update("DELETE FROM chat_invites WHERE chat_id=? AND (invitee_id=? OR inviter_id=?)", chat.id, deviceId, deviceId)
            if (!isChatMember(chat.id, deviceId)) continue
            val before = chatMembers(chat.id).map { it.id }
            update("DELETE FROM chat_members WHERE chat_id=? AND device_id=?", chat.id, deviceId)
            update("DELETE FROM chat_receipt_marks WHERE chat_id=? AND device_id=?", chat.id, deviceId)
            if (afterMemberGone(chat, deviceId, actingId != deviceId, actingId, nowMs)) changed[chat.id] = before else deleted[chat.id] = before
        }
        LeftSpaceResult(changed, deleted, invites)
    }

    /** One UPDATE guarded by the current admin and the target's membership, so of two racing transfers exactly one wins. */
    @Synchronized
    fun transferAdmin(spaceId: String, fromId: String, toId: String): Boolean =
        conn.prepareStatement(
            """UPDATE spaces SET admin_id=? WHERE id=? AND admin_id=?
               AND EXISTS(SELECT 1 FROM space_members WHERE space_id=? AND device_id=?)"""
        ).use {
            it.setString(1, toId); it.setString(2, spaceId); it.setString(3, fromId)
            it.setString(4, spaceId); it.setString(5, toId)
            it.executeUpdate() > 0
        }

    /**
     * Signs a device out: deletes its row (so its token stops working), the deliveries still waiting for it with their
     * files, and its open uploads. Returns the blob ids to delete. Memberships are left as for [deleteDevice].
     */
    @Synchronized
    fun removeDevice(id: String): List<String> = transaction {
        fun ids(sql: String): List<String> = conn.prepareStatement(sql).use {
            it.setString(1, id)
            it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }
        val blobs = ids("SELECT id FROM uploads WHERE owner_id=?") + ids("SELECT id FROM files WHERE sent_to=? AND acked_at IS NULL")
        update("DELETE FROM uploads WHERE owner_id=?", id)
        update("DELETE FROM files WHERE sent_to=?", id)
        update("DELETE FROM deliveries WHERE to_id=?", id)
        update("DELETE FROM notices WHERE device_id=?", id)
        update("DELETE FROM devices WHERE id=?", id)
        blobs
    }

    /** Removes a device row; its pairings and memberships are left to the purge and the guards above. */
    internal fun deleteDevice(id: String) {
        synchronized(this) {
            conn.prepareStatement("DELETE FROM devices WHERE id=?").use { it.setString(1, id); it.executeUpdate() }
        }
    }

    /**
     * Whether device [from] may send to device [to]: [to]'s person is [from]'s own, or (only with [spaceId]) the two
     * people share that space, or one of them is a guest linked to the other (a guest room and its owner).
     */
    @Synchronized
    fun maySend(from: String, to: String, spaceId: String?): Boolean {
        if (from == to) return false
        val f = device(from) ?: return false
        val t = device(to) ?: return false
        if (spaceId != null) return f.accountId != null && t.accountId != null && shareSpace(f.accountId, t.accountId, spaceId)
        if (f.accountId != null && f.accountId == t.accountId) return true
        return (f.kind == DeviceKind.GUEST || t.kind == DeviceKind.GUEST) && areLinked(from, to)
    }

    /** True when people [a] and [b] are both members of [spaceId]. */
    @Synchronized
    fun shareSpace(a: String, b: String, spaceId: String): Boolean =
        conn.prepareStatement(
            "SELECT COUNT(*) FROM space_members WHERE space_id=? AND device_id IN (?,?)"
        ).use {
            it.setString(1, spaceId); it.setString(2, a); it.setString(3, b)
            it.executeQuery().use { rs -> rs.next(); rs.getInt(1) == if (a == b) 1 else 2 }
        }

    /** Writes only when more than 60 s have passed since the last write. */
    @Synchronized
    fun touchLastSeen(deviceId: String, nowMs: Long) {
        conn.prepareStatement("UPDATE devices SET last_seen=? WHERE id=? AND ?-last_seen>60000").use {
            it.setLong(1, nowMs); it.setString(2, deviceId); it.setLong(3, nowMs); it.executeUpdate()
        }
    }

    /** Writes [nowMs] unthrottled (a connection just closed, so presence reports the exact time). */
    @Synchronized
    fun setLastSeen(deviceId: String, nowMs: Long) {
        update("UPDATE devices SET last_seen=? WHERE id=?", nowMs, deviceId)
    }

    @Synchronized
    fun lastSeen(deviceId: String): Long =
        conn.prepareStatement("SELECT last_seen FROM devices WHERE id=?").use {
            it.setString(1, deviceId)
            it.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }

    private val tabsSerializer = ListSerializer(Tab.serializer())

    @Synchronized
    fun createDelivery(
        fromId: String, toId: String, tabs: List<Tab>, nowMs: Long, id: String = newId(),
        spaceId: String? = null, spaceName: String? = null,
    ): String {
        conn.prepareStatement(
            "INSERT INTO deliveries(id,from_id,to_id,tabs_json,sent_at,space_id,space_name) VALUES(?,?,?,?,?,?,?)"
        ).use {
            it.setString(6, spaceId); it.setString(7, spaceName)
            it.setString(1, id); it.setString(2, fromId); it.setString(3, toId)
            it.setString(4, MjolnirJson.encodeToString(tabsSerializer, tabs)); it.setLong(5, nowMs)
            it.executeUpdate()
        }
        return id
    }

    /** Deliveries sent at or before this have expired. */
    private fun deliveryCutoff(nowMs: Long): Long = deliveryTtlMs?.let { nowMs - it } ?: Long.MIN_VALUE

    /** Unexpired deliveries for [toId], oldest first, with their files. */
    @Synchronized
    fun inbox(toId: String, nowMs: Long): List<DeliveryRow> {
        val rows = conn.prepareStatement("SELECT * FROM deliveries WHERE to_id=? AND sent_at>? ORDER BY sent_at, rowid").use {
            it.setString(1, toId); it.setLong(2, deliveryCutoff(nowMs))
            it.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(
                        DeliveryRow(
                            rs.getString("id"), rs.getString("from_id"), rs.getString("to_id"),
                            MjolnirJson.decodeFromString(tabsSerializer, rs.getString("tabs_json")), rs.getLong("sent_at"),
                            spaceId = rs.getString("space_id"), spaceName = rs.getString("space_name"),
                        )
                    )
                }
            }
        }
        return rows.map { it.copy(files = filesOfDelivery(it.id)) }
    }

    private fun ResultSet.toFileRef() = FileRef(
        getString("id"), getString("name"), getLong("size"), getString("mime"), getString("sha256"), getString("relative_path"),
    )

    private fun filesOfDelivery(deliveryId: String): List<FileRef> =
        conn.prepareStatement("SELECT * FROM files WHERE delivery_id=? ORDER BY rowid").use {
            it.setString(1, deliveryId)
            it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toFileRef()) } }
        }

    /**
     * Idempotent; only the recipient's own delivery is removed. Returns the ids of its file blobs to delete.
     * The file rows stay as tombstones (acked_at set, delivery_id cleared, sent_to kept) for [Limits.DELIVERY_TTL_MS],
     * so a sender retrying after a lost send response gets ALREADY_SENT instead of INVALID.
     */
    @Synchronized
    fun deleteDelivery(toId: String, id: String, nowMs: Long): List<String> = transaction {
        val owned = conn.prepareStatement("SELECT 1 FROM deliveries WHERE id=? AND to_id=?").use {
            it.setString(1, id); it.setString(2, toId)
            it.executeQuery().use { rs -> rs.next() }
        }
        if (!owned) return@transaction emptyList()
        val fileIds = filesOfDelivery(id).map { it.id }
        conn.prepareStatement("UPDATE files SET acked_at=?, delivery_id=NULL WHERE delivery_id=?").use {
            it.setLong(1, nowMs); it.setString(2, id); it.executeUpdate()
        }
        conn.prepareStatement("DELETE FROM deliveries WHERE id=?").use { it.setString(1, id); it.executeUpdate() }
        fileIds
    }

    @Synchronized
    fun createUpload(id: String, ownerId: String, relativePath: String, mime: String, size: Long, nowMs: Long): UploadRow {
        val row = UploadRow(id, ownerId, relativePath, mime, size, 0, nowMs)
        conn.prepareStatement(
            "INSERT INTO uploads(id,owner_id,relative_path,mime,size,offset,created_at) VALUES(?,?,?,?,?,0,?)"
        ).use {
            it.setString(1, id); it.setString(2, ownerId); it.setString(3, relativePath)
            it.setString(4, mime); it.setLong(5, size); it.setLong(6, nowMs)
            it.executeUpdate()
        }
        return row
    }

    /** The open upload [id] if [ownerId] owns it. */
    @Synchronized
    fun upload(id: String, ownerId: String): UploadRow? =
        conn.prepareStatement("SELECT * FROM uploads WHERE id=? AND owner_id=?").use {
            it.setString(1, id); it.setString(2, ownerId)
            it.executeQuery().use { rs ->
                if (!rs.next()) null else UploadRow(
                    rs.getString("id"), rs.getString("owner_id"), rs.getString("relative_path"), rs.getString("mime"),
                    rs.getLong("size"), rs.getLong("offset"), rs.getLong("created_at"),
                )
            }
        }

    @Synchronized
    fun setUploadOffset(id: String, offset: Long) {
        conn.prepareStatement("UPDATE uploads SET offset=? WHERE id=?").use {
            it.setLong(1, offset); it.setString(2, id); it.executeUpdate()
        }
    }

    /** Moves upload [id] into the files table as an unsent file. */
    @Synchronized
    fun completeUpload(id: String, sha: String, nowMs: Long): FileRef = transaction {
        val up = conn.prepareStatement("SELECT * FROM uploads WHERE id=?").use {
            it.setString(1, id)
            it.executeQuery().use { rs ->
                check(rs.next()) { "no upload $id" }
                UploadRow(
                    rs.getString("id"), rs.getString("owner_id"), rs.getString("relative_path"), rs.getString("mime"),
                    rs.getLong("size"), rs.getLong("offset"), rs.getLong("created_at"),
                )
            }
        }
        val ref = FileRef(id, up.relativePath.substringAfterLast('/'), up.size, up.mime, sha, up.relativePath)
        conn.prepareStatement(
            "INSERT INTO files(id,owner_id,name,relative_path,mime,size,sha256,created_at) VALUES(?,?,?,?,?,?,?,?)"
        ).use {
            it.setString(1, id); it.setString(2, up.ownerId); it.setString(3, ref.name); it.setString(4, ref.relativePath)
            it.setString(5, ref.mimeType); it.setLong(6, ref.sizeBytes); it.setString(7, sha); it.setLong(8, nowMs)
            it.executeUpdate()
        }
        conn.prepareStatement("DELETE FROM uploads WHERE id=?").use { it.setString(1, id); it.executeUpdate() }
        ref
    }

    /** A complete file [ownerId] uploaded (sent or not). */
    @Synchronized
    fun ownFile(id: String, ownerId: String): FileRef? =
        conn.prepareStatement("SELECT * FROM files WHERE id=? AND owner_id=?").use {
            it.setString(1, id); it.setString(2, ownerId)
            it.executeQuery().use { rs -> if (rs.next()) rs.toFileRef() else null }
        }

    /**
     * Attaches files [ids] owned by [ownerId] to delivery [deliveryId] for [to].
     * ALREADY_SENT when every id was already sent to [to] (still in a delivery, or acked and kept as a tombstone);
     * INVALID when any id is unknown, someone else's, duplicated, or already sent elsewhere.
     */
    @Synchronized
    fun attachFiles(ids: List<String>, ownerId: String, to: String, deliveryId: String, maxFileBytes: Long = Long.MAX_VALUE): AttachResult = transaction {
        if (ids.isEmpty() || ids.toSet().size != ids.size) return@transaction AttachResult.INVALID
        val rows = ids.map { id ->
            conn.prepareStatement("SELECT owner_id, delivery_id, sent_to, acked_at, chat_message_id, size FROM files WHERE id=?").use {
                it.setString(1, id)
                it.executeQuery().use { rs ->
                    if (!rs.next() || rs.getString(5) != null || rs.getLong(6) > maxFileBytes) null
                    else {
                        val sent = rs.getString(2) != null || rs.getObject(4) != null
                        Triple(rs.getString(1), sent, rs.getString(3))
                    }
                }
            } ?: return@transaction AttachResult.INVALID
        }
        if (rows.any { it.first != ownerId }) return@transaction AttachResult.INVALID
        if (rows.all { it.second && it.third == to }) return@transaction AttachResult.ALREADY_SENT
        if (rows.any { it.second }) return@transaction AttachResult.INVALID
        conn.prepareStatement("UPDATE files SET delivery_id=?, sent_to=? WHERE id=?").use {
            for (id in ids) {
                it.setString(1, deliveryId); it.setString(2, to); it.setString(3, id); it.executeUpdate()
            }
        }
        AttachResult.OK
    }

    /** Attaches [fileIds] and creates their delivery in one step; returns the delivery and its files on OK. */
    @Synchronized
    fun createFileDelivery(
        fromId: String, toId: String, fileIds: List<String>, nowMs: Long,
        spaceId: String? = null, spaceName: String? = null, maxFileBytes: Long = Long.MAX_VALUE,
    ): Pair<AttachResult, DeliveryRow?> =
        transaction {
            // The route checked [maySend] before; re-check it here, under the lock, so a send racing the end of a guest
            // room (or a leave) never attaches files to a device that is gone or no longer reachable.
            if (!maySend(fromId, toId, spaceId)) return@transaction AttachResult.NOT_ALLOWED to null
            val id = newId()
            val result = attachFiles(fileIds, fromId, toId, id, maxFileBytes)
            if (result != AttachResult.OK) return@transaction result to null
            createDelivery(fromId, toId, emptyList(), nowMs, id, spaceId, spaceName)
            result to DeliveryRow(id, fromId, toId, emptyList(), nowMs, filesOfDelivery(id), spaceId, spaceName)
        }

    /**
     * A file [deviceId] may download: its own, or one sent to it in a live delivery, never an acked tombstone; a chat
     * attachment only when [personId] (the device's person) is a member of its chat or the admin of the chat's space.
     */
    @Synchronized
    fun fileForDownload(id: String, deviceId: String, personId: String = deviceId): FileRef? =
        conn.prepareStatement(
            """SELECT f.* FROM files f LEFT JOIN deliveries d ON d.id=f.delivery_id
               WHERE f.id=? AND f.acked_at IS NULL AND (
                 (f.chat_message_id IS NULL AND (f.owner_id=? OR (f.sent_to=? AND d.to_id=?)))
                 OR (f.chat_message_id IS NOT NULL AND EXISTS(
                   SELECT 1 FROM chat_messages m JOIN chats c ON c.id=m.chat_id
                   WHERE m.id=f.chat_message_id AND m.deleted=0 AND (
                     EXISTS(SELECT 1 FROM chat_members cm WHERE cm.chat_id=c.id AND cm.device_id=?)
                     OR EXISTS(SELECT 1 FROM spaces sp WHERE sp.id=c.space_id AND sp.admin_id=?)
                   )
                 ))
               )"""
        ).use {
            it.setString(1, id); it.setString(2, deviceId); it.setString(3, deviceId); it.setString(4, deviceId)
            it.setString(5, personId); it.setString(6, personId)
            it.executeQuery().use { rs -> if (rs.next()) rs.toFileRef() else null }
        }

    /**
     * Deletes stale uploads, unsent files, expired deliveries and old ack tombstones; returns the blob ids to delete.
     */
    @Synchronized
    fun purgeExpired(nowMs: Long): List<String> = transaction {
        fun ids(sql: String, cutoff: Long): List<String> = conn.prepareStatement(sql).use {
            it.setLong(1, cutoff)
            it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }
        fun exec(sql: String, cutoff: Long) = conn.prepareStatement(sql).use { it.setLong(1, cutoff); it.executeUpdate() }

        val uploadCutoff = nowMs - Limits.INCOMPLETE_UPLOAD_TTL_MS
        val unsentCutoff = nowMs - Limits.UNSENT_FILE_TTL_MS
        val deliveryCutoff = deliveryCutoff(nowMs)
        val tombstoneCutoff = nowMs - Limits.DELIVERY_TTL_MS
        val out = buildList {
            addAll(ids("SELECT id FROM uploads WHERE created_at<=?", uploadCutoff))
            addAll(ids("SELECT id FROM files WHERE delivery_id IS NULL AND acked_at IS NULL AND chat_message_id IS NULL AND created_at<=?", unsentCutoff))
            addAll(ids("SELECT f.id FROM files f JOIN deliveries d ON d.id=f.delivery_id WHERE d.sent_at<=?", deliveryCutoff))
        }
        exec("DELETE FROM uploads WHERE created_at<=?", uploadCutoff)
        exec("DELETE FROM files WHERE delivery_id IS NULL AND acked_at IS NULL AND chat_message_id IS NULL AND created_at<=?", unsentCutoff)
        exec("DELETE FROM files WHERE acked_at IS NOT NULL AND acked_at<=?", tombstoneCutoff) // blobs went on ack
        exec("DELETE FROM files WHERE delivery_id IN (SELECT id FROM deliveries WHERE sent_at<=?)", deliveryCutoff)
        exec("DELETE FROM deliveries WHERE sent_at<=?", deliveryCutoff)
        exec("DELETE FROM pairings WHERE state<>'ACCEPTED' AND expires_at<?", nowMs - STALE_PAIRING_MS)
        exec("DELETE FROM space_invites WHERE COALESCE(ended_at, expires_at) < ?", nowMs - DEAD_INVITE_KEEP_MS)
        out
    }

    private fun ResultSet.toRoom() =
        RoomRow(getString("id"), getString("owner_id"), getString("guest_id"), getLong("created_at"), getLong("expires_at"))

    private fun roomWhere(clause: String, vararg args: Any): RoomRow? =
        conn.prepareStatement("SELECT * FROM rooms WHERE $clause").use {
            args.forEachIndexed { i, a -> it.setObject(i + 1, a) }
            it.executeQuery().use { rs -> if (rs.next()) rs.toRoom() else null }
        }

    /**
     * Opens a room for [ownerId], or returns null when it already has an open one (checked under the same lock, so
     * two racing requests never open two). [secretHash] is the SHA-256 of the invite secret, which is never stored.
     */
    @Synchronized
    fun createRoom(ownerId: String, secretHash: String, nowMs: Long, ttlMs: Long): RoomRow? {
        if (openRoomOf(ownerId, nowMs) != null) return null
        val row = RoomRow(newId(), ownerId, null, nowMs, nowMs + ttlMs)
        conn.prepareStatement("INSERT INTO rooms(id,owner_id,secret_hash,guest_id,created_at,expires_at) VALUES(?,?,?,NULL,?,?)").use {
            it.setString(1, row.id); it.setString(2, ownerId); it.setString(3, secretHash)
            it.setLong(4, nowMs); it.setLong(5, row.expiresAtMs)
            it.executeUpdate()
        }
        return row
    }

    /** The owner's unexpired room, if any. */
    @Synchronized
    fun openRoomOf(ownerId: String, nowMs: Long): RoomRow? = roomWhere("owner_id=? AND expires_at>?", ownerId, nowMs)

    /** The room whose invite secret hashes to [hash], expired or not. */
    @Synchronized
    fun roomBySecretHash(hash: String): RoomRow? = roomWhere("secret_hash=?", hash)

    @Synchronized
    fun room(id: String): RoomRow? = roomWhere("id=?", id)

    /** The room [guestId] joined, expired or not; null for a device that is not a guest of a live room row. */
    @Synchronized
    fun roomOfGuest(guestId: String): RoomRow? = roomWhere("guest_id=?", guestId)

    /** Binds [guestId] to the room; false when the room is gone or already redeemed. */
    @Synchronized
    fun redeemRoom(roomId: String, guestId: String): Boolean =
        conn.prepareStatement("UPDATE rooms SET guest_id=? WHERE id=? AND guest_id IS NULL").use {
            it.setString(1, guestId); it.setString(2, roomId); it.executeUpdate() > 0
        }

    /**
     * Redeems room [roomId] for a new guest device holding [tokenHash] and links it to the owner, all at once.
     * [JoinResult.Closed] when the room is gone or expired, [JoinResult.InUse] when it was already redeemed.
     */
    sealed interface JoinResult {
        data class Joined(val guest: DeviceRow) : JoinResult
        data object InUse : JoinResult
        data object Closed : JoinResult
    }

    @Synchronized
    fun joinRoom(roomId: String, tokenHash: String, nowMs: Long): JoinResult = transaction {
        val guestId = newId()
        // Re-checked under the lock: a room that ended or expired since the caller looked it up is closed, not in use.
        val room = room(roomId)?.takeIf { it.expiresAtMs > nowMs } ?: return@transaction JoinResult.Closed
        if (!redeemRoom(roomId, guestId)) return@transaction JoinResult.InUse
        val guest = createDevice("Guest", DeviceKind.GUEST, tokenHash, nowMs, guestId)
        link(room.ownerId, guestId)
        JoinResult.Joined(guest)
    }

    /** Ids of rooms past their expiry that are not yet ended. */
    @Synchronized
    fun expiredRooms(nowMs: Long): List<String> =
        conn.prepareStatement("SELECT id FROM rooms WHERE expires_at<=? ORDER BY expires_at").use {
            it.setLong(1, nowMs)
            it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }

    /**
     * Ends the room: deletes the room, the guest device, its links, the deliveries and files addressed to the guest,
     * the guest's open uploads and its unsent files. Deliveries the guest sent to the owner are kept. Null when the
     * room was already ended.
     */
    @Synchronized
    fun endRoom(roomId: String): EndedRoom? = transaction {
        val room = room(roomId) ?: return@transaction null
        val guest = room.guestId
        val blobs = ArrayList<String>()
        if (guest != null) {
            fun ids(sql: String): List<String> = conn.prepareStatement(sql).use {
                it.setString(1, guest)
                it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
            }
            fun exec(sql: String) = conn.prepareStatement(sql).use { it.setString(1, guest); it.executeUpdate() }
            blobs += ids("SELECT id FROM uploads WHERE owner_id=?")
            blobs += ids("SELECT id FROM files WHERE sent_to=? AND acked_at IS NULL")
            blobs += ids("SELECT id FROM files WHERE owner_id=? AND delivery_id IS NULL AND acked_at IS NULL")
            exec("DELETE FROM uploads WHERE owner_id=?")
            exec("DELETE FROM files WHERE sent_to=?")
            exec("DELETE FROM files WHERE owner_id=? AND delivery_id IS NULL")
            exec("DELETE FROM deliveries WHERE to_id=?")
            exec("DELETE FROM links WHERE a=?1 OR b=?1")
            exec("DELETE FROM pairings WHERE owner_id=?1 OR claimer_id=?1")
            exec("DELETE FROM devices WHERE id=?")
        }
        conn.prepareStatement("DELETE FROM rooms WHERE id=?").use { it.setString(1, roomId); it.executeUpdate() }
        EndedRoom(room.ownerId, guest, blobs)
    }

    /**
     * Bytes a guest room holds: the guest's open uploads and live files, plus live files addressed to the guest.
     */
    @Synchronized
    fun roomBytes(guestId: String): Long =
        conn.prepareStatement(
            """SELECT (SELECT COALESCE(SUM(size),0) FROM uploads WHERE owner_id=?)
                    + (SELECT COALESCE(SUM(size),0) FROM files WHERE acked_at IS NULL AND (owner_id=? OR sent_to=?))"""
        ).use {
            it.setString(1, guestId); it.setString(2, guestId); it.setString(3, guestId)
            it.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
        }

    /** Total size of those of [ids] that [ownerId] uploaded and has not sent yet. */
    @Synchronized
    fun unsentBytes(ownerId: String, ids: List<String>): Long {
        if (ids.isEmpty()) return 0
        val marks = ids.joinToString(",") { "?" }
        return conn.prepareStatement(
            "SELECT COALESCE(SUM(size),0) FROM files WHERE owner_id=? AND delivery_id IS NULL AND acked_at IS NULL AND id IN ($marks)"
        ).use {
            it.setString(1, ownerId)
            ids.forEachIndexed { i, id -> it.setString(i + 2, id) }
            it.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
        }
    }

    /** Records that file [fileId] was served to its recipient in full; true the first time. */
    @Synchronized
    fun markDownloaded(fileId: String, nowMs: Long): Boolean =
        conn.prepareStatement("UPDATE files SET downloaded_at=? WHERE id=? AND downloaded_at IS NULL").use {
            it.setLong(1, nowMs); it.setString(2, fileId); it.executeUpdate() > 0
        }

    /** Ids of files delivered to [toId] that it has downloaded in full. */
    @Synchronized
    fun downloadedFileIdsTo(toId: String): List<String> =
        conn.prepareStatement(
            "SELECT f.id FROM files f JOIN deliveries d ON d.id=f.delivery_id WHERE d.to_id=? AND f.downloaded_at IS NOT NULL AND f.acked_at IS NULL ORDER BY f.downloaded_at, f.id"
        ).use {
            it.setString(1, toId)
            it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }

    @Synchronized
    fun downloadedAt(fileId: String): Long? =
        conn.prepareStatement("SELECT downloaded_at FROM files WHERE id=?").use {
            it.setString(1, fileId)
            it.executeQuery().use { rs -> if (rs.next()) rs.getLong(1).takeIf { !rs.wasNull() } else null }
        }

    /** The live delivery holding file [fileId], if it is addressed to [toId]. */
    @Synchronized
    fun deliveryOfFileFor(fileId: String, toId: String): DeliveryRow? =
        conn.prepareStatement(
            "SELECT d.* FROM files f JOIN deliveries d ON d.id=f.delivery_id WHERE f.id=? AND d.to_id=? AND f.acked_at IS NULL"
        ).use {
            it.setString(1, fileId); it.setString(2, toId)
            it.executeQuery().use { rs -> if (rs.next()) rs.toDeliveryRow() else null }
        }

    /** Delivery [id] with its files, if it is addressed to [toId]. */
    @Synchronized
    fun deliveryFor(id: String, toId: String): DeliveryRow? =
        conn.prepareStatement("SELECT * FROM deliveries WHERE id=? AND to_id=?").use {
            it.setString(1, id); it.setString(2, toId)
            it.executeQuery().use { rs -> if (rs.next()) rs.toDeliveryRow() else null }
        }?.let { it.copy(files = filesOfDelivery(it.id)) }

    private fun ResultSet.toDeliveryRow() = DeliveryRow(
        getString("id"), getString("from_id"), getString("to_id"),
        MjolnirJson.decodeFromString(tabsSerializer, getString("tabs_json")), getLong("sent_at"),
        spaceId = getString("space_id"), spaceName = getString("space_name"),
    )

    /** Row count of one of the relay's tables; for tests and diagnostics. */
    @Synchronized
    fun rowCount(table: String): Int {
        require(table in setOf("accounts", "devices", "pairings", "links", "deliveries", "uploads", "files", "spaces", "space_members", "rooms", "chats", "chat_members", "chat_invites", "chat_messages", "chat_receipt_marks", "notices", "space_invites")) { "unknown table" }
        return conn.createStatement().use { st -> st.executeQuery("SELECT COUNT(*) FROM $table").use { rs -> rs.next(); rs.getInt(1) } }
    }


    // ---- Friends and blocks ----

    private fun ResultSet.toFriendRequest() = FriendRequestRow(getString("id"), getString("from_id"), getString("to_id"), getLong("created_at"))

    private fun idList(sql: String, vararg args: String): List<String> = conn.prepareStatement(sql).use { st ->
        args.forEachIndexed { i, a -> st.setString(i + 1, a) }
        st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
    }

    private fun count(sql: String, vararg args: String): Int = conn.prepareStatement(sql).use { st ->
        args.forEachIndexed { i, a -> st.setString(i + 1, a) }
        st.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
    }

    private fun requestRows(where: String, vararg args: String): List<FriendRequestRow> =
        conn.prepareStatement("SELECT * FROM friend_requests WHERE $where ORDER BY created_at, id").use { st ->
            args.forEachIndexed { i, a -> st.setString(i + 1, a) }
            st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toFriendRequest()) } }
        }

    @Synchronized
    fun areFriends(a: String, b: String): Boolean = count("SELECT COUNT(*) FROM friendships WHERE person_id=? AND friend_id=?", a, b) > 0

    /** [personId]'s friends, oldest friendship first. */
    @Synchronized
    fun friendIds(personId: String): List<String> = idList("SELECT friend_id FROM friendships WHERE person_id=? ORDER BY created_at, friend_id", personId)

    @Synchronized
    fun friendCount(personId: String): Int = count("SELECT COUNT(*) FROM friendships WHERE person_id=?", personId)

    /** Makes [a] and [b] friends (both rows); a no-op when they are. */
    @Synchronized
    fun addFriendship(a: String, b: String, nowMs: Long) = transaction {
        update("INSERT OR IGNORE INTO friendships(person_id,friend_id,created_at) VALUES(?,?,?)", a, b, nowMs)
        update("INSERT OR IGNORE INTO friendships(person_id,friend_id,created_at) VALUES(?,?,?)", b, a, nowMs)
    }

    /** Ends [a] and [b]'s friendship on both sides; false when they were not friends. */
    @Synchronized
    fun removeFriendship(a: String, b: String): Boolean = transaction {
        update("DELETE FROM friendships WHERE (person_id=? AND friend_id=?) OR (person_id=? AND friend_id=?)", a, b, b, a) > 0
    }

    /** The pending request from [from] to [to], made now unless one is already pending; no checks (see [requestFriend]). */
    @Synchronized
    fun createFriendRequest(from: String, to: String, nowMs: Long): FriendRequestRow = transaction {
        requestRows("from_id=? AND to_id=?", from, to).firstOrNull() ?: FriendRequestRow(newId(), from, to, nowMs).also {
            update("INSERT INTO friend_requests(id,from_id,to_id,created_at) VALUES(?,?,?,?)", it.id, from, to, nowMs)
        }
    }

    @Synchronized
    fun friendRequest(id: String): FriendRequestRow? = requestRows("id=?", id).firstOrNull()

    /** Requests sent to [personId], oldest first. */
    @Synchronized
    fun incomingRequests(personId: String): List<FriendRequestRow> = requestRows("to_id=?", personId)

    /** Requests [personId] sent, oldest first. */
    @Synchronized
    fun outgoingRequests(personId: String): List<FriendRequestRow> = requestRows("from_id=?", personId)

    @Synchronized
    fun deleteFriendRequest(id: String): Boolean = update("DELETE FROM friend_requests WHERE id=?", id) > 0

    /** True when [blocker] blocked [blocked]. */
    @Synchronized
    fun hasBlocked(blocker: String, blocked: String): Boolean = count("SELECT COUNT(*) FROM blocks WHERE blocker_id=? AND blocked_id=?", blocker, blocked) > 0

    /** The people [personId] blocked, earliest first. */
    @Synchronized
    fun blockedIds(personId: String): List<String> = idList("SELECT blocked_id FROM blocks WHERE blocker_id=? ORDER BY created_at, blocked_id", personId)

    /** May [a] and [b] write to each other in a DM: friends, and neither blocked the other. */
    @Synchronized
    fun mayMessage(a: String, b: String): Boolean = areFriends(a, b) && !hasBlocked(a, b) && !hasBlocked(b, a)

    sealed interface FriendRequestOutcome {
        /** A pending request: new ([created]) or the one already waiting. */
        data class Requested(val row: FriendRequestRow, val created: Boolean) : FriendRequestOutcome
        /** A request the other way was waiting: they are friends now. */
        data object Accepted : FriendRequestOutcome
        data object NoSuchUser : FriendRequestOutcome
        data object AlreadyFriends : FriendRequestOutcome
        data object TooManyFriends : FriendRequestOutcome
        data object TooManyRequests : FriendRequestOutcome
        /** The requester blocked the target (only ever told to the requester, who knows). */
        data object BlockedByYou : FriendRequestOutcome
    }

    /**
     * [from] asks person [to] (null: no such username) to be friends. The requester's own limits are checked first,
     * whatever the target, so they say nothing about it. Then an unknown target, oneself, a target who blocked [from] and
     * a target at [maxFriends] all read the same ([FriendRequestOutcome.NoSuchUser]). A request already waiting the
     * other way is accepted.
     */
    @Synchronized
    fun requestFriend(from: String, to: String?, nowMs: Long, maxFriends: Int, maxOutgoing: Int): FriendRequestOutcome = transaction {
        if (friendCount(from) >= maxFriends) return@transaction FriendRequestOutcome.TooManyFriends
        if (count("SELECT COUNT(*) FROM friend_requests WHERE from_id=?", from) >= maxOutgoing) return@transaction FriendRequestOutcome.TooManyRequests
        if (to == null || to == from || hasBlocked(to, from)) return@transaction FriendRequestOutcome.NoSuchUser
        if (areFriends(from, to)) return@transaction FriendRequestOutcome.AlreadyFriends
        if (hasBlocked(from, to)) return@transaction FriendRequestOutcome.BlockedByYou
        if (friendCount(to) >= maxFriends) return@transaction FriendRequestOutcome.NoSuchUser
        val reverse = requestRows("from_id=? AND to_id=?", to, from).firstOrNull()
        if (reverse != null) {
            update("DELETE FROM friend_requests WHERE id=?", reverse.id)
            addFriendship(from, to, nowMs)
            return@transaction FriendRequestOutcome.Accepted
        }
        val existing = requestRows("from_id=? AND to_id=?", from, to).firstOrNull()
        if (existing != null) FriendRequestOutcome.Requested(existing, created = false)
        else FriendRequestOutcome.Requested(createFriendRequest(from, to, nowMs), created = true)
    }

    enum class AcceptResult { ACCEPTED, NOT_FOUND, TOO_MANY_FRIENDS }

    /** [by] accepts request [id] sent to them; both must be under [maxFriends]. */
    @Synchronized
    fun acceptFriendRequest(id: String, by: String, nowMs: Long, maxFriends: Int): AcceptResult = transaction {
        val row = friendRequest(id)?.takeIf { it.toId == by } ?: return@transaction AcceptResult.NOT_FOUND
        if (friendCount(row.fromId) >= maxFriends || friendCount(row.toId) >= maxFriends) return@transaction AcceptResult.TOO_MANY_FRIENDS
        update("DELETE FROM friend_requests WHERE (from_id=? AND to_id=?) OR (from_id=? AND to_id=?)", row.fromId, row.toId, row.toId, row.fromId)
        addFriendship(row.fromId, row.toId, nowMs)
        AcceptResult.ACCEPTED
    }

    /**
     * [blocker] blocks [blocked]: their friendship and every pending request between them go. Returns whether anything
     * the blocked person can see changed (a friendship or a request): only then may they hear of it.
     */
    @Synchronized
    fun blockPerson(blocker: String, blocked: String, nowMs: Long): Boolean = transaction {
        val unfriended = removeFriendship(blocker, blocked)
        val requests = update(
            "DELETE FROM friend_requests WHERE (from_id=? AND to_id=?) OR (from_id=? AND to_id=?)", blocker, blocked, blocked, blocker,
        ) > 0
        update("INSERT OR IGNORE INTO blocks(blocker_id,blocked_id,created_at) VALUES(?,?,?)", blocker, blocked, nowMs)
        unfriended || requests
    }

    /** False when [blocker] had not blocked [blocked]. */
    @Synchronized
    fun unblockPerson(blocker: String, blocked: String): Boolean =
        update("DELETE FROM blocks WHERE blocker_id=? AND blocked_id=?", blocker, blocked) > 0

    // ---- DMs and group DMs ----

    private fun dmKey(a: String, b: String): String = listOf(a, b).sorted().joinToString("|")

    /** The DM of people [a] and [b], if they have one. */
    @Synchronized
    fun dmBetween(a: String, b: String): ChatRow? =
        conn.prepareStatement("SELECT * FROM chats WHERE dm_key=?").use {
            it.setString(1, dmKey(a, b)); it.executeQuery().use { rs -> if (rs.next()) rs.toChat() else null }
        }

    /** The DM of [a] and [b]: the existing one (second = false), or a new one with both as members (second = true). No checks. */
    @Synchronized
    fun openDm(a: String, b: String, nowMs: Long): Pair<ChatRow, Boolean> = transaction {
        dmBetween(a, b)?.let { return@transaction it to false }
        val row = ChatRow(newId(), null, "", "", nowMs, 0, ChatKind.DM)
        update("INSERT INTO chats(id,space_id,name,owner_id,created_at,rev,kind,dm_key) VALUES(?,NULL,'','',?,0,?,?)", row.id, nowMs, ChatKind.DM.name, dmKey(a, b))
        for (p in listOf(a, b)) update("INSERT INTO chat_members(chat_id,device_id,joined_at) VALUES(?,?,?)", row.id, p, nowMs)
        row to true
    }

    /** A group DM of [creator] and [others] (distinct, not the creator), named [name] (empty: none). No checks. */
    @Synchronized
    fun createGroupDm(creator: String, others: List<String>, name: String, nowMs: Long): ChatRow = transaction {
        val row = ChatRow(newId(), null, name, "", nowMs, 0, ChatKind.GROUP_DM)
        update("INSERT INTO chats(id,space_id,name,owner_id,created_at,rev,kind) VALUES(?,NULL,?,'',?,0,?)", row.id, name, nowMs, ChatKind.GROUP_DM.name)
        for (p in listOf(creator) + others) update("INSERT OR IGNORE INTO chat_members(chat_id,device_id,joined_at) VALUES(?,?,?)", row.id, p, nowMs)
        row
    }

    enum class GroupAdd { ADDED, NOT_FOUND, ALREADY_MEMBER, FULL }

    /**
     * Adds [personId] to group DM [chatId] (recorded as their joining) while it has fewer than [max] members. A DM grows
     * the same way: it becomes a group DM in place (same id, messages, receipts and files) and leaves its pair's slot,
     * so their next DM is a new one.
     */
    @Synchronized
    fun addGroupDmMember(chatId: String, personId: String, nowMs: Long, max: Int): GroupAdd = transaction {
        val chat = chat(chatId)?.takeIf { it.kind == ChatKind.GROUP_DM || it.kind == ChatKind.DM } ?: return@transaction GroupAdd.NOT_FOUND
        if (isChatMember(chat.id, personId)) return@transaction GroupAdd.ALREADY_MEMBER
        if (count("SELECT COUNT(*) FROM chat_members WHERE chat_id=?", chat.id) >= max) return@transaction GroupAdd.FULL
        if (chat.kind == ChatKind.DM) update("UPDATE chats SET kind=?, dm_key=NULL WHERE id=?", ChatKind.GROUP_DM.name, chat.id)
        update("INSERT INTO chat_members(chat_id,device_id,joined_at) VALUES(?,?,?)", chat.id, personId, nowMs)
        recordEvent(chat.id, personId, ChatEvent.MemberJoined(personId), nowMs)
        GroupAdd.ADDED
    }

    /** The DMs and group DMs [personId] is in, newest first. */
    @Synchronized
    fun privateChatsOf(personId: String): List<ChatRow> =
        conn.prepareStatement(
            """SELECT c.* FROM chats c JOIN chat_members m ON m.chat_id=c.id
               WHERE m.device_id=? AND c.kind IN ('DM','GROUP_DM') ORDER BY c.created_at DESC, c.id"""
        ).use {
            it.setString(1, personId)
            it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toChat()) } }
        }

    private inline fun <T> transaction(block: () -> T): T {
        if (!conn.autoCommit) return block()
        conn.autoCommit = false
        try {
            val r = block()
            conn.commit()
            freedBlobs += stagedBlobs
            stagedBlobs.clear()
            return r
        } catch (e: Throwable) {
            stagedBlobs.clear()
            conn.rollback()
            throw e
        } finally {
            conn.autoCommit = true
        }
    }
}
