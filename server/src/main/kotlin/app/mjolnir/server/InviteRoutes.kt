package app.mjolnir.server

import app.mjolnir.protocol.CreateInviteRequest
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.ErrorResponse
import app.mjolnir.protocol.Invite
import app.mjolnir.protocol.InviteCode
import app.mjolnir.protocol.JoinInviteRequest
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.MjolnirJson
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.Permission
import app.mjolnir.protocol.RelayEvent
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post

val InviteCreateLimit = RateLimitName("invite-create")
val InviteJoinLimit = RateLimitName("invite-join")

private suspend fun ApplicationCall.error(status: HttpStatusCode, code: String) = respond(status, ErrorResponse(code))

/** The wire view of an invite: its creator as a person. */
fun RelayDeps.inviteView(row: SpaceInviteRow): Invite = Invite(
    code = row.code,
    spaceId = row.spaceId,
    createdBy = store.person(row.createdBy)?.toPeer() ?: Peer(row.createdBy, "?", DeviceKind.PHONE),
    uses = row.uses,
    maxUses = row.maxUses,
    expiresAtMs = row.expiresAtMs,
    createdAtMs = row.createdAtMs,
)

/**
 * Invite links to a space (they replaced the admin's 5-minute join codes):
 * - anyone with Create invites makes them (7 days and unlimited by default; at most [Limits.MAX_ACTIVE_INVITES_PER_SPACE]
 *   working ones per space, and [RelayLimits.invitesPerHourPerPerson] new ones an hour per person);
 * - the admin and people with Manage channels see and revoke every invite of the space, others only their own;
 * - anyone signed in joins with a code or a link ([RelayLimits.inviteJoinsPer15MinPerIp] attempts per IP per 15 minutes);
 *   an expired, used-up or revoked invite, or one whose inviter left, answers 410 `invite_expired`;
 * - `/i/{code}` is the page a link opens in a browser: the server's name and the code, nothing else.
 */
