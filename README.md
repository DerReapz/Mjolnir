# Mjolnir

## What Mjolnir is

Mjolnir sends browser tabs and files between your phone and your Windows PC through a small relay server that you host yourself. The relay holds a delivery until the other device picks it up (7 days unless you set `MJOLNIR_QUEUE_DAYS`), and the phone is woken by an optional Firebase "doorbell" push that carries no content.

## Pairing: any two devices

Any two devices can link: PC and phone, PC and PC, or phone and phone. Both apps have the same two ways in (*Pair a device…* on the PC's Send → Devices, *Pair a device* on the phone's Send → Devices):

- **Show a code:** the device shows a code like `K7M-2QX` with `Expires in m:ss` (*Get a new code* after it runs out). When the other device enters it, `Pair with {name}?` appears with *Accept* and *Reject*. Nothing links until you accept here.
- **Enter a code:** type the code shown on the other device, then wait for that device to accept.

Every pairing is accepted on the code-showing device. Once paired, each device lists the other as a send target (`PC` or `Phone`), so you can throw tabs and files in either direction.

Modules: `:protocol` (shared models), `:server` (the Ktor relay), `:relay-client`, `:desktop` (Windows app), `:android`.

## The layout

Both apps share one layout: servers on the left, friends and DMs at Home, and today's sending screens one tap away.

**PC** (the main window):

