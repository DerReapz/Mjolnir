package app.mjolnir.server

import app.mjolnir.protocol.CallResponse
import app.mjolnir.protocol.ChatInvite
import app.mjolnir.protocol.ChatKind
import app.mjolnir.protocol.ChatMessage
import app.mjolnir.protocol.ChatSummary
import app.mjolnir.protocol.ChatSync
import app.mjolnir.protocol.CreateChatRequest
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.EditMessageRequest
import app.mjolnir.protocol.ErrorResponse
import app.mjolnir.protocol.InviteRequest
import app.mjolnir.protocol.InviteState
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.MuteRequest
import app.mjolnir.protocol.Permission
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.PostMessageRequest
import app.mjolnir.protocol.ReadRequest
import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.RenameChatRequest
import app.mjolnir.protocol.SeenRequest
import app.mjolnir.protocol.TransferOwnerRequest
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
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put

/**
 * After person [personId] left a space (themself or removed): tells everyone who could see a changed or deleted chat,
 * plus the space admin, and every party whose invites went with it; each on every device. [before] is who saw each chat
 * before the removal: only they hear of it (the leaver included).
 */
fun emitLeftSpace(deps: RelayDeps, adminId: String, personId: String, chats: LeftSpaceResult, before: Map<String, Set<String>>) {
    chats.changed.forEach { (chatId, audience) ->
        val rev = deps.store.chat(chatId)?.rev ?: return@forEach
        // The leaver's devices drop the chat at once; everyone else just re-syncs.
        val saw = before[chatId].orEmpty()
        val others = (audience + adminId).filterTo(LinkedHashSet()) { it in saw }
        if (personId in others) deps.emitToPeople(listOf(personId), RelayEvent.ChatDeleted(chatId))
        deps.emitToPeople((others - personId).filter { deps.access.canSeeChat(chatId, it) }, RelayEvent.ChatChanged(chatId, rev))
    }
    chats.deleted.forEach { (chatId, audience) ->
        deps.emitToPeople((audience + adminId).filter { it in before[chatId].orEmpty() }, RelayEvent.ChatDeleted(chatId))
    }
    deps.emitToPeople(chats.invites, RelayEvent.ChatInvitesChanged)
}

private suspend fun ApplicationCall.error(status: HttpStatusCode, code: String) = respond(status, ErrorResponse(code))

private fun chatPeer(store: Store, id: String): Peer = store.person(id)?.toPeer() ?: Peer(id, "Unknown device", DeviceKind.PC)

private fun ChatMessageRow.toWire(store: Store) = ChatMessage(
    id, chatId, chatPeer(store, authorId), rev, sentAtMs, editedAtMs, deleted, deletedByAdmin, if (deleted) null else text, event, mentions, createdRev, attachments,
    deletedByModerator = deletedByModerator,
)

/** [chat] as person [me] lists it; a DM or group DM has an empty space id and name. */
fun chatSummary(deps: RelayDeps, chat: ChatRow, me: String): ChatSummary {
    val store = deps.store
    return ChatSummary(
        chat.id, chat.spaceId.orEmpty(), chat.spaceId?.let { store.space(it)?.name }.orEmpty(), chat.name, chat.ownerId, chat.rev,
        store.readRev(chat.id, me), store.isChatMember(chat.id, me), store.lastChatMessage(chat.id)?.toWire(store),
        chat.kind, store.isMuted(chat.id, me), chat.categoryId, chat.access, chat.position,
    )
}

/** A DM or group DM: in no space, no owner. */
val ChatRow.isDirect: Boolean get() = kind == ChatKind.DM || kind == ChatKind.GROUP_DM

/** Answers 409 `not_for_dms` and returns true for a DM, or also a group DM when [groupToo]. */
private suspend fun ApplicationCall.refuseDm(chat: ChatRow, groupToo: Boolean = true): Boolean {
    if (!(chat.kind == ChatKind.DM || (groupToo && chat.kind == ChatKind.GROUP_DM))) return false
    error(HttpStatusCode.Conflict, "not_for_dms")
    return true
}

