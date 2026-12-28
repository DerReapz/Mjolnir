package app.mjolnir.android

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Build
import app.mjolnir.BuildConfig
import androidx.work.ExistingWorkPolicy
import app.mjolnir.android.data.PhoneConfig
import app.mjolnir.android.data.TrayItem
import app.mjolnir.android.data.CaughtItem
import app.mjolnir.android.receive.createReceivingChannels
import app.mjolnir.android.receive.schedulePeriodicInboxDrain
import app.mjolnir.android.receive.syncPushToken
import app.mjolnir.android.send.createSendingChannels
import app.mjolnir.android.send.scheduleOutgoing
import app.mjolnir.android.session.PhoneSession
import app.mjolnir.android.session.signedOutCleanup
import app.mjolnir.android.session.SwitchingRelayApi
import app.mjolnir.android.voice.AndroidAudioFactory
import app.mjolnir.android.voice.VoiceSettingsStore
import app.mjolnir.client.voice.VoiceController
import app.mjolnir.android.voice.newVoiceAudioDispatcher
import app.mjolnir.android.voice.phoneVoiceController
import android.net.ConnectivityManager
import android.net.Network
import app.mjolnir.android.chat.ChatSendFiles
import app.mjolnir.android.chat.createChatSendingChannel
import app.mjolnir.android.chat.ExoVideoPlayer
import app.mjolnir.android.chat.chatVideoHttpClient
import app.mjolnir.android.ui.VideoPlayerState
import app.mjolnir.android.chat.enqueueChatSends
import app.mjolnir.android.chat.scheduleChatSendsWhenWaiting
import app.mjolnir.client.ChatController
import app.mjolnir.client.FriendsController
import app.mjolnir.client.Messages
import app.mjolnir.client.chatDisplayName
import app.mjolnir.client.voice.CallController
import app.mjolnir.android.calls.AndroidCallAlerts
import app.mjolnir.android.calls.PhoneCalls
import app.mjolnir.android.calls.RingListener
import app.mjolnir.android.calls.canRingFullScreen
import app.mjolnir.android.voice.startVoiceService
import app.mjolnir.protocol.VoiceRoom
import app.mjolnir.client.ChatMediaCache
import app.mjolnir.client.ChatOutbox
import kotlinx.coroutines.launch
import app.mjolnir.client.ChatStore
import app.mjolnir.client.FileSeenDeliveries
import app.mjolnir.client.GuestRoomController
import app.mjolnir.client.IdleReporter
import app.mjolnir.client.guestRoomSecretStore
import app.mjolnir.android.ui.GuestTraffic
import app.mjolnir.client.JsonFileStore
import app.mjolnir.client.LocalUpload
import app.mjolnir.client.Nicknames
import app.mjolnir.client.Outbox
import app.mjolnir.client.OutgoingFiles
import app.mjolnir.client.RelayApi
import app.mjolnir.client.RelayClient
import app.mjolnir.client.Platform
import app.mjolnir.client.Updater
import app.mjolnir.client.newMjolnirHttpClient
import app.mjolnir.android.update.ApkInstaller
import app.mjolnir.android.update.StartCheckGate
import app.mjolnir.android.update.UpdateFlow
import app.mjolnir.android.update.forwardingUpdates
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import app.mjolnir.client.AccountState
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CoroutineScope
import app.mjolnir.client.voice.clarity.MicCheck
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.serializer

class MjolnirApp : Application() {
    val container: AppContainer by lazy { AppContainer(this) }

