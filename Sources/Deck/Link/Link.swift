import AppKit
import CryptoKit
import EventKit
import Security
import SwiftData

/// The Mac side of the phone link (docs/sync.md): pairing link, sealed messages, ops and the snapshot sent back.
enum Link {
    static let seenKey = "linkAppliedOps"
    static let macName = Host.current().localizedName ?? "Mac"

    // MARK: pairing

    /// `deck://link?u=…&t=…&k=…&n=…`, the text in the QR code.
    static func url(server: Server, key: Data, name: String) -> String {
        func esc(_ s: String) -> String { s.addingPercentEncoding(withAllowedCharacters: unreserved) ?? "" }
        return "deck://link?u=\(esc(server.base.absoluteString))&t=\(esc(server.token))&k=\(base64url(key))&n=\(esc(name))"
    }

    private static let unreserved = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~")

    static func base64url(_ d: Data) -> String {
        d.base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_")
            .trimmingCharacters(in: CharacterSet(charactersIn: "="))
    }

    /// The mailbox server: its base URL and the token that lets us use it.
    struct Server: Equatable { var base: URL, token: String }

    /// `deck-server://<host>/<path>?t=<token>` → `https://<host>/<path>`. Only Tailscale Funnel hosts (`*.ts.net`).
    static func server(_ text: String) -> Server? {
        guard let c = URLComponents(string: text.trimmingCharacters(in: .whitespacesAndNewlines)), c.scheme == "deck-server",
              c.user == nil, c.password == nil, let host = c.host?.lowercased(), host.count > 7, host.hasSuffix(".ts.net"),
              let t = c.queryItems?.first(where: { $0.name == "t" })?.value, !t.isEmpty,
              t.unicodeScalars.allSatisfy({ unreserved.contains($0) || $0 == "=" }) else { return nil }
        var u = URLComponents()
        u.scheme = "https"
        u.host = host
        u.port = c.port
        u.path = c.path.hasSuffix("/") ? String(c.path.dropLast()) : c.path
        return u.url.map { Server(base: $0, token: t) }
    }

    // MARK: messages

    /// Names the mailbox: lowercase hex of the first 16 bytes of HMAC-SHA256(K, "deck/box/v1").
    static func box(_ key: Data) -> String {
        HMAC<SHA256>.authenticationCode(for: Data("deck/box/v1".utf8), using: SymmetricKey(data: key)).prefix(16)
            .map { String(format: "%02x", $0) }.joined()
    }

    /// The AES-256-GCM key: HMAC-SHA256(K, "deck/enc/v1").
    static func enc(_ key: Data) -> SymmetricKey {
        SymmetricKey(data: Data(HMAC<SHA256>.authenticationCode(for: Data("deck/enc/v1".utf8), using: SymmetricKey(data: key))))
    }

    /// The queue name goes into the AAD, so a message can't be replayed into another box or queue.
    private static func aad(_ key: Data, _ to: String) -> Data { Data("deck/v1/\(box(key))/\(to)".utf8) }

    /// nonce || ciphertext || tag.
    static func seal(_ plain: Data, key: Data, to: String, nonce: AES.GCM.Nonce = AES.GCM.Nonce()) throws -> Data {
        guard let blob = try AES.GCM.seal(plain, using: enc(key), nonce: nonce, authenticating: aad(key, to)).combined else {
            throw CryptoKitError.incorrectParameterSize
        }
        return blob
    }

    /// Nil for a blob that doesn't open: wrong key, tampered or meant for another queue.
    static func open(_ blob: Data, key: Data, to: String) -> Data? {
        guard let sealed = try? AES.GCM.SealedBox(combined: blob) else { return nil }
        return try? AES.GCM.open(sealed, using: enc(key), authenticating: aad(key, to))
    }

    /// A message from the phone. `ops` is set for type `ops`.
    struct Message: Decodable { let id: String, at: Double, type: String, ops: [Incoming]? }

