package app.mjolnir.client

import app.mjolnir.protocol.AttachmentKind
import app.mjolnir.protocol.CallOutcome
import app.mjolnir.protocol.ChatEvent
import app.mjolnir.protocol.ChatMessage
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** User-facing copy shared by the desktop and Android apps. */
object Messages {
    const val RESET = "This device was reset on the relay. Pair again."
    const val NO_LINKS = "No links found in what you shared"

    private fun tabs(n: Int) = if (n == 1) "1 tab" else "$n tabs"
    private fun files(n: Int) = if (n == 1) "1 file" else "$n files"

    fun items(tabs: Int, files: Int): String = when {
        tabs > 0 && files > 0 -> "${tabs(tabs)} and ${files(files)}"
        files > 0 -> files(files)
        else -> tabs(tabs)
    }

    private fun tagged(text: String, space: String?) = if (space == null) text else "$text · $space"

    fun caught(tabs: Int, files: Int, from: String, space: String? = null) = tagged("Caught ${items(tabs, files)} from $from", space)
    fun thrown(tabs: Int, files: Int, to: String, space: String? = null) = tagged("Thrown ${items(tabs, files)} to $to", space)
    fun notThrown(reason: String) = "Not thrown: $reason. Your tabs are still here."
    fun sent(tabs: Int, files: Int, to: String, space: String? = null) = tagged("Sent ${items(tabs, files)} to $to", space)
    fun tooBig(name: String, maxBytes: Long) = "$name is too big (max ${size(maxBytes)})"
    fun unreadable(name: String) = "Couldn't read $name"

    // Settings → Keep recent clips (the chat media cache's cap).
    const val KEEP_RECENT_CLIPS = "Keep recent clips"
    const val KEEP_RECENT_CLIPS_NOTE = "Clips you've played stay on this device, so they replay at once. The oldest go first."
    const val CLEAR_CLIPS = "Clear clips"
    fun keepRecentClips(capBytes: Long) = "$KEEP_RECENT_CLIPS: ${clipCap(capBytes)}"
    /** A cache size as Settings offers it: whole GB or MB without a decimal ("1 GB", "512 MB"), else as [size]. */
    fun clipCap(bytes: Long): String {
        val mb = 1L shl 20; val gb = 1L shl 30
        return when {
            bytes >= gb && bytes % gb == 0L -> "${bytes / gb} GB"
            bytes in mb until gb && bytes % mb == 0L -> "${bytes / mb} MB"
            else -> size(bytes)
        }
    }
    /** What the cache holds now, under the setting. */
    fun clipsUsing(bytes: Long) = "Using ${size(bytes)}"

    fun size(bytes: Long): String {
        val kb = 1024L; val mb = kb * 1024; val gb = mb * 1024
        return when {
            bytes >= gb -> String.format(Locale.US, "%.1f GB", bytes.toDouble() / gb)
            bytes >= mb -> "${Math.round(bytes.toDouble() / mb)} MB"
            bytes >= kb -> "${Math.round(bytes.toDouble() / kb)} KB"
            else -> "$bytes B"
        }
    }

    fun queued(files: Int, to: String) = "Throwing ${files(files)} to $to in the background"
    fun waitingToThrow(files: Int, bytes: Long, to: String, space: String? = null) = tagged("Waiting for Wi-Fi to throw ${files(files)} (${size(bytes)}) to $to", space)
    fun waitingToReceive(files: Int, bytes: Long, from: String) = "Waiting for Wi-Fi: ${files(files)} (${size(bytes)}) from $from"
    fun filesBack(reason: String) = "Not thrown: $reason. Your files are back in the tray."
    fun tooManyFiles(folder: String) = "$folder has too many files (max 1000)"
    fun emptyFolder(folder: String) = "$folder has no files"
    fun leftOut(n: Int, maxBytes: Long) = if (n == 1) "1 file over ${size(maxBytes)} was left out" else "$n files over ${size(maxBytes)} were left out"
    fun notSent(reason: String) = "Not sent: $reason."

    // ---- The phone's Send tab ----
    const val HOLD_TO_SEND = "Hold and swipe up, or tap Send"
    const val ARMED = "Swipe up or flick!"
    const val NOTHING_CHOSEN = "Choose something to send"
    /** The hammer was let go without a throw. */
    const val LET_GO = "Not sent. Swipe up or tap Send."

    // ---- Updates ----
    const val INSTALL = "Install"
    const val INSTALLING = "Installing…"
    /** A request the relay doesn't know (an older relay), or a relay older than this app: replaces the generic error. */
    const val RELAY_OUTDATED = "The relay needs updating. Ask whoever runs it to update."
    /** A relay that needs a newer app (HTTP 426, [RelayErrorKind.APP_OUTDATED]): replaces any other error copy. */
    const val APP_OUTDATED = "This relay needs a newer Mjolnir. Install the update."
    /** The banner while [Updater.relayTooOld]. */
    const val RELAY_TOO_OLD = "This version needs a newer relay."

    fun updateAvailable(version: String) = "Update available: $version"
    const val CHECK_FOR_UPDATES = "Check for updates"
    const val CHECKING_FOR_UPDATES = "Checking for updates…"
    fun upToDate(version: String) = "Up to date ($version)"
    const val CHECK_FAILED = "Couldn't check for updates"
    fun downloadingUpdate(percent: Int) = "Downloading update… $percent%"
    fun updateFailed(reason: String) = "Update failed: $reason. Try again."
    // The relay's own update, for its admin ([RelayUpdateFlow]).
    const val UPDATE_RELAY = "Update relay"
    const val UPDATE_RELAY_TITLE = "Update the relay?"
    const val UPDATE_RELAY_WARNING = "If there is a new version, everyone is disconnected for a minute or two and calls end."
    const val UPDATE = "Update"
    fun relayVersion(version: String?) = if (version == null) "Relay" else "Relay $version"
    const val CHECKING_FOR_RELAY_UPDATE = "Checking for a relay update…"
    fun relayUpToDate(version: String) = "The relay is up to date ($version)"
    const val RELAY_RESTARTING = "The relay is restarting…"
    fun relayUpdated(version: String) = "Relay updated to $version"
    const val RELAY_UPDATE_FAILED = "Couldn't update the relay. Check Watchtower on your relay host."
    const val RELAY_NOT_BACK = "The relay hasn't come back yet. Check your relay host."
    /** The relay didn't take the request. */
    fun relayUpdateRefused(e: RelayException) = when (e.kind) {
        RelayErrorKind.NETWORK -> "Can't reach the relay. Check your connection."
        RelayErrorKind.RATE_LIMITED -> "Too many attempts. Try again later."
        else -> RELAY_UPDATE_FAILED
    }
    /** Phone only: Android refused an APK signed with another key; trying again can't help. */
    const val UPDATE_SIGNED_DIFFERENTLY = "Update failed: the update is signed differently. Reinstall once from the release page."
    /** Phone only: the app may not install packages yet; the system's setting for it has just been opened. */
    const val ALLOW_INSTALLS = "Allow Mjolnir to install updates, then tap Install again."

