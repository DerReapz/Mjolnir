package app.mjolnir.server

import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.ErrorResponse
import app.mjolnir.protocol.PROTOCOL_HEADER
import app.mjolnir.protocol.PROTOCOL_VERSION
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.auth.HttpAuthHeader
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.isHandled
import io.ktor.server.auth.AuthenticationChecked
import io.ktor.server.auth.parseAuthorizationHeader
import io.ktor.server.auth.principal
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.respond

/** Routes an account-less (pre-accounts) device may call: everything else answers 403 `sign_in_required`. */
private val SIGN_IN_ROUTES: List<Pair<HttpMethod, Regex>> = listOf(
    HttpMethod.Post to "/v1/accounts",
    HttpMethod.Post to "/v1/accounts/sign-in",
    HttpMethod.Get to "/v1/accounts/me",
).map { (m, p) -> m to Regex(p) }

/** Routes a device whose account must change its PIN may call: everything else answers 403 `pin_change_required`. */
private val PIN_CHANGE_ROUTES: List<Pair<HttpMethod, Regex>> = SIGN_IN_ROUTES + listOf(
    HttpMethod.Post to "/v1/accounts/me/pin",
    HttpMethod.Delete to "/v1/accounts/me/devices/[A-Za-z0-9_-]+", // sign-out
).map { (m, p) -> m to Regex(p) }

private fun List<Pair<HttpMethod, Regex>>.allows(call: ApplicationCall): Boolean {
    val method = call.request.httpMethod
    val path = call.request.path()
    return any { (m, p) -> m == method && p.matches(path) }
}

/**
 * Requests that need no protocol header: the relay's health and version (old apps learn of the update there), the guest
 * page and its assets, an invite link's page (`/i/`, opened in a browser), a guest joining its room, and plain browser
 * downloads by single-use ticket (`?t=`, minted only by `/v1/guest/ticket`).
 */
internal fun protocolExempt(method: HttpMethod, path: String, hasTicket: Boolean): Boolean =
    path == "/health" || path == "/version" || path.startsWith("/g/") || path.startsWith("/guest/") || path.startsWith("/i/") ||
        (method == HttpMethod.Post && path == "/v1/guest/join") ||
        (method == HttpMethod.Get && hasTicket && path.startsWith("/v1/files/"))

private fun hasProtocol(call: ApplicationCall): Boolean =
    (call.request.header(PROTOCOL_HEADER)?.trim()?.toIntOrNull() ?: 0) >= PROTOCOL_VERSION

/** True when the request carries the token of a guest device (whose browser page sends no protocol header). */
private fun RelayDeps.guestToken(call: ApplicationCall): Boolean {
    val token = (runCatching { call.request.parseAuthorizationHeader() }.getOrNull() as? HttpAuthHeader.Single)?.blob
        ?: return false
    return store.deviceByTokenHash(sha256Hex(token))?.kind == DeviceKind.GUEST
}

class ProtocolGateConfig {
    lateinit var deps: RelayDeps
}

/**
 * Installed on the routing root, so it runs for every matched route, WebSocket upgrades included, in this order:
 * 1. Before authentication: a request without `Mjolnir-Protocol: 3` (or later) gets 426 `update_required` unless [protocolExempt]
 *    or it carries a guest token (guest traffic is already confined by [GuestGuard]).
 * 2. Authentication runs.
 * 3. After it: a non-guest device with no account may only use [SIGN_IN_ROUTES] (403 `sign_in_required`); one whose
 *    account must change its PIN may only use [PIN_CHANGE_ROUTES] (403 `pin_change_required`).
 * Every response still carries `Mjolnir-Relay-Version` (added before routing).
 */
val ProtocolGate = createRouteScopedPlugin("ProtocolGate", ::ProtocolGateConfig) {
    val deps = pluginConfig.deps
    onCall { call ->
        if (hasProtocol(call)) return@onCall
        val exempt = protocolExempt(call.request.httpMethod, call.request.path(), call.request.queryParameters["t"] != null)
        if (exempt || deps.guestToken(call)) return@onCall
        call.respond(HttpStatusCode.UpgradeRequired, ErrorResponse("update_required"))
    }
    on(AuthenticationChecked) { call ->
        if (call.isHandled) return@on
        val p = call.principal<DevicePrincipal>() ?: return@on
        if (p.guest) return@on
        val accountId = p.accountId
        if (accountId == null) {
            if (!SIGN_IN_ROUTES.allows(call)) call.respond(HttpStatusCode.Forbidden, ErrorResponse("sign_in_required"))
            return@on
        }
        if (deps.store.account(accountId)?.mustChangePin == true && !PIN_CHANGE_ROUTES.allows(call)) {
            call.respond(HttpStatusCode.Forbidden, ErrorResponse("pin_change_required"))
        }
    }
}
