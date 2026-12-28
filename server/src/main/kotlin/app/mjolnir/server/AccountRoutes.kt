package app.mjolnir.server

import app.mjolnir.protocol.Account
import app.mjolnir.protocol.ChangePinRequest
import app.mjolnir.protocol.CreateAccountRequest
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.ErrorResponse
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.LockedResponse
import app.mjolnir.protocol.MyDevice
import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.RenameAccountRequest
import app.mjolnir.protocol.SessionResponse
import app.mjolnir.protocol.SignInRequest
import io.ktor.http.HttpStatusCode
import io.ktor.http.auth.HttpAuthHeader
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.parseAuthorizationHeader
import io.ktor.server.auth.principal
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val MINUTE_MS = 60_000L

private suspend fun ApplicationCall.error(status: HttpStatusCode, code: String) = respond(status, ErrorResponse(code))

private suspend fun ApplicationCall.wrongPin() = error(HttpStatusCode.Unauthorized, "wrong_username_or_pin")

private suspend fun ApplicationCall.locked(lockedUntil: Long, nowMs: Long) =
    respond(HttpStatusCode.TooManyRequests, LockedResponse(retryAfterMinutes = ((lockedUntil - nowMs + MINUTE_MS - 1) / MINUTE_MS).toInt()))

/** The trimmed device name, or null when empty or over the limit. */
private fun deviceName(raw: String): String? = raw.trim().takeIf { it.isNotEmpty() && it.length <= Limits.MAX_DEVICE_NAME_LENGTH }

/** The wire form of [row]; [Account.pinResetBy] is the resetting admin's current display name while the change is pending. */
fun Store.toAccount(row: AccountRow): Account = Account(
    id = row.id,
    username = row.username,
    displayName = row.displayName,
    mustChangePin = row.mustChangePin,
    pinResetBy = if (row.mustChangePin) row.pinResetBy?.let { account(it)?.displayName } else null,
)

/** [row] as its own person sees it: with whether they are the relay's admin, read from the relay's settings each time. */
fun RelayDeps.accountOf(row: AccountRow): Account =
    store.toAccount(row).copy(relayAdmin = relayUpdates?.isAdmin(row) == true)

/**
 * The device of the bearer token on an account-entry request, when it is a non-guest device with no account yet (a
 * device from before accounts). Any other bearer (none, unknown, already signed in) is ignored: the request makes a new
 * device. Guest tokens never get here ([GuestGuard]).
 */
private fun ApplicationCall.legacyDevice(deps: RelayDeps): DeviceRow? {
    val token = bearerToken() ?: return null
    return deps.store.deviceByTokenHash(sha256Hex(token))?.takeIf { it.kind != DeviceKind.GUEST && it.accountId == null }
}

/**
 * Moves a device from before accounts into [accountId] when it signs in: its spaces, chats, messages and the rest are
 * merged into the person ([Store.mergeLegacyDevice], one transaction), then everyone affected hears of it. The
 * account's first device (whose id is the account id) is left alone. A device without an account cannot hold an
 * event or voice socket ([ProtocolGate]), so there is no live state under its id to move; any socket it still has is
 * closed all the same, and it reconnects as the person.
 */
internal fun adoptLegacyDevice(deps: RelayDeps, device: DeviceRow, accountId: String) {
    val store = deps.store
    val merged = store.mergeLegacyDevice(device.id, accountId, deps.clock.nowMs())
    if (deps.hub.isConnected(device.id)) deps.hub.disconnect(device.id, "moved")
    merged.spaces.forEach { emitSpaceChanged(deps, it) }
    merged.chats.forEach { chatId ->
        val chat = store.chat(chatId) ?: return@forEach
        deps.emitToPeople(deps.access.audience(chatId), RelayEvent.ChatChanged(chatId, chat.rev))
    }
    if (merged.inviteParties.isNotEmpty()) deps.emitToPeople(merged.inviteParties, RelayEvent.ChatInvitesChanged)
}

