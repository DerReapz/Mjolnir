package app.mjolnir.server

import app.mjolnir.protocol.ErrorResponse
import app.mjolnir.protocol.FriendRequest
import app.mjolnir.protocol.FriendsView
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.SendFriendRequest
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put

/** Friend requests per person per hour ([RelayLimits.friendRequestsPerHourPerPerson]), whatever their outcome. */
val FriendRequestLimit = RateLimitName("friend-request")

private suspend fun ApplicationCall.error(status: HttpStatusCode, code: String) = respond(status, ErrorResponse(code))

/**
 * The one answer for an unknown username, oneself, a person who blocked the caller, and a person at the friends limit:
 * the same status and body, so none can be told apart (spec: "No one with that username accepts friend requests").
 */
private suspend fun ApplicationCall.noSuchUser() = error(HttpStatusCode.NotFound, "no_such_user")

/** Person [id] as a plain [Peer] (no presence); null when there is no such person. */
private fun RelayDeps.personPeer(id: String): Peer? = store.person(id)?.toPeer()

/**
 * Friend [id] as [viewerId] sees them: their presence (as in a member list) and the voice room they are in, when the
 * viewer may see that room ("in voice").
 */
fun RelayDeps.friendPeer(id: String, viewerId: String): Peer? = personPeer(id)?.copy(
    online = isOnline(id),
    lastSeenMs = store.personLastSeen(id).takeIf { it > 0 },
    voiceRoomId = voice.roomOf(id)?.takeIf { store.voiceRoom(it) != null && access.canSeeRoom(it, viewerId) },
    away = isAway(id),
    activeAtMs = awayAt(id),
)

private fun RelayDeps.requestView(row: FriendRequestRow): FriendRequest? {
    val from = personPeer(row.fromId) ?: return null
    val to = personPeer(row.toId) ?: return null
    return FriendRequest(row.id, from, to, row.createdAtMs)
}

/** [me]'s friends (with presence), pending requests both ways, and the people they blocked. */
fun RelayDeps.friendsView(me: String): FriendsView = FriendsView(
    friends = store.friendIds(me).mapNotNull { friendPeer(it, me) },
    incoming = store.incomingRequests(me).filter { !store.hasBlocked(me, it.fromId) }.mapNotNull { requestView(it) },
    outgoing = store.outgoingRequests(me).mapNotNull { requestView(it) },
    blocked = store.blockedIds(me).mapNotNull { personPeer(it) },
)

/** Tells every device of each of [people] that their friends view changed. */
fun RelayDeps.emitFriendsChanged(vararg people: String) = emitToPeople(people.toList(), RelayEvent.FriendsChanged)

/**
 * Friends, friend requests and blocks. Every id is a person (account) id. A block is never shown to the blocked person:
 * their requests to the blocker read as "no such user", and they only hear of a block that took away something they
 * could see (a friendship or a request), which reads as an unfriend or a decline.
 */
fun Route.friendRoutes(deps: RelayDeps) {
    val store = deps.store

    fun me(call: ApplicationCall) = call.principal<DevicePrincipal>()!!.personId

    authenticate("device") {
        get("/v1/friends") {
            call.respond(deps.friendsView(me(call)))
        }

        rateLimit(FriendRequestLimit) {
            post("/v1/friends/requests") {
                val me = me(call)
                val username = call.receive<SendFriendRequest>().username
                val target = runCatching { store.accountByUsername(username) }.getOrNull()?.id
                val outcome = store.requestFriend(me, target, deps.clock.nowMs(), Limits.MAX_FRIENDS, Limits.MAX_OUTGOING_FRIEND_REQUESTS)
                when (outcome) {
                    Store.FriendRequestOutcome.NoSuchUser -> call.noSuchUser()
                    Store.FriendRequestOutcome.AlreadyFriends -> call.error(HttpStatusCode.Conflict, "already_friends")
                    Store.FriendRequestOutcome.TooManyFriends -> call.error(HttpStatusCode.Conflict, "too_many_friends")
                    Store.FriendRequestOutcome.TooManyRequests -> call.error(HttpStatusCode.Conflict, "too_many_requests")
                    Store.FriendRequestOutcome.BlockedByYou -> call.error(HttpStatusCode.Conflict, "blocked")
                    Store.FriendRequestOutcome.Accepted -> {
                        deps.emitFriendsChanged(me, target!!)
                        call.respond(HttpStatusCode.OK, deps.friendsView(me))
                    }
                    is Store.FriendRequestOutcome.Requested -> {
                        if (outcome.created) deps.emitFriendsChanged(me, target!!)
                        call.respond(if (outcome.created) HttpStatusCode.Created else HttpStatusCode.OK, deps.friendsView(me))
                    }
                }
            }
        }

        post("/v1/friends/requests/{id}/accept") {
            val me = me(call)
            val row = store.friendRequest(call.parameters["id"]!!)
            when (row?.let { store.acceptFriendRequest(it.id, me, deps.clock.nowMs(), Limits.MAX_FRIENDS) }) {
                null, Store.AcceptResult.NOT_FOUND -> return@post call.error(HttpStatusCode.NotFound, "not_found")
                Store.AcceptResult.TOO_MANY_FRIENDS -> return@post call.error(HttpStatusCode.Conflict, "too_many_friends")
                Store.AcceptResult.ACCEPTED -> deps.emitFriendsChanged(row.fromId, row.toId)
            }
            call.respond(deps.friendsView(me))
        }

        post("/v1/friends/requests/{id}/decline") {
            val me = me(call)
            val row = store.friendRequest(call.parameters["id"]!!)?.takeIf { it.toId == me }
            if (row == null || !store.deleteFriendRequest(row.id)) return@post call.error(HttpStatusCode.NotFound, "not_found")
            deps.emitFriendsChanged(row.fromId, row.toId)
            call.respond(deps.friendsView(me))
        }

        delete("/v1/friends/requests/{id}") {
            val me = me(call)
            val row = store.friendRequest(call.parameters["id"]!!)?.takeIf { it.fromId == me }
            if (row == null || !store.deleteFriendRequest(row.id)) return@delete call.error(HttpStatusCode.NotFound, "not_found")
            deps.emitFriendsChanged(row.fromId, row.toId)
            call.respond(deps.friendsView(me))
        }

        delete("/v1/friends/{personId}") {
            val me = me(call)
            val other = call.parameters["personId"]!!
            if (!store.removeFriendship(me, other)) return@delete call.error(HttpStatusCode.NotFound, "not_found")
            deps.endDmCallBetween(me, other)
            deps.emitFriendsChanged(me, other)
            call.respond(deps.friendsView(me))
        }

        put("/v1/blocks/{personId}") {
            val me = me(call)
            val other = call.parameters["personId"]!!
            if (other == me || store.account(other) == null) return@put call.noSuchUser()
            val theyLost = store.blockPerson(me, other, deps.clock.nowMs())
            // A call between them stops (ringing included): a blocked person never rings the blocker.
            deps.endDmCallBetween(me, other)
            if (theyLost) deps.emitFriendsChanged(me, other) else deps.emitFriendsChanged(me)
            call.respond(deps.friendsView(me))
        }

        delete("/v1/blocks/{personId}") {
            val me = me(call)
            if (!store.unblockPerson(me, call.parameters["personId"]!!)) return@delete call.error(HttpStatusCode.NotFound, "not_found")
            deps.emitFriendsChanged(me)
            call.respond(deps.friendsView(me))
        }
    }
}
