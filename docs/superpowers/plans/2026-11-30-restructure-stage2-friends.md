# Restructure Stage 2: Friends, DMs and calls Implementation Plan

> **For agentic workers:** this plan is executed with superpowers:subagent-driven-development, **adapted per the owner's instruction**: no per-task reviews. Each implementer does TDD and runs the focused tests, then commits. Review happens once, at the end of the stage. Steps use checkbox (`- [ ]`) syntax.

**Goal:** Friends by username (with requests, unfriending and blocking), one-to-one DMs and group DMs on the existing chat engine, moving old in-server private chats into group DMs, and voice calls in DMs (ringing, accept/decline, missed calls) and in group DMs.

**Architecture:**
- **Relay data:** new tables for requests, friendships and blocks.
- **Chats:** chats gain kinds `DM` and `GROUP_DM`, which belong to no space (`space_id` null). The DM and group-DM chat code is reused wholesale.
- **Calls:** private voice rooms bound to a chat. A small `CallService` adds ringing, timeouts and call events on top of the existing VoiceHub and voice socket.
- **Protocol 4:** older apps get 426. A v4 app on a v3 relay hides friends.

**Tech Stack:** Kotlin, Ktor 3.3, SQLite, Compose Desktop, Jetpack Compose.

**Spec:** `docs/superpowers/specs/2026-11-30-restructure-design.md`, sections 3, 5, 6 and 7 (stage 2).

## Global Constraints
- **Friend requests:**
  - `POST /v1/friends/requests {username}`.
  - An unknown username, a target who has blocked you, a request to yourself, or a target who hit their limit all give 404 `no_such_user`. The copy is "No one with that username accepts friend requests".
  - An already-friend gives 409 `already_friends`.
  - A pending request in the other direction is accepted automatically.
  - Limits: 500 friends (`too_many_friends`), 100 pending outgoing requests (`too_many_requests`), 30 requests per hour per person (429 `rate_limited`).
- **Answering and managing:**
  - The recipient accepts or declines a request; the sender can cancel it.
  - Unfriend removes the friendship on both sides.
  - Block removes the friendship and any pending requests both ways. It hides the blocked person's requests, DMs and calls from the blocker. The blocked person's sends to the blocker are refused with the same code as for non-friends.
  - Unblock exists.
  - `GET /v1/friends` returns `{friends, incoming, outgoing, blocked}`. Each friend is a `Peer` with presence and `inVoice`.
- **DM:**
  - A chat with `kind=DM` and exactly two people.
  - `POST /v1/dms {personId}` returns the existing DM or creates one. Friends only, otherwise 403 `not_friends`.
  - Sending, editing and file upload in a DM need the two people to be friends and neither to have blocked the other, otherwise 403 `not_friends`. Reading always works for the members.
  - A DM has no name (the apps show the other person) and no owner, invites or leave.
- **GROUP_DM:**
  - `POST /v1/group-dms {personIds, name?}` needs every listed person to be a friend of the creator. 3–10 people, including the creator.
  - `PUT /v1/group-dms/{id}/members {personId}` lets any member add a friend of theirs, up to 10 (`group_full`).
  - Leaving is open to any member. When the last member leaves, the chat is deleted.
  - Rename is open to any member. The default name is null, and the apps show the members' names.
- **Isolation:** DMs and group DMs are never in a space. Space roles, access, kicks and admins don't touch them. `AccessService` treats them as visible only to their members.
- **Migration:**
  - Back up to `mjolnir.pre-friends.db` first (`.tmp` plus rename, the stage-1 pattern).
  - Every `kind=PRIVATE` chat becomes `GROUP_DM` with space_id null and name "{old name} (from {server name})", keeping its members, messages, receipts and files.
  - A PRIVATE chat with exactly 2 members still becomes a GROUP_DM, not a DM.
  - Pending chat invites for these chats are dropped.
  - It runs once, flagged in `meta`.
- **Calls:**
  - `POST /v1/chats/{id}/call` returns `{roomId}`. In a DM it starts ringing the other person; in a group DM it starts a group call.
  - The call room is a voice room with `chatId` set and no space. Only the chat's members may join, through the existing `/v1/voice/{roomId}`. Its limit is 2 for a DM and 10 for a group DM.
  - **Events:**
    - `CallRinging(chatId, roomId, from: Peer)` goes to every device of the callee. It is not sent to devices of a person who blocked the caller; calls between non-friends get 403 `not_friends`.
    - `CallAnswered(chatId)` stops the ringing on the callee's other devices.
    - `CallEnded(chatId, reason)`, where reason is one of answered_elsewhere, declined, missed, ended.
    - `CallInProgress(chatId, roomId, participants)` is sent for group calls.
  - **Accept and decline:** `POST /v1/chats/{id}/call/accept` (then join voice) and `POST /v1/chats/{id}/call/decline`.
  - **Timeout:** if nobody accepts within **30 s**, or on a decline, the ringing stops. The chat gets an event message, `ChatEvent.Call(outcome = MISSED|NO_ANSWER|DECLINED|ENDED, durationMs?)`, rendered per side: "Missed call" for the callee, "No answer" for the caller, and "Call ended · {m:ss}" when the call ends after being answered. The timer is injectable so tests can drive it.
  - Joining a call leaves any other voice room, as the existing rule already does.
