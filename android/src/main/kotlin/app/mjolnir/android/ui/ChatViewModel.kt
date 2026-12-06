package app.mjolnir.android.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mjolnir.client.ChatController
import app.mjolnir.client.Messages
import app.mjolnir.client.validDurationMs
import app.mjolnir.client.MentionPicks
import app.mjolnir.client.Presence
import app.mjolnir.client.capCodePoints
import app.mjolnir.client.chatDisplayName
import app.mjolnir.client.isDirect
import app.mjolnir.client.chatSections
import app.mjolnir.client.insertMention
import app.mjolnir.client.latestOwnMessage
import app.mjolnir.client.mentionSpans
import app.mjolnir.client.receiptLineFor
import app.mjolnir.client.Nicknames
import app.mjolnir.client.RelayApi
import app.mjolnir.client.RelayErrorKind
import app.mjolnir.client.RelayException
import app.mjolnir.protocol.ChatEvent
import app.mjolnir.protocol.ChatInvite
import app.mjolnir.protocol.ChatMessage
import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.InviteState
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.MessageReceipt
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.Receipt
import app.mjolnir.protocol.Space
import app.mjolnir.protocol.Category
import app.mjolnir.protocol.Permission
import app.mjolnir.protocol.VoiceRoom
import app.mjolnir.client.Permissions
import app.mjolnir.client.categoryTree
import app.mjolnir.client.lockedNote
import app.mjolnir.android.chat.ChatImport
import app.mjolnir.android.chat.ChatMediaSupport
import app.mjolnir.client.PendingSend
import app.mjolnir.client.ReceivedPath
import app.mjolnir.client.uniqueName
import app.mjolnir.protocol.Attachment
import app.mjolnir.protocol.AttachmentKind
import app.mjolnir.protocol.FileRef
import app.mjolnir.protocol.safeFileName
import app.mjolnir.protocol.safeRelativePath
import app.mjolnir.protocol.topFolder
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** One line of the chat list. */
data class ChatRow(
    val chat: ChatSummary, val unread: Int, val preview: String, val lastAtEpochMs: Long?, val mention: Boolean = false,
    /** What the row is called: `# name` for a channel, the other person for a DM, the name or members for a group DM. */
    val title: String = chatTitle(chat),
)

/** The chats of one space: its open channels by name, then its private chats, most recently active first. */
data class ChatGroup(val spaceName: String, val channels: List<ChatRow>, val privateChats: List<ChatRow>, val spaceId: String = "")

/** The chat list: approvals this phone owes as an owner on top, invitations to join below. */
data class ChatListUi(
    val groups: List<ChatGroup> = emptyList(),
    val approvals: List<ChatInvite> = emptyList(),
    val invitations: List<ChatInvite> = emptyList(),
    /**
     * On a relay with servers: each space that has categories, by id. Its part of the list is [serverItems] (category
     * headings with their channels and voice rooms) instead of the Channels / Private chats sections.
     */
    val servers: Map<String, Space> = emptyMap(),
    /** The categories collapsed on this phone, by id. */
    val collapsed: Set<String> = emptySet(),
    /** The [servers] this person may make channels and voice rooms in (Manage channels, Ruling R-SR1), by id. */
    val canCreateIn: Set<String> = emptySet(),
    /** On a relay with friends: DMs and group DMs (in no space), most recently active first. */
    val direct: List<ChatRow> = emptyList(),
    /** On a relay with friends: the Friends button, New DM and the Direct messages section show. */
    val friends: Boolean = false,
    /** This person's pins by server ([app.mjolnir.client.PinsController]): each server's Pinned group, in pin order. */
    val pins: Map<String, List<String>> = emptyMap(),
    /** False on an older relay without pins: the long-press menu has no Pin to top. */
    val pinsAvailable: Boolean = true,
)

/** One line of a server's part of the chat list. [lockNote] is set on a locked item: who may see it (the lock's description). */
sealed interface ServerItem {
    val lockNote: String?

    /** This person's "Pinned" group heading, first when they pinned anything here. */
    data object PinnedHeading : ServerItem { override val lockNote: String? get() = null }
    /**
     * A category heading: `▾ NAME` expanded, `› NAME` collapsed. Its lock is the category's own. [empty]: it holds no
     * channel or voice channel the viewer sees (its menu offers Delete category).
     */
    data class Heading(val category: Category, val collapsed: Boolean, override val lockNote: String?, val empty: Boolean = false) : ServerItem
    /** A channel; [pinned] when it shows in the Pinned group (and so not under its category). */
    data class Chat(val row: ChatRow, override val lockNote: String?, val pinned: Boolean = false) : ServerItem
    data class Room(val room: VoiceRoom, override val lockNote: String?, val pinned: Boolean = false) : ServerItem
}

/**
 * [space]'s part of the chat list: its categories in order, each heading followed (unless [collapsed]) by its chats then
 * its voice rooms, in order. An item's lock is its own, else its category's. Chats and rooms of no category the phone
 * knows come last, without a heading.
 */