    /** For short app-wide jobs that must outlive a screen or service (e.g. giving the relay a new push token). */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        createSendingChannels(this)
        createReceivingChannels(this)
        createChatChannel(this)
        createChatSendingChannel(this)
        createVoiceChannel(this)
        app.mjolnir.android.calls.createCallChannel(this)
        schedulePeriodicInboxDrain(this)
        syncPushToken(this)
        resumeChatSendsOnNetwork()
        watchScreenForIdle()
        appScope.launch { container.clipCache.apply() } // Settings → Keep recent clips, applied at start-up
        appScope.launch {
            container.updater.cleanOld() // an APK left by an earlier run (the update it installed, or one never installed)
            // Checks now (unless a start in the last hour did) and every 6 hours; installs only when the user taps Install.
            container.updater.start(checkNow = container.startCheckGate.checkNow())
        }
        // Throws still in the outbox (e.g. after a force-stop or reboot) get their work back; KEEP leaves running
        // or waiting work alone.
        Thread {
            try {
                for (item in container.outbox.pending()) scheduleOutgoing(this, item.id, policy = ExistingWorkPolicy.KEEP)
            } catch (e: IOException) {
                // The outbox couldn't be read; the next start tries again.
            }
        }.start()
    }
}

/** Feeds the screen going off and on to [AppContainer.phoneIdle] (the phone is idle once the screen has been off 10 minutes). */
private fun MjolnirApp.watchScreenForIdle() {
    val idle = container.phoneIdle
    if (!getSystemService(android.os.PowerManager::class.java).isInteractive) idle.screenChanged(on = false)
    val filter = android.content.IntentFilter().apply {
        addAction(android.content.Intent.ACTION_SCREEN_OFF)
        addAction(android.content.Intent.ACTION_SCREEN_ON)
    }
    val receiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: android.content.Intent) {
            idle.screenChanged(on = intent.action == android.content.Intent.ACTION_SCREEN_ON)
        }
    }
    // System broadcasts only: nothing outside the system needs to reach it.
    if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED) else registerReceiver(receiver, filter)
}

/** Ruling CM-R2: sends with files that stopped for want of a network go on as soon as one is back (and once at start). */
private fun MjolnirApp.resumeChatSendsOnNetwork() {
    try {
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { container.chatController.resumeSends() }
        })
    } catch (e: RuntimeException) {
        // Too many callbacks or no permission: sends still resume in the foreground and on every reconnect.
    }
}

