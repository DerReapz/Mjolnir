package app.mjolnir.server

import app.mjolnir.protocol.Access
import app.mjolnir.protocol.CreateCategoryRequest
import app.mjolnir.protocol.CreateRoleRequest
import app.mjolnir.protocol.ErrorResponse
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.MemberRolesRequest
import app.mjolnir.protocol.MjolnirJson
import app.mjolnir.protocol.Permission
import app.mjolnir.protocol.ROLE_COLORS
import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.RoleOrderRequest
import app.mjolnir.protocol.UpdateRoleRequest
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull

private suspend fun ApplicationCall.error(status: HttpStatusCode, code: String) = respond(status, ErrorResponse(code))

/** Trimmed role name, or null unless 1–32 characters without control characters. */
internal fun validRoleName(raw: String): String? =
    raw.trim().takeIf { it.isNotEmpty() && it.length <= Limits.MAX_ROLE_NAME_LENGTH && it.none(Char::isISOControl) }

/**
 * The category a new chat or voice room of [personId] goes to: [categoryId] when it is one of [spaceId]'s whose own lock
 * lets them see it (or they see all), else null (a category they can't see reads as not there). Without [categoryId],
 * the first category they pass (the space's first one unless it is locked away from them).
 */
fun RelayDeps.categoryForNew(spaceId: String, categoryId: String?, personId: String): String? {
    val ctx = access.context(spaceId) ?: return null
    val categories = ctx.categories.values.sortedBy { it.position }
    if (categoryId == null) return categories.firstOrNull { ctx.passes(it.access, personId) }?.id
    return categories.firstOrNull { it.id == categoryId && ctx.passes(it.access, personId) }?.id
}

/** What a PATCH body says about `access`: absent (leave it), explicitly null (unlock), or a new list. */
private sealed interface AccessChange {
    data object Keep : AccessChange
    data class Set(val access: Access?) : AccessChange
}

private fun JsonObject.accessChange(): AccessChange {
    val v = this["access"] ?: return AccessChange.Keep
    if (v is JsonNull) return AccessChange.Set(null)
    return AccessChange.Set(MjolnirJson.decodeFromJsonElement(Access.serializer(), v))
}

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

/**
 * [access] with duplicates dropped, or null (answering 400) when it names a role that is not the space's
 * (`invalid_role`) or a person who is not a member (`not_in_space`).
 */
private suspend fun ApplicationCall.validAccess(ctx: AccessService.SpaceContext, access: Access?): AccessChange? {
    if (access == null) return AccessChange.Set(null)
    val roleIds = ctx.roles.map { it.id }.toSet()
    if (access.roleIds.any { it !in roleIds }) { error(HttpStatusCode.BadRequest, "invalid_role"); return null }
    if (access.personIds.any { it !in ctx.members }) { error(HttpStatusCode.BadRequest, "not_in_space"); return null }
    return AccessChange.Set(Access(access.roleIds.distinct(), access.personIds.distinct()))
}

/**
 * Category, role and placement routes, all under a space the caller is a member of (404 otherwise), each checking its
 * permission: Manage channels for categories and placement, Manage roles (and the hierarchy) for roles.
 */