    // ---- Accounts ----
    const val WELCOME = "Welcome to Mjolnir"
    const val CREATE_ACCOUNT = "Create account"
    const val SIGN_IN = "Sign in"
    const val USERNAME = "Username"
    const val DISPLAY_NAME_OPTIONAL = "Display name (optional)"
    const val PIN = "PIN"
    const val CONFIRM_PIN = "Confirm PIN"
    const val NEW_PIN = "New PIN"
    const val CURRENT_PIN = "Current PIN"
    const val CHANGE_PIN = "Change PIN"
    const val MY_DEVICES = "My devices"
    const val SIGN_OUT = "Sign out"
    const val SIGN_OUT_OF_THIS_DEVICE = "Sign out of this device"
    const val THIS_DEVICE = "This device"
    const val RESET_PIN = "Reset PIN…"
    /** The confirm button of the Reset PIN… dialog. */
    const val RESET_PIN_CONFIRM = "Reset PIN"
    /** The Settings section of the signed-in account (the PC shows section labels in capitals). */
    const val ACCOUNT = "Account"
    const val DISPLAY_NAME = "Display name"
    const val SAVE_NAME = "Save name"
    /** The display name was saved. */
    const val SAVED = "Saved"
    /** Change PIN worked. */
    const val PIN_CHANGED = "PIN changed"
    const val SAVE = "Save"
    /** Welcome's link to the relay address dialog, and that dialog's title. */
    const val CHANGE_RELAY = "Change…"
    const val RELAY_ADDRESS = "Relay address"
    /** Welcome's relay line. */
    fun relayLine(url: String) = "Relay: ${url.ifBlank { "not set" }}"
    /** The two PINs typed at Create account or Change PIN differ. */
    const val PIN_MISMATCH = "The PINs don't match"
    /** Under the My devices list. */
    const val MY_DEVICES_HINT = "Sign in with your account on another device to add it here."
    /** The banner of an app in device mode whose relay now reports accounts. */
    const val ACCOUNTS_AVAILABLE = "Your relay now supports accounts. Create one or sign in to keep your servers and chats."

    /** Change PIN after an admin's reset ([app.mjolnir.protocol.Account.pinResetBy]). */
    fun pinResetBy(admin: String) = "Your PIN was reset by $admin. Choose a new PIN to continue."
    /** The confirmation of a server admin's Reset PIN… for member [name]. */
    fun resetPinConfirm(name: String) = "Reset $name's PIN? They'll be signed out everywhere and told you did it."
    /** A space's pin_reset notice ([app.mjolnir.protocol.SpaceNotice]). */
    fun pinResetNotice(admin: String, person: String) = "$admin reset $person's PIN"
    /** [app.mjolnir.protocol.RelayEvent.LinkRemoved]: a link from before accounts went. */
    fun linkRemoved(name: String) = "Your link with $name was removed. Share a server to send to each other."

    // ---- Chats ----
    const val APPROVE = "Approve"
    const val DENY = "Deny"
    const val JOIN = "Join"
    const val DECLINE = "Decline"
    const val NEW_CHAT_PC = "New chat…"
    const val NEW_CHAT_PHONE = "New chat"
    /** A server with no chats yet: where [newChat] (*New chat…* on the PC, *New chat* on the phone) is. */
    fun noChatsYet(newChat: String) = "No chats yet. Start one with $newChat in the server menu."
    /** The PC's conversation pane while no chat is open. */
    const val CHOOSE_A_CHAT = "Choose a chat"
    const val INVITE = "Invite…"
    const val MAKE_OWNER = "Make owner"
    const val RENAME_CHAT = "Rename chat"
    const val LEAVE_CHAT = "Leave chat"
    const val DELETE_CHAT = "Delete chat"
    const val CHANNELS = "Channels"
    const val PRIVATE_CHATS = "Private chats"
    // A server holds text channels and voice channels only (no private chats): its menus and settings name them so.
    const val TEXT_CHANNEL = "Text channel"
    const val VOICE_CHANNEL = "Voice channel"
    const val NEW_TEXT_CHANNEL = "New text channel"
    /** The server's *New channel* dialog: [TEXT_CHANNEL] or [VOICE_CHANNEL], and a name. */
    const val NEW_CHANNEL = "New channel"
    const val CHANNEL_NAME = "Channel name"
    const val TEXT_CHANNEL_NAME = "Text channel name"
    /** A server with no channels yet; [canCreate]: this person has *New text channel* in its menu. */
    fun noChannelsYet(canCreate: Boolean) = if (canCreate) "No channels yet. Start one with $NEW_TEXT_CHANNEL in the server menu." else "No channels yet."
    /** An older relay's space (no servers yet): *Chat* (private) or [TEXT_CHANNEL] in its *New chat* dialog. */
    const val CHAT_CHOICE = "Chat"
    const val MUTE = "Mute"
    const val UNMUTE = "Unmute"
    const val MUTED = "Muted"
    const val ONLINE = "Online"
    const val AWAY = "Away"
    const val OFFLINE = "Offline"
    const val NOT_FOR_OPEN_CHANNELS = "Open channels can't be joined or left — everyone in the server is in them."
    const val EDITED = "(edited)"
    const val MESSAGE_DELETED = "Message deleted"
    const val DELETED_BY_ADMIN = "Deleted by the server admin"
    const val DELETED_BY_MODERATOR = "Deleted by a moderator"

    /** What a deleted message reads as: by its author, by the space admin, or by a moderator (Ruling R-SR4). */
    fun deletedLabel(m: app.mjolnir.protocol.ChatMessage): String = when {
        m.deletedByAdmin -> DELETED_BY_ADMIN
        m.deletedByModerator -> DELETED_BY_MODERATOR
        else -> MESSAGE_DELETED
    }
    const val REMOVED_BY_ADMIN = "Removed by the server admin"
    const val ADMIN_VIEW = "admin view"
    const val COPY_LINK = "Copy link"
    const val COPY = "Copy"
    /** What a copy button reads for a moment after a tap. */
    const val COPIED = "Copied"
    const val SHARE = "Share…"
    const val EDIT = "Edit"
    const val DELETE = "Delete"
    const val INFO = "Info"
    const val READ = "Read"
    const val SEEN = "Seen"
    const val NOBODY_YET = "Nobody yet"
    const val DOWNLOAD = "Download"
    const val DISMISS = "Dismiss"
    /** On a send still uploading (stops it and drops what it had not posted), and on dialogs and forms. */
    const val CANCEL = "Cancel"
    /** The PC's video bubble when JavaFX can't decode the video (HEVC, WebM…), with [OPEN_IN_PLAYER]. */
    const val CANT_PLAY_VIDEO = "Can't play this video here"
    const val OPEN_IN_PLAYER = "Open in player"
    /** A video that can't be fetched (deleted, or this device lost access). */
    const val VIDEO_UNAVAILABLE = "Video unavailable"
    /** Under [VIDEO_UNAVAILABLE]: on the phone tries the stream again from where it stopped; on the PC fetches it again. */
    const val RETRY = "Retry"
    /** The phone's chat-sending notification channel, and its title when no send is going any more. */
    const val SENDING_TO_CHATS = "Sending to chats"

