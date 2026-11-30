package app.mjolnir.server

import app.mjolnir.protocol.*
import io.ktor.client.call.body
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlin.test.*

class FriendsTest {
    /** These tests make more accounts than one IP may by default. */
    private val many = RelayLimits(registrationsPerHourPerIp = 100)

    @Test fun requestAcceptDeclineCancel() = relayTest(limits = many) {
        val a = register("Ann"); val b = register("Bo"); val c = register("Cy")
        val sent = friendRequest(a, usernameOf(b))
        assertEquals(HttpStatusCode.Created, sent.status)
        val req = sent.body<FriendsView>().outgoing.single()
        assertEquals(accountOf(a), req.from.accountId)
        assertEquals(accountOf(b), req.to.accountId)
        assertEquals("Bo", req.to.name)
        assertEquals(clock.now, req.atMs)
        assertEquals(listOf(req.id), friendsOf(b).incoming.map { it.id })
        // Asking again while it waits changes nothing.
        val again = friendRequest(a, usernameOf(b))
        assertEquals(HttpStatusCode.OK, again.status)
        assertEquals(listOf(req.id), again.body<FriendsView>().outgoing.map { it.id })
        // Only the recipient answers; only the sender cancels.
        assertError(answerRequest(a, req.id, "accept"), HttpStatusCode.NotFound, "not_found", "sender accepts")
        assertError(answerRequest(c, req.id, "accept"), HttpStatusCode.NotFound, "not_found", "stranger accepts")
        assertError(cancelRequest(b, req.id), HttpStatusCode.NotFound, "not_found", "recipient cancels")
        val accepted = answerRequest(b, req.id, "accept")
        assertEquals(HttpStatusCode.OK, accepted.status)
        val bv = accepted.body<FriendsView>()
        assertEquals(listOf(accountOf(a)), bv.friends.map { it.accountId })
        assertTrue(bv.incoming.isEmpty())
        val av = friendsOf(a)
        assertEquals(listOf(accountOf(b)), av.friends.map { it.accountId })
        assertTrue(av.outgoing.isEmpty())
        assertError(friendRequest(a, usernameOf(b)), HttpStatusCode.Conflict, "already_friends")
        assertError(friendRequest(b, usernameOf(a)), HttpStatusCode.Conflict, "already_friends")
        assertError(answerRequest(b, req.id, "accept"), HttpStatusCode.NotFound, "not_found", "accepted twice")

        // Decline.
        val toC = friendRequest(a, usernameOf(c)).body<FriendsView>().outgoing.single().id
        assertEquals(HttpStatusCode.OK, answerRequest(c, toC, "decline").status)
        assertTrue(friendsOf(a).outgoing.isEmpty())
        assertTrue(friendsOf(c).incoming.isEmpty())
        assertTrue(friendsOf(c).friends.isEmpty())

        // Cancel.
        val again2 = friendRequest(a, usernameOf(c)).body<FriendsView>().outgoing.single().id
        assertEquals(HttpStatusCode.OK, cancelRequest(a, again2).status)
        assertTrue(friendsOf(c).incoming.isEmpty())
        assertTrue(friendsOf(a).outgoing.isEmpty())
        assertError(answerRequest(c, again2, "accept"), HttpStatusCode.NotFound, "not_found", "cancelled")
    }

    @Test fun crossRequestAutoAccepts() = relayTest(limits = many) {
        val a = register("Ann"); val b = register("Bo")
        assertEquals(HttpStatusCode.Created, friendRequest(a, usernameOf(b)).status)
        val r = friendRequest(b, usernameOf(a))
        assertEquals(HttpStatusCode.OK, r.status)
        val bv = r.body<FriendsView>()
        assertEquals(listOf(accountOf(a)), bv.friends.map { it.accountId })
        assertTrue(bv.incoming.isEmpty() && bv.outgoing.isEmpty())
        val av = friendsOf(a)
        assertEquals(listOf(accountOf(b)), av.friends.map { it.accountId })
        assertTrue(av.incoming.isEmpty() && av.outgoing.isEmpty())
    }

