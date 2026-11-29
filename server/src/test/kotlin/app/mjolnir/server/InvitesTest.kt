package app.mjolnir.server

import app.mjolnir.protocol.*
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.*

private const val MINUTE = 60_000L

/** Invite links: who may make, list and revoke them, joining by code or link, their limits, and the join page. */
class InvitesTest {
    private suspend fun RelayTestScope.invites(d: RegisterResponse, spaceId: String): List<Invite> {
        val r = client.get("/v1/spaces/$spaceId/invites") { bearerAuth(d.token) }
        check(r.status == HttpStatusCode.OK) { "list ${r.status}" }
        return r.body()
    }

    private suspend fun RelayTestScope.revoke(d: RegisterResponse, code: String) = jsonCall(d, "DELETE", "/v1/invites/$code")

    private fun body(expires: String = "10080", maxUses: String = "null") = """{"expiresInMinutes":$expires,"maxUses":$maxUses}"""

    private fun RelayTestScope.memberIds(spaceId: String) = store.members(spaceId).map { it.id }.toSet()

    @Test fun createDefaultsSevenDaysUnlimited() = relayTest {
        val admin = register("Admin", DeviceKind.PC)
        val sid = spaceOf(admin)
        for (b in listOf(null, "{}")) {
            val inv = newInvite(admin, sid, b)
            assertEquals(8, inv.code.length); assertTrue(inv.code.all { it in InviteCode.ALPHABET }, inv.code)
            assertEquals(sid, inv.spaceId)
            assertEquals(accountOf(admin), inv.createdBy.deviceId); assertEquals("Admin", inv.createdBy.name)
            assertEquals(0, inv.uses); assertNull(inv.maxUses)
            assertEquals(clock.now + 10_080 * MINUTE, inv.expiresAtMs); assertEquals(clock.now, inv.createdAtMs)
        }
        // The old join codes are not made any more.
        assertEquals(0, store.rowCount("pairings"))
    }

    @Test fun onlyAllowedValues() = relayTest {
        val admin = register("Admin", DeviceKind.PC)
        val sid = spaceOf(admin)
        for (m in listOf(30, 60, 360, 1440, 10080)) {
            assertEquals(clock.now + m * MINUTE, newInvite(admin, sid, body(expires = "$m")).expiresAtMs)
        }
        assertNull(newInvite(admin, sid, body(expires = "null")).expiresAtMs)
        for (u in listOf(1, 5, 10, 25, 100)) assertEquals(u, newInvite(admin, sid, body(maxUses = "$u")).maxUses)
        assertNull(newInvite(admin, sid, body(maxUses = "null")).maxUses)
        for (m in listOf(0, 45, 20160, -1)) assertError(createInvite(admin, sid, body(expires = "$m")), HttpStatusCode.BadRequest, "invalid_expiry", "$m")
        for (u in listOf(0, 2, 1000, -5)) assertError(createInvite(admin, sid, body(maxUses = "$u")), HttpStatusCode.BadRequest, "invalid_max_uses", "$u")
    }

    @Test fun everyoneCanCreateUntilAdminRemovesPermission() = relayTest {
        val admin = register("Admin", DeviceKind.PC); val m = register("M"); val out = register("Out")
        val sid = spaceOf(admin, m)
        assertEquals(accountOf(m), newInvite(m, sid).createdBy.deviceId)
        assertError(createInvite(out, sid), HttpStatusCode.NotFound, "not_found", "non-member")
        val everyone = spaceAs(admin, sid).roles.single { it.builtIn == "everyone" }
        val r = jsonCall(admin, "PATCH", "/v1/spaces/$sid/roles/${everyone.id}", """{"permissions":[]}""")
        assertEquals(HttpStatusCode.OK, r.status)
        assertError(createInvite(m, sid), HttpStatusCode.Forbidden, "missing_permission", "after removal")
        assertFalse(Permission.CREATE_INVITES in spaceAs(m, sid).myPermissions)
        // The admin always may, and so may anyone given a role with it.
        newInvite(admin, sid)
        val inviters = newRole(admin, sid, "Inviters", Permission.CREATE_INVITES)
        grant(admin, sid, m, inviters.id)
        newInvite(m, sid)
    }

