package app.mjolnir.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.mjolnir.client.AccountState
import app.mjolnir.client.Messages
import app.mjolnir.desktop.appVersion
import app.mjolnir.client.RelayCheck
import app.mjolnir.client.RelayUpdateUi
import app.mjolnir.client.RelayUrls
import app.mjolnir.client.isRelayAdmin
import app.mjolnir.client.voice.ClarityStatus
import app.mjolnir.client.voice.clarity.VoiceClaritySettings
import app.mjolnir.desktop.voice.listMicrophones
import app.mjolnir.desktop.voice.listSpeakers
import app.mjolnir.client.checkRelay
import app.mjolnir.desktop.AppController
import app.mjolnir.desktop.RELAY_CHANGE_WARNING
import app.mjolnir.desktop.RelayStatus
import app.mjolnir.desktop.SettingsDraft
import app.mjolnir.desktop.USE_HTTPS
import app.mjolnir.desktop.isValidDeviceName
import app.mjolnir.desktop.relayChanged
import app.mjolnir.desktop.toDraft
import app.mjolnir.desktop.validate
import java.awt.Component
import java.io.File
import javax.swing.JFileChooser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

const val APP_VERSION = "1.0"

/** What the relay field should show under it, or null. */
fun relayFieldMessage(input: String, current: String, attempted: Boolean): String? {
    val normalized = RelayUrls.normalize(input)
    return when {
        normalized == null -> if (attempted || input.isNotBlank()) USE_HTTPS else null
        current.isNotBlank() && normalized != RelayUrls.normalize(current) -> RELAY_CHANGE_WARNING
        else -> null
    }
}

/** Result of the *Test* button. */
sealed interface RelayTest {
    data object Idle : RelayTest
    data object Testing : RelayTest
    data class Ok(val millis: Long) : RelayTest
    data class Failed(val message: String) : RelayTest
}