/** Answers 409 `not_for_open_channels` and returns true for an open chat: its members follow the space, not invites. */
private suspend fun ApplicationCall.refuseOpen(chat: ChatRow): Boolean {
    if (chat.kind != ChatKind.OPEN) return false
    error(HttpStatusCode.Conflict, "not_for_open_channels")
    return true
}

private fun text(raw: String): String? =
    raw.takeIf { it.codePointCount(0, it.length) <= Limits.MAX_CHAT_TEXT_LENGTH }

fun Route.chatRoutes(deps: RelayDeps) {
    val store = deps.store

    /** The caller's view of a chat: it exists for them only as a member or as the space admin. [me] is the caller's person. */
    class Access(val chat: ChatRow, val me: String, val isAdmin: Boolean, val isMember: Boolean)

    /** The calling person: every id in a chat (members, owner, authors, invites, receipts) is a person id. */
    fun me(call: ApplicationCall) = call.principal<DevicePrincipal>()!!.personId

    fun device(call: ApplicationCall) = call.principal<DevicePrincipal>()!!.deviceId

    /** The admin of [chat]'s space; null for a DM or group DM (no admin reaches them). */
    fun adminOf(chat: ChatRow): String? = chat.spaceId?.let { store.space(it)?.adminId }

    /** Everyone who sees [chat]: its members and the space admin, those whom its lock lets see it. */
    fun audience(chat: ChatRow): Set<String> = deps.access.audience(chat.id)

    /**
     * 404 unless the caller may see the chat: a member of it or the admin of its space, and let through by its lock (so
     * existence never leaks).
     */
    suspend fun ApplicationCall.access(chatId: String = parameters["id"]!!): Access? {
        val me = me(this)
        val chat = store.chat(chatId)
        val isAdmin = chat != null && adminOf(chat) == me
        val isMember = chat != null && store.isChatMember(chat.id, me)
        if (chat == null || !(isAdmin || isMember) || !deps.access.canSeeChat(chat.id, me)) {
            error(HttpStatusCode.NotFound, "not_found")
            return null
        }
        return Access(chat, me, isAdmin, isMember)
    }

    fun peer(id: String): Peer = chatPeer(store, id)

    fun ChatMessageRow.toWire() = toWire(store)

    fun summary(chat: ChatRow, me: String): ChatSummary = chatSummary(deps, chat, me)

    /** Answers with the chat's current summary, or 404 when it was deleted meanwhile. */
    suspend fun ApplicationCall.respondChat(chatId: String, me: String) {
        val chat = store.chat(chatId) ?: return error(HttpStatusCode.NotFound, "not_found")
        respond(summary(chat, me))
    }

    fun inviteView(row: ChatInviteRow): ChatInvite? {
        val chat = store.chat(row.chatId) ?: return null
        val spaceId = chat.spaceId ?: return null
        return ChatInvite(row.id, chat.id, chat.name, store.space(spaceId)?.name.orEmpty(), peer(row.inviteeId), peer(row.inviterId), row.state)
    }

    /** Tells the people in [to] (on every device) that a chat changed; the rev is read after the change. */
    fun emitChanged(chatId: String, to: Collection<String>) {
        val rev = store.chat(chatId)?.rev ?: return
        deps.emitToPeople(to, RelayEvent.ChatChanged(chatId, rev))
    }

    /**
     * A message change: event to members and admin (every device), doorbell to every device of the members other than
     * [actor] (a person: none of their devices rings) who haven't muted the chat (mute is per person). The event to a
     * member in [mentioned] says so, and their doorbell is rung whatever else is going on (mute included).
     */
    fun fanOut(chat: ChatRow, actor: String, mentioned: Set<String> = emptySet()) {
        val audience = audience(chat)
        val members = store.chatMembers(chat.id).map { it.id }.filter { it in audience }
        val rev = store.chat(chat.id)?.rev ?: return
        val told = mentioned - actor
        audience.forEach { deps.emitToPeople(listOf(it), RelayEvent.ChatChanged(chat.id, rev, mentioned = it in told)) }
        deps.pingPeople(members.filter { it != actor && (it in mentioned || !store.isMuted(chat.id, it)) })
    }

    /** The mentions as a list of distinct person ids, or null unless every one is a current member of [chat] who may see it. */
    fun validMentions(chat: ChatRow, ids: List<String>): List<String>? {
        val audience by lazy { audience(chat) }
        return ids.distinct().takeIf { list -> list.all { store.isChatMember(chat.id, it) && it in audience } }
    }

    /**
     * Receipts changed, not the chat: a rev-less event for every device that shows them, other than the reporting
     * [device] (the reporter's other devices hear it, so their unread state follows).
     */
    fun emitReceipts(chat: ChatRow, actor: String, device: String) {
        val rev = store.chat(chat.id)?.rev ?: return
        val changed = store.receipts(chat.id).filter { it.deviceId == actor }
        deps.emitToPeople(audience(chat), RelayEvent.ChatChanged(chat.id, rev, receipts = changed), except = device)
    }

    /** An open channel may also be renamed and deleted by people with Manage channels. */
    fun managesChannel(chat: ChatRow, personId: String): Boolean =
        chat.kind == ChatKind.OPEN && chat.spaceId != null && Permission.MANAGE_CHANNELS in deps.access.permissions(chat.spaceId, personId)

    fun emitInvites(chat: ChatRow, vararg others: String) {
        deps.emitToPeople(listOf(chat.ownerId) + others, RelayEvent.ChatInvitesChanged)
    }

    fun emitInvites(parties: Collection<String>) = deps.emitToPeople(parties, RelayEvent.ChatInvitesChanged)

    /** Whether [chat]'s lock (its own, else its category's) lets [personId] see it. */
    fun lockLets(chat: ChatRow, personId: String): Boolean {
        val ctx = chat.spaceId?.let { deps.access.context(it) } ?: return false
        return ctx.passes(ctx.effective(chat.access, chat.categoryId), personId)
    }

    /**
     * The invite and its chat, for a caller that is the chat's member, its space admin or the invitee, whom the chat's lock
     * lets see it; else 404.
     */
    suspend fun ApplicationCall.inviteAccess(): Triple<ChatInviteRow, ChatRow, String>? {
        val me = me(this)
        val inv = store.chatInvite(parameters["id"]!!)
        val chat = inv?.let { store.chat(it.chatId) }
        if (inv == null || chat == null ||
            !(inv.inviteeId == me || store.isChatMember(chat.id, me) || adminOf(chat) == me) || !lockLets(chat, me)
        ) {
            error(HttpStatusCode.NotFound, "not_found")
            return null
        }
        return Triple(inv, chat, me)
    }

    /**
     * In a DM, writing (sending, editing, attaching) needs the two people to be friends with neither having blocked the
     * other: else 403 `not_friends` and true. Reading never needs it. A group DM needs only membership.
     */
    suspend fun ApplicationCall.refuseNonFriend(chat: ChatRow, me: String): Boolean {
        if (chat.kind != ChatKind.DM) return false
        val other = store.chatMembers(chat.id).map { it.id }.firstOrNull { it != me }
        if (other != null && store.mayMessage(me, other)) return false
        error(HttpStatusCode.Forbidden, "not_friends")
        return true
    }

    authenticate("device") {
        get("/v1/spaces/{id}/chats") {
            val me = me(call)
            val space = store.space(call.parameters["id"]!!)
            if (space == null || store.members(space.id).none { it.id == me }) return@get call.error(HttpStatusCode.NotFound, "not_found")
            call.respond(deps.access.visibleChats(space.id, me).map { summary(it, me) })
        }

        post("/v1/spaces/{id}/chats") {
            val me = me(call)
            val space = store.space(call.parameters["id"]!!)
            if (space == null || store.members(space.id).none { it.id == me }) return@post call.error(HttpStatusCode.NotFound, "not_found")
            val req = call.receive<CreateChatRequest>()
            val name = validSpaceName(req.name) ?: return@post call.error(HttpStatusCode.BadRequest, "invalid_name")
            val category = deps.categoryForNew(space.id, req.categoryId, me) ?: return@post call.error(HttpStatusCode.BadRequest, "invalid_category")
            val chat = store.createChat(space.id, me, name, deps.clock.nowMs(), categoryId = category)
                ?: return@post call.error(HttpStatusCode.NotFound, "not_found")
            emitChanged(chat.id, listOf(me, space.adminId))
            call.respond(HttpStatusCode.Created, summary(chat, me))
        }

        // A separate route, not a field on chat create: an older relay would ignore the field and make a private chat,
        // but it answers this route with 404.
        post("/v1/spaces/{id}/channels") {
            val me = me(call)
            val space = store.space(call.parameters["id"]!!)
            if (space == null || store.members(space.id).none { it.id == me }) return@post call.error(HttpStatusCode.NotFound, "not_found")
            // Ruling R-SR1: only Manage channels (the admin always) shapes the server's layout.
            if (Permission.MANAGE_CHANNELS !in deps.access.permissions(space.id, me)) return@post call.error(HttpStatusCode.Forbidden, "missing_permission")
            val req = call.receive<CreateChatRequest>()
            val name = validSpaceName(req.name) ?: return@post call.error(HttpStatusCode.BadRequest, "invalid_name")
            val category = deps.categoryForNew(space.id, req.categoryId, me) ?: return@post call.error(HttpStatusCode.BadRequest, "invalid_category")
            val chat = store.createChat(space.id, me, name, deps.clock.nowMs(), ChatKind.OPEN, category)
                ?: return@post call.error(HttpStatusCode.NotFound, "not_found")
            emitChanged(chat.id, audience(chat))
            call.respond(HttpStatusCode.Created, summary(chat, me))
        }

        patch("/v1/chats/{id}") {
            val a = call.access() ?: return@patch
            if (call.refuseDm(a.chat, groupToo = false)) return@patch
            // A group DM: any member renames it, and an empty name takes it back to none (the apps show the members).
            val group = a.chat.kind == ChatKind.GROUP_DM
            if (!group && a.chat.ownerId != a.me && !a.isAdmin && !managesChannel(a.chat, a.me)) return@patch call.error(HttpStatusCode.Forbidden, "not_owner")
            val raw = call.receive<RenameChatRequest>().name
            val name = (if (group && raw.isBlank()) "" else validSpaceName(raw))
                ?: return@patch call.error(HttpStatusCode.BadRequest, "invalid_name")
            if (!store.renameChat(a.chat.id, name, a.me, deps.clock.nowMs())) return@patch call.error(HttpStatusCode.NotFound, "not_found")
            emitChanged(a.chat.id, audience(a.chat))
            call.respondChat(a.chat.id, a.me)
        }

        delete("/v1/chats/{id}") {
            val a = call.access() ?: return@delete
            if (call.refuseDm(a.chat)) return@delete
            if (a.chat.ownerId != a.me && !a.isAdmin && !managesChannel(a.chat, a.me)) return@delete call.error(HttpStatusCode.Forbidden, "not_owner")
            val before = audience(a.chat)
            val parties = store.inviteParties(a.chat.id)
            deps.unpinningEveryone(a.chat.spaceId, a.chat.id) { store.deleteChat(a.chat.id) }
            freeChatBlobs(deps)
            deps.emitToPeople(before, RelayEvent.ChatDeleted(a.chat.id))
            emitInvites(parties)
            call.respond(HttpStatusCode.NoContent)
        }

        // Mute is per person: muting on one device mutes the chat on all of them.
        put("/v1/chats/{id}/mute") {
            val a = call.access() ?: return@put
            if (!a.isMember) return@put call.error(HttpStatusCode.Conflict, "not_member")
            val muted = call.receive<MuteRequest>().muted
            if (!store.setMuted(a.chat.id, a.me, muted)) return@put call.error(HttpStatusCode.NotFound, "not_found")
            call.respondChat(a.chat.id, a.me)
        }

        // ---- Invites ----

        post("/v1/chats/{id}/invites") {
            val a = call.access() ?: return@post
            if (call.refuseDm(a.chat)) return@post
            if (call.refuseOpen(a.chat)) return@post
            val spaceId = a.chat.spaceId ?: return@post call.error(HttpStatusCode.NotFound, "not_found")
            if (!a.isMember) return@post call.error(HttpStatusCode.Forbidden, "not_member")
            val invitee = call.receive<InviteRequest>().deviceId
            if (store.members(spaceId).none { it.id == invitee }) return@post call.error(HttpStatusCode.BadRequest, "not_in_space")
            // Someone the chat's lock keeps out would only ever be a member who can't see it (and the invite would show its name).
            val ctx = deps.access.context(spaceId) ?: return@post call.error(HttpStatusCode.NotFound, "not_found")
            if (!ctx.passes(ctx.effective(a.chat.access, a.chat.categoryId), invitee)) return@post call.error(HttpStatusCode.BadRequest, "no_access")
            if (store.isChatMember(a.chat.id, invitee)) return@post call.error(HttpStatusCode.Conflict, "already_member")
            val row = store.createInvite(a.chat.id, invitee, a.me, deps.clock.nowMs())
                ?: return@post call.error(HttpStatusCode.Conflict, "already_invited")
            // While the owner still has to approve, the invitee does not hear of it.
            if (row.state == InviteState.PENDING_APPROVAL) emitInvites(a.chat, a.me) else emitInvites(a.chat, a.me, invitee)
            call.respond(HttpStatusCode.Created, inviteView(row) ?: return@post call.error(HttpStatusCode.NotFound, "not_found"))
        }

        get("/v1/chat-invites") {
            val me = me(call)
            call.respond(store.invitesFor(me, deps.clock.nowMs()).filter { row -> store.chat(row.chatId)?.let { lockLets(it, me) } == true }.mapNotNull(::inviteView))
        }

        for ((action, to) in listOf("approve" to InviteState.APPROVED, "deny" to InviteState.DENIED)) {
            post("/v1/chat-invites/{id}/$action") {
                val (inv, chat, me) = call.inviteAccess() ?: return@post
                if (chat.ownerId != me) return@post call.error(HttpStatusCode.Forbidden, "not_owner")
                if (!store.setInviteState(inv.id, InviteState.PENDING_APPROVAL, to, deps.clock.nowMs())) {
                    return@post call.error(HttpStatusCode.Conflict, "invite_unavailable")
                }
                if (to == InviteState.APPROVED) emitInvites(chat, inv.inviterId, inv.inviteeId) else emitInvites(chat, inv.inviterId)
                call.respond(HttpStatusCode.NoContent)
            }
        }

        post("/v1/chat-invites/{id}/decline") {
            val (inv, chat, me) = call.inviteAccess() ?: return@post
            if (inv.inviteeId != me) return@post call.error(HttpStatusCode.Forbidden, "not_invitee")
            if (!store.setInviteState(inv.id, InviteState.APPROVED, InviteState.DECLINED, deps.clock.nowMs())) {
                return@post call.error(HttpStatusCode.Conflict, "invite_unavailable")
            }
            emitInvites(chat, inv.inviterId, inv.inviteeId)
            call.respond(HttpStatusCode.NoContent)
        }

        post("/v1/chat-invites/{id}/join") {
            val (inv, chat, me) = call.inviteAccess() ?: return@post
            if (inv.inviteeId != me) return@post call.error(HttpStatusCode.Forbidden, "not_invitee")
            if (!store.joinViaInvite(inv.id, me, deps.clock.nowMs())) return@post call.error(HttpStatusCode.Conflict, "invite_unavailable")
            emitInvites(chat, inv.inviterId, inv.inviteeId)
            emitChanged(chat.id, audience(chat))
            call.respondChat(chat.id, me)
        }

        // ---- Membership ----

        post("/v1/chats/{id}/owner") {
            val a = call.access() ?: return@post
            if (call.refuseDm(a.chat)) return@post
            if (call.refuseOpen(a.chat)) return@post
            if (a.chat.ownerId != a.me) return@post call.error(HttpStatusCode.Forbidden, "not_owner")
            val target = call.receive<TransferOwnerRequest>().deviceId
            if (target == a.me) return@post call.error(HttpStatusCode.BadRequest, "already_owner")
            if (!store.isChatMember(a.chat.id, target) ||
                !store.transferChatOwner(a.chat.id, a.me, target, deps.clock.nowMs())
            ) return@post call.error(HttpStatusCode.BadRequest, "not_member")
            emitChanged(a.chat.id, audience(a.chat))
            call.respondChat(a.chat.id, a.me)
        }

        // `{deviceId}` names a person (a member's account id).
        // A group DM: any member leaves (nobody removes anyone else); a DM has no leave.
        delete("/v1/chats/{id}/members/{deviceId}") {
            val a = call.access() ?: return@delete
            if (call.refuseDm(a.chat, groupToo = false)) return@delete
            if (call.refuseOpen(a.chat)) return@delete
            val target = call.parameters["deviceId"]!!
            val self = target == a.me
            // Removing someone else is moderation: the relay checks the space admin here, the store trusts it.
            if (!self && !a.isAdmin) return@delete call.error(HttpStatusCode.Forbidden, "not_admin")
            val before = audience(a.chat)
            val parties = store.inviteParties(a.chat.id, target, asInviter = !self)
            val removal = store.removeChatMember(a.chat.id, target, byAdmin = !self, nowMs = deps.clock.nowMs(), actorId = a.me)
            freeChatBlobs(deps)
            when (removal) {
                Store.RemoveResult.NOT_MEMBER -> return@delete call.error(HttpStatusCode.NotFound, "not_found")
                Store.RemoveResult.OWNER_MUST_TRANSFER -> return@delete call.error(HttpStatusCode.Conflict, "owner_must_transfer")
                Store.RemoveResult.REMOVED -> {
                    // A group DM's member who leaves leaves its call too.
                    deps.leaveCallOf(a.chat.id, target)
                    // A member removed by the admin drops the chat at once; the admin may still see it, so they just re-sync.
                    val dropped = if (self || target == adminOf(a.chat) || target !in before) emptySet() else setOf(target)
                    emitChanged(a.chat.id, before - dropped)
                    deps.emitToPeople(dropped, RelayEvent.ChatDeleted(a.chat.id))
                }
                Store.RemoveResult.LAST_MEMBER_DELETED -> {
                    deps.leaveCallOf(a.chat.id, target)
                    deps.emitToPeople(before, RelayEvent.ChatDeleted(a.chat.id))
                }
            }
            emitInvites(parties)
            call.respond(HttpStatusCode.NoContent)
        }

        post("/v1/chats/{id}/join") {
            val a = call.access() ?: return@post
            if (call.refuseDm(a.chat)) return@post
            if (call.refuseOpen(a.chat)) return@post
            if (!a.isAdmin) return@post call.error(HttpStatusCode.Forbidden, "not_admin")
            if (a.isMember) return@post call.error(HttpStatusCode.Conflict, "already_member")
            if (!store.addChatMember(a.chat.id, a.me, deps.clock.nowMs())) return@post call.error(HttpStatusCode.NotFound, "not_found")
            emitChanged(a.chat.id, audience(a.chat))
            call.respondChat(a.chat.id, a.me)
        }

        // ---- Calls (DMs and group DMs) ----

        // Starts the chat's call, or gives the one going on: a DM's rings the other person, a group DM's just starts.
        post("/v1/chats/{id}/call") {
            val a = call.access() ?: return@post
            if (!a.chat.isDirect) return@post call.error(HttpStatusCode.Conflict, "not_for_calls")
            when (val started = deps.startCall(a.chat, a.me)) {
                CallStart.NotFriends -> call.error(HttpStatusCode.Forbidden, "not_friends")
                is CallStart.Started -> call.respond(CallResponse(started.roomId))
            }
        }

        // The callee answers a ringing DM call (then joins its room); their other devices stop ringing.
        post("/v1/chats/{id}/call/accept") {
            val a = call.access() ?: return@post
            val roomId = deps.acceptCall(a.chat.id, a.me, device(call)) ?: return@post call.error(HttpStatusCode.NotFound, "no_call")
            call.respond(CallResponse(roomId))
        }

        post("/v1/chats/{id}/call/decline") {
            val a = call.access() ?: return@post
            if (!deps.declineCall(a.chat.id, a.me)) return@post call.error(HttpStatusCode.NotFound, "no_call")
            call.respond(HttpStatusCode.NoContent)
        }

        // ---- Messages ----

        get("/v1/chats/{id}/sync") {
            val a = call.access() ?: return@get
            val since = call.request.queryParameters["sinceRev"]?.let { it.toLongOrNull() ?: return@get call.error(HttpStatusCode.BadRequest, "bad_request") } ?: 0L
            val page = store.syncPage(a.chat.id, since)
            val chat = store.chat(a.chat.id) ?: return@get call.error(HttpStatusCode.NotFound, "not_found")
            // Members the chat's lock keeps out are not shown as being in it.
            val audience = audience(chat)
            call.respond(ChatSync(
                chat.id, page.chatRev, chat.ownerId, store.chatMembers(chat.id).filter { it.id in audience }.map { it.toPeer() },
                page.rows.map { it.toWire() }, page.hasMore, store.receipts(chat.id).filter { it.deviceId in audience }, chat.kind,
            ))
        }

        rateLimit(ChatMessageLimit) {
            post("/v1/chats/{id}/messages") {
                val a = call.access() ?: return@post
                if (!a.isMember) return@post call.error(HttpStatusCode.Forbidden, "not_member")
                if (call.refuseNonFriend(a.chat, a.me)) return@post
                val req = call.receive<PostMessageRequest>()
                val raw = req.text?.takeIf { it.isNotBlank() }
                if (raw == null && req.attachments.isEmpty()) return@post call.error(HttpStatusCode.BadRequest, "empty")
                if (req.attachments.size > Limits.MAX_ATTACHMENTS_PER_MESSAGE) return@post call.error(HttpStatusCode.BadRequest, "too_many_attachments")
                val body = raw?.let { text(it) ?: return@post call.error(HttpStatusCode.BadRequest, "too_long") }
                val mentions = validMentions(a.chat, req.mentions) ?: return@post call.error(HttpStatusCode.BadRequest, "invalid_mention")
                val maxFile = deps.limits.maxChatFileBytes ?: deps.files.maxFileBytes
                val row = try {
                    store.postMessage(a.chat.id, a.me, body, deps.clock.nowMs(), mentions, req.attachments, maxFile, uploaderId = device(call))
                } catch (e: AttachmentsRejected) {
                    return@post if (e.tooLarge) call.error(HttpStatusCode.PayloadTooLarge, "too_large") else call.error(HttpStatusCode.BadRequest, "invalid_files")
                } ?: return@post call.error(HttpStatusCode.Forbidden, "not_member")
                fanOut(a.chat, a.me, mentions.toSet())
                call.respond(HttpStatusCode.Created, row.toWire())
            }

            patch("/v1/chats/{id}/messages/{msgId}") {
                val a = call.access() ?: return@patch
                val msg = store.message(a.chat.id, call.parameters["msgId"]!!) ?: return@patch call.error(HttpStatusCode.NotFound, "not_found")
                if (msg.authorId != a.me) return@patch call.error(HttpStatusCode.Forbidden, "not_author")
                if (call.refuseNonFriend(a.chat, a.me)) return@patch
                val req = call.receive<EditMessageRequest>()
                if (req.text.isBlank()) return@patch call.error(HttpStatusCode.BadRequest, "empty")
                val body = text(req.text) ?: return@patch call.error(HttpStatusCode.BadRequest, "too_long")
                val mentions = validMentions(a.chat, req.mentions) ?: return@patch call.error(HttpStatusCode.BadRequest, "invalid_mention")
                if (!store.editMessage(a.chat.id, msg.id, a.me, body, deps.clock.nowMs(), mentions)) return@patch call.error(HttpStatusCode.Conflict, "deleted")
                fanOut(a.chat, a.me, mentions.toSet() - msg.mentions.toSet()) // only a new mention rings again
                call.respond((store.message(a.chat.id, msg.id) ?: return@patch call.error(HttpStatusCode.NotFound, "not_found")).toWire())
            }

            delete("/v1/chats/{id}/messages/{msgId}") {
                val a = call.access() ?: return@delete
                val msg = store.message(a.chat.id, call.parameters["msgId"]!!) ?: return@delete call.error(HttpStatusCode.NotFound, "not_found")
                // Someone else's message: the admin, or anyone with Delete messages.
                // Never in a DM or group DM: no space power reaches them.
                val moderator = a.isAdmin || (a.chat.spaceId != null && Permission.DELETE_MESSAGES in deps.access.permissions(a.chat.spaceId, a.me))
                if (msg.authorId != a.me && !moderator) return@delete call.error(HttpStatusCode.Forbidden, "not_author")
                // Ruling R-SR4: labelled as the admin's only when it is the admin.
                if (!store.deleteMessage(a.chat.id, msg.id, a.me, byAdmin = moderator, asModerator = !a.isAdmin)) return@delete call.error(HttpStatusCode.Conflict, "deleted")
                freeChatBlobs(deps)
                fanOut(a.chat, a.me)
                call.respond(HttpStatusCode.NoContent)
            }
        }

        post("/v1/chats/{id}/read") {
            val a = call.access() ?: return@post
            if (!a.isMember) return@post call.error(HttpStatusCode.Forbidden, "not_member")
            if (store.markRead(a.chat.id, a.me, call.receive<ReadRequest>().rev, deps.clock.nowMs())) emitReceipts(a.chat, a.me, device(call))
            call.respond(HttpStatusCode.NoContent)
        }

        get("/v1/chats/{id}/messages/{msgId}/receipts") {
            val a = call.access() ?: return@get
            val msg = store.message(a.chat.id, call.parameters["msgId"]!!) ?: return@get call.error(HttpStatusCode.NotFound, "not_found")
            val audience = audience(a.chat)
            call.respond(store.messageReceipts(a.chat.id, msg.createdRev).filter { it.deviceId in audience })
        }

        post("/v1/chats/{id}/seen") {
            val a = call.access() ?: return@post
            if (!a.isMember) return@post call.error(HttpStatusCode.Forbidden, "not_member")
            if (store.markSeen(a.chat.id, a.me, call.receive<SeenRequest>().rev, deps.clock.nowMs())) emitReceipts(a.chat, a.me, device(call))
            call.respond(HttpStatusCode.NoContent)
        }
    }
}
