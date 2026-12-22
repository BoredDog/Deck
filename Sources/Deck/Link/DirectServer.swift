import AppKit
import Network

/// The Mac's end of the direct link (docs/sync.md "Direct link"): advertised on Bonjour while a phone is linked.
/// Anyone on the Wi-Fi can connect, so each connection gets a fresh challenge, must open with a sealed hello within
/// 5 s, and is dropped on the first frame that doesn't open, repeats or skips a sequence number, or is too big.
/// Deck Drop files use their own connection (hello with `role: drop`), so a big file never delays the remote's input.
@MainActor final class DirectServer: ObservableObject {
    static let shared = DirectServer()
    /// True while the phone is connected directly (the Remote screen is open on the same Wi-Fi).
    @Published private(set) var connected = false

    /// Only touched on the main queue.
    private final class Conn: @unchecked Sendable {
        let nw: NWConnection
        var session: DirectSession
        /// Set for a Deck Drop file connection; nil for the remote.
        var peer: DropPeer?
        init(_ nw: NWConnection, key: Data) { self.nw = nw; session = DirectSession(linkKey: key) }
    }

    private var listener: NWListener?
    private var key: Data?
    private var conns: [ObjectIdentifier: Conn] = [:]
    private var retry: Task<Void, Never>?
    private var stateDue: Task<Void, Never>?
    private var accessNoted = Date.distantPast
    /// What the phone was last told about Accessibility.
    private var reportedAccess: Bool?

    /// Starts advertising with the current link key; restarts when the key changed. Stops when nothing is linked.
    func start() {
        guard let k = LinkKey.load() else { return stop() }
        if listener != nil, k == key { return }
        stop()
        key = k
        let tcp = NWProtocolTCP.Options()
        tcp.noDelay = true
        tcp.connectionTimeout = 5
        guard let l = try? NWListener(using: NWParameters(tls: nil, tcp: tcp)) else { return later() }
        l.service = NWListener.Service(name: Direct.serviceName(k), type: Direct.serviceType)
        l.stateUpdateHandler = { state in
            MainActor.assumeIsolated {
                if case .failed = state, self.listener === l { self.stop(); self.later() }
            }
        }
        l.newConnectionHandler = { c in MainActor.assumeIsolated { self.accept(c) } }
        l.start(queue: .main)
        listener = l
    }

    func stop() {
        retry?.cancel()
        retry = nil
        listener?.cancel()
        listener = nil
        key = nil
        for c in conns.values { c.nw.cancel() }
        conns.removeAll()
        connected = false
    }

    /// The port was taken or the network went away: try again in 10 s.
    private func later() {
        retry?.cancel()
        retry = Task { try? await Task.sleep(for: .seconds(10)); if !Task.isCancelled { self.start() } }
    }

    // MARK: connections

    private func accept(_ nw: NWConnection) {
        guard let key, conns.count < 8 else { return nw.cancel() }
        let c = Conn(nw, key: key)
        conns[ObjectIdentifier(c)] = c
        nw.stateUpdateHandler = { state in
            MainActor.assumeIsolated {
                switch state {
                case .failed, .cancelled: self.drop(c)
                default: break
                }
            }
        }
        nw.start(queue: .main)
        nw.send(content: Direct.frame(c.session.challenge), completion: .contentProcessed { _ in })
        read(c)
        Task {
            try? await Task.sleep(for: .seconds(5))
            if !c.session.authed { self.drop(c) }
        }
    }

    private func drop(_ c: Conn) {
        c.nw.cancel()
        guard conns.removeValue(forKey: ObjectIdentifier(c)) != nil else { return }
        if let p = c.peer { Drop.shared.lost(p) }
        connected = conns.values.contains { $0.session.authed && $0.peer == nil }
    }

    private func read(_ c: Conn) {
        c.nw.receive(minimumIncompleteLength: 4, maximumLength: 4) { head, _, _, error in
            MainActor.assumeIsolated {
                guard error == nil, let head, head.count == 4 else { return self.drop(c) }
                let n = Direct.length(head)
                guard n > 0, n <= c.session.limit else { return self.drop(c) }
                c.nw.receive(minimumIncompleteLength: n, maximumLength: n) { body, _, _, error in
                    MainActor.assumeIsolated {
                        guard error == nil, let body, body.count == n, let msg = c.session.receive(body) else { return self.drop(c) }
                        self.handle(msg, from: c)
                        if self.conns[ObjectIdentifier(c)] != nil { self.read(c) }
                    }
                }
            }
        }
    }

