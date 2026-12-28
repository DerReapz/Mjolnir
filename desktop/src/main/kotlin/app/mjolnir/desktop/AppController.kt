package app.mjolnir.desktop

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import app.mjolnir.client.ChatController
import app.mjolnir.client.ChatMediaCache
import app.mjolnir.client.ChatMediaServer
import app.mjolnir.client.PinsController
import app.mjolnir.client.ChatOutbox
import app.mjolnir.client.uniqueTarget
import app.mjolnir.desktop.media.DesktopVideoThumbnailer
import app.mjolnir.desktop.media.deletePlayerCopies
import app.mjolnir.desktop.media.playerCopiesDir
import app.mjolnir.desktop.ui.ChatMediaSource
import app.mjolnir.protocol.Attachment
import app.mjolnir.protocol.ChatMessage
import app.mjolnir.protocol.safeFileName
import app.mjolnir.protocol.safeRelativePath
import app.mjolnir.client.ChatStore
import app.mjolnir.client.voice.ActiveVoice
import app.mjolnir.client.voice.VoiceAudioFactory
import app.mjolnir.client.voice.VoiceController
import app.mjolnir.client.voice.clarity.EchoMemory
import app.mjolnir.client.voice.clarity.MicCheck
import app.mjolnir.client.voice.clarity.VoiceClaritySettings
import app.mjolnir.desktop.voice.DesktopAudioFactory
import app.mjolnir.desktop.voice.newAudioDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import app.mjolnir.protocol.VoiceRoom
import app.mjolnir.client.FileSeenDeliveries
import app.mjolnir.client.IncomingMessage
import app.mjolnir.client.Exchanged
import app.mjolnir.client.GuestRoomController
import app.mjolnir.client.GuestRoomUi
import app.mjolnir.client.InboxDrainer
import app.mjolnir.client.JsonFileStore
import app.mjolnir.client.LocalUpload
import app.mjolnir.client.Messages
import app.mjolnir.client.chatDisplayName
import app.mjolnir.client.Outbox
import app.mjolnir.client.Nicknames
import app.mjolnir.client.OutboxResult
import app.mjolnir.client.OutgoingFiles
import app.mjolnir.client.RelayApi
import app.mjolnir.client.RelayClient
import app.mjolnir.client.RelayErrorKind
import app.mjolnir.client.RelayException
import app.mjolnir.client.RelayUrls
import app.mjolnir.client.Platform
import app.mjolnir.client.UpdateState
import app.mjolnir.client.Updater
import app.mjolnir.client.CheckResult
import app.mjolnir.client.newMjolnirHttpClient
import app.mjolnir.client.cleanStaging
import app.mjolnir.client.guestRoomSecretStore
import app.mjolnir.client.sendInBatches
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.ChatKind
import app.mjolnir.client.isDirect
import app.mjolnir.client.categoryTree
import app.mjolnir.client.chatSections
import app.mjolnir.client.FriendsController
import app.mjolnir.client.voice.CallController
import app.mjolnir.client.voice.IncomingCall
import app.mjolnir.protocol.Space
import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.SpaceRef
import app.mjolnir.client.DestinationKey
import app.mjolnir.protocol.Tab
import app.mjolnir.protocol.extractUrls
import app.mjolnir.protocol.topFolder
import java.awt.Desktop
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.UUID
import kotlin.system.exitProcess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import app.mjolnir.client.ClaimOutcome
import app.mjolnir.client.AccountController
import app.mjolnir.client.AccountState
import app.mjolnir.client.SavedSession
import app.mjolnir.client.SignOutTransition
import app.mjolnir.client.TokenStore
import app.mjolnir.client.accountError
import app.mjolnir.protocol.MyDevice
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import app.mjolnir.client.claimAndAwait
import app.mjolnir.client.IdleReporter
import app.mjolnir.client.spaceErrorCopy
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

/**
 * What the main window shows: Send, Received, Devices and Guest room behind the rail's Send; CHATS the server open
 * ([AppController.selectedServer]) or a DM at Home; FRIENDS Home's Friends page; SETTINGS the user panel's gear.
 */
enum class MainTab { SEND, CHATS, FRIENDS, GUEST, RECEIVED, DEVICES, SETTINGS }

/** [AppController]'s key for the chat last open at Home. */
private const val HOME_KEY = "\u0000home"

/** The sidebar's relay line. */
enum class RelayStatus(val label: String) {
    /** No valid relay address. */
    NOT_SET("Relay not set"),
    /** An address is set, but the events stream is not connected right now (still connecting, or reconnecting). */
    CONNECTING("Connecting…"),
    /** The events stream is connected. */
    CONNECTED("Relay connected"),
}

private const val RETRY_DELAY_MS = 30_000L
const val TOOLTIP_IDLE = "Mjolnir"

