# Mjolnir: checks that need real hardware

Every automated test passes (server, relay-client, desktop, Android unit tests, lint, APK and MSI builds in CI). These checks need a deployed relay, a Windows PC and an Android phone, so they couldn't run in the build environment.

## Before you start
1. Deploy the relay (README → *Deploy the relay to Fly.io*, including `fly deploy --ha=false`). Optionally set up Firebase (README → *Enable phone notifications*).
2. Install the MSI from the CI run's `windows` artifact, and the APK from the `mjolnir-apk` artifact.
3. The Windows-only checks can run before the phone app exists, using `scripts/fake-phone.ps1`.

## The checklists
The step-by-step lists are in the plan (`docs/superpowers/plans/2026-11-18-mjolnir.md`):
- **Windows tray app:** Task 13, Step 7 (14 checks)
- **Explorer *Send to*:** Task 14, Step 5 (4 checks)
- **Phone throw screen:** Task 18, Step 5 (12 checks); item 11 is confirmed in Task 19
- **Phone background throwing / Wi-Fi rule:** Task 19, Step 5 (6 checks)
- **Phone receiving:** Task 20, Step 5 (7 checks)

## Any-device pairing
Needs two devices of each kind where noted (use a second PC or phone, or the fake phone for the Windows-only parts).
- **PC to PC:** on PC A choose *Pair a device…* and show a code; on PC B enter it. PC A shows `Pair with {name}?`; *Accept* gives `Paired with {name}` on both. PC B does not link before PC A accepts. Send a tab and a file from each PC to the other.
- **Phone to phone:** on phone A open Devices, *Pair a device*, *Show a code* (shows `XXX-XXX` and `Expires in m:ss`); on phone B choose *Enter a code*. Phone A shows `Pair with {name}?`; *Accept* gives `Paired with {name}`. Throw a link and a file from each phone to the other; the throw target list labels it `Phone`.
- **PC and phone, both directions:** show a code on the phone and enter it on the PC, then the reverse.
- **Reject and expiry:** *Reject* shows a fresh code on the code-showing device and the other shows `{name} said no.`; leave a code until it expires and check *Get a new code*. Double-tap *Accept* and check the device is paired once.
- **Leaving the view:** leave the Show a code view on the phone, then enter its code from another device; no dialog appears and the entering side eventually reports the code expired.

## Extra points the code reviews asked to confirm on a device
- **Start at sign-in:** the Run-key value is stored *quoted* (`"C:\…\Mjolnir.exe" --background`) so paths with spaces launch; `--background` keeps the window closed at sign-in, while the Start menu shortcut (no flag) opens it, also when Mjolnir is already running.
- **PC sleep:** after the PC sleeps and wakes, tabs thrown while it slept open on their own within about a minute (OkHttp ping + heartbeat).
- **Share + rotate:** share a large file to the phone and rotate it during the import; the file still lands in the tray.
- **Hammer animation:** the flying hammer starts exactly where the button's hammer is, and flies off the top of the screen.
- **Phone folders:** a folder name containing `%` or `_` gets a unique name (`Photos (1)`) when sent twice (MediaStore query).
- **Long names:** a file named with ~100 CJK characters or emoji saves on the phone.
- **Android 14+:** the "Receiving…" / "Throwing…" progress notification appears while large files transfer.
- **Icons:** the tray icon is visible on both dark and light taskbars; the launcher icon looks right with themed icons on (Android 13+).

## Main window
Real-desktop checks that automated tests could not cover (Windows PC with a paired phone or the fake phone).
- **Tray click:** clicking (or double-clicking) the tray icon opens the main window; so does *Open Mjolnir* in the tray menu.
- **Tray menu:** it contains *Open Mjolnir*, *Send to device…*, *Open received files* and *Quit Mjolnir*. *Send clipboard to {name}* appears between *Send to device…* and *Open received files* only once a device has been sent to.
- **Close hides:** closing the window hides it to the tray and Mjolnir keeps receiving. With *Keep running in the tray when I close this window* off, closing quits Mjolnir.
- **Paste and drop:** Ctrl+V pastes and drag-and-drop works anywhere in the window (not only on the drop area), for links, files and images.
- **Second launch:** launching Mjolnir again, or Explorer *Send to* → *Mjolnir*, brings the existing window to the front on the Send tab with the items already added.
- **Photo preview:** the Send preview shows a photo's dimensions.
- **Status:** the Send area's status line shows *Relay connected*; disconnect the network and it changes to *Connecting…*, then back to *Relay connected* when the network returns.
- **Test button:** in Settings → Connection, *Test* with a bad address fails within 5 s; with the right address it reports success.
- **Rename on the PC:** Send → Devices → *Rename…* updates the Send cards and notifications; the new name survives a restart.
- **Rename on the phone:** the phone's Send → Devices → Rename updates the phone's throw target selector.
- **Received tab:** it lists the last 100 items, newest first.

