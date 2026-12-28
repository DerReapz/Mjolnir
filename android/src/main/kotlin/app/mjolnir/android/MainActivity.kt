package app.mjolnir.android

import app.mjolnir.android.session.resetQuietly
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import app.mjolnir.android.ui.InVoiceBar
import app.mjolnir.android.ui.VoiceScreen
import app.mjolnir.android.ui.PhoneVoiceActions
import app.mjolnir.android.ui.GuestRoomScreen
import app.mjolnir.android.ui.shell.BottomNav
import app.mjolnir.android.ui.shell.PhoneTab
import app.mjolnir.android.ui.shell.SendSection
import app.mjolnir.android.ui.shell.SendTab
import app.mjolnir.android.ui.shell.YouItem
import app.mjolnir.android.ui.shell.YouScreen
import app.mjolnir.android.ui.shell.phoneTabs
import app.mjolnir.android.ui.shell.soundLabel
import app.mjolnir.android.ui.shell.youProfile
import app.mjolnir.client.GuestRoomUi
import app.mjolnir.client.Messages
import app.mjolnir.BuildConfig
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.produceState
import kotlinx.coroutines.delay
import app.mjolnir.android.ui.VoiceEffect
import app.mjolnir.android.ui.VoiceViewModel
import app.mjolnir.android.voice.startVoiceService
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import app.mjolnir.android.ui.Forge
import app.mjolnir.android.ui.MjolnirTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.compose.viewModel
import app.mjolnir.android.send.scheduleOutgoing
import app.mjolnir.android.share.UriImporter
import app.mjolnir.android.share.tabsFromShare
import app.mjolnir.android.receive.EXTRA_SCREEN
import app.mjolnir.android.receive.SCREEN_CAUGHT
import app.mjolnir.android.receive.enqueueInboxDrain
import app.mjolnir.android.receive.syncPushToken
import app.mjolnir.android.receive.EXTRA_CHAT
import app.mjolnir.android.receive.SCREEN_CHATS
import app.mjolnir.android.ui.CaughtScreen
import app.mjolnir.android.chat.AndroidThumbnailer
import app.mjolnir.android.chat.ChatMediaSupport
import app.mjolnir.android.receive.MediaStoreFilePublisher
import app.mjolnir.android.ui.ChatViewModel
import app.mjolnir.android.ui.ShareToChatDialog
import app.mjolnir.android.ui.SharedContent
import app.mjolnir.android.ui.ChatsScreen
import app.mjolnir.android.ui.CallingBar
import app.mjolnir.android.ui.FriendsViewModel
import app.mjolnir.android.ui.RingingCard
import app.mjolnir.android.ui.CaughtViewModel
import app.mjolnir.android.ui.DevicesScreen
import app.mjolnir.android.ui.DevicesViewModel
import app.mjolnir.android.ui.GuestRoomViewModel
import app.mjolnir.android.ui.UpdateBanner
import app.mjolnir.android.ui.PairingViewModel
import app.mjolnir.android.ui.SettingsScreen
import app.mjolnir.android.ui.SettingsViewModel
import app.mjolnir.android.ui.AccountNotices
import app.mjolnir.android.ui.AccountViewModel
import app.mjolnir.android.ui.MustChangePinScreen
import app.mjolnir.android.ui.WelcomeScreen
import app.mjolnir.android.ui.accountGate
import app.mjolnir.client.AccountState
import app.mjolnir.client.isRelayAdmin
import androidx.compose.runtime.remember
import app.mjolnir.android.ui.VoiceSettingsViewModel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import app.mjolnir.android.ui.SpacesViewModel
import app.mjolnir.android.ui.ServerSettingsViewModel
import app.mjolnir.android.ui.ThrowScreen
import app.mjolnir.android.ui.ThrowViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import app.mjolnir.android.calls.CallAction
import app.mjolnir.android.calls.EXTRA_CALL_NAME
import app.mjolnir.android.calls.callAction

class MainActivity : ComponentActivity() {
    private val container get() = (application as MjolnirApp).container