    /** The owner's approval prompt: "Sam wants to add Ann". */
    fun inviteApproval(inviter: String, name: String) = "$inviter wants to add $name"
    fun invitedTo(chat: String) = "You're invited to $chat"
    /** The composer's placeholder. */
    fun messageChat(chat: String) = "Message $chat"
    fun chatNotification(name: String, chat: String, text: String) = "$name in $chat: $text"
    fun mentionNotification(name: String, chat: String, text: String) = "$name mentioned you in $chat: $text"

    /** What a photo, GIF, video or file stands for in a notification and the chat list. */
    fun mediaLabel(kind: AttachmentKind): String = when (kind) {
        AttachmentKind.IMAGE -> "Photo"
        AttachmentKind.GIF -> "GIF"
        AttachmentKind.VIDEO -> "Video"
        AttachmentKind.FILE -> "File"
    }

    /**
     * A message in a notification or the chat list: its text, else the label of its first attachment ("Photo"); a video
     * with a known length adds it ("Video · 0:42").
     */
    fun messagePreview(m: ChatMessage): String =
        m.text?.takeIf { it.isNotBlank() } ?: m.attachments.firstOrNull()?.let { a ->
            val length = if (a.kind == AttachmentKind.VIDEO) validDurationMs(a.durationMs) else null
            if (length != null) "${mediaLabel(a.kind)} · ${duration(length)}" else mediaLabel(a.kind)
        } ?: m.text.orEmpty()