## Servers (device mode or protocol 2)
Needs three devices (any mix of PCs and phones, call them A, B and C) on one relay, plus A's own phone that is paired with A but not in the server.
- **Create and invite:** on A, the rail's **+** → *Create a server* "Friends". Choose *Invite people* and enter the code on B with **+** → *Join a server*; A shows `{B} wants to join Friends`; *Accept* gives `Joined Friends` on B. Repeat for C. All three member lists show A with `· admin`.
- **Send within the server:** B sends a tab and a file to C from the card under the Friends heading. C's notification reads `Caught … from B · Friends`; the PC's Received row reads `B · Friends · 2m` and the phone's reads `from B · Friends · 2m`.
- **Privacy:** A's phone is not in the server, so it never appears for B or C, and B and C never appear under it unless it joins.
- **Paired and in a server:** pair A and B privately; B shows once, under *My devices* on A, and a send from there carries no server label.
- **Mismatched codes:** entering a server invite under *Pair a device* shows `That's a server invite. Use Join a server.`; a pairing code under *Join a server* shows `That's a pairing code. Use Pair a device.`
- **Remove during a send:** start a large file from B to C, then on A *Remove* C. The send already accepted by the relay completes; a new send from B to C is refused and C disappears from B's list (and B from C's).
- **Leave:** C rejoins, then uses the server menu → *Leave server*; C disappears from everyone's lists. A cannot leave while admin until it uses *Make admin* on B or deletes the server.
- **Delete the server:** on A choose the server menu → *Delete server*; PCs show `Friends was deleted.`; phones show `You're no longer in Friends.` when they next open the Servers tab or Send. The group heading disappears from Send and *Throw to*.
- **Take over:** unit-tested only. The 30-day silence threshold is on the relay clock, which cannot be shortened with an environment variable, so it is not checked on devices.

## Servers: categories, roles, invite links and Away

Needs the protocol 3 relay. A is the admin of "Friends"; B and C are signed in to their own accounts.