    @Test fun joinByCodeAndByLink() = relayTest {
        val admin = register("Admin", DeviceKind.PC); val a = register("A"); val b = register("B"); val c = register("C")
        val sid = spaceOf(admin)
        val inv = newInvite(admin, sid)
        withEvents(admin) {
            val r = joinInvite(a, inv.code.lowercase().chunked(4).joinToString("-"))
            assertEquals(HttpStatusCode.OK, r.status)
            val space = r.body<Space>()
            assertEquals(sid, space.id); assertEquals("Friends", space.name)
            assertEquals(setOf(accountOf(admin), accountOf(a)), space.members.map { it.deviceId }.toSet())
            assertEquals(RelayEvent.SpaceChanged(sid), next())
            assertIs<RelayEvent.ChatChanged>(next()) // the joiner's entry in #general
        }
        assertEquals(HttpStatusCode.OK, joinInvite(b, "https://relay.example.com/i/${inv.code}").status)
        assertEquals(HttpStatusCode.OK, joinInvite(c, "relay.example.com/i/${inv.code.lowercase()}/").status)
        assertEquals(setOf(accountOf(admin), accountOf(a), accountOf(b), accountOf(c)), memberIds(sid))
        assertEquals(3, invites(admin, sid).single().uses)
        // The joiner is in #general like anyone added before.
        assertTrue(chatsAs(c, sid).any { it.name == "general" })
        // Neither a code that is no code nor an unknown one.
        assertError(joinInvite(c, "not a code"), HttpStatusCode.NotFound, "not_found", "garbage")
        assertError(joinInvite(c, "ZZZZZZZZ"), HttpStatusCode.NotFound, "not_found", "unknown")
        // A guest never joins a space.
        val (_, guest) = guestOf(admin)
        assertEquals(HttpStatusCode.Forbidden, joinInvite(guest, inv.code).status)
    }

    @Test fun expiredUsedUpRevokedGive410() = relayTest {
        val admin = register("Admin", DeviceKind.PC); val a = register("A"); val b = register("B")
        val sid = spaceOf(admin)
        val short = newInvite(admin, sid, body(expires = "30"))
        val once = newInvite(admin, sid, body(maxUses = "1"))
        val revoked = newInvite(admin, sid)
        val forever = newInvite(admin, sid, body(expires = "null"))
        assertEquals(HttpStatusCode.OK, joinInvite(a, once.code).status)
        assertError(joinInvite(b, once.code), HttpStatusCode.Gone, "invite_expired", "used up")
        assertEquals(HttpStatusCode.NoContent, revoke(admin, revoked.code).status)
        assertError(joinInvite(b, revoked.code), HttpStatusCode.Gone, "invite_expired", "revoked")
        clock.now += 30 * MINUTE + 1
        assertError(joinInvite(b, short.code), HttpStatusCode.Gone, "invite_expired", "expired")
        clock.now += 365L * 24 * 60 * MINUTE
        assertEquals(HttpStatusCode.OK, joinInvite(b, forever.code).status)
        // An inviter who left takes their invites with them.
        val m = register("M"); val late = register("Late")
        store.addMember(sid, accountOf(m), clock.now)
        val mine = newInvite(m, sid)
        assertEquals(HttpStatusCode.NoContent, kick(m, sid, accountOf(m)).status)
        assertError(joinInvite(late, mine.code), HttpStatusCode.Gone, "invite_expired", "inviter left")
        assertEquals(HttpStatusCode.OK, joinInvite(m, newInvite(admin, sid).code).status) // back again
        assertError(joinInvite(late, mine.code), HttpStatusCode.Gone, "invite_expired", "inviter came back")
        // A deleted space's invites are gone.
        val gone = newInvite(admin, sid)
        assertEquals(HttpStatusCode.NoContent, jsonCall(admin, "DELETE", "/v1/spaces/$sid").status)
        assertEquals(HttpStatusCode.NotFound, joinInvite(late, gone.code).status)
    }

