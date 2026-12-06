package app.mjolnir.server

import app.mjolnir.protocol.Category
import app.mjolnir.protocol.CreateSpaceRequest
import app.mjolnir.protocol.Permission
import app.mjolnir.protocol.Role
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.ErrorResponse
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.RenameSpaceRequest
import app.mjolnir.protocol.ResetPinRequest
import app.mjolnir.protocol.SpaceNotice
import app.mjolnir.protocol.Space
import app.mjolnir.protocol.SpaceRef
import app.mjolnir.protocol.SpacePins
import app.mjolnir.protocol.TransferAdminRequest
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.request.receive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put

fun SpaceRow.toRef() = SpaceRef(id, name)

/**
 * True when none of admin [adminId]'s devices has been seen in the past 30 days and none is connected (so the seat may
 * be taken over).
 */
fun RelayDeps.adminSilent(adminId: String): Boolean =
    !presentNow(adminId) && clock.nowMs() - store.personLastSeen(adminId) > Limits.ADMIN_SILENT_TAKEOVER_MS

/**
 * The wire view of [row] for person [viewerId]: its members (people) with their presence (online while any of their
 * devices is connected or in voice, and until the grace ends; last seen the latest of their devices; away and since
 * when) and voice room in
 * it (only a room the viewer may see), whether its admin is silent, the categories the viewer sees, every role, the
 * viewer's permissions and who holds which role.
 */
fun RelayDeps.spaceView(row: SpaceRow, viewerId: String): Space {
    val members = store.members(row.id).map {
        it.toPeer().copy(
            online = isOnline(it.id),
            lastSeenMs = store.personLastSeen(it.id).takeIf { ms -> ms > 0 },
            voiceRoomId = voiceRoomIn(row.id, it.id, viewerId),
            away = isAway(it.id),
            activeAtMs = awayAt(it.id),
        )
    }
    val roles = store.rolesIn(row.id)
    val adminRole = roles.firstOrNull { it.builtIn == ROLE_ADMIN }?.id
    val held = store.memberRoles(row.id).toMutableMap()
    if (adminRole != null) held[row.adminId] = listOf(adminRole) + held[row.adminId].orEmpty()
    return Space(
        row.id, row.name, row.adminId, members, adminSilent(row.adminId), pinResetNotices(row.id),
        categories = access.visibleCategories(row.id, viewerId).map { it.toWire() },
        roles = roles.map { it.toWire() },
        myPermissions = access.permissions(row.id, viewerId),
        memberRoles = held,
    )
}

fun CategoryRow.toWire() = Category(id, name, position, access)

/** The Admin role always reports every permission and shows separately. */
fun RoleRow.toWire() = Role(
    id, name, color, position,
    showSeparately = showSeparately || builtIn == ROLE_ADMIN,
    permissions = if (builtIn == ROLE_ADMIN) Permission.entries.toSet() else permissions,
    builtIn = builtIn,
)

/** How long a space shows that its admin reset a member's PIN. */
const val PIN_RESET_NOTICE_MS = 7L * 24 * 60 * 60_000

/** The admin PIN resets in [spaceId] in the past [PIN_RESET_NOTICE_MS], with both people's current display names. */
private fun RelayDeps.pinResetNotices(spaceId: String): List<SpaceNotice> {
    fun name(id: String) = store.person(id)?.name ?: "?"
    return store.pinResetsIn(spaceId, clock.nowMs() - PIN_RESET_NOTICE_MS + 1).map { (admin, person, at) ->
        SpaceNotice(adminName = name(admin), personName = name(person), atEpochMs = at)
    }
}

/** Trimmed name, or null when empty, too long or containing control characters (device names have no such rule; this one is stricter). */
internal fun validSpaceName(raw: String): String? =
    raw.trim().takeIf { it.isNotEmpty() && it.length <= Limits.MAX_SPACE_NAME_LENGTH && it.none(Char::isISOControl) }

private suspend fun ApplicationCall.error(status: HttpStatusCode, code: String) = respond(status, ErrorResponse(code))

/** Tells every device of every current member of [spaceId], plus of the people in [also], to re-read the space. */
fun emitSpaceChanged(deps: RelayDeps, spaceId: String, also: Collection<String> = emptyList()) {
    deps.emitToPeople(deps.store.members(spaceId).map { it.id } + also, RelayEvent.SpaceChanged(spaceId))
}

/** Tells [personId]'s own devices their pins in [spaceId] are now what the store holds. */
fun emitPins(deps: RelayDeps, spaceId: String, personId: String) {
    deps.emitToPeople(listOf(personId), RelayEvent.PinsChanged(spaceId, deps.store.pins(spaceId, personId)))
}

/** Runs [delete] (of chat or voice room [itemId] of [spaceId]) and tells everyone who had it pinned their new pins. */
fun <T> RelayDeps.unpinningEveryone(spaceId: String?, itemId: String, delete: () -> T): T {
    val holders = store.pinHolders(itemId)
    val result = delete()
    if (spaceId != null) holders.forEach { emitPins(this, spaceId, it) }
    return result
}

