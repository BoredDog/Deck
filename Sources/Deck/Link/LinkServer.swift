import Foundation
import Network

/// Listens for the phone on TCP 7419 while a link key exists. Sockets are read on a background queue;
/// only applying the ops and building the reply happen on the main actor.
@MainActor final class LinkServer: ObservableObject {
    static let shared = LinkServer()
    @Published private(set) var linked = LinkKey.load() != nil
    @Published private(set) var lastSync = UserDefaults.standard.object(forKey: "linkLastSync") as? Date
    private var listener: NWListener?
    private nonisolated static let queue = DispatchQueue(label: "com.nav.deck.link")

    /// Called at launch: does nothing until a phone is linked.
    func startIfLinked() {
        guard listener == nil, let key = LinkKey.load(), let l = try? NWListener(using: .tcp, on: NWEndpoint.Port(rawValue: Link.port)!) else { return }
        l.newConnectionHandler = { Self.serve($0, key: key) }
        l.start(queue: Self.queue)
        listener = l
    }

    /// Makes a new key and starts listening. Returns the key for the QR code.
    func link() -> Data? {
        stop()
        guard let key = LinkKey.make() else { return nil }
        linked = true
        startIfLinked()
        return key
    }

    func unlink() {
        LinkKey.delete()
        stop()
        linked = false
        lastSync = nil
        UserDefaults.standard.removeObject(forKey: "linkLastSync")
    }

    private func stop() {
        listener?.cancel()
        listener = nil
    }

    /// Applies the phone's ops and returns the snapshot, or nil when the body isn't valid JSON.
    func sync(_ body: Data) async -> Data? {
        guard let ops = try? JSONDecoder().decode(Link.Body.self, from: body).ops else { return nil }
        var seen = UserDefaults.standard.stringArray(forKey: Link.seenKey) ?? []
        for op in Link.fresh(ops, seen: &seen) { Link.apply(op) }
        UserDefaults.standard.set(seen, forKey: Link.seenKey)
        lastSync = .now
        UserDefaults.standard.set(lastSync, forKey: "linkLastSync")
        return await Link.snapshot()
    }

    private nonisolated static func serve(_ c: NWConnection, key: Data) {
        guard case .hostPort(let host, _) = c.endpoint, Link.isTailscale(host) else { c.cancel(); return }
        c.start(queue: queue)
        // A phone sends its request at once; anything still open after 15 s is dropped.
        queue.asyncAfter(deadline: .now() + 15) { c.cancel() }
        receive(c, Data(), key: key)
    }

    private nonisolated static func receive(_ c: NWConnection, _ buffer: Data, key: Data) {
        c.receive(minimumIncompleteLength: 1, maximumLength: 65_536) { data, _, done, error in
            let buffer = buffer + (data ?? Data())
            switch Link.parse(buffer) {
            case .incomplete:
                if done || error != nil { c.cancel() } else { receive(c, buffer, key: key) }
            case .failed(let status):
                reply(c, Link.response(status))
            case .request(let r):
                if let status = Link.reject(r, key: key, now: .now) { reply(c, Link.response(status)); return }
                Task { @MainActor in
                    let snapshot = await LinkServer.shared.sync(r.body)
                    reply(c, snapshot.map { Link.response(200, $0) } ?? Link.response(400))
                }
            }
        }
    }

    private nonisolated static func reply(_ c: NWConnection, _ data: Data) {
        c.send(content: data, completion: .contentProcessed { _ in c.cancel() })
    }
}
