package app.mjolnir.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.mjolnir.client.Messages
import app.mjolnir.client.voice.ActiveVoice
import app.mjolnir.client.voice.VoiceState
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.Space
import app.mjolnir.protocol.VoiceRoom

/** What the chat list's voice parts show: the rooms of every space, and the room this device is in. */
class VoiceUi(
    /** False on a relay without voice rooms: nothing about voice shows. */
    val supported: Boolean = false,
    val spaces: List<Space> = emptyList(),
    val rooms: Map<String, List<VoiceRoom>> = emptyMap(),
    val active: ActiveVoice? = null,
    /** Why the last session ended (or a room action failed); shown until dismissed. */
    val notice: String? = null,
) {
    /** The room [active] is in, as last listed. */
    val activeRoom: VoiceRoom? get() = active?.let { a -> rooms.values.firstNotNullOfOrNull { list -> list.find { it.id == a.roomId } } }
}

class VoiceActions(
    val onJoin: (VoiceRoom) -> Unit = {},
    val onLeave: () -> Unit = {},
    val onMute: (Boolean) -> Unit = {},
    val onTalking: (Boolean) -> Unit = {},
    val onOpenMic: (Boolean) -> Unit = {},
    val onCreateRoom: (spaceId: String, name: String) -> Unit = { _, _ -> },
    val onRename: (VoiceRoom, String) -> Unit = { _, _ -> },
    val onDelete: (VoiceRoom) -> Unit = {},
    val onDismissNotice: () -> Unit = {},
    /** Opens Settings, where the voice settings are (the user panel's gear). */
    val onVoiceSettings: () -> Unit = {},
    /** The user panel's headphones: deafen or undeafen. */
    val onDeafen: (Boolean) -> Unit = {},
)

/**
 * Hold-to-talk on the `` ` `` key: down starts talking, up stops. Returns whether the event was used; only in push to
 * talk (open mic leaves the key to typing). Key repeats while held are used but do not repeat the call.
 */
fun pushToTalkKey(e: KeyEvent, active: ActiveVoice?, onTalking: (Boolean) -> Unit): Boolean {
    if (e.key != Key.Grave || active == null || active.openMic) return false
    when (e.type) {
        // A text field with focus gets the key as a character; a release still ends talking that began before it took focus.
        KeyEventType.KeyDown -> if (TextInputFocus.any) return false else if (!active.talking) onTalking(true)
        KeyEventType.KeyUp -> if (TextInputFocus.any && !active.talking) return false else onTalking(false)
        else -> return false
    }
    return true
}

/** Which text inputs have focus right now: the push-to-talk key is typing, not talking, while one does. */
internal object TextInputFocus {
    private val focused = java.util.Collections.synchronizedSet(HashSet<Any>())
    val any: Boolean get() = focused.isNotEmpty()
    fun set(owner: Any, on: Boolean) { if (on) focused.add(owner) else focused.remove(owner) }
    fun clear() = focused.clear()
}

/** Marks a text input: while it has focus, `` ` `` types instead of talking. */
@Composable
internal fun Modifier.trackTextFocus(): Modifier {
    val owner = remember { Any() }
    androidx.compose.runtime.DisposableEffect(owner) { onDispose { TextInputFocus.set(owner, false) } }
    return this.onFocusChanged { TextInputFocus.set(owner, it.isFocused) }
}

/** The voice room rows of one server without categories, under the `Voice` label, and the button that makes a new room. */
@Composable
internal fun VoiceRoomsSection(
    spaceId: String, ui: VoiceUi, nicknameOf: (Peer) -> String, actions: VoiceActions, onNewRoom: () -> Unit,
    canManage: (VoiceRoom) -> Boolean = { false }, onManage: (VoiceRoom) -> Unit = {}, selfId: String? = null,
) {
    Text(Messages.VOICE, style = voiceBody(12, ForgeFonts.inter600, Forge.muted), modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 6.dp, bottom = 2.dp))
    for (room in ui.rooms[spaceId].orEmpty()) VoiceRoomRow(room, ui, nicknameOf, actions, canManage(room), onManage, selfId = selfId)
    NewVoiceRoomButton(onNewRoom)
}

@Composable
internal fun NewVoiceRoomButton(onNewRoom: () -> Unit) = Text(
    Messages.NEW_VOICE_CHANNEL, style = voiceBody(13, ForgeFonts.inter600, Forge.accent),
    modifier = Modifier.fillMaxWidth().heightIn(min = 34.dp).clip(Forge.rowShape).clickable(role = Role.Button, onClick = onNewRoom).padding(horizontal = 10.dp, vertical = 8.dp),
)

/**
 * One voice room (the DesktopServer artboard): the speaker icon and name (🔒 with [lockNote] when locked), `n/8` while
 * anyone is in it, its options for those who manage it, then the people inside, each with their avatar (a green ring
 * while speaking) and a red muted icon. Speaking is known for the room this PC is in; muted for every room.
 */
