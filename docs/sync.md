# Mac ↔ phone link

Deck on the Mac is the hub: it owns your Reminders, notes, focus timer and deadlines. Deck on the phone sends what you changed and gets a snapshot back. They talk through a small **mailbox** on your own home server, reached over HTTPS through Tailscale Funnel. The phone and the Mac don't need Tailscale on, and the Mac doesn't need to be awake: the mailbox holds messages until the other side collects them.

Everything in the mailbox is encrypted on the device that wrote it. The server and anyone on the internet only ever see random-looking bytes and two queue names.

(Version 1 talked directly to the Mac on TCP 7419 over Tailscale. It is gone; a `deck://link?h=…` link from it is rejected like any bad link.)

## Keys

The Mac makes a random 32-byte **link key** `K` when you link a phone. Both devices derive two values from it:

- `box` = lowercase hex of the first 16 bytes of `HMAC-SHA256(K, "deck/box/v1")`. It names the mailbox. 32 hex characters.
- `enc` = `HMAC-SHA256(K, "deck/enc/v1")`, 32 bytes. It is the AES-256-GCM key.

The **server token** `T` is separate. It comes from the server's setup and only lets you use that server at all, so strangers on the internet can't fill its disk.

## Messages

Each message is a JSON object, UTF-8, then sealed:

```
plaintext = {"v":1, "id":"<uuid>", "at":<unix ms>, "from":"phone"|"mac", "type":"…", …type fields}
blob      = nonce (12 random bytes) || AES-256-GCM ciphertext || tag (16 bytes)
AAD       = UTF-8 "deck/v1/<box>/<to>"     (to = the queue it is posted to: "mac" or "phone")
```

The AAD stops a message for one queue or box from being replayed into another. The receiver:
- drops a blob that doesn't open (wrong key, tampered, wrong queue);
- drops a message whose `id` it has seen (each side remembers its last 2000 ids) or whose `at` is more than 14 days old;
- ignores a `type` it doesn't know.

| type | direction | fields |
|---|---|---|
| `ops` | phone → mac | `ops`: the list of ops below. May be empty: a "hello" that asks for a fresh snapshot |
| `snapshot` | mac → phone | the snapshot below, posted with slot `snapshot` |

Companion messages (stages 2 and 3). Every one is a normal sealed message in the same queues:

