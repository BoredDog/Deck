import Foundation
import CryptoKit
import Network
import Security
import SwiftData

/// The Mac side of the phone link (docs/sync.md): pairing link, request checks, ops and the snapshot sent back.
enum Link {
    static let port: UInt16 = 7419
    static let maxBody = 1 << 20
    static let seenKey = "linkAppliedOps"
    static let macName = Host.current().localizedName ?? "Mac"

    // MARK: pairing

    /// `deck://link?h=…&p=7419&k=…&n=…`, the text in the QR code.
    static func url(host: String, key: Data, name: String) -> String {
        let unreserved = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~")
        let n = name.addingPercentEncoding(withAllowedCharacters: unreserved) ?? ""
        return "deck://link?h=\(host)&p=\(port)&k=\(base64url(key))&n=\(n)"
    }

    static func base64url(_ d: Data) -> String {
        d.base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_")
            .trimmingCharacters(in: CharacterSet(charactersIn: "="))
    }

    // MARK: request checks

    /// Lowercase hex of HMAC-SHA256(key, "<time>\n<body>").
    static func signature(key: Data, time: String, body: Data) -> String {
        HMAC<SHA256>.authenticationCode(for: Data("\(time)\n".utf8) + body, using: SymmetricKey(data: key))
            .map { String(format: "%02x", $0) }.joined()
    }

    /// Signed with the key and sent within 5 minutes of this Mac's clock. CryptoKit compares in constant time.
    static func verify(key: Data, time: String, sig: String, body: Data, now: Date) -> Bool {
        guard let t = Double(time), abs(now.timeIntervalSince1970 - t) <= 300, let mac = hex(sig) else { return false }
        return HMAC<SHA256>.isValidAuthenticationCode(mac, authenticating: Data("\(time)\n".utf8) + body, using: SymmetricKey(data: key))
    }

    private static func hex(_ s: String) -> Data? {
        guard s.count == 64 else { return nil }
        var out = Data()
        var i = s.startIndex
        while i < s.endIndex {
            let j = s.index(i, offsetBy: 2)
            guard let b = UInt8(s[i..<j], radix: 16) else { return nil }
            out.append(b)
            i = j
        }
        return out
    }

    /// Tailscale addresses only: 100.64.0.0/10 and fd7a:115c:a1e0::/48.
    static func isTailscale(_ host: NWEndpoint.Host) -> Bool {
        switch host {
        case .ipv4(let a): return isTailscale(v4: a.rawValue)
        case .ipv6(let a):
            if let v4 = a.asIPv4 { return isTailscale(v4: v4.rawValue) }
            return a.rawValue.prefix(6) == Data([0xfd, 0x7a, 0x11, 0x5c, 0xa1, 0xe0])
        default: return false
        }
    }

    private static func isTailscale(v4 b: Data) -> Bool { b.count == 4 && b[b.startIndex] == 100 && b[b.startIndex + 1] & 0xC0 == 64 }

    // MARK: HTTP

    struct Request: Equatable { var method: String, path: String, headers: [String: String], body: Data }
    enum Parse: Equatable { case incomplete, failed(Int), request(Request) }

    /// Reads one HTTP/1.1 request from the bytes received so far. Header names are lowercased.
    static func parse(_ data: Data) -> Parse {
        guard let end = data.firstRange(of: Data("\r\n\r\n".utf8)) else { return data.count > 16_384 ? .failed(431) : .incomplete }
        let lines = String(decoding: data[..<end.lowerBound], as: UTF8.self).components(separatedBy: "\r\n")
        let first = lines[0].split(separator: " ")
        guard first.count == 3 else { return .failed(400) }
        var headers: [String: String] = [:]
        for line in lines.dropFirst() {
            guard let colon = line.firstIndex(of: ":") else { continue }
            headers[line[..<colon].lowercased()] = line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
        }
        guard let length = Int(headers["content-length"] ?? "0"), length >= 0 else { return .failed(400) }
        guard length <= maxBody else { return .failed(413) }
        guard data.count - end.upperBound >= length else { return .incomplete }
        let start = end.upperBound
        return .request(Request(method: String(first[0]), path: String(first[1]), headers: headers, body: Data(data[start..<start + length])))
    }

    /// The error status for a request that isn't a correctly signed sync, or nil.
    static func reject(_ r: Request, key: Data, now: Date) -> Int? {
        guard r.method == "POST", r.path == "/v1/sync" else { return 404 }
        guard verify(key: key, time: r.headers["x-deck-time"] ?? "", sig: r.headers["x-deck-sig"] ?? "", body: r.body, now: now) else { return 401 }
        return nil
    }

