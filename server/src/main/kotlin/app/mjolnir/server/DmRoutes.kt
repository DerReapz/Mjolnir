package app.mjolnir.server

import app.mjolnir.protocol.AddGroupDmMemberRequest
import app.mjolnir.protocol.ChatKind
import app.mjolnir.protocol.CreateDmRequest
import app.mjolnir.protocol.CreateGroupDmRequest
import app.mjolnir.protocol.ErrorResponse
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.RelayEvent
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put

private suspend fun ApplicationCall.error(status: HttpStatusCode, code: String) = respond(status, ErrorResponse(code))

/**
 * DMs and group DMs: chats in no space, run by the chat engine ([chatRoutes]) like any other. Only friends start them
 * or add to them; adding someone to a DM makes it a group DM in place; no space role, lock, admin or kick reaches them. Leaving and renaming a group DM go through the chat
 * routes. Every id is a person (account) id.
 */
fun Route.dmRoutes(deps: RelayDeps) {
    val store = deps.store

    fun me(call: ApplicationCall) = call.principal<DevicePrincipal>()!!.personId

    /** Tells every member of [chatId] (every device) that it changed. */
    fun emitChanged(chatId: String) {
        val rev = store.chat(chatId)?.rev ?: return
        deps.emitToPeople(deps.access.audience(chatId), RelayEvent.ChatChanged(chatId, rev))
    }

    authenticate("device") {
        // The caller's DMs and group DMs, newest activity first. A DM with someone the caller blocked is left out (it
        // stays readable by id, and shows again on unblock).
        get("/v1/dms") {
            val me = me(call)
            val chats = store.privateChatsOf(me).filter { chat ->
                chat.kind != ChatKind.DM || store.chatMembers(chat.id).none { it.id != me && store.hasBlocked(me, it.id) }
            }
            val summaries = chats.map { chatSummary(deps, it, me) }
            call.respond(summaries.sortedByDescending { it.lastMessage?.sentAtEpochMs ?: store.chat(it.id)?.createdAtMs ?: 0L })
        }

        post("/v1/dms") {
            val me = me(call)
            val other = call.receive<CreateDmRequest>().personId
            if (other == me || !store.mayMessage(me, other)) return@post call.error(HttpStatusCode.Forbidden, "not_friends")
            val (chat, created) = store.openDm(me, other, deps.clock.nowMs())
            if (created) emitChanged(chat.id)
            call.respond(if (created) HttpStatusCode.Created else HttpStatusCode.OK, chatSummary(deps, chat, me))
        }

        post("/v1/group-dms") {
            val me = me(call)
            val req = call.receive<CreateGroupDmRequest>()
            val others = req.personIds.distinct() - me
            val name = req.name?.let { validSpaceName(it) ?: return@post call.error(HttpStatusCode.BadRequest, "invalid_name") } ?: ""
            if (others.size + 1 < Limits.MIN_GROUP_DM_PEOPLE) return@post call.error(HttpStatusCode.BadRequest, "too_few_people")
            if (others.size + 1 > Limits.MAX_GROUP_DM_PEOPLE) return@post call.error(HttpStatusCode.BadRequest, "group_full")
            if (others.any { !store.mayMessage(me, it) }) return@post call.error(HttpStatusCode.Forbidden, "not_friends")
            val chat = store.createGroupDm(me, others, name, deps.clock.nowMs())
            emitChanged(chat.id)
            call.respond(HttpStatusCode.Created, chatSummary(deps, chat, me))
        }

        put("/v1/group-dms/{id}/members") {
            val me = me(call)
            val chat = store.chat(call.parameters["id"]!!)
            if (chat == null || !chat.isDirect || !store.isChatMember(chat.id, me)) {
                return@put call.error(HttpStatusCode.NotFound, "not_found")
            }
            val target = call.receive<AddGroupDmMemberRequest>().personId
            if (store.isChatMember(chat.id, target)) return@put call.error(HttpStatusCode.Conflict, "already_member")
            if (!store.mayMessage(me, target)) return@put call.error(HttpStatusCode.Forbidden, "not_friends")
            // A DM grows only while its two may message each other: growing must not reopen a DM that is read-only.
            if (chat.kind == ChatKind.DM && store.chatMembers(chat.id).any { it.id != me && !store.mayMessage(me, it.id) }) {
                return@put call.error(HttpStatusCode.Forbidden, "not_friends")
            }
            when (store.addGroupDmMember(chat.id, target, deps.clock.nowMs(), Limits.MAX_GROUP_DM_PEOPLE)) {
                Store.GroupAdd.NOT_FOUND -> return@put call.error(HttpStatusCode.NotFound, "not_found")
                Store.GroupAdd.ALREADY_MEMBER -> return@put call.error(HttpStatusCode.Conflict, "already_member")
                Store.GroupAdd.FULL -> return@put call.error(HttpStatusCode.Conflict, "group_full")
                Store.GroupAdd.ADDED -> emitChanged(chat.id)
            }
            call.respond(chatSummary(deps, store.chat(chat.id) ?: return@put call.error(HttpStatusCode.NotFound, "not_found"), me))
        }
    }
}