    /** A video's length or position: "0:42", "12:05", "1:02:03" (whole seconds, rounded down; negative counts as 0). */
    fun duration(ms: Long): String {
        val total = ms.coerceAtLeast(0) / 1000
        val h = total / 3600; val m = total / 60 % 60; val sec = total % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, sec) else String.format(Locale.US, "%d:%02d", m, sec)
    }

    /** A playing video's time text: "0:16 / 0:42", "1:02:03 / 1:10:00". */
    fun videoTime(positionMs: Long, durationMs: Long): String = "${duration(positionMs)} / ${duration(durationMs)}"

    /** A file bubble's detail line: "report.pdf · 2 MB". */
    fun attachmentDetail(name: String, bytes: Long) = "$name · ${size(bytes)}"
    /** Where a PC download went: "Saved to {the save folder}". */
    fun savedTo(folder: String) = "Saved to $folder"
    /** A file bubble's second line, under its name (ruling CM-R4): "File · 220 KB", "Video · 18 MB". */
    fun fileBubbleDetail(kind: AttachmentKind, bytes: Long) = "${mediaLabel(kind)} · ${size(bytes)}"
    /** A folder bubble's detail line: "Folder · 12 files · 3 MB". */
    fun folderDetail(files: Int, bytes: Long) = "Folder · ${files(files)} · ${size(bytes)}"

    /** A file of a chat send the relay refused as too large; the rest of the send goes on without it (ruling CM-R7). */
    fun tooBigForRelay(name: String) = tooBigForRelay(listOf(name))
    fun tooBigForRelay(names: List<String>) =
        if (names.size == 1) "${names[0]} is too big for the relay" else "${names.joinToString(", ")} are too big for the relay"

    /** Why a send with attachments failed for good, as the failed bubble shows it. */
    fun mediaNotSent(e: RelayException): String {
        if (e.kind == RelayErrorKind.APP_OUTDATED) return APP_OUTDATED
        if (e.kind == RelayErrorKind.RELAY_OUTDATED) return RELAY_OUTDATED
        val reason = e.userMessage?.replaceFirstChar(Char::lowercaseChar) ?: when {
            e.kind == RelayErrorKind.TOO_LARGE -> "a file is too big for the relay"
            e.kind == RelayErrorKind.STORAGE_FULL -> failureReason(e.kind, "")
            e.kind == RelayErrorKind.UNAUTHORIZED -> failureReason(e.kind, "")
            e.message == "invalid_files" -> "a file expired on the relay"
            e.message == "not_member" -> "you're no longer in this chat"
            e.message == NOT_FRIENDS_CODE -> ONLY_FRIENDS.replaceFirstChar(Char::lowercaseChar)
            e.kind == RelayErrorKind.NOT_FOUND -> "that chat is no longer there"
            e.needsRelayUpdate -> return RELAY_OUTDATED
            else -> "the relay had a problem"
        }
        return notSent(reason)
    }

    /** The line under your latest message: who has read and who has only seen it; empty while nobody has. */
    fun receiptLine(read: List<String>, seen: List<String>, everyone: Boolean): String = when {
        everyone -> "Read by everyone"
        read.isNotEmpty() && seen.isNotEmpty() -> "Read by ${read.joinToString(", ")} · Seen by ${seen.joinToString(", ")}"
        read.isNotEmpty() -> "Read by ${read.joinToString(", ")}"
        seen.isNotEmpty() -> "Seen by ${seen.joinToString(", ")}"
        else -> ""
    }

    /** A system entry as the centred line shows it; [nameOf] turns a device id into its shown name. */
    fun systemLine(event: ChatEvent, nameOf: (String) -> String): String = when (event) {
        is ChatEvent.MemberJoined -> "${nameOf(event.deviceId)} joined"
        is ChatEvent.MemberLeft -> "${nameOf(event.deviceId)} left"
        is ChatEvent.MemberRemoved ->
            if (event.byAdmin) "${nameOf(event.deviceId)} · $REMOVED_BY_ADMIN" else "${nameOf(event.deviceId)} was removed"
        is ChatEvent.OwnerChanged -> "${nameOf(event.deviceId)} is now the owner"
        is ChatEvent.Renamed -> "Renamed to ${event.name}"
        // Without the viewer, a call line reads as the callee sees it; [systemLine] of the message reads it per side.
        is ChatEvent.Call -> callLine(event, mine = false)
    }

    /**
     * [message]'s system line as [selfId] reads it: a call line per side ([callLine]: the caller, its author, reads
     * "No answer" where the callee reads "Missed call"), every other entry as [systemLine] of its event. Empty for a
     * message that is not a system entry.
     */
    fun systemLine(message: ChatMessage, selfId: String?, nameOf: (String) -> String): String {
        val event = message.event ?: return ""
        return if (event is ChatEvent.Call) callLine(event, mine = selfId != null && message.author.deviceId == selfId) else systemLine(event, nameOf)
    }

    /**
     * A call line: "Call ended · {m:ss}" for a call that was answered; otherwise "No answer" to the caller ([mine]) and
     * "Missed call" to the callee, whether nobody answered in time or the callee declined.
     */
    fun callLine(event: ChatEvent.Call, mine: Boolean): String = when (event.outcome) {
        CallOutcome.ENDED -> callEnded(event.durationMs ?: 0)
        CallOutcome.NO_ANSWER -> NO_ANSWER
        CallOutcome.MISSED, CallOutcome.DECLINED -> if (mine) NO_ANSWER else MISSED_CALL
    }

    const val MISSED_CALL = "Missed call"
    const val NO_ANSWER = "No answer"
    fun callEnded(durationMs: Long) = "Call ended · ${callDuration(durationMs)}"

    /** A call's length as `m:ss` (minutes not padded, so an hour reads 60:00). */
    fun callDuration(ms: Long): String {
        val s = ms.coerceAtLeast(0) / 1000
        return "${s / 60}:${(s % 60).toString().padStart(2, '0')}"
    }

    fun channelHint(space: String) = "Everyone in $space can see this channel."
    fun deleteChannelConfirm(name: String, space: String) = "Delete #$name? Everyone in $space loses its messages."

    /** An open channel's "Seen by" line: the names when [names] has at most 5, else their count. */
    fun seenBySummary(names: List<String>): String = if (names.size <= 5) names.joinToString(", ") else "Seen by ${names.size}"

    /** "Last seen ..." for a device last online at [lastSeenMs]; empty when that is unknown. */
    fun lastSeen(nowMs: Long, lastSeenMs: Long?, zone: ZoneId = ZoneId.systemDefault()): String {
        if (lastSeenMs == null) return ""
        val ago = (nowMs - lastSeenMs).coerceAtLeast(0)
        val minutes = ago / 60_000
        val hours = ago / 3_600_000
        return when {
            minutes < 1 -> "Last seen just now"
            minutes < 60 -> "Last seen ${minutes}m ago"
            hours < 24 -> "Last seen ${hours}h ago"
            hours < 48 -> "Last seen yesterday"
            else -> "Last seen " + DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH).withZone(zone).format(Instant.ofEpochMilli(lastSeenMs))
        }
    }

    /** A refused chat action as a sentence; the relay's code is the exception's message. */
    fun chatError(e: RelayException): String = when {
        e.kind == RelayErrorKind.APP_OUTDATED -> APP_OUTDATED
        e.kind == RelayErrorKind.RELAY_OUTDATED -> RELAY_OUTDATED
        e.message == "too_many_files" -> e.userMessage ?: "That folder has too many files (max 1000)."
        e.kind == RelayErrorKind.NETWORK -> "Can't reach the relay. Check your connection."
        e.kind == RelayErrorKind.RATE_LIMITED -> "Too many messages. Wait a moment."
        e.kind == RelayErrorKind.UNAUTHORIZED -> RESET
        e.message == "too_long" -> "That message is too long (4,000 characters at most)."
        e.message == "empty" -> "Write something first."
        e.message == "owner_must_transfer" -> "Make someone else the owner first."
        e.message == "already_invited" -> "Already invited."
        e.message == "already_member" -> "Already in this chat."
        e.message == "invalid_mention" -> "Only people in this chat can be mentioned."
        e.message == "deleted" -> "That message was deleted."
        e.message == "not_for_open_channels" -> NOT_FOR_OPEN_CHANNELS
        e.message in FRIEND_CODES -> friendError(e)
        e.kind == RelayErrorKind.NOT_FOUND -> "That chat is no longer there."
        e.needsRelayUpdate -> RELAY_OUTDATED
        else -> "Something went wrong. Try again."
    }

    fun failureReason(kind: RelayErrorKind, peerName: String): String = when (kind) {
        RelayErrorKind.NETWORK -> "no connection"
        RelayErrorKind.NOT_PAIRED -> "$peerName is no longer paired"
        RelayErrorKind.RATE_LIMITED -> "too many throws, wait a minute"
        RelayErrorKind.UNAUTHORIZED -> "this device was reset on the relay"
        RelayErrorKind.TOO_LARGE -> "a file is too big for the relay"
        RelayErrorKind.STORAGE_FULL -> "the relay is out of space"
        RelayErrorKind.RELAY_OUTDATED -> "the relay needs updating"
        RelayErrorKind.APP_OUTDATED -> "the relay needs a newer Mjolnir"
        else -> "the relay had a problem"
    }

    /** [failureReason] for a failed call: an error from a relay too old for this app says the relay needs updating. */
    fun failureReason(e: RelayException, peerName: String): String = relayUpdateReason(e) ?: failureReason(e.kind, peerName)

    /** Kinds whose [failureReason] is specific whatever the relay's age: exactly those with a branch of their own there. */
    internal val SPECIFIC_FAILURE_KINDS = setOf(
        RelayErrorKind.NETWORK, RelayErrorKind.NOT_PAIRED, RelayErrorKind.RATE_LIMITED,
        RelayErrorKind.UNAUTHORIZED, RelayErrorKind.TOO_LARGE, RelayErrorKind.STORAGE_FULL,
        RelayErrorKind.RELAY_OUTDATED, RelayErrorKind.APP_OUTDATED,
    )

    /**
     * "the relay needs updating" when [e] needs a newer relay and its kind has no specific [failureReason]
     * (e.g. INVALID or SERVER from an older relay); else null.
     */
    fun relayUpdateReason(e: RelayException): String? =
        if (e.needsRelayUpdate && e.kind !in SPECIFIC_FAILURE_KINDS) failureReason(RelayErrorKind.RELAY_OUTDATED, "") else null

    // ---- Friends, DMs and calls (protocol 4) ----
    const val FRIENDS = "Friends"
    const val ALL = "All"
    const val PENDING = "Pending"
    const val ADD_FRIEND = "Add Friend"
    const val ADD_A_FRIEND_BY_USERNAME = "Add a friend by username"
    const val SEND_REQUEST = "Send request"
    const val WANTS_TO_BE_FRIENDS = "Wants to be friends"
    /** An incoming request as a line: "Ann wants to be friends". */
    fun wantsToBeFriends(name: String) = "$name wants to be friends"
    const val FRIEND_REQUEST_SENT = "Friend request sent"
    /** Unknown username, a person who blocked you, yourself, or someone at their limit: one copy for all (blocks never show). */
    const val NO_SUCH_USER = "No one with that username accepts friend requests"
    const val ONLY_FRIENDS = "You can only message friends"
    const val ALREADY_FRIENDS = "You're already friends."
    const val GROUP_FULL = "A group DM holds at most 10 people."
    const val TOO_FEW_PEOPLE = "Pick at least two friends for a group DM."
    const val TOO_MANY_FRIENDS = "You can have at most 500 friends."
    const val TOO_MANY_REQUESTS = "You have 100 friend requests waiting. Cancel some first."
    const val TOO_MANY_FRIEND_REQUESTS = "Too many friend requests. Try again later."
    const val YOU_BLOCKED_THEM = "You blocked them. Unblock them first."
    const val CALL_OVER = "That call is over."
    const val MESSAGE = "Message"
    const val CALL = "Call"
    const val START_CALL = "Start call"
    const val ACCEPT = "Accept"
    const val HANG_UP = "Hang up"
    const val UNFRIEND = "Unfriend"
    const val BLOCK = "Block"
    const val UNBLOCK = "Unblock"
    const val PRIVACY = "Privacy"
    const val BLOCKED = "Blocked"
    const val NOBODY_BLOCKED = "You haven't blocked anyone."
    const val NO_FRIENDS_ONLINE = "No friends online right now."
    const val NO_FRIENDS_YET = "No friends yet. Add one by username."
    const val NO_PENDING_REQUESTS = "No pending friend requests."
    const val DIRECT_MESSAGES = "Direct messages"
    const val DIRECT_MESSAGE = "Direct message"
    const val NEW_DM = "New DM"
    const val NEW_GROUP_DM = "New group DM"
    const val ADD_PEOPLE = "Add people"
    /** Under *Add people* in a DM: adding someone makes it a group DM, keeping its messages. */
    const val ADD_PEOPLE_TO_DM_NOTE = "This DM becomes a group DM, with its messages and files. A new DM with them starts fresh."
    const val GROUP_NAME_OPTIONAL = "Group name (optional)"
    const val NO_FRIENDS_TO_MESSAGE = "Add friends first: DMs and group DMs are between friends."
    fun unfriendConfirm(name: String) = "Unfriend $name?"
    fun blockConfirm(name: String) = "Block $name? They won't be able to message, call or friend you."
    /** The caller's state while the other person's devices ring. */
    fun calling(name: String) = "Calling $name…"
    /** The ringing card and its notification. */
    fun isCalling(name: String) = "$name is calling"
    const val CALL_IN_PROGRESS_JOIN = "Call in progress · Join"
    /** A group DM's call started (a notification, no ringing): "{group}: Call in progress · Join". */
    fun groupCallNotification(group: String) = "$group: $CALL_IN_PROGRESS_JOIN"
    /** A DM's notification: the chat is the person, so it is named once. */
    fun dmNotification(name: String, text: String) = "$name: $text"

    /** The relay's code of a refusal between non-friends (and of a send to or from someone blocked). */
    const val NOT_FRIENDS_CODE = "not_friends"
    internal val FRIEND_CODES = setOf(
        "no_such_user", "already_friends", NOT_FRIENDS_CODE, "group_full", "too_few_people", "too_many_friends", "too_many_requests", "blocked", "no_call",
    )

    /** A refused friends, DM or call action as a sentence; the relay's code is the exception's message. */
    fun friendError(e: RelayException): String = when {
        e.kind == RelayErrorKind.APP_OUTDATED -> APP_OUTDATED
        e.kind == RelayErrorKind.RELAY_OUTDATED -> RELAY_OUTDATED
        e.kind == RelayErrorKind.NETWORK -> "Can't reach the relay. Check your connection."
        e.message == "no_such_user" -> NO_SUCH_USER
        e.message == "already_friends" -> ALREADY_FRIENDS
        e.message == NOT_FRIENDS_CODE -> ONLY_FRIENDS
        e.message == "group_full" -> GROUP_FULL
        e.message == "too_few_people" -> TOO_FEW_PEOPLE
        e.message == "too_many_friends" -> TOO_MANY_FRIENDS
        e.message == "too_many_requests" -> TOO_MANY_REQUESTS
        e.message == "blocked" -> YOU_BLOCKED_THEM
        e.message == "no_call" -> CALL_OVER
        e.message == "already_member" -> "Already in this group."
        e.message == "invalid_name" -> "That name isn't allowed."
        e.kind == RelayErrorKind.RATE_LIMITED -> TOO_MANY_FRIEND_REQUESTS
        e.kind == RelayErrorKind.UNAUTHORIZED -> RESET
        e.kind == RelayErrorKind.NOT_FOUND -> "That's no longer there."
        e.needsRelayUpdate -> RELAY_OUTDATED
        else -> "Something went wrong. Try again."
    }

    // ---- Voice ([MUTE] and [UNMUTE] above serve voice too) ----
    const val VOICE = "Voice"
    const val JOIN_VOICE = "Join voice"
    const val LEAVE_VOICE = "Leave"
    const val PUSH_TO_TALK = "Push to talk"
    const val OPEN_MIC = "Open mic"
    const val HOLD_TO_TALK = "Hold ` to talk"
    const val NEW_VOICE_CHANNEL = "New voice channel"
    const val VOICE_CHANNEL_NAME = "Voice channel name"
    const val RECONNECTING = "Reconnecting…"
    const val USE_HEADPHONES = "Use headphones to avoid echo"
    const val MIC_PERMISSION = "Mjolnir needs the microphone for voice rooms."
    const val OPEN_SETTINGS = "Open settings"
    /** A voice session that could not open the microphone or speaker (no device, or another app has it). */
    const val VOICE_AUDIO_ERROR = "Can't use the microphone or speaker."

    fun inVoice(room: String) = "In voice: $room"
    /** The title of the phone's ongoing voice notification. */
    fun voiceNotificationTitle(room: String) = "Mjolnir voice — $room"
    fun deleteVoiceRoomConfirm(room: String) = "Delete $room? Anyone in it is disconnected."
    /** An unknown limit ([max] ≤ 0) reads as the relay's default of 8; an unknown count as the limit. Never "0/0". */
    fun voiceFull(room: String, n: Int, max: Int): String {
        val limit = if (max > 0) max else DEFAULT_VOICE_MAX
        return "$room is full (${if (n > 0) n else limit}/$limit)"
    }
    private const val DEFAULT_VOICE_MAX = 8

    /**
     * Why a voice session in [room] ended, from [VoiceState.Ended]'s reason, or null when there is nothing to say (the
     * user left). For `room_full`, [n] and [max] are the room's count and limit (unknown: 0; see [voiceFull]).
     * A relay that refused the voice socket itself says so with the app-wide copy.
     */
    fun voiceEnded(reason: String?, room: String, n: Int = 0, max: Int = 0): String? = when (reason) {
        VOICE_RELAY_OUTDATED -> RELAY_OUTDATED
        VOICE_APP_OUTDATED -> APP_OUTDATED
        "connection_lost" -> "You left $room (connection lost)"
        "room_full" -> voiceFull(room, n, max)
        "room_deleted" -> "$room was deleted"
        "removed" -> "You were removed from $room"
        "replaced" -> "You joined $room somewhere else"
        "moved" -> "Moved to your other device"
        "not_found" -> "$room is gone"
        "audio_error" -> VOICE_AUDIO_ERROR
        else -> null
    }


    // ---- Servers (protocol 3): invites, categories, roles, members, presence ----
    const val INVITE_EXPIRED = "This invite has expired"
    /** The invite page's title (the relay serves it; here for the apps' preview of a link). */
    fun joinServerTitle(server: String) = "Join $server in Mjolnir"
    /** The title of the dialog that makes an invite link. */
    fun invitePeople(server: String) = "Invite people to $server"
    const val EXPIRE_AFTER = "Expire after"
    const val MAX_USES = "Max uses"
    const val REVOKE = "Revoke"
    const val CREATE_LINK = "Create link"
    const val JOIN_A_SERVER = "Join a server"
    const val INVITE_LINK_OR_CODE = "Invite link or code"
    /** Typed text that names no invite (not 8 letters and digits, nor a link to `/i/{code}`). */
    const val NOT_AN_INVITE = "That's not an invite link or code."
    fun joinedServer(server: String) = "Joined $server"
    const val NO_INVITES = "No active invite links"
    /** An invite's uses: "3/10", or "3" when unlimited. */
    fun inviteUses(uses: Int, max: Int?) = if (max == null) "$uses" else "$uses/$max"
    /** An expiry choice: 30 min, 1 h, 6 h, 1 day, 7 days, Never (null). */
    fun expiryLabel(minutes: Int?): String = when {
        minutes == null -> "Never"
        minutes < 60 -> "$minutes min"
        minutes < 1440 -> "${minutes / 60} h"
        minutes == 1440 -> "1 day"
        else -> "${minutes / 1440} days"
    }
    /** A max-uses choice: the number, or Unlimited (null). */
    fun maxUsesLabel(n: Int?): String = n?.toString() ?: "Unlimited"
    /** An invite's time left: "45m left", "5h left", "6d left", or "Never expires". */
    fun inviteTimeLeft(nowMs: Long, expiresAtMs: Long?): String {
        if (expiresAtMs == null) return "Never expires"
        val left = (expiresAtMs - nowMs).coerceAtLeast(0)
        val minutes = (left + 59_999) / 60_000
        return when {
            minutes < 60 -> "${minutes}m left"
            minutes < 48 * 60 -> "${minutes / 60}h left"
            else -> "${minutes / 1440}d left"
        }
    }
    /** Who made an invite, in the Invites list. */
    fun inviteBy(name: String) = "by $name"

    const val SERVER_SETTINGS = "Server settings"
    const val CATEGORIES = "Categories"
    const val ROLES = "Roles"
    const val INVITES = "Invites"
    const val MEMBERS = "Members"
    const val NEW_CATEGORY = "New category"
    const val CATEGORY_NAME = "Category name"
    const val RENAME = "Rename"
    const val MOVE_UP = "Move up"
    const val MOVE_DOWN = "Move down"
    const val MOVE_TO = "Move to"
    const val LOCK = "Lock…"
    const val UNLOCK = "Unlock"
    /** The lock dialog's title: who may see the item. */
    const val WHO_CAN_SEE = "Who can see this"
    const val NEW_ROLE = "New role"
    const val ROLE_NAME = "Role name"
    const val COLOUR = "Colour"
    const val SHOW_SEPARATELY = "Show separately in the member list"
    const val PERMISSIONS = "Permissions"
    const val KICK = "Kick"
    fun permissionLabel(p: app.mjolnir.protocol.Permission): String = when (p) {
        app.mjolnir.protocol.Permission.MANAGE_CHANNELS -> "Manage channels"
        app.mjolnir.protocol.Permission.MANAGE_ROLES -> "Manage roles"
        app.mjolnir.protocol.Permission.CREATE_INVITES -> "Create invites"
        app.mjolnir.protocol.Permission.KICK_MEMBERS -> "Kick members"
        app.mjolnir.protocol.Permission.DELETE_MESSAGES -> "Delete others' messages"
    }
    fun deleteCategoryConfirm(name: String) = "Delete the category $name?"
    fun deleteRoleConfirm(name: String) = "Delete the role $name? Everyone loses it."
    fun kickConfirm(name: String, server: String) = "Kick $name from $server?"

    /** The note of a locked item: who may see it. */
    fun lockedTo(names: String) = "Only $names can see this channel."
    /** The member list's title. */
    fun membersOnline(n: Int) = "Members · $n online"
    /** A member list heading: `ADMIN — 1`, `ONLINE — 3`. */
    fun memberGroup(name: String, n: Int) = "${name.uppercase(Locale.ROOT)} — $n"
    const val ONLINE_GROUP = "Online"
    const val OFFLINE_GROUP = "Offline"
    /** An away member's line: "Away · active 12m ago" (hours past an hour, days past a day); "Away" while the time is unknown. */
    fun away(nowMs: Long, activeAtMs: Long?): String {
        if (activeAtMs == null) return AWAY
        val ago = (nowMs - activeAtMs).coerceAtLeast(0)
        val minutes = ago / 60_000
        return when {
            minutes < 1 -> "Away · active just now"
            minutes < 60 -> "Away · active ${minutes}m ago"
            minutes < 24 * 60 -> "Away · active ${minutes / 60}h ago"
            else -> "Away · active ${minutes / 1440}d ago"
        }
    }

    // The channel column's right-click (phone: long-press) menu; New channel opens one dialog with Text | Voice channel.
    const val PIN_TO_TOP = "Pin to top"
    const val UNPIN = "Unpin"
    /** The heading of the pinned channels at the top of a server's channel list. */
    const val PINNED = "Pinned"
    const val EDIT_CHANNEL = "Edit channel"
    const val EDIT_CATEGORY = "Edit category"
    const val DELETE_CATEGORY = "Delete category"
    /** The Edit channel dialog's category picker. */
    const val CATEGORY = "Category"
    /** The menu's accessible name (its button on a row, for keyboard and screen readers). */
    const val CHANNEL_OPTIONS = "Channel options"
    const val TOO_MANY_PINS = "You can pin up to ${app.mjolnir.protocol.Limits.MAX_PINS_PER_SPACE} channels in a server."

    const val CATEGORY_NOT_EMPTY = "Move or delete this category's text and voice channels first."
    const val TOO_MANY_ROLES = "A server can have at most 25 roles."
    const val TOO_MANY_INVITES = "A server can have at most 50 active invite links. Revoke one first."
    const val MISSING_PERMISSION = "You don't have permission to do that."
    const val HIERARCHY = "You can only manage roles and people below your highest role."

    /**
     * A refused server action (categories, roles, invites, joining, kicking) as a sentence; the relay's code is the
     * exception's message.
     */
    fun serverError(e: RelayException): String = when {
        e.kind == RelayErrorKind.APP_OUTDATED -> APP_OUTDATED
        e.kind == RelayErrorKind.RELAY_OUTDATED -> RELAY_OUTDATED
        e.kind == RelayErrorKind.NETWORK -> "Can't reach the relay. Check your connection."
        e.message == INVITE_EXPIRED_CODE -> INVITE_EXPIRED
        e.message == NOT_AN_INVITE_CODE -> NOT_AN_INVITE
        e.message == "category_not_empty" -> CATEGORY_NOT_EMPTY
        e.message == "too_many_pins" -> TOO_MANY_PINS
        e.message == "too_many_roles" -> TOO_MANY_ROLES
        e.message == "too_many_invites" -> TOO_MANY_INVITES
        e.message == "missing_permission" -> MISSING_PERMISSION
        e.message == "hierarchy" -> HIERARCHY
        e.message == "built_in" -> "Built-in roles can't be changed that way."
        e.message == "invalid_name" -> "That name isn't allowed."
        e.message == "invalid_color" -> "Pick one of the colours."
        e.message == "invalid_role" || e.message == "invalid_category" || e.message == "not_in_space" -> "That's no longer in this server."
        e.message == "bad_order" -> "The list changed. Try again."
        e.message == "no_access" -> "They can't see this channel."
        e.message == "guest" -> "Guests can't join servers."
        e.kind == RelayErrorKind.RATE_LIMITED -> "Too many attempts. Try again later."
        e.kind == RelayErrorKind.UNAUTHORIZED -> RESET
        spaceErrorCopy(e) != null -> spaceErrorCopy(e)!!
        e.kind == RelayErrorKind.NOT_FOUND -> "That's no longer there."
        else -> "Something went wrong. Try again."
    }

    // ---- Voice clarity ([VOICE] above heads the settings card) ----
    const val NOISE_REMOVAL = "Noise removal"
    const val ECHO_REDUCTION = "Echo reduction"
    const val AUTO = "Auto"
    const val STRENGTH = "Strength"
    const val MICROPHONE = "Microphone"
    const val SPEAKER = "Speaker"
    /** The first entry of the PC's device lists. */
    const val WINDOWS_DEFAULT = "Windows default"
    const val TEST_MICROPHONE = "Test microphone"
    const val YOUR_MICROPHONE = "Your microphone"
    const val WHAT_OTHERS_HEAR = "What others hear"
    /** The link from the voice panel to the settings. */
    const val VOICE_SETTINGS = "Voice settings"
    /** Where the strength slider was, while noise removal is paused for the call. */
    const val PAUSED_FOR_THIS_CALL = "Paused for this call"
    /** The hint under the PC's Microphone list. */
    const val USING_NVIDIA_BROADCAST = "Using NVIDIA Broadcast or Krisp? Pick it here, and you can turn Mjolnir's noise removal off."
    /** The notice when the device couldn't keep up and noise removal stopped for the rest of the call. */
    const val NOISE_REMOVAL_PAUSED = "Noise removal paused to keep your audio smooth."

    /** What Auto chose for noise removal, e.g. "Auto · 60%". */
    fun autoPercent(n: Int) = "Auto · $n%"
    /** What Auto chose for echo reduction, e.g. "Auto · 12 dB". */
    fun autoDb(n: Int) = "Auto · $n dB"
    /** Said once when the saved microphone or speaker [name] has gone (a headset unplugged, say). */
    fun deviceUnavailable(name: String) = "$name isn't available — using the Windows default."
    /** Said when a call couldn't move to the chosen device [name] (null: the Windows default, or more than one device) and stays on its previous devices. */
    fun deviceSwitchFailed(name: String?) =
        if (name == null) "Couldn't switch devices — still using your previous ones." else "Couldn't switch to $name — still using your previous one."

    // ---- The layout (stage 3): the rail, the server view, Home, the user panel ----
    /** The rail's Home button. */
    const val HOME_RAIL = "Home: friends and messages"
    /** The rail's "+". */
    const val ADD_OR_JOIN_A_SERVER = "Add or join a server"
    /** The rail's paper plane: today's Send, Received, Devices and Guest room. */
    const val SEND_TO_MY_DEVICES = "Send to my devices"
    /** A server on the rail, with its unread count when it has one. */
    fun railServer(name: String, unread: Int) = if (unread > 0) "$name, $unread unread" else name
    const val CREATE_A_SERVER = "Create a server"
    const val SERVER_NAME = "Server name"
    const val NEW_SERVER = "New server"
    const val RENAME_SERVER = "Rename server"
    const val DELETE_SERVER = "Delete server"
    const val LEAVE_SERVER = "Leave server"
    const val TAKE_OVER_AS_ADMIN = "Take over as admin"
    const val MAKE_ADMIN = "Make admin"
    const val REMOVE = "Remove"
    const val INVITE_PEOPLE = "Invite people"
    const val SERVER_MENU = "Server menu"
    fun deleteServerConfirm(server: String) = "Delete $server?"
    fun leaveServerConfirm(server: String) = "Leave $server?"
    fun takeOverConfirm(server: String) = "Take over $server?"
    fun makeAdminConfirm(name: String, server: String) = "Make $name admin of $server?"
    fun removeConfirm(name: String, server: String) = "Remove $name from $server?"
    /** The "+" by a category heading. */
    fun addChannelTo(category: String) = "Add a channel to $category"
    /** A voice room's count beside its name, "3/8". */
    fun voiceCount(n: Int, max: Int) = "$n/${if (max > 0) max else 8}"
    /** "Lounge · Home Test": a voice room and its server. */
    fun roomInServer(room: String, server: String) = "$room · $server"
    const val VOICE_CONNECTED = "Voice connected"
    const val LEAVE_VOICE_CALL = "Leave voice"
    const val MUTE_MICROPHONE = "Mute microphone"
    const val UNMUTE_MICROPHONE = "Unmute microphone"
    const val DEAFEN = "Deafen"
    const val UNDEAFEN = "Undeafen"
    const val SETTINGS = "Settings"
    const val CLOSE_SETTINGS = "Close settings"
    const val HIDE_MEMBER_LIST = "Hide member list"
    const val SHOW_MEMBER_LIST = "Show member list"
    const val UNREAD = "Unread"
    /** The DM list's search: finds a DM or group DM, or starts a DM with a matching friend. */
    const val FIND_OR_START_CONVERSATION = "Find or start a conversation"
    /** The "+" by DIRECT MESSAGES: New DM or New group DM. */
    const val NEW_MESSAGE = "New message"
    /** Messages with no DMs yet: where *New message* is. */
    const val NO_DMS_YET = "No messages yet. Start one with $NEW_MESSAGE."
    const val ACTIVE_NOW = "Active now"
    const val ACTIVE_NOW_HINT = "Friends in voice show here, so you can hop in."
    const val ADD_FRIEND_PLACEHOLDER = "e.g. Sam"
    const val NO_CONVERSATIONS_FOUND = "Nothing matches"
    const val NO_SERVERS_YET = "You're not in a server yet. Create one or join one with an invite."
    const val PRIVATE_CHAT = "Private chat"
    const val ADMIN_VIEW_JOIN = "You see this chat as the server admin. Join to write in it."
    const val NO_SERVER_FOR_CHAT = "Chats live in a server. Create or join a server first."
    const val SERVER = "Server"
    fun nMembers(n: Int) = "$n ${if (n == 1) "member" else "members"}"
    /** A group DM row's second line in the DM list. */
    fun groupMembers(n: Int) = "$n ${if (n == 1) "Member" else "Members"}"
    fun acceptRequest(name: String) = "Accept $name's request"
    fun declineRequest(name: String) = "Decline $name's request"
    fun cancelRequest(name: String) = "Cancel the request to $name"
    fun messagePerson(name: String) = "Message $name"
    fun callPerson(name: String) = "Call $name"
    fun memberMenu(name: String) = "Member options: $name"
    /** The Send area's own heading. */
    const val SEND_AREA = "Send to my devices"
    /** Device mode or a relay below protocol 3: the old join-code flow. */
    const val JOIN_WITH_A_CODE = "Join with a code"
    const val CODE_FROM_THE_ADMIN = "Code from the admin"
    fun waitingForAdmin(name: String) = "Waiting for $name to accept…"
    /** A private chat's line in its settings. */
    fun privateChatNote(server: String) = "$server · private chat · only members and the server admin can see it"

    // ---- The phone's layout (stage 3): bottom navigation, Servers, Messages, Send, You, the voice screen ----
    const val SERVERS = "Servers"
    const val MESSAGES = "Messages"
    const val SEND = "Send"
    const val YOU = "You"
    /** Someone in a call this device has no name for yet. */
    const val SOMEONE = "Someone"
    const val RECEIVED = "Received"
    const val DEVICES = "Devices"
    const val GUEST_ROOM = "Guest room"
    const val ABOUT = "About"
    /** You's row with flick sensitivity and large files. */
    const val SEND_SETTINGS = "Send settings"
    const val FRIEND_REQUESTS = "Friend requests"
    const val ADD_A_FRIEND = "Add a friend"
    const val BACK = "Back"
    const val NO_MESSAGES_YET = "No messages yet"
    /** The Friend requests card's line: who asks (the first, and how many more). */
    fun friendRequestsLine(first: String, more: Int) = if (more <= 0) wantsToBeFriends(first) else "$first and $more more want to be friends"
    /** A DM's last line when it is this person's own message. */
    fun youSaid(text: String) = "You: $text"
    /** A DM row's corner after a missed call: "Missed call · 18:40". */
    fun missedCallAt(time: String) = "$MISSED_CALL · $time"
    /** The voice screen's back button: leaving the screen keeps the call. */
    fun backKeepsVoice(place: String) = "Back to $place, voice keeps going"
    /** The voice screen's invite button. */
    fun inviteTo(room: String) = "Invite to $room"
    /** Under the room's name on the voice screen: "Home Test · 3 of 8". */
    fun roomOccupancy(place: String, n: Int, max: Int) = "$place · $n of ${if (max > 0) max else 8}"
    const val SOUND = "Sound"
    const val CHANGE = "Change"
    const val HEADSET = "Headset"
    const val PHONE_EARPIECE = "Phone"
    /** Under the voice screen's buttons. */
    fun voiceModeHint(openMic: Boolean) = "${if (openMic) OPEN_MIC else PUSH_TO_TALK} · voice keeps going with the screen off"
    /** The open chat's tile on the voice screen ("Lounge chat"). */
    fun roomChat(room: String) = "$room chat"
    const val OPEN_CHAT = "Open chat"
    /** An invite code panel's countdown and its end. */
    fun expiresIn(time: String) = "Expires in $time"
    const val CODE_EXPIRED = "The code expired."
    const val GET_A_NEW_CODE = "Get a new code"
    /** A server member's row on an old relay: what the device is, and the admin mark. */
    fun deviceKindLine(kind: String, admin: Boolean) = if (admin) "$kind · admin" else kind
    /** Joined with the old code flow (device mode, or a relay below protocol 3). */
    const val JOINED_SEND_HINT = "You can now send to the devices in it."
}