- **Protocol:**
  - `PROTOCOL_VERSION = 4`, gate below 4 (426), and `/version` reports protocol 4.
  - The client's `RelayMode` gains a `FRIENDS` level when protocol ≥ 4. Friend features are hidden below it.
- **Copy:** spec section 5, the friends and calls lines, in relay-client `Messages`.
- **Builds and tests:** always `MJOLNIR_BUILD=999 ... --offline`. Relay tests use account ids ≠ device ids. Never skip or disable tests. Never write "Synology".

## Review Focus (for the end-of-stage review)
1. **Blocks are not revealed.** A blocked requester, an unknown user and a full target all get the identical 404 `no_such_user`. A blocked person gets no ringing and cannot send in the DM. Test: F1 `blockIsIndistinguishable`.
2. **Non-friends.** A non-friend can't open a DM, send in an old DM after unfriending, call, or add someone to a group DM. Test: F1 `nonFriendsRefusedEverywhere`.
3. **Migration keeps everything.** Old private chats become group DMs with members, history, receipts and files intact, and leave the space's chat list. A second start doesn't redo it. Test: F2 `privateChatsBecomeGroupDms`.
4. **Ringing across devices.** Accepting on the phone stops the PC ringing (`CallAnswered`). A 30 s timeout gives exactly one "missed" event. Test: F2 `answerElsewhereStopsRinging` and `timeoutGivesOneMissedCall`.
5. **Server rules don't reach DMs.** Kicking a person from a server, or locking a category, never affects their DMs or group DMs. Test: F1 `serverRulesDontTouchDms`.

---

### Task F1: Relay: friends, blocks, DMs and group DMs
**Files:**
- Create: `server/.../FriendRoutes.kt`, `server/.../DmRoutes.kt`
- Modify: `Store.kt` (tables), `ChatRoutes.kt` (DM rules on send/edit/files, no invites/owner for DM/GROUP_DM), `Access.kt` (DM visibility = members), `protocol/.../Models.kt` (`ChatKind.DM`, `GROUP_DM`, `FriendsView`, request types, events `FriendsChanged`)
- Test: `FriendsTest.kt`, `DmsTest.kt`

**Produces:**
- Protocol:
  - `@Serializable data class FriendsView(val friends: List<Peer>, val incoming: List<FriendRequest>, val outgoing: List<FriendRequest>, val blocked: List<Peer>)`
  - `FriendRequest(val id: String, val from: Peer, val to: Peer, val atMs: Long)`
  - `RelayEvent.FriendsChanged`, sent to every device of both people.
- Routes:
  - `POST /v1/friends/requests`, `POST /v1/friends/requests/{id}/accept|decline`, `DELETE /v1/friends/requests/{id}`
  - `DELETE /v1/friends/{personId}`
  - `PUT /v1/blocks/{personId}`, `DELETE /v1/blocks/{personId}`
  - `GET /v1/friends`
  - `POST /v1/dms`, `POST /v1/group-dms`, `PUT /v1/group-dms/{id}/members`
  - Group DM leave and rename go through the existing chat leave and rename routes.

- [ ] **Step 1:** Write the failing tests:
  - `FriendsTest`:
    - `requestAcceptDeclineCancel`
    - `crossRequestAutoAccepts`
    - `blockIsIndistinguishable` (Review Focus 1)
    - `limits`
    - `unfriendBothSides`
    - `eventsToAllDevices`
  - `DmsTest`:
    - `dmOnlyBetweenFriendsAndReused`
    - `nonFriendsRefusedEverywhere` (Review Focus 2)
    - `unfriendedDmReadableNotWritable`
    - `groupDmCreateAddLeaveRename`
    - `groupFull`
    - `serverRulesDontTouchDms` (Review Focus 5)
- [ ] **Step 2:** Run them. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `MJOLNIR_BUILD=999 ./gradlew :server:test --offline`. Expected: PASS.
- [ ] **Step 5:** Commit `feat(relay): friends, blocks, DMs and group DMs`.