    @Test fun blockIsIndistinguishable() = relayTest(limits = many) {
        val a = register("Ann"); val b = register("Bo"); val full = register("Full")
        repeat(Limits.MAX_FRIENDS) { store.addFriendship(accountOf(full), "ghost-$it", clock.now) }
        assertEquals(HttpStatusCode.OK, block(b, accountOf(a)).status)

        val blocked = friendRequest(a, usernameOf(b))
        val unknown = friendRequest(a, "nobody")
        val self = friendRequest(a, usernameOf(a))
        val atLimit = friendRequest(a, usernameOf(full))
        for ((what, r) in listOf("blocked" to blocked, "unknown" to unknown, "self" to self, "full" to atLimit)) {
            assertEquals(HttpStatusCode.NotFound, r.status, what)
        }
        val body = unknown.bodyAsText()
        assertEquals("no_such_user", MjolnirJson.decodeFromString(ErrorResponse.serializer(), body).error)
        assertEquals(body, blocked.bodyAsText())
        assertEquals(body, self.bodyAsText())
        assertEquals(body, atLimit.bodyAsText())
        assertEquals(blocked.headers["Content-Type"], unknown.headers["Content-Type"])
        // Nothing is stored: the blocker never sees it, and the blocked has no pending request.
        assertTrue(friendsOf(b).incoming.isEmpty())
        assertEquals(listOf(accountOf(a)), friendsOf(b).blocked.map { it.accountId })
        assertTrue(friendsOf(a).outgoing.isEmpty())
        assertTrue(friendsOf(a).blocked.isEmpty())

        // Block removes the friendship and pending requests both ways.
        val c = register("Cy"); val d = register("Di"); val e = register("Ed")
        befriend(b, c)
        friendRequest(d, usernameOf(b))
        friendRequest(b, usernameOf(e))
        listOf(c, d, e).forEach { assertEquals(HttpStatusCode.OK, block(b, accountOf(it)).status) }
        val bv = friendsOf(b)
        assertTrue(bv.friends.isEmpty() && bv.incoming.isEmpty() && bv.outgoing.isEmpty())
        assertEquals(setOf(a, c, d, e).map { accountOf(it) }.toSet(), bv.blocked.mapNotNull { it.accountId }.toSet())
        assertTrue(friendsOf(c).friends.isEmpty())
        assertTrue(friendsOf(d).outgoing.isEmpty())
        assertTrue(friendsOf(e).incoming.isEmpty())
        // Blocking someone who blocked you back is fine; a block never shows to the blocked person.
        assertTrue(friendsOf(c).blocked.isEmpty())

        // The blocked person can't send in the DM, with the same code as a non-friend; nor can the blocker.
        val f = register("Fay")
        befriend(b, f)
        val dm = dmWith(f, b)
        assertEquals(HttpStatusCode.Created, postIn(f, dm.id, "hi").status)
        block(b, accountOf(f))
        assertError(postIn(f, dm.id, "still there?"), HttpStatusCode.Forbidden, "not_friends", "blocked sends")
        assertError(postIn(b, dm.id, "no"), HttpStatusCode.Forbidden, "not_friends", "blocker sends")
        assertError(openDm(f, accountOf(b)), HttpStatusCode.Forbidden, "not_friends", "blocked opens")
        // Hidden from the blocker's list; the blocked one still reads it.
        assertTrue(dmsOf(b).none { it.id == dm.id })
        assertTrue(dmsOf(f).any { it.id == dm.id })
        assertEquals(HttpStatusCode.OK, syncIn(f, dm.id).status)

        // A block of someone with no tie to the blocker tells them nothing.
        val g = register("Gus")
        withEvents(g) {
            assertEquals(HttpStatusCode.OK, block(b, accountOf(g)).status)
            assertNull(nextOrNull(300))
        }

        // Unblock: they may ask again, and the DM shows again.
        assertEquals(HttpStatusCode.OK, unblock(b, accountOf(a)).status)
        assertTrue(friendsOf(b).blocked.none { it.accountId == accountOf(a) })
        assertEquals(HttpStatusCode.Created, friendRequest(a, usernameOf(b)).status)
        unblock(b, accountOf(f))
        assertTrue(dmsOf(b).any { it.id == dm.id })
        assertError(block(b, accountOf(b)), HttpStatusCode.NotFound, "no_such_user", "block self")
        assertError(block(b, "nobody-id"), HttpStatusCode.NotFound, "no_such_user", "block unknown")
    }