fun serverItems(space: Space, rows: List<ChatRow>, rooms: List<VoiceRoom>, collapsed: Set<String>, pins: List<String> = emptyList()): List<ServerItem> {
    val byId = rows.associateBy { it.chat.id }
    val categoryOf = space.categories.associateBy { it.id }
    val tree = categoryTree(space, rows.map { it.chat }, rooms)
    val pinned = app.mjolnir.client.pinnedItems(pins, rows.map { it.chat }, rooms)
    return buildList {
        // This person's Pinned group first, in pin order; its items leave their categories.
        if (pinned.isNotEmpty()) add(ServerItem.PinnedHeading)
        for (p in pinned) when (p) {
            is app.mjolnir.client.PinnedItem.Channel -> add(ServerItem.Chat(byId.getValue(p.chat.id), (p.chat.access ?: categoryOf[p.chat.categoryId]?.access)?.let { lockedNote(space, it) }, pinned = true))
            is app.mjolnir.client.PinnedItem.Room -> add(ServerItem.Room(p.room, (p.room.access ?: categoryOf[p.room.categoryId]?.access)?.let { lockedNote(space, it) }, pinned = true))
        }
        val shown = app.mjolnir.client.withoutPinned(tree, pinned.mapTo(HashSet()) { it.id })
        for ((i, group) in shown.withIndex()) {
            val category = group.category
            if (category != null) {
                val shut = category.id in collapsed
                val empty = tree[i].chats.isEmpty() && tree[i].rooms.isEmpty() // pinned items still count: they are in it
                add(ServerItem.Heading(category, shut, category.access?.let { lockedNote(space, it) }, empty))
                if (shut) continue
            }
            for (chat in group.chats) add(ServerItem.Chat(byId.getValue(chat.id), (chat.access ?: category?.access)?.let { lockedNote(space, it) }))
            for (room in group.rooms) add(ServerItem.Room(room, (room.access ?: category?.access)?.let { lockedNote(space, it) }))
        }
    }
}

/** What the long-press sheet offers on a message. */
enum class MessageAction { DOWNLOAD, SHARE, INFO, EDIT, DELETE }

/**
 * Own messages: Share…, Info, Edit (when there is text), Delete. Others': Share…, plus Delete for whoever may delete others'
 * messages ([canDeleteOthers]: the space admin, or a role with that permission). A message with attachments offers
 * Download first. Deleted messages and system lines offer nothing.
 */
fun messageActions(m: ChatMessage, selfId: String?, canDeleteOthers: Boolean): List<MessageAction> {
    if (m.deleted || m.event != null) return emptyList()
    val mine = m.author.deviceId == selfId
    return buildList {
        if (m.attachments.isNotEmpty()) add(MessageAction.DOWNLOAD)
        add(MessageAction.SHARE)
        if (mine) add(MessageAction.INFO)
        if (mine && !m.text.isNullOrBlank()) add(MessageAction.EDIT)
        if (mine || canDeleteOthers) add(MessageAction.DELETE)
    }
}

/** The long-press sheet's first line (before "· from …"): the text, else what is attached ("Video · 0:42 · 18 MB", "2 files · 3 MB"). */
fun sheetSummary(m: ChatMessage): String {
    m.text?.takeIf { it.isNotBlank() }?.let { return it.replace('\n', ' ') }
    val single = m.attachments.singleOrNull()
    val length = single?.takeIf { it.kind == AttachmentKind.VIDEO }?.let { validDurationMs(it.durationMs) }
    return if (length != null) "${Messages.mediaLabel(AttachmentKind.VIDEO)} · ${Messages.duration(length)} · ${Messages.size(single.sizeBytes)}"
    else if (single != null) Messages.fileBubbleDetail(single.kind, single.sizeBytes)
    else "${m.attachments.size} files · ${Messages.size(m.attachments.sumOf { it.sizeBytes })}"
}

/** Content another app shared, waiting for the user to pick a chat for it, or Throw ([throwInstead]). [uris] are `content://` strings. */
class SharedContent(val text: String?, val uris: List<String>, val throwInstead: () -> Unit)

/** The "Send to a chat" picker: [content] and the chats this phone can write in. */
class ShareOffer(val content: SharedContent, val chats: List<ChatSummary>, val titles: Map<String, String> = emptyMap())

/** Files ready for Share…: each with its media type, plus the message's text. */
data class ShareRequest(val files: List<Pair<File, String>>, val text: String?)

/** The text a bubble shows: the message, or why it is gone. */
fun bodyText(m: ChatMessage): String = when {
    m.deleted -> Messages.deletedLabel(m)
    else -> m.text.orEmpty()
}

/** Where the phone's chat downloads go, as the user knows it. */
private const val DOWNLOADS = "Downloads"
private const val SHARE_KEEP_MS = 60 * 60 * 1000L
private const val KEY_CHAT = "chat"
private const val KEY_EDITING = "editing"
private const val KEY_SERVER = "server"
private fun draftKey(chatId: String) = "draft/$chatId"
private fun stashKey(chatId: String) = "stash/$chatId"
private fun picksKey(chatId: String) = "picks/$chatId"

