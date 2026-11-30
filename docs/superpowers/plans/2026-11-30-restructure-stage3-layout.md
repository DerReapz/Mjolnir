# Restructure Stage 3: Layout Implementation Plan

> **For agentic workers:** this plan is executed with superpowers:subagent-driven-development, **adapted per the owner's instruction**: no per-task reviews. Each implementer does TDD and runs focused tests, then commits. Review happens once, at the end of the stage. Steps use checkbox (`- [ ]`) syntax.

**Goal:** The PC and the phone look like the owner's four locked designs, using the features from stages 1 and 2: servers, categories, roles, locks, Away, friends, DMs and calls.

**Architecture:** UI only. Relay, protocol and shared-client behaviour stay the same. Existing composables and view models are extracted and recomposed into the new shells, not rewritten.

**Tech Stack:** Compose Desktop, Jetpack Compose.

**Spec:** `docs/superpowers/specs/2026-11-30-restructure-design.md` section 4. The visual reference is the four locked artboards:
- `DesktopServer.dc.html`
- `DesktopHome.dc.html`
- `PhoneServer.dc.html`
- `PhoneHome.dc.html`

These are on the design board (https://claude.ai/artifact/1icxaRRXueAkghY1UxXpa3). Local copies are in `/tmp/claude-0/-home-user-Mjolnir/aeccbdec-3384-51c0-9957-1bd1cdc45c10/scratchpad/board/project/`. `PhoneVoice.dc.html` is the reference for the phone voice screen.

## Global Constraints
- **Match the images.** Keep the artboards' order, grouping, labels and copy. The colours come from the existing `ForgeTheme` tokens (accent `#F5A524`, the dark surfaces, green for online, yellow for away, red for unread badges), not new hex values.
- **"Server" everywhere.** Every user-visible "space" becomes "server", through shared `Messages`.
- **Kept features:**
  - The Send tab (Send/Received/Devices/Guest room) stays.
  - Check for updates stays: PC Settings plus the tray, and the phone's You → About.
  - Voice clarity settings stay.
  - Account screens stay.
- **Old relays:** in device mode, or on a relay below protocol 4, features that need a newer relay are hidden. Friends and DMs are hidden below protocol 4. Server features are hidden below protocol 3. The layout still works with what is available.
- **Accessibility:** every icon button has a content description. Hit targets are at least 44 px/dp.
- **Builds:** always `MJOLNIR_BUILD=999 ... --offline`. Never skip or disable tests. Never write "Synology".

## Review Focus (for the end-of-stage review)
1. **Nothing lost.** Every feature from before stage 3 can still be reached in the new layout: chats, channels, voice, voice clarity, server settings, invites, roles, friends, DMs, calls, Send, Received, devices, guest room, account, Check for updates, licences.
2. **Narrow windows and small phones.** On the PC at 800×600, the member pane hides and nothing clips. A 360 dp phone has no clipping.
3. **Older relay or device mode.** The layout degrades: no Friends tab below protocol 4, no server settings below protocol 3.
4. **Live updates.** Badges, unread dots, voice participants, presence dots and friend requests update without reopening screens.
5. **The images.** The PC screenshots match DesktopServer and DesktopHome in structure and copy.

---

### Task L1: PC layout
**Files:**
- Create: `desktop/.../ui/shell/Rail.kt`, `ServerView.kt`, `ChannelColumn.kt`, `MemberPane.kt`, `HomeView.kt`, `UserPanel.kt`
- Modify: `ui/MainWindow.kt` (the new shell replaces the Sidebar tabs), `ui/ChatsTab.kt` (extract the conversation pane), `ui/VoicePanel.kt` (the "Voice connected" bar plus the user panel), `ui/FriendsTab.kt` (it becomes the Home centre), `ui/ServerSettings.kt` (opened from ▾), `ui/SettingsTab.kt` (opened from the user panel's gear), `AppController.kt` (`selectedServer`, null meaning Home)
- Test: `desktop/.../LayoutTest.kt`; update the existing UI tests' selectors

- [ ] **Step 1:** Write the failing tests:
  - `railHomeServersPlusSendWithBadges`
  - `serverViewCategoriesChannelsVoiceParticipants`
  - `voiceConnectedBarAndUserPanel`
  - `conversationHeaderOpenAndLockedCopy`
  - `memberPaneRoleGroupsOnlineOffline`
  - `memberPaneHidesBelow1000`
  - `homeFriendsTabsDmsActiveNow`
  - `sendAndSettingsStillReachable`
  - `degradesOnOlderRelay`
- [ ] **Step 2:** Run them. Expected: FAIL.
- [ ] **Step 3:** Implement. Match DesktopServer and DesktopHome.
- [ ] **Step 4:** Render screenshots of the server view and Home at 1280×800 (Compose Desktop offscreen rendering with sample data). Save them as `scratchpad/stage3-desktop-server.png` and `scratchpad/stage3-desktop-home.png`.
- [ ] **Step 5:** Run `MJOLNIR_BUILD=999 ./gradlew check :android:lintDebug --offline`. Expected: PASS.
- [ ] **Step 6:** Commit `feat(desktop): new layout (rail, server view, member pane, home)`.

### Task L2: Phone layout and docs
**Files:**
- Create: `android/.../ui/shell/BottomNav.kt`, `ServersScreen.kt`, `MessagesScreen.kt`, `YouScreen.kt`, `MembersSheet.kt`
- Modify: `ui/MjolnirNav.kt` (the bottom navigation replaces today's tabs), `ui/ChatListScreen.kt`/`ChatViewModel.kt`, `ui/FriendsScreen.kt` (Messages), `ui/SettingsScreen.kt` (it moves under You), `ui/VoiceUi.kt` (PhoneVoice look)
- Docs: `README.md` (new layout description and wording), `docs/manual-verification.md` (the screens match the four images; every feature is reachable)
- Test: `android/.../LayoutViewModelTest.kt`; update the existing view model tests

- [ ] **Step 1:** Write the failing tests:
  - `bottomNavFourTabs`
  - `serversRailAndChannelList`
  - `voiceRoomAvatarsNamesCount`
  - `membersSheetOnlineCount`
  - `messagesRequestsActiveNowDmsMissedCalls`
  - `youHoldsSettingsAndUpdates`
  - `degradesOnOlderRelay`
- [ ] **Step 2:** Run them. Expected: FAIL.
- [ ] **Step 3:** Implement. Match PhoneServer, PhoneHome and PhoneVoice.
- [ ] **Step 4:** Run `MJOLNIR_BUILD=999 ./gradlew check :android:lintDebug --offline`. Expected: PASS.
- [ ] **Step 5:** Commit `feat(android): new layout (bottom nav, servers, messages, you)`, plus a `docs:` commit.

## End of stage
1. One opus whole-stage review with the Review Focus list, comparing the PC screenshots with the artboards.
2. One fix wave.
3. One scoped re-review.
4. Run `MJOLNIR_BUILD=999 ./gradlew check :android:lintDebug :android:assembleDebug --offline --rerun-tasks`.
5. Show the owner the screenshots, then ask for "push main" (stages 2 and 3 together).
