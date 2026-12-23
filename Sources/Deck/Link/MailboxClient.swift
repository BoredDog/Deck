import AppKit
import Combine
import EventKit
import Network
import SwiftData

/// Talks to the phone through the mailbox on the home server (docs/sync.md "Mac behaviour"): long-polls the `mac` queue,
/// applies the phone's ops on the main actor, and posts a snapshot to `phone` after every phone message and when this Mac's state changes.
@MainActor final class MailboxClient: ObservableObject {
    static let shared = MailboxClient()
    @Published private(set) var linked = LinkKey.load() != nil
    /// When a message from the phone last arrived: the only real sign that the phone is there.
    @Published private(set) var lastSync = UserDefaults.standard.object(forKey: "linkLastSync") as? Date
    @Published private(set) var server = MailboxServer.load()
    /// Why the last poll failed; nil while the mailbox answers.
    @Published private(set) var problem: String?

    private var loop: Task<Void, Never>?
    private var posting: Task<Void, Never>?
    private var snapshotDue = false
    private var notesPosting: Task<Void, Never>?
    private var notesDue = false
    /// What the last `notes` message that reached the mailbox held, so a hello re-sends them only when they changed.
    private var notesHash: Int?
    private var bag: [AnyCancellable] = []
    private var path: NWPathMonitor?
    private var pathSeen = false
    private static let messagesKey = "linkSeenMessages"

    private static let session: URLSession = {
        let c = URLSessionConfiguration.ephemeral   // no cookies, no cache on disk
        c.timeoutIntervalForRequest = 70             // the long poll waits up to 50 s for the first byte
        return URLSession(configuration: c)
    }()

    enum Failure: Error { case token, status(Int) }

    /// Called at launch and after linking: does nothing until a phone is linked and a server is set.
    func startIfLinked() {
        DirectServer.shared.start()   // the same-Wi-Fi remote needs only the key, not the server
        Nearby.shared.update()
        guard loop == nil, let key = LinkKey.load(), let server else { return }
        if bag.isEmpty { observe() }
        loop = Task { await run(key: key, server: server) }
    }

    /// Checks a pasted server link with `/v1/health` and keeps it when the server answers. Returns the line to show.
    func setServer(_ text: String) async -> (ok: Bool, text: String) {
        guard let s = Link.server(text) else {
            return (false, "That isn't a server link. It starts with deck-server:// and its address ends in .ts.net.")
        }
        do {
            _ = try await call(s, "/v1/health", timeout: 15)
        } catch Failure.token {
            return (false, "The server rejected the token. Paste the link from the server's setup again.")
        } catch Failure.status(let code) {
            return (false, "The server answered with error \(code). Check that the mailbox is running.")
        } catch {
            return (false, "Couldn't reach the server. Check the address and that Funnel is on.")
        }
        guard MailboxServer.save(text) else { return (false, "Deck couldn't save the server in your Keychain.") }
        stop()
        server = s
        startIfLinked()
        return (true, "Server works. Saved.")
    }

    /// Makes a new key and starts. Returns the key for the QR code.
    func link() -> Data? {
        stop()
        guard let key = LinkKey.make() else { return nil }
        // A new key means a new box and a new phone: forget the old box's message ids and when its phone was seen.
        for k in ["linkLastSync", Self.messagesKey] { UserDefaults.standard.removeObject(forKey: k) }
        lastSync = nil
        notesHash = nil
        linked = true
        startIfLinked()
        return key
    }

    func unlink() {
        LinkKey.delete()
        DirectServer.shared.stop()
        Nearby.shared.update()
        stop()
        linked = false
        lastSync = nil
        Companion.shared.forget()
        for k in ["linkLastSync", Self.messagesKey] { UserDefaults.standard.removeObject(forKey: k) }
    }

    private func stop() {
        loop?.cancel()
        loop = nil
        bag.removeAll()
        path?.cancel()
        path = nil
        problem = nil
    }

    /// Cancels the poll in flight (or the backoff wait) and starts over at once.
    private func restart() {
        guard loop != nil else { return }
        loop?.cancel()
        loop = nil
        startIfLinked()
    }

    // MARK: loop

