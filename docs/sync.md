# Mac ↔ phone link

Deck on the Mac is the hub: it owns your Reminders, notes, focus timer and deadlines. Deck on the phone sends what you changed and gets a small snapshot back. They talk directly over your Tailscale network. There is no server and no cloud file.

## Transport
- HTTP/1.1 on TCP port **7419**. The Mac listens with `NWListener`.
- The Mac accepts a connection only when the remote address is a Tailscale address: `100.64.0.0/10` or `fd7a:115c:a1e0::/48`. Anything else is closed at once.
- Tailscale (WireGuard) encrypts the link. Each request is also signed, so other devices on your tailnet can't use it either.

## Pairing
1. On the Mac, go to Settings → Phone → **Link a phone**. Deck makes a random 32-byte key, keeps it in the Keychain, and shows a QR code (CoreImage `CIQRCodeGenerator`) for:
   `deck://link?h=<Mac's Tailscale IPv4, 100.x.y.z>&p=7419&k=<key, base64url, no padding>&n=<Mac name, URL-encoded>`
2. Scan it with the phone's own camera app. Android opens Deck through an intent filter on `deck://link`. You can also paste the same text into Deck on the phone. The phone keeps h, p, k and n in private prefs (backup is off).
3. **Unlink** on either side deletes the key.

The Mac reads its Tailscale IP with `/Applications/Tailscale.app/Contents/MacOS/Tailscale ip -4`. If Tailscale is stopped, the Mac shows "Turn on Tailscale", which runs `… Tailscale up`.

## Request
`POST /v1/sync`, `Content-Type: application/json`, with these headers:
- `X-Deck-Time`: Unix seconds.
- `X-Deck-Sig`: lowercase hex of `HMAC-SHA256(key, "<X-Deck-Time>\n<raw body bytes>")`.

The Mac rejects the request with **401** when the signature is wrong or the time is more than 300 s from its clock. It rejects bodies over 1 MB with **413**.

Body:
```json
{ "ops": [ { "id": "uuid", "at": 1794907800000, "type": "…", … } ] }
```

Ops are applied in order. The Mac remembers the last 1000 op ids it applied, so it skips an op it has already seen (the phone resends after a failed reply). An op it doesn't understand, or one whose task or deadline is gone, is skipped without error.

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

## Response
`200` with this snapshot of the Mac's state after the ops ran:
```json
{
  "at": 1794907800000,
  "mac": "Nav's MacBook Air",
  "tasks": [ { "id": "…", "title": "…", "due": 1794907800000, "hasTime": true } ],
  "deadlines": [ { "key": "…", "title": "…", "course": "M26CS9.429", "courseName": "Data Systems",
                   "due": 1794907800000, "kind": "assignment", "progress": "inProgress" } ],
  "inbox": [ "- 16 Nov 2026 at 15:20  call mum" ],
  "focus": { "running": true, "paused": false, "phase": "focus", "endsAt": 1794909300000,
             "remaining": 1500, "todayMinutes": 50, "streak": 4 }
}
```
- `tasks`: incomplete reminders, at most 50. Those due by the end of the next 7 days come first, then undated ones.
- `deadlines`: every deadline not done and due within the next 60 days, plus ones done or due in the last 7 days (so the phone's Done list has them). `courseName` is `CourseNames.name(course)`.
- `inbox`: the last 5 non-empty lines of the Inbox note.
- `focus`: `endsAt` is null when the timer isn't running or is paused. `remaining` is in seconds.

## Phone behaviour
- Changes made on the phone become ops in a local queue file. Tick a task, add a note, change a deadline's status, add a deadline, start or stop focus.
- The phone syncs when the app opens, about 1 s after any change, from **Update now**, and every 30 min through WorkManager (network required).
- A successful reply clears the ops it covered and replaces the stored snapshot. After a failure the queue stays, and the screen shows the last snapshot with "Mac not reachable · last synced 12 min ago".
- Tailscale: before a background sync, if no VPN is up, the phone broadcasts `com.tailscale.ipn.CONNECT_VPN` to `com.tailscale.ipn/.IPNReceiver` and waits up to 20 s. Afterwards it sends `DISCONNECT_VPN`, but only if it was the one that turned Tailscale on.
- When linked, deadlines come from the Mac, including Moodle, custom deadlines and course names. The phone writes them into its own on-phone deadlines calendar for alerts (1 day and 2 h before). Its own Moodle connect is hidden, because the Mac already fetches Moodle.

## Test vector (both sides must match)
key = bytes 0…31 (base64url `AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8`), time `1794907800`, body `{"ops":[]}`
→ `X-Deck-Sig: 6a0da27f44e8c682ec9a691f34d1543b8e6bed5183e6356c0e2c4c6ac88f3d11`
