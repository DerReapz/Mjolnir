package app.mjolnir.server

import app.mjolnir.protocol.CreateVoiceRoomRequest
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.ErrorResponse
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.Permission
import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.MjolnirJson
import app.mjolnir.protocol.VoiceMute
import app.mjolnir.protocol.VoiceRoom
import app.mjolnir.protocol.VoiceRoster
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/** The wire view of [row] with the people currently in it (their person ids and display names). */
fun RelayDeps.voiceRoomView(row: VoiceRoomRow): VoiceRoom =
    VoiceRoom(
        row.id, row.spaceId, row.name, row.creatorId,
        voice.participants(row.id).map { id -> store.person(id)?.toPeer() ?: store.device(id)?.toPeer() ?: Peer(id, "Unknown device", DeviceKind.PC) },
        maxParticipants = limits.maxVoicePerRoom,
        mutedIds = voice.mutedIn(row.id),
        categoryId = row.categoryId,
        access = row.access,
        position = row.position,
    )

/** Tells every device of every member of the room's space who may see it that [row] changed. */
fun emitVoiceRoomChanged(deps: RelayDeps, row: VoiceRoomRow) {
    deps.emitToPeople(deps.access.roomAudience(row.id), RelayEvent.VoiceRoomChanged(deps.voiceRoomView(row)))
}

/**
 * Person [personId] left (or was removed from) [spaceId]: their seat in that space's voice rooms is freed (whichever
 * device holds it) and the remaining members hear it.
 */
fun kickFromVoice(deps: RelayDeps, spaceId: String, personId: String) {
    for (room in deps.store.voiceRoomsIn(spaceId)) {
        if (deps.voice.leave(room.id, personId)) {
            deps.voice.onRemoved(room.id, listOf(personId))
            emitVoiceRoomChanged(deps, room)
        }
    }
}

/** True when person [personId] is a member of [spaceId]. */
private fun RelayDeps.personInSpace(spaceId: String, personId: String): Boolean =
    store.members(spaceId).any { it.id == personId }

/** The close code of every voice socket close the relay makes; the reason text says why. */
const val VOICE_CLOSE_CODE: Short = 4000

/** Longest mute text frame a client may send (`{"type":"mute","muted":false}` is 31 characters); longer ones are ignored. */
private const val MAX_MUTE_TEXT = 256

/** Largest Opus packet (RFC 6716); an audio frame from a client is `[seq: u16 BE][1..1275 bytes of Opus]`. */
private const val MAX_OPUS_BYTES = 1275

/** The close a client sends to leave a room for good (no grace); any other close keeps its slot for the grace. */
val VOICE_LEAVE = CloseReason(CloseReason.Codes.NORMAL, "leave")

private fun voiceClose(reason: String) = CloseReason(VOICE_CLOSE_CODE, reason)