/**
 * The phone's chats: the list, the open chat with its composer, and the chat settings actions. The chat open on screen
 * and every draft live in [savedState], so a rotation (or the system recreating the process) keeps them.
 *
 * The chat counts as *open* (no notification, messages read) only while the app is in the [foreground]. The controller
 * itself is app-wide and lives in the AppContainer; this model only drives what the screens show.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModel(
    private val controller: ChatController,
    private val api: RelayApi,
    private val nicknames: Nicknames,
    private val selfId: () -> String?,
    private val foreground: StateFlow<Boolean>,
    /** True while the Chats tab is the screen shown: the selected chat survives a tab switch, but is not on screen then. */
    private val chatsVisible: StateFlow<Boolean>,
    private val savedState: SavedStateHandle = SavedStateHandle(),
    /** Called when [chatId] is read on screen (the app drops its notification). */
    private val onRead: (chatId: String) -> Unit = {},
    /** Attachments: the media cache, sends with files, Download and Share…; without it the bubbles show placeholders. */
    private val media: ChatMediaSupport? = null,
    /** The app's one video player; without it videos show as file bubbles. */
    val videos: VideoPlayerState? = null,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** The spaces were fetched (the voice rooms follow them). */
    private val onSpacesLoaded: (List<Space>) -> Unit = {},
    /** A relay with servers (protocol 3, not device mode): the list shows each server's categories. */
    private val serverFeatures: StateFlow<Boolean> = MutableStateFlow(false),
    /** The categories collapsed on this phone, as remembered (read once, off the main thread). */
    private val collapsedCategories: () -> Set<String> = { emptySet() },
    /** Remembers the collapsed categories on this phone (called off the main thread). */
    private val saveCollapsedCategories: (Set<String>) -> Unit = {},
    /** A relay with friends (protocol 4, signed in): DMs and group DMs show, and calls. */
    val friendFeatures: StateFlow<Boolean> = MutableStateFlow(false),
    /** This person's pins (app-wide, fed every relay event); null: no Pinned group. */
    private val pins: app.mjolnir.client.PinsController? = null,
) : ViewModel() {
    private val _spaces = MutableStateFlow<List<Space>>(emptyList())
    /** The spaces this phone is in: who administers them, who could be invited, where a new chat can go. */
    val spaces: StateFlow<List<Space>> = _spaces.asStateFlow()

    /** Who is online, by device id (the live map; see [Presence]). */
    val presence: StateFlow<Map<String, Presence>> get() = controller.presence

    private val _loaded = MutableStateFlow(false)
    /** True once the chat list was fetched at least once since this screen came up (whether or not it worked). */
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    private var sending = false

    private val _notice = MutableStateFlow<String?>(null)
    /** The last failed chat action, as a sentence; null once dismissed. */
    val notice: StateFlow<String?> = _notice.asStateFlow()
    fun dismissNotice() { _notice.value = null }

    private val _info = MutableStateFlow<String?>(null)
    /** The last finished action worth saying ("Saved to Downloads"); null once shown. */
    val info: StateFlow<String?> = _info.asStateFlow()
    fun dismissInfo() { _info.value = null }

    val selectedId: StateFlow<String?> = savedState.getStateFlow<String?>(KEY_CHAT, null)

    /** The server the Servers tab shows (null: the first); kept across a rotation. */
    val selectedServer: StateFlow<String?> = savedState.getStateFlow<String?>(KEY_SERVER, null)

    /** Shows [spaceId]'s channels on the Servers tab. */
    fun selectServer(spaceId: String) { savedState[KEY_SERVER] = spaceId }

    /** The members of [chatId] as last synced (a DM's other person, a group DM's count); empty before a sync. */
    fun membersOf(chatId: String): List<Peer> = controller.members(chatId).value

    /** Whether [chatId] is a DM or group DM (Messages), as last listed; false when unknown. */
    fun isDirectChat(chatId: String): Boolean = controller.chats.value.firstOrNull { it.id == chatId }?.let(::isDirect) == true

    /** The server of [chatId], as last listed. */
    fun spaceIdOf(chatId: String): String? = controller.chats.value.firstOrNull { it.id == chatId }?.spaceId?.ifEmpty { null }

    /** The id of the message being edited, if any. */
    val editingId: StateFlow<String?> = savedState.getStateFlow<String?>(KEY_EDITING, null)

    private val collapsed = MutableStateFlow<Set<String>>(emptySet())
    private var collapsedLoaded = false

    private val baseList = combine(controller.chats, controller.invites, controller.unread, nicknames.changes, controller.unreadMentions) { chats, invites, unread, names, mentions ->
        fun nameOf(p: Peer) = names[p.deviceId] ?: p.name
        val self = selfId()
        val rows = chats.map { chat ->
            val last = chat.lastMessage
            val preview = when {
                last == null -> Messages.NO_MESSAGES_YET
                last.event != null -> Messages.systemLine(last, self) { id -> peerName(id, chat, names) }
                else -> "${nameOf(last.author)}: ${Messages.messagePreview(last)}"
            }
            ChatRow(chat, unread[chat.id] ?: 0, preview, last?.sentAtEpochMs, chat.id in mentions, titleOf(chat, names))
        }
        val (direct, inSpaces) = rows.partition { isDirect(it.chat) }
        val groups = inSpaces.groupBy { it.chat.spaceId }.values
            .sortedBy { it.first().chat.spaceName.lowercase() }
            .map { g ->
                val byId = g.associateBy { it.chat.id }
                val sections = chatSections(g.map { it.chat })
                ChatGroup(
                    g.first().chat.spaceName,
                    sections.channels.map { byId.getValue(it.id) },
                    sections.privateChats.map { byId.getValue(it.id) }
                        .sortedWith(compareByDescending<ChatRow> { it.lastAtEpochMs ?: 0L }.thenBy { it.chat.name.lowercase() }),
                    g.first().chat.spaceId,
                )
            }
        ChatListUi(
            groups, invites.filter { it.state == InviteState.PENDING_APPROVAL }, invites.filter { it.state == InviteState.APPROVED },
            direct = direct.sortedWith(compareByDescending<ChatRow> { it.lastAtEpochMs ?: 0L }.thenBy { it.title.lowercase() }),
        )
    }

    private val serverList = combine(baseList, _spaces, serverFeatures, collapsed, friendFeatures) { base, spaces, servers, shut, friends ->
        val withFriends = base.copy(friends = friends)
        if (!servers) withFriends
        else spaces.filter { it.categories.isNotEmpty() }.let { shown ->
            withFriends.copy(
                servers = shown.associateBy { it.id }, collapsed = shut,
                canCreateIn = shown.filter { Permissions.canCreateChannels(it, selfId()) }.mapTo(HashSet()) { it.id },
            )
        }
    }

    val list: StateFlow<ChatListUi> = combine(
        serverList, pins?.pins ?: MutableStateFlow(emptyMap()), pins?.available ?: MutableStateFlow(false),
    ) { ui, pinned, available -> ui.copy(pins = pinned, pinsAvailable = available) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, ChatListUi())

    /** Who "me" is now (the channel menu's permission rules). */
    fun selfIdNow(): String? = selfId()

    /** *Pin to top* of channel or voice channel [itemId] in [spaceId] (personal; it follows the account). */
    fun pin(spaceId: String, itemId: String) {
        val p = pins ?: return
        viewModelScope.launch { pinsCall { p.pin(spaceId, itemId) } }
    }

    fun unpin(spaceId: String, itemId: String) {
        val p = pins ?: return
        viewModelScope.launch { pinsCall { p.unpin(spaceId, itemId) } }
    }

    /** Reads this person's pins in [spaceId] (its column is on screen). */
    fun refreshPins(spaceId: String) {
        val p = pins ?: return
        viewModelScope.launch { p.refresh(spaceId) }
    }

    private suspend fun pinsCall(block: suspend () -> Unit) {
        try { block() } catch (e: CancellationException) { throw e } catch (e: RelayException) { _notice.value = Messages.serverError(e) }
    }

    /** Collapses or expands category [id] in the list; this phone remembers it. */
    fun toggleCategory(id: String) {
        collapsedLoaded = true // a toggle before the remembered set arrived wins
        val next = collapsed.value.let { if (id in it) it - id else it + id }
        collapsed.value = next
        viewModelScope.launch { withContext(io) { saveCollapsedCategories(next) } }
    }

    /** The open chat's list entry, null when none is open or it is gone. */
    val chat: StateFlow<ChatSummary?> = combine(selectedId, controller.chats) { id, chats -> chats.firstOrNull { it.id == id } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The open chat's messages, system entries included. */
    val messages: StateFlow<List<ChatMessage>> = selectedId.flatMapLatest { id -> id?.let(controller::messages) ?: flowOf(emptyList()) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val members: StateFlow<List<Peer>> = selectedId.flatMapLatest { id -> id?.let(controller::members) ?: flowOf(emptyList()) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** The open chat's sends with files that are not posted yet (greyed, with progress), or failed until dismissed. */
    val pending: StateFlow<List<PendingSend>> = combine(selectedId, controller.pendingSends) { id, list -> list.filter { it.chatId == id } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Where the bubbles get thumbnails and files; null without [media]. */
    val mediaSource: ChatMediaSource? = media?.let { m ->
        object : ChatMediaSource {
            override suspend fun thumbnail(att: Attachment): File? = m.cache.thumbnail(att, api)
            override suspend fun file(att: Attachment): File = m.cache.get(att, api)
            override suspend fun poster(att: Attachment): File? = m.cache.poster(att, api)
            override fun pin(fileId: String) = m.cache.pin(fileId)
            override fun unpin(fileId: String) = m.cache.unpin(fileId)
            override val connects: StateFlow<Int> get() = controller.connects
        }
    }

    /** Who has seen and read how much of the open chat. */
    val receipts: StateFlow<List<Receipt>> = selectedId.flatMapLatest { id -> id?.let(controller::receipts) ?: flowOf(emptyList()) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Members of the open chat that [query] (typed after an `@`) could mean, matched on their shown names. */
    fun mentionCandidates(query: String): List<Peer> =
        selectedId.value?.let { controller.mentionCandidates(it, query, ::nameOf) }.orEmpty()

    private fun picks(chatId: String) = MentionPicks(savedState.get<ArrayList<String>>(picksKey(chatId)).orEmpty())

    /** [peer] was picked from the @ picker: their shown name replaces what was typed after the `@`, and the mention is recorded. */
    fun pickMention(chatId: String, peer: Peer) {
        val draft = savedState.get<String>(draftKey(chatId)).orEmpty()
        setDraft(chatId, insertMention(draft, nameOf(peer)))
        savedState[picksKey(chatId)] = ArrayList(picks(chatId).with(peer.deviceId).ids)
    }

    /** When each member first saw and read [m], for its Info; empty when that can't be fetched. */
    suspend fun receiptTimes(m: ChatMessage): List<MessageReceipt> =
        try { controller.messageReceipts(m.chatId, m.id) } catch (e: CancellationException) { throw e } catch (e: RelayException) { emptyList() }

    /** The line under the open chat's latest own message, empty while nobody has seen it. */
    fun receiptLine(): String {
        val latest = latestOwnMessage(messages.value, selfId()) ?: return ""
        return receiptLineFor(latest, receipts.value, members.value, ::nameOf)
    }

    /** Private nicknames by device id. */
    val nicknameMap: StateFlow<Map<String, String>> = nicknames.changes

    val selfDeviceId: String? get() = selfId()

    init {
        viewModelScope.launch {
            serverFeatures.first { it } // only a relay with servers has categories to remember
            val remembered = withContext(io) { collapsedCategories() }
            if (!collapsedLoaded) collapsed.value = remembered
        }
        if (videos != null) {
            // The app went to the background or another tab came up: the video pauses (its bubble frees it once it leaves).
            viewModelScope.launch { combine(foreground, chatsVisible) { fg, shown -> fg && shown }.collect { if (!it) videos.pause() } }
            // A video whose message was deleted stops and says so.
            viewModelScope.launch { messages.collect(videos::messagesChanged) }
        }
        // Ruling CM-R7: a file the relay refused as too large is named; the rest of its send went on.
        viewModelScope.launch { controller.sendNotices.collect { _notice.value = it } }
        viewModelScope.launch {
            var known = emptySet<String>()
            controller.chats.collect { chats -> known = forgetWhenGone(known, chats.mapTo(HashSet()) { it.id }) }
        }
        // The chat on screen is open (read, no notification) while the app is in the foreground; its messages are read as they arrive.
        viewModelScope.launch {
            combine(selectedId, foreground, chatsVisible) { id, fg, shown -> id.takeIf { fg && shown } }.distinctUntilChanged().collectLatest { id ->
                controller.openChat.value = id
                if (id != null) {
                    quietly { controller.sync(id) }
                    controller.messages(id).map { it.lastOrNull()?.rev }.distinctUntilChanged().collect {
                        quietly { controller.markRead(id) }
                        onRead(id)
                    }
                }
            }
        }
    }

    /** The activity is gone for good (not a rotation): the video player goes too. */
    override fun onCleared() {
        videos?.releaseAll()
    }

    /** A chat that left the list (deleted, removed from it, or everything reset): closes it if open and drops its draft, stash and picks. */
    private fun forgetWhenGone(previous: Set<String>, now: Set<String>): Set<String> {
        for (gone in previous - now) {
            if (selectedId.value == gone) { savedState[KEY_EDITING] = null; savedState[KEY_CHAT] = null }
            listOf(draftKey(gone), stashKey(gone), picksKey(gone)).forEach { savedState.remove<Any?>(it) }
        }
        return now
    }

    private fun peerName(id: String, chat: ChatSummary, names: Map<String, String>): String =
        names[id] ?: chat.lastMessage?.author?.takeIf { it.deviceId == id }?.name
            ?: controller.members(chat.id).value.firstOrNull { it.deviceId == id }?.name ?: "Someone"

    /** Shown name of a device id of an event or message in the open chat. */
    fun nameOf(id: String): String =
        nicknames.get(id) ?: members.value.firstOrNull { it.deviceId == id }?.name
            ?: messages.value.firstOrNull { it.author.deviceId == id }?.author?.name ?: "Someone"

    fun nameOf(peer: Peer): String = nicknames.get(peer.deviceId) ?: peer.name

    /** What [chat] is called in its row and header: a DM by the other person, a group DM by its name or members. */
    fun titleOf(chat: ChatSummary): String = titleOf(chat, nicknames.changes.value)

    private fun titleOf(chat: ChatSummary, names: Map<String, String>): String =
        if (isDirect(chat)) chatDisplayName(chat, controller.members(chat.id).value, selfId()) { p -> names[p.deviceId] ?: p.name }
        else chatTitle(chat)

    /** A system entry of the open chat as a line, read per side (a call reads "Missed call" to the callee, "No answer" to the caller). */
    fun lineOf(m: ChatMessage): String = Messages.systemLine(m, selfId(), ::nameOf)

    fun isSpaceAdmin(chat: ChatSummary): Boolean = _spaces.value.any { it.id == chat.spaceId && it.adminId == selfId() }

    /** The space [chat] is in, as last fetched. */
    fun spaceOf(chat: ChatSummary): Space? = _spaces.value.firstOrNull { it.id == chat.spaceId }

    /** Deleting others' messages in [chat]: the space admin, or *Delete others' messages* through a role. */
    fun canDeleteOthers(chat: ChatSummary): Boolean =
        isSpaceAdmin(chat) || spaceOf(chat)?.let { Permissions.can(it, Permission.DELETE_MESSAGES, selfId()) } == true

    /** Making a channel or voice room in space [spaceId] ([Permissions.canCreateChannels]); unknown spaces are left to the relay. */
    fun canCreateChannels(spaceId: String): Boolean =
        _spaces.value.firstOrNull { it.id == spaceId }?.let { Permissions.canCreateChannels(it, selfId()) } ?: true

    /** Rename and delete [chat]: its owner, the space admin, or *Manage channels* for an open channel. */
    fun canManageChat(chat: ChatSummary): Boolean = app.mjolnir.client.canManage(chat, selfId(), spaceOf(chat))

    // ---- Reading ----

    /** Refreshes the list, the invites and the spaces; a failure keeps what is shown. */
    fun refresh() {
        viewModelScope.launch {
            quietly { controller.refresh() }
            quietly { controller.refreshInvites() }
            quietly { api.spaces().let { all -> _spaces.value = all; controller.seedPresence(all); onSpacesLoaded(all) } } // the seed replaces the map: always every space
            _loaded.value = true
        }
    }

    // ---- Opening and the composer ----

    fun open(chatId: String) { savedState[KEY_CHAT] = chatId }

    fun close() {
        if (editingId.value != null) cancelEdit() // the unsent draft comes back, not the old message's text
        savedState[KEY_CHAT] = null
    }

    fun draft(chatId: String): StateFlow<String> = savedState.getStateFlow(draftKey(chatId), "")

    fun setDraft(chatId: String, text: String) { savedState[draftKey(chatId)] = capCodePoints(text, Limits.MAX_CHAT_TEXT_LENGTH) }

    /** Edits one of our own messages: the composer shows its text, and the unsent draft comes back afterwards. */
    fun startEdit(m: ChatMessage) {
        val text = mentionSpans(m.text ?: return, m.mentions, members.value, ::nameOf).text // as shown here: mentions by nickname
        if (savedState.get<String?>(KEY_EDITING) == null) savedState[stashKey(m.chatId)] = savedState.get<String>(draftKey(m.chatId)).orEmpty()
        savedState[KEY_EDITING] = m.id
        savedState[draftKey(m.chatId)] = text
        savedState[picksKey(m.chatId)] = ArrayList(MentionPicks.of(m).ids)
    }

    fun cancelEdit() {
        val chatId = selectedId.value ?: return
        savedState[KEY_EDITING] = null
        savedState[draftKey(chatId)] = savedState.get<String>(stashKey(chatId)).orEmpty()
        savedState[picksKey(chatId)] = ArrayList<String>()
    }

    /** Sends the draft (or saves the edit); on a refusal the draft stays and the reason becomes the [notice]. */
    fun send() {
        val chatId = selectedId.value ?: return
        val text = savedState.get<String>(draftKey(chatId)).orEmpty()
        if (text.isBlank()) return
        if (sending) return // a double tap
        sending = true
        val editing = savedState.get<String?>(KEY_EDITING)
        // Only members picked from the picker are mentions; the wire carries their own name and device id.
        val (wire, mentions) = picks(chatId).outgoing(text.trim(), members.value, selfId(), ::nameOf)
        viewModelScope.launch {
            try {
                val ok = call { if (editing != null) controller.edit(chatId, editing, wire, mentions) else controller.send(chatId, wire, mentions) } != null
                if (!ok) return@launch
                if (editing != null) cancelEdit() else { savedState[draftKey(chatId)] = ""; savedState[picksKey(chatId)] = ArrayList<String>() }
            } finally {
                sending = false
            }
        }
    }

    fun delete(m: ChatMessage) = run { controller.delete(m.chatId, m.id) }

    // ---- Attachments ----

    /** Sends the picked files ([uris], `content://` strings) to the open chat at once; they upload in the background. */
    fun attach(uris: List<String>) {
        val chatId = selectedId.value ?: return
        if (uris.isNotEmpty()) sendFiles(chatId, null, uris)
    }

    /** Copies [uris] into the app (a picked file's grant is temporary) and queues the send with [text]. */
    private fun sendFiles(chatId: String, text: String?, uris: List<String>) {
        val m = media ?: return
        viewModelScope.launch {
            val dir = m.sendFiles.newDir()
            var queued = false
            try {
                val imported = withContext(io) {
                    try {
                        m.importer.import(uris, dir)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) { // e.g. a SecurityException when the grant was revoked
                        ChatImport(emptyList(), listOf(Messages.unreadable("what you shared")))
                    }
                }
                imported.notices.firstOrNull()?.let { _notice.value = it }
                if (imported.files.isEmpty() && text.isNullOrBlank()) return@launch
                queued = call { controller.send(chatId, text, imported.files, m.thumbnailer) } != null && imported.files.isNotEmpty()
            } finally {
                m.sendFiles.done(dir, queued)
            }
        }
    }

    fun dismissSend(id: String) = controller.dismissSend(id)

    /**
     * Saves [atts] of [m] to `Download/Mjolnir` through the publisher, each from the media cache (downloaded into it first);
     * a sent folder keeps its folders under a free top-folder name. Says `Saved to Downloads`, or why not.
     */
    fun download(m: ChatMessage, atts: List<Attachment> = m.attachments) {
        val s = media ?: return
        if (atts.isEmpty()) return
        viewModelScope.launch {
            val stage = File(s.exportDir, "dl-${UUID.randomUUID()}")
            try {
                val paths = atts.map { safeRelativePath(it.relativePath ?: it.name) }
                val folders = mutableMapOf<String, String>()
                withContext(io) {
                    stage.mkdirs()
                    for (top in paths.mapNotNull(::topFolder).distinct()) {
                        folders[top] = uniqueName(top) { c -> s.publisher.folderExists(c) || folders.values.any { it.equals(c, ignoreCase = true) } }
                    }
                }
                atts.forEachIndexed { i, att ->
                    val part = File(stage, i.toString())
                    controller.download(m.chatId, att, part)
                    val segments = paths[i].split('/')
                    val folder = if (segments.size < 2) null
                    else (listOf(folders.getValue(segments.first())) + segments.subList(1, segments.size - 1)).joinToString("/")
                    withContext(io) {
                        s.publisher.publish(part, ReceivedPath(folder, segments.last()), FileRef(att.fileId, segments.last(), att.sizeBytes, att.mime, "", paths[i]))
                        part.delete()
                    }
                }
                _info.value = Messages.savedTo(DOWNLOADS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: RelayException) {
                _notice.value = e.userMessage ?: Messages.chatError(e)
            } catch (e: Exception) { // the disk or MediaStore refused
                _notice.value = "Couldn't save ${atts.first().name}"
            } finally {
                withContext(NonCancellable + io) { stage.deleteRecursively() }
            }
        }
    }

    private val _shareRequest = MutableStateFlow<ShareRequest?>(null)
    /** Files of a message ready to hand to the system's share sheet; the screen calls [shareHandled] once it did. */
    val shareRequest: StateFlow<ShareRequest?> = _shareRequest.asStateFlow()
    fun shareHandled() { _shareRequest.value = null }

    /** Share… on a message with attachments: copies them under their own names into the export folder, then [shareRequest]. */
    fun share(m: ChatMessage) {
        val s = media ?: return
        viewModelScope.launch {
            val dir = File(s.exportDir, "share-${UUID.randomUUID()}")
            try {
                withContext(io) {
                    // Another app may still be reading an earlier share; an hour is plenty.
                    s.exportDir.listFiles().orEmpty()
                        .filter { it.name.startsWith("share-") && it.lastModified() < System.currentTimeMillis() - SHARE_KEEP_MS }
                        .forEach { it.deleteRecursively() }
                    dir.mkdirs()
                }
                val files = m.attachments.map { att ->
                    val target = File(dir, uniqueName(safeFileName(att.name)) { File(dir, it).exists() })
                    controller.download(m.chatId, att, target)
                    target to att.mime
                }
                _shareRequest.value = ShareRequest(files, m.text?.takeIf { it.isNotBlank() })
            } catch (e: CancellationException) {
                withContext(NonCancellable + io) { dir.deleteRecursively() }
                throw e
            } catch (e: RelayException) {
                withContext(io) { dir.deleteRecursively() }
                _notice.value = e.userMessage ?: Messages.chatError(e)
            } catch (e: Exception) {
                withContext(io) { dir.deleteRecursively() }
                _notice.value = "Couldn't share ${m.attachments.firstOrNull()?.name ?: "that"}"
            }
        }
    }

    // ---- Sharing into a chat ----

    private val _shareOffer = MutableStateFlow<ShareOffer?>(null)
    /** Something another app shared, while the "Send to a chat" picker is up. */
    val shareOffer: StateFlow<ShareOffer?> = _shareOffer.asStateFlow()

    /** Another app shared [content]: offers the chats this phone can write in, or goes straight to Throw when there are none. */
    fun offerShare(content: SharedContent) {
        viewModelScope.launch {
            fun writable() = controller.chats.value.filter { it.member }
            if (writable().isEmpty()) quietly { controller.refresh() } // e.g. a cold start from the share sheet
            val titles = writable().associate { it.id to titleOf(it) }
            val chats = writable().sortedWith(compareBy<ChatSummary>({ it.spaceName.lowercase() }, { titles[it.id].orEmpty().lowercase() }))
            if (chats.isEmpty() || media == null) content.throwInstead() else _shareOffer.value = ShareOffer(content, chats, titles)
        }
    }

    /** Sends what was shared to [chatId] and opens it there. */
    fun sendShare(chatId: String) {
        val content = _shareOffer.value?.content ?: return
        _shareOffer.value = null
        open(chatId)
        val text = content.text?.trim()?.takeIf { it.isNotEmpty() }?.let { capCodePoints(it, Limits.MAX_CHAT_TEXT_LENGTH) }
        if (content.uris.isNotEmpty()) sendFiles(chatId, text, content.uris)
        else if (text != null) run { controller.send(chatId, text) }
    }

    /** The picker's Throw: the share goes to the Throw tray as it did before chats. */
    fun throwShare() {
        val content = _shareOffer.value?.content ?: return
        _shareOffer.value = null
        content.throwInstead()
    }

    fun cancelShare() { _shareOffer.value = null }

    // ---- Invites ----

    fun approve(invite: ChatInvite) = run { controller.approveInvite(invite.id) }
    fun deny(invite: ChatInvite) = run { controller.denyInvite(invite.id) }
    fun decline(invite: ChatInvite) = run { controller.declineInvite(invite.id) }

    fun join(invite: ChatInvite) {
        viewModelScope.launch { if (call { controller.joinInvite(invite.id) } != null) open(invite.chatId) }
    }

    // ---- DMs and group DMs ----

    /** *Message* on a friend: their DM (the one there is, or a new one) opens; [then] gets it (e.g. to call). */
    fun openDm(personId: String, then: (ChatSummary) -> Unit = {}) {
        viewModelScope.launch { call { controller.openDm(personId) }?.let { open(it.id); then(it) } }
    }

    /** *New DM* / *New group DM*: one friend opens their DM; two or more make a group DM named [name] (optional). */
    fun startDirect(personIds: List<String>, name: String?) {
        if (personIds.isEmpty()) return
        if (personIds.size == 1) return openDm(personIds.single())
        viewModelScope.launch { call { controller.createGroupDm(personIds, name) }?.let { open(it.id) } }
    }

    /** *Add people* in a group DM, or a DM (which becomes a group DM, in place): each friend picked joins it. */
    fun addToGroupDm(chatId: String, personIds: List<String>) {
        viewModelScope.launch { for (id in personIds) if (call { controller.addGroupDmMember(chatId, id) } == null) break }
    }

    // ---- Chats ----

    /** Creates a chat in [space] and opens it. */
    fun createChat(space: Space, name: String) {
        viewModelScope.launch { call { controller.createChat(space.id, name.trim()) }?.let { open(it.id) } }
    }

    /** Creates an open channel in [space] (every member of the space is in it) and opens it; [categoryId] places it there. */
    fun createChannel(space: Space, name: String, categoryId: String? = null) {
        viewModelScope.launch {
            val made = call { controller.createChannel(space.id, name.trim()) } ?: return@launch
            open(made.id)
            if (categoryId != null && made.categoryId != categoryId) call { api.placeChat(made.id, categoryId = categoryId); controller.refresh() }
        }
    }

    /** Moves voice channel [roomId] into [categoryId] (a voice channel made from a category's New channel). */
    fun placeRoom(roomId: String, categoryId: String) {
        viewModelScope.launch { call { api.placeRoom(roomId, categoryId = categoryId) } }
    }

    /** *Mute* (true) or *Unmute* (false) [chatId]: a muted chat only notifies for an @mention. */
    fun setMuted(chatId: String, muted: Boolean) = run { controller.setMuted(chatId, muted) }

    fun rename(chatId: String, name: String) = run { controller.renameChat(chatId, name.trim()) }
    fun makeOwner(chatId: String, deviceId: String) = run { controller.transferChatOwner(chatId, deviceId) }
    fun removeMember(chatId: String, deviceId: String) = run { controller.removeChatMember(chatId, deviceId) }
    fun invite(chatId: String, deviceId: String) = run { controller.inviteToChat(chatId, deviceId) }
    fun adminJoin(chatId: String) = run { controller.adminJoinChat(chatId) }

    fun leave(chatId: String) {
        viewModelScope.launch { if (call { controller.leaveChat(chatId) } != null) closeIfOpen(chatId) }
    }

    fun deleteChat(chatId: String) {
        viewModelScope.launch { if (call { controller.deleteChat(chatId) } != null) closeIfOpen(chatId) }
    }

    private fun closeIfOpen(chatId: String) { if (selectedId.value == chatId) close() }

    private fun run(block: suspend () -> Unit) { viewModelScope.launch { call { block(); Unit } } }

    /** The result of [block], or null after a refusal that became the [notice]. */
    private suspend fun <T> call(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: RelayException) {
        _notice.value = Messages.chatError(e)
        null
    }

    private suspend fun quietly(block: suspend () -> Unit) {
        try { block() } catch (e: CancellationException) { throw e } catch (e: RelayException) { /* keep what is shown */ }
    }
}
