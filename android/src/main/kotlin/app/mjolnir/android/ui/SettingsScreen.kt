package app.mjolnir.android.ui

import app.mjolnir.android.session.resetQuietly
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import kotlin.math.roundToInt
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mjolnir.android.data.LargeFilePolicy
import app.mjolnir.android.data.PhoneConfig
import app.mjolnir.android.session.PhoneSession
import app.mjolnir.android.throwing.Sensitivity
import app.mjolnir.client.JsonFileStore
import app.mjolnir.client.Messages
import app.mjolnir.client.RelayApi
import app.mjolnir.client.RelayErrorKind
import app.mjolnir.client.RelayException
import app.mjolnir.client.RelayUpdateUi
import app.mjolnir.client.RelayUrls
import app.mjolnir.android.ui.shell.SettingsPart
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class SettingsUi(val config: PhoneConfig? = null, val notice: String? = null)

class SettingsViewModel(
    private val api: RelayApi,
    private val config: JsonFileStore<PhoneConfig>,
    private val session: PhoneSession,
    /** Called after the relay URL was written to [config], so cached clients are rebuilt. */
    private val onRelayUrlChanged: () -> Unit = {},
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val _state = MutableStateFlow(SettingsUi())
    val state: StateFlow<SettingsUi> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            val stored = try { withContext(io) { config.read() } } catch (e: IOException) { return@launch }
            _state.update { it.copy(config = stored) }
        }
    }

    private fun set(transform: (PhoneConfig) -> PhoneConfig) {
        viewModelScope.launch {
            try {
                val updated = withContext(io) { config.update(transform) }
                _state.update { it.copy(config = updated) }
            } catch (e: IOException) {
                _state.update { it.copy(notice = "Couldn't save the setting.") }
            }
        }
    }

    fun setSensitivity(value: Sensitivity) = set { it.copy(sensitivity = value) }
    fun setPolicy(value: LargeFilePolicy) = set { it.copy(largeFilePolicy = value) }
    fun setThreshold(mb: Int) = set { it.copy(largeFileThresholdMb = mb) }

    /** Ignores an invalid address; a changed address resets the registration. */
    fun changeRelayUrl(input: String) {
        val url = RelayUrls.normalize(input) ?: return
        viewModelScope.launch {
            try {
                // The new address and the forgotten session are one write, before the client is rebuilt (R-A1d).
                val updated = session.moveToRelay(url) ?: return@launch
                onRelayUrlChanged()
                _state.update { it.copy(config = updated) }
            } catch (e: IOException) {
                _state.update { it.copy(notice = "Couldn't save the setting.") }
                return@launch
            }
            // Ruling R-A1d: the token, the revoked token, the mode and the account all go with the old relay.
            guarded("Couldn't register with the new relay") {
                val after = session.relayChanged()
                _state.update { it.copy(config = after) }
            }
        }
    }

    /** The name is stored only once the relay accepted it. */
    fun rename(input: String) {
        val name = input.trim()
        if (name.length !in 1..64) return
        viewModelScope.launch {
            guarded("Couldn't rename") {
                api.rename(name)
                val updated = withContext(io) { config.update { it.copy(deviceName = name) } }
                _state.update { it.copy(config = updated) }
            }
        }
    }

    private suspend fun guarded(failure: String, block: suspend () -> Unit) {
        try {
            block()
            _state.update { it.copy(notice = null) }
        } catch (e: RelayException) {
            if (e.kind == RelayErrorKind.UNAUTHORIZED) {
                resetQuietly(session)
                _state.update { it.copy(notice = Messages.RESET) }
            } else {
                _state.update { it.copy(notice = "$failure: ${Messages.failureReason(e, "the relay")}.") }
            }
        } catch (e: IOException) {
            _state.update { it.copy(notice = "$failure.") }
        }
    }
}

private val THRESHOLDS = listOf(10, 25, 50, 100)

