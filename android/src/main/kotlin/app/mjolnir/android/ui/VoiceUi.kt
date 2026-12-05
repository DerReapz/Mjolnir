package app.mjolnir.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.foundation.shape.RoundedCornerShape
import app.mjolnir.android.ui.shell.Avatar
import app.mjolnir.android.ui.shell.ShellIcons
import app.mjolnir.android.ui.shell.voiceRoomLine
import app.mjolnir.android.ui.shell.voiceScreenSubtitle
import app.mjolnir.android.ui.shell.voiceModeHint
import app.mjolnir.android.ui.shell.RoundIconButton
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.mjolnir.client.Messages
import app.mjolnir.client.voice.VoiceState
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.VoiceRoom

/** What the voice parts of the chat list do. */
class PhoneVoiceActions(
    val onJoin: (VoiceRoom) -> Unit = {},
    val onLeave: () -> Unit = {},
    val onMute: (Boolean) -> Unit = {},
    val onTalking: (Boolean) -> Unit = {},
    val onOpenMic: (Boolean) -> Unit = {},
    val onNewRoom: (spaceId: String) -> Unit = {},
    val onManage: (VoiceRoom) -> Unit = {},
    val onDismissNotice: () -> Unit = {},
    val onDismissMicPrompt: () -> Unit = {},
    val onOpenSettings: () -> Unit = {},
    /** The voice screen's *Change* (sound) and the mode's settings: You → Voice settings. */
    val onVoiceSettings: () -> Unit = {},
    /** Opens the voice screen (a tap on the room this phone is in). */
    val onOpen: () -> Unit = {},
    val onDeafen: (Boolean) -> Unit = {},
)

/**
 * One voice room row per the PhoneServer artboard: the speaker icon, the name (a 🔒 when locked) and `n/8`, then the
 * avatars of the people inside (a green ring while speaking) and their names. A tap joins (the voice screen opens); the
 * room this phone is in opens the voice screen again. Its creator or a manager has ⋯ (Rename, Delete).
 */
@Composable
internal fun VoiceRoomRow(room: VoiceRoom, voice: PhoneVoiceUi, nameOf: (Peer) -> String, actions: PhoneVoiceActions, lockNote: String? = null) {
    val line = voiceRoomLine(room, voice.active, voice.selfId, nameOf)
    val inRoom = voice.active?.roomId == room.id
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).heightIn(min = 44.dp).clip(RoundedCornerShape(10.dp))
                    .background(if (inRoom) Forge.Selected else Color.Transparent)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        val base = if (line.names.isEmpty()) "${Messages.JOIN_VOICE}: ${room.name}, ${line.count}" else "${Messages.JOIN_VOICE}: ${room.name}, ${line.count} — ${line.names}"
                        contentDescription = if (lockNote == null) base else "$base. $lockNote"
                    }
                    .clickable { if (inRoom) actions.onOpen() else actions.onJoin(room) }.padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(ShellIcons.speaker, contentDescription = null, tint = if (inRoom) Forge.Accent else Forge.Muted, modifier = Modifier.size(18.dp))
                Text(
                    room.name, Modifier.weight(1f, fill = false), color = if (inRoom) Forge.Accent else Forge.Muted,
                    fontWeight = if (inRoom) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                if (lockNote != null) LockIcon(lockNote)
                Box(Modifier.weight(1f))
                Text(line.count, color = Forge.Muted, fontSize = 12.sp, maxLines = 1)
            }
            if (voice.canManage(room)) {
                Box(
                    Modifier.size(44.dp).clickable(role = Role.Button) { actions.onManage(room) }
                        .semantics { contentDescription = "Room options: ${room.name}" },
                    contentAlignment = Alignment.Center,
                ) { Text("⋯", color = Forge.Muted, fontSize = 18.sp) }
            }
        }
        if (line.people.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().padding(start = 38.dp, end = 10.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (p in line.people.take(4)) {
                    Avatar(p.id, p.initials, 28.dp, speaking = p.speaking, description = if (p.speaking) "${p.name}, speaking" else p.name)
                }
                Text(line.names, color = Forge.Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 4.dp))
            }
        }
    }
}

/** The 🔒 by a locked category, channel or voice room; [note] (who may see it) is its description. */
@Composable
internal fun LockIcon(note: String) {
    Text("🔒", fontSize = 12.sp, modifier = Modifier.padding(horizontal = 4.dp).semantics { contentDescription = note })
}

