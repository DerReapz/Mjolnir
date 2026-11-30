package app.mjolnir.server

import app.mjolnir.protocol.*
import io.ktor.client.call.body
import io.ktor.client.request.*
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType

/** Helpers for the friends and DM tests. Every id is a person (account) id. */

suspend fun RelayTestScope.friendRequest(d: RegisterResponse, username: String): HttpResponse =
    client.post("/v1/friends/requests") { bearerAuth(d.token); contentType(ContentType.Application.Json); setBody(SendFriendRequest(username)) }

suspend fun RelayTestScope.friendsOf(d: RegisterResponse): FriendsView = client.get("/v1/friends") { bearerAuth(d.token) }.body()

suspend fun RelayTestScope.answerRequest(d: RegisterResponse, id: String, action: String): HttpResponse =
    client.post("/v1/friends/requests/$id/$action") { bearerAuth(d.token) }

suspend fun RelayTestScope.cancelRequest(d: RegisterResponse, id: String): HttpResponse =
    client.delete("/v1/friends/requests/$id") { bearerAuth(d.token) }

suspend fun RelayTestScope.unfriend(d: RegisterResponse, personId: String): HttpResponse =
    client.delete("/v1/friends/$personId") { bearerAuth(d.token) }

suspend fun RelayTestScope.block(d: RegisterResponse, personId: String): HttpResponse =
    client.put("/v1/blocks/$personId") { bearerAuth(d.token) }

suspend fun RelayTestScope.unblock(d: RegisterResponse, personId: String): HttpResponse =
    client.delete("/v1/blocks/$personId") { bearerAuth(d.token) }

/** [a] asks [b] and [b] accepts. */
suspend fun RelayTestScope.befriend(a: RegisterResponse, b: RegisterResponse) {
    val r = friendRequest(a, usernameOf(b))
    check(r.status == HttpStatusCode.Created) { "request ${r.status}" }
    val id = r.body<FriendsView>().outgoing.single { it.to.accountId == accountOf(b) }.id
    val ok = answerRequest(b, id, "accept")
    check(ok.status == HttpStatusCode.OK) { "accept ${ok.status}" }
}

suspend fun RelayTestScope.openDm(d: RegisterResponse, personId: String): HttpResponse =
    client.post("/v1/dms") { bearerAuth(d.token); contentType(ContentType.Application.Json); setBody(CreateDmRequest(personId)) }

suspend fun RelayTestScope.dmWith(d: RegisterResponse, other: RegisterResponse): ChatSummary {
    val r = openDm(d, accountOf(other))
    check(r.status == HttpStatusCode.Created || r.status == HttpStatusCode.OK) { "dm ${r.status}" }
    return r.body()
}

suspend fun RelayTestScope.dmsOf(d: RegisterResponse): List<ChatSummary> = client.get("/v1/dms") { bearerAuth(d.token) }.body()

suspend fun RelayTestScope.createGroupDm(d: RegisterResponse, people: List<RegisterResponse>, name: String? = null): HttpResponse =
    client.post("/v1/group-dms") {
        bearerAuth(d.token); contentType(ContentType.Application.Json)
        setBody(CreateGroupDmRequest(people.map { accountOf(it) }, name))
    }

suspend fun RelayTestScope.newGroupDm(d: RegisterResponse, vararg people: RegisterResponse, name: String? = null): ChatSummary {
    val r = createGroupDm(d, people.toList(), name)
    check(r.status == HttpStatusCode.Created) { "group dm ${r.status}" }
    return r.body()
}

suspend fun RelayTestScope.addToGroup(d: RegisterResponse, chatId: String, personId: String): HttpResponse =
    client.put("/v1/group-dms/$chatId/members") { bearerAuth(d.token); contentType(ContentType.Application.Json); setBody(AddGroupDmMemberRequest(personId)) }

suspend fun RelayTestScope.postIn(d: RegisterResponse, chatId: String, text: String, attachments: List<Attachment> = emptyList()): HttpResponse =
    client.post("/v1/chats/$chatId/messages") {
        bearerAuth(d.token); contentType(ContentType.Application.Json); setBody(PostMessageRequest(text, attachments = attachments))
    }

suspend fun RelayTestScope.syncIn(d: RegisterResponse, chatId: String): HttpResponse =
    client.get("/v1/chats/$chatId/sync?sinceRev=0") { bearerAuth(d.token) }

suspend fun RelayTestScope.leave(d: RegisterResponse, chatId: String, target: String = accountOf(d)): HttpResponse =
    client.delete("/v1/chats/$chatId/members/$target") { bearerAuth(d.token) }

suspend fun RelayTestScope.renameChat(d: RegisterResponse, chatId: String, name: String): HttpResponse =
    client.patch("/v1/chats/$chatId") { bearerAuth(d.token); contentType(ContentType.Application.Json); setBody(RenameChatRequest(name)) }