### Task F2: Relay: migration, calls, protocol 4
**Files:**
- Create: `server/.../CallService.kt`
- Modify: `Store.kt` (migration, call rooms), `VoiceRoutes.kt`/`VoiceHub.kt` (chat-bound rooms, member check, limits 2/10), `ChatRoutes.kt` (call routes), `Limits.kt` (protocol 4), `protocol/.../Models.kt` (call events, `ChatEvent.Call`), `README.md` (relay notes)
- Test: `MigrationFriendsTest.kt`, `CallsTest.kt`; update the gate tests

- [ ] **Step 1:** Write the failing tests:
  - `MigrationFriendsTest`:
    - `privateChatsBecomeGroupDms` (Review Focus 3)
    - `backupOnceAndMigrationOnce`
  - `CallsTest`:
    - `dmCallRingsAllCalleeDevices`
    - `answerElsewhereStopsRinging`
    - `timeoutGivesOneMissedCall` (Review Focus 4)
    - `declineGivesDeclined`
    - `endedCarriesDuration`
    - `blockedCallerNeverRings`
    - `groupCallInProgressAndJoin`
    - `onlyMembersJoinCallRoom`
    - `joiningCallLeavesOtherRoom`
  - Gate: `protocol3AppsGet426`.
- [ ] **Step 2:** Run them. Expected: FAIL.
- [ ] **Step 3:** Implement. Ringing state lives in memory per chat with the injectable timer. A call room is removed when it empties.
- [ ] **Step 4:** Run `MJOLNIR_BUILD=999 ./gradlew check --offline`. Expected: PASS.
- [ ] **Step 5:** Commit `feat(relay): private chats become group DMs; DM calls; protocol 4`.

### Task F3: Shared client and PC screens
**Files:**
- relay-client: `RelayApi.kt`/`RelayClient.kt` (new routes), `RelayMode.kt` (`FRIENDS`), new `Friends.kt` (`FriendsController`: view state, actions, events), `ChatController.kt` (DM/GROUP_DM in lists, DM send refusal copy), `voice/VoiceController.kt` (`CallController`: ringing, accept/decline, outgoing state), `Messages.kt`.
- desktop (today's layout; stage 3 restyles it):
  - a **Friends** tab: Online/All/Pending/Add Friend, each row with Message and Call;
  - DMs and group DMs listed in the chat area under "Direct messages";
  - New DM / New group DM;
  - a ringing card (window plus tray notification) with Accept and Decline;
  - an outgoing "Calling {name}…" state;
  - call lines in the chat;
  - Settings → Privacy → Blocked.
- Test: relay-client `FriendsClientTest.kt`, `CallsClientTest.kt`; desktop `FriendsTabTest.kt`, `CallUiTest.kt`.

- [ ] **Step 1:** Write the failing tests:
  - Client:
    - `viewAndActions`
    - `errorsToCopy` (no_such_user, already_friends, not_friends, group_full, too_many_*)
    - `ringingStopsOnAnsweredElsewhere`
    - `missedCallLineCopy`
    - `belowProtocol4HidesFriends`
  - Desktop:
    - `tabsAndPendingBadge`
    - `addFriendSendsRequest`
    - `dmListAndNewGroupDm`
    - `ringingCardAcceptDecline`
    - `blockedListUnblock`
- [ ] **Step 2:** Run them. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `MJOLNIR_BUILD=999 ./gradlew check :android:lintDebug --offline`. Expected: PASS.
- [ ] **Step 5:** Commit `feat(client,desktop): friends, DMs and calls`.

### Task F4: Phone screens, call notification, docs
**Files:**
- android:
  - a Friends screen (the same tabs) reachable from Chats;
  - DMs and group DMs in the chat list;
  - a call notification with `USE_FULL_SCREEN_INTENT` (category CALL, Accept and Decline actions) that works on the lock screen;
  - the in-call foreground service reusing `VoiceService`;
  - call lines;
  - Blocked in Settings.
- `README.md` user notes; `docs/manual-verification.md` lines: friend request accept/decline/block; DM with a file; a call that is answered, missed, or answered on the other device; old private chats show as group DMs.
- Test: `FriendsViewModelTest.kt`, `CallNotificationTest.kt` (intent and notification logic).

- [ ] **Step 1:** Write the failing tests: `friendsViewModel`, `incomingCallShowsFullScreenNotification`, `acceptJoinsAndStopsNotification`, `answeredElsewhereCancelsNotification`, `missedCallLine`.
- [ ] **Step 2:** Run them. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `MJOLNIR_BUILD=999 ./gradlew check :android:lintDebug --offline`. Expected: PASS.
- [ ] **Step 5:** Commit `feat(android): friends, DMs and calls`, plus a `docs:` commit.

## End of stage
1. One opus whole-stage review with the Review Focus list.
2. One fix wave.
3. One scoped re-review.
4. Run `MJOLNIR_BUILD=999 ./gradlew check :android:lintDebug :android:assembleDebug --offline --rerun-tasks`.
5. Report the rulings, then ask for "push main".