    private val factory = object : ViewModelProvider.Factory {
        /** The Spaces view model keeps its invite code in the saved state, which only the extras can reach. */
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
            if (modelClass == ChatViewModel::class.java) {
                val c = container
                val appContext = applicationContext
                val chatImporter = UriImporter(appContext, c.outboxDir) // never captures the Activity
                val media = ChatMediaSupport(
                    c.chatMediaCache, AndroidThumbnailer, MediaStoreFilePublisher(appContext), c.chatSendFiles,
                    importer = { uris, dir -> chatImporter.importForChat(uris.map(Uri::parse), dir) }, exportDir = c.chatExportDir,
                )
                val voice = voiceVm // in the same store: holding it (not the Activity) is safe
                @Suppress("UNCHECKED_CAST")
                return ChatViewModel(
                    c.chatController, c.api, c.nicknames, c::selfId,
                    c.appForeground, c.chatsVisible, extras.createSavedStateHandle(),
                    onRead = { chatId -> cancelChatNotification(appContext, chatId) }, media = media, videos = c.chatVideos,
                    onSpacesLoaded = voice::spacesLoaded,
                    serverFeatures = c.session.account.serverFeatures,
                    collapsedCategories = { try { c.config.read().collapsedCategories } catch (e: java.io.IOException) { emptySet() } },
                    saveCollapsedCategories = { ids -> try { c.config.update { it.copy(collapsedCategories = ids) } } catch (e: java.io.IOException) { } },
                    friendFeatures = c.session.account.friendFeatures,
                    pins = c.pins,
                ) as T
            }
            if (modelClass != SpacesViewModel::class.java) return create(modelClass)
            val c = container
            val throwing = throwVm
            val voice = voiceVm
            @Suppress("UNCHECKED_CAST")
            return SpacesViewModel(
                c.api, c.nicknames, extras.createSavedStateHandle(),
                onPeersAffected = { throwing.refreshTargets() }, onUnauthorized = { resetQuietly(c.session) },
                presence = c.chatController.presence, onSpacesLoaded = { all -> c.chatController.seedPresence(all); voice.spacesLoaded(all) },
                accounts = c.accountMode, selfId = { withContext(Dispatchers.IO) { c.selfId() } },
                serverFeatures = c.session.account.serverFeatures, voiceRooms = c.voice.rooms,
            ) as T
        }

        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val c = container
            val session = c.session
            return when (modelClass) {
                ThrowViewModel::class.java -> {
                    val appContext = applicationContext
                    ThrowViewModel(
                        c.api, c.tray, c.config, c.outbox, c.nicknames, scheduleOutgoing = { id -> scheduleOutgoing(appContext, id) },
                        io = Dispatchers.IO, onUnauthorized = { resetQuietly(session) },
                        guestRoom = c.guestRoom.state, onLinksSentToGuest = c.guestTraffic::recordLinks,
                    )
                }
                DevicesViewModel::class.java -> DevicesViewModel(c.api, session, c.nicknames)
                PairingViewModel::class.java -> {
                    // The ThrowViewModel lives in the same store, so holding it (not the Activity) is safe.
                    val throwing = throwVm
                    PairingViewModel(
                        c.api, c.config, onUnauthorized = { session.reset() }, onPaired = { throwing.refreshTargets() },
                        pairingAllowed = { session.deviceMode },
                    )
                }
                CaughtViewModel::class.java -> CaughtViewModel(c.caught, c.caughtChanged, Dispatchers.IO, c.nicknames)
                GuestRoomViewModel::class.java -> GuestRoomViewModel(c.guestRoom)
                ServerSettingsViewModel::class.java -> {
                    val chats = c.chatController
                    val voice = c.voice
                    ServerSettingsViewModel(
                        c.api, c.nicknames, selfId = { withContext(Dispatchers.IO) { c.selfId() } }, chats = chats.chats, rooms = voice.rooms,
                        // The chats and voice rooms follow a move or a lock; the Spaces list refreshes when settings close.
                        onChanged = { c.refreshAfterServerChange() },
                        onUnauthorized = { resetQuietly(session) },
                    )
                }
                VoiceViewModel::class.java -> {
                    val appContext = applicationContext
                    VoiceViewModel(
                        c.voice, selfId = c::selfId,
                        hasMicPermission = { appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED },
                        startService = { room -> startVoiceService(appContext, room.name) }, serviceNotices = c.voiceServiceNotices,
                        signedOut = c.session.account.signOuts.drop(1).map { }, calls = c.calls,
                    )
                }
                VoiceSettingsViewModel::class.java -> {
                    val appContext = applicationContext
                    VoiceSettingsViewModel(
                        c.voiceSettings, c.voice.clarityStatus, c.voice.active.map { it != null }, c.voiceAudio,
                        c.micCheck,
                        hasMicPermission = { appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED },
                    )
                }
                SettingsViewModel::class.java -> SettingsViewModel(c.api, c.config, session, onRelayUrlChanged = c::invalidateRelayClient)
                AccountViewModel::class.java -> AccountViewModel(session, onRelayUrlChanged = c::invalidateRelayClient)
                FriendsViewModel::class.java -> FriendsViewModel(c.friends, c.chatController.presence, c.session.account.friendFeatures)
                else -> error("Unknown ViewModel $modelClass")
            } as T
        }
    }

    private val throwVm: ThrowViewModel by viewModels { factory }
    private val chatVm: ChatViewModel by viewModels { factory }
    private val voiceVm: VoiceViewModel by viewModels { factory }
    private val accountVm: AccountViewModel by viewModels { factory }
    private val friendsVm: FriendsViewModel by viewModels { factory }
    private val importer by lazy { UriImporter(applicationContext, container.outboxDir, container::maxFileBytes) } // never captures the Activity

    private var requested by mutableStateOf<NavRequest?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        askForNotifications()
        if (savedInstanceState == null) {
            handleShare(intent) // a recreated activity must not import the same share twice
            handleScreen(intent)
        }
        setContent {
            MjolnirTheme {
                var tab by rememberSaveable { mutableStateOf(PhoneTab.SERVERS) }
                var sendSection by rememberSaveable { mutableStateOf(SendSection.SEND) }
                var youPage by rememberSaveable { mutableStateOf<YouItem?>(null) }
                // The voice screen (PhoneVoice): opens when a room or call is joined, and from "In voice: …".
                var voiceOpen by rememberSaveable { mutableStateOf(false) }
                var inviteRequest by remember { mutableStateOf<String?>(null) }
                LaunchedEffect(requested) {
                    requested?.let { r ->
                        tab = r.tab
                        r.send?.let { sendSection = it }
                        voiceOpen = false
                        requested = null
                    }
                }
                // Voice rooms need the microphone: the answer goes to the voice view model, which then starts the service and joins.
                val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> voiceVm.onMicPermission(granted) }
                LaunchedEffect(Unit) {
                    voiceVm.effects.collect { effect ->
                        when (effect) { VoiceEffect.RequestMicPermission -> micPermission.launch(Manifest.permission.RECORD_AUDIO) }
                    }
                }
                val voiceActive by container.voice.active.collectAsState()
                val voiceUi by voiceVm.ui.collectAsState()
                var lastRoom by rememberSaveable { mutableStateOf<String?>(null) }
                LaunchedEffect(voiceActive?.roomId) {
                    val room = voiceActive?.roomId
                    if (room != null && room != lastRoom) voiceOpen = true // joined a room or a call
                    if (room == null) voiceOpen = false
                    lastRoom = room
                }
                BackHandler(enabled = voiceOpen) { voiceOpen = false }
                val friendFeatures by container.session.account.friendFeatures.collectAsState()
                val tabs = phoneTabs(friendFeatures)
                val shown = if (tab in tabs) tab else PhoneTab.SERVERS
                BackHandler(enabled = shown == PhoneTab.YOU && youPage != null && !voiceOpen) { youPage = null }
                val chatList by chatVm.list.collectAsState()
                val friendsUi by friendsVm.ui.collectAsState()
                val chatOpen by chatVm.selectedId.collectAsState()
                val shareOffer by chatVm.shareOffer.collectAsState()
                shareOffer?.let { offer ->
                    ShareToChatDialog(
                        offer, onPick = { chatId -> chatVm.sendShare(chatId); tab = tabForChat(chatId) },
                        onThrow = { chatVm.throwShare(); tab = PhoneTab.SEND; sendSection = SendSection.SEND }, onCancel = chatVm::cancelShare,
                    )
                }
                val chatsShown = !voiceOpen && (shown == PhoneTab.SERVERS || shown == PhoneTab.MESSAGES)
                DisposableEffect(chatsShown) {
                    container.chatsVisible.value = chatsShown
                    onDispose { container.chatsVisible.value = false }
                }
                val updateBanner by container.updateFlow.banner.collectAsState()
                val updateCheck by container.updateFlow.lastCheck.collectAsState()
                // On an accounts relay: Welcome, or Change PIN after a reset, instead of the app (device mode never gates).
                val accountState by accountVm.state.collectAsState()
                val gate = accountGate(accountState)
                var wasGated by remember { mutableStateOf(gate != null) }
                LaunchedEffect(gate) {
                    if (gate == null && wasGated) afterSignIn()
                    wasGated = gate != null
                }
                val accountNotices by accountVm.notices.collectAsState()
                if (gate != null) {
                    Column(Modifier.fillMaxSize()) {
                        UpdateBanner(updateBanner, onInstall = { container.updateFlow.install() })
                        when (val s = accountState) {
                            is AccountState.MustChangePin -> MustChangePinScreen(accountVm, s.account)
                            else -> WelcomeScreen(accountVm)
                        }
                    }
                    return@MjolnirTheme
                }
                val settingsVm: SettingsViewModel = viewModel(factory = factory)
                val spacesVm: SpacesViewModel = viewModel(factory = factory)
                val spacesUi by spacesVm.state.collectAsState()
                val deviceName = settingsVm.state.collectAsState().value.config?.deviceName ?: Build.MODEL
                val presenceMap by chatVm.presence.collectAsState()
                val relayAdmin = accountState.isRelayAdmin
                val relayUpdateState by container.relayUpdate.state.collectAsState()
                val relayUpdate = relayUpdateState.takeIf { relayAdmin }
                val profile = youProfile(accountState, deviceName, voiceActive?.roomName, (voiceUi.selfId ?: spacesUi.selfId)?.let(presenceMap::get))
                val activeSpace = voiceUi.activeRoom?.spaceId?.let { id -> (spacesUi.spaces + voiceUi.spaces).firstOrNull { it.id == id } }
                Scaffold(
                    containerColor = Forge.Background,
                    topBar = {
                        Column {
                            UpdateBanner(updateBanner, onInstall = { container.updateFlow.install() })
                            AccountNotices(accountNotices, onDismiss = accountVm::dismissNotice)
                            // A DM call ringing here (the notification rings too, full screen when allowed), and this person's own call while it rings.
                            for (call in voiceUi.ringing) RingingCard(call.from.name, onAccept = { voiceVm.accept(call) }, onDecline = { voiceVm.decline(call) })
                            voiceUi.outgoing?.let { CallingBar(it.name, onHangUp = voiceVm::hangUp) }
                            // Wherever the voice screen is not shown: a tap goes back to it.
                            voiceActive?.let { a -> if (!voiceOpen) InVoiceBar(a.roomName, onOpen = { voiceOpen = true }) }
                        }
                    },
                    // A conversation and the voice screen take the whole screen, as in the mockups.
                    bottomBar = {
                        if (!voiceOpen && !(chatsShown && chatOpen != null)) BottomNav(
                            tabs, shown, onSelect = { t -> if (t == shown && t == PhoneTab.YOU) youPage = null; tab = t }, you = profile, youId = profile.name,
                            badges = mapOf(
                                PhoneTab.SERVERS to chatList.groups.sumOf { g -> (g.channels + g.privateChats).sumOf { it.unread } },
                                PhoneTab.MESSAGES to chatList.direct.sumOf { it.unread } + friendsUi.pendingCount,
                            ),
                        )
                    },
                ) { padding ->
                    Box(Modifier.fillMaxSize().padding(padding)) {
                        val active = voiceActive
                        if (voiceOpen && active != null) {
                            val sound by produceState(soundLabel("default"), voiceOpen) {
                                while (true) {
                                    value = soundLabel(withContext(Dispatchers.IO) { container.voiceAudio.deviceKey() })
                                    delay(3_000)
                                }
                            }
                            val names by chatVm.nicknameMap.collectAsState()
                            val canInvite = activeSpace != null &&
                                (spacesUi.canInviteByLink(activeSpace) || (!spacesUi.serverFeatures && activeSpace.adminId == spacesUi.selfId))
                            VoiceScreen(
                                voiceUi, nameOf = { p -> names[p.deviceId] ?: p.name }, selfName = profile.name,
                                serverName = activeSpace?.name, sound = sound, names = names,
                                onBack = { voiceOpen = false },
                                onInvite = if (canInvite) ({ voiceOpen = false; chatVm.close(); tab = PhoneTab.SERVERS; inviteRequest = activeSpace?.id }) else null,
                                actions = PhoneVoiceActions(
                                    onLeave = voiceVm::leave, onMute = voiceVm::setMuted, onTalking = voiceVm::setTalking, onOpenMic = voiceVm::setOpenMic,
                                    onDismissNotice = voiceVm::dismissNotice, onDismissMicPrompt = voiceVm::dismissMicPrompt,
                                    onOpenSettings = { voiceVm.dismissMicPrompt(); openAppSettings() },
                                    onVoiceSettings = { voiceOpen = false; tab = PhoneTab.YOU; youPage = YouItem.VOICE }, onDeafen = voiceVm::setDeafened,
                                ),
                            )
                        } else when (shown) {
                            PhoneTab.SERVERS, PhoneTab.MESSAGES -> ChatsScreen(
                                chatVm, home = shown == PhoneTab.MESSAGES, spaces = spacesVm, voice = voiceVm, onOpenSettings = ::openAppSettings,
                                onVoiceSettings = { tab = PhoneTab.YOU; youPage = YouItem.VOICE }, friends = friendsVm,
                                serverSettings = viewModel(factory = factory), onHome = { tab = PhoneTab.MESSAGES }, onOpenVoice = { voiceOpen = true },
                                inviteRequest = inviteRequest, onInviteHandled = { inviteRequest = null },
                            )
                            PhoneTab.SEND -> {
                                val guestVm: GuestRoomViewModel = viewModel(factory = factory)
                                val room by guestVm.state.collectAsState()
                                SendTab(sendSection, onSection = { sendSection = it }, guestOpen = room is GuestRoomUi.Open) { section ->
                                    when (section) {
                                        SendSection.SEND -> ThrowScreen(throwVm, importer, onPairDevice = { sendSection = SendSection.DEVICES })
                                        SendSection.RECEIVED -> CaughtScreen(viewModel(factory = factory))
                                        SendSection.DEVICES -> DevicesScreen(viewModel(factory = factory), viewModel(factory = factory), account = accountVm)
                                        SendSection.GUEST -> GuestRoomScreen(guestVm, onBack = null)
                                    }
                                }
                            }
                            PhoneTab.YOU -> {
                                LaunchedEffect(relayAdmin) { if (relayAdmin) container.relayUpdate.load() } // each time You opens
                                youPage?.let { page ->
                                    SettingsScreen(
                                        settingsVm, viewModel(factory = factory), account = accountVm, updateCheck = updateCheck,
                                        onCheckUpdates = { container.updateFlow.checkNow() }, friends = friendsVm,
                                        parts = page.parts, title = page.label, onBack = { youPage = null }, version = BuildConfig.VERSION_NAME,
                                        clips = container.clipCache, relayUpdate = relayUpdate, onUpdateRelay = { container.relayUpdate.update() },
                                    )
                                } ?: YouScreen(
                                    profile, profile.name, updateCheck, onOpen = { youPage = it }, onCheckUpdates = { container.updateFlow.checkNow() },
                                    relayUpdate = relayUpdate, onUpdateRelay = { container.relayUpdate.update() },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    /** The tab a chat opens in: Messages for a DM or group DM (with friends), else Servers at the chat's server. */
    private fun tabForChat(chatId: String): PhoneTab {
        if (chatVm.isDirectChat(chatId)) return PhoneTab.MESSAGES
        chatVm.spaceIdOf(chatId)?.let(chatVm::selectServer)
        return PhoneTab.SERVERS
    }

    /** Where a notification, a share or a call action takes the app. */
    private data class NavRequest(val tab: PhoneTab, val send: SendSection? = null)


    private companion object {
        /** How long *Join* on a group call notification waits for the call to show up (it may have ended meanwhile). */
        const val JOIN_WAIT_MS = 10_000L
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShare(intent)
        handleScreen(intent)
    }

    /** A Caught notification opens Send → Received; a chat notification opens that chat (Messages or its server). */
    private fun handleScreen(intent: Intent) {
        val screen = intent.getStringExtra(EXTRA_SCREEN)
        if (screen != SCREEN_CAUGHT && screen != SCREEN_CHATS) return
        val chat = intent.getStringExtra(EXTRA_CHAT)
        intent.removeExtra(EXTRA_SCREEN)
        intent.removeExtra(EXTRA_CHAT)
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        if (screen == SCREEN_CHATS) {
            chat?.let(chatVm::open)
            requested = NavRequest(chat?.let(::tabForChat) ?: PhoneTab.SERVERS)
            // A group call notification's *Join*: joins once the app's own socket has the call (it replays on connect).
            if (chat != null && callAction(intent.action) == CallAction.JOIN) {
                intent.action = null
                val name = intent.getStringExtra(EXTRA_CALL_NAME).orEmpty()
                lifecycleScope.launch {
                    withTimeoutOrNull(JOIN_WAIT_MS) { container.calls.controller.groupCalls.first { chat in it } } ?: return@launch
                    voiceVm.joinCall(chat, name)
                }
            }
        } else requested = NavRequest(PhoneTab.SEND, SendSection.RECEIVED)
    }

    override fun onStart() {
        super.onStart()
        container.appForeground.value = true
        container.updateFlow.onForeground() // an install session dropped while away is let go
        container.chatController.resumeSends() // ruling CM-R2: sends with files go on when the app comes back
        lifecycleScope.launch {
            try {
                container.session.refresh() // the relay's mode (accounts or not) first: Welcome or registration
                container.session.ensureRegistered()
                if (container.relayUsable.value) syncPushToken(applicationContext)
            } catch (_: Exception) { }
            container.guestRoom.restore() // a room still open on the relay comes back (its secret is stored)
            enqueueInboxDrain(applicationContext) // pick up anything the push didn't announce (or no Firebase)
            throwVm.refreshTargets()
        }
    }

    /** Signed in (or the PIN changed): this phone's push token, its inbox and throw targets, as at a start. */
    private fun afterSignIn() {
        lifecycleScope.launch {
            try { syncPushToken(applicationContext) } catch (_: Exception) { }
            enqueueInboxDrain(applicationContext)
            throwVm.refreshTargets()
        }
    }

    override fun onStop() {
        container.appForeground.value = false
        container.voiceSettings.flush() // a change made a moment ago is saved before the app can be killed
        container.micCheck.stop() // a running check would hold the call audio mode for up to 10 s in the background
        super.onStop()
    }

    /** The app's page in the system settings, where a refused permission can be turned on. */
    private fun openAppSettings() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        } catch (_: android.content.ActivityNotFoundException) {
        }
    }

    private fun askForNotifications() {
        if (Build.VERSION.SDK_INT < 33) return
        val prefs = getSharedPreferences("ui", MODE_PRIVATE)
        if (prefs.getBoolean("asked_notifications", false)) return
        prefs.edit().putBoolean("asked_notifications", true).apply()
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1) // result not needed
        }
    }

    /** Imports what another app shared. The copy happens now, while the temporary read grant on the URIs lasts. */
    private fun handleShare(intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return
        // Reopening from Recents re-delivers the original share; it was already imported.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val texts = if (action == Intent.ACTION_SEND) {
            listOfNotNull(intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString())
        } else {
            intent.getCharSequenceArrayListExtra(Intent.EXTRA_TEXT)?.map { it.toString() }.orEmpty()
        }
        val subject = intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT)?.toString()
        val uris = streamUris(intent, action)
        intent.action = null // handled; a re-delivery of this intent must not import again

        // The view model owns the import, so rotating mid-copy neither loses the share nor orphans the copies.
        val importer = importer
        val throwing = throwVm // held by the chat view model's offer: never the Activity
        val tabs = tabsFromShare(texts, subject)
        val throwIt = { throwing.importShared(tabs, if (uris.isEmpty()) null else ({ importer.importUris(uris) })) }
        val text = texts.joinToString("\n").takeIf { it.isNotBlank() }
        requested = NavRequest(PhoneTab.SEND, SendSection.SEND)
        // With a chat to write in, "Send to a chat" is offered first (the files are copied once a chat is picked).
        if (uris.isEmpty() && text == null) throwIt()
        else chatVm.offerShare(SharedContent(text, uris.map { it.toString() }, throwInstead = throwIt))
    }

    @Suppress("DEPRECATION")
    private fun streamUris(intent: Intent, action: String): List<Uri> =
        if (action == Intent.ACTION_SEND) {
            val uri = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            listOfNotNull(uri)
        } else {
            (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)).orEmpty()
        }
}