/**
 * Signs [deviceId] out: its token stops working, its event sockets close and, if it holds its person's voice seat, its
 * voice link closes with `removed` and the seat is freed at once (no grace). Its person's presence changes exactly once:
 * offline (after the presence grace) only if no other device of theirs is connected or seated.
 *
 * By default the row goes too, with the deliveries waiting for it and their files. With [keepRow] (an admin PIN reset)
 * the row stays, signed out ([Store.markSignedOut]; a no-op when the reset already did it), so signing in with the
 * revoked token brings the same device back.
 *
 * Order matters. The seat is freed while the device's event socket still counts as connected, so a person who stays
 * reachable through it reports only "left voice", not offline. Then the token goes, then the socket closes and the
 * usual grace starts at once, so member lists keep showing them online until the single offline report. The seat is
 * checked once more after the token is gone, for a voice socket that took it in between (a later join re-checks the
 * device itself, as the event socket does).
 */
suspend fun RelayDeps.signOutDevice(deviceId: String, keepRow: Boolean = false) {
    val person = personOf(deviceId) // before the row goes
    val tracked = store.device(deviceId)?.let { it.kind != DeviceKind.GUEST } == true
    freeSeatOf(deviceId)
    val blobs = if (keepRow) emptyList<String>().also { store.markSignedOut(deviceId) } else store.removeDevice(deviceId)
    freeSeatOf(deviceId)
    val hadSocket = hub.isConnected(deviceId)
    hub.disconnect(deviceId, "signed_out")
    // The socket handler reports this too when it ends; starting the grace now leaves no gap in which it shows offline.
    if (tracked && hadSocket) onDisconnected(person)
    if (blobs.isNotEmpty()) withContext(Dispatchers.IO) { blobs.forEach(files::delete) }
}

/** The bearer token of this call, if any. */
private fun ApplicationCall.bearerToken(): String? =
    (runCatching { request.parseAuthorizationHeader() }.getOrNull() as? HttpAuthHeader.Single)?.blob