    /// A message from this Mac, ready to seal.
    static func message(_ type: String, _ fields: [String: Any] = [:], now: Date = .now) -> Data {
        let m = fields.merging(["v": 1, "id": UUID().uuidString.lowercased(), "at": ms(now), "from": "mac", "type": type]) { $1 }
        return (try? JSONSerialization.data(withJSONObject: m)) ?? Data("{}".utf8)
    }

    /// True for a message not seen before (the last 2000 ids are remembered) and at most 14 days old.
    static func accept(_ m: Message, seen: inout [String], now: Date) -> Bool {
        guard !seen.contains(m.id), Double(ms(now)) - m.at <= 14 * 86_400_000 else { return false }
        seen.append(m.id)
        if seen.count > 2000 { seen.removeFirst(seen.count - 2000) }
        return true
    }

    static func ms(_ d: Date) -> Int64 { Int64((d.timeIntervalSince1970 * 1000).rounded()) }

    // MARK: ops

    enum Op: Equatable {
        case note(String)
        case taskAdd(title: String, due: Date?, hasTime: Bool)
        case taskDone(String)
        case deadlineAdd(title: String, course: String, due: Date, kind: String)
        case deadlineProgress(key: String, progress: String)
        case focusStart(Int)
        case focusStop
        case mediaToggle, mediaNext, mediaPrevious
        case mediaVolume(Int)
        /// `next`, `previous`, `start` or `end` (the phone as a remote).
        case slides(String)
        case noteSave(id: String?, local: String?, title: String, body: String, base: Int64)
        case noteDelete(id: String?, local: String?, base: Int64)
        /// The phone, from anywhere: lock this Mac, or send back one camera photo.
        case macLock, macLook

        /// Only worth running right away: a late one would surprise you.
        var live: Bool {
            switch self {
            case .focusStart, .focusStop, .mediaToggle, .mediaNext, .mediaPrevious, .mediaVolume, .slides, .macLock, .macLook: true
            default: false
            }
        }
    }

    /// One op as sent. `op` is nil when the type is unknown or a field is missing or wrong, so it's skipped.
    struct Incoming: Decodable {
        let id: String?
        let at: Double?
        let op: Op?
        private enum K: String, CodingKey { case id, at, type, text, title, due, hasTime, taskId, course, kind, key, progress, minutes, value, noteId, local, body, base }

        init(from decoder: Decoder) throws {
            let c = try? decoder.container(keyedBy: K.self)
            func s(_ k: K) -> String? { try? c?.decodeIfPresent(String.self, forKey: k) }
            let due = (try? c?.decodeIfPresent(Double.self, forKey: .due)).map { Date(timeIntervalSince1970: $0 / 1000) }
            let base = Int64((try? c?.decodeIfPresent(Double.self, forKey: .base)) ?? 0)
            id = s(.id)
            at = try? c?.decodeIfPresent(Double.self, forKey: .at)
            switch s(.type) {
            case "note": op = s(.text).map { .note($0) }
            case "task.add":
                op = s(.title).map { .taskAdd(title: $0, due: due, hasTime: (try? c?.decodeIfPresent(Bool.self, forKey: .hasTime)) ?? false) }
            case "task.done": op = s(.taskId).map { .taskDone($0) }
            case "deadline.add":
                guard let title = s(.title), let due else { op = nil; return }
                op = .deadlineAdd(title: title, course: s(.course) ?? "", due: due, kind: s(.kind) ?? DeadlineKind.assignment.rawValue)
            case "deadline.progress":
                guard let key = s(.key), let p = s(.progress), ["notStarted", "inProgress", "submitted", "done"].contains(p) else { op = nil; return }
                op = .deadlineProgress(key: key, progress: p)
            case "focus.start":
                op = (try? c?.decodeIfPresent(Int.self, forKey: .minutes)).flatMap { $0 > 0 ? .focusStart($0) : nil }
            case "focus.stop": op = .focusStop
            case "media.toggle": op = .mediaToggle
            case "media.next": op = .mediaNext
            case "media.previous": op = .mediaPrevious
            case "media.volume": op = (try? c?.decodeIfPresent(Int.self, forKey: .value)).map { .mediaVolume(min(max($0, 0), 100)) }
            case "slides.next", "slides.previous", "slides.start", "slides.end": op = s(.type).map { .slides(String($0.dropFirst(7))) }
            case "note.save":
                guard let body = s(.body) else { op = nil; return }
                op = .noteSave(id: s(.noteId), local: s(.local), title: s(.title) ?? "", body: body, base: base)
            case "note.delete": op = .noteDelete(id: s(.noteId), local: s(.local), base: base)
            case "mac.lock": op = .macLock
            case "mac.look": op = .macLook
            default: op = nil
            }
        }
    }