/** The chats and voice rooms of [spaceId] that [personId] sees: what they may pin. */
private fun RelayDeps.pinnable(spaceId: String, personId: String): Set<String> =
    access.visibleChats(spaceId, personId).mapTo(HashSet()) { it.id } + access.visibleRooms(spaceId, personId).map { it.id }

fun Route.spaceRoutes(deps: RelayDeps) {
    val store = deps.store

    /** The space if the caller is a member; otherwise answers 404 and returns null. */
    suspend fun ApplicationCall.memberSpace(): Pair<SpaceRow, String>? {
        val me = principal<DevicePrincipal>()!!.personId
        val row = store.space(parameters["id"]!!)
        if (row == null || store.members(row.id).none { it.id == me }) {
            error(HttpStatusCode.NotFound, "not_found")
            return null
        }
        return row to me
    }

    /** The space if the caller is its admin; 404 for a non-member, 403 for a plain member. */
    suspend fun ApplicationCall.adminSpace(): Pair<SpaceRow, String>? {
        val (row, me) = memberSpace() ?: return null
        if (row.adminId != me) {
            error(HttpStatusCode.Forbidden, "not_admin")
            return null
        }
        return row to me
    }

    authenticate("device") {
        post("/v1/spaces") {
            val principal = call.principal<DevicePrincipal>()!!
            if (principal.kind == DeviceKind.GUEST) return@post call.error(HttpStatusCode.Forbidden, "guest")
            val me = principal.personId
            val name = validSpaceName(call.receive<CreateSpaceRequest>().name)
                ?: return@post call.error(HttpStatusCode.BadRequest, "invalid_name")
            if (store.spacesOf(me).size >= deps.limits.maxSpacesPerAccount) {
                return@post call.error(HttpStatusCode.Conflict, "space_limit")
            }
            val row = store.createSpace(me, name, deps.clock.nowMs())
            call.respond(HttpStatusCode.Created, deps.spaceView(row, me))
        }

        get("/v1/spaces") {
            val me = call.principal<DevicePrincipal>()!!.personId
            call.respond(store.spacesOf(me).map { deps.spaceView(it, me) })
        }

        patch("/v1/spaces/{id}") {
            val (row, me) = call.adminSpace() ?: return@patch
            val name = validSpaceName(call.receive<RenameSpaceRequest>().name)
                ?: return@patch call.error(HttpStatusCode.BadRequest, "invalid_name")
            if (!store.renameSpace(row.id, me, name)) return@patch call.error(HttpStatusCode.Forbidden, "not_admin")
            emitSpaceChanged(deps, row.id)
            call.respond(deps.spaceView(row.copy(name = name), me))
        }

        delete("/v1/spaces/{id}") {
            val (row, me) = call.adminSpace() ?: return@delete
            val voiceRoomIds = store.voiceRoomsIn(row.id).map { it.id }
            // Who saw each chat, read before it goes: nobody hears of a chat they could not see.
            val audiences = store.chatsOf(row.id, me, isAdmin = true).associate { it.id to deps.access.audience(it.id) }
            val deleted = store.deleteSpace(row.id, me) ?: return@delete call.error(HttpStatusCode.Forbidden, "not_admin")
            voiceRoomIds.forEach { deps.voice.closeRoom(it) }
            freeChatBlobs(deps)
            // The admin's other devices hear it too; only the one that asked already knows.
            deps.emitToPeople(deleted.memberIds, RelayEvent.SpaceDeleted(row.toRef()), except = call.principal<DevicePrincipal>()!!.deviceId)
            deleted.chats.forEach { (chatId, members) ->
                deps.emitToPeople((members + row.adminId).filter { it in audiences[chatId].orEmpty() }, RelayEvent.ChatDeleted(chatId))
            }
            deps.emitToPeople(deleted.invites, RelayEvent.ChatInvitesChanged)
            call.respond(HttpStatusCode.NoContent)
        }

        // Personal pins: only the caller's own, never anyone else's. Anything they can no longer see is dropped on read too
        // (the access changes clear it as they happen; this is the backstop).
        get("/v1/spaces/{id}/pins") {
            val (row, me) = call.memberSpace() ?: return@get
            val stored = store.pins(row.id, me)
            val pinnable = deps.pinnable(row.id, me)
            val kept = stored.filter { it in pinnable }
            if (kept != stored) store.setPins(row.id, me, kept)
            call.respond(SpacePins(kept))
        }

        put("/v1/spaces/{id}/pins") {
            val (row, me) = call.memberSpace() ?: return@put
            val ids = call.receive<SpacePins>().ids
            if (ids.size > Limits.MAX_PINS_PER_SPACE) return@put call.error(HttpStatusCode.BadRequest, "too_many_pins")
            // Unknown ids, items they can't see and repeats are left out rather than refused: a channel locked a moment
            // ago must not fail the whole list.
            val pinnable = deps.pinnable(row.id, me)
            val kept = ids.distinct().filter { it in pinnable }
            store.setPins(row.id, me, kept)
            emitPins(deps, row.id, me)
            call.respond(SpacePins(kept))
        }

        // `/v1/spaces/{id}/invites` (invite links) is in InviteRoutes; the admin's 5-minute join codes are gone.

        // `{deviceId}` names a person (the member's account id), as every member id in a space does. Leaving needs
        // nothing; removing someone else needs Kick members and a target whose highest role is below the caller's.
        delete("/v1/spaces/{id}/members/{deviceId}") {
            val (row, me) = call.memberSpace() ?: return@delete
            val target = call.parameters["deviceId"]!!
            if (target != me && row.adminId != me) {
                val ctx = deps.access.context(row.id) ?: return@delete call.error(HttpStatusCode.NotFound, "not_found")
                if (Permission.KICK_MEMBERS !in ctx.permissions(me)) return@delete call.error(HttpStatusCode.Forbidden, "missing_permission")
                if (target !in ctx.members) return@delete call.error(HttpStatusCode.NotFound, "not_found")
                if (ctx.rank(target) <= ctx.rank(me)) return@delete call.error(HttpStatusCode.Forbidden, "hierarchy")
            }
            // Who saw each chat before, so a chat deleted by the removal is announced only to them.
            val audiences = store.chatsOf(row.id, row.adminId, isAdmin = true).associate { it.id to deps.access.audience(it.id) }
            val removal = store.removeMember(row.id, target, me, deps.clock.nowMs(), moderated = target != me)
            freeChatBlobs(deps)
            when (removal.result) {
                Store.Removed.NOT_ADMIN -> return@delete call.error(HttpStatusCode.Forbidden, "not_admin")
                Store.Removed.ADMIN_MUST_TRANSFER -> return@delete call.error(HttpStatusCode.Conflict, "admin_must_transfer")
                Store.Removed.NOT_MEMBER -> return@delete call.error(HttpStatusCode.NotFound, "not_found")
                Store.Removed.REMOVED -> Unit
            }
            emitSpaceChanged(deps, row.id, also = listOf(target))
            emitLeftSpace(deps, row.adminId, target, removal.chats, audiences)
            kickFromVoice(deps, row.id, target)
            call.respond(HttpStatusCode.NoContent)
        }

        // An admin sets a member's PIN; the member is signed out everywhere and must change it at next sign-in.
        rateLimit(PinResetLimit) {
            post("/v1/spaces/{id}/members/{personId}/reset-pin") {
                val (row, me) = call.memberSpace() ?: return@post
                val target = call.parameters["personId"]!!
                when (store.canResetPin(me, target, row.id)) {
                    ResetCheck.NOT_ADMIN -> return@post call.error(HttpStatusCode.Forbidden, "not_admin")
                    ResetCheck.SELF -> return@post call.error(HttpStatusCode.BadRequest, "cannot_reset_self")
                    ResetCheck.NOT_MEMBER -> return@post call.error(HttpStatusCode.NotFound, "not_found")
                    ResetCheck.OK -> Unit
                }
                // A member id that is no account (a device from before accounts) has no PIN to reset.
                if (store.account(target) == null) return@post call.error(HttpStatusCode.NotFound, "not_found")
                val pin = call.receive<ResetPinRequest>().pin
                if (!validPinFormat(pin) || weakPin(pin)) return@post call.error(HttpStatusCode.BadRequest, "weak_pin")
                val hash = withContext(Dispatchers.IO) { deps.pins.hash(pin) }
                val devices = store.resetPin(target, me, row.id, hash, deps.clock.nowMs())
                devices.forEach { deps.signOutDevice(it, keepRow = true) }
                emitSpaceChanged(deps, row.id) // the notice
                call.respond(HttpStatusCode.NoContent)
            }
        }

        post("/v1/spaces/{id}/admin") {
            val (row, me) = call.adminSpace() ?: return@post
            val target = call.receive<TransferAdminRequest>().deviceId
            if (store.members(row.id).none { it.id == target }) return@post call.error(HttpStatusCode.NotFound, "not_found")
            // The old admin may lose sight of locked items (and of private chats they are not in).
            val moved = deps.withAccessDiff(row.id) { store.transferAdmin(row.id, me, target) }
            if (!moved) return@post call.error(HttpStatusCode.Forbidden, "not_admin")
            emitSpaceChanged(deps, row.id)
            call.respond(deps.spaceView(row.copy(adminId = target), me))
        }

        post("/v1/spaces/{id}/takeover") {
            val (row, me) = call.memberSpace() ?: return@post
            if (row.adminId == me || !deps.adminSilent(row.adminId)) {
                return@post call.error(HttpStatusCode.Conflict, "admin_active")
            }
            val taken = deps.withAccessDiff(row.id) { store.transferAdmin(row.id, row.adminId, me) }
            if (!taken) return@post call.error(HttpStatusCode.Conflict, "admin_active")
            emitSpaceChanged(deps, row.id)
            call.respond(deps.spaceView(row.copy(adminId = me), me))
        }
    }
}