    private func run(key: Data, server: Link.Server) async {
        let mac = "/v1/box/\(Link.box(key))/mac"
        var delay = 5.0
        // 0 on the first poll and after an error: the answer comes at once, so the status is right straight away.
        var wait = 0
        while !Task.isCancelled {
            do {
                // after=0: the server deletes what we read, and the seen-id list drops any repeat.
                let data = try await call(server, "\(mac)?after=0&wait=\(wait)", timeout: 70)
                let list = try JSONDecoder().decode(Batch.self, from: data).messages
                if wait == 0 { requestSnapshot(); requestNotes() }   // (re)connected: the phone may have missed changes
                (problem, delay, wait) = (nil, 5, 50)
                if let last = list.map(\.id).max() {
                    receive(list, key: key)
                    _ = try await call(server, "\(mac)?upto=\(last)", method: "DELETE")
                }
                try? await Task.sleep(for: .seconds(1))   // so a server that answers at once can't spin the CPU
            } catch {
                guard !Task.isCancelled else { return }
                if case Failure.token = error { problem = "Server rejected the token" } else { problem = "Server not reachable · retrying" }
                wait = 0
                try? await Task.sleep(for: .seconds(delay))
                delay = min(delay * 2, 300)
            }
        }
    }

    private struct Batch: Decodable {
        struct Item: Decodable { let id: Int, body: String }
        let messages: [Item]
    }

    /// Opens each message and applies its ops. Blobs that don't open, repeats, stale messages and unknown types are dropped.
    /// Every message that passes, even an empty `ops` hello, gets a fresh snapshot back.
    private func receive(_ list: [Batch.Item], key: Data) {
        let d = UserDefaults.standard
        var seenMessages = d.stringArray(forKey: Self.messagesKey) ?? []
        var seenOps = d.stringArray(forKey: Link.seenKey) ?? []
        for item in list.sorted(by: { $0.id < $1.id }) {
            guard let blob = Data(base64Encoded: item.body), let plain = Link.open(blob, key: key, to: "mac"),
                  let m = try? JSONDecoder().decode(Link.Message.self, from: plain),
                  Link.accept(m, seen: &seenMessages, now: .now) else { continue }
            lastSync = .now
            requestSnapshot()
            requestNotes()
            Companion.shared.receive(m.type, plain)
            guard m.type == "ops", let ops = m.ops else { continue }
            for op in Link.fresh(ops, seen: &seenOps) {
                // A note op always gets a fresh `notes` back, even when nothing changed (a delete ignored because the
                // note changed here): only that message clears the phone's pending edit.
                if case .noteSave = op { notesHash = nil } else if case .noteDelete = op { notesHash = nil }
                Link.apply(op)
            }
        }
        Companion.shared.flush()
        d.set(seenMessages, forKey: Self.messagesKey)
        d.set(seenOps, forKey: Link.seenKey)
        d.set(lastSync, forKey: "linkLastSync")
    }

    /// Posts a fresh snapshot to `phone` (slot `snapshot`, so only the newest waits there) about 1 s from now.
    /// Every trigger comes through here: changes within that second fold into one post, and posts never overlap.
    /// Best effort: a lost one is replaced by the next change or the phone's next message (at most 5 min away).
    func requestSnapshot() {
        snapshotDue = true
        guard posting == nil else { return }
        posting = Task {
            while snapshotDue {
                try? await Task.sleep(for: .seconds(1))
                snapshotDue = false
                guard loop != nil, let key = LinkKey.load(), let server else { break }
                let snap = await Link.snapshot()
                if let blob = try? Link.seal(Link.message("snapshot", snap), key: key, to: "phone") {
                    _ = try? await call(server, "/v1/box/\(Link.box(key))/phone", method: "POST", body: blob, slot: "snapshot")
                }
            }
            posting = nil
        }
    }

    /// Posts every plain note to `phone` (slot `notes`) about 1 s from now, the same way as the snapshot, but only when
    /// they changed since the last post that got there.
    private func requestNotes() {
        notesDue = true
        guard notesPosting == nil else { return }
        notesPosting = Task {
            while notesDue {
                try? await Task.sleep(for: .seconds(1))
                notesDue = false
                guard loop != nil, let key = LinkKey.load(), let server else { break }
                let items = PhoneNotes.items()
                let hash = items.hashValue
                guard hash != notesHash, let blob = try? Link.seal(Link.message("notes", PhoneNotes.message(items).merging(["applied": Link.applied()]) { $1 }), key: key, to: "phone")
                else { continue }
                if (try? await call(server, "/v1/box/\(Link.box(key))/phone", method: "POST", body: blob, slot: "notes", timeout: 60)) != nil {
                    notesHash = hash
                }
            }
            notesPosting = nil
        }
    }