    static func response(_ status: Int, _ body: Data = Data()) -> Data {
        let reason = [200: "OK", 400: "Bad Request", 401: "Unauthorized", 404: "Not Found", 413: "Payload Too Large", 431: "Request Header Fields Too Large"][status] ?? "Error"
        let head = "HTTP/1.1 \(status) \(reason)\r\nContent-Type: application/json\r\nContent-Length: \(body.count)\r\nConnection: close\r\n\r\n"
        return Data(head.utf8) + body
    }

    // MARK: ops

    enum Op: Equatable {
        case note(String)
        case taskAdd(title: String, due: Date?, hasTime: Bool)
        case taskDone(String)
        case deadlineAdd(title: String, course: String, due: Date, kind: String)
        case deadlineProgress(key: String, progress: String)
        case focusStart(Int)
        case focusStop
    }

    struct Body: Decodable { let ops: [Incoming] }

    /// One op as sent. `op` is nil when the type is unknown or a field is missing or wrong, so it's skipped.
    struct Incoming: Decodable {
        let id: String?
        let op: Op?
        private enum K: String, CodingKey { case id, type, text, title, due, hasTime, taskId, course, kind, key, progress, minutes }

        init(from decoder: Decoder) throws {
            let c = try? decoder.container(keyedBy: K.self)
            func s(_ k: K) -> String? { try? c?.decodeIfPresent(String.self, forKey: k) }
            let due = (try? c?.decodeIfPresent(Double.self, forKey: .due)).map { Date(timeIntervalSince1970: $0 / 1000) }
            id = s(.id)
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
            default: op = nil
            }
        }
    }

    /// The ops to run now: understood and not applied before. Every id is remembered (the last 1000),
    /// so an op the phone resends after a lost reply is skipped.
    static func fresh(_ ops: [Incoming], seen: inout [String]) -> [Op] {
        var out: [Op] = []
        for o in ops {
            guard let id = o.id, !seen.contains(id) else { continue }
            seen.append(id)
            if let op = o.op { out.append(op) }
        }
        if seen.count > 1000 { seen.removeFirst(seen.count - 1000) }
        return out
    }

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
        }
    }

    // MARK: snapshot

    struct FocusState { var running: Bool, paused: Bool, rest: Bool, remaining: Int }

    /// The reply: this Mac's state after the ops ran, as docs/sync.md lays it out.
    static func snapshot(now: Date, mac: String, tasks: [PlanTask], deadlines: [Deadline], inbox: String,
                         focus: FocusState, sessions: [(start: Date, minutes: Int)], cal: Calendar = .current) -> [String: Any] {
        func ms(_ d: Date) -> Int64 { Int64((d.timeIntervalSince1970 * 1000).rounded()) }
        let weekEnd = cal.date(byAdding: .day, value: 8, to: cal.startOfDay(for: now))!
        let dated = tasks.filter { $0.due.map { $0 < weekEnd } ?? false }.sorted { $0.due! < $1.due! }
        let shownTasks = (dated + tasks.filter { $0.due == nil }).prefix(50).map { t -> [String: Any] in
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
        ]
    }

    @MainActor static func snapshot() async -> Data {
        let tasks = await Planner.shared.openTasks()
        let t = FocusTimer.shared
        let sessions = ((try? Store.context.fetch(FetchDescriptor<FocusSession>())) ?? []).map { (start: $0.start, minutes: $0.minutes) }
        let snap = snapshot(now: .now, mac: macName, tasks: tasks, deadlines: (try? Store.context.fetch(FetchDescriptor<Deadline>())) ?? [],
                            inbox: NoteFiles.read(NoteFiles.inboxURL) ?? "",
                            focus: FocusState(running: t.running, paused: t.paused, rest: t.phase == .rest, remaining: t.remaining),
                            sessions: sessions)
        return (try? JSONSerialization.data(withJSONObject: snap)) ?? Data("{}".utf8)
    }
}

/// The link key: 32 random bytes, only in the Keychain.
enum LinkKey {
    private static let item: [String: Any] = [kSecClass as String: kSecClassGenericPassword,
                                              kSecAttrService as String: "com.nav.deck.link", kSecAttrAccount as String: "phone"]

    static func load() -> Data? {
        var found: CFTypeRef?
        guard SecItemCopyMatching(item.merging([kSecReturnData as String: true]) { $1 } as CFDictionary, &found) == errSecSuccess,
              let data = found as? Data, data.count == 32 else { return nil }
        return data
    }

    /// A new key, replacing any old one. Nil when the Keychain won't take it.
    static func make() -> Data? {
        delete()
        let key = SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
        let add = item.merging([kSecValueData as String: key, kSecAttrLabel as String: "Deck phone link key",
                                kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly]) { $1 }
        return SecItemAdd(add as CFDictionary, nil) == errSecSuccess ? key : nil
    }

    static func delete() { SecItemDelete(item as CFDictionary) }
}