@Composable
fun SettingsScreen(
    vm: SettingsViewModel, voiceVm: VoiceSettingsViewModel, modifier: Modifier = Modifier, focusVoice: Boolean = false,
    /** The Account section (shown first while signed in to an accounts relay). */
    account: AccountViewModel? = null,
    /** The *Check for updates* line (`Checking…`, `Up to date (…)`, …) and the tap that runs the check. */
    updateCheck: String? = null,
    onCheckUpdates: () -> Unit = {},
    /** The relay's version and its own update, with *Update relay*; null (anyone but the relay's admin) hides it. */
    relayUpdate: RelayUpdateUi? = null,
    onUpdateRelay: () -> Unit = {},
    /** Privacy → Blocked, with Unblock (a relay with friends). */
    friends: FriendsViewModel? = null,
    /** The parts shown: one of You's pages ([YouItem.parts]); everything by default. */
    parts: Set<SettingsPart> = SettingsPart.entries.toSet(),
    /** The page's title and its back button (You's pages); none by default. */
    title: String? = null,
    onBack: (() -> Unit)? = null,
    /** The app's version (About). */
    version: String? = null,
    /** Keep recent clips (the chat media cache's cap); null hides it. */
    clips: app.mjolnir.android.chat.ClipCacheSetting? = null,
) {
    var licences by rememberSaveable { mutableStateOf(false) }
    if (licences) {
        LicencesScreen(onBack = { licences = false }, modifier)
        return
    }
    val state by vm.state.collectAsState()
    val config = state.config ?: return
    var url by remember { mutableStateOf(config.relayUrl) }
    var name by remember { mutableStateOf(config.deviceName) }
    val normalized = RelayUrls.normalize(url)
    val urlChanged = normalized != null && normalized != config.relayUrl
    val nameValid = name.trim().length in 1..64

    val scroll = rememberScrollState()
    var voiceTop by remember { mutableIntStateOf(-1) }
    // The voice panel's *Voice settings* link brings this section to the top.
    LaunchedEffect(focusVoice, voiceTop) { if (focusVoice && voiceTop >= 0) scroll.scrollTo(voiceTop) }

    Column(modifier.padding(horizontal = 20.dp, vertical = 16.dp).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (title != null || onBack != null) PageHeader(title.orEmpty(), onBack)
        state.notice?.let { Text(it, color = MaterialTheme.colorScheme.error) }

        if (SettingsPart.ACCOUNT in parts) account?.let { AccountSection(it) }
        if (SettingsPart.RELAY in parts) {

        OutlinedTextField(
            shape = FieldShape,
            colors = forgeFieldColors(),
            value = url,
            onValueChange = { url = it },
            label = { Text("Relay URL") },
            isError = normalized == null,
            supportingText = { Text(if (normalized == null) "Use an https:// address" else if (urlChanged) "Changing the relay unpairs all devices." else "") },
            singleLine = true,
        )
        if (urlChanged) Button(onClick = { vm.changeRelayUrl(url) }, shape = ButtonShape) { Text("Change relay") }
        }
        if (SettingsPart.DEVICE_NAME in parts) {

        OutlinedTextField(
            shape = FieldShape,
            colors = forgeFieldColors(),
            value = name,
            onValueChange = { name = it },
            label = { Text("Device name") },
            isError = !nameValid,
            supportingText = { Text("1 to 64 characters") },
            singleLine = true,
        )
        if (nameValid && name.trim() != config.deviceName) Button(onClick = { vm.rename(name) }, shape = ButtonShape) { Text("Save name") }
        }

        if (SettingsPart.FLICK in parts) {
        SectionLabel("Flick sensitivity")
        Choices(
            options = listOf(Sensitivity.LOW to "Low", Sensitivity.MEDIUM to "Medium", Sensitivity.HIGH to "High"),
            selected = config.sensitivity,
            onSelect = vm::setSensitivity,
        )
        }

        if (SettingsPart.LARGE_FILES in parts) {
        SectionLabel("Large files (over ${config.largeFileThresholdMb} MB)")
        Choices(
            options = listOf(LargeFilePolicy.WAIT_FOR_WIFI to "Wait for Wi-Fi", LargeFilePolicy.USE_MOBILE_DATA to "Use mobile data"),
            selected = config.largeFilePolicy,
            onSelect = vm::setPolicy,
        )
        Choices(options = THRESHOLDS.map { it to "$it" }, selected = config.largeFileThresholdMb, onSelect = vm::setThreshold)
        }

        if (SettingsPart.CLIPS in parts) clips?.let { ClipCacheSection(it) }

        if (SettingsPart.VOICE in parts) VoiceSettingsSection(voiceVm, Modifier.onGloballyPositioned { voiceTop = it.positionInParent().y.roundToInt() })

        if (SettingsPart.BLOCKED in parts) friends?.let { f ->
            val friendsUi by f.ui.collectAsState()
            LaunchedEffect(friendsUi.enabled) { if (friendsUi.enabled) f.refresh() }
            BlockedSection(friendsUi, onUnblock = f::unblock)
        }

        if (SettingsPart.UPDATES in parts || SettingsPart.LICENCES in parts) SectionLabel(Messages.ABOUT)
        version?.let { if (SettingsPart.LICENCES in parts) Text("Mjolnir $it", color = Forge.Muted) }
        if (SettingsPart.UPDATES in parts || SettingsPart.LICENCES in parts) {
            val checking = updateCheck == Messages.CHECKING_FOR_UPDATES
            OutlinedButton(onClick = onCheckUpdates, enabled = !checking, shape = ButtonShape, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.CHECK_FOR_UPDATES) }
            updateCheck?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            relayUpdate?.let { r ->
                Text(Messages.relayVersion(r.version), color = Forge.Muted)
                ConfirmedRelayUpdate(onUpdateRelay) { ask ->
                    OutlinedButton(onClick = ask, enabled = !r.busy, shape = ButtonShape, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.UPDATE_RELAY) }
                }
                r.message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
        if (SettingsPart.LICENCES in parts) OutlinedButton(onClick = { licences = true }, shape = ButtonShape, modifier = Modifier.heightIn(min = 48.dp)) { Text(OPEN_SOURCE_LICENCES) }
    }
}