    /// Posts one companion message (sms.send, share, clipboard, ring) to the phone's queue. False when it didn't get there.
    func send(_ type: String, _ fields: [String: Any] = [:]) async -> Bool {
        guard let key = LinkKey.load(), let server,
              let blob = try? Link.seal(Link.message(type, fields), key: key, to: "phone") else { return false }
        return (try? await call(server, "/v1/box/\(Link.box(key))/phone", method: "POST", body: blob, timeout: 60)) != nil
    }

    /// Event-driven: Reminders, SwiftData saves (deadlines, focus sessions), the Inbox note and the timer's state.
    /// Anything else (Inbox edited in Notes, the deadline window moving) reaches the phone with its next hello.
    private func observe() {
        let nc = NotificationCenter.default, main = RunLoop.main
        Publishers.Merge3(nc.publisher(for: .EKEventStoreChanged, object: Planner.shared.store),
                             nc.publisher(for: ModelContext.didSave).filter(Self.touchesSnapshot),
                             nc.publisher(for: .notesChanged))
            .receive(on: main).sink { _ in self.requestSnapshot() }.store(in: &bag)
        Publishers.Merge(nc.publisher(for: .notesChanged), nc.publisher(for: .notesEdited))
            .receive(on: main).sink { _ in self.requestNotes() }.store(in: &bag)
        let t = FocusTimer.shared
        Publishers.CombineLatest3(t.$running, t.$paused, t.$phase).dropFirst().receive(on: main)
            .sink { _ in self.requestSnapshot() }.store(in: &bag)
        // Music only once something else started NowPlaying (the Music tile): linking alone doesn't start its reader.
        NowPlaying.live.compactMap { $0 }.map { np in Publishers.CombineLatest3(np.$title, np.$artist, np.$isPlaying) }.switchToLatest()
            .map { "\($0 ?? "")\u{1}\($1 ?? "")\u{1}\($2)" }
            .removeDuplicates().dropFirst().receive(on: main)
            .sink { _ in self.requestSnapshot() }.store(in: &bag)
        // The phone shows whether the Mac is locked.
        let dn = DistributedNotificationCenter.default()
        Publishers.Merge(dn.publisher(for: .init("com.apple.screenIsLocked")), dn.publisher(for: .init("com.apple.screenIsUnlocked")))
            .receive(on: main).sink { _ in self.requestSnapshot() }.store(in: &bag)
        NSWorkspace.shared.notificationCenter.publisher(for: NSWorkspace.didWakeNotification).receive(on: main)
            .sink { _ in self.restart() }.store(in: &bag)
        let monitor = NWPathMonitor()
        pathSeen = false
        monitor.pathUpdateHandler = { p in
            guard p.status == .satisfied else { return }
            Task { @MainActor in
                // The first update is just the current state; later ones mean the network came back or changed.
                let client = MailboxClient.shared
                if client.pathSeen { client.restart() } else { client.pathSeen = true }
            }
        }
        monitor.start(queue: DispatchQueue(label: "com.nav.deck.link.path"))
        path = monitor
    }

    /// True for a SwiftData save of a model the snapshot shows (deadlines, focus sessions), so saves of other models
    /// don't rebuild it. A save whose contents can't be read counts, to be safe.
    private nonisolated static func touchesSnapshot(_ n: Notification) -> Bool {
        let keys: [ModelContext.NotificationKey] = [.insertedIdentifiers, .updatedIdentifiers, .deletedIdentifiers]
        let ids = keys.compactMap { n.userInfo?[$0.rawValue] as? [PersistentIdentifier] }
        let shown = [Schema.entityName(for: Deadline.self), Schema.entityName(for: FocusSession.self)]
        return ids.isEmpty || ids.joined().contains { shown.contains($0.entityName) }
    }

    // MARK: HTTP

    private func call(_ server: Link.Server, _ path: String, method: String = "GET", body: Data? = nil, slot: String? = nil,
                      timeout: TimeInterval = 30) async throws -> Data {
        guard let url = URL(string: server.base.absoluteString + path) else { throw Failure.status(0) }
        var r = URLRequest(url: url, timeoutInterval: timeout)
        r.httpMethod = method
        r.setValue("Bearer \(server.token)", forHTTPHeaderField: "Authorization")
        if let body {
            r.httpBody = body
            r.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
        }
        if let slot { r.setValue(slot, forHTTPHeaderField: "X-Deck-Slot") }
        let (data, response) = try await Self.session.data(for: r)
        let code = (response as? HTTPURLResponse)?.statusCode ?? 0
        if code == 401 { throw Failure.token }
        guard (200..<300).contains(code) else { throw Failure.status(code) }
        return data
    }
}