    /** Review Focus 4: two people on the last use at once; exactly one gets in. */
    @Test fun lastUseRaceAdmitsOne() = relayTest(limits = RelayLimits(signInsPer15MinPerIp = 1_000, registrationsPerHourPerIp = 1_000)) {
        val admin = register("Admin", DeviceKind.PC)
        val sid = spaceOf(admin)
        repeat(5) { round ->
            val inv = newInvite(admin, sid, body(maxUses = "1"))
            val a = register("A$round"); val b = register("B$round")
            val results = coroutineScope {
                listOf(a, b).mapIndexed { i, d -> async { joinInvite(d, inv.code, ip = "10.0.$round.$i") } }.awaitAll()
            }
            val statuses = results.map { it.status }
            assertEquals(1, statuses.count { it == HttpStatusCode.OK }, "round $round: $statuses")
            val loser = results.single { it.status != HttpStatusCode.OK }
            assertError(loser, HttpStatusCode.Gone, "invite_expired", "round $round")
            assertEquals(1, memberIds(sid).count { it == accountOf(a) || it == accountOf(b) }, "round $round")
        }
        // And straight at the store, from many threads: the counter never passes max_uses.
        val inv = newInvite(admin, sid, body(maxUses = "5"))
        val people = (0 until 16).map { register("P$it") }
        val pool = Executors.newFixedThreadPool(16)
        val start = CountDownLatch(1)
        val outcomes = people.map { p ->
            pool.submit<Store.InviteJoin> { start.await(); store.joinSpaceInvite(inv.code, accountOf(p), clock.now, 50, 50) }
        }
        start.countDown()
        val joined = outcomes.map { it.get() }
        pool.shutdown()
        assertEquals(5, joined.count { it is Store.InviteJoin.Joined })
        assertEquals(11, joined.count { it == Store.InviteJoin.Expired })
        assertEquals(5, store.spaceInvite(inv.code)!!.uses)
    }

    @Test fun memberJoiningAgainIsOk() = relayTest {
        val admin = register("Admin", DeviceKind.PC); val a = register("A")
        val sid = spaceOf(admin)
        val inv = newInvite(admin, sid, body(maxUses = "5"))
        assertEquals(HttpStatusCode.OK, joinInvite(a, inv.code).status)
        withEvents(admin) {
            val again = joinInvite(a, inv.code)
            assertEquals(HttpStatusCode.OK, again.status); assertEquals(sid, again.body<Space>().id)
            // The admin with their own invite, too.
            assertEquals(HttpStatusCode.OK, joinInvite(admin, inv.code).status)
            assertNull(nextOrNull(300), "no events for a member joining again")
        }
        assertEquals(1, invites(admin, sid).single().uses)
        // Even once the invite is used up or revoked, a member is told they are in.
        assertEquals(HttpStatusCode.NoContent, revoke(admin, inv.code).status)
        assertEquals(HttpStatusCode.OK, joinInvite(a, inv.code).status)
    }

    @Test fun listVisibility() = relayTest {
        val admin = register("Admin", DeviceKind.PC); val a = register("A"); val b = register("B"); val mod = register("Mod"); val out = register("Out")
        val sid = spaceOf(admin, a, b, mod)
        val ia = newInvite(a, sid); val ib = newInvite(b, sid); val iadmin = newInvite(admin, sid)
        newInvite(a, sid, body(expires = "30")).also { clock.now += 31 * MINUTE } // expired: listed to nobody
        assertEquals(setOf(ia.code, ib.code, iadmin.code), invites(admin, sid).map { it.code }.toSet())
        assertEquals(listOf(ia.code), invites(a, sid).map { it.code })
        assertEquals(listOf(ib.code), invites(b, sid).map { it.code })
        assertEquals(emptyList(), invites(mod, sid))
        val mods = newRole(admin, sid, "Mods", Permission.MANAGE_CHANNELS)
        grant(admin, sid, mod, mods.id)
        assertEquals(setOf(ia.code, ib.code, iadmin.code), invites(mod, sid).map { it.code }.toSet())
        assertError(client.get("/v1/spaces/$sid/invites") { bearerAuth(out.token) }, HttpStatusCode.NotFound, "not_found", "non-member")
        // Newest first, with the creator as a person.
        val listed = invites(admin, sid)
        assertEquals(listed.sortedByDescending { it.createdAtMs }, listed)
        assertEquals(accountOf(a), listed.single { it.code == ia.code }.createdBy.deviceId)
    }