/** Talks while held, stops on release or when the press is cancelled. */
@Composable
internal fun HoldToTalkButton(talking: Boolean, onTalking: (Boolean) -> Unit) {
    Box(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(ButtonShape)
            .background(if (talking) Forge.Accent else Forge.SurfaceAlt, ButtonShape)
            .border(1.dp, if (talking) Forge.Accent else Forge.Border, ButtonShape)
            .semantics { role = Role.Button }
            .pointerInput(Unit) {
                detectTapGestures(onPress = {
                    onTalking(true)
                    try { tryAwaitRelease() } finally { onTalking(false) }
                })
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(Messages.PUSH_TO_TALK, color = if (talking) Forge.OnAccent else Forge.Text, fontWeight = FontWeight.SemiBold)
    }
}

/** The microphone was refused: the sentence and *Open settings*. */
@Composable
internal fun MicPromptBar(prompt: MicPrompt, onOpenSettings: () -> Unit, onDismiss: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp)) {
        Text(prompt.text, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onOpenSettings, modifier = Modifier.heightIn(min = 48.dp)) { Text(prompt.action) }
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("Close") }
        }
    }
}

/** Wherever the voice screen is not shown: `In voice: {room}`; tapping it opens the voice screen. */
@Composable
fun InVoiceBar(room: String, onOpen: () -> Unit) {
    Text(
        Messages.inVoice(room), color = Forge.OnAccent, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth().background(Forge.Accent).clickable(role = Role.Button, onClick = onOpen)
            .padding(horizontal = 20.dp, vertical = 12.dp),
    )
}

/** *New voice room*: a name, then Create. */
@Composable
internal fun NewVoiceRoomDialog(spaceName: String, onCreate: (String) -> Unit, onClose: () -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(Messages.NEW_VOICE_ROOM) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(spaceName, color = Forge.Muted)
                VoiceRoomNameField(name) { name = it }
            }
        },
        confirmButton = { TextButton(onClick = { onCreate(name.trim()) }, enabled = name.isNotBlank(), modifier = Modifier.heightIn(min = 48.dp)) { Text("Create") } },
        dismissButton = { TextButton(onClick = onClose, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") } },
    )
}