/** The Settings tab: edits a draft that applies on Save; changing the relay asks first. [parent] anchors the folder chooser. */
@Composable
fun SettingsTab(c: AppController, parent: Component? = null) {
    val config by c.config.collectAsState()
    val liveStatus by c.relayStatus.collectAsState()
    val updateCheck by c.updateCheck.collectAsState()
    var draft by remember { mutableStateOf(config.toDraft()) }
    var test by remember { mutableStateOf<RelayTest>(RelayTest.Idle) }
    var attempted by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var messageIsError by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var confirmRelay by remember { mutableStateOf(false) }
    var testJob by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val voiceStatus by c.voice.clarityStatus.collectAsState()
    val micLevels by c.micCheck.levels.collectAsState()
    val inCall by c.voice.active.collectAsState()
    val accountState by c.account.state.collectAsState()
    val myDevices by c.myDevices.collectAsState()
    val friendFeatures by c.friendFeatures.collectAsState()
    val friendsView by c.friends.view.collectAsState()
    val nicknames by c.nicknames.changes.collectAsState()
    LaunchedEffect(friendFeatures) { if (friendFeatures) c.friends.refresh() }
    var accountMessage by remember { mutableStateOf<String?>(null) }
    val signedIn = accountState as? AccountState.SignedIn
    val relayAdmin = accountState.isRelayAdmin
    val relayUpdate by c.relayUpdate.state.collectAsState()
    var confirmRelayUpdate by remember { mutableStateOf(false) }
    LaunchedEffect(relayAdmin) { if (relayAdmin) c.relayUpdate.load() }
    LaunchedEffect(signedIn != null) { if (signedIn != null) c.loadMyDevices() }
    // The devices are listed when the tab opens, off the UI thread (the sound system can be slow to answer).
    var mics by remember { mutableStateOf<List<String>>(emptyList()) }
    var speakers by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { listMicrophones() to listSpeakers() }.let { (m, sp) -> mics = m; speakers = sp }
    }
    DisposableEffect(Unit) { onDispose { c.micCheck.stop() } }

    fun commit() {
        saving = true
        message = null
        c.saveSettings(draft) { error ->
            saving = false
            message = error ?: "Saved"
            messageIsError = error != null
            // A Windows setting that failed keeps its saved value: show that, not the ticked box.
            val saved = c.config.value
            draft = draft.copy(launchAtLogin = saved.launchAtLogin, sendToMenu = saved.sendToMenu, shareMenu = saved.shareMenu)
            if (error == null) draft = draft.copy(relayUrl = RelayUrls.normalize(draft.relayUrl) ?: draft.relayUrl, deviceName = draft.deviceName.trim())
        }
    }
    fun save() {
        attempted = true
        val problem = draft.validate()
        when {
            problem != null -> { message = problem; messageIsError = true }
            draft.relayChanged(config) -> confirmRelay = true
            else -> commit()
        }
    }
    fun runTest() {
        testJob?.cancel()
        val typed = draft.relayUrl
        test = RelayTest.Testing
        testJob = scope.launch {
            // The address as typed, so it can be tested before saving; off the UI thread.
            test = when (val r = withContext(Dispatchers.IO) { checkRelay(typed) }) {
                is RelayCheck.Ok -> RelayTest.Ok(r.millis)
                is RelayCheck.Failed -> RelayTest.Failed(r.message)
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
        SettingsTabContent(
            draft = draft,
            onDraft = { next ->
                if (next.relayUrl != draft.relayUrl) { testJob?.cancel(); test = RelayTest.Idle; attempted = false }
                draft = next; message = null
            },
            relayMessage = relayFieldMessage(draft.relayUrl, config.relayUrl, attempted),
            test = test, onTest = ::runTest,
            onChangeFolder = {
                val chooser = JFileChooser(File(draft.saveDir)).apply { fileSelectionMode = JFileChooser.DIRECTORIES_ONLY }
                if (chooser.showOpenDialog(parent) == JFileChooser.APPROVE_OPTION) draft = draft.copy(saveDir = chooser.selectedFile.absolutePath)
            },
            message = message, isError = messageIsError, saving = saving,
            onLicences = c::openLicences, onSave = ::save, liveStatus = liveStatus,
            version = remember { appVersion() }, updateCheck = updateCheck, onCheckUpdates = { c.checkForUpdates() },
            shareMenuAvailable = remember { app.mjolnir.desktop.shareMenuDir() != null },
            relayUpdate = relayUpdate.takeIf { relayAdmin }, onUpdateRelay = { confirmRelayUpdate = true },
            accountCard = signedIn?.let { s ->
                {
                    AccountSection(
                        s.account, myDevices,
                        onRename = { name -> c.renameAccount(name) { accountMessage = it ?: Messages.SAVED } },
                        onChangePin = { current, new, done -> c.changePin(current, new) { accountMessage = if (it == null) Messages.PIN_CHANGED else null; done(it) } },
                        onSignOutDevice = { d -> c.signOutDevice(d) { accountMessage = it } },
                        onSignOut = { c.signOut() },
                        message = accountMessage,
                    )
                }
            },
            privacyCard = if (!friendFeatures) null else {
                {
                    PrivacySection(friendsView.blocked, nicknameOf = { p -> nicknames.nicknameOr(p.deviceId, p.name) }, onUnblock = { c.unblock(it.deviceId) }, heading = false)
                }
            },
            clipsCard = {
                val cap by c.clipCacheBytes.collectAsState()
                // What the cache holds, read again when the cap changes or after Clear clips.
                var used by remember { mutableStateOf(0L) }
                var clears by remember { mutableStateOf(0) }
                LaunchedEffect(cap, clears) { used = withContext(Dispatchers.IO) { c.chatMediaUsedBytes() } }
                ClipCacheSection(cap, used, onPick = c::setClipCacheBytes, onClear = { scope.launch(Dispatchers.IO) { c.clearChatMedia(); clears++ } })
            },
            voiceCard = {
                VoiceSettingsCard(
                    settings = config.voice, status = voiceStatus, mics = mics, speakers = speakers, micCheck = micLevels,
                    onChange = c::setVoiceSettings, onTestMic = c::startMicCheck, canTestMic = inCall == null,
                )
            },
        )
        if (confirmRelay) ConfirmRelayChange(onCancel = { confirmRelay = false }, onConfirm = { confirmRelay = false; commit() })
        if (confirmRelayUpdate && relayAdmin) {
            ConfirmRelayUpdate(onCancel = { confirmRelayUpdate = false }, onConfirm = { confirmRelayUpdate = false; c.relayUpdate.update() })
        }
    }
}

@Composable
private fun ConfirmRelayChange(onCancel: () -> Unit, onConfirm: () -> Unit) = ForgeModal(onDismiss = onCancel) {
    Text("Change the relay?", style = MaterialTheme.typography.titleMedium)
    Text(
        "$RELAY_CHANGE_WARNING You will need to pair them again.",
        style = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 14.sp, color = Forge.muted),
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
        ForgeSecondaryButton("Cancel", onClick = onCancel)
        ForgePrimaryButton("Change relay", onClick = onConfirm)
    }
}