@Composable
internal fun VoiceRoomRow(
    room: VoiceRoom, ui: VoiceUi, nicknameOf: (Peer) -> String, actions: VoiceActions,
    canManage: Boolean, onManage: (VoiceRoom) -> Unit, lockNote: String? = null, selfId: String? = null,
) {
    val names = room.participants.joinToString(", ") { nicknameOf(it) }
    val active = ui.active?.takeIf { it.roomId == room.id }
    val inRoom = active != null
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 34.dp).clip(Forge.rowShape),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier.weight(1f).heightIn(min = 34.dp)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = if (names.isEmpty()) room.name else "${room.name} — $names"
                    }
                    .clickable { actions.onJoin(room) }.padding(start = 10.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ForgeIcon(SPEAKER, if (inRoom) Forge.text else Forge.muted, 16.dp)
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        room.name, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = voiceBody(14, if (inRoom) ForgeFonts.inter600 else ForgeFonts.inter400, if (inRoom) Forge.text else Forge.muted),
                    )
                    if (lockNote != null) LockIcon(lockNote)
                }
                if (room.participants.isNotEmpty()) Text(Messages.voiceCount(room.participants.size, room.maxParticipants), style = voiceBody(11, color = Forge.muted))
            }
            if (canManage) Text(
                "⋯", style = voiceBody(16, color = Forge.muted),
                modifier = Modifier.clip(Forge.rowShape).clickable(role = Role.Button) { onManage(room) }.padding(horizontal = 10.dp, vertical = 6.dp)
                    .semantics { contentDescription = "Room options: ${room.name}" },
            )
        }
        if (room.participants.isNotEmpty()) Column(
            Modifier.fillMaxWidth().padding(start = 34.dp, top = 2.dp, bottom = 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            for (p in room.participants) {
                val speaking = active != null && p.deviceId in active.speaking
                val muted = if (active != null) active.showsMuted(p.deviceId, selfId) else p.deviceId in room.mutedIds
                Row(Modifier.fillMaxWidth().heightIn(min = 26.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    app.mjolnir.desktop.ui.shell.Avatar(p.deviceId, nicknameOf(p), 22.dp, speaking = speaking)
                    Text(nicknameOf(p), Modifier.weight(1f), style = voiceBody(13, color = if (speaking) Forge.text else Forge.muted), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (muted) Box(Modifier.padding(end = 8.dp).semantics { contentDescription = "Muted" }) { ForgeIcon(MIC_OFF, Forge.danger, 14.dp) }
                }
            }
        }
    }
}

private val SPEAKER = listOf("M11 5L6 9H2v6h4l5 4V5z", "M15.5 8.5a5 5 0 0 1 0 7")
private val MIC_OFF = listOf("M9 9v3a3 3 0 0 0 5 2", "M15 9.5V5a3 3 0 0 0-6 0", "M19 11a7 7 0 0 1-1.2 3.9M5 11a7 7 0 0 0 11 5.7M12 18v3M3 3l18 18")
private val LOCK = listOf("M7 11h10a2 2 0 0 1 2 2v6a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2v-6a2 2 0 0 1 2-2z", "M8 11V7a4 4 0 0 1 8 0v4")
private val HANG_UP = listOf("M3 15c5-5 13-5 18 0l-2 3-4-1v-3a10 10 0 0 0-6 0v3l-4 1z")

/** The lock of a locked category, channel or voice room; [note] (`Only D&D can see this channel.`) is what it says. */
@Composable
internal fun LockIcon(note: String, tint: androidx.compose.ui.graphics.Color = Forge.muted) =
    Box(Modifier.padding(horizontal = 4.dp).semantics { contentDescription = note }) { ForgeIcon(LOCK, tint, 12.dp) }

/**
 * The "Voice connected" bar above the user panel (the DesktopServer artboard): the room and its server, and the red
 * hang-up. Under it, how to talk: Push to talk (with the hold button) or Open mic (with the headphones hint).
 */
@Composable
internal fun VoiceConnectedBar(ui: VoiceUi, serverName: String?, actions: VoiceActions) {
    val active = ui.active ?: return
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(topStart = 10.dp, topEnd = 10.dp)
    Column(
        Modifier.padding(horizontal = 8.dp).fillMaxWidth().background(Forge.voiceFill, shape).border(1.dp, Forge.voiceBorder, shape)
            .padding(start = 10.dp, end = 6.dp, top = 6.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                val reconnecting = active.state is VoiceState.Reconnecting
                Text(if (reconnecting) Messages.RECONNECTING else Messages.VOICE_CONNECTED, style = voiceBody(13, ForgeFonts.inter600, if (reconnecting) Forge.accent else Forge.online), maxLines = 1)
                Text(
                    serverName?.let { Messages.roomInServer(active.roomName, it) } ?: active.roomName,
                    style = voiceBody(12, color = Forge.muted), maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            app.mjolnir.desktop.ui.shell.IconButton(
                HANG_UP, Messages.LEAVE_VOICE_CALL, onClick = actions.onLeave, tint = Forge.danger, fill = Forge.dangerFill,
                visual = 34.dp, iconSize = 16.dp,
            )
        }
        Row(Modifier.fillMaxWidth().border(1.dp, Forge.voiceBorder, Forge.buttonShape).clip(Forge.buttonShape)) {
            for ((label, open) in listOf(Messages.PUSH_TO_TALK to false, Messages.OPEN_MIC to true)) {
                val on = active.openMic == open
                Box(
                    Modifier.weight(1f).heightIn(min = 44.dp).background(if (on) Forge.accent else androidx.compose.ui.graphics.Color.Transparent)
                        .clickable(role = Role.RadioButton) { if (!on) actions.onOpenMic(open) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(label, style = voiceBody(12, if (on) ForgeFonts.inter600 else ForgeFonts.inter400, if (on) Forge.onAccent else Forge.text), textAlign = TextAlign.Center)
                }
            }
        }
        if (active.openMic) {
            Text(Messages.USE_HEADPHONES, style = voiceBody(12, color = Forge.muted))
        } else {
            HoldToTalkButton(active.talking, actions.onTalking)
        }
    }
}

/** Talks while held (pointer down), stops on release or when the press is cancelled. */
@Composable
private fun HoldToTalkButton(talking: Boolean, onTalking: (Boolean) -> Unit) {
    Box(
        Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(Forge.buttonShape)
            .background(if (talking) Forge.accent else Forge.panel, Forge.buttonShape)
            .border(1.dp, if (talking) Forge.accent else Forge.voiceBorder, Forge.buttonShape)
            .semantics { role = Role.Button }
            .pointerInput(Unit) {
                detectTapGestures(onPress = {
                    onTalking(true)
                    try { tryAwaitRelease() } finally { onTalking(false) }
                })
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(Messages.HOLD_TO_TALK, style = voiceBody(12, ForgeFonts.inter600, if (talking) Forge.onAccent else Forge.text))
    }
}

/** A voice room's options for its creator or the server admin: *Rename* and *Delete* (asked to confirm). */
@Composable
internal fun VoiceRoomDialog(room: VoiceRoom, actions: VoiceActions, onClose: () -> Unit) {
    var mode by remember { mutableStateOf("main") }
    var name by remember { mutableStateOf(room.name) }
    val valid = name.isNotBlank()
    ForgeModal(onDismiss = onClose) {
        Text("🔊 ${room.name}", style = androidx.compose.material3.MaterialTheme.typography.titleMedium)
        when (mode) {
            "rename" -> {
                ForgeInput(name, { name = it.take(Limits.MAX_SPACE_NAME_LENGTH) }, modifier = Modifier.trackTextFocus(), placeholder = Messages.VOICE_CHANNEL_NAME, onEnter = { if (valid) { actions.onRename(room, name.trim()); onClose() } })
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
                    ForgeSecondaryButton("Cancel", onClick = onClose)
                    ForgePrimaryButton("Save", enabled = valid, onClick = { actions.onRename(room, name.trim()); onClose() })
                }
            }
            "delete" -> {
                Text(Messages.deleteVoiceRoomConfirm(room.name), style = voiceBody(13, color = Forge.muted))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
                    ForgeSecondaryButton("Cancel", onClick = onClose)
                    ForgePrimaryButton("Delete", onClick = { actions.onDelete(room); onClose() })
                }
            }
            else -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
                ForgeSecondaryButton("Close", onClick = onClose)
                ForgeSecondaryButton("Rename", onClick = { mode = "rename" })
                ForgePrimaryButton("Delete", onClick = { mode = "delete" })
            }
        }
    }
}

/** The last voice failure or ending, with a way to dismiss it. */
@Composable
internal fun VoiceNotice(text: String, onDismiss: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, style = voiceBody(12, color = Forge.muted), modifier = Modifier.weight(1f))
        Text("×", style = voiceBody(16, color = Forge.muted), modifier = Modifier.clickable(role = Role.Button, onClick = onDismiss).padding(horizontal = 8.dp).semantics { contentDescription = "Dismiss" })
    }
}