class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    private val filesDir: File = appContext.filesDir

    val config = JsonFileStore(File(filesDir, "config.json"), serializer<PhoneConfig>()) {
        PhoneConfig(relayUrl = BuildConfig.RELAY_URL, deviceName = Build.MODEL)
    }
    val tray = JsonFileStore(File(filesDir, "tray.json"), ListSerializer(serializer<TrayItem>())) { emptyList() }
    /** Private, local names for paired devices; never sent anywhere. */
    val nicknames = Nicknames(JsonFileStore(File(filesDir, "nicknames.json"), MapSerializer(String.serializer(), String.serializer())) { emptyMap() })
    val outboxDir = File(filesDir, "outbox")
    val seen = FileSeenDeliveries(File(filesDir, "seen.json"))

    /** What was received, newest first (at most [app.mjolnir.android.receive.MAX_CAUGHT_ITEMS]). */
    val caught = JsonFileStore(File(filesDir, "caught.json"), ListSerializer(serializer<CaughtItem>())) { emptyList() }

    /** Bumped after each inbox drain so an open Caught screen reloads [caught]. */
    val caughtChanged = MutableStateFlow(0L)

    /** Downloads in progress (`<file id>.part`); kept across restarts so they resume. */
    val stagingDir = File(filesDir, "incoming")

    /** Delivery ids the user chose to download on mobile data (`Download now`). */
    val allowedOnce = JsonFileStore(File(filesDir, "allowed-metered.json"), SetSerializer(String.serializer())) { emptySet() }

    /** Held by every inbox drain, so two workers never receive the same delivery at once. */
    val inboxLock = Mutex()

    private val updateScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * App updates from the project's GitHub releases. Its HTTP client is its own, never a relay client's, so the relay's
     * bearer token and the app/relay version headers never reach GitHub. Before [api]: every relay client feeds it.
     */
    val updater = Updater(
        newMjolnirHttpClient(), Platform.ANDROID_APK, BuildConfig.VERSION_NAME, File(appContext.cacheDir, "updates"), updateScope,
    )

    /** Keeps frequent process starts from spending GitHub's 60 checks an hour. */
    val startCheckGate = StartCheckGate(File(filesDir, "update-check.txt"))

    /** Talks to the relay at the current `relayUrl`; the client is rebuilt when the URL changes and reads the token live. */
    val api: RelayApi = SwitchingRelayApi(::currentClient)

    /**
     * The one registration guard for the whole app, and the account side (it owns the [AccountController]): Welcome or
     * signed in on an accounts relay, registration and pairing on one from before accounts.
     */
    val session: PhoneSession = PhoneSession(
        api, config, onReset = { voice.leave(); nicknames.clear(); chatController.clear(); friends.clear(); calls.clear(); pins.clear(); chatExportDir.deleteRecursively() },
        nicknames = nicknames,
        onSignOut = { fromDeviceMode -> signedOutCleanup(voice, chatController, chatExportDir)(fromDeviceMode); friends.clear(); calls.clear(); pins.clear() },
        beforeSignOut = { voice.leave() },
        onDropQueue = { chatController.dropQueuedSends(); outbox.clear() },
    )

    /** Who "me" is: the account when signed in, this phone's device id in device mode (see [PhoneSession.selfId]). */
    fun selfId(): String? = session.selfId()

    /** True on an accounts relay (any account state but device mode): pairing hides, members are people. */
    val accountMode: kotlinx.coroutines.flow.StateFlow<Boolean> = session.account.state
        .map { it !is AccountState.DeviceMode }
        .stateIn(CoroutineScope(SupervisorJob() + Dispatchers.Default), SharingStarted.Eagerly, session.account.state.value !is AccountState.DeviceMode)

    /** True while the app may use the relay: device mode, or signed in (not on Welcome, not while the PIN must change). */
    val relayUsable: kotlinx.coroutines.flow.StateFlow<Boolean> = session.account.state
        .map { it is AccountState.DeviceMode || it is AccountState.SignedIn }
        .stateIn(
            CoroutineScope(SupervisorJob() + Dispatchers.Default), SharingStarted.Eagerly,
            session.account.state.value.let { it is AccountState.DeviceMode || it is AccountState.SignedIn },
        )

    /** Downloaded chat photos, files and streamed clips (an LRU cache, 1 GB unless Settings says otherwise); bubbles pin what they show. */
    val chatMediaCache = ChatMediaCache(File(appContext.cacheDir, "chat-media"))

    /** Settings → Keep recent clips: the cache's cap, saved in the config and applied at start-up (MjolnirApp.onCreate). */
    val clipCache = app.mjolnir.android.chat.ClipCacheSetting(config, chatMediaCache)

    /** Serves clips to the player from 127.0.0.1 by byte range, through [chatMediaCache] (made on first play). */
    val chatMediaServer: app.mjolnir.client.ChatMediaServer by lazy { app.mjolnir.client.ChatMediaServer(chatMediaCache) { api } }

    /**
     * The app's one chat video player (ExoPlayer, made on first play and freed when no bubble shows a video), streaming
     * from [chatMediaServer]: it starts after the first chunk, seeks by range, and a replay is local. Main thread only.
     */
    val chatVideos: VideoPlayerState by lazy {
        val http = chatVideoHttpClient(api)
        VideoPlayerState(sourceOf = { att -> chatMediaServer.url(att) }, pin = chatMediaCache::pin, unpin = chatMediaCache::unpin) { ExoVideoPlayer(appContext, http) }
    }

    /** This person's pins in each server (the Pinned group), fed every relay event by [chatWatcher]. */
    val pins = app.mjolnir.client.PinsController({ api }, CoroutineScope(SupervisorJob() + Dispatchers.IO))

    /** The app's copies of files being sent to a chat (a picked file's grant is temporary; the send outlives the process). */
    val chatSendFiles = ChatSendFiles(File(filesDir, "chat-send"))

    /** Chat files staged for Download and Share…, offered through the FileProvider. */
    val chatExportDir = File(appContext.cacheDir, "chat-export")

    /**
     * Everything about the chats: lists, messages (cached in `chats/`), unread counts, and sends with files (kept in
     * `chat-outbox/` so they resume after the process dies). App-wide, so background work can sync, send and notify.
     */
    val chatController: ChatController = ChatController(
        api = { api }, store = ChatStore(File(filesDir, "chats").also { it.mkdirs() }),
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        outbox = ChatOutbox(File(filesDir, "chat-outbox")), media = chatMediaCache,
        friendFeatures = { session.account.friendFeatures.value },
        selfId = ::selfId,
    )

    /** Friends, requests and blocks (a relay with friends, signed in); kept current by [chatWatcher]'s events. */
    val friends: FriendsController = FriendsController(
        { api }, CoroutineScope(SupervisorJob() + Dispatchers.IO), enabled = { session.account.friendFeatures.value && relayUsable.value },
    )

    init {
        // A send's copies go once no pending send needs them (posted, dismissed, or everything reset); also at start.
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { chatController.pendingSends.collect { chatSendFiles.prune(it) } }
        // Ruling CM-R6: sends waiting (left over at start, or just queued) also get their own background work.
        scheduleChatSendsWhenWaiting(chatController.pendingSends, CoroutineScope(SupervisorJob() + Dispatchers.IO)) { enqueueChatSends(appContext) }
    }

    /** Always on, and started before any refresh: with no collector a new message would be dropped, not notified. */
    val chatNotifier = ChatNotifier(
        chatController, CoroutineScope(SupervisorJob() + Dispatchers.IO), nicknameOf = nicknames::get,
        post = { m, name -> postChatNotification(appContext, m, name) },
    )

    /**
     * Voice rooms: the room lists of every space (kept current by [chatWatcher]'s events) and the one session this phone
     * has open, on open mic by default. A session has its own socket and runs in the VoiceService's lifetime, so it goes
     * on with the screen off; capture and playout run on their own urgent-audio threads.
     */
    val voiceAudio = AndroidAudioFactory(appContext)
    private val voiceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The voice settings in memory (the truth while running) and the echo leaks learned per output route; both kept in [config]. */
    val voiceSettings: VoiceSettingsStore = VoiceSettingsStore(config, voiceScope, onApply = { voice.setClarity(it) })

    val voice: VoiceController = phoneVoiceController(
        api, voiceScope, voiceAudio,
        selfId = ::selfId, audioDispatcher = newVoiceAudioDispatcher(),
        echoMemory = voiceSettings.echoMemory,
    ).also { voiceSettings.start() }

    /**
     * The voice settings' microphone check. Here rather than in its view model so the activity can stop it when the app
     * leaves the screen: a check holds `MODE_IN_COMMUNICATION` for up to 10 s.
     */
    val micCheck = MicCheck(voiceAudio, { voiceSettings.settings.value }, CoroutineScope(SupervisorJob() + Dispatchers.IO))

    /** Why the VoiceService ended a session (Android would not let it run in the foreground); shown by the voice UI. */
    val voiceServiceNotices = MutableSharedFlow<String>(extraBufferCapacity = 4)

    /**
     * DM and group DM calls: rings become the full-screen call notification; a call's room is joined like any voice room,
     * in the VoiceService (started first, from the foreground: the app or the ringing screen).
     */
    val calls: PhoneCalls = CoroutineScope(SupervisorJob() + Dispatchers.IO).let { scope ->
        PhoneCalls(
            CallController({ api }, scope, joinRoom = ::joinCallRoom, leaveRoom = { voice.leave() }, selfId = ::selfId),
            scope, AndroidCallAlerts(appContext), fullScreen = { canRingFullScreen(appContext) },
            groupName = { id ->
                chatController.chats.value.firstOrNull { it.id == id }
                    ?.let { chatDisplayName(it, chatController.members(id).value, selfId()) { p -> nicknames.get(p.deviceId) ?: p.name } }
            },
        ).also { calls ->
            // "Calling {name}…" goes when its voice session ends.
            scope.launch { voice.active.map { it?.roomId }.distinctUntilChanged().collect(calls.controller::onVoiceRoom) }
        }
    }

    /** Never voice without the foreground service: if Android refuses it, the call's room is not joined and the voice UI says why. */
    private fun joinCallRoom(room: VoiceRoom) {
        if (startVoiceService(appContext, room.name)) voice.join(room) else voiceServiceNotices.tryEmit(Messages.VOICE_AUDIO_ERROR)
    }

    /** True while an activity of the app is started. */
    val appForeground = MutableStateFlow(false)

    /** True while the Chats tab is the screen shown. */
    val chatsVisible = MutableStateFlow(false)

    /** The update banner and its Install button; the install prompt opens only while the app is in the foreground. */
    val updateFlow = UpdateFlow(updater, ApkInstaller.forApp(appContext), updateScope, appForeground, BuildConfig.VERSION_NAME)

    /** You → *Update relay* (the relay's admin only). */
    val relayUpdate = app.mjolnir.client.RelayUpdateFlow({ try { currentClient() } catch (e: IOException) { null } }, updateScope)

    /**
     * Live chat updates and presence while the app is in the foreground, on any tab: it is the phone's one event socket, so
     * it also keeps this phone online for others and the Spaces member list current. Which chat counts as open (read, not
     * notified) still follows the Chats tab (see ChatViewModel).
     */
    val chatWatcher = ChatWatcher(
        chatController, events = { api.events().forwardingUpdates(updater) }, scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        // Not on Welcome or Change PIN: the socket is refused there. Signing in (or changing the PIN) starts it again.
        active = combine(appForeground, relayUsable) { foreground, usable -> foreground && usable },
        alsoTo = { voice.onEvent(it); session.account.onEvent(it); idleReporter.onEvent(it); friends.onEvent(it); calls.controller.onEvent(it); pins.onEvent(it) },
    )

    /** In the background: each call push listens briefly, on the call-only socket, for the call (see [RingListener]). */
    val ringListener = RingListener(
        events = { api.callEvents() }, calls.controller, CoroutineScope(SupervisorJob() + Dispatchers.IO),
        enabled = { session.account.friendFeatures.value && relayUsable.value && !appForeground.value },
    )

    /**
     * Tells the relay when this phone is idle, for Away (a relay with servers, signed in): backgrounded, or the screen
     * off 10 minutes; said again after each reconnect while idle.
     */
    val idleReporter: IdleReporter by lazy {
        IdleReporter({ api }, CoroutineScope(SupervisorJob() + Dispatchers.IO), enabled = { session.account.serverFeatures.value && relayUsable.value })
    }

    /** The phone's idle state from the process lifecycle ([appForeground]) and the screen ([PhoneIdle.screenChanged]). */
    val phoneIdle: PhoneIdle by lazy { PhoneIdle(idleReporter::setIdle, CoroutineScope(SupervisorJob() + Dispatchers.Default), appForeground) }

    /** After a change in Server settings: the chats and the voice rooms follow a move, a lock or a role change. */
    fun refreshAfterServerChange() {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                chatController.refresh()
                val spaces = api.spaces()
                chatController.seedPresence(spaces)
                voice.refresh(spaces)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // The next screen entry or reconnect refreshes them.
            }
        }
    }

    /** Call after the relay URL was written to [config]; the next call builds a client for the new address. */
    fun invalidateRelayClient() = synchronized(clientLock) { cachedUrl = null }

    val outbox = Outbox(
        store = JsonFileStore(File(filesDir, "outbox.json"), ListSerializer(serializer<OutgoingFiles>())) { emptyList() },
        api = { api },
        open = ::openUpload,
        cleanup = ::cleanupUpload,
    )

    /** The guest room this phone owns; its rows and state live here so background work can record into it. */
    val guestRoom = GuestRoomController(
        api = { api },
        relayUrl = { config.read().relayUrl },
        secrets = guestRoomSecretStore(File(filesDir, "guest-room.json")),
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        clock = System::currentTimeMillis,
    )
    val guestTraffic = GuestTraffic(guestRoom)

    /** Listens to the relay while a room is open, on any screen: marks downloads and notifies when the guest joins. */
    val guestRoomWatcher = GuestRoomWatcher(
        guestRoom, events = { api.events().forwardingUpdates(updater) }, scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        onGuestJoined = { postGuestJoinedNotification(appContext) },
    )

    private fun openUpload(upload: LocalUpload, offset: Long): InputStream {
        if (upload.path.startsWith("content://")) {
            val input = appContext.contentResolver.openInputStream(Uri.parse(upload.path))
                ?: throw java.io.FileNotFoundException(upload.path)
            try {
                var left = offset
                while (left > 0) {
                    val skipped = input.skip(left)
                    if (skipped <= 0) { // skip() may refuse; fall back to reading
                        if (input.read() < 0) break
                        left--
                    } else left -= skipped
                }
            } catch (e: Exception) {
                input.close()
                throw e
            }
            return input
        }
        return FileInputStream(upload.path).also { input ->
            try {
                input.channel.position(offset)
            } catch (e: Exception) {
                input.close()
                throw e
            }
        }
    }

    /** Deletes the app's own copy; a user's content:// file or any path outside the outbox directory is never touched. */
    private fun cleanupUpload(upload: LocalUpload) {
        if (upload.path.startsWith("content://")) return
        val file = File(upload.path)
        val dir = outboxDir.canonicalFile
        val parent = file.canonicalFile.parentFile
        if (parent != null && (parent == dir || parent.path.startsWith(dir.path + File.separator))) file.delete()
    }

    private val clientLock = Any()
    private var cachedUrl: String? = null
    private var client: RelayClient? = null
    private var relayVersionJob: Job? = null

    /** The relay's per-file limit, null until it has answered. */
    fun maxFileBytes(): Long? = synchronized(clientLock) { client?.maxFileBytes?.value }

    /** Cached so calls never read config.json; rebuilt (old client closed) after [invalidateRelayClient]. */
    private fun currentClient(): RelayApi = synchronized(clientLock) {
        val existing = client
        if (existing != null && cachedUrl != null) return existing
        val url = config.read().relayUrl
        existing?.close()
        // A refused token or a relay that now wants accounts moves the account (Welcome), wherever the call came from.
        // Only while this client's address is still the relay's: a late refusal from the old relay after a relay change
        // must not revoke a session made on the new one.
        RelayClient.create(url, BuildConfig.VERSION_NAME, onAuthError = { code ->
            if (try { config.read().relayUrl == url } catch (e: IOException) { false }) session.account.onAuthError(code)
        }) { config.read().token }.also { c ->
            client = c
            cachedUrl = url
            // The relay's version header (any response): a relay older than the app is flagged, a newer one means an
            // update is out (ruling UP-R3: no socket of its own for the relay's UpdateAvailable push).
            relayVersionJob?.cancel()
            relayVersionJob = updateScope.launch { c.relayVersion.filterNotNull().collect(updater::onRelayVersion) }
        }
    }

    // Last, so everything the relay client needs exists before the restore runs on its own thread.
    init { guestRoom.restore() } // a room still open on the relay is shown (and listened to) from app start
}