- **Rail** (far left): *Home* (chat bubble; its red badge counts unread DMs and friend requests), then one rounded icon per server with its unread count (a pill marks the open one), then **+** (*Add or join a server*), and at the bottom **Send** (paper plane), which opens Send, Received, Devices and Guest room.
- **Server view:** the server's name with ▾ (Server settings, Invite people, New text channel and New voice channel with *Manage channels*, Rename / Delete / Leave server, Take over as admin) and an invite icon; the categories with their `#` channels (bold with a dot when unread) and voice rooms (`n/8` and the people inside, a green ring on whoever speaks, a red icon on whoever is muted); the *Voice connected* bar while in voice (room · server, hang-up, Push to talk / Open mic); the user panel (avatar with status dot, name, status line, mic, headphones to deafen, gear for Settings).
- **Conversation:** `# name | Everyone in {server} can see this channel.` (locked: `Only {roles} can see this channel.`), Call / Invite… / ⋯, the members toggle, and the composer `Message #name`.
- **Member pane** (right): grouped by role, then `ONLINE — n` and `OFFLINE — n`; it hides below 1000 px of window width.
- **Home:** *Find or start a conversation* (finds a DM, group DM or channel, or starts a DM with a friend whose name matches), *Friends* (with its badge) and *DIRECT MESSAGES* (+ for a new DM or group DM) on the left: a DM shows the friend's avatar with their status dot and a second line only when there is one (`In voice: Lounge`, `Away · active 12m ago`); a group DM shows two members' avatars overlapped and `{n} Members`; an unread one is bold with a white mark at the left edge; the Friends tabs (Online, All, Pending, Add Friend) in the middle; *Active now* on the right.
- **Settings** (the user panel's gear): account, connection, voice, privacy, Check for updates and licences, as before. The tray menu still has its entries.

**Phone** (bottom navigation **Servers**, **Messages**, **Send**, **You**):

- **Servers:** the rail on the left (Home, which opens Messages; the servers; **+**) beside the selected server: its name with › (the server menu) and *Invite people*, the categories with channels and voice rooms (the avatars and names of the people inside and `n/8`), and *Members · n online*, which opens the member sheet (actions in each member's ⋯).
- **Messages:** *Add a friend* and *New message*, the *Friend requests* card with its count, *ACTIVE NOW* (friends online) and *DIRECT MESSAGES*, each with its last line, the time (or `Missed call · 18:40`) and its unread badge.
- **Send:** today's Send screen, with *Received*, *Devices* and *Guest room* beside it.
- **You:** your name and status, then *Account* (account, relay, device name, blocked people), *Voice settings*, *Send settings* (flick sensitivity, large files), *Check for updates* and *About* (version, licences). Today's Settings moved here.
- **Voice screen:** opens when you join a voice room or a call: the people in tiles (green border while speaking), the Sound line with *Change*, Push to talk / Open mic, and *Deafen*, *Mute* and *Leave voice*. *Back* keeps the call going.

On a relay below protocol 4, or in device mode, there is no Home, Friends or Messages tab; below protocol 3 there are no server settings, categories or invite links (the admin's invite code is used instead). The rest of the layout works as usual.

## Servers: shared groups

A server is a named group of devices (for example "Friends"). Any member can send to any other member without pairing with each of them. Your own paired devices stay private: server members never see them, and you choose which of your devices join which servers. A device can be in several servers. A device that is both paired with you and in a server with you appears once, under *My devices*.

- **Create:** the rail's **+** (*Add or join a server*) → *Create a server*, on the PC and on the phone's Servers tab. The name can be up to 40 characters. The device that creates a server is its admin.
- **Invite:** on a relay with servers (protocol 3), anyone whose roles include *Create invites* (everyone, unless the admin takes it away) chooses *Invite people* (the server menu, or the invite icon by the server's name). Pick *Expire after* (30 min, 1 h, 6 h, 1 day, 7 days or Never) and *Max uses* (1, 5, 10, 25, 100 or Unlimited), then *Create link*: the whole link shows with a *Copy* button. The link (`https://<your relay>/i/<code>`) or its 8-character code works until it expires, runs out of uses or is revoked; after that it reads `This invite has expired`. The Invites list shows each whole link with *Copy*, who made it, its uses and the time left, with *Revoke*. On an older relay (or in device mode) the admin's *Invite people* still shows a 5-minute code, used up when claimed.
- **Join:** choose **+** → *Join a server* and paste the link or code: you're in at once (`Joined {server}`), with no approval step. On an older relay *Join a server* takes the admin's code and waits for the admin to *Accept* or *Reject*.
- **Admin controls:** the admin can *Rename server* and *Delete server* (the server menu) and *Make admin* (with a confirmation) on another member (the member list's ⋯ on the phone, the member pane on the PC), and holds every permission below. The relay checks every request.
- **Server settings:** on a relay with servers, *Server settings* in the server menu (the server's name with ▾ on the PC, › on the phone) has the tabs your roles allow:
  - **Categories** (*Manage channels*): channels and voice rooms sit in categories, listed in order in the server's channel column. Create, rename, reorder (↑ ↓) and delete categories (only an empty one can be deleted), and *Move to…* another category, *Lock…* or *Delete* each text channel or voice channel (*Delete* asks first; deleting a voice channel disconnects anyone in it). Tap a category heading to collapse or expand it; each device remembers its own.
  - **Roles** (*Manage roles*): up to 25 roles, each with a name, one of 10 colours, *Show separately in the member list*, and permissions: *Manage channels*, *Manage roles*, *Create invites*, *Kick members* and *Delete others' messages*. A person's permissions are those of all their roles plus @everyone. Roles are ordered (↑ ↓); people with *Manage roles* or *Kick members* act only on roles and people below their own highest role. Nobody but the admin can give a role (to anyone, themselves included) that carries a permission they don't hold. A message deleted by someone with *Delete others' messages* reads `Deleted by a moderator` (the admin's own deletes read `Deleted by the server admin`).
  - **Invites** (*Create invites*, or *Manage channels* to revoke anyone's): make and revoke invite links, as above.
  - **Members** (*Manage roles* or *Kick members*): give or take roles, and *Kick*.
- **Locked categories and channels:** *Lock…* on a category, channel or voice room limits it to the roles and people you tick; use *Unlock* to open it again (saving with nobody ticked keeps it locked, visible only to the admin and people with *Manage channels*). A channel's own lock replaces its category's. Everyone else doesn't see it at all: it isn't listed, sends them nothing and doesn't count in their unread totals. People who can see a locked item see a 🔒 next to it (its description names who may see it); the admin and people with *Manage channels* always see it. Someone who loses access sees the item disappear and leaves its voice room.
- **Member list:** the PC's member pane (right of the conversation; it hides below 1000 px of window width or with the members toggle), the phone's *Members · {n} online* sheet. It lists a heading for each role shown separately (the Admin always is), `ONLINE — n` and `OFFLINE — n`. Names are in their highest role's colour; the second line reads `In voice: {room}`, `Away · active 12m ago` or `Last seen 2h ago`.
- **Leave:** other members have *Leave server* in the server menu. An admin cannot just leave: first *Make admin* on another member, or delete the server. If the admin device has not connected to the relay for 30 days, any member can choose *Take over as admin* (with a confirmation).
- **Removal and deletion:** a member who leaves or is removed disappears from everyone's lists at once and can no longer send to the server; deliveries the relay already accepted still complete. Deleting a server drops it from everyone's lists: PCs show `{server} was deleted.`, and phones show `You're no longer in {server}.` the next time they open the Servers tab or Send.
- **Sending from the phone's Send tab:** add files or links, pick a device under *Throw to*, then tap *Send*. Or hold the hammer and swipe up, or hold it and flick the phone. Letting go without throwing says `Not sent. Swipe up or tap Send.`
- **Sending:** the Send tab and the phone's *Throw to* group devices under `My devices` and then one heading per server; the card you click decides which server the send goes through. For server deliveries the notification reads `Caught … from {name} · {server}`, desktop Received rows read `{name} · {server} · 2m`, and phone rows read `from {name} · {server} · 2m`; deliveries between paired devices are labelled as before.

The relay limits are `MJOLNIR_MAX_SPACES` and `MJOLNIR_MAX_MEMBERS` (see the table above). The apps' limit messages (`You're in the most servers allowed (50).`, `This server is full (50 devices).`) always say 50, even if you change these settings.

## Chats

Chats are private conversations inside a server. Only the chat's members and the server admin can see one. Chats carry text, links, photos, GIFs, files and videos (videos play inline on both apps).

- **Start one:** on a relay with servers, a server holds only text channels and voice channels: private conversations are DMs and group DMs (see Friends and DMs). The server menu's *New text channel* and *New voice channel*, a category's **+** (PC), the *New channel* link under the categories, and the channel menu (below) open *New channel*: choose *Text channel* or *Voice channel*, see who will see it (`Everyone in {server} can see this channel.` or the category's lock), and name it. On an older relay without servers, the server menu → *New chat…* (PC) or *New chat* (phone) still makes a private chat, and you become its owner.
- **Invite:** any member of the chat can choose *Invite…* and pick people from the same server. If the owner invites, the invitee just taps *Join*. If another member invites, the owner first sees `{inviter} wants to add {name}` and chooses *Approve* or *Deny*; only after approval does the invitee see `You're invited to {chat}` with *Join* and *Decline*. An invite expires after 7 days, or as soon as the invitee or the inviter leaves the server.
- **Write:** a message has text, attachments or both. Text is up to 4,000 characters (counted in characters, so an emoji counts as one). The relay accepts 60 messages a minute from a device. Links are clickable.
- **Attachments:** on the PC use *Attach* (files or folders), drag files onto an open chat, or copy files and press Ctrl+V in an open conversation; on the phone use *Attach*. Photos and GIFs show inline (a GIF animates; tap a picture to open it full screen, pinch to zoom on the phone). Other files show as a file bubble with the name and size; videos are described below. A folder shows as one `Folder · {n} files · {size}` bubble. Attach, drop and paste send immediately, with no caption step; type a separate message for a caption. A message holds up to 20 attachments: a bigger send (such as a large folder) is split into several messages, with any text on the first. A send that is interrupted (app closed, network lost) continues when the app or the network is back.
- **Video:** a video shows as its poster frame (a sharp still the sender's app makes at upload; older clips show their small thumbnail) with a duration badge and a play button; a portrait (rotated) phone video displays upright on both apps. Both apps stream a clip through a small media server on the device (127.0.0.1 only) that reads it from the relay by byte range into the local media cache: playback starts after the first chunk, seeking fetches only where it lands, and a replay plays from the cache without the network. On the PC it plays inline (play/pause, a scrub bar, and `0:16 / 0:42`); if the stream can't be opened, the PC downloads the whole clip (with a progress ring) and plays the file. One video plays at a time; it pauses while a dialog or viewer covers the chat or when it is scrolled partly out of view, and leaving the chat stops it. A format the bundled player cannot decode (for example HEVC or WebM) shows `Can't play this video here` with *Open in player*; *Download* is in the ⋯ menu. On the phone tap to play inline, or open it full screen with ±10 s buttons, scrubbing and *Download*; the position is kept. It pauses when it scrolls off screen, under the long-press sheet, the viewer or *Info*, and when the app goes to the background. A playback error shows `Video unavailable` with *Retry*. Long-press has *Download* and *Share…*. A large video sent in the background shows a "sending" notification until it finishes.
- **Download and share:** on the PC, a message's ⋯ menu has *Download*, which saves to your save folder (`Saved to {folder}`). On the phone, long-press a message for *Download* (`Saved to Downloads`) and *Share…*, which opens the system share sheet. Sharing files, images or text into Mjolnir from another app offers *Send to a chat*. Only the chat's members and the server admin can download a chat's files. The apps keep a cache of viewed media and played clips: Settings → *Keep recent clips* (PC; phone: You → Send settings) chooses 256 MB, 512 MB, 1 GB (the default), 2 GB or 5 GB, applies at once (the oldest go first) and shows how much it holds, with *Clear clips* (which keeps what is playing or on screen). Signing out, or switching accounts, empties the cache completely.
- **File size and storage:** chat files use `MJOLNIR_MAX_CHAT_FILE_MB`, which defaults to the per-file limit and can raise it for chat files only (deliveries and guest rooms keep `MJOLNIR_MAX_FILE_MB`). They count against `MJOLNIR_MAX_STORAGE_MB`; when the relay is full, however much disk is free, the apps show the relay-is-full message (the relay answers 507). A file over the chat limit is left out of its message (the rest still goes) and the app says `{name} is too big for the relay`.
- **@mentions:** type `@` and pick a person from the list. A name typed without picking stays plain text and mentions nobody. A mentioned person gets a notification (`{name} mentioned you in {chat}: …`) and an `@` marker on the chat in the list. Each device shows the mention by its own nickname for that person.
- **Seen and read:** under your latest message you see `Read by … · Seen by …`, or `Read by everyone`. *Seen* means the message reached that person's device; *read* means it was on their screen. *Info* on your own message (PC: the message's ⋯ menu) shows per-person times for who has read and who has seen it.
- **Edit and delete:** on the PC, the message's ⋯ menu has *Download* (for messages with attachments), *Copy link* (for messages with links), *Edit*, *Delete* and *Info*. On the phone, long-press a message for *Download*, *Share…*, *Edit*, *Delete* and *Info*. You can edit your own messages and delete your own (the server admin can delete any). An edited message shows `(edited)`; a deleted one is replaced by `Message deleted`.
- **Owner:** the owner can rename the chat, use *Make owner* on another member and *Delete chat* at any time (it removes the messages for everyone). The owner cannot remove other members: only the server admin does that, and any member can remove themself with *Leave chat*. An owner cannot just leave: hand over ownership first, or delete the chat.
- **Server admin oversight:** the admin of a server sees and reads every chat in that server, and can rename a chat, remove members, delete any message and delete the chat (shown as `Deleted by the server admin` and `Removed by the server admin`). The admin can join any chat directly, without an invite or approval; an admin who is not a member sees `You see this chat as the server admin. Join to write in it.` and must join to post. The admin cannot edit other people's text.
- **Channel menu:** right-click (PC) or long-press (phone) a channel, a voice channel, a category heading or the empty space in a server's channel list. It offers *New category*, *New text channel* and *New voice channel* (in the category you clicked, or the first category from empty space) and *Edit channel* (rename, move to a category, lock, *Delete* with the usual confirmation) with *Manage channels*; *Invite people* (the Invite window) with *Create invites*; and *Pin to top* / *Unpin* for everyone. A category heading adds *Edit category* (rename, lock) and *Delete category* when it holds nothing. Items you can't use are hidden, and empty space shows only the *New …* items and *Invite people*.
- **Pins:** *Pin to top* puts a channel or voice channel in a *Pinned* group at the top of the server's list, in the order you pinned them. Pins are yours only, and follow your account to your other devices.
- **Open channels:** every server has a `# general` channel that everyone in the server is in, including people who join later (they see its history). Anyone in the server can create more with *New chat* → *Text channel* on an older relay; on a relay with servers only the admin and people with *Manage channels* can, with *New channel*, and only they see *New text channel* and *New voice channel*. Channels can't be joined, left or invited to; the channel's creator or the server admin can rename or delete one. Apps older than this feature show channels as ordinary chats.
- **Mute:** a chat's settings have *Mute* / *Unmute* for you only. A muted chat shows `Muted` and a grey unread count and doesn't notify, except for an @mention of you.
- **Online status:** a green dot and `Online` next to each server member (and in a channel's member list); a grey dot and `Last seen 5m ago` once they are gone. A device goes grey about 30 seconds after its last app closes. On a relay with servers a yellow dot and `Away · active 12m ago` show someone whose every connected device is idle (a PC with no input for 10 minutes; a phone with Mjolnir in the background, or its screen off for 10 minutes) and who isn't in a voice room.
- **Leaving the server:** a member who leaves or is removed from the server loses access to its chats.
- **Retention:** messages are kept on the relay until the chat is deleted. Chat files are not removed by the 24-hour cleanup of unsent files or the cleanup of old deliveries (`MJOLNIR_QUEUE_DAYS`); an uploaded file that is never posted is still removed after 24 hours. Chat files are freed right away when their message, chat or server is deleted.
- **Relay update:** out-of-range media length, width or height is dropped (a video without a valid length shows no badge); the message still posts. Chats need the new relay. Rebuild with `./gradlew :server:buildFatJar` and replace the jar on your relay host (or `fly deploy`), then update the apps. Defaults: 60 messages a minute (`chatMessagesPerMinute`), 7-day invite expiry.

## Friends, DMs and calls

On a relay with friends (protocol 4, signed in to an account), you can talk to people one to one or in small groups, outside any server.

- **Add a friend:** on the PC, Home (the rail's chat bubble) → *Friends* → *Add Friend*; on the phone, Messages → *Add a friend*. *Add Friend* takes their username → *Send request*; the line below says `Friend request sent`. If there is no such person, or they can't accept requests, you see `No one with that username accepts friend requests`. If they had already asked you, you become friends at once.
- **Requests:** *Pending* (its badge counts requests waiting on you) lists `{name} wants to be friends` with *Accept* and *Decline*, and your own requests with *Cancel*. *Online* lists the friends online now, *All* every friend.
- **Unfriend and Block:** a friend's ⋯ menu has *Unfriend* and *Block*; both ask first. Unfriending ends the friendship on both sides. Blocking also stops their requests, messages and calls reaching you; they aren't told. Unblock someone in *Settings → Privacy → Blocked* (PC) or *You → Account → Blocked* (phone).
- **DMs:** *Message* on a friend opens your DM with them (the same one every time). *Direct messages* (Home's left column on the PC, the Messages tab on the phone) holds your DMs and group DMs; its *+* (PC) or *New message* (phone) starts a *New DM* (pick one friend) or a *New group DM* (pick 2 to 9 friends, with an optional name). A DM is named after the other person and a group DM after its members until someone names it. DMs carry everything a chat does: text, photos, files, videos and @mentions. You can only send in a DM while you are friends (`You can only message friends`); you can still read it afterwards. Either person in a DM can *Add people* (their own friends): the DM then becomes a group DM, keeping its messages and files, and a new DM with that person starts fresh.
- **Group DMs:** 3 to 10 people. Any member can rename it, *Add people* (their own friends) or *Leave chat*; when the last person leaves, it is gone. Server admins and server roles have nothing to do with DMs and group DMs.
- **Your old private chats:** after the relay update, each private chat you were in shows under *Direct messages* as a group DM named "{its name} (from {server name})", with its members, messages and files.
- **Calls:** *Call* on a friend or in a DM's header rings every device of the other person for 30 seconds; you see `Calling {name}…` with *Hang up*. The other person gets `{name} is calling` with *Accept* and *Decline*: on the PC in a small window on top, on the phone as a full-screen call screen that also shows on the lock screen. Answering on one device stops the others ringing. The call itself is a voice room for the two of you, so *Mute*, *Deafen* and *Leave* work as usual (the phone opens its voice screen) (on the phone the voice notification keeps it going with the screen off).
- **Call lines:** a DM records each call: `Missed call` for the person called and `No answer` for the caller when nobody answered (or it was declined), and `Call ended · m:ss` once an answered call ends.
- **Group calls:** in a group DM, *Start call* opens a call any member can join with *Call in progress · Join*; it doesn't ring. The other members get a notification `{group}: Call in progress · Join` (a tray notification on the PC; on the phone a normal notification with *Join*, also with the app closed when push is set up).
- **Full-screen calls on Android 14 and later:** Android may not let the app show calls full screen. The call then rings as a heads-up notification with the same *Accept* and *Decline*. To get the full-screen call screen back, allow *Full-screen notifications* for Mjolnir in the phone's settings.
- **Phone in the background:** a call reaches a phone whose app is closed through a call push (README → *Enable phone notifications*): only a call push makes the phone listen briefly for the call, on a call-only connection that doesn't show the phone as online or change its *Last seen*. Chat pushes only fetch the inbox. Without Firebase the phone only rings while Mjolnir is open.
- **After a relay restart:** calls are kept in the relay's memory, so a restart ends them; the apps drop `Calling {name}…`, *Call in progress · Join* and any ringing when they reconnect and the relay no longer has the call.

## Voice rooms

Voice rooms are live group calls inside a server, for talking while you work or play. They sit beside the channels in each server's channel column, with the people inside each room.

- **Rooms:** every server has a voice room called `Lounge`. Anyone in the server can add more with *New voice channel* (on a relay with servers, people with *Manage channels*, in *New channel* → *Voice channel*); the room's creator or the server admin can rename or delete one. Only members of the server can join, and everyone in the server sees who is in each room.
- **Limits:** up to `MJOLNIR_MAX_VOICE` people in a room (default 8, at most 16); a ninth person sees `Lounge is full (8/8)` (with the default limit). You are in one room at a time: joining another leaves the first.
- **Join and leave:** tap a room to join (*Leave voice* to go). On the PC the *Voice connected* bar shows the room and server with a hang-up button; on the phone the voice screen opens, and *Back* keeps the call going (`In voice: {room}` at the top brings it back). A ring lights up around whoever is speaking, and 🔇 shows next to anyone who is muted.
- **On the PC:** push-to-talk by default. Hold `` ` `` (when you are not typing in a text box) or hold the on-screen button to talk. Switch to *Open mic* in the *Voice connected* bar if you prefer. The user panel's mic and headphones mute and deafen. Use headphones to avoid echo (the app reminds you).
- **On the phone:** open mic by default; the big mic button mutes you and the headphones button deafens (you hear nothing and your mic mutes). Voice keeps running with the screen off, shown by a notification with *Mute* and *Leave*. The phone uses the loudspeaker unless a headset (wired, USB or Bluetooth) is connected, and follows a headset connected or disconnected during the call. The first join asks for the microphone permission.
- **Noise removal:** a built-in model (RNNoise) takes out typing, fans and other steady background noise. It is on by default in *Auto*, which runs from light in a quiet room to full in a loud one and shows its current value (`Auto · 60%`); switch Auto off to set *Strength* from 0 to 100% yourself (at 0% your voice passes through untouched). It works on the PC and the phone, adds at most 10 ms, and runs on your device, so nothing extra is sent anywhere. If a device can't keep up, noise removal pauses for the rest of that call (`Noise removal paused to keep your audio smooth.`, and the slider area reads `Paused for this call`) while your saved setting stays as it was.
- **Echo reduction:** on the PC it quietens your microphone when it picks up the sound from your own speakers, so the other side hears little or no echo even without headphones. *Auto* learns how much your speakers leak into the microphone (and remembers it for each speaker) and shows its amount (`Auto · 12 dB`); switch Auto off to set 0 to 30 dB yourself. It reduces echo rather than cancelling it completely, so headphones are still best. On the phone it only appears on phones that have no echo canceller of their own; elsewhere the phone's built-in one is used and the section is hidden.
- **Where the settings are:** on the PC, the user panel's gear → *Settings → Voice*; on the phone, *You → Voice settings* (the voice screen's *Change* by the Sound line goes straight there). Changes apply at once, in a call too.
- **Microphone and speaker (PC):** choose them in *Settings → Voice* instead of using only the Windows default. If the chosen device is unplugged, the call carries on with `{device} isn't available — using the Windows default.` On some Windows drivers an unplugged device goes silent instead of reporting that it is gone; then pick it again in *Settings → Voice*. Using NVIDIA Broadcast or Krisp? Pick it as the microphone, and you can turn Mjolnir's noise removal off.
- **Test microphone:** *Test microphone* in the Voice settings (PC and phone) shows two meters, `Your microphone` and `What others hear` (your voice after noise and echo processing), so you can try the settings before joining a call. It isn't available during a call.
- **Network:** the audio goes through your relay over the existing HTTPS address, so there are no new ports and no reverse-proxy changes. It is never stored.
- **Dropped connection:** the app reconnects for up to 30 seconds (`Reconnecting…`). The relay keeps your seat for 10 seconds, so a quick blip puts you straight back; after 30 seconds you see `You left {room} (connection lost)`.
- **Old apps and relays:** apps from before this feature ignore voice. A new app on an old relay hides Voice.
- **Relay update:** voice needs the new relay. Rebuild with `./gradlew :server:buildFatJar` and replace the jar on your relay host (or `fly deploy`), then update the apps.

## Run the relay locally

```
./gradlew :server:run
```

The relay listens on port 8080. Settings are environment variables:

| Variable | Default | Meaning |
| --- | --- | --- |
| `PORT` | `8080` | HTTP port |
| `MJOLNIR_DB` | `./mjolnir.db` | SQLite database file |
| `MJOLNIR_FILES` | `./files` | Directory for uploaded files |
| `MJOLNIR_MAX_FILE_MB` | `100` | Per-file cap for files sent to a device, in chats and in guest rooms. Can be raised: set it to the same number as `MJOLNIR_MAX_STORAGE_MB` for no per-file limit in practice. The apps follow it |
| `MJOLNIR_MAX_CHAT_FILE_MB` | per-file cap | Per-file cap for chat attachments; may be set above `MJOLNIR_MAX_FILE_MB` (e.g. for videos). Deliveries and guest rooms keep the per-file cap. Chat files count against `MJOLNIR_MAX_STORAGE_MB` |
| `MJOLNIR_MAX_STORAGE_MB` | `2048` | Total storage cap for unsent and undelivered files and chat files. The relay stops here even with disk to spare, so raise it on a large disk (e.g. `1048576` for 1 TB) |
| `MJOLNIR_QUEUE_DAYS` | `7` | How long tabs and files wait for a device that is offline. `0`: until it receives them, however long that takes. They count against `MJOLNIR_MAX_STORAGE_MB` meanwhile |
| `MJOLNIR_MAX_SPACES` | `50` | Servers a device can be in (at least 1) |
| `MJOLNIR_MAX_MEMBERS` | `50` | Members per server (at least 2) |
| `MJOLNIR_MAX_VOICE` | `8` | People per voice room (1 to 16) |
| `MJOLNIR_GUEST_MAX_MB` | unset | Cap on the total size of one guest room (at least 1); never above the relay's total storage cap |
| `MJOLNIR_PIN_PEPPER` | unset | Secret mixed into every PIN hash (at least 32 characters). Unset: the relay keeps one in the `pin-pepper` file in the data folder. See *Accounts on the relay* |
| `MJOLNIR_PIN_PEPPER_REGENERATE` | unset | Set to `1` only to let the relay make a new `pin-pepper` file when it is missing but the database has accounts (every PIN then stops working). See *Accounts on the relay* |
| `MJOLNIR_ADMIN` | unset | Username of the account that runs the relay and may update it from the app. See *Update the relay from the app* |
| `MJOLNIR_UPDATER_URL` | unset | Where the relay reaches Watchtower, e.g. `http://watchtower:8080` |
| `MJOLNIR_UPDATER_TOKEN` | unset | The secret shared with Watchtower's HTTP API; never logged |
| `GOOGLE_APPLICATION_CREDENTIALS` | unset | Path to a Firebase service-account JSON; enables push |

Check it with `curl localhost:8080/health` (prints `ok`). Without Firebase credentials the log says `FCM disabled` and phones only get tabs while the app is open or on its periodic check.

To build and run the fat jar: `./gradlew :server:buildFatJar` then `java -jar server/build/libs/server-all.jar`.

## Accounts on the relay

People sign in to the relay with an account: a username and a 6-digit PIN. A person's phone and PC are devices of the same account, so servers, chats, presence and voice belong to the person, not to each device. The data folder below is the folder that holds the database (`MJOLNIR_DB`): `/data` in the image and on Fly.io.

- **Usernames and PINs:** a username is 3 to 24 characters from `a-z`, `0-9`, `.`, `_` and `-` (not case-sensitive) and can never be changed; the display name can. The relay refuses easy PINs (all the same digit, or six digits in a row such as `123456` or `987654`). PINs are hashed with Argon2id plus a pepper, a secret the relay mixes into every hash, and are never logged.
- **The pepper:** set `MJOLNIR_PIN_PEPPER` (at least 32 characters), or leave it unset and the relay creates a random one on first start in the `pin-pepper` file in the data folder, readable only by its owner. **Losing the pepper invalidates every PIN**: nobody can sign in with their old PIN again. Changing it does the same.
- **A missing pepper file stops the relay.** If the database has accounts, `MJOLNIR_PIN_PEPPER` is unset and the `pin-pepper` file is missing (a restore without it, or a changed data folder), the relay refuses to start and logs why, instead of quietly making a new pepper. Restore the file, or set `MJOLNIR_PIN_PEPPER` to the value the relay used. Only if the old pepper is gone for good, start once with `MJOLNIR_PIN_PEPPER_REGENERATE=1` to make a new one, then reset every PIN (below). A new relay with no accounts yet creates its pepper without asking.
- **Back up the pepper with the database.** A backup of `mjolnir.db` without the matching `pin-pepper` file (or `MJOLNIR_PIN_PEPPER` value) restores accounts nobody can sign in to.
- **Recovery:** if someone forgets their PIN, or the pepper is lost, there are two ways back.
  - The admin of a server can reset a member's PIN to a temporary one and tell the member what it is. The member is signed out on every device at once (open connections close and they leave voice), signs in with the temporary PIN and must choose their own PIN before doing anything else; each device that signs in again comes back as the same device. Everyone in that server sees that the admin reset the member's PIN, for 7 days. An admin can reset up to 10 PINs an hour, only for members of their own server, and never their own PIN.
  - The relay owner can set a PIN directly by running the relay once with `--reset-pin <username> <pin>` against the same data folder and pepper as the relay. It sets the PIN, which the person must change at their next sign-in, lifts any lockout, and exits without starting the server. Run it with the relay stopped, or inside the running container with `docker exec`; never start a second relay container on the same data folder while the relay runs, so two relays don't write the same database file. If the pepper file is missing it stops, as the relay does (see above).
    - On your relay host, inside the running container (it already has the relay's settings): `docker exec <container> java -jar /app/server-all.jar --reset-pin <username> <pin>`.
    - Or with the relay stopped: `docker run --rm -v <host folder>:/data ghcr.io/derreapz/mjolnir-relay:latest java -jar /app/server-all.jar --reset-pin <username> <pin>`. If you set `MJOLNIR_PIN_PEPPER` for the relay, pass the same value too: add `-e MJOLNIR_PIN_PEPPER=<your pepper>` before the image name. Without it the PIN is hashed with the wrong pepper and will not work.
    - With the jar: `java -jar server-all.jar --reset-pin <username> <pin>`, with the same `MJOLNIR_DB` and `MJOLNIR_PIN_PEPPER` as the relay.
    - On Fly.io, inside the running machine: `fly ssh console -C "env MJOLNIR_DB=/data/mjolnir.db java -jar /app/server-all.jar --reset-pin <username> <pin>"`. If you set `MJOLNIR_PIN_PEPPER` as a Fly secret, the console already has it.
- **Lockout:** 5 wrong PINs in a row lock sign-in to that account for 15 minutes. Each further lockout doubles the time (30 minutes, 1 hour and so on, up to 24 hours). A correct PIN clears the count of wrong ones, and the doubling starts over after 24 hours without a lockout. The relay tells the app how many minutes are left. Separately, one IP address can make at most 30 sign-in or create-account attempts in 15 minutes, and create at most 5 accounts an hour.
- **Backup when you update:** the first time the accounts relay starts against an older database, it copies it to `mjolnir.pre-accounts.db` in the data folder before changing anything. That copy is the only way back: there is no other rollback. To go back, stop the relay, put `mjolnir.pre-accounts.db` back as `mjolnir.db`, and run the previous image tag (or the previous jar) instead of `:latest`. Anything done on the relay since the update is lost.
- **Old and new apps:** once your relay host runs the accounts relay, apps from before accounts can no longer use it and show "This relay needs a newer Mjolnir. Install the update." A new app on an older relay keeps working without accounts, as before, until the relay is updated. A device you already use keeps its servers, chats and messages when it signs in to your account.

### Using an account

- **Create an account or sign in:** on first start (and after signing out) both apps ask for the relay address, then a username and PIN. Choose *Create account* the first time; on your other devices choose *Sign in* with the same username and PIN. Each device you sign in on joins *My devices*, so your servers, chats and online status look the same on the phone and the PC.
- **Forgotten PIN:** ask an admin of one of your servers to reset it; they give you a temporary PIN and you choose a new one at sign-in. If you are not in a server with an admin, ask whoever runs your relay host, who can set one directly (see *Recovery* above).
- **Signing out:** *Sign out of this device* in Settings (phone: You → Account) signs out that device only. Your account, servers and chats stay on the relay. Sends still waiting on that device are dropped, since someone else may sign in next. If the device is signed out for you instead (an admin reset your PIN, or you signed it out from another device), its waiting sends stay and go once you sign in again; they are dropped if a different account signs in on it.
- **My devices:** lists every device signed in to your account, so you can see which are online and sign one out.

### Servers on the relay (protocol 3)

These notes are for whoever runs the relay host. The relay now speaks protocol 3 (servers: categories, roles, invite links and Away); `/version` reports `"protocol":3`, and apps that send an older protocol get "update required" until they are updated.

- **Backup when you update:** the first time this relay starts against a database from before servers, it copies it to `mjolnir.pre-servers.db` in the data folder before changing anything, the same way as `mjolnir.pre-accounts.db` above. To go back, stop the relay, put `mjolnir.pre-servers.db` back as `mjolnir.db`, and run the previous image tag (or jar). Anything done since the update is lost. The update gives every server a *General* category holding its chats and voice rooms, an *Admin* role and an *@everyone* role.
- **Invite links replace join codes:** a server is joined with a link `https://<your relay>/i/<code>` or its 8-character code; there is no admin approval step any more. Join codes made before the update stop working (the relay answers "invite expired").
  - Anyone whose roles include *Create invites* can make one. *@everyone* has it at first; the admin can take it away. An invite lasts 30 minutes, 1 hour, 6 hours, 1 day, 7 days (the default) or forever, for 1, 5, 10, 25, 100 or unlimited uses (the default).
  - Expired, used-up and revoked invites, and those of someone who has left the server, answer "invite expired". The creator, anyone with *Manage channels* and the admin can revoke one; the same people (the creator only their own) see the list.
  - Limits: 50 working invites per server, 20 new invites an hour per person, and 20 join attempts per 15 minutes per IP address.
  - Opening a link in a browser shows a small page with the server's name and the code, and nothing else about the server. An unknown or dead code shows "This invite has expired". The relay must be reachable over HTTPS for links to work from elsewhere, as for guest rooms.
- **Away:** each app tells the relay when its device is idle (a PC after 10 minutes without input; a phone in the background, or with its screen off for 10 minutes). A person shows as away when every device they have connected is idle and they are not in a voice room, so a phone in a pocket never makes someone away while they use their PC. Members see when the person was last active. Idle state is kept in memory only.

### Friends on the relay (protocol 4)

These notes are for whoever runs the relay host. The relay now speaks protocol 4 (friends, DMs, group DMs and calls); `/version` reports `"protocol":4`, and apps that send protocol 3 or older get "update required" until they are updated.

- **Backup when you update:** the first time this relay starts against a database from before friends, it copies it to `mjolnir.pre-friends.db` in the data folder before changing anything, the same way as `mjolnir.pre-accounts.db` and `mjolnir.pre-servers.db` above. To go back, stop the relay, put `mjolnir.pre-friends.db` back as `mjolnir.db`, and run the previous image tag (or jar). Anything done since the update is lost. A new database is never backed up.
- **Private chats become group DMs:** the update moves every private chat of a server out of it, once. Each becomes a group DM named "{its name} (from {server name})", with the same members, messages, read receipts, mutes and files. A private chat of two becomes a group DM too, not a DM. Invites to those chats that were still pending are dropped. Open channels stay in their servers. The server's admin no longer sees a private chat they were not in. No friendships are made: people add their friends themselves.
- **Friends and DMs:** people add friends by username, and DM or call them. A group DM holds 3 to 10 people. Adding someone to a DM turns that chat into a group DM in place (same chat and history); the pair's next DM is a new chat.
- **Calls:** a DM call rings every device of the other person for 30 seconds; answering on one stops the rest. If nobody answers, or the call is declined, both see a call line in the DM. A group DM's call is a voice room any member can join, with no ringing. A call uses a voice room of its own (2 people in a DM, up to 10 in a group DM) and goes when it ends. Calls are kept in memory only, so a relay restart ends any call going on. Someone who blocked a person never hears them ring.

### Clips, posters and pins on the relay

These notes are for whoever runs the relay host. They need no protocol change (`/version` still reports `"protocol":4`); older apps keep working and simply don't use them.

- **Streaming clips:** a chat file can be fetched in parts. `GET /v1/files/{id}` answers `Range: bytes=a-b`, `bytes=a-` and `bytes=-n` (the last n bytes) with `206 Partial Content` and `Content-Range`; a range that starts past the end (or `bytes=-0`) gets `416` with `Content-Range: bytes */{size}`. Other forms (several ranges, a malformed one) get the whole file, as HTTP allows. Every file response carries its `ETag` (the file's SHA-256) and `Cache-Control: private, max-age=31536000, immutable`, since a file never changes (a download by a `?t=` ticket link gets `private, no-store` instead, so a browser doesn't keep it past a sign-out); a matching `If-None-Match` gets `304`. Who may fetch a file is unchanged, ranges included: someone who can't see the chat (a locked channel, a DM they aren't in) gets 404, and a signed-out device 401.
- **Poster frames:** a video may carry a poster frame, a small JPEG uploaded in the same send (`posterFileId` on the attachment). Exactly the people who can see the clip can fetch it, it counts against `MJOLNIR_MAX_STORAGE_MB` like any chat file, and it is deleted with the clip's message, chat or server.
- **Pins:** each person can pin channels and voice channels to the top of a server, for themselves only (`GET` and `PUT /v1/spaces/{id}/pins`, up to 50 per server). Pins belong to the account, so they follow it to every device, and nobody else (not even the admin) can read them. The relay keeps only what the person can see, and clears a pin when its channel is deleted, when the person loses sight of it (a lock, a role change) or leaves the server, and when the server is deleted.

## Guest room

A guest room lets someone with no Mjolnir exchange files, folders and links with you through a web page. It needs nothing installed on their side.

- **Open one:** on the PC, the rail's Send → *Guest room* → *Open a guest room*. On the phone, Send → *Guest room* → *Open a guest room*. You get an invite link (`/g/{secret}` on your relay), a QR code on the PC, and a countdown. Share the link with *Copy link* (PC and phone), *Share…* (phone) or by showing the QR code.
- **The guest page:** the guest opens the link in any modern browser. The page checks for new items every 3 seconds. Folders you send download as a `.zip`. If the guest closes the tab they can rejoin from the same browser; a second browser sees `This room is already in use.`
- **Sending to the guest:** the guest appears as `Guest` under a `Guest room` heading in *Send* and *Throw to*. It is never chosen by default, so a send never goes to the guest by accident.
- **Rules:** a room lasts one hour, a device can have one room, and a room has one guest. Links the guest sends you are never opened automatically. *End room* (or the hour running out) deletes everything you sent to the guest; what the guest sent you is kept.
- **Relay:** the invite link points at your relay, so the relay must be reachable over HTTPS from the guest's network (a relay that is only on your LAN will not work for someone elsewhere). `MJOLNIR_GUEST_MAX_MB` caps the size of one room; see the table above.
- **Browser test:** `./gradlew :server:installDist && node server/src/test/e2e/guest.e2e.mjs` runs the guest page end to end in a browser.

## Deploy the relay to Fly.io

Run these from the `server/` directory after `./gradlew :server:buildFatJar` (the Dockerfile copies `build/libs/server-all.jar`).

1. `fly launch --copy-config --no-deploy` uses the included `fly.toml`. Pick a unique app name when asked.
2. `fly volumes create data --size 3` creates the persistent volume mounted at `/data`. It must hold the storage cap (2 GB by default) plus room for the database, so 3 GB is the minimum for the defaults. If you raise `MJOLNIR_MAX_STORAGE_MB`, make the volume bigger.
3. `fly deploy --ha=false` builds the image and starts the relay on a single machine (the relay keeps its data in one SQLite file, so it must never run on two). Check `https://<app>.fly.dev/health`.
4. Optional push (needs the running machine, so do it after the first deploy): put the Firebase service-account JSON on the volume and point the relay at it:
   ```
   fly ssh console -C "mkdir -p /data/secrets"
   fly ssh sftp shell      # then: put service-account.json /data/secrets/firebase.json
   fly secrets set GOOGLE_APPLICATION_CREDENTIALS=/data/secrets/firebase.json
   ```
   Setting the secret restarts the relay. Alternatively store the JSON itself as a secret and write it to a file at startup. Never commit the JSON.

Before downgrading the relay to an older version, end any open guest rooms (or wait an hour for them to expire): an older relay can't read a `GUEST` device and fails on it.

Use the `https://<app>.fly.dev` address as the relay URL in the PC and phone apps. Relay URLs must be `https://` (plain `http://` only for localhost).

## Build the APK

The phone app is built from the `:android` module, which needs an Android SDK (platform 36, build-tools 36.0.0). Point Gradle at it with `ANDROID_HOME`, or `sdk.dir=/path/to/sdk` in `local.properties` (git-ignored). Without an SDK every other module still builds.

```
./gradlew :android:assembleDebug     # android/build/outputs/apk/debug/android-debug.apk
```

CI builds the same APK and uploads it as the `mjolnir-apk` artifact (on `main` it is the signed release APK, also attached to the release; see *Updates*). To bake a default relay URL into the build, add `-Pmjolnir.relayUrl=https://<app>.fly.dev`. Debug builds also allow plain `http://` to `10.0.2.2`, `localhost` and `127.0.0.1` (for the emulator). Install with `adb install -r android-debug.apk` or copy the file to the phone. The app needs Android 10 (API 29) or newer.

## Enable phone notifications (Firebase)

Without this the relay still works; the phone simply is not woken immediately.

1. Create a project in the [Firebase console](https://console.firebase.google.com) and add an Android app with package name `app.mjolnir`.
2. Download `google-services.json` and place it in `android/` (it is git-ignored; do not commit it), then rebuild the APK. The Google services plugin is only applied when that file exists.
3. In Project settings, Service accounts, generate a new private key. This is the service-account JSON the relay uses (see the Fly.io step above, or set `GOOGLE_APPLICATION_CREDENTIALS` when running locally).
4. Restart the relay. The log should say `FCM enabled`. The phone registers its token with `PUT /v1/devices/me/push-token`, and each send then rings it with a data message `{"type":"inbox"}`. A call rings it with `{"type":"call"}` (a group call that started adds `"group":"true"`); only that push opens the phone's short call-only connection (`/v1/ws?mode=ring`), which never counts for presence or last seen and leaves one-time notices for the app.
5. Open the app once after installing the new APK: it fetches its FCM token and gives it to the relay (again whenever Firebase rotates it, and after the device re-registers).

What the phone does with what it receives:

- A push (or opening the app, or a check every 15 minutes when there is no push) drains the inbox in the background, even with the phone locked.
- Links appear on the *Caught* screen and in a `Caught … from {pc}` notification; its *Open all links* action opens them in the browser. Nothing is opened automatically.
- Files and folders are downloaded to private staging first (an interrupted download resumes), hash-checked, and only then saved to `Download/Mjolnir` (folders keep their structure; a name that is taken gets ` (1)`). Tap a file on the *Caught* screen to open it.
- On mobile data, deliveries over the large-file threshold (You → Send settings, default 25 MB) wait for Wi-Fi with a `Waiting for Wi-Fi: …` notification; *Download now* fetches that one delivery over mobile data. Choose *Use mobile data* in You → Send settings to never wait.

Without `google-services.json` the build still works; items then arrive when the app is opened or on the 15-minute check.

## Install the Windows app

The PC app is a tray app for Windows 10/11 (x64), packaged as an MSI.

1. Get the MSI: download `Mjolnir-1.0.N.msi` from the latest GitHub release, or the `mjolnir-msi` artifact from the latest `windows` CI run, or build it on Windows with `./gradlew :desktop:packageMsi` (output in `desktop/build/compose/binaries/main/msi/`). The MSI bundles a JavaFX-based video player for chat videos, so the installer is larger (about 74 MB). To bake a default relay URL into the build, add `-Pmjolnir.relayUrl=https://<app>.fly.dev`.
2. Run the MSI. It installs for the current user only (no admin rights needed) and adds Mjolnir to the Start menu.
3. On first start Mjolnir asks for the relay URL (`https://…`). The hammer then sits in the system tray. Click it (or double-click), or choose *Open Mjolnir* from its menu, to open the main window.
4. The tray menu has *Open Mjolnir*, *Send to device…*, *Open received files* and *Quit Mjolnir*; *Send clipboard to {name}* joins it once you have sent to a device. Starting Mjolnir from the Start menu (also when it is already running) opens the main window; signing in to Windows starts it in the tray only.

### The main window

The window uses the layout above (minimum size 800×600). The rail's **Send** opens the sending screens:

- **Send:** pick a device, then paste (Ctrl+V) or drag links and files anywhere in the window. Photos preview with their dimensions.
- **Received:** the last 100 items you received.
- **Devices:** paired devices, *Pair a device…*, and *Rename…* to give a device a nickname on this PC. The phone has its own nicknames under Send → Devices → Rename. A nickname shows on the Send cards and in notifications.
- **Guest room:** see *Guest room* above.

**Settings** (the user panel's gear):

  - *Connection:* relay address, live status and a *Test* button.
  - *This PC:* device name.
  - *Receiving:* save folder (default `Downloads\Mjolnir`) and *Open received links in my browser straight away*.
  - *Windows:* *Start Mjolnir when I sign in to Windows*, *Show Mjolnir in Explorer's Send to menu*, *Show Mjolnir in the Windows Share menu* (builds signed for it), and *Keep running in the tray when I close this window*.

Closing the window hides it to the tray; with *Keep running in the tray when I close this window* off, closing it quits Mjolnir.

Mjolnir adds itself to Explorer's *Send to* menu (right-click files or folders → *Send to* → *Mjolnir*; on Windows 11 it is under *Show more options*). The selection opens on the Send tab of the running Mjolnir's window (brought to the front), or starts it. Untick *Show Mjolnir in Explorer's Send to menu* in Settings to remove the entry.

**Windows Share menu:** tick *Show Mjolnir in the Windows Share menu* and Mjolnir appears in the panel that a browser's or another app's *Share* button opens (Windows 10 version 2004 or later). Pick it and the link or files join the Send tab with your last device selected; nothing is sent until you press *Send*. Windows asks for an administrator once, to trust the certificate the entry is signed with; updates don't ask again. Text without a link, and pictures that aren't files, aren't taken. The setting is missing in builds made without the certificate (see *Windows Share menu signing setup*).

**Uninstalling** leaves the *Send to* shortcut behind: untick *Show Mjolnir in Explorer's Send to menu* in Settings first, or delete `%APPDATA%\Microsoft\Windows\SendTo\Mjolnir.lnk` afterwards. Untick *Show Mjolnir in the Windows Share menu* first too (or run `Get-AppxPackage Mjolnir.Share | Remove-AppxPackage` in PowerShell); to stop trusting the certificate as well, delete *Mjolnir* under *Trusted People* in `certlm.msc`. Also untick *Start Mjolnir when I sign in to Windows* before uninstalling, or its sign-in entry (a `Run` registry value) stays behind.

Settings and state live in `%APPDATA%\Mjolnir` (`config.json`, `seen.json`, `outbox.json`). Delete that folder to start over.

### Test without a phone

`scripts/fake-phone.ps1` acts as a phone against your relay (state in `fake-phone.json`, downloads in `.\inbox\`):

```
.\scripts\fake-phone.ps1 -Relay https://<app>.fly.dev -Pair K7M-2QX   # use the code from "Pair a device…" → Show a code
.\scripts\fake-phone.ps1 -Send https://example.com,https://example.org
.\scripts\fake-phone.ps1 -SendFile .\report.pdf
.\scripts\fake-phone.ps1 -SendFolder .\Photos
.\scripts\fake-phone.ps1 -Inbox
```

The hammer icon is supplied by the project owner; `scripts/make-icons.py` generates the tray and app icons from it.

## Updates

Every push to `main` that passes CI publishes a GitHub release `v1.0.N` (N is the CI run number) with the Windows installer `Mjolnir-1.0.N.msi`, the phone app `mjolnir-1.0.N.apk`, the relay `server-all.jar` and a `SHA256SUMS` file, and pushes the relay image `ghcr.io/derreapz/mjolnir-relay:1.0.N` (and `:latest`, unless a newer release already exists). Other branches only upload CI artifacts.

How the apps update:

- The PC and phone apps check the latest release on start, every 6 hours, and straight away when they talk to a relay that is newer than they are. When a newer version exists they show `Update available: {version}` with *Install*. Nothing installs without that tap.
- *Install* downloads the file and checks it against `SHA256SUMS`; a file that doesn't match is deleted and never installed (`Update failed: checksum mismatch. Try again.`).
- **PC:** the MSI installs in place with a progress window (no admin rights needed) and Mjolnir quits for it; settings in `%APPDATA%\Mjolnir` are kept. Start Mjolnir again afterwards.
- **Phone:** Android shows its install prompt; tap *Install*. The first time, Android asks you to allow Mjolnir to install apps (`Allow Mjolnir to install updates, then tap Install again.`). Pairings, chats and settings are kept.
- If the relay is older than the apps they say `This version needs a newer relay.` or `The relay needs updating. Ask whoever runs it to update.` See *Relay host auto-update* below.
- The apps only look at GitHub's *latest* release, which never includes pre-releases. A release built without the phone signing secrets carries a debug-signed APK and is marked a pre-release, so the in-app updater never offers it. That is intended: a debug-signed APK cannot update a release-signed install.

### One-time phone signing setup

Android only installs an update signed with the same key as the installed app, so CI signs the release APK with your own key. Create it once on your own machine (keytool comes with any JDK); it asks for a password:

```
keytool -genkeypair -v -keystore mjolnir-release.jks -keyalg RSA -keysize 4096 -validity 36500 -alias mjolnir
```

Encode it as base64 on one line:

```
base64 -w0 mjolnir-release.jks > mjolnir-release.jks.b64                       # Linux
base64 -i mjolnir-release.jks -o mjolnir-release.jks.b64                       # macOS
[Convert]::ToBase64String([IO.File]::ReadAllBytes("$PWD\mjolnir-release.jks")) | Set-Content mjolnir-release.jks.b64   # PowerShell
```

Then on GitHub open the repository's **Settings → Secrets and variables → Actions** and add four repository secrets:

| Secret | Value |
| --- | --- |
| `ANDROID_KEYSTORE_B64` | the contents of `mjolnir-release.jks.b64` |
| `ANDROID_KEYSTORE_PASSWORD` | the keystore password you chose |
| `ANDROID_KEY_ALIAS` | `mjolnir` |
| `ANDROID_KEY_PASSWORD` | the key password (the same as the keystore password unless keytool asked for a separate one) |

Type these into GitHub yourself; never commit the keystore or put the passwords anywhere else. Delete the `.b64` file afterwards and keep `mjolnir-release.jks` and its password somewhere safe (a password manager and a backup). Losing the key means every phone has to uninstall and reinstall once more.

With the secrets set, CI builds `:android:assembleRelease` on `main`; without them it falls back to the debug APK, warns in the run summary and marks the release a pre-release. To sign a release build locally, set the same values as Gradle properties or environment variables, with `ANDROID_KEYSTORE_FILE` pointing at the `.jks` file; without all four the release APK is left unsigned.

### Windows Share menu signing setup

Optional: without it, releases work but have no *Show Mjolnir in the Windows Share menu* setting. Windows only lists signed apps in its Share panel, so CI signs a small package with your own certificate. Create it once, in PowerShell on your PC; it asks you to choose a password:

```powershell
$password = Read-Host 'Choose a password' -AsSecureString
$cert = New-SelfSignedCertificate -Type Custom -Subject 'CN=Mjolnir' -KeyUsage DigitalSignature -NotAfter (Get-Date).AddYears(30) -CertStoreLocation Cert:\CurrentUser\My -TextExtension @('2.5.29.37={text}1.3.6.1.5.5.7.3.3', '2.5.29.19={text}')
Export-PfxCertificate $cert -FilePath "$HOME\mjolnir-share.pfx" -Password $password
Remove-Item "Cert:\CurrentUser\My\$($cert.Thumbprint)"
[Convert]::ToBase64String([IO.File]::ReadAllBytes("$HOME\mjolnir-share.pfx")) | Set-Clipboard
```

Then add two repository secrets under **Settings → Secrets and variables → Actions**:

| Secret | Value |
| --- | --- |
| `WINDOWS_SHARE_PFX_B64` | paste: the last command put it on the clipboard |
| `WINDOWS_SHARE_PFX_PASSWORD` | the password you chose |

Never commit the certificate. Keep `mjolnir-share.pfx` and its password somewhere safe: anyone with both can sign apps that a PC with the setting on will trust, and with a new certificate every PC has to turn the setting off and on again.

### The first updatable version needs one last reinstall

Phone apps installed before the signing setup (the `mjolnir-apk` CI artifact or a local debug build) are signed with a different key, so Android won't install the signed APK over them, and an app that tries shows `Update failed: the update is signed differently. Reinstall once from the release page.` Uninstall the old phone app first (its pairings and settings go with it), then install `mjolnir-1.0.N.apk` from the latest release and pair the phone again. From then on updates install in place. The PC app needs no reinstall: the new MSI upgrades the old one.

### Relay host auto-update

Run the relay from the published image on your relay host, keeping its database and files in a host folder mounted at `/data`:

```
docker run -d --name mjolnir-relay --restart unless-stopped \
  -p 8080:8080 \
  -v <host folder>:/data \
  -e GOOGLE_APPLICATION_CREDENTIALS=/data/secrets/firebase.json \
  ghcr.io/derreapz/mjolnir-relay:latest
```

The image already sets `MJOLNIR_DB=/data/mjolnir.db` and `MJOLNIR_FILES=/data/files`. Leave out `GOOGLE_APPLICATION_CREDENTIALS` without Firebase (or put the service-account JSON at `<host folder>/secrets/firebase.json`), and add any other settings from the table in *Run the relay locally* with more `-e` flags. As before, the apps need the relay over `https://`, so keep your reverse proxy or tunnel in front of port 8080.

Then let Watchtower pull a new image every 6 hours and restart the relay with the same settings. Use the maintained fork `nickfedor/watchtower`: the original `containrrr/watchtower` is no longer maintained and fails on Docker Engine 29 and newer.

```
docker run -d --name watchtower --restart unless-stopped \
  -v /var/run/docker.sock:/var/run/docker.sock \
  nickfedor/watchtower --interval 21600 --cleanup mjolnir-relay
```

Check it works with `docker logs watchtower`: it should show its schedule (the first check) and no Docker API errors. (If you already run `containrrr/watchtower` on Docker Engine 25 or newer, adding `-e DOCKER_API_VERSION=1.44` to its `docker run` also gets it working.)

#### Update the relay from the app

Optional: an **Update relay** button in Settings (You on the phone), shown only to the account that runs the relay, so you needn't wait for Watchtower's next check. The relay passes the request on to Watchtower, so run both from one compose file:

```yaml
services:
  mjolnir-relay:
    image: ghcr.io/derreapz/mjolnir-relay:latest
    container_name: mjolnir-relay
    restart: unless-stopped
    ports:
      - "8080:8080"
    volumes:
      - <host folder>:/data
    environment:
      MJOLNIR_MAX_STORAGE_MB: "2048"   # total for waiting files and chat files; raise it on a large disk
      MJOLNIR_MAX_FILE_MB: "100"       # per file; the same number as the total for no limit in practice
      MJOLNIR_QUEUE_DAYS: "7"          # how long an offline device's items wait; "0" until it receives them
      MJOLNIR_ADMIN: your-username
      MJOLNIR_UPDATER_URL: http://watchtower:8080
      MJOLNIR_UPDATER_TOKEN: <long random secret>
  watchtower:
    image: nickfedor/watchtower
    container_name: watchtower
    restart: unless-stopped
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
    environment:
      WATCHTOWER_HTTP_API_ENDPOINTS: update
      WATCHTOWER_HTTP_API_PERIODIC_POLLS: "true"   # keeps the regular check too
      WATCHTOWER_HTTP_API_TOKEN: <the same secret>
    command: --interval 21600 --cleanup mjolnir-relay
```

- **Give Watchtower no `ports:`.** It controls Docker on your host; only the relay, inside the compose network, may reach it.
- **Create your account before you set `MJOLNIR_ADMIN`**, and check the spelling: whoever holds that username may update the relay. A server admin can't, unless it is the same account.
- The relay's container must be named `mjolnir-relay`; the relay never asks for any other.
- Make up the secret yourself (e.g. `openssl rand -hex 32`) and put the same one in both places. Without all three `MJOLNIR_…` settings the feature is off; the relay's log names a missing one.
- The person signed in to that account can only move the relay to the newest published version. Someone who broke into the relay itself would also have the secret.

Every release pushes `:latest`, pre-releases included, so the relay is updated even when the apps aren't offered that release. Once the relay is updated, the apps notice the newer relay on their next request and show the update banner.

On Fly.io there is no Watchtower: update the relay with `fly deploy --image ghcr.io/derreapz/mjolnir-relay:<version>`.

The image package is private until you make it public once: on GitHub open the `mjolnir-relay` package (the repository's *Packages*), then **Package settings → Change visibility → Public**. Until then the relay host can't pull it without logging in.