/** Settings → *Update relay* asks first: a newer relay disconnects everyone while it restarts. */
@Composable
private fun ConfirmRelayUpdate(onCancel: () -> Unit, onConfirm: () -> Unit) = ForgeModal(onDismiss = onCancel) {
    Text(Messages.UPDATE_RELAY_TITLE, style = MaterialTheme.typography.titleMedium)
    Text(Messages.UPDATE_RELAY_WARNING, style = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 14.sp, color = Forge.muted))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
        ForgeSecondaryButton(Messages.CANCEL, onClick = onCancel)
        ForgePrimaryButton(Messages.UPDATE, onClick = onConfirm)
    }
}

/** Stateless Settings tab (the `DesktopSettings` mockup), so it can be tested and rendered headless. */
@Composable
fun SettingsTabContent(
    draft: SettingsDraft,
    onDraft: (SettingsDraft) -> Unit,
    relayMessage: String?,
    test: RelayTest,
    onTest: () -> Unit,
    onChangeFolder: () -> Unit,
    message: String?,
    onLicences: () -> Unit,
    onSave: () -> Unit,
    isError: Boolean = true,
    saving: Boolean = false,
    version: String = APP_VERSION,
    liveStatus: RelayStatus? = null,
    updateCheck: String? = null,
    onCheckUpdates: () -> Unit = {},
    /** The relay's version and its own update, with *Update relay*; null (anyone but the relay's admin) hides the row. */
    relayUpdate: RelayUpdateUi? = null,
    onUpdateRelay: () -> Unit = {},
    /** True when this build can be shown in the Windows Share panel ([app.mjolnir.desktop.shareMenuDir]). */
    shareMenuAvailable: Boolean = false,
    /** The Voice card, under the others; it applies at once, not with Save. */
    voiceCard: (@Composable () -> Unit)? = null,
    /** *Privacy* (the people blocked, with *Unblock*) on a relay with friends; it applies at once, not with Save. */
    privacyCard: (@Composable () -> Unit)? = null,
    /** The Account card ([AccountSection]), first, while signed in to an accounts relay; it applies at once, not with Save. */
    accountCard: (@Composable () -> Unit)? = null,
    /** *Keep recent clips* ([ClipCacheSection]); it applies at once, not with Save. */
    clipsCard: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxSize().padding(horizontal = 28.dp, vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            TabTitle("Settings")
            accountCard?.invoke()
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                SettingsCard("Connection", Modifier.weight(1f).fillMaxHeight()) {
                    FieldLabel("Relay address")
                    ForgeInput(draft.relayUrl, { onDraft(draft.copy(relayUrl = it)) }, Modifier.fillMaxWidth(), placeholder = "https://", isError = relayMessage == USE_HTTPS)
                    relayMessage?.let { Hint(it, if (it == USE_HTTPS) Forge.error else Forge.accent) }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        val (dot, text) = when (test) {
                            RelayTest.Idle -> when (liveStatus) {
                                RelayStatus.CONNECTED -> STATUS_CONNECTED to "Connected"
                                RelayStatus.CONNECTING -> Forge.accent to RelayStatus.CONNECTING.label
                                RelayStatus.NOT_SET -> Forge.error to RelayStatus.NOT_SET.label
                                null -> Forge.dashed to "Check that this address answers."
                            }
                            RelayTest.Testing -> Forge.accent to "Testing…"
                            is RelayTest.Ok -> STATUS_CONNECTED to "Connected · ${test.millis} ms"
                            is RelayTest.Failed -> Forge.error to test.message
                        }
                        Box(Modifier.size(8.dp).background(dot, CircleShape))
                        Text(text, Modifier.weight(1f), style = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 13.sp, color = Forge.muted), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        ForgeSecondaryButton("Test", onClick = onTest, enabled = test != RelayTest.Testing)
                    }
                }
                SettingsCard("This PC", Modifier.weight(1f).fillMaxHeight()) {
                    FieldLabel("Device name")
                    ForgeInput(draft.deviceName, { onDraft(draft.copy(deviceName = it)) }, Modifier.fillMaxWidth(), isError = !isValidDeviceName(draft.deviceName))
                    Hint("This is the name your other devices and guests see.", Forge.muted)
                }
            }
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                SettingsCard("Receiving", Modifier.weight(1f).fillMaxHeight()) {
                    FieldLabel("Save received files to")
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ForgeInput(draft.saveDir, { onDraft(draft.copy(saveDir = it)) }, Modifier.weight(1f))
                        ForgeSecondaryButton("Change…", onClick = onChangeFolder)
                    }
                    CheckRow("Open received links in my browser straight away", draft.openLinksOnArrival) { onDraft(draft.copy(openLinksOnArrival = it)) }
                }
                SettingsCard("Windows", Modifier.weight(1f).fillMaxHeight()) {
                    CheckRow("Start Mjolnir when I sign in to Windows", draft.launchAtLogin) { onDraft(draft.copy(launchAtLogin = it)) }
                    CheckRow("Show Mjolnir in Explorer's Send to menu", draft.sendToMenu) { onDraft(draft.copy(sendToMenu = it)) }
                    if (shareMenuAvailable) CheckRow("Show Mjolnir in the Windows Share menu", draft.shareMenu) { onDraft(draft.copy(shareMenu = it)) }
                    CheckRow("Keep running in the tray when I close this window", draft.keepInTray) { onDraft(draft.copy(keepInTray = it)) }
                }
            }
            voiceCard?.invoke()
            clipsCard?.let { card -> SettingsCard(Messages.KEEP_RECENT_CLIPS, Modifier.fillMaxWidth()) { card() } }
            privacyCard?.let { card -> SettingsCard(Messages.PRIVACY, Modifier.fillMaxWidth()) { card() } }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val small = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 12.sp, color = Forge.muted)
            Text("Mjolnir $version ·", style = small)
            val checking = updateCheck == Messages.CHECKING_FOR_UPDATES
            Text(
                Messages.CHECK_FOR_UPDATES,
                Modifier.clickable(enabled = !checking, onClick = onCheckUpdates).heightIn(min = 40.dp).padding(top = 12.dp),
                style = small.copy(color = if (checking) Forge.muted else Forge.accent),
            )
            Text("·", style = small)
            Text("Open-source licences", Modifier.clickable(onClick = onLicences).heightIn(min = 40.dp).padding(top = 12.dp), style = small.copy(color = Forge.accent))
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                when {
                    message != null -> Text(message, style = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 13.sp, color = if (isError) Forge.error else Forge.muted), maxLines = 2)
                    updateCheck != null -> Text(updateCheck, style = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 13.sp, color = Forge.muted), maxLines = 2)
                }
            }
            ForgePrimaryButton("Save", onClick = onSave, enabled = !saving, big = true)
        }
        relayUpdate?.let { r ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val small = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 12.sp, color = Forge.muted)
                Text("${Messages.relayVersion(r.version)} ·", style = small)
                Text(
                    Messages.UPDATE_RELAY,
                    Modifier.clickable(enabled = !r.busy, onClick = onUpdateRelay).heightIn(min = 40.dp).padding(top = 12.dp),
                    style = small.copy(color = if (r.busy) Forge.muted else Forge.accent),
                )
                r.message?.let { Text(it, Modifier.weight(1f), style = small.copy(fontSize = 13.sp), maxLines = 2) }
            }
        }
    }
}