fun Route.inviteRoutes(deps: RelayDeps) {
    val store = deps.store

    /** The space's access context with the caller in it; 404 when there is no such space or the caller isn't a member. */
    suspend fun ApplicationCall.memberContext(spaceId: String): Pair<AccessService.SpaceContext, String>? {
        val me = principal<DevicePrincipal>()!!.personId
        val ctx = deps.access.context(spaceId)
        if (ctx == null || me !in ctx.members) {
            error(HttpStatusCode.NotFound, "not_found")
            return null
        }
        return ctx to me
    }

    /** Sees and revokes every invite of the space. */
    fun AccessService.SpaceContext.managesInvites(personId: String) =
        isAdmin(personId) || Permission.MANAGE_CHANNELS in permissions(personId)

    authenticate("device") {
        rateLimit(InviteCreateLimit) {
            post("/v1/spaces/{id}/invites") {
                val (ctx, me) = call.memberContext(call.parameters["id"]!!) ?: return@post
                if (Permission.CREATE_INVITES !in ctx.permissions(me)) return@post call.error(HttpStatusCode.Forbidden, "missing_permission")
                // No body (or `{}`) takes the defaults; an explicit null is "never" / "unlimited".
                val text = call.receiveText()
                val req = if (text.isBlank()) CreateInviteRequest() else MjolnirJson.decodeFromString(CreateInviteRequest.serializer(), text)
                if (req.expiresInMinutes !in InviteCode.EXPIRY_MINUTES) return@post call.error(HttpStatusCode.BadRequest, "invalid_expiry")
                if (req.maxUses !in InviteCode.MAX_USES) return@post call.error(HttpStatusCode.BadRequest, "invalid_max_uses")
                val now = deps.clock.nowMs()
                val row = store.createSpaceInviteWithin(
                    ctx.space.id, me, now, req.expiresInMinutes?.let { now + it * 60_000L }, req.maxUses, Limits.MAX_ACTIVE_INVITES_PER_SPACE,
                ) ?: return@post call.error(HttpStatusCode.Conflict, "too_many_invites")
                call.respond(HttpStatusCode.Created, deps.inviteView(row))
            }
        }

        get("/v1/spaces/{id}/invites") {
            val (ctx, me) = call.memberContext(call.parameters["id"]!!) ?: return@get
            val all = store.spaceInvitesIn(ctx.space.id, deps.clock.nowMs())
            val visible = if (ctx.managesInvites(me)) all else all.filter { it.createdBy == me }
            call.respond(visible.map { deps.inviteView(it) })
        }

        delete("/v1/invites/{code}") {
            val me = call.principal<DevicePrincipal>()!!.personId
            val row = InviteCode.extract(call.parameters["code"]!!)?.let { store.spaceInvite(it) }
                ?: return@delete call.error(HttpStatusCode.NotFound, "not_found")
            val (ctx, _) = call.memberContext(row.spaceId) ?: return@delete
            if (row.createdBy != me && !ctx.managesInvites(me)) return@delete call.error(HttpStatusCode.Forbidden, "missing_permission")
            store.revokeSpaceInvite(row.code, deps.clock.nowMs())
            call.respond(HttpStatusCode.NoContent)
        }

        rateLimit(InviteJoinLimit) {
            post("/v1/invites/join") {
                val principal = call.principal<DevicePrincipal>()!!
                if (principal.kind == DeviceKind.GUEST) return@post call.error(HttpStatusCode.Forbidden, "guest")
                val me = principal.personId
                val code = InviteCode.extract(call.receive<JoinInviteRequest>().code)
                    ?: return@post call.error(HttpStatusCode.NotFound, "not_found")
                when (val r = store.joinSpaceInvite(code, me, deps.clock.nowMs(), deps.limits.maxMembersPerSpace, deps.limits.maxSpacesPerAccount)) {
                    Store.InviteJoin.NotFound -> call.error(HttpStatusCode.NotFound, "not_found")
                    Store.InviteJoin.Expired -> call.error(HttpStatusCode.Gone, "invite_expired")
                    Store.InviteJoin.SpaceLimit -> call.error(HttpStatusCode.Conflict, "space_limit")
                    Store.InviteJoin.MemberLimit -> call.error(HttpStatusCode.Conflict, "member_limit")
                    is Store.InviteJoin.AlreadyMember -> call.respond(deps.spaceView(r.space, me))
                    is Store.InviteJoin.Joined -> {
                        emitSpaceChanged(deps, r.space.id)
                        // The joiner is now in every open chat; the MemberJoined entry moved each one's rev for all
                        // its members (those its lock lets see it).
                        for (chatId in r.chats) {
                            val rev = store.chat(chatId)?.rev ?: continue
                            deps.emitToPeople(deps.access.audience(chatId), RelayEvent.ChatChanged(chatId, rev))
                        }
                        call.respond(deps.spaceView(r.space, me))
                    }
                }
            }
        }
    }

    // A browser opening a link: the server's name and the code, so the person knows what they are joining. Unknown,
    // expired, used-up and revoked codes all read the same.
    get("/i/{code}") {
        val code = InviteCode.extract(call.parameters["code"]!!)
        val space = code?.let { store.usableSpaceInvite(it, deps.clock.nowMs()) }?.let { store.space(it.spaceId) }
        val html = if (space == null || code == null) {
            guestStyledPage("Mjolnir invite", """<p class="status">This invite has expired</p>""")
        } else {
            val title = "Join ${htmlEscape(space.name)} in Mjolnir"
            guestStyledPage(
                title,
                """<p class="status">$title</p>
  <p class="invite-code">$code</p>
  <p class="intro invite-hint">Open Mjolnir and paste this link or code into Join a server.</p>"""
            )
        }
        call.guestHeaders()
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respondText(html, ContentType.Text.Html.withCharset(Charsets.UTF_8))
    }
}