    @Test fun revokeRules() = relayTest {
        val admin = register("Admin", DeviceKind.PC); val a = register("A"); val b = register("B"); val mod = register("Mod"); val out = register("Out")
        val sid = spaceOf(admin, a, b, mod)
        val mods = newRole(admin, sid, "Mods", Permission.MANAGE_CHANNELS)
        grant(admin, sid, mod, mods.id)
        val ia = newInvite(a, sid); val ia2 = newInvite(a, sid); val ib = newInvite(b, sid); val iadmin = newInvite(admin, sid)
        assertError(revoke(b, ia.code), HttpStatusCode.Forbidden, "missing_permission", "someone else's")
        assertError(revoke(out, ia.code), HttpStatusCode.NotFound, "not_found", "non-member")
        assertError(revoke(a, "ZZZZZZZZ"), HttpStatusCode.NotFound, "not_found", "unknown")
        assertEquals(HttpStatusCode.NoContent, revoke(a, ia.code).status)      // the creator
        assertEquals(HttpStatusCode.NoContent, revoke(a, ia.code).status)      // again: still gone
        assertEquals(HttpStatusCode.NoContent, revoke(mod, ib.code).status)    // Manage channels
        assertEquals(HttpStatusCode.NoContent, revoke(mod, iadmin.code).status)
        assertEquals(HttpStatusCode.NoContent, revoke(admin, ia2.code).status) // the admin
        assertEquals(emptyList(), invites(admin, sid))
    }

    @Test fun limits() = relayTest {
        val admin = register("Admin", DeviceKind.PC); val m = register("M")
        val sid = spaceOf(admin, m)
        // Creating: 20 an hour per person.
        repeat(20) { assertEquals(HttpStatusCode.Created, createInvite(m, sid).status, "invite ${it + 1}") }
        assertError(createInvite(m, sid), HttpStatusCode.TooManyRequests, "rate_limited", "21st in an hour")
        // At most 50 active per space; revoked, expired and used-up ones don't count.
        repeat(29) { store.createSpaceInvite(sid, accountOf(admin), clock.now, null, null) }
        store.createSpaceInvite(sid, accountOf(admin), clock.now, clock.now + MINUTE, null).also { clock.now += 2 * MINUTE }
        val used = store.createSpaceInvite(sid, accountOf(admin), clock.now, null, 1)
        assertEquals(HttpStatusCode.OK, joinInvite(register("J"), used.code).status)
        val last = newInvite(admin, sid) // the 50th active
        assertError(createInvite(admin, sid), HttpStatusCode.Conflict, "too_many_invites", "51st")
        assertEquals(HttpStatusCode.NoContent, revoke(admin, last.code).status)
        assertEquals(HttpStatusCode.Created, createInvite(admin, sid).status)
        // Joining: 20 attempts per IP per 15 minutes, whatever their outcome.
        val j = register("Joiner")
        repeat(20) { assertEquals(HttpStatusCode.NotFound, joinInvite(j, "ZZZZZZZZ", ip = "9.9.9.9").status, "attempt ${it + 1}") }
        assertError(joinInvite(j, "ZZZZZZZZ", ip = "9.9.9.9"), HttpStatusCode.TooManyRequests, "rate_limited", "21st attempt")
        assertEquals(HttpStatusCode.NotFound, joinInvite(j, "ZZZZZZZZ", ip = "9.9.9.8").status)
    }