/** Closes [link] with [reason] and returns at once; a link that does not close in time is cut. */
private fun RelayDeps.closeLink(link: VoiceLink, reason: String) {
    asyncScope.launch {
        val closed = try {
            withTimeoutOrNull(2_000) { link.session.close(voiceClose(reason)); true } ?: false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
        if (!closed) link.session.cancel()
    }
}

/**
 * Sends [roomId]'s current roster to every open socket in the room and records it as the one audio is indexed by.
 * With [only] (a silent takeover: nothing changed for the others) just that socket gets the roster the others hold.
 */
private fun RelayDeps.sendRoster(roomId: String, only: VoiceLink? = null) {
    synchronized(voice.roomLockFor(roomId)) {
        val roster = (if (only != null) voice.sentRosters[roomId] else null) ?: voice.participants(roomId)
        val previous = voice.sentRosters[roomId]
        if (roster.isEmpty()) {
            voice.sentRosters.remove(roomId)
            voice.roomSpaces.remove(roomId)
        } else {
            voice.sentRosters[roomId] = roster
        }
        val muted = voice.mutedIn(roomId).filter { it in roster }
        val text = MjolnirJson.encodeToString(VoiceRoster.serializer(), VoiceRoster(participants = roster, muted = muted))
        val targets = if (only != null) listOf(only) else roster.mapNotNull { id -> voice.linkOf(id)?.takeIf { it.roomId == roomId } }
        for (l in targets) {
            // Control frames go out first, so audio still queued under the old order would follow the new roster and be
            // credited to whoever now has its index: drop it (stale audio is worthless anyway). A mute change keeps it.
            if (roster != previous) l.dropQueuedAudio()
            // Rosters are rare; a socket that lets them pile up is stuck, and is cut (it may reconnect within the grace).
            if (!l.control.trySend(text).isSuccess) l.session.cancel()
        }
    }
}

/** [roomId]'s participants changed: its sockets get the roster, its space's members the room (a call room: its call, see [callParticipantsChanged]). */
private fun RelayDeps.voiceParticipantsChanged(roomId: String) {
    sendRoster(roomId)
    store.voiceRoom(roomId)?.let { emitVoiceRoomChanged(this, it) }
    callParticipantsChanged(roomId)
}

/** Relays one audio frame of [link] to the other open sockets of its room, prefixed with the sender's index in the last roster sent. */
private fun RelayDeps.forward(link: VoiceLink, data: ByteArray) {
    if (data.size < 3 || data.size > 2 + MAX_OPUS_BYTES) return
    synchronized(voice.roomLockFor(link.roomId)) {
        if (voice.linkOf(link.personId) !== link) return
        // The roster the receivers hold; a sender not in it yet waits until it goes out.
        val roster = voice.sentRosters[link.roomId] ?: return
        val index = roster.indexOf(link.personId)
        if (index !in 0..255) return
        val out = ByteArray(data.size + 1)
        out[0] = index.toByte()
        data.copyInto(out, 1)
        for (id in roster) {
            if (id != link.personId) voice.linkOf(id)?.takeIf { it.roomId == link.roomId }?.offerAudio(out)
        }
    }
}

/** A text frame from [link]: a mute change (`{"type":"mute","muted":…}`) is recorded and shown to the room; anything else is ignored. */
private fun RelayDeps.voiceText(link: VoiceLink, text: String) {
    if (text.length > MAX_MUTE_TEXT) return
    val mute = try {
        MjolnirJson.decodeFromString(VoiceMute.serializer(), text).takeIf { it.type == "mute" }
    } catch (e: Exception) {
        null
    } ?: return
    val changed = synchronized(voice.lockFor(link.personId)) {
        voice.linkOf(link.personId) === link && voice.setMuted(link.roomId, link.personId, mute.muted)
    }
    if (changed) voiceParticipantsChanged(link.roomId)
}

/** The space of [roomId]: remembered from a join, so it is still known while the room is being deleted. */
private fun RelayDeps.spaceOfRoom(roomId: String): String? = voice.roomSpaces[roomId] ?: store.voiceRoom(roomId)?.spaceId

/** Where a voice socket may sit: a room of [spaceId] (null: a call room), of at most [max] people. */
private class Seat(val spaceId: String?, val max: Int)

private class VoiceJoin(val replaced: VoiceLink?, val movedFrom: String?, val silent: Boolean)

/**
 * Puts [link]'s person in its room (of at most [max] people) and makes [link] their socket; null when the room is full
 * (nothing changes then). [VoiceJoin.replaced] is the person's previous socket, from this device or another.
 */
private fun RelayDeps.joinVoice(link: VoiceLink, max: Int): VoiceJoin? = synchronized(voice.lockFor(link.personId)) {
    val already = voice.roomOf(link.personId) == link.roomId
    val result = voice.join(link.roomId, link.personId, max)
    if (result == VoiceHub.JoinResult.FULL) return null
    val replaced = voice.links.put(link.personId, link)
    voice.graces.remove(link.personId)?.job?.cancel()
    VoiceJoin(replaced, (result as? VoiceHub.JoinResult.MOVED)?.previousRoomId, already)
}

/**
 * [link] closed. A deliberate leave ([leave]: the client closed with [VOICE_LEAVE]) removes its person at once; a dropped
 * link keeps the person listed for [RelayDeps.voiceGraceMs], so a reconnect within it (from any of their devices) takes
 * the seat back silently. Nothing happens when the link was already replaced (`replaced` / `moved`: the person is still
 * seated on the new link) or kicked.
 */
private fun RelayDeps.voiceLinkClosed(link: VoiceLink, leave: Boolean) {
    val personId = link.personId
    val roomId = link.roomId
    var left = false
    synchronized(voice.lockFor(personId)) {
        if (voice.links[personId] !== link) return
        if (voice.roomOf(personId) != roomId) {
            voice.links.remove(personId, link)
            return
        }
        if (leave) {
            voice.links.remove(personId, link)
            left = voice.leave(roomId, personId)
        } else {
            lateinit var grace: VoiceGrace
            val job = asyncScope.launch(start = CoroutineStart.LAZY) {
                try {
                    delay(voiceGraceMs)
                    var gone = false
                    synchronized(voice.lockFor(personId)) {
                        if (voice.graces[personId] === grace && voice.links[personId] == null) gone = voice.leave(roomId, personId)
                        voice.graces.remove(personId, grace)
                    }
                    if (gone) {
                        val spaceId = spaceOfRoom(roomId)
                        voiceParticipantsChanged(roomId)
                        onVoiceChanged(personId, listOfNotNull(spaceId), wasInVoice = true, deviceId = link.deviceId)
                    }
                } finally {
                    voice.graces.remove(personId, grace)
                }
            }
            grace = VoiceGrace(link.deviceId, job)
            voice.graces.put(personId, grace)?.job?.cancel()
            voice.links.remove(personId, link)
            job.start()
        }
    }
    if (left) {
        val spaceId = spaceOfRoom(roomId)
        voiceParticipantsChanged(roomId)
        onVoiceChanged(personId, listOfNotNull(spaceId), wasInVoice = true, deviceId = link.deviceId)
    }
}

/**
 * The relay removed [personIds] from [roomId] (the room was deleted, or they left or were removed from its space): their
 * sockets close at once (`room_deleted` / `removed`), with no grace, and the rest of the room gets the new roster.
 */
private fun RelayDeps.kickedFromVoice(roomId: String, personIds: List<String>) {
    val reason = voice.closeReasons[roomId]
        ?: if (store.voiceRoom(roomId) == null && calls.callOfRoom(roomId) == null) "room_deleted" else "removed"
    val spaceId = spaceOfRoom(roomId)
    val seatDevices = HashMap<String, String>()
    for (id in personIds) {
        val link = synchronized(voice.lockFor(id)) {
            if (voice.roomOf(id) == null) voice.graces.remove(id)?.let { it.job.cancel(); seatDevices[id] = it.deviceId }
            voice.links[id]?.takeIf { it.roomId == roomId && voice.links.remove(id, it) }
        }
        link?.let { seatDevices[id] = it.deviceId; closeLink(it, reason) }
    }
    sendRoster(roomId)
    personIds.forEach { onVoiceChanged(it, listOfNotNull(spaceId), wasInVoice = true, deviceId = seatDevices[it]) }
}

/**
 * Device [deviceId] was signed out: if it holds its person's seat (an open link, or one within its grace), the seat is
 * freed at once (the link closes with `removed`, no grace) and the room and presence are updated. The device's row may
 * already be gone: the seat is found from the voice state alone.
 */
internal fun RelayDeps.freeSeatOf(deviceId: String) {
    val personId = voice.links.values.firstOrNull { it.deviceId == deviceId }?.personId
        ?: voice.graces.entries.firstOrNull { it.value.deviceId == deviceId }?.key
        ?: return
    var link: VoiceLink? = null
    var roomId: String? = null
    synchronized(voice.lockFor(personId)) {
        val open = voice.links[personId]
        val grace = voice.graces[personId]
        if (open?.deviceId == deviceId) {
            voice.links.remove(personId, open)
            link = open
            roomId = open.roomId
        } else if (open == null && grace?.deviceId == deviceId) {
            voice.graces.remove(personId, grace)
            grace.job.cancel()
            roomId = voice.roomOf(personId)
        } else return
        if (roomId?.let { voice.leave(it, personId) } != true) roomId = null
    }
    link?.let { closeLink(it, "removed") }
    roomId?.let { r ->
        val spaceId = spaceOfRoom(r)
        voiceParticipantsChanged(r)
        onVoiceChanged(personId, listOfNotNull(spaceId), wasInVoice = true, deviceId = deviceId)
    }
}

private suspend fun ApplicationCall.error(status: HttpStatusCode, code: String) = respond(status, ErrorResponse(code))

fun Route.voiceRoutes(deps: RelayDeps) {
    val store = deps.store
    deps.voice.onRemoved = { roomId, personIds -> deps.kickedFromVoice(roomId, personIds) }

    /**
     * The space of [roomId] when [personId] may be in it (the room exists, they are a member of its space and its lock
     * lets them see it), else null.
     */
    fun spaceToJoin(roomId: String, personId: String): String? =
        store.voiceRoom(roomId)?.spaceId?.takeIf { s -> deps.personInSpace(s, personId) && deps.access.canSeeRoom(roomId, personId) }

    /**
     * Where [personId] may be seated for [roomId]: a space's voice room ([spaceToJoin], the relay's per-room limit), or a
     * call room of a chat they are in (no space; 2 people in a DM, 10 in a group DM). Null when they may not.
     */
    fun seatFor(roomId: String, personId: String): Seat? =
        deps.callToJoin(roomId, personId)?.let { Seat(null, it.maxParticipants) }
            ?: spaceToJoin(roomId, personId)?.let { Seat(it, deps.limits.maxVoicePerRoom) }

    /**
     * The room for `{id}` when the caller (a person) may see it and is its creator, the space admin or holds Manage
     * channels; else answers 404 or 403 `not_owner` and returns null.
     */
    suspend fun ApplicationCall.manageable(): Pair<VoiceRoomRow, String>? {
        val me = principal<DevicePrincipal>()!!.personId
        val row = store.voiceRoom(parameters["id"]!!)
        val space = row?.let { store.space(it.spaceId) }
        if (row == null || space == null || store.members(space.id).none { it.id == me } || !deps.access.canSeeRoom(row.id, me)) {
            error(HttpStatusCode.NotFound, "not_found")
            return null
        }
        if (row.creatorId != me && space.adminId != me && Permission.MANAGE_CHANNELS !in deps.access.permissions(space.id, me)) {
            error(HttpStatusCode.Forbidden, "not_owner")
            return null
        }
        return row to me
    }

    authenticate("device") {
        get("/v1/spaces/{id}/voice-rooms") {
            val me = call.principal<DevicePrincipal>()!!.personId
            val space = store.space(call.parameters["id"]!!)
            if (space == null || store.members(space.id).none { it.id == me }) return@get call.error(HttpStatusCode.NotFound, "not_found")
            call.respond(deps.access.visibleRooms(space.id, me).map { deps.voiceRoomView(it) })
        }

        post("/v1/spaces/{id}/voice-rooms") {
            val me = call.principal<DevicePrincipal>()!!.personId
            val space = store.space(call.parameters["id"]!!)
            if (space == null || store.members(space.id).none { it.id == me }) return@post call.error(HttpStatusCode.NotFound, "not_found")
            // Ruling R-SR1: only Manage channels (the admin always) shapes the server's layout.
            if (Permission.MANAGE_CHANNELS !in deps.access.permissions(space.id, me)) return@post call.error(HttpStatusCode.Forbidden, "missing_permission")
            val req = call.receive<CreateVoiceRoomRequest>()
            val name = validSpaceName(req.name) ?: return@post call.error(HttpStatusCode.BadRequest, "invalid_name")
            val category = deps.categoryForNew(space.id, req.categoryId, me) ?: return@post call.error(HttpStatusCode.BadRequest, "invalid_category")
            val row = store.createVoiceRoom(space.id, me, name, deps.clock.nowMs(), category)
                ?: return@post call.error(HttpStatusCode.NotFound, "not_found")
            emitVoiceRoomChanged(deps, row)
            call.respond(HttpStatusCode.Created, deps.voiceRoomView(row))
        }

        patch("/v1/voice-rooms/{id}") {
            val (row, _) = call.manageable() ?: return@patch
            val name = validSpaceName(call.receive<CreateVoiceRoomRequest>().name)
                ?: return@patch call.error(HttpStatusCode.BadRequest, "invalid_name")
            if (!store.renameVoiceRoom(row.id, name)) return@patch call.error(HttpStatusCode.NotFound, "not_found")
            val renamed = row.copy(name = name)
            emitVoiceRoomChanged(deps, renamed)
            call.respond(deps.voiceRoomView(renamed))
        }

        delete("/v1/voice-rooms/{id}") {
            val (row, _) = call.manageable() ?: return@delete
            val audience = deps.access.roomAudience(row.id)
            if (!deps.unpinningEveryone(row.spaceId, row.id) { store.deleteVoiceRoom(row.id) }) return@delete call.error(HttpStatusCode.NotFound, "not_found")
            deps.voice.closeRoom(row.id)
            deps.emitToPeople(audience, RelayEvent.VoiceRoomDeleted(row.spaceId, row.id))
            call.respond(HttpStatusCode.NoContent)
        }

        webSocket("/v1/voice/{roomId}") {
            // Its own heartbeat: a half-open link (a phone that lost its network) must be noticed well within the grace.
            pingIntervalMillis = deps.voicePingMs
            timeoutMillis = deps.voicePingMs
            val me = call.principal<DevicePrincipal>()!!
            val roomId = call.parameters["roomId"]!!
            // The seat is the person's, whichever device holds it.
            val person = deps.personOf(me.deviceId)
            // A guest is in no space and no chat, so it can never be in a voice room or call.
            val seat = if (me.kind == DeviceKind.GUEST) null else seatFor(roomId, person)
            if (seat == null) return@webSocket close(voiceClose("not_found"))
            val spaceId = seat.spaceId
            spaceId?.let { deps.voice.roomSpaces[roomId] = it }
            val link = VoiceLink(me.deviceId, person, roomId, this)
            val joined = deps.joinVoice(link, seat.max) ?: return@webSocket close(voiceClose("room_full"))
            var leave = false
            var sender: Job? = null
            // Everything after the join runs inside the try, so the link can never stay registered.
            try {
                sender = launch {
                    try {
                        while (true) {
                            select<Unit> {
                                link.control.onReceive { send(Frame.Text(it)) } // first: a roster precedes audio indexed by it
                                link.audio.onReceive { send(Frame.Binary(true, it)); link.queued.decrementAndGet() }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // The socket is gone; the handler's own receive loop ends and cleans up.
                    }
                }
                // The person's previous socket: the same device's is `replaced`; another device's seat `moved` here.
                joined.replaced?.takeIf { it !== link }?.let { deps.closeLink(it, if (it.deviceId == me.deviceId) "replaced" else "moved") }
                deps.voice.afterJoin(roomId, me.deviceId)
                // A room delete, a removal from the space or the call's end may have run between the first check and the join.
                val spaces = listOfNotNull(spaceId, joined.movedFrom?.let { deps.spaceOfRoom(it) })
                // So may a sign-out of this very device (its token went after the socket was let in): it keeps no seat.
                if (seatFor(roomId, person) == null || store.device(me.deviceId)?.signedOut != false) {
                    val reason = when {
                        spaceId == null -> if (deps.calls.callOfRoom(roomId) == null) CALL_ENDED else "removed"
                        store.voiceRoom(roomId) == null -> "room_deleted"
                        else -> "removed"
                    }
                    var changed = false
                    synchronized(deps.voice.lockFor(person)) {
                        deps.voice.links.remove(person, link)
                        changed = deps.voice.leave(roomId, person)
                    }
                    joined.movedFrom?.let { deps.voiceParticipantsChanged(it) }
                    if (changed) deps.voiceParticipantsChanged(roomId)
                    if (changed || joined.movedFrom != null) deps.onVoiceChanged(person, spaces, wasInVoice = joined.movedFrom != null || joined.silent, deviceId = me.deviceId)
                    close(voiceClose(reason))
                    return@webSocket
                }
                joined.movedFrom?.let { deps.voiceParticipantsChanged(it) }
                if (joined.silent) {
                    deps.sendRoster(roomId, only = link)
                } else {
                    deps.voiceParticipantsChanged(roomId)
                    deps.onVoiceChanged(person, spaces, wasInVoice = joined.movedFrom != null, deviceId = me.deviceId)
                }
                for (frame in incoming) {
                    when (frame) {
                        is Frame.Binary -> deps.forward(link, frame.data)
                        is Frame.Text -> deps.voiceText(link, frame.readText())
                        else -> {}
                    }
                }
                // Only a normal close saying `leave` is a deliberate leave; anything else is a dropped link and gets the grace.
                leave = withTimeoutOrNull(1_000) { runCatching { closeReason.await() }.getOrNull() } == VOICE_LEAVE
            } finally {
                sender?.cancel()
                deps.voiceLinkClosed(link, leave)
            }
        }
    }
}