@Composable
internal fun <T> Choices(options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit) {
    Column(Modifier.selectableGroup()) {
        options.forEach { (value, label) ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected = value == selected, role = Role.RadioButton, onClick = { onSelect(value) }),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = value == selected, onClick = null)
                Text(label, Modifier.padding(start = 8.dp))
            }
        }
    }
}

/** A You page's header: Back and the page's title. */
@Composable
internal fun PageHeader(title: String, onBack: (() -> Unit)?) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (onBack != null) app.mjolnir.android.ui.shell.RoundIconButton(app.mjolnir.android.ui.shell.ShellIcons.back, Messages.BACK, onBack)
        Text(title, style = MaterialTheme.typography.titleLarge)
    }
}

/** Settings → *Keep recent clips: 1 GB*: the cap (applied at once and saved), what the cache holds, *Clear clips*. */
@Composable
private fun ClipCacheSection(clips: app.mjolnir.android.chat.ClipCacheSetting) {
    val cap by clips.bytes.collectAsState()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var used by remember { mutableStateOf(0L) }
    var clears by remember { mutableIntStateOf(0) }
    LaunchedEffect(cap, clears) { used = withContext(Dispatchers.IO) { clips.usedBytes() } }
    SectionLabel(Messages.keepRecentClips(cap))
    Choices(
        options = app.mjolnir.client.ChatMediaCache.CAP_CHOICES.map { it to Messages.clipCap(it) }, selected = cap,
        onSelect = { bytes -> scope.launch(Dispatchers.IO) { clips.set(bytes) } },
    )
    Text(Messages.KEEP_RECENT_CLIPS_NOTE, color = Forge.Muted, style = MaterialTheme.typography.bodySmall)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(Messages.clipsUsing(used), Modifier.weight(1f), color = Forge.Muted)
        OutlinedButton(onClick = { scope.launch(Dispatchers.IO) { clips.clear(); clears++ } }, shape = ButtonShape, modifier = Modifier.heightIn(min = 48.dp)) { Text(Messages.CLEAR_CLIPS) }
    }
}