fun Route.serverRoutes(deps: RelayDeps) {
    val store = deps.store

    /** The caller's space context, or 404 for a non-member. */
    suspend fun ApplicationCall.spaceContext(): Pair<AccessService.SpaceContext, String>? {
        val me = principal<DevicePrincipal>()!!.personId
        val ctx = deps.access.context(parameters["id"]!!)
        if (ctx == null || me !in ctx.members) {
            error(HttpStatusCode.NotFound, "not_found")
            return null
        }
        return ctx to me
    }

    suspend fun ApplicationCall.require(ctx: AccessService.SpaceContext, me: String, permission: Permission): Boolean {
        if (permission in ctx.permissions(me)) return true
        error(HttpStatusCode.Forbidden, "missing_permission")
        return false
    }

    /** Every member re-reads the space (its categories, roles or permissions changed). */
    fun spaceChanged(spaceId: String) = emitSpaceChanged(deps, spaceId)

    /** The category `{cid}` of the caller's space when the caller sees it; else 404. */
    suspend fun ApplicationCall.visibleCategory(ctx: AccessService.SpaceContext, me: String): CategoryRow? {
        val row = store.category(parameters["cid"]!!)?.takeIf { it.spaceId == ctx.space.id }
        if (row == null || deps.access.visibleCategories(ctx.space.id, me).none { it.id == row.id }) {
            error(HttpStatusCode.NotFound, "not_found")
            return null
        }
        return row
    }

    /** The role `{rid}` of the caller's space, after the Manage roles check; else 404 or 403. */
    suspend fun ApplicationCall.managedRole(ctx: AccessService.SpaceContext, me: String): RoleRow? {
        val role = ctx.roles.firstOrNull { it.id == parameters["rid"] }
        if (role == null) { error(HttpStatusCode.NotFound, "not_found"); return null }
        if (!require(ctx, me, Permission.MANAGE_ROLES)) return null
        return role
    }

    /** True (after answering 403 `hierarchy`) unless [role] is strictly below the caller's highest role. */
    suspend fun ApplicationCall.refuseAbove(ctx: AccessService.SpaceContext, me: String, role: RoleRow): Boolean {
        if (ctx.isAdmin(me) || role.position > ctx.rank(me)) return false
        error(HttpStatusCode.Forbidden, "hierarchy")
        return true
    }

    /** True (after answering 403) when a non-admin hands out or takes away a permission they don't hold themselves. */
    suspend fun ApplicationCall.refuseEscalation(ctx: AccessService.SpaceContext, me: String, changed: Set<Permission>): Boolean {
        if (ctx.isAdmin(me) || ctx.permissions(me).containsAll(changed)) return false
        error(HttpStatusCode.Forbidden, "missing_permission")
        return true
    }

    authenticate("device") {
        // ---- Categories ----

        post("/v1/spaces/{id}/categories") {
            val (ctx, me) = call.spaceContext() ?: return@post
            if (!call.require(ctx, me, Permission.MANAGE_CHANNELS)) return@post
            val name = validSpaceName(call.receive<CreateCategoryRequest>().name) ?: return@post call.error(HttpStatusCode.BadRequest, "invalid_name")
            val row = store.createCategory(ctx.space.id, name, deps.clock.nowMs())
            spaceChanged(ctx.space.id)
            call.respond(HttpStatusCode.Created, row.toWire())
        }

        patch("/v1/spaces/{id}/categories/{cid}") {
            val (ctx, me) = call.spaceContext() ?: return@patch
            val row = call.visibleCategory(ctx, me) ?: return@patch
            if (!call.require(ctx, me, Permission.MANAGE_CHANNELS)) return@patch
            val body = call.receive<JsonObject>()
            val name = body["name"]?.let { _ ->
                validSpaceName(body.string("name") ?: "") ?: return@patch call.error(HttpStatusCode.BadRequest, "invalid_name")
            }
            val position = body["position"]?.let { _ -> body.int("position") ?: return@patch call.error(HttpStatusCode.BadRequest, "bad_request") }
            val change = when (val c = body.accessChange()) {
                AccessChange.Keep -> AccessChange.Keep
                is AccessChange.Set -> call.validAccess(ctx, c.access) ?: return@patch
            }
            deps.withAccessDiff(ctx.space.id) {
                name?.let { store.renameCategory(row.id, it) }
                position?.let { store.moveCategory(row.id, it) }
                if (change is AccessChange.Set) store.setCategoryAccess(row.id, change.access)
            }
            spaceChanged(ctx.space.id)
            call.respond((store.category(row.id) ?: return@patch call.error(HttpStatusCode.NotFound, "not_found")).toWire())
        }

        delete("/v1/spaces/{id}/categories/{cid}") {
            val (ctx, me) = call.spaceContext() ?: return@delete
            val row = call.visibleCategory(ctx, me) ?: return@delete
            if (!call.require(ctx, me, Permission.MANAGE_CHANNELS)) return@delete
            when (store.deleteCategory(row.id)) {
                CategoryDelete.NOT_EMPTY -> return@delete call.error(HttpStatusCode.Conflict, "category_not_empty")
                CategoryDelete.NOT_FOUND -> return@delete call.error(HttpStatusCode.NotFound, "not_found")
                CategoryDelete.DELETED -> Unit
            }
            spaceChanged(ctx.space.id)
            call.respond(HttpStatusCode.NoContent)
        }

        // ---- Moving and locking chats and voice rooms ----

        /**
         * One placement route: [table] names the kind; [find] the item's space and category; [visible] whether the caller
         * sees it; [respond] answers with the item as it now is and tells the people who still see it.
         */
        suspend fun ApplicationCall.placement(
            table: String,
            spaceOf: (String) -> String?,
            visible: (String, String) -> Boolean,
            after: suspend (id: String, me: String, kept: Set<String>) -> Unit,
        ) {
            val me = principal<DevicePrincipal>()!!.personId
            val id = parameters["id"]!!
            val spaceId = spaceOf(id)
            if (spaceId == null || !visible(id, me)) return error(HttpStatusCode.NotFound, "not_found")
            val ctx = deps.access.context(spaceId) ?: return error(HttpStatusCode.NotFound, "not_found")
            if (!require(ctx, me, Permission.MANAGE_CHANNELS)) return
            val body = receive<JsonObject>()
            val categoryId = body["categoryId"]?.let { _ ->
                body.string("categoryId")?.takeIf { store.category(it)?.spaceId == spaceId } ?: return error(HttpStatusCode.BadRequest, "invalid_category")
            }
            val position = body["position"]?.let { _ -> body.int("position") ?: return error(HttpStatusCode.BadRequest, "bad_request") }
            val change = when (val c = body.accessChange()) {
                AccessChange.Keep -> AccessChange.Keep
                is AccessChange.Set -> validAccess(ctx, c.access) ?: return
            }
            val before = deps.access.snapshot(spaceId)
            if (categoryId != null || position != null) store.place(table, id, categoryId, position)
            if (change is AccessChange.Set) store.setItemAccess(table, id, change.access)
            deps.applyAccessDiff(before)
            val kept = before.chats.keys.filterTo(HashSet()) { p ->
                val had = if (table == "chats") before.chats[p] else before.rooms[p]
                id in had.orEmpty() && visible(id, p)
            }
            after(id, me, kept)
        }

        patch("/v1/chats/{id}/placement") {
            call.placement(
                "chats", { store.chat(it)?.spaceId }, { id, p -> deps.access.canSeeChat(id, p) },
            ) { id, me, kept ->
                // Those who still see it re-read their lists (its category or place changed); gains and losses were told.
                val chat = store.chat(id) ?: return@placement call.error(HttpStatusCode.NotFound, "not_found")
                chat.spaceId?.let { deps.emitToPeople(kept, RelayEvent.SpaceChanged(it)) }
                call.respond(chatSummary(deps, chat, me))
            }
        }

        patch("/v1/voice-rooms/{id}/placement") {
            call.placement(
                "voice_rooms", { store.voiceRoom(it)?.spaceId }, { id, p -> deps.access.canSeeRoom(id, p) },
            ) { id, _, kept ->
                val room = store.voiceRoom(id) ?: return@placement call.error(HttpStatusCode.NotFound, "not_found")
                val view = deps.voiceRoomView(room)
                deps.emitToPeople(kept, RelayEvent.VoiceRoomChanged(view))
                call.respond(view)
            }
        }

        // ---- Roles ----

        post("/v1/spaces/{id}/roles") {
            val (ctx, me) = call.spaceContext() ?: return@post
            if (!call.require(ctx, me, Permission.MANAGE_ROLES)) return@post
            val req = call.receive<CreateRoleRequest>()
            val name = validRoleName(req.name) ?: return@post call.error(HttpStatusCode.BadRequest, "invalid_name")
            if (req.color !in ROLE_COLORS) return@post call.error(HttpStatusCode.BadRequest, "invalid_color")
            if (call.refuseEscalation(ctx, me, req.permissions)) return@post
            val row = store.createRole(ctx.space.id, name, req.color, req.permissions, req.showSeparately, deps.clock.nowMs())
                ?: return@post call.error(HttpStatusCode.Conflict, "too_many_roles")
            spaceChanged(ctx.space.id)
            call.respond(HttpStatusCode.Created, row.toWire())
        }

        patch("/v1/spaces/{id}/roles/{rid}") {
            val (ctx, me) = call.spaceContext() ?: return@patch
            val role = call.managedRole(ctx, me) ?: return@patch
            val req = call.receive<UpdateRoleRequest>()
            // The Admin role can't be changed; @everyone keeps its name and never shows separately.
            if (role.builtIn == ROLE_ADMIN ||
                (role.builtIn == ROLE_EVERYONE && (req.name != null || req.showSeparately != null))
            ) return@patch call.error(HttpStatusCode.BadRequest, "built_in")
            if (call.refuseAbove(ctx, me, role)) return@patch
            val name = req.name?.let { validRoleName(it) ?: return@patch call.error(HttpStatusCode.BadRequest, "invalid_name") }
            if (req.color != null && req.color !in ROLE_COLORS) return@patch call.error(HttpStatusCode.BadRequest, "invalid_color")
            val perms = req.permissions
            if (perms != null && call.refuseEscalation(ctx, me, (perms - role.permissions) + (role.permissions - perms))) return@patch
            // Permissions decide who holds Manage channels, and so who sees locked items.
            val updated = deps.withAccessDiff(ctx.space.id) { store.updateRole(role.id, name, req.color, perms, req.showSeparately) }
                ?: return@patch call.error(HttpStatusCode.NotFound, "not_found")
            spaceChanged(ctx.space.id)
            call.respond(updated.toWire())
        }

        delete("/v1/spaces/{id}/roles/{rid}") {
            val (ctx, me) = call.spaceContext() ?: return@delete
            val role = call.managedRole(ctx, me) ?: return@delete
            if (role.builtIn != null) return@delete call.error(HttpStatusCode.BadRequest, "built_in")
            if (call.refuseAbove(ctx, me, role)) return@delete
            deps.withAccessDiff(ctx.space.id) { store.deleteRole(role.id) }
            spaceChanged(ctx.space.id)
            call.respond(HttpStatusCode.NoContent)
        }

        put("/v1/spaces/{id}/roles/order") {
            val (ctx, me) = call.spaceContext() ?: return@put
            if (!call.require(ctx, me, Permission.MANAGE_ROLES)) return@put
            val own = ctx.roles.filter { it.builtIn == null }
            val builtIns = ctx.roles.filter { it.builtIn != null }.map { it.id }.toSet()
            val ids = call.receive<RoleOrderRequest>().roleIds.filter { it !in builtIns }
            if (ids.size != own.size || ids.toSet() != own.map { it.id }.toSet()) return@put call.error(HttpStatusCode.BadRequest, "bad_order")
            // A non-admin can rearrange only what is below them: the roles at or above their highest keep their places.
            if (!ctx.isAdmin(me)) {
                val fixed = own.count { it.position <= ctx.rank(me) }
                if (ids.take(fixed) != own.take(fixed).map { it.id }) return@put call.error(HttpStatusCode.Forbidden, "hierarchy")
            }
            store.orderRoles(ctx.space.id, ids)
            spaceChanged(ctx.space.id)
            call.respond(store.rolesIn(ctx.space.id).map { it.toWire() })
        }

        put("/v1/spaces/{id}/members/{personId}/roles") {
            val (ctx, me) = call.spaceContext() ?: return@put
            if (!call.require(ctx, me, Permission.MANAGE_ROLES)) return@put
            val target = call.parameters["personId"]!!
            if (target !in ctx.members) return@put call.error(HttpStatusCode.NotFound, "not_found")
            val wanted = call.receive<MemberRolesRequest>().roleIds.distinct()
            val byId = ctx.roles.associateBy { it.id }
            if (wanted.any { it !in byId }) return@put call.error(HttpStatusCode.BadRequest, "invalid_role")
            if (wanted.any { byId[it]!!.builtIn != null }) return@put call.error(HttpStatusCode.BadRequest, "built_in")
            if (!ctx.isAdmin(me)) {
                // Never someone at or above them (but themselves), and only roles strictly below their own highest.
                if (target != me && ctx.rank(target) <= ctx.rank(me)) return@put call.error(HttpStatusCode.Forbidden, "hierarchy")
                val current = ctx.held[target].orEmpty().toSet()
                val changed = (wanted.toSet() - current) + (current - wanted.toSet())
                if (changed.any { byId[it]!!.position <= ctx.rank(me) }) return@put call.error(HttpStatusCode.Forbidden, "hierarchy")
                // Ruling R-SR3: nor hand out (themselves included) a permission they lack through a role made by someone else.
                val given = (wanted.toSet() - current).flatMapTo(HashSet()) { byId[it]!!.permissions }
                if (call.refuseEscalation(ctx, me, given)) return@put
            }
            deps.withAccessDiff(ctx.space.id) { store.setMemberRoles(ctx.space.id, target, wanted) }
            spaceChanged(ctx.space.id)
            call.respond(deps.spaceView(ctx.space, me))
        }
    }
}