    /// The ops to run now: understood and not applied before. Every id is remembered (the last 1000),
    /// so an op the phone resends after a lost reply is skipped. The newest 200 ids go back in every snapshot as `applied`.
    /// Focus and music commands over 10 minutes old (sent while the Mac slept) are acknowledged but not run;
    /// 10 minutes is far more than any clock difference between the devices.
    static func fresh(_ ops: [Incoming], seen: inout [String], now: Date = .now) -> [Op] {
        var out: [Op] = []
        for o in ops {
            guard let id = o.id, !seen.contains(id) else { continue }
            seen.append(id)
            guard let op = o.op else { continue }
            if op.live, let at = o.at, now.timeIntervalSince1970 - at / 1000 > 600 { continue }
            out.append(op)
        }
        if seen.count > 1000 { seen.removeFirst(seen.count - 1000) }
        return out
    }

    /// The ids the phone may drop from its pending list: the last 200 applied.
    static func applied() -> [String] { Array((UserDefaults.standard.stringArray(forKey: seenKey) ?? []).suffix(200)) }

    /// A deadline's id across both devices.
    static func key(sourceUID: String?, title: String, due: Date) -> String {
        sourceUID ?? "\(title)|\(Int(due.timeIntervalSince1970))"
    }

    @MainActor static func apply(_ op: Op) {
        switch op {
        case .note(let text): NoteFiles.appendToInbox(text)
        case .taskAdd(let title, let due, let hasTime): Planner.shared.addTask(title, due: due, hasTime: hasTime)
        case .taskDone(let id): Planner.shared.complete(PlanTask(id: id, title: "", due: nil, done: false))
        case .deadlineAdd(let title, let course, let due, let kind):
            Store.context.insert(Deadline(title: title, course: course, due: due, kind: DeadlineKind(rawValue: kind) ?? .assignment))
            try? Store.context.save()
        case .deadlineProgress(let key, let progress):
            let all = (try? Store.context.fetch(FetchDescriptor<Deadline>())) ?? []
            guard let d = all.first(where: { Self.key(sourceUID: $0.sourceUID, title: $0.title, due: $0.due) == key }) else { return }
            d.progress = progress
            // "done" is Submitted on the Mac; moving back to not started or in progress is the Mac's "Not done".
            if progress == "done" { d.done = true } else if progress != "submitted" { d.done = false }
            try? Store.context.save()
        case .focusStart(let minutes): FocusTimer.shared.start(minutes: minutes)
        case .focusStop: FocusTimer.shared.stop()
        case .mediaToggle: NowPlaying.shared.playPause()
        case .mediaNext: NowPlaying.shared.next()
        case .mediaPrevious: NowPlaying.shared.previous()
        case .mediaVolume(let v): SystemVolume.set(v)
        case .slides(let action): RemoteInput.slides(action)
        case .macLock: Nearby.lockScreen()   // the lock notification then sends a snapshot with `locked`
        case .macLook: Task { await Look.snap() }
        case .noteSave(let id, let local, let title, let body, let base): PhoneNotes.save(id: id, local: local, title: title, body: body, base: base)
        case .noteDelete(let id, let local, let base): PhoneNotes.delete(id: id, local: local, base: base)
        }
    }