/**
 * Settings → *Keep recent clips: 1 GB*: how much played chat media stays on this PC (the cache's cap, saved and applied at
 * once), what it holds now, and *Clear clips*.
 */
@Composable
internal fun ClipCacheSection(capBytes: Long, usedBytes: Long, onPick: (Long) -> Unit, onClear: () -> Unit) {
    val muted = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 13.sp, color = Forge.muted)
    Text(Messages.keepRecentClips(capBytes), style = TextStyle(fontFamily = ForgeFonts.inter600, fontSize = 14.sp, color = Forge.text))
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (choice in app.mjolnir.client.ChatMediaCache.CAP_CHOICES) {
            val on = choice == capBytes
            Text(
                Messages.clipCap(choice),
                style = TextStyle(fontFamily = if (on) ForgeFonts.inter600 else ForgeFonts.inter400, fontSize = 13.sp, color = if (on) Forge.onAccent else Forge.text),
                modifier = Modifier.background(if (on) Forge.accent else androidx.compose.ui.graphics.Color.Transparent, Forge.buttonShape)
                    .border(1.dp, Forge.border, Forge.buttonShape).clickable(role = androidx.compose.ui.semantics.Role.RadioButton) { onPick(choice) }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }
    }
    Text(Messages.KEEP_RECENT_CLIPS_NOTE, style = muted)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(Messages.clipsUsing(usedBytes), Modifier.weight(1f), style = muted)
        ForgeSecondaryButton(Messages.CLEAR_CLIPS, onClick = onClear)
    }
}