/** A voice room's options for its creator or the space admin: Rename, and Delete (asked to confirm). */
@Composable
internal fun VoiceRoomDialog(room: VoiceRoom, onRename: (String) -> Unit, onDelete: () -> Unit, onClose: () -> Unit) {
    var mode by rememberSaveable { mutableStateOf("main") }
    var name by rememberSaveable { mutableStateOf(room.name) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("🔊 ${room.name}", maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = when (mode) {
            "rename" -> ({ VoiceRoomNameField(name) { name = it } })
            "delete" -> ({ Text(Messages.deleteVoiceRoomConfirm(room.name)) })
            else -> null
        },
        confirmButton = {
            when (mode) {
                "rename" -> TextButton(onClick = { onRename(name.trim()); onClose() }, enabled = name.isNotBlank(), modifier = Modifier.heightIn(min = 48.dp)) { Text("Save") }
                "delete" -> TextButton(onClick = { onDelete(); onClose() }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                else -> Row {
                    TextButton(onClick = { mode = "rename" }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Rename") }
                    TextButton(onClick = { mode = "delete" }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                }
            }
        },
        dismissButton = { TextButton(onClick = onClose, modifier = Modifier.heightIn(min = 48.dp)) { Text(if (mode == "main") "Close" else "Cancel") } },
    )
}

@Composable
private fun VoiceRoomNameField(name: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        name, { onChange(it.take(Limits.MAX_SPACE_NAME_LENGTH)) }, singleLine = true, shape = FieldShape, colors = forgeFieldColors(),
        label = { Text(Messages.VOICE_ROOM_NAME) }, modifier = Modifier.fillMaxWidth(),
    )
}

/**
 * The voice screen per the PhoneVoice artboard, opened by joining a room or a call (and from `In voice: …`): Back (voice
 * keeps going), the room with `{place} · n of 8` and Invite; a tile per person (green border while speaking, the muted
 * icon, "You" for this phone); the Sound line with *Change*; Push to talk / Open mic (and Hold to talk); Deafen, Mute
 * (the big button) and Leave; and the line saying voice goes on with the screen off.
 */
@Composable
fun VoiceScreen(
    voice: PhoneVoiceUi, nameOf: (Peer) -> String, selfName: String, place: String, sound: String,
    onBack: () -> Unit, onInvite: (() -> Unit)?, actions: PhoneVoiceActions, modifier: Modifier = Modifier,
) {
    val active = voice.active ?: return
    val room = voice.activeRoom
    val people = room?.participants ?: emptyList()
    Column(modifier.fillMaxSize().background(Forge.Rail)) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            RoundIconButton(ShellIcons.back, Messages.backKeepsVoice(place.ifEmpty { Messages.SERVERS }), onBack, fill = Forge.Surface)
            Column(Modifier.weight(1f)) {
                Text(active.roomName, fontFamily = SpaceGrotesk, fontWeight = FontWeight.Bold, fontSize = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val sub = when {
                    active.state is VoiceState.Reconnecting -> Messages.RECONNECTING
                    room != null && place.isNotEmpty() -> voiceScreenSubtitle(place, people.size, room.maxParticipants)
                    else -> place
                }
                if (sub.isNotEmpty()) Text(sub, color = Forge.Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (onInvite != null) RoundIconButton(ShellIcons.invite, Messages.inviteTo(active.roomName), onInvite, fill = Forge.Surface)
        }
        voice.notice?.let { NoticeBar(it, actions.onDismissNotice) }
        voice.micPrompt?.let { MicPromptBar(it, actions.onOpenSettings, actions.onDismissMicPrompt) }
        val tiles = people.ifEmpty { null }
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val entries: List<Pair<String, String>> = tiles?.map { it.deviceId to (if (it.deviceId == voice.selfId) Messages.YOU else nameOf(it)) }
                ?: listOf((voice.selfId ?: "me") to Messages.YOU)
            for (pair in entries.chunked(2)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    for ((id, label) in pair) {
                        val speaking = id in active.speaking
                        val muted = active.showsMuted(id, voice.selfId)
                        val initialsName = if (id == voice.selfId) selfName else label
                        Column(
                            Modifier.weight(1f).height(170.dp).clip(RoundedCornerShape(16.dp)).background(Forge.Surface)
                                .border(3.dp, if (speaking) Forge.Online else Color.Transparent, RoundedCornerShape(16.dp))
                                .semantics(mergeDescendants = true) {
                                    contentDescription = label + (if (speaking) ", speaking" else "") + (if (muted) ", muted" else "")
                                },
                            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
                        ) {
                            Avatar(id, app.mjolnir.client.initials(initialsName), 72.dp)
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(horizontal = 8.dp)) {
                                Text(label, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                if (muted) Icon(ShellIcons.micOff, contentDescription = null, tint = Forge.Danger, modifier = Modifier.size(14.dp))
                            }
                        }
                    }
                    if (pair.size == 1) Box(Modifier.weight(1f))
                }
            }
        }
        Row(
            Modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Forge.Column)
                .border(1.dp, Forge.Border, RoundedCornerShape(12.dp)).padding(start = 14.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(ShellIcons.speaker, contentDescription = null, tint = Forge.Muted, modifier = Modifier.size(18.dp))
            Text(
                androidx.compose.ui.text.buildAnnotatedString {
                    append("${Messages.SOUND}: ")
                    pushStyle(androidx.compose.ui.text.SpanStyle(color = Forge.Text)); append(sound); pop()
                },
                Modifier.weight(1f), color = Forge.Muted, fontSize = 13.sp,
            )
            TextButton(onClick = actions.onVoiceSettings, modifier = Modifier.heightIn(min = 44.dp)) { Text(Messages.CHANGE, color = Forge.Text, fontSize = 13.sp) }
        }
        Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp).fillMaxWidth().border(1.dp, Forge.Border, ButtonShape).clip(ButtonShape)) {
            for ((label, open) in listOf(Messages.PUSH_TO_TALK to false, Messages.OPEN_MIC to true)) {
                val on = active.openMic == open
                Text(
                    label, color = if (on) Forge.OnAccent else Forge.Text, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                    textAlign = TextAlign.Center, fontSize = 14.sp,
                    modifier = Modifier.weight(1f).background(if (on) Forge.Accent else Color.Transparent)
                        .clickable(role = Role.RadioButton) { if (!on) actions.onOpenMic(open) }.padding(vertical = 12.dp),
                )
            }
        }
        if (!active.openMic) Box(Modifier.padding(horizontal = 16.dp)) { HoldToTalkButton(active.talking, actions.onTalking) }
        Row(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(18.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
            RoundIconButton(
                if (active.deafened) ShellIcons.headphonesOff else ShellIcons.headphones, if (active.deafened) Messages.UNDEAFEN else Messages.DEAFEN,
                { actions.onDeafen(!active.deafened) }, size = 60.dp, fill = if (active.deafened) Forge.DangerFill else Forge.Selected,
                tint = if (active.deafened) Forge.OnUnread else Forge.Text,
            )
            RoundIconButton(
                if (active.muted) ShellIcons.micOff else ShellIcons.mic, if (active.muted) Messages.UNMUTE_MICROPHONE else Messages.MUTE_MICROPHONE,
                { actions.onMute(!active.muted) }, size = 84.dp, fill = if (active.muted) Forge.Selected else Forge.Accent,
                tint = if (active.muted) Forge.Danger else Forge.OnAccent,
            )
            RoundIconButton(ShellIcons.hangUp, Messages.LEAVE_VOICE_CALL, actions.onLeave, size = 60.dp, fill = Forge.DangerFill, tint = Forge.OnUnread)
        }
        Text(
            voiceModeHint(active.openMic), color = Forge.Muted, fontSize = 12.sp, textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 18.dp),
        )
    }
}
