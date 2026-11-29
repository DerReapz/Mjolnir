# Accounts (apps), new layout and phone Check for updates: Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** The PC and phone apps sign in with a username and PIN, act as people instead of devices, keep working as devices on a relay from before accounts, move to the Discord-style layout the owner agreed on, and offer Check for updates on the phone as well as the PC.

**Architecture:**
- **Shared code first.** relay-client gets an `AccountController` (account state machine and auth calls) and a `RelayMode` probe (`/version` → `protocol`). Every "is this me?" check compares with `selfId`: the account id when signed in, the device id in device mode.
- **Each app adds screens** on top of the shared code: Welcome, Account, Must change PIN, and Reset PIN on the admin's member card.
- **The new layout** reshapes how today's data (spaces, open channels, private chats, voice rooms, presence) is shown, without new relay features. It reuses the existing chat, voice and presence state.

**Tech Stack:** Kotlin, Compose Desktop, Jetpack Compose, kotlinx.serialization, the existing relay-client.

**Spec:** `docs/superpowers/specs/2026-11-22-accounts-design.md` (revised `d076656`). The layout follows the design board artboards DesktopServer, DesktopHome, PhoneServer and PhoneHome (https://claude.ai/artifact/1icxaRRXueAkghY1UxXpa3; local copy under the session scratchpad `board/project/`). It needs the relay plan `docs/superpowers/plans/2026-11-23-accounts-relay.md` (T1–T6) done first.

## Global Constraints
- **Wire contract:** from the relay plan. It covers the request and response types, the error codes, `PROTOCOL_HEADER`/`PROTOCOL_VERSION`, `/version` `protocol`, person ids in `Peer.deviceId`-shaped fields, and the voice close reason `moved`.
- **Field rules:**
  - Username: 3–24 characters from `a–z 0–9 . _ -`, lower-cased as typed.
  - Display name: up to 40 characters, optional.
  - PIN: 6 digit boxes. The phone shows a numeric keypad.
  - Validation is mirrored on the client for instant hints. The relay remains the judge.
- **Copy:** in relay-client `Messages`, exactly:
  - Titles and buttons: `Welcome to Mjolnir`, `Create account`, `Sign in`, `Username`, `Display name (optional)`, `PIN`, `Confirm PIN`, `New PIN`, `Current PIN`, `Change PIN`, `My devices`, `Sign out`, `Sign out of this device`, `This device`.
  - Errors:
    - `name_taken` → `That name is taken`
    - `invalid_name` → `That name has characters that aren't allowed`
    - `weak_pin` → `Pick a less obvious PIN`
    - `wrong_username_or_pin` → `Wrong username or PIN`
    - `locked` → `Too many tries. Try again in {m} min.`
    - `rate_limited` → `Too many attempts. Try again later.`
    - PIN mismatch → `The PINs don't match`
  - Resets and notices:
    - `Your PIN was reset by {admin}. Choose a new PIN to continue.`
    - Reset PIN… confirmation: `Reset {name}'s PIN? They'll be signed out everywhere and told you did it.`
    - `{admin} reset {person}'s PIN`
    - `LinkRemoved` → `Your link with {name} was removed. Share a space to send to each other.`
    - `My devices` hint: `Sign in with your account on another device to add it here.`
  - Device mode and updates:
    - Device-mode upgrade banner: `Your relay now supports accounts. Create one or sign in to keep your spaces and chats.`
    - `Up to date ({version})`, `Update available: {version}`, `Couldn't check for updates`
  - The existing `CHECK_FOR_UPDATES` constant is reused.
- **Names on screen:** others are shown as `Display name (username)` in member lists, join requests and the right-hand member pane. Message bubbles and voice tiles show the display name only.
- **Device mode:** against a relay whose `/version` has no `protocol`, the app behaves exactly like today's app: registration, pairing, spaces, chats and voice, with no account screens. It re-probes on every reconnect. When the relay reports protocol 2, the next connect shows Welcome, where Create account or Sign in carry the device's existing bearer token so its data moves over.
- **Layout:** the owner's design board, Discord-style row, is the reference. The colour tokens stay those of `ForgeTheme` (accent `#F5A524`). Public docs never say "Synology"; they say "your relay host".

## Review Focus
1. **The relay updates while the app runs in device mode.** The event socket reconnects with 403 `sign_in_required`. The app must show Welcome rather than a "can't reach relay" loop, and must keep queued sends. Test: A1 `signInRequiredMidSessionShowsWelcomeAndKeepsQueue`.
2. **"Is this me?" after sign-in on a second device.** Own messages, chat ownership, the space admin, your own voice tile and presence dots must all recognise the account id, not the device id. Test: A1 `selfIdIsAccountWhenSignedIn`, plus the `ChatRules`/`VoiceController` tests run with account ≠ device.
3. **A reset or sign-out from another device while this one is open.** The next call gives 401/403. The app clears its token and shows Welcome. After a reset it shows the reset notice at sign-in. Test: A1 `revokedTokenReturnsToWelcome`.
4. **Settings-file race (ruling C16).** A token written at sign-in must not be reverted by a concurrent voice-settings save or `adoptFromDisk`. Test: A2 `signInTokenSurvivesConcurrentSettingsSave`.
5. **The layout on small windows and phones.** At an 800×600 PC window the rail, channel list and conversation stay usable: the member pane hides below 1000 px width. On a 360 dp phone the drawer and members sheet don't clip. Test: A4 `memberPaneHidesWhenNarrow`; A5 is checked with manual items.

---

### Task A1: Shared client: relay mode, accounts, people as self

**Files:**
- Create: `relay-client/src/main/kotlin/app/mjolnir/client/Accounts.kt`, `relay-client/src/main/kotlin/app/mjolnir/client/RelayMode.kt`
- Modify:
  - `RelayApi.kt`, `RelayClient.kt`: account calls. The protocol header is always sent (the relay plan's T2 adds it); an old relay ignores it.
  - `Messages.kt`: copy above.
  - `ChatRules.kt`, `ChatController.kt`, `Presence.kt`, `voice/VoiceController.kt`, `voice/VoiceSession.kt`: replace `myDeviceId` comparisons with `selfId`.
  - `Nicknames.kt`: nicknames keyed by person id once signed in. Device-keyed entries are dropped at sign-in.
  - `Pairing.kt`: unused in account mode.
- Test: `relay-client/src/test/.../AccountsTest.kt`, `RelayModeTest.kt`; update `ChatRulesTest`, `VoiceControllerTest` and the fakes so account ≠ device.

**Interfaces:**
- **Consumes:** the relay plan's protocol types: `CreateAccountRequest`, `SignInRequest`, `Account`, `SessionResponse`, `ChangePinRequest`, `RenameAccountRequest`, `MyDevice`, `LockedResponse`, `ResetPinRequest`, `RelayEvent.LinkRemoved`, `Space.notices`.
- **Produces:**
  - `enum class RelayMode { DEVICE, ACCOUNTS }` and `suspend fun probeRelayMode(http, baseUrl): RelayMode`. A missing or unparsable `protocol` gives DEVICE; `protocol >= 2` gives ACCOUNTS.
  - `RelayApi` additions:
    - `createAccount(req): SessionResponse`
    - `signIn(req): SessionResponse`
    - `account(): Account`
    - `renameAccount(name): Account`
    - `changePin(req)`
    - `myDevices(): List<MyDevice>`
    - `signOutDevice(id)`
    - `resetPin(spaceId, personId, pin)`
  - `sealed interface AccountState`:
    - `DeviceMode`
    - `SignedOut(resetBy: String? = null)`
    - `MustChangePin(account: Account)`
    - `SignedIn(account: Account)`
  - `class AccountController(api, tokenStore: TokenStore, scope)`:
    - `val state: StateFlow<AccountState>`
    - `val selfId: StateFlow<String?>`: the account id when signed in, the device id in device mode.
    - `suspend fun create(username, displayName, pin, deviceName, kind): Result<Unit>`
    - `suspend fun signIn(username, pin, deviceName, kind): Result<Unit>`
    - `suspend fun changePin(current: String?, new: String): Result<Unit>`
    - `suspend fun rename(name): Result<Unit>`
    - `suspend fun signOut()`
    - `fun onAuthError(code: String)`: `sign_in_required`, a revoked token (401) and `pin_change_required` move the state.
  - `interface TokenStore { fun token(): String?; fun save(deviceId: String, token: String?) }`. `save` with a null token keeps the existing token (a legacy device that moved over).
  - `fun Messages.accountError(code: String, retryAfterMinutes: Int? = null): String`

- [ ] **Step 1: Write the failing tests**
  - `RelayModeTest`:
    - `noProtocolFieldIsDeviceMode`
    - `protocol2IsAccounts`
    - `unreachableKeepsLastMode`
  - `AccountsTest`:
    - `createSavesTokenAndSignsIn`
    - `signInWithLegacyBearerKeepsToken` (`SessionResponse.token == null` → the token is unchanged)
    - `mustChangePinStateThenSignedIn`
    - `lockedShowsMinutes` (`Too many tries. Try again in 15 min.`)
    - `selfIdIsAccountWhenSignedIn` (Review Focus 2)
    - `selfIdIsDeviceInDeviceMode`
    - `signInRequiredMidSessionShowsWelcomeAndKeepsQueue` (Review Focus 1: `Outbox` items are still present after the state moves to SignedOut)
    - `revokedTokenReturnsToWelcome` (Review Focus 3: a 401 clears the token; the reset notice comes from `Account.pinResetBy` at the next sign-in)
    - `linkRemovedNoticeShownOnce`
    - `movedCloseReasonCopy` (`Moved to your other device`)
  - Update `ChatRulesTest` and `VoiceControllerTest` fixtures to use `selfId = "acct-1"` with device id `"dev-9"`.
- [ ] **Step 2: Run** `./gradlew :relay-client:test --offline`. Expected: the new tests FAIL.
- [ ] **Step 3: Implement.**
  - Probe the mode on start and on each reconnect.
  - Route the relay error codes to `onAuthError` from the one place `RelayClient` maps errors.
- [ ] **Step 4: Run** `./gradlew :relay-client:test --offline`. Expected: PASS.
- [ ] **Step 5: Commit** `feat(client): accounts, relay mode and people as self`

### Task A2: PC account screens

**Files:**
- Create: `desktop/src/main/kotlin/app/mjolnir/desktop/ui/WelcomeScreen.kt`, `desktop/src/main/kotlin/app/mjolnir/desktop/ui/AccountSection.kt`, `desktop/src/main/kotlin/app/mjolnir/desktop/ui/PinField.kt`
- Modify:
  - `AppController.kt`: owns an `AccountController`; the desktop `TokenStore` writes through the config store. `store.update` and `adoptFromDisk` share one lock (C16).
  - `Registration.kt`: device mode only.
  - `ui/MainWindow.kt`: shows Welcome or Must change PIN instead of the main window while not signed in (account mode).
  - `ui/SettingsTab.kt`: Account card.
  - `ui/SpacesSection.kt`: Reset PIN… on member cards for the admin; reset notices on the space card.
  - `ui/DevicesTab.kt`: pairing hidden in account mode; My devices with Sign out.
- Test: `desktop/src/test/.../WelcomeScreenTest.kt`, `AccountSectionTest.kt`, `AppControllerAccountTest.kt`

**Interfaces:**
- **Consumes:** `AccountController`, `AccountState`, `RelayMode` (A1).
- **Produces:**
  - `@Composable fun WelcomeScreen(state: AccountState, relayUrl: String, onCreate: (String, String?, String) -> Unit, onSignIn: (String, String) -> Unit, onChangeRelay: () -> Unit)`
  - `@Composable fun PinField(value: String, onChange: (String) -> Unit, label: String)`: 6 boxes, digits only.
  - `@Composable fun AccountSection(...)`
  - `AppController.account: AccountController`

- [ ] **Step 1: Write the failing tests**
  - `WelcomeScreenTest`:
    - `createNeedsMatchingPins`
    - `weakPinHint`
    - `lockedMessageShown`
    - `resetNoticeShownAtSignIn`
  - `AccountSectionTest`:
    - `renameDisplayName`
    - `usernameReadOnly`
    - `signOutOtherDevice`
    - `changePinNeedsCurrent`
  - `AppControllerAccountTest`:
    - `signInTokenSurvivesConcurrentSettingsSave` (Review Focus 4: 100 interleaved voice-settings saves and `adoptFromDisk` calls during sign-in; the saved token is the new one)
    - `deviceModeKeepsRegistration`
    - `resetPinCardActionOnlyForAdmin`
    - `pairingHiddenInAccountMode`
- [ ] **Step 2: Run** `./gradlew :desktop:test --offline`. Expected: FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** `./gradlew :desktop:test --offline`. Expected: PASS.
- [ ] **Step 5: Commit** `feat(desktop): sign in with username and PIN`

### Task A3: Phone account screens

**Files:**
- Create: `android/src/main/kotlin/app/mjolnir/android/ui/WelcomeScreen.kt`, `android/src/main/kotlin/app/mjolnir/android/ui/AccountViewModel.kt`, `android/src/main/kotlin/app/mjolnir/android/ui/AccountSection.kt`
- Modify:
  - `session/PhoneSession.kt`, `session/SwitchingRelayApi.kt`: own the `AccountController`; the `TokenStore` writes `PhoneConfig`.
  - `ui/MjolnirNav.kt`: Welcome and Must change PIN gate in account mode.
  - `ui/SettingsScreen.kt`: Account section.
  - `ui/SpacesScreen.kt`, `ui/SpacesViewModel.kt`: Reset PIN… and the notices.
  - `ui/DevicesScreen.kt`, `ui/PairingViewModel.kt`: pairing hidden in account mode.
- Test: `android/src/test/.../AccountViewModelTest.kt`, plus updates to `SpacesViewModelTest`.

**Interfaces:**
- **Consumes:** A1.
- **Produces:** `class AccountViewModel(session): ViewModel` with `state: StateFlow<AccountState>`, `create`, `signIn`, `changePin`, `rename`, `signOut`, `signOutDevice`, `devices: StateFlow<List<MyDevice>>`.

- [ ] **Step 1: Write the failing tests** in `AccountViewModelTest`:
  - `createThenSignedIn`
  - `wrongPinMessage`
  - `lockedMinutes`
  - `mustChangePinGate`
  - `deviceModeShowsNoWelcome`
  - `signInRequiredMovesToWelcome`

  In `SpacesViewModelTest`: `resetPinOnlyForAdmin`. Use `eventually` for flows, as in the existing VM tests.
- [ ] **Step 2: Run** `./gradlew :android:testDebugUnitTest --offline`. Expected: FAIL.
- [ ] **Step 3: Implement.** The PIN field uses `KeyboardType.NumberPassword`.
- [ ] **Step 4: Run** `./gradlew :android:testDebugUnitTest :android:lintDebug --offline`. Expected: PASS.
- [ ] **Step 5: Commit** `feat(android): sign in with username and PIN`

### Task A4: New layout, PC

**Files:**
- Create: `desktop/src/main/kotlin/app/mjolnir/desktop/ui/ServerRail.kt`, `desktop/src/main/kotlin/app/mjolnir/desktop/ui/ChannelList.kt`, `desktop/src/main/kotlin/app/mjolnir/desktop/ui/MemberPane.kt`
- Modify:
  - `ui/MainWindow.kt`: the rail replaces the `Sidebar` tab list.
  - `ui/ChatsTab.kt`: the conversation pane is extracted and reused; the long multi-space list is removed.
  - `ui/VoicePanel.kt`: docked at the bottom of `ChannelList`.
  - `ui/SpacesSection.kt`: space settings and the member actions move behind the space name menu.
  - `AppController.kt`: `selectedSpace: StateFlow<String?>`, where null means Home.
- Test: `desktop/src/test/.../LayoutTest.kt`; update `ChatsTabTest` and `SpacesSectionTest`.

**Interfaces:**
- **Consumes:** the existing `ChatController` lists, `VoiceController` rooms and participants, the presence map, `selfId` (A1).
- **Produces:**
  - `@Composable fun ServerRail(spaces: List<Space>, selected: String?, unread: Map<String, Int>, onSelect: (String?) -> Unit, onAddSpace: () -> Unit)`. Home is at the top; then one round icon per space with initials, an unread dot and a "someone in voice" indicator; then "+" (create or join a space). The account avatar at the bottom opens Settings.
  - `@Composable fun ChannelList(space: Space, channels: List<ChatSummary>, privateChats: List<ChatSummary>, rooms: List<VoiceRoom>, ...)`. The space name has a menu (settings, invite, leave), then these sections:
    - **Text channels:** `# name`, open channels first, then private chats with a lock icon, with unread and muted styling as today.
    - **Voice:** `🔊 name`, with the people in each room beneath it (speaking ring, muted icon).
    - The voice panel is docked at the bottom while you are in a room.
  - `@Composable fun MemberPane(members: List<Peer>, presence: Map<String, Presence>, voice: Map<String, String>)`. Members are grouped under **Online — n**, then **Offline — n**, with "Last seen …". Each shows `Display name (username)` and `In voice: {room}`. Hidden when the window is narrower than 1000 px.
  - **Home** (selected = null): Send, Received, My devices and Guest room as a left list, with today's tabs as the content.
  - Settings stays one screen, reached from the avatar. It keeps the Check for updates link and the tray item, both built in `69bb9c3`, unchanged.

- [ ] **Step 1: Write the failing tests** in `LayoutTest`:
  - `railShowsHomeThenSpacesWithUnreadDot`
  - `selectingSpaceShowsTextAndVoiceSections`
  - `voiceRoomListsParticipantsLive`
  - `privateChatsShowLock`
  - `memberPaneGroupsOnlineThenOffline`
  - `memberPaneHidesWhenNarrow` (Review Focus 5)
  - `homeShowsSendReceivedDevicesGuest`
  - `checkForUpdatesStillInSettings`

  Update the existing `ChatsTabTest` and `SpacesSectionTest` selectors to the new structure, keeping the behaviour they assert.
- [ ] **Step 2: Run** `./gradlew :desktop:test --offline`. Expected: FAIL.
- [ ] **Step 3: Implement.** Match the DesktopServer and DesktopHome artboards for spacing and order.
- [ ] **Step 4: Run** `./gradlew :desktop:test --offline`. Expected: PASS.
- [ ] **Step 5: Commit** `feat(desktop): server rail, channel list and member pane`

### Task A5: New layout, phone

**Files:**
- Create: `android/src/main/kotlin/app/mjolnir/android/ui/ServerDrawer.kt`, `android/src/main/kotlin/app/mjolnir/android/ui/MembersSheet.kt`
- Modify:
  - `ui/MjolnirNav.kt`: the drawer replaces the Spaces/Chats bottom tabs. The remaining bottom bar holds Home, the current space and Settings.
  - `ui/ChatListScreen.kt`, `ui/ChatViewModel.kt`: the list for the selected space, split into Text channels and Voice.
  - `ui/SpacesScreen.kt`: space settings move behind the space name.
  - `ui/VoiceUi.kt`: room participants are shown inline in the list.
- Test: `android/src/test/.../LayoutViewModelTest.kt`; update `ChatViewModelTest`.

**Interfaces:**
- **Consumes:** A1, and the existing view models.
- **Produces:**
  - `class LayoutViewModel`, with `selectedSpace: StateFlow<String?>`, `spaces`, `unreadBySpace` and `voiceBySpace`.
  - Composables:
    - `ServerDrawer`: Home and the space icons as a vertical rail, with the selected space's channel list beside it, following the PhoneServer artboard.
    - `MembersSheet`: a bottom sheet, Online first.
  - **Home** (PhoneHome artboard): Send, Caught, My devices and Guest room.

- [ ] **Step 1: Write the failing tests** in `LayoutViewModelTest`:
  - `selectedSpaceRemembered`
  - `unreadBySpaceSumsChannels`
  - `voiceBySpaceListsPeople`
  - `homeWhenNoSpaces`

  In `ChatViewModelTest`: `listSplitsTextAndVoice`.
- [ ] **Step 2: Run** `./gradlew :android:testDebugUnitTest --offline`. Expected: FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** `./gradlew :android:testDebugUnitTest :android:lintDebug --offline`. Expected: PASS.
- [ ] **Step 5: Commit** `feat(android): server drawer, channel list and members sheet`

### Task A6: Check for updates on the phone

**Files:**
- Modify: `android/src/main/kotlin/app/mjolnir/android/update/UpdateFlow.kt`, `ui/SettingsScreen.kt`
- Test: `android/src/test/.../UpdateFlowTest.kt` (extend)

**Interfaces:**
- **Consumes:** `Updater.checkNow(): CheckResult` (`relay-client/.../Updates.kt:237`), and the existing banner and install flow.
- **Produces:**
  - `UpdateFlow.checkNow()`, which bypasses `StartCheckGate`.
  - `val lastCheck: StateFlow<String?>`, holding the copy `Checking…`, `Up to date ({version})`, `Update available: {version}` or `Couldn't check for updates`.
  - Settings shows a "Check for updates" row with that line under it. An Available result also raises the existing banner.

- [ ] **Step 1: Write the failing tests:**
  - `checkNowIgnoresStartGate`
  - `upToDateLine`
  - `availableRaisesBanner`
  - `failureLine`
- [ ] **Step 2: Run** `./gradlew :android:testDebugUnitTest --tests '*UpdateFlow*' --offline`. Expected: FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** the same command. Expected: PASS.
- [ ] **Step 5: Commit** `feat(android): check for updates button`

### Task A7: Docs and full check

**Files:**
- Modify: `README.md` (accounts, the new layout and Check for updates), `docs/manual-verification.md`

- [ ] **Step 1: Update the README feature list and usage.**
  - Sign-in, forgotten PIN (ask a space admin), and the new layout.
  - Never "Synology"; say "your relay host".
- [ ] **Step 2: Add manual checks to `docs/manual-verification.md`:**
  1. Update the relay first: old apps say "Update the app", and a new app before the relay update still works.
  2. Create an account on the PC and sign in on the phone: one member, and spaces and chats appear on both.
  3. Five wrong PINs give the lockout message.
  4. A space admin resets your PIN: both devices are signed out, and the notice appears at sign-in.
  5. Joining voice on the phone moves you off the PC ("Moved to your other device").
  6. Dots stay green while either device is open.
  7. The rail, channel and voice sections, and the member pane look like the board.
  8. Phone: the drawer and members sheet.
  9. Check for updates on the PC (Settings and tray) and on the phone (Settings).
- [ ] **Step 3: Run** `MJOLNIR_BUILD=999 ./gradlew check :android:lintDebug :android:assembleDebug --offline --rerun-tasks`. Expected: BUILD SUCCESSFUL.
- [ ] **Step 4: Commit** `docs: accounts, layout and update checks`