    // MARK: snapshot

    struct FocusState { var running: Bool, paused: Bool, rest: Bool, remaining: Int }

    /// The reply: this Mac's state after the ops ran, as docs/sync.md lays it out.
    static func snapshot(now: Date, mac: String, tasks: [PlanTask], deadlines: [Deadline], inbox: String,
                         focus: FocusState, sessions: [(start: Date, minutes: Int)], media: Any = NSNull(),
                         events: [[String: Any]] = [], applied: [String] = [], cal: Calendar = .current) -> [String: Any] {
        let weekEnd = cal.date(byAdding: .day, value: 8, to: cal.startOfDay(for: now))!
        let dated = tasks.filter { $0.due.map { $0 < weekEnd } ?? false }.sorted { $0.due! < $1.due! }
        let later = tasks.filter { $0.due.map { $0 >= weekEnd } ?? false }.sorted { $0.due! < $1.due! }
        let shownTasks = (dated + tasks.filter { $0.due == nil } + later).prefix(100).map { t -> [String: Any] in
            ["id": t.id, "title": t.title, "due": t.due.map { ms($0) as Any } ?? NSNull(), "hasTime": t.hasTime]
        }
        let shownDeadlines = deadlines.filter { $0.due >= now - 7 * 86_400 && $0.due <= now + 60 * 86_400 }.sorted { $0.due < $1.due }.map { d -> [String: Any] in
            ["key": key(sourceUID: d.sourceUID, title: d.title, due: d.due), "title": d.title, "course": d.course,
             "courseName": CourseNames.name(d.course), "due": ms(d.due), "kind": d.kind, "progress": d.done ? "done" : d.progress]
        }
        let lines = inbox.split(whereSeparator: \.isNewline).map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
        let ticking = focus.running && !focus.paused
        let today = sessions.filter { cal.isDate($0.start, inSameDayAs: now) }.map(\.minutes).reduce(0, +)
        return [
            "at": ms(now), "mac": mac, "tasks": shownTasks, "deadlines": shownDeadlines, "inbox": Array(lines.suffix(5)),
            "focus": ["running": focus.running, "paused": focus.paused, "phase": focus.rest ? "rest" : "focus",
                      "endsAt": ticking ? ms(now + Double(focus.remaining)) : NSNull(), "remaining": focus.remaining,
                      "todayMinutes": today, "streak": Days.streak(sessions.map(\.start), today: now, cal: cal)] as [String: Any],
            "media": media, "events": events, "applied": applied,
        ]
    }

    /// The snapshot's `events`: now to the end of tomorrow, every calendar, at most 40, read live from EventKit.
    /// Cancelled ones are left out (Exchange often cancels rather than deletes).
    @MainActor static func events(now: Date = .now, cal: Calendar = .current) -> [[String: Any]] {
        let p = Planner.shared
        guard p.calendarAccess else { return [] }
        let end = cal.date(byAdding: .day, value: 2, to: cal.startOfDay(for: now))!
        return p.store.events(matching: p.store.predicateForEvents(withStart: now, end: end, calendars: nil))
            .filter { $0.endDate > now && $0.status != .canceled }
            .sorted { $0.startDate < $1.startDate }.prefix(40).map { e in
                let c = e.calendar?.cgColor.flatMap { NSColor(cgColor: $0)?.usingColorSpace(.sRGB) }
                return ["title": e.title ?? "", "start": ms(e.startDate), "end": ms(e.endDate), "allDay": e.isAllDay,
                        "calendar": e.calendar?.title ?? "", "color": c.map { hex(red: $0.redComponent, green: $0.greenComponent, blue: $0.blueComponent) } ?? ""]
            }
    }

