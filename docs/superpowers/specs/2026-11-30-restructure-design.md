# Restructure: servers, roles, friends, DMs and the new layout

Status: draft for the owner's approval (2026-11-30).

**Builds on:**
- the structure the owner approved earlier: Server → categories → text and voice channels; invite links; roles that lock channels and categories; friends by username with DMs, calls and file sharing; old in-server private chats move to group DMs; DM calls are voice only;
- the four locked designs: board artboards DesktopServer, DesktopHome, PhoneServer and PhoneHome (https://claude.ai/artifact/1icxaRRXueAkghY1UxXpa3);
- accounts (v1.0.215), so every rule below is about **people**, not devices.

## Goals
- A server is organised into **categories** holding text channels and voice channels.
- People join a server only by **invite links** that expire by time or by number of uses. Any member can make one unless the admin turns that off.
- **Roles** carry permissions and can **lock** categories or channels, so only the people they are meant for can see them.
- **Friends** are separate from servers. A friend request is sent by username. Friends can DM, call (voice only) and send files.
- Everyone sees who is **Online**, **Away** or **Offline**.
- The apps look like the four locked images.

## Non-goals
- Bans; server discovery or public servers; video calls; screen share.
- Per-channel permission overrides beyond "locked to these roles/people".
- Reactions and threads (not in the images).

## 1. Servers
Today's spaces are renamed "servers" in everything users see. The relay and protocol keep `space` ids and routes, so nothing on the wire changes name.

### Categories
- **What a category is:** a name (1–40 characters) and an order within its server.
- **What it holds:** every open channel, every private group chat that is still in the server (until stage 2 moves it), and every voice room belongs to exactly one category.
- **Collapsing:** categories collapse and expand (▾ / ›). That is remembered per device.
- **Migration:** each existing server gets one category called "General" holding everything it already has. New servers get "General" with `#general` and `🔊 Lounge`, as today.
- **Who manages them:** people with **Manage channels** can create, rename, reorder and delete categories, and move channels between them. Deleting a category is allowed only when it is empty.

### Invite links
- **Who can create them:** any member whose roles include **Create invites**. @everyone has it by default, and the admin can switch it off.
- **Options when creating:**
  - expiry: 30 min, 1 h, 6 h, 1 day, **7 days (default)**, never;
  - max uses: 1, 5, 10, 25, 100, **unlimited (default)**.
- **The link** is `https://{relay address}/i/{code}`, where the code is 8 characters (letters and digits, no lookalikes).
  - Opening it in a browser shows a small page: "Join **{server}** in Mjolnir", the code, and "Open Mjolnir and paste this link or code into Join a server."
  - The page shows nothing more about the server.
- **Joining:** paste the link or code into **Join a server** (the "+" on the rail). That joins at once. There is no admin approval.
  - An expired, used-up or revoked link answers `This invite has expired`.
  - A person who is already a member just opens the server.
- **Managing links:**
  - Server settings → **Invites** lists the active links: who made each one, uses as "3/10" or "3", and the time left.
  - The admin and people with **Manage channels** can revoke any link. Members revoke their own.
- **Old join codes:** today's one-time admin-approved join codes (`SPACE_INVITE`) are retired. Pending codes stop working with `This invite has expired`.
- **Limits:**
  - 50 active links per server;
  - link creation is rate-limited to 20 per hour per person;
  - joining is rate-limited to 20 attempts per 15 minutes per IP.

### Roles and permissions
- **What a role is:** a name (1–32 characters), a colour (one of 10 swatches from the theme), a **Show separately in the member list** switch, and a set of permissions.
- **Permissions:**
  - **Manage channels:** categories, channels and voice rooms (create, rename, delete, reorder, lock), and revoking any invite.
  - **Manage roles:** create, edit and assign roles **below their own highest role**.
  - **Create invites.**
  - **Kick members:** only people whose highest role is below theirs.
  - **Delete others' messages.**
- **Built-in roles:**
  - **Admin:** the server owner, exactly one person. Has every permission and sees everything. Can hand the server over (today's transfer). Can't be deleted or assigned.
  - **@everyone:** every member. Default permission: Create invites.
- **How permissions combine:** a person can hold several roles, and their permissions are the union of their roles plus @everyone.
- **Order:** roles are ordered by the admin (drag), and "below" means lower in that list.
- **Limit:** 25 roles per server.

### Locked categories and channels
- **What locking does:** any category, text channel or voice room can be **locked** to an access list of roles and/or specific people.
  - Locking a category locks every channel and voice room in it, unless that channel has its own list. A channel's own list replaces the category's.
- **Who sees a locked item:** people on its list, plus the admin. People with Manage channels see it too, so they can manage it.
- **For everyone else it does not exist:**
  - it isn't listed;
  - its messages and files can't be read;
  - its voice room can't be joined;
  - it sends them no notifications;
  - it adds nothing to their unread counts;
  - a link to it answers "not found".
- **Losing access:** when someone loses access (role removed, list changed), they leave that voice room at once and the item disappears from their apps live.
- **Icon:** the lock icon (🔒) shows next to the item for those who can see it, as in the D&D example.

### Member list
- **Grouping:**
  - each role with **Show separately** gets its own heading, `ADMIN — 1`, `D&D — 1`;
  - Admin always shows separately;
  - a person appears once, under their highest such role while Online or Away;
  - then `ONLINE — n` for the rest of the online and away people;
  - then `OFFLINE — n`.
- **Each person's lines:**
  - Line 1: the display name, in their highest role's colour.
  - Line 2: `In voice: {room}`, or `Away · active 12m ago`, or `Last seen 2h ago` when offline.
  - A dot on the avatar: green for online, yellow for away, none for offline.
- **Profile card:** clicking a person shows `Display name (username)`, their roles, and "Add friend / Message".

## 2. Presence: Online, Away, Offline
- **Online:** at least one device is connected and active.
- **Away:** every connected device has been idle for **10 minutes** or more. The line reads `Away · active {n}m ago`.
- **Offline:** no device has been connected for 30 s (today's grace), with `Last seen …`.
- **How idle is measured:**
  - **PC:** no keyboard or mouse input for 10 minutes. The OS idle time is read where available; otherwise the app window's last input is used.
  - **Phone:** the app is in the background, or the screen has been off for 10 minutes.
  - Being in a voice room always counts as active.
- **Reporting:** apps tell the relay "idle" or "active" when that changes. The relay sends `PresenceChanged` with a new `away` flag to the same people as today.

## 3. Friends and direct messages
### Friends
- **Sending a request:** **Add Friend** takes a username. The other person sees `{name} wants to be friends` with ✓ Accept and ✕ Decline. You can cancel a request you sent.
- **Unknown usernames and blocks:** if the username doesn't exist, or that person has blocked you, the app shows the same message: `No one with that username accepts friend requests`.
- **Unfriend and Block:**
  - Both are on the friend's card.
  - Block hides their requests, DMs and calls from you, and removes the friendship.
  - Blocked people are listed in Settings → Privacy, where you can unblock them.
- **Friends list (PC Home):**
  - Tabs: **Online**, **All**, **Pending** (with a count badge), and **Add Friend**.
  - Each friend shows their status line plus Message and Call buttons.
- **Active now:** the PC's right pane and the phone's strip show friends who are online, with `In voice: {room} · {server}` and **Join voice**. Join voice works only if you can see that room.
- **Limits:**
  - 500 friends per person;
  - 100 pending outgoing requests;
  - requests are rate-limited to 30 per hour.

### DMs and group DMs
- **DMs:**
  - A DM is a two-person chat. Opening one is allowed only between friends.
  - It uses the existing chat engine: messages, images, GIFs, video, files, mentions, receipts, edit and delete.
  - After an unfriend or a block, the DM stays readable, but sending is refused with `You can only message friends`.
  - **Growing into a group (owner decision, 2026-12-05):** a DM involves no server and starts between 2 people; more can join when invited. Either person can *Add people* (a friend of theirs, under the same friends and blocks rules as group DMs; not while the DM is read-only after an unfriend or block). The chat then becomes a group DM in place: same chat, history, receipts and files, with a join line, and group DM rules apply from then on. Opening a DM with that person again later starts a new DM.
- **Group DMs:**
  - Up to 10 people, started by anyone with friends they choose.
  - Members can add their own friends, up to the limit. Anyone can leave.
  - Group DMs have a name, which defaults to the members' names.
- **Moving old private chats (migration):** every private (invite-only) chat in a server becomes a group DM, keeping all members and history, named `{old name} (from {server})`. Members who aren't friends stay in it.
- **Separate from servers:** server roles and admins have no reach into DMs, and server membership gives no DM rights.

### DM voice calls
- **In a DM:** **Call** rings the other person on all their devices.
  - PC: a ringing card with Accept and Decline.
  - Phone: a full-screen call notification with Accept and Decline, which works when locked.
  - Accepting on one device stops the ringing on the others.
- **Missed calls:** after **30 s** with no answer, or if it is declined, both sides see a call line in the DM. The list shows `Missed call · 18:40` for the callee and `No answer` for the caller.
- **Group DMs:** **Start call** opens a voice room for the group, and members see `Call in progress · Join`. There is no ringing beyond a notification.
- **Engine:** calls use the voice engine and voice clarity as private voice rooms (2 people, or up to 10 in group DMs).
- **One voice at a time:** a person is in one voice room or call at a time. Joining another leaves the first, as today.

## 4. Layout (the four locked images)
The four images are the spec; the notes below fill gaps.

### PC
- **Rail:**
  - **Home** (chat bubble) at the top, with a badge for unread DMs and pending requests.
  - Then a divider, then one rounded icon per server (initials), with an unread count badge and a left pill for the selected one.
  - Then **+** (Create or join a server).
  - At the bottom, **Send** (paper plane), which opens today's Send/Received/Devices/Guest views.
- **Server view:**
  - **Header:** the server name with ▾ (settings, invites, roles, leave) and an invite icon.
  - **Categories:** each lists `#` text channels (bold with a dot when unread) and `🔊` voice rooms. Voice rooms show `n/8` and the people inside, with a speaking ring and a muted icon.
  - **Voice connected** bar while in voice: room, server and a hang-up button.
  - **User panel:** avatar with status dot, name, status line, mic, headphones (deafen) and settings.
- **Conversation:** header `# name | Everyone in {server} can see this channel.` (for locked channels: `Only {roles} can see this channel.`), a members toggle, and the composer `Message #name`.
- **Member pane:** as described in section 1. It hides below 1000 px of width.
- **Home:**
  - **Left column:** `Find or start a conversation` (owner polish 2026-12-06, after the Discord DM list), then **Friends** (with a badge), then **DIRECT MESSAGES** with "+" (new DM or group DM).
  - **Centre:** the Friends tabs. Add Friend has the username field and **Send request**.
  - **Right:** **Active now**.

### Phone
- **Bottom navigation:** **Servers**, **Messages**, **Send**, **You**.
- **Servers:** the server rail on the left, with Home (DMs) at the top, then the servers and "+". The selected server's categories sit beside it.
  - Voice rooms show the avatars of the people inside plus their names and `n/8`.
  - **Members · n online** opens the member sheet.
- **Messages:**
  - a **Friend requests** card with a count;
  - **ACTIVE NOW** avatars;
  - **DIRECT MESSAGES**, each with its last line, time and unread badge, plus missed-call lines;
  - buttons to add a friend and start a new message.
- **Send:** today's Send screen.
- **You:** profile and status, then Account, Voice settings, Check for updates and About. This is where today's Settings moves.
- **Voice screen:** as in the PhoneVoice artboard, started from a voice room or a call.

## 5. Copy (shared in relay-client `Messages`)
- **Invites:**
  - `This invite has expired`
  - `Join {server} in Mjolnir`
  - `Invite people to {server}`
  - `Expire after`, `Max uses`, `Copy link`, `Revoke`
- **Friends:**
  - `Add a friend by username`
  - `Send request`, `Wants to be friends`, `Friend request sent`
  - `No one with that username accepts friend requests`
  - `You can only message friends`
  - `Unfriend {name}?`
  - `Block {name}? They won't be able to message, call or friend you.`
- **Calls:**
  - `Calling {name}…`, `{name} is calling`
  - `Missed call`, `No answer`, `Call ended · {m:ss}`
  - `Call in progress · Join`
- **Presence:**
  - `Away · active {n}m ago`
  - `In voice: {room}`
  - `Last seen {when}`
- **Locked items:** `Only {roles} can see this channel.`
- **Member list:** `Members · {n} online`

## 6. Moving existing data over (one relay update per stage)
- **Stage 1 (servers):**
  - Each server gets a "General" category holding everything.
  - Admin and @everyone roles are created, with Create invites on.
  - Old join codes are retired.
- **Stage 2 (friends and DMs):** private chats become group DMs, as in section 3. No friendships are created automatically.
- **Backups:** each migration first backs up the database (`mjolnir.pre-{stage}.db`), as accounts did.
- **Old apps:** each stage raises the protocol version, so older apps get "This relay needs a newer Mjolnir. Install the update." A new app on an older relay hides the features that relay lacks.

## 7. Stages (each is its own plan, build and release)
1. **Servers:** categories, invite links, roles and permissions, locked access, member grouping and Away. On the relay, the shared client, and minimal additions to today's screens (menus and dialogs).
2. **Friends and DMs:** friends, blocks, DMs, group DMs and the migration of private chats, plus DM calls with ringing and missed calls. On the relay, the client, and minimal screens.
3. **Layout:** the four locked images on the PC and the phone, using everything from stages 1–2.

**Process (owner's instruction):** within a stage, tasks are built without per-task reviews. At the end of each stage there is one whole-stage review, one fix round and one full test run, then "push main" on the owner's word.

## Left to the builder
- **Invite page:** its HTML styling, which matches the guest page.
- **PC idle detection:** how idle is read on Windows (`GetLastInputInfo` through JNA, or the window's input as a fallback).
- **Ringing on Android:** the notification category and full-screen intent details.
- **Store shape:** the tables and indexes for categories, roles, access lists, invites, friends and blocks.
