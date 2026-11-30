package app.mjolnir.server

import app.mjolnir.protocol.*
import io.ktor.client.call.body
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.*
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals

/** Helpers for the servers tests (categories, roles, locks). Every member id is a person (account) id. */

/** A space made by [admin] (with `general`, `Lounge` and `General`), with [members] added; its id. */
fun RelayTestScope.spaceOf(admin: RegisterResponse, vararg members: RegisterResponse): String {
    val s = store.createSpace(accountOf(admin), "Friends", clock.now)
    members.forEach { store.addMember(s.id, accountOf(it), clock.now) }
    return s.id
}

suspend fun RelayTestScope.spaceAs(d: RegisterResponse, spaceId: String): Space =
    client.get("/v1/spaces") { bearerAuth(d.token) }.body<List<Space>>().single { it.id == spaceId }

suspend fun RelayTestScope.jsonCall(
    d: RegisterResponse, method: String, path: String, body: String? = null,
): HttpResponse = client.request(path) {
    this.method = io.ktor.http.HttpMethod.parse(method)
    bearerAuth(d.token)
    if (body != null) { contentType(ContentType.Application.Json); setBody(body) }
}

suspend fun RelayTestScope.createCategory(d: RegisterResponse, spaceId: String, name: String): HttpResponse =
    jsonCall(d, "POST", "/v1/spaces/$spaceId/categories", MjolnirJson.encodeToString(CreateCategoryRequest.serializer(), CreateCategoryRequest(name)))

suspend fun RelayTestScope.newCategory(d: RegisterResponse, spaceId: String, name: String): Category {
    val r = createCategory(d, spaceId, name)
    check(r.status == HttpStatusCode.Created) { "create category ${r.status}" }
    return r.body()
}

fun accessJson(roleIds: List<String> = emptyList(), personIds: List<String> = emptyList()): String =
    MjolnirJson.encodeToString(Access.serializer(), Access(roleIds, personIds))

/** Locks category [cid] to [roleIds] and [personIds] (null both: unlock). */
suspend fun RelayTestScope.lockCategory(d: RegisterResponse, spaceId: String, cid: String, roleIds: List<String>? = null, personIds: List<String> = emptyList()): HttpResponse =
    jsonCall(d, "PATCH", "/v1/spaces/$spaceId/categories/$cid",
        if (roleIds == null && personIds.isEmpty()) UNLOCK_JSON else """{"access":${accessJson(roleIds.orEmpty(), personIds)}}""")

/** PATCHes `/v1/{kind}/{id}/placement` ([kind] is `chats` or `voice-rooms`) with [json]. */
suspend fun RelayTestScope.placement(d: RegisterResponse, kind: String, id: String, json: String): HttpResponse =
    jsonCall(d, "PATCH", "/v1/$kind/$id/placement", json)

suspend fun RelayTestScope.lock(d: RegisterResponse, kind: String, id: String, roleIds: List<String> = emptyList(), personIds: List<String> = emptyList()) {
    val r = placement(d, kind, id, """{"access":${accessJson(roleIds, personIds)}}""")
    check(r.status == HttpStatusCode.OK) { "lock ${r.status}" }
}

suspend fun RelayTestScope.createRole(
    d: RegisterResponse, spaceId: String, name: String, color: String = "red",
    permissions: Set<Permission> = emptySet(), showSeparately: Boolean = false,
): HttpResponse = jsonCall(d, "POST", "/v1/spaces/$spaceId/roles",
    MjolnirJson.encodeToString(CreateRoleRequest.serializer(), CreateRoleRequest(name, color, permissions, showSeparately)))

suspend fun RelayTestScope.newRole(
    d: RegisterResponse, spaceId: String, name: String, vararg permissions: Permission, color: String = "red",
): Role {
    val r = createRole(d, spaceId, name, color, permissions.toSet())
    check(r.status == HttpStatusCode.Created) { "create role ${r.status}" }
    return r.body()
}

suspend fun RelayTestScope.setRoles(d: RegisterResponse, spaceId: String, personId: String, vararg roleIds: String): HttpResponse =
    jsonCall(d, "PUT", "/v1/spaces/$spaceId/members/$personId/roles",
        MjolnirJson.encodeToString(MemberRolesRequest.serializer(), MemberRolesRequest(roleIds.toList())))

suspend fun RelayTestScope.grant(admin: RegisterResponse, spaceId: String, who: RegisterResponse, vararg roleIds: String) {
    val r = setRoles(admin, spaceId, accountOf(who), *roleIds)
    check(r.status == HttpStatusCode.OK) { "set roles ${r.status}" }
}