| type | direction | fields | receiver does |
|---|---|---|---|
| `ops` (extended) | phone → mac | also `phone`: `{"name","battery":0–100,"charging":bool,"textAlerts":bool,"quiet":bool,"quietAccess":bool}` on every ops/hello message. `textAlerts` is true while Texts on Mac is on and Deck has notification access, so texts come as `notify.text`. `quiet` is true while Do Not Disturb is on (any filter but all); `quietAccess` is whether Deck has Do Not Disturb access. The phone says hello when the Texts switch changes. | Mac shows the phone's name and battery (Settings → Phone, Phone page, menu bar panel). `textAlerts` picks where text alerts come from (see `sms.threads`); missing counts as false. |
| `notify.post` | phone → mac | `key` (the Android notification key), `app` (package), `appName`, `title`, `text`, `at` (ms) | macOS notification "appName: title" / text, identifier = key: per poll at most the newest 5, and none for one more than 1 hour old. All are kept in the Phone page's Notifications list (last 100). |
| `notify.text` | phone → mac | `key` (the notification key), `title` ("Sam", or "Sam in Family" for a group chat), `text`, `at` (the message's time, ms) | A text (SMS or RCS) from the default SMS app's notification, while Texts on Mac is on, whether or not that app is one of the chosen notification apps. The phone reads its MessagingStyle and sends one message per new text: only messages newer than the last one sent for that key (the app reposts the whole chat on each update), only the newest on a key's first sight, never your own. An attachment without text is "Photo", "Video", "Audio" or "Attachment". Muted chats (low importance) send nothing. Mac: a text alert (Island kind `text`, app "Messages") and a macOS notification with a Reply field; per poll at most the newest 5, none over 1 hour old. Not kept in any list. |
| `notify.reply` | mac → phone | `key` (from `notify.text`), `to` (its title, for an error), `text` | The phone sends `text` through that notification's own Reply action (RemoteInput), so an RCS chat stays RCS. If the notification or its Reply is gone, or the message waited over 5 min, it posts `notify.post` "Text not sent" instead. Never falls back to SMS. |
| `notify.remove` | phone → mac | `key` | removes that delivered macOS notification and list entry |
| `sms.threads` | phone → mac | `threads`: up to 30 most recent `{ "id", "address", "name" (contact name or null), "messages": [ {"id","at","body","out":bool} ] }`, newest 30 messages each, oldest first. Posted with slot `sms`. | Replaces the Mac's copy; an empty `threads` list clears it (no baseline), so turning Texts back on doesn't show old texts as new. Phone page → Messages shows the conversations. A new incoming message (not `out`, newer than what the Mac had) also gets a macOS notification with a Reply field (Reply uses `sms.send`), but only while the phone's `textAlerts` isn't true: otherwise `notify.text` alerts for it, so a text never alerts twice. |
| `sms.send` | mac → phone | `to` (address), `body`, `id` | The phone sends it with `SmsManager` (multipart if long), then posts a fresh `sms.threads`. On failure it posts `notify.post` with app `com.nav.deck`, title "Text not sent". |
| `share` | both | `kind`: `text` / `url` / `file`; `text` (for text/url); `name`, `mime`, `data` (base64) for files, raw file at most 6,000,000 bytes. Files now go by Deck Drop (below); `kind: file` is still accepted from older versions | Mac: url → Inbox note line + notification that opens it; text → clipboard + notification; file → written to a hidden temporary name in ~/Downloads, quarantined, then moved to its unique final name (same name rules as backups) + notification that reveals it. Phone: url → notification that opens it; text → clipboard + notification; file → Downloads via MediaStore + notification that opens it. |
| `clipboard` | both | `text` | Sets the clipboard there and shows a quiet notification "Clipboard from …". |
| `media` (in snapshot) | mac → phone | snapshot field `media`: `{"title","artist","app","playing":bool,"volume":0–100}` or null | The phone's More › Your Mac shows a Now playing card. Null unless Deck's Now playing reader is already running on the Mac (the Music tile or Home has been shown): linking alone doesn't start it. |
| `media.*` ops | phone → mac | ops `media.toggle`, `media.next`, `media.previous`, `media.volume` (`value` 0–100) | `NowPlaying` toggle/next/previous; system output volume. A fresh snapshot follows (the 1 s debounce). |
| `slides.*` ops | phone → mac | ops `slides.next`, `slides.previous`, `slides.start`, `slides.end` | Key presses in the app in front: → and ←; Esc to end; to start, ⌥⌘P in Keynote, ⇧⌘↩ in PowerPoint, ⌘↩ anywhere else (Google Slides). Needs Accessibility on the Mac. Like `media.*`, not run when over 10 minutes old. |
| `mac.lock`, `mac.look` ops | phone → mac | none | From anywhere, through the mailbox. `mac.lock`: the lock screen at once (`Nearby.lockScreen`). `mac.look`: one photo from the Mac's camera, answered with `look`; only when "Phone can take a camera photo" is on in Settings › Phone and camera access was already given (never asked for here). Like `media.*`, not run when over 10 minutes old. The snapshot carries `locked` (bool), sent again whenever the screen locks or unlocks. |
| `look` | mac → phone | `ok`, `locked`; if ok: `jpeg` (base64, at most 1280 px, about 150 KB, no metadata); else `reason` (plain text) | The phone shows the photo under More › Your Mac › This Mac. Kept in memory only. |
| `ring` | mac → phone | none | The phone plays its alarm sound at full alarm volume with a full-screen-intent notification "Your Mac is looking for this phone" and a Stop button, until stopped or 60 s. |
| `notify.dismiss` | mac → phone | `key`, or `keys` (a list) | A phone notification was dismissed on the Mac (its banner closed, or the Phone page's list cleared). The phone cancels it through its notification listener, and doesn't send `notify.remove` back for it. |
| `quiet` | mac → phone | `on`: bool | The quick panel's Quiet button. Needs Do Not Disturb access, else ignored (the status's `quietAccess` is false and the Mac dims the button). On: Do Not Disturb to priority only if it was off, owned as `manual` (kept past a focus session); on while a focus session's Do Not Disturb runs makes that one `manual`. Off: back to all only if Deck turned it on (`on` or `manual`) and it is still priority only; a Do Not Disturb you turned on stays. Ignored when over 5 min old. The phone then says hello, so the Mac shows the real state. |
| `locate` | mac → phone | none | The phone answers with `location` (needs location "all the time" for Deck; ignored if over 5 min old). It asks for a fix with `LocationManager.getCurrentLocation` (30 s), else falls back to the last known one. |
| `location` | phone → mac | `ok`; if true: `lat`, `lon`, `accuracy` (m), `fixed` (fix time, ms), `lastKnown` (bool); if false: `reason` (plain text). Posted with slot `location`. | Phone page → Find phone shows a map pin with the accuracy circle, "updated 2 min ago" and Open in Maps, or the reason. |
| `live.update` | phone → mac | `key`, `app` (label), `title`, `text`, `progress` (0..1 or null) | The ongoing notification of a chosen app (default: Zomato, Swiggy, Uber, Ola, Rapido, Blinkit, Zepto, the clock's timers) shown as `Island.live` with key `phone:<key>`. Sent at once the first time and when the title changes, else at most once per 5 s per key. Slot `live-<key>`. |
| `live.end` | phone → mac | `key` | `Island.endLive` for `phone:<key>`. Sent when the notification is removed. Slot `live-<key>`. |
| `notes` | mac → phone | `notes`: see "Notes" below. Posted with slot `notes` | Replaces the phone's copy of the notes. |
| `call.ring` | phone → mac | `key` (the call notification's key), `name` (the CallStyle person's name, else the notification title), `number` (from the person's `tel:` uri, or null). Slot `call`. | While Calls on Mac is on (More), an incoming call notification (CATEGORY_CALL that is still ringing: CallStyle type incoming, or with a full-screen intent when the dialer doesn't use CallStyle) is sent once per key. Mac: the Island rings with the caller, Decline and Answer (see "Calls"). Ignored when the message is over 45 s old. |
| `call.end` | phone → mac | `key`. Slot `call`, so it replaces a `call.ring` still waiting. | Sent when that notification stops ringing (answered, declined, missed) or is removed. The Mac drops the forwarded call. |
| `call.answer`, `call.decline` | mac → phone | `key` (from `call.ring`) | The phone fires that notification's own Answer or Decline (CallStyle's answer/decline intents, else the action titled Answer/Accept or Decline/Reject/Dismiss/Hang up, else the second and first of two actions). Ignored when over 45 s old or the call stopped ringing. The voice stays on the phone. |

| `drop.offer` | mac → phone | `offer` (a lowercase UUID), `name`, `size` (bytes) | Deck Drop: the Mac has a file for the phone. See "Deck Drop". Ignored when over 5 min old. |
| `drop.relay` | phone → mac | `offer` | The phone couldn't fetch that offer over the direct link: the Mac sends it through the server instead. |
| `share.file` | both | `transferId` (32 hex), `name`, `size` (the file's own bytes), `kind` (optional: `scan`) | A Deck Drop file waits in the server's transfers area. The receiver fetches it, opens it, saves it, then deletes it there. |

Size: the server takes 8 MiB per message, which is why files don't travel inside messages: Deck Drop moves them, any size.

## Calls

Two ways, and never both for one call:

1. **Bluetooth hands-free** (Mac: Settings → Phone → Calls on this Mac, off by default). The Mac acts like a car kit (IOBluetoothHandsFreeDevice) for the paired phone picked there (default: the paired phone named like the linked phone, or the only one). It connects at launch and when switched on; when the phone is away or refuses, it retries after 30 s, doubling to 5 min, and at once after the Mac wakes. Hands-free gives the number only; the name comes from a `call.ring` whose number matches (last 9 digits; an unknown number matches) and that arrived within the last minute. Answer = `acceptCall` (and `transferAudioToComputer` if the audio didn't open). Opened during a call: Mute (`inputMuted`, the Mac's microphone only), Use phone / Use Mac (`transferAudioToPhone` / `transferAudioToComputer`), End (`endCall`). Every delegate event is logged: subsystem `com.nav.deck`, category `calls`.
2. **Forwarded** (no hands-free connection). A `call.ring` rings the Island with Decline and Answer, marked "answers on the phone". They send `call.decline` / `call.answer`; the voice stays on the phone, and the Island lets go at once.

While hands-free is connected, a `call.ring` only names the hands-free call. If hands-free hasn't rung within 2 s of it, the forwarded call rings instead, and hands-free takes it over (keeping the name) if it rings later.

On the Island a call comes before everything else. Ringing: a 320 × 44 pill with the caller, Decline (red) and Answer (lime), over any alert and also over full-screen apps. Active: the caller and a timer in the pill; opened, Mute, Use phone and End. The card closes when the call ends.

Delay: call messages go over the direct link when the phone's Remote screen has it open, else the mailbox. Through the mailbox both sides are long-polling, so a message usually lands in about 1–3 s (an HTTPS POST through Funnel, then the other side's waiting poll returns), plus up to 1 s if the Mac's poll is in its pause. A call rings for about 30 s, so there is time to answer. Not measured on the user's setup.

## Notes

The phone sees and edits every plain (not private) note in the Mac's Deck Notes folder. Private notes never leave the Mac.

```json
{"type":"notes", "notes":[ {"id":"Plan.md", "folder":"", "title":"Plan", "body":"…", "modified":1794907800000} ]}
```
- `id`: the file's path relative to Deck Notes (today always a file name; `folder` is its folder, "" for the top). `modified` is the file's modification time in ms.
- Newest first. A body over 100,000 UTF-8 bytes is cut (never mid-character) and the note gets `"truncated":true`; the phone shows it read-only. If the whole message would pass 6,000,000 bytes, the oldest notes' bodies are emptied (and marked truncated) until it fits.
- The Mac posts it about 1 s after it (re)connects, after every phone message, and after a note changes on the Mac, folded like the snapshot. It skips the post when the notes are the same as in the last post that reached the mailbox, except after it applied a note op: then it always posts, as only a `notes` message clears the phone's pending edit.

Note ops (phone → Mac, in `ops`):

| type | fields | Mac does |
|---|---|---|
| `note.save` | `noteId` (an `id`, or null for a note made on the phone), `local` (the phone's own id for a new note, else null), `folder`, `title`, `body`, `base` (the note's `modified` when the phone started editing; 0 for a new one) | Writes the body. If the note changed on the Mac since `base` (and not by the phone's own last save), the Mac's version is kept and the phone's is saved as a new note "<title> (from phone)". A new title renames the file (never the Inbox). A `local` id is remembered, so later saves of that note find the file it became. |
| `note.delete` | `noteId`, `local`, `base` | Moves the note to the Trash. Ignored if it changed on the Mac since `base`, and never for the Inbox. |

The phone draws its unconfirmed saves and deletes on top of the last `notes` message, and drops a note op only when a `notes` message lists its id in `applied` (a snapshot doesn't drop it). An unsent save of the same note is replaced by the next one, so typing doesn't queue a version per second. Deleting offers Undo for 5 s: before the op is sent it is simply taken back; after, the phone saves the note again as a new note.

## Mailbox server API

Base URL: `https://homeserver.<tailnet>.ts.net/deck`. The server answers both `/deck/v1/…` and `/v1/…`, so it works whether or not Funnel strips the `/deck` prefix.

Every request carries `Authorization: Bearer <T>`. Wrong or missing → **401** (constant-time compare). `<box>` must match `^[0-9a-f]{32}$` and `<to>` must be `mac` or `phone`, else **404**.

| Request | Does |
|---|---|
| `GET /v1/health` | `200 ok`. The Mac's "Test" button uses it. |
| `POST /v1/box/<box>/<to>` | Body: the raw blob, `application/octet-stream`, at most 8 MiB (else **413**). Optional header `X-Deck-Slot: [a-z]{1,16}`: any message already queued in `<to>` with the same slot is deleted first, so only the newest snapshot waits. Returns `200 {"id":<n>}`; ids rise within a queue. |
| `GET /v1/box/<box>/<to>?after=<n>&wait=<s>` | Messages with id > n, oldest first, as `200 {"messages":[{"id":n,"body":"<base64 blob>"}]}`. If none, waits up to `wait` seconds (0–50, default 0) for one, then returns the empty list. At most 12 MiB per response; one oversized message is still returned alone. |
| `DELETE /v1/box/<box>/<to>?upto=<n>` | Deletes messages with id ≤ n. `204`. |

Deck Drop's relay (`transfers`, see "Deck Drop"). Only ciphertext is stored, in `/data/transfers` (the `DECK_TRANSFERS` env var moves it); ids are made by the server (`secrets.token_hex(16)`), and a path is built only from an id that matches `[0-9a-f]{32}` and is in its table.

| Request | Does |
|---|---|
| `POST /v1/transfer?size=<n>` | Makes a transfer for `n` bytes (1 byte–16 GiB, else **400**/**413**). `200 {"id":"<32 hex>"}`. **507** when 64 transfers already wait, or when the free space minus what every waiting transfer still needs minus `n` would drop under 10 GiB. |
| `PUT /v1/transfer/<id>?offset=<o>` | Body: the next bytes, 1 byte–8 MiB. `o` must equal the bytes already there, else **409** `{"size":<have>}`. Past `n` → **400**. **507** when the disk would drop under 10 GiB free. A body cut off mid-way is undone (the file is cut back), so the server always ends on a whole request. `200 {"size":<have>}`. One upload per transfer at a time (another gets **409**). |
| `GET /v1/transfer/<id>?offset=<o>` | Only once all `n` bytes are in, else **409** `{"size":<have>}`. `200` with the bytes from `o`, at most 64 MiB per request (ask again from where it ended). `o` past `n` → **400**. |
| `DELETE /v1/transfer/<id>` | Deletes it. `204`. |

An unknown or expired id → **404**. A transfer is deleted 24 h after it was made (the receiver normally deletes it at once); the hourly cleanup removes expired ones and any file in the folder without a transfer. Logs show `/v1/transfer/<id>`, never the id.

Limits: at most 1000 messages and 512 MiB per queue, 1 GiB across all queues, and at most 16 boxes (a POST over a limit gets **507**). Messages are deleted 14 days after they arrive. Other methods get **405**. The server never logs bodies or box ids.

Running it: one Python file, standard library only, SQLite in `/data`. It runs as the Docker container `deck-mailbox` (non-root, read-only root filesystem), bound to `127.0.0.1:7420` only, and Funnel publishes it: `tailscale funnel --bg --set-path /deck http://127.0.0.1:7420`. The setup script prints the **server link**:

`deck-server://homeserver.<tailnet>.ts.net/deck?t=<T, base64url>`

## Pairing

1. On the Mac, go to Settings → Phone. Paste the server link once; Deck checks it with `/v1/health` and keeps the URL and `T` in the Keychain.
2. Click **Link a phone**. Deck makes `K`, keeps it in the Keychain, and shows a QR code for:
   `deck://link?u=<base URL, URL-encoded>&t=<T>&k=<K, base64url, no padding>&n=<Mac name, URL-encoded>`
3. Scan it with the phone's camera (or paste it into Deck). The phone accepts `u` only when it is `https://` and its host ends in `.ts.net`. A link that arrives from the camera or another app is shown as "Link this phone?" and used only after you tap **Link**. The phone keeps u, t, k and n in private prefs (backup is off).
4. **Unlink** on either side deletes `K`. The mailbox's leftovers expire after 14 days.

## Ops (phone → Mac)

Ops are applied in order. The Mac remembers the last 1000 op ids it applied, so it skips an op it has already seen, and sends the newest 200 back as `applied` (see Snapshot). An op it doesn't understand, or one whose task or deadline is gone, is skipped without error.

| type | fields | Mac does |
|---|---|---|
| `note` | `text` | `NoteFiles.appendToInbox(text)` |
| `task.add` | `title`, `due` (ms or null), `hasTime` | `Planner.addTask(title, due:, hasTime:)` |
| `task.done` | `taskId` | `Planner.complete` for that reminder |
| `deadline.add` | `title`, `course`, `due` (ms), `kind` | Inserts a `Deadline` with `source = nil` (a custom deadline) |
| `deadline.progress` | `key`, `progress` (`notStarted`, `inProgress`, `submitted` or `done`) | Sets `progress`. `done` also sets `done = true`, as the Mac UI does |
| `focus.start` | `minutes` | `FocusTimer.shared.start(minutes:)` |
| `focus.stop` | none | `FocusTimer.shared.stop()` |

A deadline's `key` is its `sourceUID` when it has one, otherwise `"<title>|<due as Unix seconds, integer>"`.

## Snapshot (Mac → phone)

```json
{
  "at": 1794907800000,
  "mac": "Nav's MacBook Air",
  "tasks": [ { "id": "…", "title": "…", "due": 1794907800000, "hasTime": true } ],
  "deadlines": [ { "key": "…", "title": "…", "course": "M26CS9.429", "courseName": "Data Systems",
                   "due": 1794907800000, "kind": "assignment", "progress": "inProgress" } ],
  "inbox": [ "- 16 Nov 2026 at 15:20  call mum" ],
  "applied": [ "<op id>", "…" ],
  "focus": { "running": true, "paused": false, "phase": "focus", "endsAt": 1794909300000,
             "remaining": 1500, "todayMinutes": 50, "streak": 4 },
  "events": [ { "title": "Standup", "start": 1794907800000, "end": 1794909600000, "allDay": false,
                "calendar": "Work", "color": "#1BADF8" } ]
}
```
- `tasks`: incomplete reminders, at most 50. Those due by the end of the next 7 days come first, then undated ones.
- `deadlines`: every deadline not done and due within the next 60 days, plus ones done or due in the last 7 days (so the phone's Done list has them). `courseName` is `CourseNames.name(course)`.
- `inbox`: the last 5 non-empty lines of the Inbox note.
- `applied`: the ids of the last 200 ops the Mac applied or skipped (also in every `notes` message). The phone draws an op on top of the snapshot until its id is in here, then drops it. No clocks are compared.
- `events`: the Mac's calendar events from now to the end of tomorrow (every calendar, cancelled ones left out), at most 40, oldest first: `{"title","start","end" (ms),"allDay","calendar" (its name),"color" ("#RRGGBB" or "")}`. Read live from EventKit for each snapshot; the Mac asks macOS to refetch its calendar accounts every 5 min. The phone merges them into Today with its own calendars, dropping a Mac event when a phone event has the same title (trimmed, any case) and starts within 2 min of it.
- `focus`: `endsAt` is null when the timer isn't running or is paused. `remaining` is in seconds. The phone ignores `endsAt` (it is on the Mac's clock) and shows `remaining` minus the time since the snapshot arrived (its own monotonic clock), frozen when paused. It has no timer of its own: Start and Stop show after the next snapshot.
- `near` (bool, absent = false): the Mac's "Lock when my phone leaves" is on, so the phone sends its Bluetooth code (see "Phone nearby").
- **Silence during Mac focus** (phone, More › Your Mac, off by default): while the snapshot's focus is running, not paused, not a break and not yet run out on the phone's clock, the phone sets Do Not Disturb to priority only (`setInterruptionFilter(PRIORITY)`, needs Do Not Disturb access). It sets it back to all only if Deck turned it on and it is still on priority only. A Do Not Disturb that was already on, or that you changed during the session, is left alone until the next focus. Who owns it (`quietMine`) is kept in prefs, so it survives the app being killed. Checked after each snapshot, on a focus op from the phone, every 30 s from the link service, and on unlink.

## Mac behaviour
- While linked and awake, it long-polls its queue: `GET …/mac?after=0&wait=50`, with a 1 s pause after every poll. The first poll, and the first after an error, uses `wait=0`, so the status is right at once. It keeps no cursor: it deletes what it read (`DELETE …?upto=<highest id read>`), and its list of seen message ids drops any repeat.
- It answers **every** phone message, including an empty `ops` hello, with a fresh snapshot to `phone` (slot `snapshot`). It also posts one when it (re)connects and when its own state changes (Reminders, deadline and focus-session saves, the Inbox note, the focus timer's running/paused/phase). All of these go through one queue: a post about 1 s after the first trigger, folding later ones in, never two at once. A failed post is not retried; the next change or the phone's next hello (at most 5 min away) brings a fresh one.
- It keeps the phone's battery, last 100 notifications and texts sealed with its Vault key in `~/Library/Application Support/Deck/phone.sealed`; Unlink deletes it.
- Settings → Phone shows "Waiting for your phone — scan the code" with the QR code until the first phone message arrives, then "Linked · phone seen <time> ago". A failing poll adds a line saying why.
- On errors it backs off: 5 s, doubling up to 5 min. It retries at once when the Mac wakes or the network changes.

## Phone behaviour
- Changes made on the phone become ops in a local queue file. About 1 s after a change, the phone posts every unsent op as one `ops` message to `mac`. A `200` marks them sent; otherwise they stay unsent and are resent later (the Mac skips repeats). Ops stay drawn on top of the snapshot until their id appears in `applied`, so a ticked task doesn't flicker back; one sent over a day ago and never acknowledged is dropped. An op queued with a delay (Done on a reminder, 6 s) is held back that long on the phone, whatever else sends meanwhile, so Undo can still take it back.
- It also sends an `ops` message, empty if nothing is queued, when it links, when Deck opens or comes back to the front, from **Update now**, and every 5 min from the service. The Mac's answer is the snapshot.
- **Staying connected:** while linked, a foreground service (type `remoteMessaging`, a silent low-importance "Connected to your Mac" notification) long-polls `…/phone?after=0&wait=50`, with a 1 s pause between polls. It applies the newest snapshot, then `DELETE`s up to the highest id it read; like the Mac it keeps no cursor and drops repeats by message id. It backs off on errors like the Mac does (5 s doubling to 5 min); a failed `DELETE` counts as an error. Linking, a new network and a failed send cut the poll (or the backoff wait) short so the next one starts at once.
- More › Your Mac says "Waiting for your Mac" until the first message from the Mac arrives, then "Updated <time> ago" under the Mac's name, or the problem when the last request failed.
- If Android stops that service, the phone still sends and fetches every 15 min through WorkManager (network required), and the service comes back when Deck is opened.
- **Reminders:** the Reminders tab shows the snapshot's tasks as Overdue (a time that passed, or a day before today), Today, Upcoming and No date. Ticking one fades the row out and queues `task.done` 6 s later, with an Undo bar for 5 s that takes it back before it is sent. Quick add (Today) and the Reminders field read the line with the same parser; a line with "remind me (to)" becomes `task.add` while linked (the phrase is dropped from the title), otherwise a calendar event. Deck on the Mac does the same: "remind me" in its quick add makes an Apple Reminder.
- **Reminder alerts:** after every snapshot the phone sets an exact alarm (USE_EXACT_ALARM) for each reminder with a time still to come and cancels the alarms of ones that are gone, done or moved. The notification ("Due 14:00") has a Done button that queues `task.done`. It isn't shown if the reminder is no longer in the phone's view by then. Alarms are set again from the next snapshot after a reboot.
- **Keeping the link running:** after linking, the phone asks Android to stop optimising Deck's battery use. More › Your Mac shows a "Keep Deck connected" row while it still is, leading to the OxygenOS steps.
- When linked, deadlines come from the Mac, including Moodle, custom deadlines and course names. The phone writes them into its own on-phone deadlines calendar for alerts (1 day and 2 h before). Its own Moodle connect is hidden, because the Mac already fetches Moodle.

## Test vectors (all three sides must match)

key `K` = bytes 0…31 (base64url `AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8`)

- `box` = `145e0dce2c533b8b5f1d0b0fde5e860a`
- `enc` = `5c09a971deef14ec0094c63985492ced7ae04ba6897ac1a4ae90f64701d00ffb`
- Sealing plaintext `{"v":1,"id":"t","at":0,"from":"phone","type":"ops","ops":[]}` for queue `mac` with nonce = twelve `0x07` bytes gives the blob (base64):
  `BwcHBwcHBwcHBwcHzHZTbqz8IFhc6MiSfG4URMGTnr141axLN9VpPgfQjQRlPgK2GvJ67BbtKq335IpWITUsnGuIUleJPqDu6fEAXN78wYdHw4YdJrT9Ug==`

## Direct link (same Wi-Fi)

The phone's **Remote** (More › Remote) needs a quick link for the trackpad and keyboard, so it doesn't use the mailbox for those. While a phone is linked, the Mac listens on a TCP port the system picks and advertises it on Bonjour as `_deckdrop._tcp`. While the Remote screen is open, the phone looks for it with NsdManager and connects over Wi-Fi, with Nagle off on both ends. Deck Drop files use the same listener on a connection of their own (see "Deck Drop").

Keys, all from the link key `K`:
- `dk` = `HMAC-SHA256(K, "deck/direct/v1")`. It is used only here.
- Bonjour name = `"Deck "` + lowercase hex of the first 4 bytes of `HMAC-SHA256(dk, "deck/direct/name")`. The phone connects only to the service with its Mac's name. If Bonjour renamed it, the phone accepts that name followed by ` (2)` and so on.
- Per connection: `s` = `HMAC-SHA256(dk, "deck/direct/session" || c)`, where `c` is the challenge below. `s` is the AES-256-GCM key for that connection only.

Frames: a 4-byte big-endian length, then the payload. A payload is at most 1 MiB, and at most 4 KiB before the handshake ends.

1. The Mac accepts and sends one plain frame: `c`, 32 random bytes.
2. Every frame after that is sealed: `nonce (12 random bytes) || AES-256-GCM_s(seq || JSON) || tag (16)`. `seq` is 8 bytes big-endian and starts at 0 in each direction. The AAD is `deck/direct/v1/p2m` (phone to Mac) or `deck/direct/v1/m2p`, so a frame can't be sent back to its sender.
3. The phone's first sealed frame (seq 0) must be `{"type":"hello"}`. Opening it proves the phone holds `K` and saw this connection's `c`. The Mac answers `{"type":"ok","mac":"<name>"}` and then a `state`. The phone sends nothing else until `ok` opens, so a stranger advertising the same name gets nothing it can read.
4. The receiver needs exactly the next `seq`. The Mac closes the connection when a frame doesn't open, repeats or skips a seq, is too big, is anything but `hello` first, or when no hello arrives within 5 s. A frame recorded on one connection doesn't open on another, because `c` and so `s` differ. Only one remote connection at a time: a newer plain hello closes the older one (Deck Drop's `role: drop` connections are left alone). At most 8 connections can be open at once.

Messages, phone → Mac (JSON, after the hello):

| type | fields | Mac does |
|---|---|---|
| `move` | `dx`, `dy` (points, clamped to ±2000) | Moves the pointer. It stops at the edges of the screen it is on. |
| `click` | `button`: `left` or `right` | Clicks where the pointer is. A second left click within 0.4 s counts as a double-click. |
| `scroll` | `dx`, `dy` (whole pixels, finger movement) | Scrolls. Fingers moving up scroll the page down, as with natural scrolling. |
| `text` | `text` (at most 1000 characters) | Types it as Unicode, emoji included. |
| `key` | `key`: `return`, `backspace`, `tab`, `space`, `escape`, `left`, `right`, `up`, `down`, `delete`, `home`, `end`, or one US-layout letter, digit or punctuation key; `mods` (optional): any of `cmd`, `ctrl`, `alt`, `shift` | Presses the key with those modifiers held (a capital letter adds Shift), so `c` + `cmd` is ⌘C. |
| `op` | `op`: a `media.*` or `slides.*` op as in the mailbox, or a focus op | Runs it at once. Other ops are ignored here and go through the mailbox. |
| `call.ring`, `call.end` | as in the mailbox (with `id`, `at`) | As from the mailbox. The phone sends them here when connected, else through the mailbox. |
| `ping` | none | Sent every 5 s. The Mac ignores it. If the Mac has gone away, writing it fails, and the phone starts over. |

Mac → phone: `call.answer` / `call.decline` (`key`, `at`) when the phone is connected, else they go through the mailbox. Also `ok`, then `state` = `{"type":"state","access":bool,"media":<as in the snapshot, or null>}`. A `state` goes out after the hello, 0.6 s after a music op, and when Accessibility changed since the last one (checked on input, at most every 3 s).

The phone sends music and slides commands over this link when it is connected, and through the mailbox otherwise. It sends trackpad and keyboard input only over this link. When the phone isn't on Wi-Fi, or the Mac doesn't show up there within 6 s, the Remote screen says: "Trackpad and keyboard need your phone on the same Wi-Fi as your Mac." Pointer, typing and slides need Accessibility on the Mac. Settings → Phone says when it is missing, and the phone shows a line when `access` is false. While the Slides remote is showing, the volume keys go to the next and previous slide.

Permissions: on the Mac, Info.plist has `NSLocalNetworkUsageDescription` and `NSBonjourServices` = `_deckdrop._tcp`, so macOS asks once about the local network. The phone needs nothing beyond INTERNET: NsdManager and sockets on the Wi-Fi network need no runtime permission on Android 14 and 15.

Test vectors (`K` = bytes 0…31, `c` = 32 bytes of `0x01`):
- `dk` = `76c6190475f9f21da2371715be66bcb2dea1d05faf983dad93e3c43b271e5399`
- Bonjour name = `Deck c15571d3`
- `s` = `3ab085d220f49e8e1045b5d53e95c09bd95157d3bbadce8e12f780f6eec28659`
- `{"type":"hello"}`, seq 0, `p2m`, nonce = twelve `0x07` bytes: `BwcHBwcHBwcHBwcHsdgiKmSCLbDIA/AKnIsCWMV9cqhaMVmRxhrRc7QynONoRQbuojQ69A==`
- `{"type":"ok"}`, seq 0, `m2p`, nonce = twelve `0x09` bytes: `CQkJCQkJCQkJCQkJru2Us541wuqpP9j4zEyzsrErVlc4IQc754QcIgrmEEf7/jerPA==`

## Phone nearby (lock the Mac when the phone leaves)

Off by default. Mac: Settings › Phone › "Lock when my phone leaves", with a distance (Close −70, Same room −80, Far −90 dBm). While it is on, the snapshot carries `"near": true` and the phone advertises over Bluetooth LE from its link service (needs BLUETOOTH_ADVERTISE; More › Your Mac explains it first).

- `nk` = `HMAC-SHA256(K, "deck/near/v1")`, used only here. Window `w` = floor(unix ms / 600 000), so the code changes every 10 min.
- Code = first 8 bytes of `HMAC-SHA256(nk, "deck/near/" || w as 8 bytes big-endian)`. It says nothing about `K`, and strangers can't predict the next one.
- Advertisement: legacy, not connectable, no name: service data for UUID `5C2DE9E4-7BFE-4174-BAE9-D6004BFB13B8` = the code (26 bytes). The phone checks every 30 s and re-advertises when the window, Bluetooth or the setting changes.
- The Mac scans with CoreBluetooth (all advertisements, repeats included) and accepts a code for `w − 1`, `w` or `w + 1`. A recorded code works for at most about 20 min, and replaying it can only keep the Mac unlocked, never unlock it.
- Presence: the signal is smoothed (`s = 0.7 s + 0.3 rssi`, restarted after a 10 s gap). The phone counts as near while `s` ≥ the distance threshold. The Mac locks when the phone hasn't been near for 60 s, only if it was near at least once since the Mac was last unlocked (a phone left at home never locks you out). Paused while the screen is locked or asleep and while Bluetooth is off or not allowed; after a sleep the phone gets a fresh 60 s.
- Lock: `SACLockScreenImmediate` from login.framework (what the menu bar's Lock Screen uses; no permission, works whatever "Require password" says). If it is missing, `pmset displaysleepnow`.
- Mac Info.plist: `NSBluetoothAlwaysUsageDescription`.

Test vectors (`K` = bytes 0…31):
- `nk` = `cb390ed310f0dc465ae175f7b4fbaaf9eef38cc17ec51098abebf608931bc9ab`
- code for `w` = 2944000: `202facd78d3743c0`; for 2944001: `05c1c204e6a2d080`

## Deck Drop

Files between the Mac and the phone, any size, both ways.

**Which way a file goes.** On the same Wi-Fi it goes over the direct link; otherwise the sender seals it and the home server relays it.
- **Phone → Mac:** the phone looks for its Mac on Bonjour (4 s). Found: it pushes the file over a direct-link connection. Not found, or the connection breaks: it relays it and posts `share.file`.
- **Mac → phone:** the phone has no listener of its own, so the Mac posts `drop.offer` and the phone fetches the file over the direct link (looking for 6 s). If the phone can't, it posts `drop.relay`, and the Mac relays it and posts `share.file`. If no fetch starts within 20 s (the phone is off, asleep or away), the Mac relays it anyway; a late fetch then gets `gone`.
- **Asking first:** before a relay send over 50 MB the sender asks once: "Send 1.2 GB through your home server?" The Mac asks with a dialog when it is about to relay. The phone's share sheet asks before it queues the file, when the file is over 50 MB and the Mac isn't found on this Wi-Fi in 3 s. A scan is never asked about (it has its own Send button) and may always be relayed. A shared file over 50 MB that wasn't asked about (a direct send that broke) is not relayed: it stops with "Your Mac isn't on this Wi-Fi."
- **Too big for the server:** the server takes at most 16 GiB sealed (`MAX_TRANSFER`), so a bigger file goes only over the direct link; both senders say so instead of trying.
- **Cancel:** the phone's progress notification has Cancel; on the Mac, the open Island card does. Cancelling a relay upload deletes the half-sent transfer at once (so does an upload that fails); cancelling a relay download on the Mac deletes the server copy.
- **Menu bar:** files dropped on Deck's menu bar icon are sent like files dropped on the Island.

**On the direct link.** A file uses its own TCP connection to the same Bonjour service, with the same challenge, keys and sealed frames as the remote. Its first frame is `{"type":"hello","role":"drop"}`. The Mac answers `ok` and nothing else (no `state`), and a drop connection never replaces the remote's connection (or another drop one). A file on its own connection has its own TCP buffers, so trackpad and keyboard frames never wait behind file data.

| frame | from | fields | does |
|---|---|---|---|
| `file` | sender | `name`, `size`, `kind` (optional: `scan`) | Starts a file. The Mac checks the size (0 to 1 TiB) and its free space first, and answers `cancel` when it won't take it. |
| `chunk` | sender | `data`: base64 of the next bytes, 1 byte to 256 KiB | Appended in order (the frame sequence numbers keep the order). The receiver closes the connection when a chunk is bigger than 256 KiB or would pass `size`. |
| `got` | receiver | none | All `size` bytes are in. Only now does the sender count it as sent. |
| `get` | phone | `offer` | The phone fetches a `drop.offer`. The Mac answers `file` and the chunks, or `gone` when that offer is already going through the server or doesn't exist. |
| `gone` | Mac | none | See `get`. |
| `cancel` | either | `reason` (optional, plain text: "Cancelled on your Mac", "Not enough space on your Mac") | Stop. The receiver deletes what it has. A Mac that gets `cancel` for an offer forgets it. When the Mac cancels a file the phone is sending, it ignores the chunks still on their way; the phone checks for a waiting frame before each chunk, stops, shows the reason, and does not relay the file instead. A phone that gets `cancel` while fetching an offer stops without asking for `drop.relay`. |

The sender sends the next chunk only once the last one has left, so a big file is never read into memory. When the connection drops before `got`, the receiver deletes the partial file (the Mac's sits under a hidden name until then, the phone's is a pending MediaStore item), and the sender relays it instead if it may (see Asking first).

**On the relay.** The file is sealed end to end on the sender, unlike backups: the server only ever holds ciphertext, and the file's name and size travel only inside the sealed `share.file` message.
- `drop key` = `HMAC-SHA256(K, "deck/drop/v1")`, used only for this.
- The file is cut into 4 MiB pieces (the last may be shorter; an empty file is one empty piece). Piece `i` is sealed as `nonce (12 random bytes) || AES-256-GCM(piece) || tag (16)` with AAD `deck/drop/v1/<transferId>/<i>` (i in decimal), so pieces can't be reordered or moved to another transfer. The sealed file is the pieces back to back: `size + 28 × pieces` bytes, and piece `i` starts at `i × (4 MiB + 28)`.
- Sender: `POST /v1/transfer?size=<sealed size>` → `{"id"}`, then one `PUT` per sealed piece. A retry after a break first asks where the server is (`GET …?offset=<sealed size>`: 409 gives the size; whole pieces only, see below). Then it posts `share.file`.
- Receiver: `GET …?offset=<start of the next piece>` until every piece is in (a reply carries at most 64 MiB), opening each piece; it checks that the pieces add up to `size`. Then `DELETE`. A piece that doesn't open stops it with "It didn't arrive whole".
- The Mac retries a lost request up to 5 times; the phone's job is retried by WorkManager (5 attempts, with backoff).

**Where files land.**
- Mac: under a hidden name in ~/Downloads, quarantined like a browser download, then renamed to the sent name cleaned like backup names (no `/ \ :`, no leading dots), with ` 2`, ` 3`… before the extension when the name is taken. The Island shows "<name> from phone" with **Show** (reveal in Finder), and a macOS notification does the same.
- Scans (`kind: scan`, from the phone's scanner): Settings → Phone → **Scans go to** picks a folder (none = Downloads). The Mac reads the PDF's text (first 3 pages, PDFKit) and runs the Organizer's course matching on the file name, then the text; a match goes into that course's subfolder (made if missing), no match into the folder itself.
- Phone: Downloads through MediaStore (Android picks a free name), then a notification that opens the file.

**Progress.** Mac: an Island live activity "To phone" / "From phone" with the file name, percent and a progress line; then an alert "Sent to phone" or why it failed. Phone: each transfer is a WorkManager job (dataSync foreground) with a progress notification and **Cancel**; Cancel tells the Mac (`cancel`) on the direct link and deletes the transfer on the server.

Entry points: Mac — drop files on the Island pill, the Phone page's drop zone, the Finder Service "Send to Phone". Phone — Share → **Send to Mac**, and **Send to Mac** on a scan.

Test vector (`K` = bytes 0…31, transfer `0123456789abcdef0123456789abcdef`, piece 1 = UTF-8 `Deck Drop`, nonce = twelve `0x07` bytes):
- `drop key` = `72946d21a35abc9c867c0ee4e90a527bd8f14cdb6f5f193e531ba16cdf95bc28`
- sealed piece (base64): `BwcHBwcHBwcHBwcHSVbcCeK5CwbTZFEZZax6giSS3wmgpwX9HA==`

## Backups to the home server

Separate from the mailbox: these are **plain files** the user can open on the server. They travel over HTTPS (Funnel) with the same server token `T`. They are not end-to-end encrypted, by the user's choice.

Server folder: `~/Backups/Deck` on the host, mounted at `/backup` in the container. Layout: `<device>/<relative path>`, e.g. `Nord 4/Photos/2026/12/IMG_20261218_101500.jpg`, `Nord 4/Shared/2026-12-18/report.pdf`, `MacBook Pro/Shared/2026-12-18/notes.zip`.

Names: `<device>` is 1–40 characters of letters, digits, space, `_`, `-` or `.` (not starting with `.`). Each path segment is 1–200 characters and at most 250 UTF-8 bytes (room for `.part` in the 255-byte limit), doesn't end in `.part`, has no `/`, `\` or NUL, and isn't `.`/`..` or starting with `.`. At most 8 segments. Anything else gets **400**.

| Request | Does |
|---|---|
| `GET /v1/backup/status?device=<d>&path=<p>` | `200 {"state":"done","size":n}` if the final file exists, `{"state":"partial","size":n}` if an upload is in progress (bytes received so far), `{"state":"none","size":0}` otherwise. |
| `PUT /v1/backup/file?device=<d>&path=<p>&offset=<o>&total=<N>&mtime=<unix ms>` | Body: the next chunk, 1 byte–8 MiB. `offset` must equal the bytes already received for that path, else **409** `{"size":<received>}` so the client resumes from there. The `.part` file keeps `mtime` as its modification time, and resuming needs the same `mtime` (compared in whole seconds), else **409** `{"exists":true}`: another file with this name is half-uploaded. When received = `total`, the `.part` file is renamed to the final name, then its modification time is set to `mtime` and the folder is synced, and the reply is `{"state":"done","size":N}`. Otherwise `{"state":"partial","size":received}`. If a final file already exists: same size and `mtime` → `{"state":"done"}` without writing (dedupe); otherwise → **409** `{"exists":true}`, and the client retries with ` (2)`, ` (3)`… before the extension. `total` is at most 20 GiB. Uploads are refused with **507** when the server's free space would drop under 10 GiB. |

`.part` files not written to for 7 days (by their ctime, since their mtime is the original file's) are deleted by the hourly cleanup. The server never lists or serves backup contents (no download API); the user reads them on the server itself.

Phone:
- **Back up (Share menu):** "Back up to home server" saves shared files under `Shared/<date>/`. They upload in 8 MiB chunks through a WorkManager job (any network), resume after failures, and show a notification with progress and "Backed up".
- **Photos automatically:** opt-in. Photos and videos from MediaStore go to `Photos/<yyyy>/<MM>/<file name>`, using DATE_TAKEN, else DATE_ADDED. It runs on Wi-Fi (unmetered) and while charging, as a long-running WorkManager job (foreground type dataSync). Uploads are oldest first, and progress is kept per item so it resumes. Original files are read with ACCESS_MEDIA_LOCATION + `MediaStore.setRequireOriginal`, so location data is kept. A "Back up now" button ignores the charging rule but still needs Wi-Fi.

Mac: "Back up to home server" from the Phone page drop zone and a Finder Service. It uses the same chunked upload in 4 MiB chunks, to `<Mac name>/Shared/<date>/`. A `done` status isn't trusted on size alone: it sends the first chunk and the server answers `done` (same file) or `exists` (next name).
