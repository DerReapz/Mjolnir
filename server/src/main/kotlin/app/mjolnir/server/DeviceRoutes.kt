package app.mjolnir.server

import app.mjolnir.protocol.ErrorResponse
import app.mjolnir.protocol.PushTokenRequest
import app.mjolnir.protocol.Peer
import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.put
import io.ktor.server.routing.post
import io.ktor.server.routing.route

fun Route.deviceRoutes(deps: RelayDeps) {
    route("/v1/devices") {
        // Devices are made by creating an account or signing in, and named there; apps that still try this must update.
        post { call.respond(HttpStatusCode.UpgradeRequired, ErrorResponse("update_required")) }
        authenticate("device") {
            get("/me") {
                val p = call.principal<DevicePrincipal>()!!
                call.respond(Peer(p.deviceId, p.name, p.kind))
            }
            patch("/me") { call.respond(HttpStatusCode.UpgradeRequired, ErrorResponse("update_required")) }
            put("/me/push-token") {
                val p = call.principal<DevicePrincipal>()!!
                val token = call.receive<PushTokenRequest>().token.trim()
                if (token.isEmpty() || token.length > 4096) {
                    return@put call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid_token"))
                }
                deps.store.setPushToken(p.deviceId, token)
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}