/**
 * Runs [block] with [who] also holding a "Builders" role with Manage channels in [spaceId] (Ruling R-SR1: creating channels
 * and voice rooms needs it), then gives back exactly the roles they had. Straight on the store, so no events are sent.
 */
suspend fun <T> RelayTestScope.withManageChannels(spaceId: String, who: RegisterResponse, block: suspend () -> T): T {
    val role = store.rolesIn(spaceId).firstOrNull { it.name == "Builders" }
        ?: store.createRole(spaceId, "Builders", "teal", setOf(Permission.MANAGE_CHANNELS), false, clock.now)!!
    val had = store.memberRoles(spaceId)[accountOf(who)].orEmpty()
    store.setMemberRoles(spaceId, accountOf(who), had + role.id)
    try { return block() } finally { store.setMemberRoles(spaceId, accountOf(who), had) }
}

suspend fun RelayTestScope.chatsAs(d: RegisterResponse, spaceId: String): List<ChatSummary> =
    client.get("/v1/spaces/$spaceId/chats") { bearerAuth(d.token) }.body()

suspend fun RelayTestScope.roomsAs(d: RegisterResponse, spaceId: String): List<VoiceRoom> =
    client.get("/v1/spaces/$spaceId/voice-rooms") { bearerAuth(d.token) }.body()

suspend fun RelayTestScope.newChannelIn(d: RegisterResponse, spaceId: String, name: String, categoryId: String? = null): ChatSummary {
    val r = jsonCall(d, "POST", "/v1/spaces/$spaceId/channels", MjolnirJson.encodeToString(CreateChatRequest.serializer(), CreateChatRequest(name, categoryId)))
    check(r.status == HttpStatusCode.Created) { "create channel ${r.status}" }
    return r.body()
}

suspend fun RelayTestScope.newRoomIn(d: RegisterResponse, spaceId: String, name: String, categoryId: String? = null): VoiceRoom {
    val r = jsonCall(d, "POST", "/v1/spaces/$spaceId/voice-rooms", MjolnirJson.encodeToString(CreateVoiceRoomRequest.serializer(), CreateVoiceRoomRequest(name, categoryId)))
    check(r.status == HttpStatusCode.Created) { "create room ${r.status}" }
    return r.body()
}

suspend fun RelayTestScope.kick(d: RegisterResponse, spaceId: String, personId: String): HttpResponse =
    client.delete("/v1/spaces/$spaceId/members/$personId") { bearerAuth(d.token) }

suspend fun RelayTestScope.voiceSocket(d: RegisterResponse, roomId: String): DefaultClientWebSocketSession =
    client.webSocketSession("/v1/voice/$roomId") { bearerAuth(d.token) }

/** Waits until [personId] is seated in [roomId] on the relay. */
suspend fun RelayTestScope.awaitSeated(personId: String, roomId: String) {
    withTimeout(5_000) { while (deps.voice.roomOf(personId) != roomId) delay(10) }
}

suspend fun assertError(r: HttpResponse, status: HttpStatusCode, code: String, what: String = "") {
    assertEquals(status, r.status, "$what: status")
    assertEquals(code, r.body<ErrorResponse>().error, "$what: code")
}

// ---- Invites ----

/** POSTs a new invite to [spaceId] as [d]; [body] null sends no body (the defaults). */
suspend fun RelayTestScope.createInvite(d: RegisterResponse, spaceId: String, body: String? = null): HttpResponse =
    jsonCall(d, "POST", "/v1/spaces/$spaceId/invites", body)

suspend fun RelayTestScope.newInvite(d: RegisterResponse, spaceId: String, body: String? = null): Invite {
    val r = createInvite(d, spaceId, body)
    check(r.status == HttpStatusCode.Created) { "create invite ${r.status}" }
    return r.body()
}

/** Joins with [code] (a code or a link) as [d], from [ip] when given. */
suspend fun RelayTestScope.joinInvite(d: RegisterResponse, code: String, ip: String? = null): HttpResponse =
    client.post("/v1/invites/join") {
        bearerAuth(d.token)
        ip?.let { header("Fly-Client-IP", it) }
        contentType(ContentType.Application.Json)
        setBody(MjolnirJson.encodeToString(JoinInviteRequest.serializer(), JoinInviteRequest(code)))
    }

/** [admin] invites [joiner] into [spaceId] and [joiner] joins (the way people join a space now). */
suspend fun RelayTestScope.joinSpace(admin: RegisterResponse, spaceId: String, joiner: RegisterResponse) {
    val r = joinInvite(joiner, newInvite(admin, spaceId).code)
    check(r.status == HttpStatusCode.OK) { "join ${r.status}" }
}