    @Test fun deadInvitesArePurgedAfterThirtyDays() = relayTest {
        val admin = register("Admin", DeviceKind.PC)
        val sid = spaceOf(admin)
        val revoked = newInvite(admin, sid, body(expires = "null")).also { revoke(admin, it.code) }
        val short = newInvite(admin, sid, body(expires = "30"))
        val forever = newInvite(admin, sid, body(expires = "null"))
        clock.now += 30L * 24 * 60 * MINUTE - 1
        purge(deps)
        assertEquals(3, store.rowCount("space_invites")) // still answering "expired"
        clock.now += 31 * MINUTE
        purge(deps)
        assertNull(store.spaceInvite(revoked.code)); assertNull(store.spaceInvite(short.code))
        assertNotNull(store.spaceInvite(forever.code))
    }

    @Test fun oldSpaceInviteCodesRetired() = relayTest {
        val admin = register("Admin", DeviceKind.PC); val a = register("A"); val b = register("B")
        val sid = spaceOf(admin)
        // A join code left from before servers, and one already claimed.
        val pending = store.createPairing(accountOf(admin), "ABC234", clock.now, CodeKind.SPACE_INVITE, sid)
        val claimed = store.createPairing(accountOf(admin), "XYZ789", clock.now, CodeKind.SPACE_INVITE, sid + "x")
        store.claimPairing(claimed.code, accountOf(b), clock.now)
        for (expect in CodeKind.entries) {
            val r = client.post("/v1/pairings/claim") {
                bearerAuth(a.token); contentType(ContentType.Application.Json); setBody(ClaimRequest(pending.code, expect))
            }
            assertError(r, HttpStatusCode.Gone, "invite_expired", "claim $expect")
        }
        assertError(jsonCall(admin, "POST", "/v1/pairings/${claimed.id}/accept"), HttpStatusCode.Gone, "invite_expired", "accept")
        assertEquals(setOf(accountOf(admin)), memberIds(sid))
        // The route that made them now makes invite links.
        assertEquals(8, newInvite(admin, sid).code.length)
        assertEquals(2, store.rowCount("pairings"))
    }

    @Test fun invitePageShowsNameOnlyAndIsHeaderExempt() = relayTest {
        val admin = register("Admin Person", DeviceKind.PC); val m = register("Member Person")
        val s = store.createSpace(accountOf(admin), "Tom & <Jerry>", clock.now)
        store.addMember(s.id, accountOf(m), clock.now)
        val inv = newInvite(admin, s.id)
        for (path in listOf("/i/${inv.code}", "/i/${inv.code.lowercase()}")) {
            val r = rawClient.get(path) // no protocol header: a browser
            assertEquals(HttpStatusCode.OK, r.status, path)
            assertEquals(ContentType.Text.Html, r.headers[HttpHeaders.ContentType]?.let { ContentType.parse(it).withoutParameters() })
            val html = r.bodyAsText()
            assertTrue("<title>Join Tom &amp; &lt;Jerry&gt; in Mjolnir</title>" in html, html)
            assertTrue(inv.code in html)
            assertTrue("Open Mjolnir and paste this link or code into Join a server." in html)
            assertTrue("/guest/app.css" in html, "styled like the guest page")
            for (secret in listOf("Admin Person", "Member Person", "<Jerry>", accountOf(admin), s.id)) assertFalse(secret in html, secret)
            assertEquals(GUEST_CSP, r.headers["Content-Security-Policy"])
            assertEquals("no-referrer", r.headers["Referrer-Policy"])
            assertEquals("no-store", r.headers[HttpHeaders.CacheControl])
        }
        // Unknown, revoked and expired codes all get the same page, with no name.
        val revoked = newInvite(admin, s.id).also { assertEquals(HttpStatusCode.NoContent, jsonCall(admin, "DELETE", "/v1/invites/${it.code}").status) }
        val short = newInvite(admin, s.id, body(expires = "30")).also { clock.now += 31 * MINUTE }
        for (code in listOf("ZZZZZZZZ", "nonsense", revoked.code, short.code)) {
            val r = rawClient.get("/i/$code")
            assertEquals(HttpStatusCode.OK, r.status, code)
            val html = r.bodyAsText()
            assertTrue("This invite has expired" in html, code)
            assertFalse("Jerry" in html, code)
        }
    }
}