/** A settings card: surface, 1 px border, radius 12, padding 16, small uppercase heading. */
@Composable
private fun SettingsCard(title: String, modifier: Modifier, content: @Composable () -> Unit) {
    Column(
        modifier.background(Forge.surface, Forge.cardShape).border(1.dp, Forge.border, Forge.cardShape).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(title.uppercase(), style = TextStyle(fontFamily = ForgeFonts.inter600, fontSize = 12.sp, letterSpacing = 1.sp, color = Forge.muted))
        content()
    }
}

@Composable
private fun FieldLabel(text: String) = Text(text, style = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 13.sp, color = Forge.text))

@Composable
private fun Hint(text: String, color: Color) = Text(text, style = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 12.sp, color = color))

@Composable
private fun CheckRow(label: String, checked: Boolean, modifier: Modifier = Modifier, onChange: (Boolean) -> Unit) {
    Row(
        modifier.fillMaxWidth().heightIn(min = 40.dp).clickable { onChange(!checked) },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Checkbox(checked = checked, onCheckedChange = onChange, colors = forgeCheckboxColors())
        Text(label, style = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 14.sp, color = Forge.text))
    }
}

/** dBFS shown on the meters: −60 is empty, 0 is full. */
internal fun meterFraction(db: Float): Float = ((db + 60f) / 60f).coerceIn(0f, 1f)

/**
 * The Voice card: noise removal and echo reduction (each Auto or a slider), the microphone and speaker pickers, and the
 * microphone check. Stateless: every change goes out through [onChange] and applies at once. [status] is what the call's
 * clarity chain is doing (null outside a call); [micCheck] is the check's (your microphone, what others hear) levels in dBFS, null when it isn't running.
 */
@Composable
fun VoiceSettingsCard(
    settings: VoiceClaritySettings,
    status: ClarityStatus?,
    mics: List<String>,
    speakers: List<String>,
    micCheck: Pair<Float, Float>?,
    onChange: (VoiceClaritySettings) -> Unit,
    onTestMic: () -> Unit,
    modifier: Modifier = Modifier,
    canTestMic: Boolean = true,
) {
    SettingsCard(Messages.VOICE, modifier.fillMaxWidth()) {
        // Noise removal
        val paused = status?.noisePaused == true
        AmountRow(
            title = Messages.NOISE_REMOVAL, tag = "noise", auto = settings.noiseAuto,
            autoLabel = status?.let { Messages.autoPercent(it.noiseStrength) } ?: Messages.AUTO,
            value = settings.noiseStrength, valueLabel = "${settings.noiseStrength}%", range = 0..VoiceClaritySettings.MAX_STRENGTH,
            pausedText = if (paused) Messages.PAUSED_FOR_THIS_CALL else null,
            onAuto = { onChange(settings.copy(noiseAuto = it)) },
            onValue = { onChange(settings.copy(noiseAuto = false, noiseStrength = it)) },
        )
        // Echo reduction
        AmountRow(
            title = Messages.ECHO_REDUCTION, tag = "echo", auto = settings.echoAuto,
            autoLabel = status?.echoAmountDb?.let { Messages.autoDb(it) } ?: Messages.AUTO,
            value = settings.echoAmountDb, valueLabel = "${settings.echoAmountDb} dB", range = 0..VoiceClaritySettings.MAX_ECHO_DB,
            pausedText = null,
            onAuto = { onChange(settings.copy(echoAuto = it)) },
            onValue = { onChange(settings.copy(echoAuto = false, echoAmountDb = it)) },
        )
        FieldLabel(Messages.MICROPHONE)
        DevicePicker("microphone", settings.microphone, mics) { onChange(settings.copy(microphone = it)) }
        Hint(Messages.USING_NVIDIA_BROADCAST, Forge.muted)
        FieldLabel(Messages.SPEAKER)
        DevicePicker("speaker", settings.speaker, speakers) { onChange(settings.copy(speaker = it)) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            ForgeSecondaryButton(Messages.TEST_MICROPHONE, onClick = onTestMic, enabled = canTestMic, modifier = Modifier.testTag("test-mic"))
        }
        if (micCheck != null) {
            Meter(Messages.YOUR_MICROPHONE, micCheck.first, "meter-mic")
            Meter(Messages.WHAT_OTHERS_HEAR, micCheck.second, "meter-out")
        }
    }
}

