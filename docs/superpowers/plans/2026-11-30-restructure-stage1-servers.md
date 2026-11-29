# Restructure Stage 1: Servers (categories, invite links, roles, locked access, Away) Implementation Plan

> **For agentic workers:** this plan is executed with superpowers:subagent-driven-development, **adapted per the owner's instruction**: no per-task reviews. Each task's implementer does TDD and runs focused tests, then commits. Review happens once, at the end of the stage. Steps use checkbox (`- [ ]`) syntax.

**Goal:** Servers get categories, invite links (by time or number of uses), roles with permissions, categories and channels locked to roles or people, member-list grouping, and an Away status. This is built in the relay, the shared client, and minimal additions to today's PC and phone screens.

**Architecture:**
- **Relay storage:** new tables for categories, roles, role members, access lists and invites. A central `Access` service decides who can see each category, channel and voice room, and who holds which permission.
- **One filter, used everywhere:** server views, chat lists, chat reads and writes, files, pushes, unread counts, voice joins and event fan-out all go through `Access`.
- **Protocol 3:** the relay requires it; a v3 app on a v2 relay hides these features.
- **Apps:** they keep today's layout and gain sections, menus and dialogs. The new layout is stage 3.

**Tech Stack:** Kotlin, Ktor 3.3, SQLite, Compose Desktop, Jetpack Compose.

**Spec:** `docs/superpowers/specs/2026-11-30-restructure-design.md`, sections 1, 2, 5, 6 and 7 (stage 1).

## Global Constraints
- **Wire names:**
  - "server" is UI copy only. Ids and routes stay `space` (`/v1/spaces/...`).
  - `PROTOCOL_VERSION = 3`. The relay gives 426 to apps that send less than 3.
  - `/version` reports `protocol: 3`.
  - The client's `RelayMode` gains `serverFeatures = protocol >= 3`.
- **Categories:**
  - Name 1–40 characters, ordered within a server.
  - Every chat of kind OPEN or PRIVATE and every voice room has exactly one `categoryId`.
  - A category can be deleted only when empty: otherwise 409 `category_not_empty`.