    /// "#RRGGBB".
    static func hex(red: CGFloat, green: CGFloat, blue: CGFloat) -> String {
        func b(_ v: CGFloat) -> Int { Int((min(max(v, 0), 1) * 255).rounded()) }
        return String(format: "#%02X%02X%02X", b(red), b(green), b(blue))
    }

    @MainActor static func snapshot() async -> [String: Any] {
        let tasks = await Planner.shared.openTasks()
        let t = FocusTimer.shared
        let sessions = ((try? Store.context.fetch(FetchDescriptor<FocusSession>())) ?? []).map { (start: $0.start, minutes: $0.minutes) }
        var s = snapshot(now: .now, mac: macName, tasks: tasks, deadlines: (try? Store.context.fetch(FetchDescriptor<Deadline>())) ?? [],
                            inbox: NoteFiles.read(NoteFiles.inboxURL) ?? "",
                            focus: FocusState(running: t.running, paused: t.paused, rest: t.phase == .rest, remaining: t.remaining),
                            sessions: sessions, media: NowPlaying.live.value.map { media($0, volume: SystemVolume.get()) } ?? NSNull(),
                            events: events(), applied: applied())
        s["near"] = Nearby.on   // the phone sends its Bluetooth code only while this is on
        s["locked"] = Look.screenLocked()
        return s
    }

    /// The snapshot's `media`: what's playing and the output volume, or null when nothing is.
    static func media(title: String?, artist: String?, app: String?, playing: Bool, volume: Int?) -> Any {
        guard let title else { return NSNull() }
        return ["title": title, "artist": artist ?? "", "app": app ?? "", "playing": playing, "volume": volume ?? 0] as [String: Any]
    }

    @MainActor static func media(_ np: NowPlaying, volume: Int?) -> Any {
        media(title: np.title, artist: np.artist, app: np.app, playing: np.isPlaying, volume: volume)
    }
}

/// One Keychain generic-password item (this-device-only), shared by the link key, server link and Moodle link.
struct KeychainItem {
    let service: String, account: String, label: String
    private var query: [String: Any] { [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service, kSecAttrAccount as String: account] }

    func load() -> Data? {
        var found: CFTypeRef?
        guard SecItemCopyMatching(query.merging([kSecReturnData as String: true]) { $1 } as CFDictionary, &found) == errSecSuccess else { return nil }
        return found as? Data
    }

    /// Replaces any old value. False when the Keychain won't take it.
    @discardableResult func save(_ data: Data) -> Bool {
        delete()
        let add = query.merging([kSecValueData as String: data, kSecAttrLabel as String: label,
                                 kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly]) { $1 }
        return SecItemAdd(add as CFDictionary, nil) == errSecSuccess
    }

    func delete() { SecItemDelete(query as CFDictionary) }
}

/// The link key: 32 random bytes, only in the Keychain.
enum LinkKey {
    private static let item = KeychainItem(service: "com.nav.deck.link", account: "phone", label: "Deck phone link key")

    static func load() -> Data? { item.load().flatMap { $0.count == 32 ? $0 : nil } }

    /// A new key, replacing any old one. Nil when the Keychain won't take it.
    static func make() -> Data? {
        let key = SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
        return item.save(key) ? key : nil
    }

    static func delete() { item.delete() }
}

/// The mailbox server link (base URL and token), only in the Keychain.
enum MailboxServer {
    private static let item = KeychainItem(service: "com.nav.deck.link", account: "server", label: "Deck phone mailbox server")

    static func load() -> Link.Server? { item.load().flatMap { Link.server(String(decoding: $0, as: UTF8.self)) } }

    /// Keeps the server link as pasted; it is parsed again on load.
    static func save(_ link: String) -> Bool { item.save(Data(link.trimmingCharacters(in: .whitespacesAndNewlines).utf8)) }
}