fun Route.accountRoutes(deps: RelayDeps) {
    val store = deps.store

    rateLimit(SignInLimit) {
        rateLimit(RegisterLimit) {
            post("/v1/accounts") {
                val req = call.receive<CreateAccountRequest>()
                val username = Names.username(req.username.trim()) ?: return@post call.error(HttpStatusCode.BadRequest, "invalid_name")
                val displayName = if (req.displayName == null) username
                else Names.displayName(req.displayName!!) ?: return@post call.error(HttpStatusCode.BadRequest, "invalid_name")
                val name = deviceName(req.deviceName) ?: return@post call.error(HttpStatusCode.BadRequest, "invalid_name")
                if (req.kind == DeviceKind.GUEST) return@post call.error(HttpStatusCode.BadRequest, "bad_request")
                if (!validPinFormat(req.pin) || weakPin(req.pin)) return@post call.error(HttpStatusCode.BadRequest, "weak_pin")
                if (store.usernameTaken(username) || store.displayNameClashes(displayName, null)) {
                    return@post call.error(HttpStatusCode.Conflict, "name_taken")
                }
                val legacy = call.legacyDevice(deps)
                val hash = withContext(Dispatchers.IO) { deps.pins.hash(req.pin) }
                val now = deps.clock.nowMs()
                if (legacy != null) {
                    // A device from before accounts becomes the account's first device and lends it its id, so its data
                    // is already the person's. One transaction; a second create from the same device (a double tap) is refused.
                    val account = store.createAccountAdopting(legacy.id, username, displayName, hash, name, now)
                        ?: return@post call.error(HttpStatusCode.Conflict, "name_taken")
                    // Co-members still show it as a device that is not signed in: tell them it now has a username.
                    store.spacesOf(legacy.id).forEach { emitSpaceChanged(deps, it.id) }
                    return@post call.respond(HttpStatusCode.Created, SessionResponse(legacy.id, null, deps.accountOf(account)))
                }
                val token = newToken()
                val (account, device) = store.createAccountWithNewDevice(username, displayName, hash, name, req.kind, sha256Hex(token), now)
                    ?: return@post call.error(HttpStatusCode.Conflict, "name_taken")
                call.respond(HttpStatusCode.Created, SessionResponse(device.id, token, deps.accountOf(account)))
            }
        }

        post("/v1/accounts/sign-in") {
            val req = call.receive<SignInRequest>()
            val name = deviceName(req.deviceName) ?: return@post call.error(HttpStatusCode.BadRequest, "invalid_name")
            if (req.kind == DeviceKind.GUEST) return@post call.error(HttpStatusCode.BadRequest, "bad_request")
            val account = Names.username(req.username.trim())?.let { store.accountByUsername(it) }
            if (account == null) {
                // The same cost as a real check, so timing does not tell which usernames exist.
                withContext(Dispatchers.IO) { deps.pins.verifyDummy() }
                return@post call.wrongPin()
            }
            val now = deps.clock.nowMs()
            // Checked first: a locked account neither verifies nor counts a failure.
            if (account.lockedUntil > now) return@post call.locked(account.lockedUntil, now)
            val ok = withContext(Dispatchers.IO) { deps.pins.verify(req.pin, account.pinHash) }
            if (!ok) {
                val until = store.recordPinFailure(account.id, now) ?: return@post call.wrongPin()
                return@post call.locked(until, now)
            }
            store.clearPinFailures(account.id)
            // A device of this account signed out by an admin PIN reset, signing in with its revoked token, comes back as itself.
            val revoked = call.bearerToken()?.let { store.deviceByRevokedTokenHash(sha256Hex(it)) }?.takeIf { it.accountId == account.id }
            if (revoked != null) {
                val token = newToken()
                store.reattachDevice(revoked.id, sha256Hex(token))
                store.rename(revoked.id, name)
                return@post call.respond(SessionResponse(revoked.id, token, deps.accountOf(account)))
            }
            val legacy = call.legacyDevice(deps)
            if (legacy != null) {
                adoptLegacyDevice(deps, legacy, account.id)
                store.rename(legacy.id, name)
                return@post call.respond(SessionResponse(legacy.id, null, deps.accountOf(account)))
            }
            val token = newToken()
            val device = store.createDevice(name, req.kind, sha256Hex(token), now)
            store.setDeviceAccount(device.id, account.id)
            call.respond(SessionResponse(device.id, token, deps.accountOf(account)))
        }
    }

    authenticate("device") {
        get("/v1/accounts/me") {
            val p = call.principal<DevicePrincipal>()!!
            val account = p.accountId?.let { store.account(it) }
                ?: return@get call.error(HttpStatusCode.Forbidden, "sign_in_required")
            call.respond(deps.accountOf(account))
        }

        patch("/v1/accounts/me") {
            val p = call.principal<DevicePrincipal>()!!
            val accountId = p.accountId!! // the gate lets no account-less device through
            val displayName = Names.displayName(call.receive<RenameAccountRequest>().displayName)
                ?: return@patch call.error(HttpStatusCode.BadRequest, "invalid_name")
            if (!store.setDisplayName(accountId, displayName)) return@patch call.error(HttpStatusCode.Conflict, "name_taken")
            call.respond(deps.accountOf(store.account(accountId)!!))
        }

        post("/v1/accounts/me/pin") {
            val p = call.principal<DevicePrincipal>()!!
            val account = store.account(p.accountId!!)!!
            val req = call.receive<ChangePinRequest>()
            if (!account.mustChangePin) {
                val now = deps.clock.nowMs()
                if (account.lockedUntil > now) return@post call.locked(account.lockedUntil, now)
                val current = req.currentPin
                val ok = current != null && withContext(Dispatchers.IO) { deps.pins.verify(current, account.pinHash) }
                if (!ok) {
                    val until = store.recordPinFailure(account.id, now) ?: return@post call.wrongPin()
                    return@post call.locked(until, now)
                }
                store.clearPinFailures(account.id)
            }
            if (!validPinFormat(req.newPin) || weakPin(req.newPin)) return@post call.error(HttpStatusCode.BadRequest, "weak_pin")
            val hash = withContext(Dispatchers.IO) { deps.pins.hash(req.newPin) }
            store.setPin(account.id, hash, mustChange = false)
            call.respond(HttpStatusCode.NoContent)
        }

        get("/v1/accounts/me/devices") {
            val p = call.principal<DevicePrincipal>()!!
            val devices = store.devicesOf(p.accountId!!).filter { !it.signedOut }.map {
                MyDevice(it.id, it.name, it.kind, store.lastSeen(it.id), current = it.id == p.deviceId)
            }
            call.respond(devices)
        }

        delete("/v1/accounts/me/devices/{id}") {
            val p = call.principal<DevicePrincipal>()!!
            val id = call.parameters["id"]!!
            if (store.device(id)?.accountId != p.accountId) return@delete call.error(HttpStatusCode.NotFound, "not_found")
            deps.signOutDevice(id)
            call.respond(HttpStatusCode.NoContent)
        }
    }
}