- **Migration:**
  - Back up first, using the accounts pattern (`VACUUM INTO` a `.tmp` file, then rename to `mjolnir.pre-servers.db`).
  - Each space gets a "General" category holding all its chats and rooms.
  - Each space gets an Admin role (implicit: the space's `admin_id`) and an @everyone role with `CREATE_INVITES`.
  - Pending `SPACE_INVITE` codes stop working.
- **Permissions:** `enum Permission { MANAGE_CHANNELS, MANAGE_ROLES, CREATE_INVITES, KICK_MEMBERS, DELETE_MESSAGES }`.
  - Effective permissions = the union of the person's roles plus @everyone.
  - The admin holds all of them.
  - Hierarchy: Manage roles and Kick act only on roles or people strictly below the actor's highest role. Role order is admin-defined; the Admin role is always at the top.
- **Roles:**
  - Name 1–32 characters.
  - Colour is one of 10 fixed tokens: `amber, red, orange, yellow, green, teal, blue, indigo, purple, pink`.
  - `showSeparately: Boolean`.
  - At most 25 roles per space; more gives 409 `too_many_roles`.
- **Locks:**
  - A category, chat or voice room may carry `access: Access? = null` (null means open), where `Access(roleIds: List<String>, personIds: List<String>)`.
  - A channel's own access replaces its category's access.
  - **Visible** = admin, OR holds MANAGE_CHANNELS, OR is in the item's effective list, OR the item has no effective lock.
  - **Invisible** means:
    - not listed;
    - 404 `not_found` on read, write, files and voice join;
    - no push;
    - no unread count;
    - no events about the item (except its removal from that person's view when they lose access);
    - when a person loses access, the relay drops them from that voice room with close reason `removed`.
- **Invites:**
  - The code is 8 characters from `ABCDEFGHJKLMNPQRSTUVWXYZ23456789`.
  - `expiresInMinutes ∈ {30, 60, 360, 1440, 10080, null}`, default 10080.
  - `maxUses ∈ {1, 5, 10, 25, 100, null}`, default null.
  - At most 50 active invites per space: 409 `too_many_invites`.
  - Creating: 20 per hour per person. Joining: 20 attempts per 15 min per IP; over the limit gives 429 `rate_limited`.
  - An expired, used-up or revoked invite gives 410 `invite_expired`.
  - Joining while already a member answers 200 with the space.
- **Invite page:**
  - `GET /i/{code}` serves HTML with the title "Join {server} in Mjolnir", the code, and "Open Mjolnir and paste this link or code into Join a server."
  - It is exempt from the protocol header, with no other server details.
  - Unknown or expired codes get the same page reading "This invite has expired".
  - Styled like the guest page.
- **Away:**
  - `POST /v1/presence/idle` with body `{"idle": true|false}` per device.
  - A person is away when every connected device is idle and none is seated in voice.
  - `PresenceChanged` and `Peer` gain `away: Boolean = false` and `activeAtMs: Long? = null`, the latest "became idle" time.
  - **PC idle threshold:** 10 minutes without input; the phone counts as idle when the app is backgrounded or the screen has been off 10 minutes.
- **Copy:** spec section 5, the invites, presence, locked and member-list lines, in relay-client `Messages`.
- **Builds:** always `MJOLNIR_BUILD=999 ... --offline`. Never mention "Synology" in public docs.
- **Tests:** relay tests use account ids ≠ device ids. Never skip or disable a test.

## Review Focus (for the end-of-stage review)
1. **Leaks through other paths.** A person without access must not reach a locked channel through any back door:
   - the chat list or the `ChatChanged`/message events;
   - pushes or unread totals;
   - files (`/v1/chats/{id}/files`, tickets);
   - mentions;
   - voice join or roster events;
   - presence `voiceRoomId`, which must be null for a hidden room.
   Test: T1 `lockedChannelInvisibleOnEveryPath`.
2. **Losing access live.** When a role is removed, or a person leaves an access list, the chat disappears from their apps (a `ChatDeleted`-style event to that person only) and they are dropped from the voice room. Test: T1 `losingAccessRemovesAndKicks`.
3. **Hierarchy.** A role manager can't grant a role at or above their own, can't edit such a role, and can't kick a person whose highest role is at or above theirs. Test: T1 `hierarchyEnforced`.
4. **Invite races.** Two people joining at once on an invite with `maxUses = 1`: exactly one gets in, and the other gets `invite_expired`. Test: T2 `lastUseRaceAdmitsOne`.
5. **Away flapping.** A phone backgrounded while the PC is active means the person is not away. Any device being active, or the person being in voice, means not away. Test: T2 `awayOnlyWhenAllDevicesIdle`.

---

### Task S1: Relay: categories, roles, permissions, locked access

**Files:**
- Create: `server/src/main/kotlin/app/mjolnir/server/Access.kt`, `server/src/main/kotlin/app/mjolnir/server/ServerRoutes.kt` (category, role and lock routes)
- Modify:
  - `Store.kt`: tables, migration and backup.
  - `SpaceRoutes.kt`: `spaceView` carries categories, roles, my permissions and member roles; it filters by access.
  - `ChatRoutes.kt`, `FileRoutes.kt`, `VoiceRoutes.kt`, `Presence.kt`, `Push.kt`: the access filter.
  - `protocol/.../Models.kt`, `Limits.kt`.
- Test: `server/src/test/.../ServersTest.kt`, `AccessTest.kt`

**Interfaces — Produces:**
- **Protocol:**
  - `@Serializable data class Category(val id: String, val name: String, val position: Int, val access: Access? = null)`
  - `@Serializable data class Access(val roleIds: List<String> = emptyList(), val personIds: List<String> = emptyList())`
  - `@Serializable data class Role(val id: String, val name: String, val color: String, val position: Int, val showSeparately: Boolean, val permissions: Set<Permission>, val builtIn: String? = null)`, where `builtIn` is `"admin"`, `"everyone"` or null.
  - `Space` gains:
    - `categories: List<Category> = emptyList()`
    - `roles: List<Role> = emptyList()`
    - `myPermissions: Set<Permission> = emptySet()`
    - `memberRoles: Map<String, List<String>> = emptyMap()` (person id → role ids)
  - `ChatSummary` and `VoiceRoom` gain `categoryId: String? = null` and `access: Access? = null`.
- **Routes** (all under `/v1/spaces/{id}`, each checking its permission):
  - Categories:
    - `POST categories {name}`
    - `PATCH categories/{cid} {name?, position?, access?}`, where an explicit `"access": null` unlocks
    - `DELETE categories/{cid}`
  - Moving and locking chats and rooms:
    - `PATCH /v1/chats/{id}/placement {categoryId?, position?, access?}`
    - `PATCH /v1/voice-rooms/{id}/placement {categoryId?, position?, access?}`
  - Roles:
    - `POST roles {name, color, permissions, showSeparately}`
    - `PATCH roles/{rid} {...}`
    - `DELETE roles/{rid}`
    - `PUT roles/order {roleIds}`
    - `PUT members/{personId}/roles {roleIds}`
  - `DELETE members/{personId}` (kick) now checks `KICK_MEMBERS` plus the hierarchy instead of admin-only.
- **Server-side helpers:**
  - `class AccessService(store)` with:
    - `fun permissions(spaceId, personId): Set<Permission>`
    - `fun canSeeChat(chatId, personId): Boolean`
    - `fun canSeeRoom(roomId, personId): Boolean`
    - `fun visibleChats(spaceId, personId)`
    - `fun audience(chatId): Set<String>`: the people who may see the chat, used by fan-out and push.
  - `RelayDeps.access`.
- New create calls (channel and room) accept an optional `categoryId`; the default is the first category.

- [ ] **Step 1:** Write the failing tests:
  - `ServersTest`:
    - `migrationPutsEverythingInGeneral`, which also checks the backup file exists and that a second start doesn't redo it
    - `newSpaceHasGeneralAdminEveryone`
    - `categoryCrud`
    - `cantDeleteNonEmptyCategory`
    - `roleCrudAndOrder`
    - `tooManyRoles`
    - `permissionsAreUnionOfRoles`
    - `hierarchyEnforced` (Review Focus 3)
    - `kickNeedsPermissionAndHierarchy`
  - `AccessTest`:
    - `lockedChannelInvisibleOnEveryPath` (Review Focus 1: list, events, push, unread, files, mentions, voice join, roster, presence voiceRoomId)
    - `channelAccessOverridesCategory`
    - `manageChannelsSeesLocked`
    - `adminSeesAll`
    - `losingAccessRemovesAndKicks` (Review Focus 2)
    - `gainingAccessShowsLive`
- [ ] **Step 2:** Run `MJOLNIR_BUILD=999 ./gradlew :server:test --tests '*ServersTest*' --tests '*AccessTest*' --offline`. Expected: FAIL.
- [ ] **Step 3:** Implement. Route every existing chat, voice and file audience through `AccessService.audience` instead of raw membership. Open-channel membership rows stay as they are; visibility is filtered on top of them.
- [ ] **Step 4:** Run `MJOLNIR_BUILD=999 ./gradlew :server:test --offline`. Expected: PASS.
- [ ] **Step 5:** Commit `feat(relay): categories, roles and locked access`.

### Task S2: Relay: invite links, join page, Away, protocol 3

**Files:**
- Create: `server/src/main/kotlin/app/mjolnir/server/InviteRoutes.kt`
- Modify:
  - `Store.kt`: the invites table, with an atomic use counter.
  - `SpaceRoutes.kt` / `PairingRoutes.kt`: retire `SPACE_INVITE` claims, which now give 410 `invite_expired`.
  - `Presence.kt`, `PairingRoutes.kt` (the idle route or a socket message), `RelayModule.kt` (exemption for `/i/`, rate limits).
  - `Limits.kt`: `PROTOCOL_VERSION = 3`.
  - `GuestPageRoutes.kt`: reuse its page style.
  - `README.md`: relay notes on invites, Away and the backup.
- Test: `server/src/test/.../InvitesTest.kt`, `AwayTest.kt`; update the gate tests for protocol 3.

**Interfaces — Produces:**
- **Protocol types:**
  - `@Serializable data class Invite(val code: String, val spaceId: String, val createdBy: Peer, val uses: Int, val maxUses: Int?, val expiresAtMs: Long?, val createdAtMs: Long)`
  - `CreateInviteRequest(expiresInMinutes: Int? = 10080, maxUses: Int? = null)`
  - `JoinInviteRequest(code: String)`: accepts a bare code or a full link and extracts the code.
- **Routes:**
  - `POST /v1/spaces/{id}/invites` returns `Invite`
  - `GET /v1/spaces/{id}/invites`: everyone with MANAGE_CHANNELS, or the admin, sees all invites; others see their own.
  - `DELETE /v1/invites/{code}`: the creator, MANAGE_CHANNELS or the admin.
  - `POST /v1/invites/join` returns `Space`
  - `GET /i/{code}` returns HTML.
  - `POST /v1/presence/idle {idle}` returns 204.
- **Events:** `PresenceChanged` and `Peer` gain `away` and `activeAtMs`.

- [ ] **Step 1:** Write the failing tests:
  - `InvitesTest`:
    - `createDefaultsSevenDaysUnlimited`
    - `onlyAllowedValues`
    - `everyoneCanCreateUntilAdminRemovesPermission`
    - `joinByCodeAndByLink`
    - `expiredUsedUpRevokedGive410`
    - `lastUseRaceAdmitsOne` (Review Focus 4)
    - `memberJoiningAgainIsOk`
    - `listVisibility`
    - `revokeRules`
    - `limits` (50 active, 20/h creating, 20/15 min joining)
    - `oldSpaceInviteCodesRetired`
    - `invitePageShowsNameOnlyAndIsHeaderExempt`
  - `AwayTest`:
    - `awayOnlyWhenAllDevicesIdle` (Review Focus 5)
    - `voiceCountsAsActive`
    - `awayReachesCoMembersOnly`
    - `activeAtIsWhenLastBecameIdle`
  - Gate: `protocol2AppsGet426`.
- [ ] **Step 2:** Run them. Expected: FAIL.
- [ ] **Step 3:** Implement. The use counter is consumed with a single `UPDATE … WHERE uses < max_uses` inside the join transaction.
- [ ] **Step 4:** Run `MJOLNIR_BUILD=999 ./gradlew :server:test --offline`. Expected: PASS.
- [ ] **Step 5:** Commit `feat(relay): invite links, away and protocol 3`.

### Task S3: Shared client and minimal app screens

**Files:**
- Modify:
  - **relay-client:**
    - `RelayApi.kt`, `RelayClient.kt`: the new routes.
    - `RelayMode.kt`: `serverFeatures`.
    - `ChatController.kt`, `SpaceRules.kt`, `ChatRules.kt`: permission-based rules instead of admin-only.
    - `Presence.kt`: away and `activeAtMs`.
    - `voice/VoiceController.kt`: rooms grouped by category.
    - `Messages.kt`: the copy.
  - **desktop:**
    - `ui/ChatsTab.kt`: under each server, category headings that collapse and expand (remembered per device), with text channels and voice rooms under them, and a lock icon on locked items.
    - `ui/SpacesSection.kt`: server settings with Categories, Roles, Invites and Members tabs as dialogs.
    - Join a server by link or code.
    - Member list grouped as in the spec, with Away.
    - `AppController.kt`: idle reporting, using Windows `GetLastInputInfo` through JNA when it is available, otherwise the last input in the app window, with a 10 min threshold.
  - **android:** the same in `ChatListScreen.kt`, `ChatViewModel.kt`, `SpacesScreen.kt` and `SpacesViewModel.kt`. Idle is reported from the process lifecycle (background, or the screen off for 10 min).
  - Settings → About keeps Check for updates.
- Test: relay-client `ServersClientTest.kt`; desktop `ServerSettingsTest.kt`; android `ServerSettingsViewModelTest.kt`; update the existing list and space tests.

**Interfaces — Consumes:** S1 and S2. **Produces:** client calls named after the routes: `createCategory`, `updateCategory`, `deleteCategory`, `placeChat`, `placeRoom`, `createRole`, `updateRole`, `deleteRole`, `orderRoles`, `setMemberRoles`, `createInvite`, `invites`, `revokeInvite`, `joinInvite`, `setIdle`. Also `Permissions.can(space, permission)`.

- [ ] **Step 1:** Write the failing tests:
  - `ServersClientTest`:
    - `callsAndErrors` (`invite_expired`, `category_not_empty`, `too_many_roles`, `too_many_invites` → copy)
    - `rulesFollowPermissions`
    - `awayInPresence`
    - `deviceModeOrV2RelayHidesServerFeatures`
  - Desktop:
    - `categoriesListedInOrderAndCollapse`
    - `lockedItemsShowLock`
    - `settingsTabsOnlyWithPermission`
    - `joinByLink`
    - `memberGrouping`
    - `idleReportedAfterTenMinutes`
  - Android: the same set at the view model level.
- [ ] **Step 2:** Run them. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `MJOLNIR_BUILD=999 ./gradlew check :android:lintDebug --offline`. Expected: PASS.
- [ ] **Step 5:** Add the manual checklist lines (an invite expires and runs out of uses; a D&D role reveals a locked category; Away after 10 min idle) and the README user notes.
- [ ] **Step 6:** Commit `feat(apps): servers with categories, roles, invite links and away`.

## End of stage
1. One opus whole-stage review of the stage's commits, with the Review Focus list.
2. One fix wave.
3. One scoped re-review.
4. Run `MJOLNIR_BUILD=999 ./gradlew check :android:lintDebug :android:assembleDebug --offline --rerun-tasks`.
5. Report the rulings, then ask for "push main".
