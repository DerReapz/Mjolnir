package app.mjolnir.server

import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import app.mjolnir.protocol.APP_VERSION_HEADER
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.MjolnirJson
import app.mjolnir.protocol.Versions
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import app.mjolnir.protocol.ClaimRequest
import app.mjolnir.protocol.CodeKind
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.SpaceRef
import app.mjolnir.protocol.ClaimResponse
import app.mjolnir.protocol.ErrorResponse
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.PairingCode
import app.mjolnir.protocol.PairingState
import app.mjolnir.protocol.PairingStatus
import app.mjolnir.protocol.RelayEvent
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.websocket.webSocket

private fun ApplicationCall.me() = principal<DevicePrincipal>()!!

private suspend fun ApplicationCall.notFound() = respond(HttpStatusCode.NotFound, ErrorResponse("not_found"))

const val HEARTBEAT_FRAME = """{"type":"heartbeat"}"""

fun Route.pairingRoutes(deps: RelayDeps) {
    val store = deps.store
    val hub = deps.hub

    authenticate("device") {
        // Device pairing went with accounts: one's own devices reach each other by signing in, others through a space.
        post("/v1/pairings") {
            call.respond(HttpStatusCode.Gone, ErrorResponse("pairing_removed"))
        }

        rateLimit(ClaimLimit) {
            post("/v1/pairings/claim") {
                val me = call.me()
                if (me.kind == DeviceKind.GUEST) return@post call.respond(HttpStatusCode.Forbidden, ErrorResponse("guest"))
                val req = call.receive<ClaimRequest>()
                val code = PairingCode.normalize(req.code) ?: return@post call.notFound()
                val now = deps.clock.nowMs()
                // Only space invites are left; a pairing code from before accounts is dead.
                val open = store.openPairingByCode(code, now)?.takeIf { it.kind == CodeKind.SPACE_INVITE } ?: return@post call.notFound()
                val person = me.personId
                if (open.ownerId == person) {
                    return@post call.respond(HttpStatusCode.BadRequest, ErrorResponse("own_code"))
                }
                if (req.expect != open.kind) {
                    val error = if (open.kind == CodeKind.SPACE_INVITE) "wrong_kind_space" else "wrong_kind_pairing"
                    return@post call.respond(HttpStatusCode.BadRequest, ErrorResponse(error))
                }
                var space: SpaceRef? = null
                if (open.kind == CodeKind.SPACE_INVITE) {
                    // The inviter must still administer the space: a transferred or deleted space voids its old invites.
                    val s = open.spaceId?.let { store.space(it) }
                    if (s == null || s.adminId != open.ownerId) return@post call.notFound()
                    space = s.toRef()
                    if (store.members(s.id).any { it.id == person }) {
                        return@post call.respond(HttpStatusCode.Conflict, ErrorResponse("already_member", s.name))
                    }
                    if (store.spacesOf(person).size >= deps.limits.maxSpacesPerAccount) {
                        return@post call.respond(HttpStatusCode.Conflict, ErrorResponse("space_limit"))
                    }
                    if (store.members(s.id).size >= deps.limits.maxMembersPerSpace) {
                        return@post call.respond(HttpStatusCode.Conflict, ErrorResponse("member_limit"))
                    }
                }
                // Claimer and owner of a space invite are people: the request shows the person, on every device of the admin.
                val row = store.claimPairing(code, person, now) ?: return@post call.notFound()
                val owner = store.person(row.ownerId) ?: return@post call.notFound()
                val from = store.person(person)?.toPeer() ?: DeviceRow(me.deviceId, me.name, me.kind, null).toPeer()
                deps.emitToPeople(listOf(row.ownerId), RelayEvent.PairRequested(row.id, from, space))
                call.respond(HttpStatusCode.Accepted, ClaimResponse(row.id, owner.toPeer(), row.kind, space))
            }
        }

        get("/v1/pairings/{id}") {
            val me = call.me().personId
            val row = store.pairing(call.parameters["id"]!!)
            if (row == null || (row.ownerId != me && row.claimerId != me)) return@get call.notFound()
            val state = effectiveState(row, deps.clock.nowMs())
            val otherId = if (row.ownerId == me) row.claimerId else row.ownerId
            val peer = if (state == PairingState.ACCEPTED) otherId?.let { store.person(it)?.toPeer() } else null
            val space = if (row.kind == CodeKind.SPACE_INVITE) row.spaceId?.let { store.space(it)?.toRef() } else null
            call.respond(PairingStatus(state, peer, space))
        }

        post("/v1/pairings/{id}/accept") {
            val me = call.me()
            val id = call.parameters["id"]!!
            val result = store.resolvePairing(id, me.personId, accept = true, nowMs = deps.clock.nowMs(), maxMembers = deps.limits.maxMembersPerSpace, maxSpaces = deps.limits.maxSpacesPerAccount)
            when (result) {
                Store.Resolved.NOT_FOUND -> call.notFound()
                Store.Resolved.FULL -> call.respond(HttpStatusCode.Conflict, ErrorResponse("member_limit"))
                Store.Resolved.SPACE_LIMIT -> call.respond(HttpStatusCode.Conflict, ErrorResponse("space_limit"))
                Store.Resolved.FORBIDDEN -> call.respond(HttpStatusCode.Forbidden, ErrorResponse("forbidden"))
                Store.Resolved.GUEST -> call.respond(HttpStatusCode.Forbidden, ErrorResponse("guest"))
                Store.Resolved.ALREADY_ACCEPTED -> call.respond(HttpStatusCode.NoContent)
                Store.Resolved.WON -> {
                    val row = store.pairing(id)!! // WON is only ever a space invite
                    emitSpaceChanged(deps, row.spaceId!!)
                    // The joiner is now in every open chat; the MemberJoined entry moved each one's rev for all its members
                    // (those its lock lets see it).
                    for (chat in store.openChatsIn(row.spaceId)) {
                        val rev = store.chat(chat.id)?.rev ?: continue
                        deps.emitToPeople(deps.access.audience(chat.id), RelayEvent.ChatChanged(chat.id, rev))
                    }
                    call.respond(HttpStatusCode.NoContent)
                }
            }
        }

        post("/v1/pairings/{id}/reject") {
            val me = call.me()
            when (store.resolvePairing(call.parameters["id"]!!, me.personId, accept = false, nowMs = deps.clock.nowMs())) {
                Store.Resolved.NOT_FOUND, Store.Resolved.ALREADY_ACCEPTED, Store.Resolved.FULL, Store.Resolved.SPACE_LIMIT,
                Store.Resolved.GUEST -> call.notFound()
                Store.Resolved.FORBIDDEN -> call.respond(HttpStatusCode.Forbidden, ErrorResponse("forbidden"))
                Store.Resolved.WON -> call.respond(HttpStatusCode.NoContent)
            }
        }

        // The devices one may send to: one's own other devices, the devices of the people one shares a space with
        // (each once, under the first such space by name), and the guest of one's own guest room.
        get("/v1/peers") {
            val me = call.me()
            val person = me.personId
            val username = me.accountId?.let { store.account(it)?.username }
            val mine = me.accountId?.let { id ->
                store.devicesOf(id).filter { it.id != me.deviceId && !it.signedOut }.map { Peer(it.id, it.name, it.kind, username = username, accountId = id) }
            }.orEmpty()
            val people = store.peersOf(person).map { (d, name, s) -> Peer(d.id, d.name, d.kind, s.toRef(), username = name, accountId = d.accountId) }
            // A guest is listed only to its own room's owner (a device).
            val guests = store.linkedDevices(me.deviceId).filter { it.kind == DeviceKind.GUEST && store.roomOfGuest(it.id)?.ownerId == me.deviceId }
            call.respond(mine + people + guests.map { it.toPeer() })
        }

        delete("/v1/peers/{deviceId}") {
            val me = call.me()
            val other = call.parameters["deviceId"]!!
            if (!store.areLinked(me.deviceId, other)) return@delete call.notFound()
            // Unpairing the guest of one's own room ends the room (with all that ending removes).
            val guestRoom = store.roomOfGuest(other)?.takeIf { it.ownerId == me.deviceId }
            if (guestRoom != null) {
                endRoomAndNotify(deps, guestRoom.id)
                return@delete call.respond(HttpStatusCode.NoContent)
            }
            store.unlink(me.deviceId, other)
            hub.emit(other, RelayEvent.Unpaired(me.deviceId))
            call.respond(HttpStatusCode.NoContent)
        }

        webSocket("/v1/ws") {
            val me = call.me()
            val sink = WebSocketSink(this)
            // Presence is for people sharing a space; a guest shares none.
            val tracked = me.kind != DeviceKind.GUEST
            val person = me.personId
            var heartbeat: Job? = null
            // Everything from the add on runs inside the try, so a failure can never leave the sink registered.
            try {
                // Added under the person's presence lock, so of two devices connecting at once exactly one reports online.
                synchronized(deps.presence.lockFor(person)) {
                    val first = hub.add(me.deviceId, sink)
                    if (first && tracked) deps.onConnected(person)
                }
                // A sign-out (or admin PIN reset) that ran after this socket was let in has already closed the device's
                // sockets; this one, added after that, closes too.
                if (store.device(me.deviceId)?.signedOut != false) {
                    close(CloseReason(CloseReason.Codes.NORMAL, "signed_out"))
                    return@webSocket
                }
                // An app older than this relay learns it once on connect; no header (the guest page) means nothing.
                call.request.headers[APP_VERSION_HEADER]?.takeIf { Versions.isNewer(deps.version, it) }
                    ?.let { send(Frame.Text(MjolnirJson.encodeToString(RelayEvent.serializer(), RelayEvent.UpdateAvailable(deps.version)))) }
                // Stored notices (a link that went when devices moved onto accounts) are delivered once, here.
                store.takeNotices(me.deviceId).forEach { send(Frame.Text(it)) }
                heartbeat = launch {
                    while (true) {
                        delay(deps.heartbeatMs)
                        if (me.kind == DeviceKind.GUEST && store.device(me.deviceId)?.let { deps.deviceActive(it) } != true) {
                            close(CloseReason(CloseReason.Codes.NORMAL, "room_ended")) // the room ended or expired meanwhile
                            break
                        }
                        store.touchLastSeen(me.deviceId, deps.clock.nowMs()) // an always-on device counts as active (throttled)
                        send(Frame.Text(HEARTBEAT_FRAME))
                    }
                }
                for (frame in incoming) { /* client frames are ignored; the channel is server-push */ }
            } finally {
                heartbeat?.cancel()
                // Written before the removal, so once the hub no longer has the device its last-seen time is final.
                if (tracked) store.setLastSeen(me.deviceId, deps.clock.nowMs())
                hub.remove(me.deviceId, sink)
                if (tracked) deps.onDisconnected(person)
            }
        }
    }
}

/** EXPIRED is computed: a PENDING or CLAIMED pairing past its deadline. */
fun effectiveState(row: PairingRow, nowMs: Long): PairingState =
    if ((row.state == PairingState.PENDING || row.state == PairingState.CLAIMED) && nowMs > row.expiresAtMs) PairingState.EXPIRED
    else row.state