    /// `done` runs once the frame has left, so a file goes one chunk at a time.
    private func send(_ obj: [String: Any], to c: Conn, done: (@MainActor () -> Void)? = nil) {
        c.nw.send(content: c.session.send(obj), completion: .contentProcessed { _ in MainActor.assumeIsolated { done?() } })
    }

    /// A message for the phone (e.g. `call.answer`) straight over this link; false when the phone isn't connected, so it goes through the mailbox.
    func send(_ type: String, _ fields: [String: Any]) -> Bool {
        guard let c = conns.values.first(where: { $0.session.authed && $0.peer == nil }) else { return false }   // never a Deck Drop file connection
        send(fields.merging(["type": type, "at": Link.ms(.now)]) { $1 }, to: c)
        return true
    }

    private func handle(_ m: [String: Any], from c: Conn) {
        func num(_ k: String) -> Double { min(max((m[k] as? NSNumber)?.doubleValue ?? 0, -2000), 2000) }
        if let p = c.peer {
            if !Drop.shared.direct(m, from: p) { drop(c) }
            return
        }
        switch m["type"] as? String {
        case "hello" where m["role"] as? String == "drop":
            // A file connection: next to the remote's, never replacing it, and no `state` frames.
            c.peer = DropPeer { [weak self, weak c] obj, done in if let self, let c { self.send(obj, to: c, done: done) } }
            send(["type": "ok", "mac": Link.macName], to: c)
        case "hello":
            // One phone at a time: a new remote connection replaces an older one.
            for other in conns.values where other !== c && other.peer == nil { drop(other) }
            connected = true
            send(["type": "ok", "mac": Link.macName], to: c)
            send(state(), to: c)
        case "move": RemoteInput.move(dx: num("dx"), dy: num("dy")); noteAccess()
        case "scroll": RemoteInput.scroll(dx: num("dx"), dy: num("dy")); noteAccess()
        case "click": RemoteInput.click(right: m["button"] as? String == "right"); noteAccess()
        case "key": (m["key"] as? String).map { RemoteInput.key($0, mods: m["mods"] as? [String] ?? []) }; noteAccess()
        case "text": (m["text"] as? String).map { RemoteInput.type(String($0.prefix(1000))) }; noteAccess()
        case "op":
            // Only commands that make sense right now (music, slides, focus); everything else goes through the mailbox.
            guard let raw = m["op"], let data = try? JSONSerialization.data(withJSONObject: raw),
                  let op = (try? JSONDecoder().decode(Link.Incoming.self, from: data))?.op, op.live else { return }
            Link.apply(op)
            if case .slides = op { noteAccess() } else { stateSoon() }
        case "call.ring", "call.end":
            if let data = try? JSONSerialization.data(withJSONObject: m) { Companion.shared.receive(m["type"] as! String, data) }
        default: break   // "ping" and anything newer: ignored
        }
    }

    /// What the Remote screen shows: whether input works, and what's playing (null unless Deck's reader already runs).
    private func state() -> [String: Any] {
        reportedAccess = AXIsProcessTrusted()
        return ["type": "state", "access": reportedAccess!,
         "media": NowPlaying.live.value.map { Link.media($0, volume: SystemVolume.get()) } ?? NSNull()]
    }

    /// After a music command, once the player has caught up.
    private func stateSoon() {
        stateDue?.cancel()
        stateDue = Task {
            try? await Task.sleep(for: .milliseconds(600))
            guard !Task.isCancelled else { return }
            for c in conns.values where c.session.authed && c.peer == nil { send(state(), to: c) }
        }
    }

    /// Input without Accessibility goes nowhere: tell the phone when that changed, at most every 3 s.
    private func noteAccess() {
        guard AXIsProcessTrusted() != reportedAccess, Date().timeIntervalSince(accessNoted) > 3 else { return }
        accessNoted = Date()
        stateSoon()
    }
}