/** One Auto-or-slider row: the title, the Auto switch, and the slider (disabled while Auto is on) or [pausedText]. */
@Composable
private fun AmountRow(
    title: String, tag: String, auto: Boolean, autoLabel: String, value: Int, valueLabel: String, range: IntRange,
    pausedText: String?, onAuto: (Boolean) -> Unit, onValue: (Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, Modifier.weight(1f), style = TextStyle(fontFamily = ForgeFonts.inter600, fontSize = 14.sp, color = Forge.text))
            Text(if (auto) autoLabel else valueLabel, Modifier.testTag("$tag-value"), style = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 13.sp, color = Forge.muted))
            CheckRow(Messages.AUTO, auto, Modifier.testTag("$tag-auto").width(IntrinsicSize.Max), onAuto)
        }
        if (pausedText != null) {
            Hint(pausedText, Forge.accent)
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FieldLabel(Messages.STRENGTH)
                Slider(
                    value = value.toFloat(), onValueChange = { onValue(it.toInt()) }, enabled = !auto,
                    valueRange = range.first.toFloat()..range.last.toFloat(),
                    colors = SliderDefaults.colors(
                        thumbColor = Forge.accent, activeTrackColor = Forge.accent, inactiveTrackColor = Forge.border,
                        disabledThumbColor = Forge.dashed, disabledActiveTrackColor = Forge.dashed, disabledInactiveTrackColor = Forge.border,
                    ),
                    modifier = Modifier.weight(1f).testTag("$tag-strength"),
                )
            }
        }
    }
}

/** A dropdown of *Windows default* then [names]; the pick goes to [onPick] (null for the default). A chosen device that isn't listed any more still shows. */
@Composable
private fun DevicePicker(tag: String, selected: String?, names: List<String>, onPick: (String?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 40.dp).background(Forge.panel, Forge.inputShape).border(1.dp, Forge.border, Forge.inputShape)
                .clickable { open = true }.padding(horizontal = 10.dp).testTag(tag),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(selected ?: Messages.WINDOWS_DEFAULT, Modifier.weight(1f), style = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 14.sp, color = Forge.text), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("▾", style = TextStyle(fontSize = 12.sp, color = Forge.muted))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, containerColor = Forge.surface) {
            for (name in listOf<String?>(null) + names) {
                DropdownMenuItem(
                    text = { Text(name ?: Messages.WINDOWS_DEFAULT, style = TextStyle(fontFamily = ForgeFonts.inter400, fontSize = 14.sp, color = Forge.text)) },
                    onClick = { open = false; onPick(name) },
                    modifier = Modifier.testTag("$tag-option-${name ?: "default"}"),
                )
            }
        }
    }
}

/** A thin level bar under its label. */
@Composable
private fun Meter(label: String, db: Float, tag: String) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        FieldLabel(label)
        Box(Modifier.fillMaxWidth().height(6.dp).background(Forge.border, CircleShape).testTag(tag)) {
            Box(Modifier.fillMaxWidth(meterFraction(db)).fillMaxHeight().background(Forge.accent, CircleShape))
        }
    }
}