/**
 * A refused account action as a sentence, from the relay's [code] (a [RelayException]'s message); `locked` reads
 * [retryAfterMinutes] (see [RelayException.retryAfterMinutes]).
 */
fun Messages.accountError(code: String, retryAfterMinutes: Int? = null): String = when (code) {
    "name_taken" -> "That name is taken"
    "invalid_name" -> "That name has characters that aren't allowed"
    "weak_pin" -> "Pick a less obvious PIN"
    "wrong_username_or_pin" -> "Wrong username or PIN"
    // Without the relay's minutes, no guessed number.
    "locked" -> if (retryAfterMinutes != null) "Too many tries. Try again in $retryAfterMinutes min." else "Too many attempts. Try again later."
    "rate_limited" -> "Too many attempts. Try again later."
    "update_required" -> APP_OUTDATED
    else -> "Something went wrong. Try again."
}

/** [accountError] of a refused account call; one that never reached the relay says so. */
fun Messages.accountError(e: RelayException): String = when (e.kind) {
    RelayErrorKind.NETWORK -> "Can't reach the relay. Check your connection."
    RelayErrorKind.APP_OUTDATED -> APP_OUTDATED
    RelayErrorKind.RELAY_OUTDATED -> RELAY_OUTDATED
    else -> accountError(e.message.orEmpty(), e.retryAfterMinutes)
}