    @Test fun limits() = relayTest(limits = many.copy(friendRequestsPerHourPerPerson = 10_000)) {
        val a = register("Ann"); val b = register("Bo"); val c = register("Cy")
        // 100 pending outgoing requests.
        repeat(Limits.MAX_OUTGOING_FRIEND_REQUESTS) { store.createFriendRequest(accountOf(a), "ghost-$it", clock.now) }
        assertError(friendRequest(a, usernameOf(b)), HttpStatusCode.Conflict, "too_many_requests")
        // 500 friends: the requester is told; a full target reads as no such user.
        repeat(Limits.MAX_FRIENDS) { store.addFriendship(accountOf(c), "pal-$it", clock.now) }
        assertError(friendRequest(c, usernameOf(b)), HttpStatusCode.Conflict, "too_many_friends")
        assertError(friendRequest(b, usernameOf(c)), HttpStatusCode.NotFound, "no_such_user")
        // A request that waited while the recipient filled up can't be accepted.
        val d = register("Di")
        val pending = friendRequest(d, usernameOf(b)).body<FriendsView>().outgoing.single().id
        repeat(Limits.MAX_FRIENDS) { store.addFriendship(accountOf(b), "mate-$it", clock.now) }
        assertError(answerRequest(b, pending, "accept"), HttpStatusCode.Conflict, "too_many_friends")
    }

    @Test fun requestsAreRateLimited() = relayTest(limits = many) {
        val a = register("Ann")
        repeat(Limits.FRIEND_REQUESTS_PER_HOUR) { assertEquals(HttpStatusCode.NotFound, friendRequest(a, "nobody$it").status) }
        assertError(friendRequest(a, "nobody"), HttpStatusCode.TooManyRequests, "rate_limited")
        // Per person: someone else is not affected.
        val b = register("Bo")
        assertEquals(HttpStatusCode.NotFound, friendRequest(b, "nobody").status)
    }

    @Test fun unfriendBothSides() = relayTest(limits = many) {
        val a = register("Ann"); val b = register("Bo")
        befriend(a, b)
        val r = unfriend(a, accountOf(b))
        assertEquals(HttpStatusCode.OK, r.status)
        assertTrue(r.body<FriendsView>().friends.isEmpty())
        assertTrue(friendsOf(b).friends.isEmpty())
        assertError(unfriend(b, accountOf(a)), HttpStatusCode.NotFound, "not_found")
        // Friends again later.
        befriend(b, a)
        assertEquals(listOf(accountOf(b)), friendsOf(a).friends.map { it.accountId })
    }

    @Test fun friendsCarryPresence() = relayTest(limits = many) {
        val a = register("Ann"); val b = register("Bo")
        befriend(a, b)
        assertFalse(friendsOf(a).friends.single().online)
        withEvents(b) {
            val friend = friendsOf(a).friends.single()
            assertTrue(friend.online)
            assertEquals("Bo", friend.name)
            assertEquals(usernameOf(b), friend.username)
        }
        // Friends hear each other's presence, as co-members do.
        withEvents(a, presence = true) {
            val ea = this
            val bDevice = secondDevice(b)
            withEvents(bDevice) {
                assertEquals(RelayEvent.PresenceChanged(accountOf(b), true), ea.next())
            }
            // ...and a stranger does not.
            val c = register("Cy")
            withEvents(c) { assertNull(ea.nextOrNull(300)) }
        }
    }

    @Test fun eventsToAllDevices() = relayTest(limits = many) {
        val a = register("Ann"); val b = register("Bo")
        val a2 = secondDevice(a); val b2 = secondDevice(b)
        val c = register("Cy")
        withEvents(a) { val ea = this
            withEvents(a2) { val ea2 = this
                withEvents(b) { val eb = this
                    withEvents(b2) { val eb2 = this
                        withEvents(c) { val ec = this
                            val all = listOf(ea, ea2, eb, eb2)
                            suspend fun expectAll(what: String) = all.forEach { assertEquals(RelayEvent.FriendsChanged, it.next(), what) }
                            val id = friendRequest(a, usernameOf(b)).body<FriendsView>().outgoing.single().id
                            expectAll("request")
                            answerRequest(b, id, "accept"); expectAll("accept")
                            unfriend(b, accountOf(a)); expectAll("unfriend")
                            val id2 = friendRequest(b, usernameOf(a)).body<FriendsView>().outgoing.single().id
                            expectAll("request 2")
                            answerRequest(a, id2, "decline"); expectAll("decline")
                            val id3 = friendRequest(b, usernameOf(a)).body<FriendsView>().outgoing.single().id
                            expectAll("request 3")
                            cancelRequest(b, id3); expectAll("cancel")
                            befriend(a, b); expectAll("befriend: request"); expectAll("befriend: accept")
                            block(a, accountOf(b)); expectAll("block")
                            // Unblocking changes only the blocker's view.
                            unblock(a, accountOf(b))
                            assertEquals(RelayEvent.FriendsChanged, ea.next())
                            assertEquals(RelayEvent.FriendsChanged, ea2.next())
                            assertNull(eb.nextOrNull(200))
                            assertNull(eb2.nextOrNull(200))
                            assertNull(ec.nextOrNull(200))
                        }
                    }
                }
            }
        }
    }
}