/** *New voice room*: a name, then Create. */
@Composable
internal fun NewVoiceRoomDialog(spaceName: String, onCreate: (String) -> Unit, onClose: () -> Unit) {
    var name by remember { mutableStateOf("") }
    val valid = name.isNotBlank()
    ForgeModal(onDismiss = onClose) {
        Text(Messages.NEW_VOICE_CHANNEL, style = androidx.compose.material3.MaterialTheme.typography.titleMedium)
        Text(spaceName, style = voiceBody(12, color = Forge.muted))
        ForgeInput(name, { name = it.take(Limits.MAX_SPACE_NAME_LENGTH) }, modifier = Modifier.trackTextFocus(), placeholder = Messages.VOICE_CHANNEL_NAME, onEnter = { if (valid) onCreate(name.trim()) })
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
            ForgeSecondaryButton("Cancel", onClick = onClose)
            ForgePrimaryButton("Create", enabled = valid, onClick = { onCreate(name.trim()) })
        }
    }
}

private fun voiceBody(size: Int, family: androidx.compose.ui.text.font.FontFamily = ForgeFonts.inter400, color: androidx.compose.ui.graphics.Color = Forge.text) =
    androidx.compose.ui.text.TextStyle(fontFamily = family, fontSize = size.sp, color = color)