/** The tray app's long-lived logic: relay connection, catching, outbox, and the actions the windows call. */
class AppController(
    private val dataDir: File = appDataDir(),
    /** Runs everything that must outlive a window: relay calls, sends, lifecycle changes. */
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    /** Registry write for *Start at sign-in*; returns whether it worked. Injectable so tests need no registry. */
    private val launchAtLoginSetter: (Boolean) -> Boolean = { app.mjolnir.desktop.setLaunchAtLogin(it) },
    /** Creates or deletes the Explorer *Send to* shortcut; returns whether it worked. */
    private val sendToSetter: (Boolean) -> Boolean = { setSendToShortcut(it) },
    /** Shows Mjolnir in the Windows Share panel or not; the second argument allows the administrator prompt. */
    private val shareMenuSetter: (Boolean, Boolean) -> ShareMenuResult = { on, mayAsk -> setShareMenu(on, mayAsk) },
    /** Tags a downloaded chat file as from the internet (the Mark of the Web), as caught files are. */
    private val markDownloaded: (File) -> Unit = ::markOfTheWeb,
    /** The temp folder of copies opened in the system video player: deleted at start and when the chats are cleared. */
    private val playerCopies: File = playerCopiesDir(),
    /**
     * Builds the app updater. Its HTTP client is its own, never a relay client's, so the relay's bearer token and app
     * headers are not sent to GitHub. Downloads go to `<app data>/updates`.
     */
    newUpdater: (CoroutineScope) -> Updater = { s -> Updater(newMjolnirHttpClient(), Platform.WINDOWS_MSI, appVersion(), File(dataDir, "updates"), s) },
    /** Starts the downloaded MSI ([MsiInstaller]); tests inject a fake. */
    private val installer: InstallerLauncher = MsiInstaller(),
    /** Ends the app once the installer runs; null means [shutdown] and exit the process (the shutdown hook frees the instance lock). */
    exitApp: (() -> Unit)? = null,
    /** Builds the voice audio devices from the live voice settings; tests inject fakes. The callback hears a chosen device that is gone. */
    private val newVoiceAudio: (settings: () -> VoiceClaritySettings, onFallback: (String) -> Unit) -> VoiceAudioFactory =
        { settings, onFallback -> DesktopAudioFactory(settings, onFallback) },
    /** The OS's time since the last input ([WindowsIdle]); null where it can't be read (the app window's last input counts then). */
    private val systemIdleMillis: () -> Long? = { WindowsIdle.idleMillis() },
    /** The wall clock, for the app window's last input. */
    private val clock: () -> Long = System::currentTimeMillis,
    /** Builds the relay client; null (the app) builds a [RelayClient] whose auth refusals go to [account]. Tests inject fakes. */
    private val apiFactory: ((url: String, token: () -> String?) -> RelayApi)? = null,
) {
    private val exitApp: () -> Unit = exitApp ?: { shutdown(); exitProcess(0) }

    private val updater: Updater = newUpdater(scope)
    /** The app update: available, downloading, failed, or ready (handed to the installer). */
    val updateState: StateFlow<UpdateState> = updater.state
    /** The relay is older than this app: the banner says it needs a newer relay. */
    val relayTooOld: StateFlow<Boolean> = updater.relayTooOld
    private val _updateCheck = MutableStateFlow<String?>(null)
    /** The outcome of the last "Check for updates" as a sentence (Checking…, up to date, found, couldn't check); null before one. */
    val updateCheck: StateFlow<String?> = _updateCheck.asStateFlow()

    /** Settings → *Update relay* (the relay's admin only). */
    val relayUpdate = app.mjolnir.client.RelayUpdateFlow(::api, scope)
    private var relayVersionJob: Job? = null

    private val store = JsonFileStore(File(dataDir, "config.json"), DesktopConfig.serializer(), ::defaultDesktopConfig)
    val nicknames = Nicknames(JsonFileStore(File(dataDir, "nicknames.json"), MapSerializer(String.serializer(), String.serializer())) { emptyMap() })
    val history = ReceivedHistory(JsonFileStore(File(dataDir, "received.json"), ListSerializer(ReceivedEntry.serializer())) { emptyList() })
    private val _config = MutableStateFlow(store.read())
    val config: StateFlow<DesktopConfig> = _config.asStateFlow()

    /**
     * Takes [disk] (what the store just read or wrote) as the config, but keeps the voice settings in memory: they may
     * be ahead of the disk (see [setVoiceSettings]), and are only ever changed there. Atomic, so a voice change made
     * meanwhile is never put back to an older one. Every assignment of [_config] from the store goes through here.
     */
    private fun adoptFromDisk(disk: DesktopConfig): DesktopConfig = _config.updateAndGet { disk.copy(voice = it.voice) }

    /**
     * Ruling C16: every config write and every re-read into memory run under this one lock, write and adopt together.
     * Otherwise a write that read the disk before a sign-in (a voice-settings save, the echo memory) could be adopted
     * after it and put the old token back in memory.
     */
    private val configLock = Any()

    /** Changes the config on disk and adopts it, under [configLock]; every config write goes through [configLock]. */
    private fun writeConfig(change: (DesktopConfig) -> DesktopConfig): DesktopConfig = synchronized(configLock) {
        val disk = store.update(change)
        afterStoreWrite?.invoke(disk)
        adoptFromDisk(disk)
    }

    /** Test seam: runs between a write's disk update and its adopt (C16 regression test holds a write here). */
    @Volatile internal var afterStoreWrite: ((DesktopConfig) -> Unit)? = null

    /** Re-reads the config from disk into memory (under [configLock], like every adopt). */
    internal fun reloadConfigFromDisk(): DesktopConfig = synchronized(configLock) { adoptFromDisk(store.read()) }

    /** This device's session, kept in config.json with the rest of the settings and written through [writeConfig]. */
    private val tokenStore = object : TokenStore {
        override fun token(): String? = store.read().token
        override fun save(deviceId: String, token: String?) { updateConfig { it.copy(deviceId = deviceId, token = token ?: it.token) } }
        override fun clear() { updateConfig { it.copy(token = null) } }
        override fun deviceId(): String? = store.read().deviceId
        override fun session(): SavedSession = store.read().session
        override fun saveSession(session: SavedSession) { updateConfig { it.copy(session = session) } }
    }

    /**
     * Accounts: the relay's mode (device mode against a relay from before accounts: the app works as it always has),
     * whether this PC is signed in, and who "me" is. The relay client reports its auth refusals here.
     */
    val account = AccountController(::api, tokenStore, scope, nicknames, onOtherAccount = { dropQueues() })

    /**
     * Whether the relay has servers (protocol 3): categories, roles, locks, invite links and Away. Device mode and a
     * protocol 2 relay hide them, and the old join-code flow stays.
     */
    val serverFeatures: StateFlow<Boolean> get() = account.serverFeatures

    /** Whether the relay has friends, DMs and calls (protocol 4); below it the Friends tab and DMs are hidden. */
    val friendFeatures: StateFlow<Boolean> get() = account.friendFeatures

    /** Friends, requests and blocks (the Friends tab, Settings → Privacy). */
    val friends = FriendsController(::api, scope, enabled = { account.friendFeatures.value })

    /** Tells the relay when this PC goes idle or is in use again (and again after each reconnect while idle). */
    private val idle = IdleReporter(::api, scope, enabled = { account.serverFeatures.value })

    @Volatile private var lastInputMs = clock()

    /** Input in the app window: what idle is measured from where the OS idle time can't be read. */
    fun noteInput() { lastInputMs = clock() }

    private val idleWatcher = IdleWatcher({ systemIdleMillis() ?: (clock() - lastInputMs) }, idle::setIdle, clock = clock)

    /** Reads the idle time and tells the relay of a change (the app calls it every [IDLE_CHECK_MS]). */
    fun checkIdle() = idleWatcher.check()

    /** Collapses or expands server category [categoryId] in the Chats tab; remembered on this PC. */
    fun toggleCategory(categoryId: String) {
        updateConfig { c -> c.copy(collapsedCategories = if (categoryId in c.collapsedCategories) c.collapsedCategories - categoryId else c.collapsedCategories + categoryId) }
    }

    /** Who "me" is in chats, voice, spaces and presence: the person when signed in, this PC in device mode, null signed out. */
    fun currentSelfId(): String? =
        if (account.state.value == AccountState.DeviceMode) _config.value.deviceId else account.selfId.value

    /** [currentSelfId] as a flow, for the screens. */
    val selfId: StateFlow<String?> = combine(account.state, account.selfId, _config) { s, id, c -> if (s == AccountState.DeviceMode) c.deviceId else id }
        .stateIn(scope, SharingStarted.Eagerly, currentSelfId())

    private val _myDevices = MutableStateFlow<List<MyDevice>>(emptyList())
    /** This account's signed-in devices (Settings and the Devices tab); [loadMyDevices] fetches them. */
    val myDevices: StateFlow<List<MyDevice>> = _myDevices.asStateFlow()

    private val connected = MutableStateFlow(false)
    private fun statusOf(config: DesktopConfig, up: Boolean) = when {
        RelayUrls.normalize(config.relayUrl) == null -> RelayStatus.NOT_SET
        !up -> RelayStatus.CONNECTING
        else -> RelayStatus.CONNECTED
    }
    /** Live connection state: [RelayEvent.Connected] received and not since dropped. */
    val relayStatus: StateFlow<RelayStatus> = combine(_config, connected, ::statusOf)
        .stateIn(scope, SharingStarted.Eagerly, statusOf(_config.value, false))

    private val _peers = MutableStateFlow<List<Peer>>(emptyList())
    val peers: StateFlow<List<Peer>> = _peers.asStateFlow()

    /** Spaces this device is in: the list, invite code, join flow and admin actions. */
    val spaces = SpacesController(
        api = ::api, scope = scope, serverFeatures = { account.serverFeatures.value },
        onSpacesLoaded = { all -> chats.seedPresence(all); refreshVoiceRooms(all) }, // always the full list: the seed replaces the whole map
        onPeersAffected = { scope.launch { refreshAfterSpaceChange() } },
        onUnauthorized = { scope.launch { recoverUnauthorized(store.read().token) } },
    )

    /** Chat photos, GIFs and files fetched from the relay: an LRU cache in the app data folder `chat-media/`. */
    private val chatMedia = ChatMediaCache(File(dataDir, "chat-media")).also { it.setCapBytes(_config.value.clipCacheBytes) }

    private val _clipCacheBytes = MutableStateFlow(_config.value.clipCacheBytes)
    /** Settings → Keep recent clips: the cache's cap, saved in the config and applied at start-up. */
    val clipCacheBytes: StateFlow<Long> = _clipCacheBytes.asStateFlow()

    /** Keep recent clips changed: saved, and the cache trims to it at once. */
    fun setClipCacheBytes(bytes: Long) {
        writeConfig { it.copy(clipCacheBytes = bytes) }
        chatMedia.setCapBytes(bytes)
        _clipCacheBytes.value = bytes
    }

    /** The cache's cap in force (what [setClipCacheBytes] last applied). */
    fun chatMediaCapBytes(): Long = chatMedia.capBytes

    /** What the cache holds now ("Using 300 MB"). */
    fun chatMediaUsedBytes(): Long = chatMedia.totalBytes()

    /** Settings' *Clear clips*: empties the media cache except what is playing or shown (sign-out wipes that too). */
    fun clearChatMedia() = chatMedia.clearUnused()

    /** Plays chat clips to the player as they stream ([ChatMediaServer]): 127.0.0.1 only, made on first use, closed in [shutdown]. */
    private val mediaServerLock = Any()
    private var mediaServer: ChatMediaServer? = null
    private fun mediaServer(): ChatMediaServer = synchronized(mediaServerLock) { mediaServer ?: ChatMediaServer(chatMedia, ::api).also { mediaServer = it } }

    /** This person's pins in each server (the channel column's "Pinned" group), fed every relay event. */
    val pins = PinsController(::api, scope)

    /** *Pin to top* of channel or voice channel [itemId] in [spaceId]; a refusal shows as the server notice. */
    fun pin(spaceId: String, itemId: String): Job = scope.launch { try { pins.pin(spaceId, itemId) } catch (e: RelayException) { spaces.report(e) } }

    fun unpin(spaceId: String, itemId: String): Job = scope.launch { try { pins.unpin(spaceId, itemId) } catch (e: RelayException) { spaces.report(e) } }

    /** Reads this person's pins in [spaceId] (its column is on screen). */
    fun refreshPins(spaceId: String): Job = scope.launch { pins.refresh(spaceId) }

    /**
     * The chats of this device's spaces; their cache lives in the app data folder `chats/`, sends with files queue in
     * `chat-outbox/`.
     */
    val chats = ChatController(
        api = ::api, store = ChatStore(File(dataDir, "chats").also { it.mkdirs() }), scope = scope,
        outbox = ChatOutbox(File(dataDir, "chat-outbox")), media = chatMedia,
        friendFeatures = { account.friendFeatures.value },
        selfId = ::currentSelfId,
    )

    /** Capture and playout block on the audio devices: their own small pool, closed in [shutdown]. */
    private val audioPool = newAudioDispatcher()

    /** Devices already reported missing: the notice shows once per device. */
    private val missingDevices: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** A chosen device that isn't there: the call (or check) uses the Windows default, and the notice says so, once. */
    private fun deviceMissing(name: String) {
        if (missingDevices.add(name)) _voiceNotice.value = Messages.deviceUnavailable(name)
    }

    private val voiceAudio = newVoiceAudio({ _config.value.voice }, ::deviceMissing)

    /** The learned echo leaks live in the config; reads come from memory (the capture thread asks), writes happen off the audio thread. */
    internal val echoMemory: EchoMemory = object : EchoMemory {
        override fun leakDb(speakerKey: String): Float? = _config.value.echoLeaks[speakerKey]
        override fun remember(speakerKey: String, leakDb: Float) {
            writeConfig { it.copy(echoLeaks = it.echoLeaks + (speakerKey to leakDb)) }
        }
    }

    /** Voice rooms: the PC is push to talk by default (hold ` or the on-screen button); one room at a time. */
    val voice = VoiceController(
        apiProvider = { api() ?: throw RelayException(RelayErrorKind.NETWORK, "no relay configured") },
        scope = scope, audio = voiceAudio, selfId = ::currentSelfId,
        openMicByDefault = false, audioDispatcher = audioPool.asCoroutineDispatcher(), echoMemory = echoMemory,
    ).also { it.setClarity(_config.value.voice) }

    /** The settings' microphone check: ten seconds of the microphone through noise removal, shown as two levels. Not offered in a call. */
    val micCheck = MicCheck(voiceAudio, { _config.value.voice }, scope, audioDispatcher = audioPool.asCoroutineDispatcher())

    fun startMicCheck() { if (voice.active.value == null) micCheck.start() }

    private var voicePersist: Job? = null

    /** Writes the voice settings to disk now (a pending debounced write included). */
    fun flushVoiceSettings() {
        voicePersist?.cancel()
        voicePersist = null
        val live = _config.value
        // Under the settings lock like every write (C16); no adopt: the voice settings in memory are the newest.
        synchronized(configLock) { if (store.read().voice != live.voice) store.update { it.copy(voice = live.voice) } }
    }

    /**
     * Applies the voice settings now, in a call too, and saves them once they stop changing (a slider drag is many
     * changes). A new microphone or speaker reopens the call's devices (and a running mic check); when that can't be done the call
     * stays on the old ones and the notice says so.
     */
    fun setVoiceSettings(next: VoiceClaritySettings) {
        val settings = next.clamped()
        val old = _config.getAndUpdate { it.copy(voice = settings) }.voice
        if (settings == old) return
        voice.setClarity(settings)
        voicePersist?.cancel()
        voicePersist = scope.launch { delay(VOICE_PERSIST_MS); flushVoiceSettings() }
        val micChanged = settings.microphone != old.microphone
        val speakerChanged = settings.speaker != old.speaker
        if (!micChanged && !speakerChanged) return
        if (micCheck.levels.value != null) micCheck.start()
        if (voice.active.value != null && !voice.switchDevices()) {
            // Which of the two failed isn't known: name the device only when just one was changed.
            val chosen = if (micChanged && !speakerChanged) settings.microphone else if (speakerChanged && !micChanged) settings.speaker else null
            _voiceNotice.value = Messages.deviceSwitchFailed(chosen)
        }
    }

    private val _voiceNotice = MutableStateFlow<String?>(null)
    /** Why the last voice session ended (or a room action failed), as a sentence; null once dismissed or on joining. */
    val voiceNotice: StateFlow<String?> = _voiceNotice.asStateFlow()
    fun dismissVoiceNotice() { _voiceNotice.value = null }

    init {
        // Signed out (a reset, Sign out): the call ended with the relay's "removed"; Welcome shows, not that notice.
        scope.launch { voice.notices.collect { if (account.state.value !is AccountState.SignedOut) _voiceNotice.value = it } }
    }

    private fun refreshVoiceRooms(spaces: List<Space>) {
        scope.launch {
            try { voice.refresh(spaces) } catch (e: CancellationException) { throw e } catch (_: Exception) { /* the next change or reconnect tries again */ }
        }
    }

    fun joinVoice(room: VoiceRoom) { micCheck.stop(); _voiceNotice.value = null; voice.join(room) }

    /** DM and group DM calls: the ringing cards, "Calling {name}…" and group calls; their rooms join through [joinVoice]. */
    val calls = CallController(::api, scope, joinRoom = ::joinVoice, leaveRoom = { voice.leave() }, selfId = ::currentSelfId)

    init {
        // A ring: the card shows (TrayApp) and a tray notification says who is calling.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            calls.rings.collect { notify(Messages.isCalling(nicknames.get(it.from.deviceId) ?: it.from.name)) }
        }
        // A group DM's call someone else started: a tray notification ("{group}: Call in progress · Join"), no ringing.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            calls.groupCallsStarted.collect { notify(groupCallNotice(it.chatId)) }
        }
        // "Calling {name}…" goes when its voice session ends.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            voice.active.map { it?.roomId }.distinctUntilChanged().collect(calls::onVoiceRoom)
        }
    }

    /** "{group}: Call in progress · Join", the group named as the Chats tab names it (just the line while it isn't known). */
    private fun groupCallNotice(chatId: String): String {
        val chat = chats.chats.value.firstOrNull { it.id == chatId } ?: return Messages.CALL_IN_PROGRESS_JOIN
        val name = chatDisplayName(chat, chats.members(chatId).value, currentSelfId()) { p -> nicknames.get(p.deviceId) ?: p.name }
        return Messages.groupCallNotification(name)
    }

    /** The relay's call events (ringing, answered, ended, group calls in progress). */
    fun onCallEvent(e: RelayEvent) = calls.onEvent(e)

    private val _friendsNotice = MutableStateFlow<String?>(null)
    /** The last failed friends, DM or call action, as a sentence; null once dismissed. */
    val friendsNotice: StateFlow<String?> = _friendsNotice.asStateFlow()
    fun dismissFriendsNotice() { _friendsNotice.value = null }

    /** Runs a friends, DM or call action in the controller's scope; a refusal shows as [friendsNotice]. */
    private fun friendsCall(block: suspend () -> Unit): Job = scope.launch {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: RelayException) {
            _friendsNotice.value = Messages.friendError(e)
        }
    }

    /** *Send request* on Add Friend: the line to show under the field ([Messages.FRIEND_REQUEST_SENT], or why not). */
    suspend fun sendFriendRequest(username: String): String = try {
        scope.async { friends.sendRequest(username) }.await()
    } catch (e: RelayException) {
        Messages.friendError(e)
    }

    fun acceptFriend(requestId: String) = friendsCall { friends.accept(requestId) }
    fun declineFriend(requestId: String) = friendsCall { friends.decline(requestId) }
    fun cancelFriendRequest(requestId: String) = friendsCall { friends.cancel(requestId) }
    fun unfriend(personId: String) = friendsCall { friends.unfriend(personId) }
    fun block(personId: String) = friendsCall { friends.block(personId); chats.refresh() }
    fun unblock(personId: String) = friendsCall { friends.unblock(personId); chats.refresh() }

    /** *Message* on a friend: opens the DM with them on the Chats tab. */
    fun messageFriend(friend: Peer): Job = friendsCall {
        val dm = chats.openDm(friend.deviceId)
        showChat(dm)
        openWindow(MainTab.CHATS)
    }

    /** *Call* on a friend: rings them from the DM with them. */
    fun callFriend(friend: Peer): Job = friendsCall {
        val dm = chats.openDm(friend.deviceId)
        calls.call(dm, nicknames.get(friend.deviceId) ?: friend.name)
    }

    /** *Call* in a DM (rings the other person) or *Start call* in a group DM; [name] names the call's room. */
    fun callChat(chat: ChatSummary, name: String): Job = friendsCall { calls.call(chat, name) }

    /** *Join* on a group DM's call in progress. */
    fun joinGroupCall(chatId: String, name: String) = calls.join(chatId, name)

    fun acceptCall(call: IncomingCall): Job = friendsCall { calls.accept(call, nicknames.get(call.from.deviceId) ?: call.from.name) }
    fun declineCall(call: IncomingCall): Job = friendsCall { calls.decline(call) }

    /** *New DM* / *New group DM*: one friend opens the DM with them, more make a group DM (named [name], if given). */
    fun startDirect(people: List<Peer>, name: String?): Job = friendsCall {
        val chat = if (people.size == 1) chats.openDm(people.single().deviceId) else chats.createGroupDm(people.map { it.deviceId }, name)
        showChat(chat)
    }

    /** A member adds their friends [people] to group DM [chatId]. */
    fun addToGroupDm(chatId: String, people: List<Peer>): Job = friendsCall { people.forEach { chats.addGroupDmMember(chatId, it.deviceId) } }

    /** Makes a voice channel; from the New channel dialog of a category ([categoryId]) it then moves into that category. */
    fun createVoiceRoom(spaceId: String, name: String, categoryId: String? = null) = voiceCall {
        val made = voice.createRoom(spaceId, name)
        if (categoryId != null && made.categoryId != categoryId) spaces.placeRoom(made.id, categoryId = categoryId)
    }
    fun renameVoiceRoom(id: String, name: String) = voiceCall { voice.renameRoom(id, name) }
    fun deleteVoiceRoom(id: String) = voiceCall { voice.deleteRoom(id) }

    private fun voiceCall(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: RelayException) {
                _voiceNotice.value = e.userMessage ?: Messages.chatError(e)
            }
        }
    }

    /** What the chat bubbles show: attachments through [chatMedia], fetched with the current relay connection. */
    val chatMediaSource: ChatMediaSource = object : ChatMediaSource {
        private fun relay() = api() ?: throw RelayException(RelayErrorKind.NETWORK, "no relay")
        override suspend fun thumbnail(att: Attachment): File? = chatMedia.thumbnail(att, relay())
        override suspend fun file(att: Attachment): File = chatMedia.get(att, relay())
        override suspend fun video(att: Attachment, onProgress: (Long, Long) -> Unit): File = chatMedia.get(att, relay(), onProgress)
        override fun streamUrl(att: Attachment): String? = try { mediaServer().url(att) } catch (_: Exception) { null }
        override suspend fun poster(att: Attachment): File? = chatMedia.poster(att, relay())
        override fun pin(fileId: String) = chatMedia.pin(fileId)
        override fun unpin(fileId: String) = chatMedia.unpin(fileId)
        override val connects: StateFlow<Int> get() = chats.connects
    }

    private val _selectedChat = MutableStateFlow<String?>(null)
    /** The chat on screen; it outlives the window, so *New chat…* elsewhere can open the chat it made. */
    val selectedChat: StateFlow<String?> = _selectedChat.asStateFlow()

    private val _selectedServer = MutableStateFlow<String?>(null)
    /** The server the rail has open; null is Home (friends and DMs). */
    val selectedServer: StateFlow<String?> = _selectedServer.asStateFlow()

    /** The chat last open in each server (and at Home, under [HOME_KEY]): the rail goes back to it. */
    private val lastChatIn = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Servers listed at least once: one that then goes from the list was left, deleted or kicked from. */
    private val seenServers: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * Opens [chatId]; a chat of a server also opens that server on the rail, a DM opens Home. A chat not listed yet
     * (just made) leaves the rail as it is.
     */
    fun selectChat(chatId: String?) {
        _selectedChat.value = chatId
        val chat = chatId?.let { id -> chats.chats.value.firstOrNull { it.id == id } } ?: return
        showChat(chat)
    }

    /** Opens [chat] and its server (Home for a DM or group DM), remembering it as that server's last chat. */
    fun showChat(chat: ChatSummary) {
        _selectedChat.value = chat.id
        val server = if (isDirect(chat)) null else chat.spaceId
        _selectedServer.value = server
        lastChatIn[server ?: HOME_KEY] = chat.id
    }

    /**
     * Opens server [id] on the rail (null: Home) with the chat last open there, else (in a server) its first channel in
     * list order. Home with no DM remembered opens no chat: the Friends page shows.
     */
    fun selectServer(id: String?) {
        _selectedServer.value = id
        val listed = chats.chats.value
        val remembered = lastChatIn[id ?: HOME_KEY]?.takeIf { c -> listed.any { it.id == c && (id == null) == isDirect(it) && (id == null || it.spaceId == id) } }
        _selectedChat.value = remembered ?: id?.let(::firstChatOf)
    }

    /** Server [id]'s first open channel this PC is in, in list order (categories, then position); else its first chat. */
    private fun firstChatOf(id: String): String? {
        val mine = chats.chats.value.filter { it.spaceId == id && !isDirect(it) }
        val space = spaces.spaces.value.firstOrNull { it.id == id }
        val ordered = if (space != null && serverFeatures.value && space.categories.isNotEmpty()) categoryTree(space, mine, emptyList()).flatMap { it.chats }
        else chatSections(mine).let { it.channels + it.privateChats }
        return (ordered.firstOrNull { it.kind == ChatKind.OPEN && it.member } ?: ordered.firstOrNull())?.id
    }

    private val _memberPaneShown = MutableStateFlow(true)
    /** The member pane's toggle (it also hides below 1000 px); not saved. */
    val memberPaneShown: StateFlow<Boolean> = _memberPaneShown.asStateFlow()
    fun toggleMemberPane() { _memberPaneShown.update { !it } }

    init {
        // A server that leaves the list (left, deleted, kicked from) while open: the rail moves to the first one left, else Home.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            spaces.spaces.collect { list ->
                val ids = list.mapTo(HashSet()) { it.id }
                seenServers += ids
                val open = _selectedServer.value
                if (open != null && open !in ids && open in seenServers) {
                    seenServers -= open
                    selectServer(list.firstOrNull()?.id)
                }
            }
        }
    }

    /** Set by the Chats tab while a dialog or the image viewer covers the conversation: Ctrl+V then sends nothing. */
    @Volatile var chatOverlayOpen = false

    /** Where Ctrl+V on the Chats tab sends files: the chat on screen if this device is in it and nothing covers it, else null. */
    fun chatPasteTarget(): String? =
        if (chatOverlayOpen) null else chats.chats.value.firstOrNull { it.id == _selectedChat.value && it.member }?.id

    private val _chatNotice = MutableStateFlow<String?>(null)
    /** The last failed chat action, as a sentence; null once dismissed. */
    val chatNotice: StateFlow<String?> = _chatNotice.asStateFlow()
    fun dismissChatNotice() { _chatNotice.value = null; _chatInfo.value = null }

    private val _chatInfo = MutableStateFlow<String?>(null)
    /** The last chat download's result ("Saved to …"); null once dismissed. Failures go to [chatNotice]. */
    val chatInfo: StateFlow<String?> = _chatInfo.asStateFlow()

    /** Sends [files] (folders as their files) to [chatId]; they upload in the background and show as pending sends. */
    fun sendChatFiles(chatId: String, files: List<File>) {
        if (files.isEmpty()) return
        scope.launch { chatCall { send(chatId, null, files, DesktopVideoThumbnailer) } }
    }

    /** Saves [attachments] of [m] into the save folder (see [saveChatFiles]); the result shows as [chatInfo] or [chatNotice]. */
    fun downloadChatFiles(m: ChatMessage, attachments: List<Attachment>) {
        if (attachments.isEmpty()) return
        scope.launch { saveChatFiles(m, attachments) }
    }

    /**
     * Saves [attachments] of [m] into the save folder, with the catch rules: safe names, a free name next to existing
     * files ("name (1).ext"), a sent folder under one free top-folder name, and the Mark of the Web. Then shows
     * "Saved to {folder}", or the failure ("Message deleted") as the notice.
     */
    internal suspend fun saveChatFiles(m: ChatMessage, attachments: List<Attachment>) {
        _chatInfo.value = null
        _chatNotice.value = null // an earlier failure would hide "Saved to"
        try {
            val root = withContext(Dispatchers.IO) { _config.value.saveDirFile() }
            val folders = HashMap<String, File>()
            for (att in attachments) {
                val path = att.relativePath?.let(::safeRelativePath)?.split('/')
                val dir = if (path == null || path.size < 2) root else {
                    val top = folders.getOrPut(path.first()) { withContext(Dispatchers.IO) { File(root, freeFolderName(root, path.first())).apply { mkdirs() } } }
                    File(top, path.subList(1, path.size - 1).joinToString("/")).also { withContext(Dispatchers.IO) { it.mkdirs() } }
                }
                val target = withContext(Dispatchers.IO) { uniqueTarget(dir, path?.last() ?: safeFileName(att.name)) }
                chats.download(m.chatId, att, target)
                withContext(Dispatchers.IO) { markDownloaded(target) }
            }
            _chatInfo.value = Messages.savedTo(root.path)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RelayException) {
            _chatNotice.value = e.userMessage ?: Messages.chatError(e)
        } catch (e: Exception) {
            _chatNotice.value = "Couldn't save ${attachments.first().name}: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    /** [name], or "name (1)", "name (2)", … if a file or folder of that name is in [root] already. */
    private fun freeFolderName(root: File, name: String): String =
        generateSequence(1) { it + 1 }.map { "$name ($it)" }.let { sequenceOf(name) + it }.first { !File(root, it).exists() }

    /**
     * Runs a chat action in the controller's scope, so closing the window cannot cancel it half way; a refusal becomes
     * [chatNotice] and the result is null.
     */
    suspend fun <T> chatCall(block: suspend ChatController.() -> T): T? = scope.async {
        try {
            chats.block()
        } catch (e: RelayException) {
            _chatNotice.value = Messages.chatError(e)
            null
        }
    }.await()

    /** Creates a chat in [space] and shows it. */
    fun createChat(space: Space, name: String) {
        scope.launch { chatCall { createChat(space.id, name) }?.let { showChat(it); openWindow(MainTab.CHATS) } }
    }

    /** Creates an open channel in [space] and shows it; a category's "+" ([categoryId]) then moves it into that category. */
    fun createChannel(space: Space, name: String, categoryId: String? = null) {
        scope.launch {
            val made = chatCall { createChannel(space.id, name) } ?: return@launch
            showChat(made)
            openWindow(MainTab.CHATS)
            if (categoryId != null && made.categoryId != categoryId) spaces.placeChat(made.id, categoryId = categoryId)
        }
    }

    /** Drops every chat, its cache and the screen state: after a re-registration or relay switch none of it is this device's any more. */
    /** Forgets the chats here; [keepQueue] keeps the queued sends (a forced sign-out, ruling R-F-A1). */
    private fun clearChats(keepQueue: Boolean = false) {
        chats.clear(keepQueue)
        pins.clear()
        friends.clear()
        calls.clear()
        deletePlayerCopies(playerCopies)
        _selectedChat.value = null
        _chatNotice.value = null
        _chatInfo.value = null
    }

    init {
        deletePlayerCopies(playerCopies) // a run that ended without deleting them (deleteOnExit misses a crash)
        // Always on, and started before the first refresh: with no collector a new message would be dropped, not notified.
        scope.launch(start = CoroutineStart.UNDISPATCHED) { chats.newMessages.collect(::onIncomingChatMessage) }
        // Ruling CM-R7: a file the relay refused as too large is named; the rest of its send went on.
        scope.launch(start = CoroutineStart.UNDISPATCHED) { chats.sendNotices.collect { _chatNotice.value = it } }
    }

    /** A message in a chat that isn't open: a tray notification, unless that chat is open in the visible Chats tab. */
    internal fun onIncomingChatMessage(m: IncomingMessage) {
        if (chats.openChat.value == m.chatId && mainWindowVisible && mainWindowTab == MainTab.CHATS) return
        val name = nicknames.get(m.authorId) ?: m.authorName
        if (m.direct && !m.mentionedMe) return notify(Messages.dmNotification(name, m.text))
        notify(if (m.mentionedMe) Messages.mentionNotification(name, m.chatName, m.text) else Messages.chatNotification(name, m.chatName, m.text))
    }

    /** The guest room this device owns: its link, countdown, guest and the list of what was exchanged. */
    val guestRoom = GuestRoomController(
        api = ::api, relayUrl = { RelayUrls.normalize(_config.value.relayUrl) ?: "" },
        secrets = guestRoomSecretStore(File(dataDir, "guest-room.json")),
        scope = scope, clock = System::currentTimeMillis,
    )

    private val _send = MutableStateFlow(SendState())
    /** The send queue lives here, not in a window, so closing the window keeps it. */
    val send: StateFlow<SendState> = _send.asStateFlow()

    fun updateSend(change: (SendState) -> SendState) {
        _send.update(change)
    }

    /** Set by the main window while it is shown; then results appear in the window instead of as tray notifications. */
    var mainWindowVisible: Boolean
        get() = _showing.value
        set(v) = synchronized(windowLock) { shown = v; if (!v) minimized = false; _showing.value = shown && !minimized }

    private val windowLock = Any()
    private var shown = false
    private var minimized = false
    private val _showing = MutableStateFlow(false)
    /** True while the main window is shown and not minimised: the one rule for "the user can see it" (notifications, read marks). */
    val windowShowing: StateFlow<Boolean> = _showing.asStateFlow()

    init {
        // Ruling CM-R2: the window coming back is a moment to retry sends held back by a network loss (Connected also does).
        scope.launch { windowShowing.collect { if (it) chats.resumeSends() } }
    }

    /** The window was minimised or restored; a minimised window counts as not visible. */
    fun setWindowMinimized(min: Boolean) = synchronized(windowLock) { minimized = min; _showing.value = shown && !minimized }

    /** The tab the main window is showing; a send result appears in the window only while this is [MainTab.SEND]. */
    @Volatile var mainWindowTab: MainTab = MainTab.SEND

    private val _openRequests = MutableSharedFlow<MainTab>(extraBufferCapacity = 4)
    /** Asks the UI to show the main window on a tab. */
    val openRequests: SharedFlow<MainTab> = _openRequests

    fun openWindow(tab: MainTab = MainTab.SEND) {
        _openRequests.tryEmit(tab)
    }

    private fun syncTargets() = _send.update { it.withTargets(_peers.value, _config.value.lastPhoneId, _config.value.lastSpaceId) }

    private val _tooltip = MutableStateFlow(TOOLTIP_IDLE)
    val tooltip: StateFlow<String> = _tooltip.asStateFlow()

    private val _pairRequest = MutableStateFlow<RelayEvent.PairRequested?>(null)
    val pairRequest: StateFlow<RelayEvent.PairRequested?> = _pairRequest.asStateFlow()

    /** Name of the device just paired, for the pairing window. */
    private val _pairedWith = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val pairedWith: SharedFlow<String> = _pairedWith

    /** Emits when this device's shown code was used up by a request it rejected, so the pair window shows a fresh one. */
    private val _codeUsedUp = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val codeUsedUp: SharedFlow<Unit> = _codeUsedUp

    private val _notifications = MutableSharedFlow<String>(extraBufferCapacity = 32)
    val notifications: SharedFlow<String> = _notifications

    private val clientLock = Any()
    private var client: RelayApi? = null
    private var clientUrl: String? = null
    private var serviceJob: Job? = null
    private val serviceSwitch = Mutex()

    private val seen = FileSeenDeliveries(File(dataDir, "seen.json"))
    private val outbox = Outbox(
        JsonFileStore(File(dataDir, "outbox.json"), ListSerializer(OutgoingFiles.serializer())) { emptyList() },
        api = { api() ?: throw RelayException(RelayErrorKind.NETWORK, "no relay configured") },
        open = ::openAt,
    )
    private val outboxRunning = Mutex()
    @Volatile private var outboxAgain = false
    @Volatile private var retryScheduled = false

    fun notify(message: String) {
        _notifications.tryEmit(message)
    }

    /**
     * The relay client for the configured URL, or null while no valid relay is set. A hand-edited config with plain
     * http to a remote host (or any URL [RelayUrls.normalize] rejects) gets no client; Settings shows the error.
     */
    fun api(): RelayApi? = synchronized(clientLock) {
        val url = RelayUrls.normalize(_config.value.relayUrl) ?: return null
        if (client == null || clientUrl != url) {
            (client as? AutoCloseable)?.close()
            val token = { store.read().token }
            client = apiFactory?.invoke(url, token) ?: RelayClient.create(url, appVersion(), onAuthError = { authErrorFrom(url, it) }, token = token)
            clientUrl = url
            // The relay's version header (any response) tells the updater whether this relay is older than the app.
            relayVersionJob?.cancel()
            relayVersionJob = (client as? RelayClient)?.let { c ->
                scope.launch { c.relayVersion.filterNotNull().collect(updater::onRelayVersion) }
            }
        }
        client
    }

    /** The relay's per-file limit, null until it has answered. */
    fun maxFileBytes(): Long? = (api() as? RelayClient)?.maxFileBytes?.value

    /**
     * An auth refusal from the relay client built for [url]: ignored once the relay address changed, so a late refusal
     * from the old relay can't revoke a session made on the new one.
     */
    internal fun authErrorFrom(url: String, code: String) {
        if (RelayUrls.normalize(_config.value.relayUrl) == url) account.onAuthError(code)
    }

    private fun updateConfig(change: (DesktopConfig) -> DesktopConfig): DesktopConfig =
        writeConfig(change).also { syncTargets() } // the voice settings in memory may be ahead of the disk (see [setVoiceSettings])

    // ---- service ------------------------------------------------------------------------------------------------

    fun start() {
        scope.launch { restartService() }
        scope.launch { while (true) { checkIdle(); delay(IDLE_CHECK_MS) } }
        scope.launch {
            updater.cleanOld() // installers left by an earlier run (the update it installed, or one never installed)
            updater.start()
        }
    }

    private val installing = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Install (banner or tray): downloads the update (from `Available`, or `Failed` to try again); once it is `Ready`,
     * starts the installer and exits the app. An installer that won't start leaves `Failed` with the reason. A second
     * tap while this runs does nothing.
     */
    /**
     * The user asked to check for updates now (Settings or the tray). [updateCheck] says what was found; a found update
     * also shows the usual banner and tray item. With [notifyResult] (the tray) the answer is also a notification.
     */
    fun checkForUpdates(notifyResult: Boolean = false): Job = scope.launch {
        _updateCheck.value = Messages.CHECKING_FOR_UPDATES
        val message = when (val r = updater.checkNow()) {
            is CheckResult.Available -> Messages.updateAvailable(r.version)
            CheckResult.UpToDate -> Messages.upToDate(appVersion())
            CheckResult.Failed -> Messages.CHECK_FAILED
        }
        _updateCheck.value = message
        if (notifyResult) notify(message)
    }

    fun installUpdate(): Job = scope.launch {
        if (!installing.compareAndSet(false, true)) return@launch
        try {
            val s = updater.state.value
            if (s is UpdateState.Available || s is UpdateState.Failed) updater.download()
            val ready = updater.state.value as? UpdateState.Ready ?: return@launch
            try {
                withContext(Dispatchers.IO) { installer.launch(ready.file) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                updater.installFailed(INSTALLER_DIDNT_START)
                return@launch
            }
            exitApp()
        } finally {
            installing.set(false)
        }
    }

    private suspend fun restartService() = serviceSwitch.withLock {
        serviceJob?.cancelAndJoin()
        serviceJob = scope.launch { serviceLoop() }
    }

    init {
        // Signed out or a PIN to change, from anywhere (another device, an admin's reset, the relay updating): stop the
        // service, whose events stream may still be open on the old token; it starts again and waits on Welcome.
        scope.launch {
            account.state.map(::canRun).distinctUntilChanged().drop(1).collect { runnable ->
                if (!runnable) serviceSwitch.withLock { if (serviceJob != null) { serviceJob?.cancelAndJoin(); serviceJob = scope.launch { serviceLoop() } } }
            }
        }
    }

    /** The service runs in device mode and signed in; on Welcome or Change PIN the relay refuses everything else. */
    private fun canRun(s: AccountState) = s == AccountState.DeviceMode || s is AccountState.SignedIn

    private suspend fun serviceLoop() {
        while (true) {
            _config.first { RelayUrls.normalize(it.relayUrl) != null }
            val api = api() ?: continue
            var token: String? = null
            try {
                account.refresh() // the relay's mode, asked at every (re)start; a reconnect asks again (onAccountEvent)
                when (account.state.value) {
                    AccountState.DeviceMode -> ensureRegistered(store, api, ::writeConfig) // device mode only
                    is AccountState.SignedIn -> {}
                    else -> {
                        // Welcome or Change PIN: the events stream starts again once signed in (it stopped for good).
                        account.state.first(::canRun)
                        continue
                    }
                }
                token = _config.value.token
                refreshPeers()
                spaces.refresh()
                kickOutbox()
                CatchService(
                    api,
                    InboxDrainer(api, seen, catcher(api)::handle),
                    onPairRequest = { onPairRequested(it) },
                    // Also after unpair, space change and space deletion events: the refreshed list decides which nicknames still have a link.
                    onPeersChanged = { refreshAfterSpaceChange() },
                    afterDrain = { cleanStagingFolder(api) },
                    onConnected = { kickOutbox(); guestRoom.restore() },
                    onConnectionChange = { connected.value = it },
                    onSpaceChanged = { spaces.refresh() },
                    onChatEvent = chats::onEvent,
                    onVoiceEvent = voice::onEvent,
                    onFriendsEvent = friends::onEvent,
                    onCallEvent = ::onCallEvent,
                    onPinsEvent = pins::onEvent,
                    onSpaceDeleted = { onSpaceDeleted(it.space) },
                    onGuestRoomEvent = ::onGuestRoomEvent,
                    onUpdateAvailable = updater::onUpdateAvailable,
                    onAccountEvent = { account.onEvent(it); idle.onEvent(it) },
                ).run()
                if (!canRun(account.state.value)) continue // the relay asked to sign in: Welcome, then start again
                delay(RETRY_DELAY_MS) // the events flow ended (client closed): start over
            } catch (e: CancellationException) {
                throw e
            } catch (e: RelayException) {
                if (!canRun(account.state.value)) continue // signed out or a PIN to change: wait for it, not 30 s
                if (e.kind == RelayErrorKind.UNAUTHORIZED) {
                    if (!reRegisterIfStill(token)) delay(RETRY_DELAY_MS)
                } else {
                    delay(RETRY_DELAY_MS)
                }
            } catch (e: Exception) {
                delay(RETRY_DELAY_MS)
            }
        }
    }

    private fun catcher(api: RelayApi) = DesktopCatcher(
        api, TabOpener(),
        saveDir = { _config.value.saveDirFile() },
        notify = { notify(it) },
        history = history,
        openLinks = { _config.value.openLinksOnArrival },
        displayName = nicknames::displayName,
        recordGuest = guestRoom::record,
    )

    private suspend fun cleanStagingFolder(api: RelayApi) {
        try {
            val keep = api.inbox().flatMap { d -> d.files.map { it.id } }.toSet()
            cleanStaging(File(_config.value.saveDirFile(), ".mjolnir-partial"), keep)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // next drain tries again
        }
    }

    private val reRegistering = Mutex()

    /**
     * Re-registers after the relay rejected [rejectedToken], unless another caller already replaced it.
     * Returns false only when re-registering failed (e.g. no connection).
     */
    private suspend fun reRegisterIfStill(rejectedToken: String?): Boolean = reRegistering.withLock {
        // Device mode only: on an accounts relay a revoked token means Welcome (AccountController), never a new device.
        // False, so a caller that still can run waits its usual delay rather than retrying hot.
        if (account.state.value != AccountState.DeviceMode) return@withLock false
        val api = api() ?: return@withLock false
        if (store.read().token != rejectedToken) return@withLock true
        try {
            reRegister(store, api, ::writeConfig)
            nicknames.clear() // the new registration has no pairings
            spaces.clear()
            clearChats()
            setPeers(emptyList())
            notify(Messages.RESET)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    /** UNAUTHORIZED seen outside the service loop: re-register (once), then restart the service. */
    private suspend fun recoverUnauthorized(rejectedToken: String?) {
        reRegisterIfStill(rejectedToken)
        restartService()
    }

    private fun setPeers(peers: List<Peer>) {
        _peers.value = peers
        syncTargets()
    }

    /** Reloads the peer list; true only when the relay answered (a failure keeps the old list). */
    suspend fun refreshPeers(): Boolean {
        val api = api() ?: return false
        val token = store.read().token
        try {
            setPeers(api.peers())
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: RelayException) {
            if (e.kind == RelayErrorKind.UNAUTHORIZED) scope.launch { recoverUnauthorized(token) }
        } catch (e: Exception) {
            // keep the old list
        }
        return false
    }

    // ---- outbox -------------------------------------------------------------------------------------------------

    /** Processes every queued item; concurrent kicks coalesce into one more pass. */
    fun kickOutbox() {
        outboxAgain = true
        scope.launch {
            if (!outboxRunning.tryLock()) return@launch
            try {
                while (outboxAgain) {
                    outboxAgain = false
                    for (item in outbox.pending()) {
                        try {
                            processItem(item)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            scheduleRetry() // e.g. a local I/O error reading the queue
                        }
                    }
                }
            } finally {
                outboxRunning.unlock()
            }
            if (outboxAgain) kickOutbox()
        }
    }

    private suspend fun processItem(item: OutgoingFiles) {
        if (api() == null) return
        val token = store.read().token
        val name = displayName(item.files)
        val to = nicknames.get(item.to) ?: item.toName // the outbox keeps the real name; a nickname may have changed since
        val toGuest = isGuest(item.to)
        var unauthorized = false
        val result = try {
            outbox.process(item.id, onUnauthorized = { unauthorized = true }) { done, total ->
                val pct = if (total <= 0) 100 else (done * 100 / total).toInt()
                _tooltip.value = "Mjolnir: sending $name… $pct%"
                if (toGuest) recordSentToGuest(item, progress = done to total)
            }
        } finally {
            _tooltip.value = TOOLTIP_IDLE
        }
        when (result) {
            is OutboxResult.Done -> {
                if (toGuest) recordSentToGuest(result.item, progress = null)
                notify(Messages.sent(0, item.files.size, to, item.spaceName))
            }
            is OutboxResult.Retry -> {
                // A revoked token keeps the send (ruling R-A1c). Device mode registers again, as it always has; on an
                // accounts relay the refusal already showed Welcome, and the send goes once signed in.
                if (unauthorized && account.state.value == AccountState.DeviceMode) recoverUnauthorized(token)
                scheduleRetry()
            }
            is OutboxResult.Failed -> {
                if (toGuest) recordSentToGuest(result.item, progress = null, failed = true)
                notify(Messages.notSent(result.message ?: Messages.failureReason(result.kind, to)))
            }
        }
    }

    // ---- guest room ---------------------------------------------------------------------------------------------

    internal fun onGuestRoomEvent(e: RelayEvent) {
        val room = guestRoom.state.value as? GuestRoomUi.Open
        guestRoom.onEvent(e)
        if (e is RelayEvent.GuestJoined && room != null && room.roomId == e.roomId && room.guest == null) notify("Guest joined")
    }

    private fun isGuest(deviceId: String) = (guestRoom.state.value as? GuestRoomUi.Open)?.guest?.deviceId == deviceId

    /**
     * Shows [item] (sent to the guest) in the room's exchange list: one row with its progress while uploading, then one
     * row per top-level file or folder. The first row keeps the progress row's id, so it replaces it. With [failed] the
     * first row says so instead of staying at its last progress.
     */
    private fun recordSentToGuest(item: OutgoingFiles, progress: Pair<Long, Long>?, failed: Boolean = false) {
        val units = item.files.groupBy { topFolder(it.relativePath) ?: it.relativePath }.entries.toList()
        if (failed) {
            guestRoom.record(Exchanged("out:${item.id}:0", false, units.first().key, "Couldn't send", null, false, null))
            return
        }
        if (progress != null) {
            val (done, total) = progress
            val fraction = if (total > 0) done.toFloat() / total else 1f
            val (title, _) = units.first()
            guestRoom.record(Exchanged("out:${item.id}:0", false, title, "${Messages.size(done)} of ${Messages.size(total)} · ${(fraction * 100).toInt()}%", fraction, false, null))
            return
        }
        units.forEachIndexed { i, (title, files) ->
            val bytes = files.sumOf { it.sizeBytes }
            val detail = if (files.first().relativePath.contains('/')) "Folder · ${files.size} ${if (files.size == 1) "file" else "files"} · ${Messages.size(bytes)}" else Messages.size(bytes)
            guestRoom.recordSent("out:${item.id}:$i", title, detail, files.mapNotNull { it.ref?.id }.toSet())
        }
    }

    /** Sends files and folders to the guest of the open room through the normal outbox; with no guest yet, nothing is sent. */
    fun sendToGuest(files: List<File>): Job = scope.launch {
        val guest = (guestRoom.state.value as? GuestRoomUi.Open)?.guest ?: return@launch
        val scan = withContext(Dispatchers.IO) { scanFiles(files) }
        // The queue's own rules (duplicates, size limit) apply, but to this send alone, not to what is queued on the Send tab.
        val staged = SendState().withScanned(scan, maxFileBytes())
        staged.notice?.let { notify(it) }
        if (staged.files.isEmpty()) return@launch
        val result = send(guest, emptyList(), staged.files)
        if (result.message.isNotBlank()) notify(result.message)
    }

    private fun scheduleRetry() {
        if (retryScheduled) return
        retryScheduled = true
        scope.launch {
            delay(RETRY_DELAY_MS)
            retryScheduled = false
            kickOutbox()
        }
    }

    // ---- actions ------------------------------------------------------------------------------------------------

    /**
     * Sends the checked links and all files of the queue to the chosen target, in [scope]. Afterwards the sent links
     * and files leave the queue; unchecked links stay.
     */
    fun sendSelected(): Job {
        var started: SendState? = null
        _send.update { s ->
            // Atomic with the flag, so two clicks cannot both start (the lambda may rerun: always reassign).
            started = if (s.sending || s.target == null || !s.canSend) null else s
            if (started != null) s.copy(sending = true) else s
        }
        val s = started ?: return Job().apply { complete() }
        val target = s.target!!
        val tabs = s.tabs()
        val files = s.selectedFiles
        return scope.launch {
            try {
                val r = try {
                    send(target, tabs, files)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) { // a local failure, e.g. writing outbox.json
                    SendResult(Messages.notSent(Messages.failureReason(RelayErrorKind.SERVER, nicknames.displayName(target))), emptyList(), false)
                }
                val sentUrls = r.sentTabs.map { it.url }.toSet()
                updateSend { cur ->
                    val kept = if (r.filesQueued) cur.copy(files = cur.files - files.toSet(), selected = cur.selected - files.mapTo(HashSet()) { uploadUnitKey(it) }) else cur
                    kept.withoutLinks(sentUrls).withoutStaleRow().copy(notice = r.message)
                }
                // Only the Send tab shows the notice itself; any other tab, or no window, gets a tray notification.
                if (!(mainWindowVisible && mainWindowTab == MainTab.SEND)) notify(r.message)
            } finally {
                updateSend { it.copy(sending = false) }
            }
        }
    }

    /**
     * Explorer's *Send to*, the Windows Share panel or a second launch: queues [paths] (scanned off the UI thread) and the
     * links in [sharedText], aims at the last target and shows the Send tab. Nothing is sent until the user says so.
     */
    fun handOff(paths: List<File>, sharedText: String? = null): Job = scope.launch {
        val scan = withContext(Dispatchers.IO) { scanFiles(paths) }
        updateSend { s ->
            val last = _config.value.lastPhoneId
            (if (last != null) s.selectTarget(last, _config.value.lastSpaceId) else s).withScanned(scan, maxFileBytes()).withShared(sharedText)
        }
        openWindow(MainTab.SEND)
    }

    /**
     * A later launch (Start menu, *Send to* or the Share panel): with [paths] or [sharedText], queues them; with none, just shows the window on [lastTab].
     * Returns the queueing job, or null when there was nothing to queue.
     */
    fun onLaunchedAgain(paths: List<File>, lastTab: MainTab, sharedText: String? = null): Job? {
        if (paths.isEmpty() && sharedText == null) { openWindow(lastTab); return null }
        return handOff(paths, sharedText)
    }

    /** Sends links now and queues files; returns the message to show. */
    suspend fun send(target: Peer, tabs: List<Tab>, files: List<LocalUpload>): SendResult {
        val shown = nicknames.displayName(target)
        val api = api() ?: return SendResult(Messages.notSent(Messages.failureReason(RelayErrorKind.NETWORK, shown)), emptyList(), false)
        val token = store.read().token
        val parts = mutableListOf<String>()
        var sentTabs = emptyList<Tab>()
        var error: RelayException? = null
        if (tabs.isNotEmpty()) {
            val outcome = sendInBatches(api, target.deviceId, tabs, spaceId = target.space?.id)
            sentTabs = outcome.sentTabs
            error = outcome.error
            if (sentTabs.isNotEmpty()) parts += Messages.sent(sentTabs.size, 0, shown, target.space?.name)
            if (sentTabs.isNotEmpty() && isGuest(target.deviceId)) guestRoom.recordLinks(System.nanoTime().toString(), sentTabs)
        }
        if (files.isNotEmpty()) {
            val now = System.currentTimeMillis()
            for (group in groupForSending(files)) {
                outbox.enqueue(OutgoingFiles(UUID.randomUUID().toString(), target.deviceId, target.name, group, createdAtEpochMs = now, spaceId = target.space?.id, spaceName = target.space?.name))
            }
            parts += Messages.queued(files.size, shown)
            kickOutbox()
        }
        if (error != null) {
            parts += Messages.notSent(Messages.failureReason(error, shown))
            if (error.kind == RelayErrorKind.UNAUTHORIZED) scope.launch { recoverUnauthorized(token) }
        }
        // A guest is not a device to come back to: it never becomes the last-used (default) target.
        if (target.kind != DeviceKind.GUEST && (sentTabs.isNotEmpty() || files.isNotEmpty())) updateConfig { it.copy(lastPhoneId = target.deviceId, lastSpaceId = target.space?.id) }
        return SendResult(parts.joinToString(" "), sentTabs, files.isNotEmpty())
    }

    /** Tray action: sends the links found in the clipboard to the last device. */
    fun sendClipboard() {
        scope.launch {
            val targetId = _config.value.lastPhoneId ?: return@launch // the last target, PC or phone
            val target = lastTargetPeer(_peers.value, targetId, _config.value.lastSpaceId) ?: Peer(targetId, lastPhoneName(), app.mjolnir.protocol.DeviceKind.PC)
            val text = withContext(Dispatchers.Main) { clipboardText() }
            val urls = extractUrls(text ?: "")
            if (urls.isEmpty()) return@launch notify(Messages.NO_LINKS)
            notify(send(target, urls.map { Tab(it) }, emptyList()).message)
        }
    }

    /**
     * Claims a code typed on this device and waits for the other device to accept. Runs in [scope], so closing the
     * window does not stop it; the caller only waits for the outcome. Refreshes the device list on success.
     */
    suspend fun pairWithCode(
        input: String,
        /** Shows the outcome in the pair window; returns false if that window is gone (then it becomes a tray notification). */
        deliver: suspend (ClaimOutcome) -> Boolean = { false },
        onWaiting: (Peer) -> Unit,
    ): ClaimOutcome {
        val api = api()
        val token = store.read().token
        return scope.async {
            val outcome = if (api == null) ClaimOutcome.Failed("Can't reach the relay. Check your connection.")
            else claimAndAwait(api, input, onWaiting)
            when (outcome) {
                is ClaimOutcome.Paired -> {
                    if (_config.value.lastPhoneId == null) updateConfig { it.copy(lastPhoneId = outcome.peer.deviceId) }
                    refreshPeers()
                    _pairedWith.tryEmit(outcome.peer.name)
                }
                is ClaimOutcome.Failed -> if (outcome.kind == RelayErrorKind.UNAUTHORIZED) recoverUnauthorized(token)
            }
            if (!deliver(outcome)) {
                notify(when (outcome) { is ClaimOutcome.Paired -> "Paired with ${outcome.peer.name}"; is ClaimOutcome.Failed -> outcome.message })
            }
            outcome
        }.await()
    }

    fun lastPhoneName(): String =
        _peers.value.find { it.deviceId == _config.value.lastPhoneId }?.let(nicknames::displayName) ?: "device"

    fun openReceivedFiles() {
        scope.launch {
            try {
                val dir = _config.value.saveDirFile()
                if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) Desktop.getDesktop().open(dir)
                else ProcessBuilder("explorer.exe", dir.absolutePath).start()
            } catch (e: Exception) {
                // nothing sensible to do
            }
        }
    }

    internal fun onPairRequested(request: RelayEvent.PairRequested) {
        _pairRequest.value = request
    }

    private val answering = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

    /**
     * Answers a pairing request in [scope] (never in a window's scope: the dialog disappears when the request clears).
     * The request is cleared only after the relay call returns. Repeated clicks while answering are ignored.
     */
    fun answerPairRequest(request: RelayEvent.PairRequested, accept: Boolean): Job? {
        if (!answering.add(request.pairingId)) return null
        return scope.launch {
            try {
                answer(request, accept)
            } finally {
                _pairRequest.compareAndSet(request, null)
                answering.remove(request.pairingId)
            }
        }
    }

    private suspend fun answer(request: RelayEvent.PairRequested, accept: Boolean) {
        val api = api() ?: return
        try {
            if (accept) {
                api.acceptPairing(request.pairingId)
            } else {
                // The claim used the code up whether or not the reject reaches the relay: show a fresh one.
                try {
                    api.rejectPairing(request.pairingId)
                } finally {
                    codeUsedUp(request)
                }
                return
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RelayException) {
            // The dialog is gone, so a failed accept can't be retried; the claim used the code up.
            if (accept && e.kind != RelayErrorKind.UNAUTHORIZED) codeUsedUp(request)
            notify(spaceErrorCopy(e) ?: couldntAnswer(Messages.failureReason(e, request.from.name)))
            return
        }
        request.space?.let { space ->
            // Joining a space is not a pairing: the joiner becomes a member, not the last-used device.
            spaces.onJoinRequestHandled(space.id, accepted = true)
            refreshAfterSpaceChange()
            return
        }
        if (_config.value.lastPhoneId == null) updateConfig { it.copy(lastPhoneId = request.from.deviceId) }
        refreshPeers()
        val name = request.from.name
        if (_pairedWith.subscriptionCount.value > 0) _pairedWith.emit(name) else notify("Paired with $name")
    }

    /** The request's code is used up without a joiner: the pair window, or the space's invite, shows a fresh one. */
    private fun codeUsedUp(request: RelayEvent.PairRequested) {
        val space = request.space
        if (space == null) _codeUsedUp.tryEmit(Unit) else spaces.onJoinRequestHandled(space.id, accepted = false)
    }

    /** A space event: the peer list changed, and with it who still has a nickname worth keeping. */
    internal fun onSpaceDeleted(space: SpaceRef) {
        if (spaces.onSpaceDeleted(space)) notify("${space.name} was deleted.")
        scope.launch { refreshAfterSpaceChange() }
    }

    /** Refreshes the peer list, then forgets nicknames of devices nothing links you to any more (no pairing, no shared space). */
    internal suspend fun refreshAfterSpaceChange() {
        if (!refreshPeers()) return // a stale or empty list must not cost anyone their nickname
        val linked = _peers.value.mapTo(HashSet()) { it.deviceId }
        nicknames.changes.value.keys.filter { it !in linked }.forEach(nicknames::remove)
    }

    fun startUnpair(peer: Peer): Job = scope.launch { unpair(peer) }

    suspend fun unpair(peer: Peer) {
        val api = api() ?: return
        try {
            api.unpair(peer.deviceId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RelayException) {
            notify(Messages.failureReason(e, nicknames.displayName(peer)))
        }
        // The refreshed list shows whether a shared space still links the device: /v1/peers lists it once, as paired, while both hold.
        refreshAfterSpaceChange()
    }

    /** Switches relay in [scope]: forgets credentials and pairings, then registers on the new one. */
    fun changeRelay(url: String): Job = scope.launch { switchRelay(url) }

    private suspend fun switchRelay(url: String) = relaySwitch.withLock {
        if (RelayUrls.normalize(url) == RelayUrls.normalize(_config.value.relayUrl)) return@withLock
        serviceSwitch.withLock { serviceJob?.cancelAndJoin(); serviceJob = null }
        connected.value = false
        // Ruling R-A1d: the session (mode, account, the revoked token kept for a sign-in) belongs to the old relay too.
        updateConfig { it.copy(relayUrl = url, deviceId = null, token = null, session = SavedSession(), lastPhoneId = null, lastSpaceId = null) }
        account.forget() // a refresh still running against the old relay can't bring its account back
        _myDevices.value = emptyList()
        nicknames.clear() // every pairing is gone
        spaces.clear()
        clearChats()
        setPeers(emptyList())
        restartService()
    }

    private val relaySwitch = Mutex()

    // ---- account ------------------------------------------------------------------------------------------------

    /** Runs an account action in [scope]; [onResult] gets the refusal as a sentence, or null when it worked. */
    private fun accountCall(onResult: (String?) -> Unit, block: suspend () -> Result<Unit>): Job = scope.launch {
        onResult(block().exceptionOrNull()?.let(::accountMessage))
    }

    private fun accountMessage(e: Throwable): String =
        if (e is RelayException) spaceErrorCopy(e) ?: Messages.accountError(e) else Messages.accountError("")

    /** Welcome's *Create account*, as this PC (its device name); a device from before accounts moves over. */
    fun createAccount(username: String, displayName: String?, pin: String, onResult: (String?) -> Unit = {}): Job =
        accountCall(onResult) { account.create(username, displayName, pin, _config.value.deviceName, DeviceKind.PC) }

    fun signIn(username: String, pin: String, onResult: (String?) -> Unit = {}): Job =
        accountCall(onResult) { account.signIn(username, pin, _config.value.deviceName, DeviceKind.PC) }

    /** [current] is null on the Must change PIN screen (after an admin's reset). */
    fun changePin(current: String?, new: String, onResult: (String?) -> Unit = {}): Job =
        accountCall(onResult) { account.changePin(current, new) }

    fun renameAccount(name: String, onResult: (String?) -> Unit = {}): Job = accountCall(onResult) { account.rename(name) }

    fun loadMyDevices(): Job = scope.launch {
        try {
            _myDevices.value = (api() ?: return@launch).myDevices()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // keep the old list; the next visit asks again
        }
    }

    /** *Sign out* in My devices: another device of this account (a lost phone), or this one ([signOut]). */
    fun signOutDevice(device: MyDevice, onResult: (String?) -> Unit = {}): Job {
        if (device.current) return signOut()
        return accountCall(onResult) {
            relayResult { it.signOutDevice(device.deviceId) }.also { loadMyDevices() }
        }
    }

    /**
     * *Sign out of this device*: leaves voice first (so the relay's seat removal isn't shown as "You were removed"),
     * drops the queued sends (ruling R-F-A1: someone else may sign in next), signs out and shows Welcome; this account's
     * spaces and chats leave this PC ([signedOutCleanup]).
     */
    fun signOut(): Job = scope.launch {
        voice.leave()
        dropQueues()
        account.signOut()
        cleanUpOnce(account.signOuts.value) // at once, rather than when the collector gets to it
    }

    /** Drops the queued chat sends and throws: *Sign out of this device*, or a different account signed in here. */
    private fun dropQueues() {
        chats.dropQueuedSends()
        outbox.clear()
    }

    private val cleanupLock = Any()
    /** The [AccountController.signOuts] count [signedOutCleanup] last ran for. */
    private var cleanedUp = account.signOuts.value.count

    /** [signedOutCleanup], once per move into SignedOut (the button and the state change both ask for it). */
    private fun cleanUpOnce(t: SignOutTransition) {
        val run = synchronized(cleanupLock) { if (t.count <= cleanedUp) false else { cleanedUp = t.count; true } }
        if (run) signedOutCleanup(t.fromDeviceMode)
    }

    /**
     * Every move into SignedOut (Sign out here, a token the relay revoked, a relay that now wants accounts): leaves voice
     * (with no "You were removed" notice), and forgets the previous account's spaces, peers, chats and devices. Queued
     * sends stay (ruling R-F-A1): they go once the same account signs in again. From device mode ([fromDeviceMode]) the
     * spaces, peers and chats stay too: they move to the account this PC signs in to.
     */
    private fun signedOutCleanup(fromDeviceMode: Boolean) {
        voice.leave()
        _voiceNotice.value = null
        _myDevices.value = emptyList()
        if (fromDeviceMode) return
        spaces.clear()
        clearChats(keepQueue = true)
        setPeers(emptyList())
    }

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { account.signOuts.collect(::cleanUpOnce) }
    }

    /** A space admin's *Reset PIN…* for member [personId], with the temporary PIN [pin]. */
    fun resetPin(spaceId: String, personId: String, pin: String, onResult: (String?) -> Unit = {}): Job = accountCall(onResult) {
        relayResult { it.resetPin(spaceId, personId, pin) }.also { if (it.isSuccess) spaces.refresh() }
    }

    /** [block] on the relay client as a [Result]: a refusal (or no relay) fails it, a cancellation still cancels. */
    private suspend fun relayResult(block: suspend (RelayApi) -> Unit): Result<Unit> = try {
        block(api() ?: throw RelayException(RelayErrorKind.NETWORK, "no relay configured"))
        Result.success(Unit)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    /** Renames this device on the relay (when registered) and in the config; returns an error message or null. */
    suspend fun rename(name: String): String? {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed.length > app.mjolnir.protocol.Limits.MAX_DEVICE_NAME_LENGTH) return null
        val api = api()
        if (api != null && _config.value.token != null) {
            try {
                api.rename(trimmed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: RelayException) {
                return Messages.failureReason(e, trimmed)
            }
        }
        updateConfig { it.copy(deviceName = trimmed) }
        return null
    }

    /**
     * Applies the Settings draft in [scope], so closing the window cannot interrupt it; [onResult] gets an error
     * message, or null when everything was applied.
     */
    fun saveSettings(draft: SettingsDraft, onResult: (String?) -> Unit = {}): Job = scope.launch { onResult(applySettings(draft)) }

    /**
     * Applies [draft]: the device name (on the relay too, while registered), folder and checkboxes, the two Windows
     * settings (stored only when they took effect), and last the relay, which unpairs everything. Returns a message
     * for an invalid draft or a setting that could not be applied, else null.
     */
    suspend fun applySettings(draft: SettingsDraft): String? {
        draft.validate()?.let { return it }
        val current = _config.value
        val name = draft.deviceName.trim()
        // Switching relay re-registers under the stored name, so the old relay (maybe down) is not asked to rename.
        val switching = draft.relayChanged(current) || current.relayUrl.isBlank()
        if (name != current.deviceName) {
            if (switching) updateConfig { it.copy(deviceName = name) } else rename(name)?.let { return it }
        }
        val dir = draft.saveDir.trim()
        val saveDir = when {
            dir.isEmpty() -> null
            dir == current.saveDirPath().absolutePath -> current.saveDir // the shown default stays "default"
            else -> dir
        }
        updateConfig { it.copy(saveDir = saveDir, openLinksOnArrival = draft.openLinksOnArrival, keepInTray = draft.keepInTray) }
        var problem: String? = null
        if (draft.launchAtLogin != current.launchAtLogin) {
            if (launchAtLoginSetter(draft.launchAtLogin)) updateConfig { it.copy(launchAtLogin = draft.launchAtLogin) }
            else problem = "Couldn't change whether Mjolnir starts when you sign in."
        }
        if (draft.sendToMenu != current.sendToMenu) {
            if (sendToSetter(draft.sendToMenu)) updateConfig { it.copy(sendToMenu = draft.sendToMenu) }
            else problem = problem ?: "Couldn't change Explorer's Send to menu."
        }
        if (draft.shareMenu != current.shareMenu) {
            when (shareMenuSetter(draft.shareMenu, true)) {
                ShareMenuResult.OK -> updateConfig { it.copy(shareMenu = draft.shareMenu) }
                ShareMenuResult.DECLINED -> problem = problem ?: SHARE_MENU_DECLINED
                ShareMenuResult.FAILED -> problem = problem ?: SHARE_MENU_FAILED
            }
        }
        if (switching) RelayUrls.normalize(draft.relayUrl)?.let { switchRelay(it) }
        return problem
    }

    /** Recreates the *Send to* shortcut at startup when the setting is on (repairs a deleted or moved one). */
    fun ensureSendToShortcut(): Job? =
        if (_config.value.sendToMenu) scope.launch { sendToSetter(true) } else null

    /** Registers the Windows Share panel entry again at startup when the setting is on: an update brings a new package. */
    fun ensureShareMenu(): Job? =
        if (_config.value.shareMenu) scope.launch { shareMenuSetter(true, false) } else null

    /** Opens the folder holding the bundled font licences (extracted from the jar on first use). */
    fun openLicences() {
        scope.launch {
            try {
                Desktop.getDesktop().open(extractLicences(File(dataDir, "licences")))
            } catch (e: Exception) {
                // nothing sensible to do
            }
        }
    }

    fun shutdown() {
        // Closing the client cuts the voice link: first let the leave reach the relay (else it keeps this PC listed for
        // its grace), but never hold up quitting for long.
        micCheck.stop()
        flushVoiceSettings()
        runBlocking { voice.leaveAndWait(SHUTDOWN_WAIT_MS) }
        audioPool.shutdown()
        if (!audioPool.awaitTermination(SHUTDOWN_WAIT_MS, TimeUnit.MILLISECONDS)) audioPool.shutdownNow()
        synchronized(clientLock) { (client as? AutoCloseable)?.close(); client = null }
        synchronized(mediaServerLock) { mediaServer?.close(); mediaServer = null }
        scope.coroutineContext[Job]?.cancel()
    }
}

/** How long quitting waits for the voice leave to be sent, then for the audio threads to stop. */
private const val SHUTDOWN_WAIT_MS = 500L
/** The voice settings are saved this long after the last change. */
private const val VOICE_PERSIST_MS = 300L

fun couldntGetCode(reason: String) = "Couldn't get a code: $reason."
fun couldntAnswer(reason: String) = "Couldn't answer the request: $reason."

data class SendResult(val message: String, val sentTabs: List<Tab>, val filesQueued: Boolean)

/** Name shown while uploading: the single file, the shared top folder, or "n files". */
fun displayName(files: List<LocalUpload>): String {
    if (files.size == 1) return files.single().relativePath.substringAfterLast('/')
    val tops = files.map { topFolder(it.relativePath) }.toSet()
    return tops.singleOrNull() ?: Messages.items(0, files.size)
}

/** Opens a queued file positioned at [offset]. */
fun openAt(file: LocalUpload, offset: Long): InputStream =
    FileInputStream(File(file.path)).also { it.channel.position(offset) }

private fun clipboardText(): String? = try {
    Toolkit.getDefaultToolkit().systemClipboard.getData(DataFlavor.stringFlavor) as? String
} catch (e: Exception) {
    null
}
