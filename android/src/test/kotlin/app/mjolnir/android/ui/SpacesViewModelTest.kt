package app.mjolnir.android.ui

import androidx.lifecycle.SavedStateHandle
import app.mjolnir.android.MainDispatcherRule
import app.mjolnir.client.FakeRelayApi
import app.mjolnir.client.JsonFileStore
import app.mjolnir.client.Nicknames
import app.mjolnir.client.canTakeOver
import app.mjolnir.client.RelayErrorKind
import app.mjolnir.client.RelayException
import app.mjolnir.protocol.ClaimResponse
import app.mjolnir.protocol.CodeKind
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.PairingCodeResponse
import app.mjolnir.protocol.PairingState
import app.mjolnir.protocol.PairingStatus
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.Space
import app.mjolnir.protocol.SpaceRef
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class SpacesViewModelTest {
    @get:Rule val main = MainDispatcherRule()
    @get:Rule val tmp = TemporaryFolder()

    private val api = FakeRelayApi()
    private val admin = Peer("adm", "Fred's PC", DeviceKind.PC)
    private val now = 1_700_000_000_000L
    private lateinit var nicknames: Nicknames
    private var affected = 0
    private var unauthorized = 0

    @Before fun setUp() {
        nicknames = Nicknames(JsonFileStore(File(tmp.root, "nicknames.json"), MapSerializer(String.serializer(), String.serializer())) { emptyMap() })
    }

    private fun newVm(handle: SavedStateHandle = SavedStateHandle()) =
        SpacesViewModel(api, nicknames, handle, clock = { now }, onPeersAffected = { affected++ }, onUnauthorized = { unauthorized++ })

    private fun kotlinx.coroutines.test.TestScope.vmWithSpace(): Pair<SpacesViewModel, String> {
        val vm = newVm()
        vm.create("Friends"); runCurrent()
        return vm to vm.state.value.spaces.single().id
    }

    @Test fun membersCarryPresence() = runTest {
        val tracker = app.mjolnir.client.PresenceTracker()
        val b = Peer("b", "B's phone", DeviceKind.PHONE)
        api.asMemberOf("s1", admin, name = "Friends")
        api.addMember("s1", b)
        val vm = SpacesViewModel(api, nicknames, SavedStateHandle(), clock = { now }, presence = tracker.presence, onSpacesLoaded = tracker::seed)
        vm.refresh(); runCurrent()
        assertEquals(false, vm.state.value.presence["b"]?.online)
        tracker.onEvent(RelayEvent.PresenceChanged("b", true)); runCurrent()
        assertEquals(true, vm.state.value.presence["b"]?.online)
    }

    @Test fun createRefreshesList() = runTest {
        val vm = newVm()
        vm.create("Friends"); advanceUntilIdle()
        assertEquals(listOf("Friends"), vm.state.value.spaces.map { it.name })
    }

    @Test fun inviteShowsCodeThenFreshCodeAfterReject() = runTest {
        val (vm, id) = vmWithSpace()
        vm.invite(id); runCurrent()
        assertEquals(InviteUi(id, "ABC123", now + Limits.PAIRING_TTL_MS), vm.state.value.invite)
        assertEquals(listOf(id), api.joinCodeSpaces, "the old code comes from the call that reads either reply shape")

        val joiner = Peer("zed", "Zed's phone", DeviceKind.PHONE)
        api.events.emit(RelayEvent.PairRequested("p1", joiner, SpaceRef(id, "Friends"))); runCurrent()
        assertEquals(JoinRequest("p1", joiner, id, "Friends"), vm.state.value.request)

        api.pairingCodeResult = PairingCodeResponse("XYZ789", Long.MAX_VALUE)
        vm.answerRequest(accept = false); runCurrent()
        assertEquals(listOf("p1"), api.rejected)
        assertNull(vm.state.value.request)
        assertEquals("XYZ789", vm.state.value.invite?.code)

        api.events.emit(RelayEvent.PairRequested("p2", joiner, SpaceRef(id, "Friends"))); runCurrent()
        vm.answerRequest(accept = true); runCurrent() // the code was used up by the accepted joiner
        assertEquals(listOf("p2"), api.accepted)
        assertNull(vm.state.value.invite)
        assertNull(vm.state.value.request)
    }

    @Test fun failedAcceptShowsFreshCodeAndANotice() = runTest {
        val (vm, id) = vmWithSpace()
        vm.invite(id); runCurrent()
        api.events.emit(RelayEvent.PairRequested("p1", Peer("zed", "Zed", DeviceKind.PHONE), SpaceRef(id, "Friends"))); runCurrent()
        api.failAllWith = RelayException(RelayErrorKind.NETWORK, "offline")
        vm.answerRequest(accept = true); runCurrent()
        assertEquals("Can't reach the relay. Check your connection.", vm.state.value.notice)
        assertNull(vm.state.value.request)
    }

    @Test fun requestsForOtherSpacesOrPairingsAreIgnored() = runTest {
        val (vm, id) = vmWithSpace()
        vm.invite(id); runCurrent()
        val zed = Peer("zed", "Zed", DeviceKind.PHONE)
        api.events.emit(RelayEvent.PairRequested("p1", zed)); runCurrent()
        api.events.emit(RelayEvent.PairRequested("p2", zed, SpaceRef("other", "Other"))); runCurrent()
        assertNull(vm.state.value.request)
    }

    @Test fun joinSuccessShowsJoined() = runTest {
        api.onClaim = { ClaimResponse("p1", admin, CodeKind.SPACE_INVITE, SpaceRef("s1", "Friends")) }
        api.statuses += PairingStatus(PairingState.ACCEPTED, admin, SpaceRef("s1", "Friends"))
        val vm = newVm()
        vm.join("abc-234"); advanceUntilIdle()
        assertEquals(JoinUi.Joined("Friends"), vm.state.value.join)
        assertEquals(listOf(CodeKind.SPACE_INVITE), api.claimExpects)
        assertTrue(affected >= 1)
    }

    @Test fun joinShowsWaitingForTheAdmin() = runTest {
        api.onClaim = { ClaimResponse("p1", admin, CodeKind.SPACE_INVITE, SpaceRef("s1", "Friends")) }
        val vm = newVm()
        vm.join("abc-234"); runCurrent()
        assertEquals(JoinUi.Waiting("Fred's PC"), vm.state.value.join)
    }

    @Test fun joinWrongKindShowsCopy() = runTest {
        api.onClaim = { throw RelayException(RelayErrorKind.INVALID, "wrong_kind_pairing") }
        val vm = newVm()
        vm.join("abc-234"); advanceUntilIdle()
        assertEquals(JoinUi.Failed("That's a pairing code. Use Pair a device."), vm.state.value.join)
    }

    @Test fun joinAlreadyMemberNamesTheSpace() = runTest {
        api.onClaim = { throw RelayException(RelayErrorKind.ALREADY_SENT, "already_member", detail = "Friends") }
        val vm = newVm()
        vm.join("abc-234"); advanceUntilIdle()
        assertEquals(JoinUi.Failed("This device is already in Friends."), vm.state.value.join)
    }

    @Test fun deletedSpaceClearsInvite() = runTest {
        val (vm, id) = vmWithSpace()
        vm.invite(id); runCurrent()
        assertNotNull(vm.state.value.invite)
        api.spaceList.clear()
        vm.onSpaceDeleted(SpaceRef(id, "Friends")); runCurrent()
        assertNull(vm.state.value.invite)
        assertTrue(vm.state.value.spaces.isEmpty())

        // an invite for a space that a refresh no longer lists goes too
        api.createSpace("Other"); vm.refresh(); runCurrent()
        vm.invite(api.spaceList.single().id); runCurrent()
        assertNotNull(vm.state.value.invite)
        api.spaceList.clear(); vm.refresh(); runCurrent()
        assertNull(vm.state.value.invite)
    }

    @Test fun deletingYourOwnSpaceSaysNothingButAnotherAdminsDeletionDoes() = runTest {
        val (vm, id) = vmWithSpace()
        vm.delete(id); runCurrent()
        assertFalse(vm.onSpaceDeleted(SpaceRef(id, "Friends")))
        assertNull(vm.state.value.notice)
        assertTrue(vm.onSpaceDeleted(SpaceRef("s9", "Book club")))
        runCurrent()
        assertEquals("Book club was deleted.", vm.state.value.notice)
    }

    @Test fun adminActionsUpdateTheListAndNotifyPeers() = runTest {
        val (vm, id) = vmWithSpace()
        vm.rename(id, "Pals"); runCurrent()
        assertEquals("Pals", vm.state.value.spaces.single().name)
        vm.delete(id); runCurrent()
        assertTrue(vm.state.value.spaces.isEmpty())
        assertTrue(affected >= 3)
    }

    @Test fun memberCanLeaveAndTakeOver() = runTest {
        api.asMemberOf("s1", admin, adminSilent = true)
        val vm = newVm()
        vm.refresh(); runCurrent()
        vm.takeOver("s1"); runCurrent()
        assertEquals("dev-1", vm.state.value.spaces.single().adminId)
        api.addMember("s1", Peer("zed", "Zed", DeviceKind.PHONE))
        vm.makeAdmin("s1", "zed"); runCurrent()
        assertEquals("zed", vm.state.value.spaces.single().adminId)
        vm.leave("s1"); runCurrent()
        assertTrue(vm.state.value.spaces.isEmpty())
    }

    @Test fun failureSurfacesAsANotice() = runTest {
        api.failAllWith = RelayException(RelayErrorKind.NETWORK, "offline")
        val vm = newVm()
        vm.create("Friends"); advanceUntilIdle()
        assertEquals("Can't reach the relay. Check your connection.", vm.state.value.notice)
        vm.dismissNotice()
        assertNull(vm.state.value.notice)
    }

    @Test fun unauthorizedIsPassedOn() = runTest {
        api.failAllWith = RelayException(RelayErrorKind.UNAUTHORIZED, "no")
        val vm = newVm()
        vm.create("Friends"); advanceUntilIdle()
        assertEquals(1, unauthorized)
    }

    @Test fun backgroundRefreshFailureIsSilentAndKeepsTheList() = runTest {
        val vm = newVm()
        vm.create("Friends"); advanceUntilIdle()
        api.failAllWith = RelayException(RelayErrorKind.NETWORK, "offline")
        vm.refresh(); advanceUntilIdle()
        assertNull(vm.state.value.notice)
        assertEquals(listOf("Friends"), vm.state.value.spaces.map { it.name })
        api.failAllWith = null
        api.createSpace("Work"); vm.refresh(); advanceUntilIdle()
        assertEquals(listOf("Friends", "Work"), vm.state.value.spaces.map { it.name })
    }

    @Test fun droppedEventStreamWhileAnInviteShowsSaysSo() = runTest {
        val dropping = object : app.mjolnir.client.RelayApi by api {
            override fun events() = kotlinx.coroutines.flow.flow<RelayEvent> { throw RelayException(RelayErrorKind.NETWORK, "dropped") }
        }
        val vm = SpacesViewModel(dropping, nicknames, SavedStateHandle(), clock = { now })
        vm.create("Friends"); runCurrent()
        vm.invite(vm.state.value.spaces.single().id); runCurrent()
        assertEquals("Lost connection to the relay. Get a new code to keep waiting.", vm.state.value.notice)
        assertNotNull(vm.state.value.invite) // the code stays, with its Get a new code action
    }

    @Test fun rotationKeepsInviteCode() = runTest {
        val handle = SavedStateHandle()
        val (first, id) = run { val vm = newVm(handle); vm.create("Friends"); runCurrent(); vm to vm.state.value.spaces.single().id }
        first.invite(id); runCurrent()
        val shown = first.state.value.invite
        assertNotNull(shown)

        val restored = newVm(handle) // the activity was recreated
        assertEquals(shown, restored.state.value.invite)
        runCurrent()
        // it listens again for the joiner
        val zed = Peer("zed", "Zed", DeviceKind.PHONE)
        api.events.emit(RelayEvent.PairRequested("p1", zed, SpaceRef(id, "Friends"))); runCurrent()
        assertEquals("p1", restored.state.value.request?.pairingId)

        restored.dismissInvite(); runCurrent()
        assertNull(newVm(handle).state.value.invite)
    }

    @Test fun anExpiredSavedInviteIsNotRestored() = runTest {
        val handle = SavedStateHandle(mapOf("inviteSpaceId" to "s1", "inviteCode" to "ABC123", "inviteExpiresAt" to now - 1))
        assertNull(newVm(handle).state.value.invite)
    }

    @Test fun confirmationsUseTheDesktopWording() = runTest {
        api.asMemberOf("s1", admin, name = "Friends")
        api.addMember("s1", Peer("zed", "Zed", DeviceKind.PHONE))
        nicknames.set("zed", "Zedd")
        val vm = newVm(); vm.refresh(); runCurrent()
        val space = vm.state.value.spaces.single()
        val zed = space.members.first { it.deviceId == "zed" }

        vm.askLeave(space)
        assertEquals(SpaceConfirm("Leave Friends?", "Leave server", SpaceAction.Leave("s1")), vm.state.value.confirm)
        vm.dismissConfirm(); assertNull(vm.state.value.confirm)
        vm.askDelete(space)
        assertEquals("Delete Friends?", vm.state.value.confirm?.title)
        vm.askRemove(space, zed)
        assertEquals("Remove Zedd from Friends?", vm.state.value.confirm?.title)
        vm.askMakeAdmin(space, zed)
        assertEquals("Make Zedd admin of Friends?", vm.state.value.confirm?.title)
        vm.askTakeOver(space)
        assertEquals(SpaceConfirm("Take over Friends?", "Take over as admin", SpaceAction.TakeOver("s1")), vm.state.value.confirm)
    }

    @Test fun confirmingRunsTheActionAndClosesTheDialog() = runTest {
        val (vm, _) = vmWithSpace()
        vm.askDelete(vm.state.value.spaces.single())
        vm.confirm(); runCurrent()
        assertNull(vm.state.value.confirm)
        assertTrue(vm.state.value.spaces.isEmpty())
    }

    @Test fun nicknameIsPrunedAfterTheRefreshedPeersNoLongerLinkTheDevice() = runTest {
        api.asMemberOf("s1", admin)
        nicknames.set("zed", "Zedd"); nicknames.set("pal", "Pal"); nicknames.set("shared", "Sam")
        api.peers += Peer("pal", "Pal's PC", DeviceKind.PC) // still paired
        api.peers += Peer("shared", "Sam", DeviceKind.PHONE, SpaceRef("s2", "Other space")) // linked through another space
        // "zed" is listed by nobody any more
        val vm = newVm(); vm.refresh(); runCurrent()
        vm.leave("s1"); runCurrent()
        assertEquals(mapOf("pal" to "Pal", "shared" to "Sam"), nicknames.changes.value)
    }

    @Test fun nicknameIsKeptWhileASharedSpaceStillLinksTheDevice() = runTest {
        api.asMemberOf("s1", admin)
        nicknames.set("zed", "Zedd")
        api.peers += Peer("zed", "Zed", DeviceKind.PHONE, SpaceRef("s2", "Other space"))
        val vm = newVm(); vm.refresh(); runCurrent()
        vm.leave("s1"); runCurrent()
        assertEquals(mapOf("zed" to "Zedd"), nicknames.changes.value)
    }

    private fun limited(code: String, on: String) = object : app.mjolnir.client.RelayApi by api {
        override suspend fun createSpace(name: String): Space =
            if (on == "create") throw RelayException(RelayErrorKind.ALREADY_SENT, code) else api.createSpace(name)
        override suspend fun acceptPairing(pairingId: String) =
            if (on == "accept") throw RelayException(RelayErrorKind.ALREADY_SENT, code) else api.acceptPairing(pairingId)
    }

    @Test fun createAtTheSpaceLimitSaysSo() = runTest {
        val vm = SpacesViewModel(limited("space_limit", "create"), nicknames, SavedStateHandle(), clock = { now })
        vm.create("Friends"); runCurrent()
        assertEquals("You're in the most servers allowed (50).", vm.state.value.notice)
    }

    @Test fun acceptAtTheMemberLimitSaysTheSpaceIsFull() = runTest {
        val vm = SpacesViewModel(limited("member_limit", "accept"), nicknames, SavedStateHandle(), clock = { now })
        vm.create("Friends"); runCurrent()
        val id = vm.state.value.spaces.single().id
        vm.invite(id); runCurrent()
        api.events.emit(RelayEvent.PairRequested("p1", Peer("zed", "Zed", DeviceKind.PHONE), SpaceRef(id, "Friends"))); runCurrent()
        vm.answerRequest(accept = true); runCurrent()
        assertEquals("This server is full (50 devices).", vm.state.value.notice)
    }

    @Test fun acceptAtTheSpaceLimitSaysSo() = runTest {
        val vm = SpacesViewModel(limited("space_limit", "accept"), nicknames, SavedStateHandle(), clock = { now })
        vm.create("Friends"); runCurrent()
        val id = vm.state.value.spaces.single().id
        vm.invite(id); runCurrent()
        api.events.emit(RelayEvent.PairRequested("p1", Peer("zed", "Zed", DeviceKind.PHONE), SpaceRef(id, "Friends"))); runCurrent()
        vm.answerRequest(accept = true); runCurrent()
        assertEquals("You're in the most servers allowed (50).", vm.state.value.notice)
    }

    @Test fun aSpaceDeletedRemotelyIsAnnouncedOnTheNextRefresh() = runTest {
        api.asMemberOf("s1", admin, name = "Friends")
        val vm = newVm(); vm.refresh(); runCurrent()
        assertNull(vm.state.value.notice) // the first load announces nothing
        api.spaceList.clear() // its admin deleted it
        vm.refresh(); runCurrent()
        assertEquals("You're no longer in Friends.", vm.state.value.notice)
    }

    @Test fun beingRemovedFromASpaceIsAnnounced() = runTest {
        api.asMemberOf("s1", admin, name = "Friends")
        api.asMemberOf("s2", admin, name = "Work")
        val vm = newVm(); vm.refresh(); runCurrent()
        api.spaceList[0] = api.spaceList[0].copy(members = listOf(admin)) // the admin removed this phone from s1
        vm.refresh(); runCurrent()
        assertEquals("You're no longer in Friends.", vm.state.value.notice)
        assertEquals(listOf("Work"), vm.state.value.spaces.map { it.name })
    }

    @Test fun leavingOrDeletingYourselfAnnouncesNothing() = runTest {
        api.asMemberOf("s1", admin, name = "Friends")
        val vm = newVm(); vm.create("Mine"); runCurrent()
        vm.leave("s1"); runCurrent()
        assertNull(vm.state.value.notice)
        vm.delete(vm.state.value.spaces.single().id); runCurrent()
        assertNull(vm.state.value.notice)
        vm.refresh(); runCurrent()
        assertNull(vm.state.value.notice)
    }

    @Test fun resetPinOnlyForAdmin() = runTest {
        // Signed in as the person acct-1 on device dev-9: "me" is the person, never the device.
        api.me = Peer("acct-1", "Sam", DeviceKind.PHONE, username = "sam")
        api.myDeviceId = "dev-9"
        val fred = Peer("acct-2", "Fred", DeviceKind.PC, username = "fred")
        val accounts = kotlinx.coroutines.flow.MutableStateFlow(true)
        val notices = mutableMapOf<String, List<app.mjolnir.protocol.SpaceNotice>>()
        val relay = object : app.mjolnir.client.RelayApi by api {
            override suspend fun spaces() = api.spaces().map { it.copy(notices = notices[it.id].orEmpty()) }
        }
        val vm = SpacesViewModel(
            relay, nicknames, SavedStateHandle(), clock = { now }, accounts = accounts, selfId = { "acct-1" },
        )
        vm.create("Mine"); runCurrent()
        val mine = vm.state.value.spaces.single()
        api.addMember(mine.id, fred)
        api.asMemberOf("s2", admin, name = "Theirs")
        notices[mine.id] = listOf(app.mjolnir.protocol.SpaceNotice("pin_reset", "Sam", "Fred", now))
        vm.refresh(); runCurrent()
        val ui = vm.state.value
        val (ownSpace, theirs) = ui.spaces.partition { it.id == mine.id }.let { it.first.single() to it.second.single() }
        assertEquals("acct-1", ui.selfId)
        assertTrue(ui.canResetPin(ownSpace, fred), "the admin may reset another member's PIN")
        assertFalse(ui.canResetPin(ownSpace, api.me), "not their own")
        assertFalse(ui.canResetPin(theirs, admin), "not as a plain member")
        assertEquals("Fred (fred)", ui.memberLabel(fred))
        assertEquals(listOf("Sam reset Fred's PIN"), ui.pinResetNotices(ownSpace))

        vm.askResetPin(ownSpace, fred)
        val ask = vm.state.value.resetPin!!
        assertEquals("Reset Fred's PIN? They'll be signed out everywhere and told you did it.", ask.title)
        vm.confirmResetPin("135790"); runCurrent()
        assertEquals(listOf(Triple(mine.id, "acct-2", "135790")), api.pinResets)
        assertNull(vm.state.value.resetPin)

        accounts.value = false; runCurrent() // device mode: no Reset PIN, plain names
        assertFalse(vm.state.value.canResetPin(ownSpace, fred))
        assertEquals("Fred", vm.state.value.memberLabel(fred))
        assertTrue(vm.state.value.pinResetNotices(ownSpace).isEmpty())
    }

    @Test fun serverFeaturesFollowTheSessionAndKickAsksFirst() = runTest {
        val servers = kotlinx.coroutines.flow.MutableStateFlow(false)
        val zed = Peer("zed", "Zed", DeviceKind.PC)
        val vm = SpacesViewModel(api, nicknames, SavedStateHandle(), clock = { now }, serverFeatures = servers)
        vm.create("Friends"); runCurrent()
        val id = vm.state.value.spaces.single().id
        api.addMember(id, zed)
        vm.refresh(); runCurrent()
        val space = vm.state.value.spaces.single()
        // Without servers: no Server settings, no invite links, no Kick (today's admin Remove stays).
        assertFalse(vm.state.value.canOpenSettings(space))
        assertFalse(vm.state.value.canKick(space, zed))
        servers.value = true; runCurrent()
        assertTrue(vm.state.value.serverFeatures)
        assertTrue(vm.state.value.canOpenSettings(space), "the admin has every tab")
        assertTrue(vm.state.value.canKick(space, zed))
        vm.askKick(space, zed)
        assertEquals("Kick Zed from Friends?", vm.state.value.confirm?.title)
        vm.confirm(); advanceUntilIdle()
        assertFalse(vm.state.value.spaces.single().members.any { it.deviceId == "zed" })
    }
}