- **Invite link:** on B (not the admin), *Invite people* → *Expire after* `30 min`, *Max uses* `1` → *Create link*, *Copy link*. C pastes it into **+** → *Join a server* and sees `Joined Friends` at once (no approval). Opening the link in a browser shows `Join Friends in Mjolnir` with the code.
- **An invite link expires and runs out of uses:** a second person using that 1-use link gets `This invite has expired`. Make a link with *Expire after* `30 min`; after 30 minutes it also gives `This invite has expired`, and the browser page reads `This invite has expired`. *Revoke* on a fresh link has the same effect at once.
- **Categories:** on A, the server menu → *Server settings* → *Categories*: create "Tabletop", move it up, *Move to…* a channel and a voice room into it. Every device lists `▾ TABLETOP` above `▾ GENERAL` in Friends' channel column with those items under it. Tap the heading on the phone: it collapses to `› TABLETOP`, and stays collapsed after the app restarts (the PC keeps its own state). Deleting a category that still holds something says `Move or delete this category's channels and voice rooms first.`
- **A D&D role reveals a locked category:** on A, *Roles* → *New role* "D&D", then *Lock…* "Tabletop" to D&D. B and C no longer see Tabletop, its channel or its voice room (no unread count, no notification from it); A sees it with 🔒. Give B the D&D role under *Members*: Tabletop appears on B's phone and PC at once, with 🔒. Take the role away: it disappears again, and B drops out of its voice room.
- **Kick someone on a lock list:** *Lock…* a channel to B by name, *Kick* B, then open *Lock…* on it again: B isn't listed and *Save* works. B rejoins with a new link: the channel stays hidden from B.
- **Permissions:** give C a role with *Kick members*, below D&D: C sees *Server settings* with only *Members* and *Invites*, can kick someone with no role, and has no *Kick* for B (above C). A role with *Delete others' messages* lets its holder delete B's message.
- **Member list:** the PC's member pane and the phone's *Members · {n} online* sheet show `ADMIN — 1`, a heading for each role shown separately, then `ONLINE — n` and `OFFLINE — n`, names in their role's colour.
- **Away appears after 10 min idle:** with only B's PC running, leave it without input for 10 minutes: A's member list shows B with a yellow dot and `Away · active 10m ago`. Move B's mouse: B is `Online` again. Put B's phone app in the background while B uses the PC: B stays `Online`. B in a voice room is never away.
- **Older relay:** against a protocol 2 relay, the apps show *Join a server* with the admin's 5-minute code, no categories and no *Server settings*; the phone has no Messages tab and the PC no Home.

## Layout (stage 3)
Needs a PC and a phone on a protocol 4 relay, signed in, in two servers with channels, a voice room and a friend; then the same against a protocol 2 relay (or device mode).
- **The screens match the four images:** the PC's server view and Home match DesktopServer and DesktopHome (rail with Home, servers and **+**, Send at the bottom; channel column with categories, `#` channels, voice rooms with `n/8` and the people inside; *Voice connected* bar; user panel; conversation header and `Message #name`; member pane; Home's *Find a conversation*, Friends, DIRECT MESSAGES and *Active now*), and the phone's Servers, Messages and voice screen match PhoneServer, PhoneHome and PhoneVoice (bottom navigation Servers / Messages / Send / You; rail beside the server's column with *Members · n online*; *Friend requests*, ACTIVE NOW and DIRECT MESSAGES with last lines, times, missed calls and red badges; voice tiles, Sound, Deafen / Mute / Leave voice), in order, grouping, labels and copy.
- **Every feature is reachable:** from the new layout reach chats, channels, voice rooms and the voice screen, voice clarity settings, Server settings (Categories, Roles, Invites, Members), Invite people, member actions (Make admin, Kick or Remove, Reset PIN), friends and requests, DMs and group DMs, calls (including the full-screen ringing screen on the phone and the in-app ringing card), Send, Received (phone: Send → Received), Devices and pairing, the Guest room, the account screens (display name, Change PIN, Sign out, My devices), Check for updates (PC Settings and the tray; phone You → Check for updates and You → About) and the open-source licences.
- **Narrow windows and small phones:** at 800×600 the PC's member pane and *Active now* hide and nothing clips; on a 360 dp phone the rail, the channel column, Messages, You and the voice screen show without clipping.
- **Live updates:** with both apps open, a new message raises the rail and bottom-navigation badges and the channel's unread dot, a friend request raises the Home badge and the *Friend requests* count, someone joining a voice room appears under it, and presence dots change, all without reopening a screen.
- **Older relay or device mode:** no Home, Friends or Messages tab; no Server settings, categories or invite links below protocol 3 (*Invite people* shows the admin's code); Send, Received, Devices, Guest room and You work as before.
- **"Server" everywhere:** no screen, menu or message says "space".

## Friends, DMs and calls
Needs the protocol 4 relay, a PC (A), a phone (B) signed in to B's account, and a PC (C) signed in to the same account as B. Firebase set up for the phone call checks with the app closed.
- **Friend request accepted:** on A, Home → *Friends* → *Add Friend*, B's username → *Send request*: `Friend request sent`. On B, the Messages tab's *Friend requests* card shows the count (and Home on the rail a badge); *Pending* lists `{A} wants to be friends`; *Accept*. A appears under *All* on B and B under *All* on A.
- **Friend request declined:** repeat with a fresh account D: *Decline* on D removes the request on both sides; D isn't listed as a friend. A username that doesn't exist gives `No one with that username accepts friend requests`.
- **Block:** on B, A's ⋯ → *Block* → confirm. A leaves B's friends and shows in B's *You → Account → Blocked*. A sending B a new request gets `No one with that username accepts friend requests` (the same as an unknown name); A's sends in the old DM fail with `You can only message friends`; A's *Call* never rings B. *Unblock* on B takes A off the list (they are not friends again until a new request).
- **DM with a file:** with A and B friends again, *Message* on B opens the DM `A`, listed under *Direct messages*. Send text and a photo or file from each side; both show inline, *Download* works, and B's notification with the app closed reads `{A}: …`.
- **Call answered:** A taps *Call* in the DM: A sees `Calling {B}…`; the phone (screen locked) wakes to `{A} is calling` over the lock screen, and C shows its ringing window. *Accept* on the phone: C stops ringing at once, the two hear each other, and the phone's voice notification keeps the call going with the screen off. After *Leave*, both see `Call ended · m:ss` in the DM.
- **Call missed:** A calls, nobody answers for 30 seconds: the ringing stops everywhere, B's DM shows `Missed call` and A's shows `No answer`. *Decline* on the phone's notification gives the same lines at once.
- **Call answered on the other device:** A calls; *Accept* on C (the PC). The phone's full-screen call screen and notification go away at once and the phone doesn't join.
- **Background phone stays Away:** with B's app in the background (and C closed), A sends B several DM messages: B stays `Away` (not `Online`) on A and B's *Last seen* doesn't move; then A calls: the phone rings, and B still doesn't show as online until the app is opened.
- **Group call notification:** in a group DM of A, B and C's account plus another friend, A taps *Start call*: C shows a tray notification `{group}: Call in progress · Join` and the phone (app closed) a normal notification with *Join* (no ringing, no full-screen screen). *Join* on the phone opens the group DM and joins the call. A's own devices get no notification.
- **Relay restart during a call:** with a group call going and A ringing B, restart the relay: after the apps reconnect, *Call in progress · Join*, `Calling {B}…` and the ringing are gone on every device.
- **Old private chats show as group DMs:** on a relay updated from protocol 3, a private chat B was in shows under *Direct messages* as "{its name} (from {server name})" with its members, history and files, and is gone from the server's chat list. Its members can rename it, *Add people* and *Leave chat*; nobody can delete it.

## Chats (text)
Needs two PCs (A, B) and a phone (C) in one server, with A as the server admin (so A can be the non-member admin in the moderation check). The relay must be the updated one.
- **Typing on the phone:** tap the message box in a chat. The chat name and messages stay where they are, the keyboard slides over the bottom of the messages, and the message box sits right on top of the keyboard with no gap. Closing the keyboard shows the newest messages again.
- **Create and invite by the owner:** on B, the server menu → *New chat…*; *Invite…* C. No approval step: C sees `You're invited to {chat}` and taps *Join*. The chat appears in the server's channel column on C.
- **Invite by a member:** on C, *Invite…* A. B (owner) sees `C wants to add A`; *Approve* then A sees the invite and taps *Join*. Repeat with *Deny* and check A never sees an invite. Check *Decline* on an approved invite. The invitee gets no event or invite before the owner approves. An invite also goes away when the invitee or the inviter leaves the server (it expires after 7 days otherwise).
- **Send:** each device sends text and a link; the link is clickable. Send an emoji-only message and a message near 4,000 characters; one over the limit shows `That message is too long (4,000 characters at most).`
- **Mentions:** type `@`, pick a name; the receiver gets `{name} mentioned you in {chat}: …` and an `@` marker in the list. Type a name without picking: nobody is notified.
- **Seen and read:** with C's screen off, B's latest message shows `Seen by C`; open the chat on C and it becomes `Read by C`, then `Read by everyone`. *Info* shows per-person times.
- **Edit and delete:** edit a message (`(edited)` appears everywhere); delete one (`Message deleted`). PC: ⋯ menu (*Download* too on a message with attachments); phone: long-press (*Download* on a message with attachments, *Share…*, *Edit*, *Delete*, *Info*).
- **Admin view and moderation:** the server admin who is not a member sees the chat, can read it and sees `You see this chat as the server admin. Join to write in it.`; delete a message and remove a member as admin (`Removed by the server admin`), rename the chat and delete a chat; the admin cannot edit another person's message. Join directly (no approval) to post.
- **Owner hand-over:** the owner cannot *Leave chat* (`Make someone else the owner to leave.`); *Make owner* on another member, then leave. The owner has no way to remove another member (only the admin does); the owner can *Delete chat* at any time.
- **Removed from the server:** remove a member from the server; the chat disappears for them.
- **Phone notifications, app closed:** with the app swiped away, a message and a mention both notify the phone.
- **Offline catch-up:** turn the phone's network off, send several messages from a PC, restore the network; the chat catches up in order.

## Channels and online status
Needs a PC (A, admin), a phone (B) and, for the late-joiner check, a third device (C), all on the updated relay and apps.
- **`#general`:** create a new server on A. Its channel column shows `# general`, and B (once in the server) sees it and can post there; A sees B's message.
- **Late joiner and history:** post a few messages in `# general`, then add C to the server. C sees `# general` with that history.
- **More channels:** *New chat* → *Channel* → `Channel name` creates one that every member sees at once; private chats stay under `Private chats` (an empty section's label is hidden).
- **No invite or leave:** a channel's settings have no *Invite…*, *Leave chat*, *Make owner* or *Remove*, and show `Everyone in {server} can see this channel.` Deleting asks `Delete #{name}? Everyone in {server} loses its messages.`
- **Mute:** on B, *Mute* a channel: it shows `Muted` with a grey unread count and a new message doesn't notify; an @mention of B still does. *Unmute* restores notifications.
- **Online dot:** the server's member list (the PC's member pane, the phone's *Members · n online* sheet) and a channel's member list show a green dot and `Online` for connected devices. Close the app on C: within about 30 s its dot goes grey and shows `Last seen just now`, then `Last seen 1m ago` a minute later.
- **Old app:** an app from before this feature still lists a channel as a normal chat (and can read and post in it).

## Voice rooms
Needs two PCs (A, B) and a phone (C) in one server, plus a spare device or enough accounts to fill a room; all on the updated relay and apps. Use headphones on the PCs.
- **Windows microphone access:** on each Windows PC, *Settings → Privacy & security → Microphone → Let desktop apps access your microphone* must be on; otherwise the PC joins but sends only silence.
- **Lounge:** every device sees the `Lounge` voice room in the server's channel column. Everyone who joins hears everyone else.
- **Rings:** the speaker's ring lights up on every device while they talk and goes out when they stop.
- **Push-to-talk on the PC:** on A, hold `` ` `` (the window focused, not typing in a text box): B and C hear A; release and they don't. Repeat holding the on-screen button. Switch to *Open mic* and back; the headphones hint `Use headphones to avoid echo` shows (on the PC only; the phone never shows it).
- **Phone with the screen off:** join on C, lock the screen: voice continues and the notification `Mjolnir voice — Lounge` stays.
- **Notification actions:** *Mute* on the notification mutes C (others stop hearing C); *Leave* leaves the room and dismisses the notification.
- **Muted icon:** mute A: 🔇 shows next to A on B and C as well as on A; unmute and it goes.
- **Speaker:** C uses the loudspeaker; plug in a wired headset or connect a Bluetooth headset during the call and the sound moves to it; disconnect it and the sound goes back to the loudspeaker.
- **Full room:** with 8 people in `Lounge` (or the limit set by `MJOLNIR_MAX_VOICE`), a 9th sees `Lounge is full (8/8)`. Quickest on a test relay started with `MJOLNIR_MAX_VOICE=2`: A and B join, C sees `Lounge is full (2/2)`.
- **Quitting:** quit A from the tray while in a room: B and C see A leave at once (not 10 s later).
- **Reconnect:** turn C's Wi-Fi off and on: it shows `Reconnecting…` and rejoins by itself. Off for more than 30 s shows `You left Lounge (connection lost)`.
- **Removed from the server:** remove C from the server; C drops out of voice.
- **Manage:** create a room with *New voice room*; its creator and the admin can rename and delete it (`Delete {room}? Anyone in it is disconnected.`), another member cannot. On a relay with servers, a member without *Manage channels* sees neither *New voice room* nor *New chat* → *Channel*.
- **Old app:** an app from before this feature ignores voice and keeps working normally.

## Voice clarity
Needs a Windows PC (A) with speakers, a second device (B) to listen, and a phone (C); all in one voice room. Voice settings are in *Settings → Voice* on the PC (the user panel's gear) and *You → Voice settings* on the phone (also via *Change* on the voice screen).
- **Echo on speakers:** A with no headphones, speakers up, *Open mic*: B hears little or no echo of B's own voice. Echo reduction *Auto* shows an `Auto · {n} dB` value after a few seconds of B talking.
- **Noise:** type loudly and run a fan behind A's speaker while A talks: B hears the voice without the typing and fan.
- **Slider:** with noise removal *Auto* off, moving *Strength* audibly changes what B hears (0% leaves the noise, 100% removes most of it). Turn *Auto* on: the label shows `Auto · {n}%` and moves with the room's noise.
- **NVIDIA Broadcast:** with NVIDIA Broadcast installed, it is selectable under *Microphone* (the hint `Using NVIDIA Broadcast or Krisp? Pick it here, and you can turn Mjolnir's noise removal off.` shows under the list); with it chosen, B hears A normally.
- **Unplugged headset:** pick a USB or Bluetooth headset as A's microphone, join, then unplug it mid-call: `{device} isn't available — using the Windows default.` appears and the call continues on the default microphone. (On some Windows drivers an unplugged device goes silent instead of reporting that it is gone: then pick it again in *Settings → Voice*.) Unplug the speaker the same way: the call goes on through the default speaker.
- **Test microphone:** in A's *Settings → Voice*, *Test microphone*: `Your microphone` and `What others hear` both move when A talks. Repeat on C. During a call *Test microphone* is not available (the call has the microphone).
- **Phone, quiet speaker on open mic:** on C (open mic), speak quietly from arm's length with noise removal on: B still hears C, and the first word of each sentence isn't clipped.
- **Phone, noise removal:** on C, typing or a fan nearby is removed from what B hears; the strength slider and Auto behave as on the PC.
- **Phone, echo section hidden:** on a phone with built-in echo cancelling, *You → Voice settings* shows *Noise removal* but no *Echo reduction*.
- **Old phone, echo section shown:** on an old phone with no echo canceller, *Echo reduction* is shown and works.
- **Licences:** on C, *You → About → Open-source licences* lists RNNoise (BSD-3-Clause); on A, *Settings → Open-source licences* opens a folder that includes `LICENSE-rnnoise.txt` and `LICENSE-concentus.txt`.
- **CPU:** a 10-minute call on a mid-range phone with noise removal on: no stutter. If it did stutter, `Noise removal paused to keep your audio smooth.` shows, the slider area reads `Paused for this call`, and the setting is unchanged afterwards.

## Chat media
Needs two PCs (A, B) and a phone (C) in one chat, on the updated relay.
- **Send each kind from every app:** a photo, a GIF, a file and a folder from A, B and C. Photos and GIFs show as thumbnails; a file shows its name and `File · {size}`; a folder shows one `Folder · {n} files · {size}` bubble. Sends start immediately (no caption step).
- **GIF animates:** on A, B and C the GIF moves in the bubble and in the full-screen view.
- **Phone image view:** tap a photo on C; pinch-zoom works and double tap resets.
- **Download:** PC: ⋯ → *Download* saves to the save folder and says `Saved to {folder}`; the file opens. Phone: long-press → *Download* says `Saved to Downloads` and the file is in Downloads.
- **Share…:** on C long-press → *Share…* opens the system share sheet and the target app receives the file. Share a photo from another app into Mjolnir and choose *Send to a chat*.
- **Attach:** on C, *Attach* opens the system picker and several files can be chosen; on A, *Attach* accepts files and folders.
- **Drag and drop (PC):** drop files onto an open chat; they send to that chat, not to the Send tab. Copy files in the file manager, press Ctrl+V with a chat open; they send to that chat.
- **Ctrl+V with a dialog open (PC):** with files on the clipboard, open *New chat…*, *Invite…*, chat settings, a message's *Info* or a photo full-screen, and press Ctrl+V; nothing is sent to the chat.
- **Cancel a send:** on A and on C start sending a large file and choose *Cancel* under the sending bubble; the bubble goes away and the message never arrives on the others.
- **More than 20 files:** send a folder with over 20 files; it arrives as several messages (any text on the first).
- **Deleted message:** delete a message with a file on A; its bubble shows `Message deleted` everywhere and the file can no longer be downloaded or opened. Deleting a chat does the same for all its files.
- **Offline catch-up:** turn C's network off, send a photo and a file from A; restore the network; C shows both without reopening the chat.
- **Interrupted send:** on C start sending a large file, swipe the app away, and turn airplane mode on, then off; the send finishes and the message arrives.
- **Non-member:** a member of the server who is not in the chat cannot open its files.

## Chat video
Needs a PC (A), a second PC (B) and a phone (C) in one chat, on the updated relay. Playback and the Windows installer cannot be checked headlessly, so every item here is a manual check.
- **Installer:** install the `mjolnir-msi` artifact (about 74 MB, larger than before because it bundles JavaFX) on a clean Windows PC; Mjolnir installs, launches, and plays an MP4 inline.
- **Inline everywhere:** an MP4 recorded on C plays inline on A (after the download progress ring) and on C; on C it also plays full screen (±10 s, scrubbing, `Download`). A PC-sent MP4 plays on C and B.
- **Sound:** a video with audio plays with sound on the PC.
- **Portrait clip:** a portrait phone clip shows upright on A and C, both the thumbnail and the playback.
- **Download:** PC ⋯ → *Download* and phone long-press → *Download* both save the video, and it opens.
- **Unsupported file (PC):** send an HEVC or WebM file; A shows `Can't play this video here` with *Open in player*, which opens it in the default player.
- **One at a time (PC):** start a second video; the first stops.
- **PC pauses:** open a dialog (*Info*, *Invite…*) or the photo viewer over a playing video and it pauses; scroll it partly out of view and it pauses.
- **Leaving the chat:** leave the chat (another chat or tab); playback stops, on A and on C.
- **Phone long-press:** long-press a playing video on C; the sheet (*Download*, *Share…*) still opens, and the video pauses under it, under *Info* and in the viewer.
- **Full screen on the phone:** open full screen, rotate, close; no audio continues. Open full screen while paused: the frame shows. The position is kept when closing and reopening.
- **Background (phone):** with a video playing, switch to another app; it pauses.
- **Errors (phone):** turn airplane mode on mid-stream; it shows buffering, then `Video unavailable` with *Retry*; restore the network and *Retry* resumes.
- **Offline (PC):** with A offline, click a video not yet downloaded; it shows `Video unavailable` with *Retry*; reconnect and a click fetches and plays it.
- **Tray (PC):** close A's window to the tray while a video plays; it pauses.
- **Hostile name (PC):** post a file named `clip.exe` as a video (through the relay API); A shows `Can't play this video here` with no *Open in player*; ⋯ → *Download* still saves it.
- **Big background send:** send a video that takes over 10 minutes from C and leave the app; the "sending" notification stays and the send completes.
- **Old relay data:** a video from an older message (no thumbnail or duration) shows a plain video tile without a badge.

## Guest room
Needs the PC app, a phone with Mjolnir, and a second phone or computer with a browser and no Mjolnir (the guest). The relay must be reachable over HTTPS from the guest.
- **Open and scan:** on the PC, *Guest room* tab → *Open a guest room*; scan the QR code with the guest's phone. The guest page opens with nothing to install and the PC shows the guest as connected.
- **Send both ways:** send a file, a folder and a link from the PC to the guest (pick `Guest` under the *Guest room* group on the Send tab for the link; it appears on the guest page within about 3 s; the folder downloads as a `.zip` that opens). From the guest page send a file and a link back; they appear in the PC's list, and the link is not opened automatically.
- **Guest joined:** when the guest first opens the link, a `Guest joined` notification appears on the PC and on the phone (phone: with the Guest room screen closed too).
- **Downloaded:** after the guest downloads a folder's `.zip` (and a plain file), the PC and the phone both show `downloaded by guest` on that row, also when the phone's Guest room screen was closed during the download.
- **Drag and drop:** with a room open, drag files onto the PC Guest tab; they are sent to the guest. This could not be automated.
- **Resume:** close the guest tab and open the link again in the same browser; the page resumes with its items.
- **Second browser:** open the link in a different browser; it shows `This room is already in use.`
- **End room:** *End room* on the PC makes the guest page show "closed". Items sent to the guest are gone; what the guest sent you is still in the PC's Received tab.
- **From the phone:** repeat from Send → *Guest room* on the phone, using *Copy link* and *Share…* to pass the link to the guest.
- **Browser script:** `./gradlew :server:installDist && node server/src/test/e2e/guest.e2e.mjs` exercises the guest page in a browser.

## Updates
Needs the repository's phone signing secrets set (README → *One-time phone signing setup*), the relay running from the image with Watchtower (README → *Relay host auto-update*), a Windows PC and a phone. Install release `v1.0.N` on both, then merge another change to `main` so CI publishes `v1.0.N+1`.
- **First release:** the CI run on `main` creates the release `v1.0.N` named `Mjolnir 1.0.N` with `Mjolnir-1.0.N.msi`, `mjolnir-1.0.N.apk`, `server-all.jar` and `SHA256SUMS`; it is not a pre-release. `ghcr.io/derreapz/mjolnir-relay:1.0.N` and `:latest` exist for amd64 and arm64, and the package links to the repository. Make the package public once (Package settings → Change visibility) and check the relay host can pull it without logging in.
- **Without signing secrets:** a run on `main` without them warns in the run summary, attaches the debug APK and marks the release a pre-release; the apps do not offer it.
- **Banner:** with `v1.0.N+1` published, restarting the PC app and the phone app shows `Update available: 1.0.N+1` on both.
- **PC in place:** *Install* shows `Downloading update… {n}%`, then the MSI's progress window; Mjolnir quits and the upgrade replaces the old version (one entry in *Installed apps*, at 1.0.N+1). Relay address, device name, pairings, save folder and the Windows options are kept.
- **PC handover (Windows):** the app has fully exited before msiexec replaces its files (no "files in use" or restart prompt from the `/passive` install), and the tray icon disappears when it quits (no ghost icon left until the mouse passes over it).
- **Phone in place:** *Install* shows the download, then Android's install prompt; after *Install* the app is at 1.0.N+1 with pairings, chats and settings kept.
- **Phone, unknown sources round trip:** on a phone that has never allowed it, *Install* opens the system setting with `Allow Mjolnir to install updates, then tap Install again.`; allow it, go back, tap *Install* again and the install prompt appears.
- **Phone, prompt from the background:** tap *Install*, then leave the app before the download finishes; the confirmation prompt (or its notification) still appears and the install completes, and the app never stays stuck at `Installing…`.
- **Phone, dismissing the prompt:** cancel Android's install prompt; the banner returns to *Install* and a second tap shows the prompt again. Repeat on a phone from a maker that sends no install status when the prompt is dismissed (some OEM builds); returning to the app still lets you tap *Install* again.
- **Phone, real signature mismatch:** with a debug-signed build installed (the `mjolnir-apk` artifact from a branch run), update to a signed release; the app shows `Update failed: the update is signed differently. Reinstall once from the release page.` and does not hang. Uninstall, install the release APK, pair again; the next update installs in place.
- **Relay via Watchtower:** after `v1.0.N+1` is published, Watchtower (6-hour interval; restart the watchtower container to check sooner) replaces the relay container with the new image and keeps its data in `/data`. `curl https://<relay>/version` returns `{"version":"1.0.N+1"}`, and within seconds of their next request to the relay the apps (still on 1.0.N) show the update banner.
- **Update relay from the app:** set up README → *Update the relay from the app*, then restart the apps. Signed in as `MJOLNIR_ADMIN`, PC Settings (bottom) and the phone's You tab and About show the relay's version with *Update relay*; signed in as anyone else, a server admin included, they don't. *Cancel* does nothing. With nothing new, *Update* ends in `The relay is up to date (1.0.N)`. After the next release it shows `The relay is restarting…`, then `Relay updated to 1.0.N+1`.
- **Update relay, Watchtower down:** stop Watchtower and tap *Update relay*: `Couldn't update the relay. Check Watchtower on your relay host.` Start it again; `docker logs watchtower` still shows its next scheduled run.
- **PC idle in the tray:** with the PC app idle in the tray (no window open) on 1.0.N, let Watchtower update the relay to 1.0.N+1; the PC shows the update banner without any action on the PC.
- **Relay that needs a newer app (426):** point an app at a relay that answers `426` (`update_required`), e.g. the coming accounts relay, with a throw and a chat send with a file queued; the app shows `This relay needs a newer Mjolnir. Install the update.` and the update banner, and the queued sends are kept (not failed or dropped).
- **Relay older than the apps:** stop Watchtower and keep the relay on 1.0.N while the apps are on 1.0.N+1; the apps show `This version needs a newer relay.` once. Start Watchtower again: once the relay is on 1.0.N+1 the banner goes away.
- **Tampered file refused:** serve a release whose asset doesn't match its `SHA256SUMS` line (for example a fork's release with an edited `SHA256SUMS`, pointing a test build at it); *Install* ends in `Update failed: checksum mismatch. Try again.` and nothing is installed or left in the updates folder (`%APPDATA%\Mjolnir\updates` on the PC, the app's cache on the phone).

## Accounts and update checks
Needs the accounts relay, a Windows PC and a phone on the new version.
- **Update order:** update the relay first: an old app says "This relay needs a newer Mjolnir. Install the update."; a new app against the not-yet-updated relay still works without accounts.
- **One account, two devices:** create an account on the PC and sign in on the phone: one member, and the same servers and chats appear on both.
- **Lockout:** five wrong PINs show the lockout message.
- **Admin reset:** a server admin resets your PIN: both devices are signed out, and the notice appears at sign-in.
- **Queued sends across sign-outs:** queue a chat send with a file and a throw while offline, then have a server admin reset your PIN: Welcome shows, both sends stay and go once you sign in again. Queue them again and sign in as a different account instead: they are gone. After *Sign out of this device* they are gone too. Same on the PC and the phone.
- **Signed out in voice:** in a voice room, have an admin reset your PIN (or use *Sign out of this device*): the device leaves the room and shows Welcome, with no "You were removed" message.
- **Voice handover:** joining voice on the phone moves you off the PC ("Moved to your other device").
- **Presence:** dots stay green while either device is open.
- **Check for updates:** on the PC (Settings and the tray menu) and on the phone (You → Check for updates, and You → About), it reports up to date or finds the newer version.

## Clips, posters and the channel menu
Needs the relay and both apps on this version, a PC and a phone on Wi-Fi, and a server where one account has *Manage channels* and *Create invites* and another has neither.
- **Fast start:** send a 200 MB clip from one device; on the other, tap play: it starts within about 2 s on Wi-Fi, with no full download first. Seek to near the end: it plays from there within a second or two.
- **Instant replay:** play the same clip again (or after restarting the app): it starts at once, with the network off too.
- **Poster before play:** a clip sent from either app shows its sharp poster frame in the chat before play (a clip from an older app shows its small thumbnail).
- **Keep recent clips:** Settings → *Keep recent clips* → 512 MB: *Using …* drops to 512 MB or less; restart the app and the choice is kept.
- **Menu per permission (PC right-click, phone long-press):** with *Manage channels* and *Create invites*, a channel shows *New category*, *New text channel*, *New voice channel*, *Invite people*, *Pin to top*, *Edit channel*; a category heading shows the *New …* items, *Invite people*, *Edit category* and, for an empty category, *Delete category*; empty space shows only the *New …* items and *Invite people*. The account without either permission sees only *Pin to top* on a channel and no menu on a heading or empty space.
- **Defaults:** *New voice channel* on a channel in a locked category opens *New channel* on *Voice channel* with that category's lock hint, and the new voice channel lands in that category. The *New channel* link and a category's **+** open *New channel* on *Text channel*. *Invite people* opens the Invite window. *Edit channel* renames and moves the channel; *Delete* asks first.
- **Pins follow you:** pin two channels on the PC: they show in *Pinned* at the top, in that order, and within seconds on the phone signed in to the same account. Another person sees no change. Unpin on the phone: it goes from the PC too.

## The phone's Send tab and invite links
Needs a phone and another paired device, and a server where you may create invites.
- **Send button:** attach one image, pick the device, tap *Send*: a row appears under *On the way*, then the image arrives on the other device.
- **Swipe up:** the same with a hold on the hammer and a swipe up; one image arrives, not two. Repeat holding the hammer and flicking the phone.
- **Letting go:** hold the hammer and let go without moving: `Not sent. Swipe up or tap Send.` shows and nothing is sent. Slide the finger sideways off the hammer first: it stays armed until you lift.
- **Small phone:** the *Send* button is whole on screen, with at least one tray row above the hammer.
- **Invite link (PC and phone):** *Create link* shows the whole `https://…/i/…` link, wrapped if long; *Copy* reads *Copied* for a moment and pastes that exact link. Each link in the list below has its own *Copy*.

## Large files and the offline queue

Needs a relay with `MJOLNIR_MAX_STORAGE_MB` and `MJOLNIR_MAX_FILE_MB` raised (e.g. both `20480`) and `MJOLNIR_QUEUE_DAYS: "0"`.

- **Over 100 MB:** send a video over 100 MB from the phone to the PC and back. Both arrive and open. The phone copies a shared file into its own storage first, so it needs that much free space.
- **The apps follow the relay's limit:** set `MJOLNIR_MAX_FILE_MB` to `50`, redeploy and reopen the apps: a 60 MB file is refused with `(max 50 MB)`.
- **Offline PC:** quit Mjolnir on the PC, send it a photo and a link, restart the relay, then start Mjolnir: both arrive.
- **A download doesn't hold up the PC:** while the PC receives a file of several GB, call it from another account: it rings at once, and chat messages appear.

## Windows Share menu

Needs a release built with the `WINDOWS_SHARE_PFX_…` secrets. CI's `share-panel` job shares a link and a file through the real panel on Windows 11, with a stand-in for `Mjolnir.exe`; check the rest by hand.

- **Turn it on:** Settings → *Show Mjolnir in the Windows Share menu* → *Save*: Windows asks for an administrator. Answer *No*: the box unticks and a message says Windows needs an administrator's OK. Tick it again and answer *Yes*: `Saved`.
- **Share a tab:** in the browser press *Share* and pick *Mjolnir*: the window comes to the front on the Send tab with the link ticked and the last device selected; nothing is sent until *Send*. Repeat with Mjolnir closed.
- **Share a file** from Explorer the same way.
- **After an update** the entry still works and Windows doesn't ask again.
- **Turn it off:** Mjolnir is gone from the panel.
