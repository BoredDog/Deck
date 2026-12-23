import AppKit
import CryptoKit
import PDFKit

/// Deck Drop's pure parts (docs/sync.md "Deck Drop"): the relay's sealing and sizes. The phone's DropTests.kt checks the
/// same vector.
enum DropCrypto {
    /// Relay files are sealed in pieces this big; the last may be shorter, and an empty file is one empty piece.
    static let piece = 4 << 20
    static let overhead = 28   // nonce + tag per piece
    /// One chunk on the direct link: as base64 in a JSON frame it stays well under `Direct.maxFrame`.
    static let chunk = 256 << 10
    /// Relay sends bigger than this are asked about first.
    static let askAbove: Int64 = 50 << 20
    static let maxSize: Int64 = 1 << 40
    /// The home server takes transfers up to 16 GiB sealed; bigger files go only over the same Wi-Fi.
    static let relayMax: Int64 = 16 << 30

    /// HMAC-SHA256(K, "deck/drop/v1"): used only to seal relayed files.
    static func key(_ linkKey: Data) -> SymmetricKey {
        SymmetricKey(data: Data(HMAC<SHA256>.authenticationCode(for: Data("deck/drop/v1".utf8), using: SymmetricKey(data: linkKey))))
    }

    static func pieces(_ size: Int64) -> Int64 { max(1, (size + Int64(piece) - 1) / Int64(piece)) }
    static func sealedSize(_ size: Int64) -> Int64 { size + Int64(overhead) * pieces(size) }
    /// Where sealed piece `i` starts on the server: every piece before it is a full one.
    static func sealedOffset(_ i: Int64) -> Int64 { i * Int64(piece + overhead) }
    static func plainLength(_ i: Int64, size: Int64) -> Int { Int(min(Int64(piece), size - i * Int64(piece))) }

    /// The transfer id and piece number go into the AAD, so pieces can't be reordered or swapped between files.
    private static func aad(_ transfer: String, _ i: Int64) -> Data { Data("deck/drop/v1/\(transfer)/\(i)".utf8) }

    /// nonce (12) || AES-256-GCM(piece) || tag (16).
    static func seal(_ plain: Data, index: Int64, transfer: String, key: SymmetricKey, nonce: AES.GCM.Nonce = AES.GCM.Nonce()) -> Data {
        (try? AES.GCM.seal(plain, using: key, nonce: nonce, authenticating: aad(transfer, index)).combined) ?? Data()
    }

    static func open(_ blob: Data, index: Int64, transfer: String, key: SymmetricKey) -> Data? {
        guard let box = try? AES.GCM.SealedBox(combined: blob) else { return nil }
        return try? AES.GCM.open(box, using: key, authenticating: aad(transfer, index))
    }

    /// The server's ids: 32 lowercase hex characters. Nothing else ever goes into a transfer URL.
    static func validTransfer(_ s: String) -> Bool { s.count == 32 && s.allSatisfy { "0123456789abcdef".contains($0) } }

    /// A name from the phone, safe as a file name: no folders, no leading dots (BackupUpload's rules).
    static func name(_ raw: Any?) -> String { BackupUpload.fileName(raw as? String ?? "", fallback: "From phone") }
}

/// A file on its way in: written under a hidden name in Downloads, named (and filed) only once it's all there.
@MainActor final class Landing {
    let id = "in-" + UUID().uuidString.lowercased()
    let temp: URL, handle: FileHandle, name: String, size: Int64, scan: Bool
    private(set) var got: Int64 = 0

    enum Failure: Error { case space }

    init(name: String, size: Int64, scan: Bool) throws {
        let fm = FileManager.default, folder = Drop.downloads
        let free = (try? folder.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]))?.volumeAvailableCapacityForImportantUsage
        if let free, free < size { throw Failure.space }
        temp = fm.partialURL(in: folder, ext: "")
        guard fm.createFile(atPath: temp.path, contents: nil) else { throw CocoaError(.fileWriteUnknown) }
        handle = try FileHandle(forWritingTo: temp)
        (self.name, self.size, self.scan) = (name, size, scan)
    }

    func write(_ d: Data) throws {
        try handle.write(contentsOf: d)
        got += Int64(d.count)
    }

    func abort() {
        try? handle.close()
        try? FileManager.default.removeItem(at: temp)
    }
}

/// One direct-link connection the phone opened for a file (hello with `role: drop`), next to the remote's own.
@MainActor final class DropPeer {
    let send: ([String: Any], (@MainActor () -> Void)?) -> Void
    var landing: Landing?
    var offer: String?
    var reading: FileHandle?
    /// Cancelled here mid-file: chunks still on their way are ignored until the phone hears `cancel` and closes.
    var stopped = false
    init(send: @escaping ([String: Any], (@MainActor () -> Void)?) -> Void) { self.send = send }
}

/// Deck Drop: files both ways, any size. Mac → phone: offered through the mailbox; the phone fetches it over the direct
/// link when it's on this Wi-Fi, otherwise (or after 20 s without a fetch) it's sealed and relayed by the home server.
/// Phone → Mac: the phone pushes it over the direct link, or relays it and says `share.file`. Progress is an Island live activity.
@MainActor final class Drop {
    static let shared = Drop()
    static let scanFolderKey = "dropScanFolder"
    static var downloads: URL { FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask)[0] }

    private enum State { case waiting, pulling, relaying }
    private struct Offer { let url: URL, name: String, size: Int64; var state = State.waiting; var timer: Task<Void, Never>? }
    private var offers: [String: Offer] = [:]
    private var shownAt: [String: Date] = [:]
    /// What Cancel does for each transfer in progress, by its Island id; replaced as a transfer changes how it goes.
    private var cancels: [String: () -> Void] = [:]

    /// The Island's Cancel. The phone is told when it is part of it; a relayed copy is deleted from the server.
    func cancel(_ id: String) {
        guard let stop = cancels.removeValue(forKey: id) else { return }
        stop()
        end(id)
        Companion.shared.status = "Cancelled"
    }

    // MARK: Mac → phone

    /// Files dropped on the Island or the Phone page, or from the Finder Service. Returns the line to show.
    @discardableResult func send(_ urls: [URL]) -> String {
        guard MailboxClient.shared.linked else { return "Link a phone first in Settings → Phone." }
        var said = ""
        for url in urls {
            let v = try? url.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey])
            guard v?.isRegularFile == true, let size = v?.fileSize else { said = "Only files can be sent, not folders."; continue }
            let id = UUID().uuidString.lowercased(), name = url.lastPathComponent
            offers[id] = Offer(url: url, name: name, size: Int64(size))
            show(id, name, sending: true, done: 0, of: Int64(size))
            cancelWaiting(id)
            said = "Sending \(name)"
            Task {
                guard await MailboxClient.shared.send("drop.offer", ["offer": id, "name": name, "size": size]) else {
                    offers[id] = nil
                    return fail(id, "Couldn't send \(name)", "Couldn't reach the mailbox")
                }
                wait(id)
            }
        }
        return said
    }

    /// Offered, not moving yet: forget it. A later fetch from the phone is answered `gone`.
    private func cancelWaiting(_ id: String) {
        cancels[id] = { [self] in offers[id]?.timer?.cancel(); offers[id] = nil }
    }

    /// No fetch within 20 s (the phone is away, asleep or off): it goes through the server.
    private func wait(_ id: String) {
        offers[id]?.timer?.cancel()
        offers[id]?.timer = Task {
            try? await Task.sleep(for: .seconds(20))
            if !Task.isCancelled { await relay(id) }
        }
    }

    private func relay(_ id: String) async {
        guard var o = offers[id], o.state == .waiting else { return }
        o.timer?.cancel()
        o.state = .relaying
        offers[id] = o
        defer { offers[id] = nil }
        guard let key = LinkKey.load(), let server = MailboxClient.shared.server else { return fail(id, "Couldn't send \(o.name)", "Link a phone first") }
        guard DropCrypto.sealedSize(o.size) <= DropCrypto.relayMax else {
            return fail(id, "Couldn't send \(o.name)", "Over 16 GB: it goes only when your phone is on this Wi-Fi")
        }
        if o.size > DropCrypto.askAbove, !Self.ask(o.name, o.size) { return end(id) }
        let job = Task {
            try await DropRelay.upload(o.url, size: o.size, key: DropCrypto.key(key), server: server) { done in
                self.show(id, o.name, sending: true, done: done, of: o.size)
            }
        }
        cancels[id] = { job.cancel() }
        var tid: String?
        do {
            tid = try await job.value
            guard let tid, await MailboxClient.shared.send("share.file", ["transferId": tid, "name": o.name, "size": o.size]) else {
                throw URLError(.cannotConnectToHost)
            }
            sent(id, o.name)
        } catch {
            if let tid { await DropRelay.delete(tid, server) }
            if !job.isCancelled { fail(id, "Couldn't send \(o.name)", DropRelay.text(error)) }
        }
    }

    /// Once per relay send over 50 MB.
    private static func ask(_ name: String, _ size: Int64) -> Bool {
        NSApp.activate(ignoringOtherApps: true)
        let alert = NSAlert()
        alert.messageText = "Send \(ByteCountFormatter.string(fromByteCount: size, countStyle: .file)) through your home server?"
        alert.informativeText = "Your phone isn't on this Wi-Fi, so \(name) goes through your home server, encrypted."
        alert.addButton(withTitle: "Send")
        alert.addButton(withTitle: "Cancel")
        return alert.runModal() == .alertFirstButtonReturn
    }

    // MARK: mailbox

    /// `share.file` (a relayed file is waiting) and `drop.relay` (the phone couldn't fetch an offer directly).
    func mailbox(_ type: String, _ plain: Data) {
        guard let m = (try? JSONSerialization.jsonObject(with: plain)) as? [String: Any] else { return }
        switch type {
        case "drop.relay":
            if let id = m["offer"] as? String { Task { await relay(id) } }
        case "share.file":
            guard let tid = m["transferId"] as? String, DropCrypto.validTransfer(tid), let size = (m["size"] as? NSNumber)?.int64Value,
                  (0...DropCrypto.maxSize).contains(size) else { return }
            Task { await download(tid, name: DropCrypto.name(m["name"]), size: size, scan: m["kind"] as? String == "scan") }
        default: break
        }
    }

    private func download(_ tid: String, name: String, size: Int64, scan: Bool) async {
        guard let key = LinkKey.load(), let server = MailboxClient.shared.server else { return }
        let l: Landing
        do { l = try Landing(name: name, size: size, scan: scan) } catch {
            return fail("in-" + tid, "Couldn't get \(name)", error is Landing.Failure ? "Not enough space on this Mac" : "Couldn't save it")
        }
        show(l.id, name, sending: false, done: 0, of: size)
        let job = Task {
            try await DropRelay.download(tid, size: size, key: DropCrypto.key(key), server: server) { data in
                try l.write(data)
                self.show(l.id, name, sending: false, done: l.got, of: size)
            }
        }
        cancels[l.id] = { job.cancel() }
        do {
            try await job.value
            // The server copy goes only once the file is safely in place, so a failed save can be fetched again.
            if await finish(l) { await DropRelay.delete(tid, server) }
        } catch {
            l.abort()
            if job.isCancelled { await DropRelay.delete(tid, server) } else { fail(l.id, "Couldn't get \(name)", DropRelay.text(error)) }
        }
    }

    // MARK: direct link (DirectServer hands over every frame on a file connection)

    /// False: close the connection (`lost` then cleans up).
    func direct(_ m: [String: Any], from p: DropPeer) -> Bool {
        switch m["type"] as? String {
        case "file":   // the phone sends one
            guard p.landing == nil, p.offer == nil, let size = (m["size"] as? NSNumber)?.int64Value, (0...DropCrypto.maxSize).contains(size)
            else { return false }
            let l: Landing
            do { l = try Landing(name: DropCrypto.name(m["name"]), size: size, scan: m["kind"] as? String == "scan") } catch {
                p.send(["type": "cancel", "reason": error is Landing.Failure ? "Not enough space on your Mac" : "Your Mac couldn't save it"], nil)
                return false
            }
            p.landing = l
            show(l.id, l.name, sending: false, done: 0, of: size)
            cancels[l.id] = {
                p.send(["type": "cancel", "reason": "Cancelled on your Mac"], nil)
                l.abort()
                (p.landing, p.stopped) = (nil, true)
            }
            if size == 0 { complete(p) }
        case "chunk":
            if p.stopped { return true }
            guard let l = p.landing, let s = m["data"] as? String, let d = Data(base64Encoded: s), !d.isEmpty, d.count <= DropCrypto.chunk,
                  l.got + Int64(d.count) <= l.size, (try? l.write(d)) != nil else { return false }
            show(l.id, l.name, sending: false, done: l.got, of: l.size)
            if l.got == l.size { complete(p) }
        case "get":    // the phone fetches an offer
            guard p.landing == nil, p.offer == nil, let id = m["offer"] as? String, var o = offers[id], o.state == .waiting,
                  let h = try? FileHandle(forReadingFrom: o.url) else {
                p.send(["type": "gone"], nil)
                return true
            }
            o.timer?.cancel()
            o.state = .pulling
            offers[id] = o
            (p.offer, p.reading) = (id, h)
            cancels[id] = { [self] in
                p.send(["type": "cancel", "reason": "Cancelled on your Mac"], nil)
                try? p.reading?.close()
                (p.offer, p.reading, offers[id]) = (nil, nil, nil)
            }
            p.send(["type": "file", "name": o.name, "size": o.size], nil)
            pump(p, id: id, sent: 0)
        case "got":
            guard let id = p.offer, let o = offers[id] else { return false }
            try? p.reading?.close()
            (p.offer, p.reading, offers[id]) = (nil, nil, nil)
            sent(id, o.name)
        case "cancel":
            if let id = p.offer, let o = offers[id] {   // cancelled on the phone: drop the offer for good
                p.offer = nil
                offers[id] = nil
                fail(id, "Phone cancelled \(o.name)", "")
            }
            return false
        default: break   // "ping" and anything newer
        }
        return true
    }

    /// The next chunk goes once the last one has left, so a big file never sits in memory.
    private func pump(_ p: DropPeer, id: String, sent: Int64) {
        guard let h = p.reading, let o = offers[id], p.offer == id else { return }
        show(id, o.name, sending: true, done: sent, of: o.size)
        guard sent < o.size else { return }   // all sent: wait for "got"
        let want = Int(min(Int64(DropCrypto.chunk), o.size - sent))
        guard let d = try? h.read(upToCount: want), d.count == want else {   // the file changed: the phone asks for a relay, which says so
            p.send(["type": "cancel"], nil)
            return
        }
        p.send(["type": "chunk", "data": d.base64EncodedString()]) { self.pump(p, id: id, sent: sent + Int64(want)) }
    }

    private func complete(_ p: DropPeer) {
        guard let l = p.landing else { return }
        p.landing = nil
        cancels[l.id] = nil   // all here: too late to cancel
        p.send(["type": "got"], nil)
        Task { await finish(l) }
    }

    /// The connection ended. A file half in is deleted; a file half out waits for the phone's `drop.relay` (or 20 s).
    func lost(_ p: DropPeer) {
        if let l = p.landing {
            l.abort()
            fail(l.id, "Couldn't get \(l.name)", "The connection to your phone dropped")
        }
        try? p.reading?.close()
        if let id = p.offer, offers[id]?.state == .pulling {
            offers[id]?.state = .waiting
            cancelWaiting(id)
            wait(id)
        }
        (p.landing, p.offer, p.reading) = (nil, nil, nil)
    }

    // MARK: landing

    /// Quarantined like a browser download, then moved to its free name (" 2" on a clash) in Downloads, or for a scan
    /// in its course folder.
    @discardableResult private func finish(_ l: Landing) async -> Bool {
        do {
            try l.handle.close()
            var q = URLResourceValues()
            q.quarantineProperties = [kLSQuarantineAgentNameKey as String: "Deck", kLSQuarantineTypeKey as String: kLSQuarantineTypeOtherDownload]
            var temp = l.temp
            try temp.setResourceValues(q)
            let folder = l.scan ? await Self.scanFolder(name: l.name, file: l.temp) : Self.downloads
            let n = l.name as NSString
            let url = try FileManager.default.finish(l.temp, in: folder, name: n.deletingPathExtension, ext: n.pathExtension)
            end(l.id)
            let place = folder == Self.downloads ? "Downloads" : folder.lastPathComponent
            Island.shared.post(IslandAlert(kind: .received, title: "\(url.lastPathComponent) from phone", body: "In \(place)", reveal: url))
            Companion.shared.post(title: "File from phone", body: "\(url.lastPathComponent) is in \(place)", info: ["reveal": url.path])
            return true
        } catch {
            l.abort()
            fail(l.id, "Couldn't save \(l.name)", "")
            return false
        }
    }

    /// Settings → Phone → "Scans go to" (Downloads when unset or gone), then the course subfolder the scan's name or
    /// text points to (the Organizer's course matching). No match: the folder itself.
    static func scanFolder(name: String, file: URL) async -> URL {
        let root = UserDefaults.standard.string(forKey: scanFolderKey).map { URL(fileURLWithPath: $0, isDirectory: true) }
            .flatMap { (try? $0.resourceValues(forKeys: [.isDirectoryKey]))?.isDirectory == true ? $0 : nil } ?? downloads
        let text = PDFDocument(url: file).map { doc in (0..<min(doc.pageCount, 3)).compactMap { doc.page(at: $0)?.string }.joined(separator: "\n") } ?? ""
        guard let sub = Organizer.courseFolder(name: name, text: text, courses: await Organizer.knownCourses()) else { return root }
        let dir = root.appendingPathComponent(sub, isDirectory: true)
        return (try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)) != nil ? dir : root
    }

    // MARK: Island

    /// Progress as an Island live activity, at most 4 times a second.
    private func show(_ id: String, _ name: String, sending: Bool, done: Int64, of size: Int64) {
        let now = Date()
        guard done == 0 || done >= size || now.timeIntervalSince(shownAt[id] ?? .distantPast) > 0.25 else { return }
        shownAt[id] = now
        let p = size > 0 ? min(1, Double(done) / Double(size)) : 0
        Island.shared.live(IslandLive(key: "drop:" + id, app: sending ? "To phone" : "From phone", title: name,
                                      text: "\(Int(p * 100))% of " + ByteCountFormatter.string(fromByteCount: size, countStyle: .file), progress: p))
    }

    private func end(_ id: String) {
        shownAt[id] = nil
        cancels[id] = nil
        Island.shared.endLive(key: "drop:" + id)
    }

    private func sent(_ id: String, _ name: String) {
        end(id)
        Companion.shared.status = "Sent \(name)"
        Island.shared.post(IslandAlert(kind: .phone, title: "Sent to phone", body: name))
    }

    private func fail(_ id: String, _ title: String, _ why: String) {
        end(id)
        Companion.shared.status = why.isEmpty ? title : "\(title): \(why)"
        Island.shared.post(IslandAlert(kind: .phone, title: title, body: why))
        Companion.shared.post(title: title, body: why)
    }
}

/// The home server's `transfers` area (docs/sync.md "Deck Drop"). Only sealed pieces go up; the server never sees a name.
enum DropRelay {
    enum Failure: Error { case token, full, gone, changed, status(Int) }

    static func text(_ e: Error) -> String {
        switch e as? Failure {
        case .token: "The server rejected the token"
        case .full: "Your home server is full"
        case .gone: "It expired on the server"
        case .changed: "The file changed or didn't arrive whole"
        case .status(let c): "The server answered with error \(c)"
        case nil: e is URLError ? "Couldn't reach your home server" : "Couldn't read the file"
        }
    }

    private static let session: URLSession = {
        let c = URLSessionConfiguration.ephemeral
        c.timeoutIntervalForRequest = 120
        return URLSession(configuration: c)
    }()

    private static func call(_ server: Link.Server, _ method: String, _ path: String, body: Data? = nil) async throws -> (Int, Data) {
        guard let url = URL(string: server.base.absoluteString + path) else { throw Failure.status(0) }
        var r = URLRequest(url: url)
        r.httpMethod = method
        r.setValue("Bearer \(server.token)", forHTTPHeaderField: "Authorization")
        let (data, response) = if let body { try await session.upload(for: r, from: body) } else { try await session.data(for: r) }
        switch (response as? HTTPURLResponse)?.statusCode ?? 0 {
        case 401: throw Failure.token
        case 404: throw Failure.gone
        case 507: throw Failure.full
        case let code: return (code, data)
        }
    }

    private static func received(_ reply: Data) -> Int64? {
        (((try? JSONSerialization.jsonObject(with: reply)) as? [String: Any])?["size"] as? NSNumber)?.int64Value
    }

    /// Seals and uploads a file piece by piece; returns the transfer id. A lost piece is tried again (5 times at most),
    /// carrying on from where the server is.
    static func upload(_ url: URL, size: Int64, key: SymmetricKey, server: Link.Server, progress: @MainActor (Int64) -> Void) async throws -> String {
        let total = DropCrypto.sealedSize(size)
        let (code, created) = try await call(server, "POST", "/v1/transfer?size=\(total)")
        guard code == 200, let tid = ((try? JSONSerialization.jsonObject(with: created)) as? [String: Any])?["id"] as? String,
              DropCrypto.validTransfer(tid) else { throw Failure.status(code) }
        do {
            try await send(url, size: size, key: key, server: server, tid: tid, progress: progress)
            return tid
        } catch {
            // Cancelled or failed: the half-sent copy goes now, not in 24 h. Detached, as a cancelled task's requests fail.
            Task.detached { await delete(tid, server) }
            throw error
        }
    }

    private static func send(_ url: URL, size: Int64, key: SymmetricKey, server: Link.Server, tid: String,
                             progress: @MainActor (Int64) -> Void) async throws {
        let total = DropCrypto.sealedSize(size), count = DropCrypto.pieces(size)
        let h = try FileHandle(forReadingFrom: url)
        defer { try? h.close() }
        var i: Int64 = 0, misses = 0
        while i < count {
            try h.seek(toOffset: UInt64(i) * UInt64(DropCrypto.piece))
            let n = DropCrypto.plainLength(i, size: size)
            let plain = try h.read(upToCount: n) ?? Data()
            guard plain.count == n else { throw Failure.changed }
            do {
                let (code, reply) = try await call(server, "PUT", "/v1/transfer/\(tid)?offset=\(DropCrypto.sealedOffset(i))",
                                                   body: DropCrypto.seal(plain, index: i, transfer: tid, key: key))
                if code == 200 {
                    (i, misses) = (i + 1, 0)
                } else if code == 409, let have = received(reply) {
                    // The server holds whole pieces only (it undoes a cut-off one): carry on after the last of them.
                    guard have == total || have % Int64(DropCrypto.piece + DropCrypto.overhead) == 0, misses < 5 else { throw Failure.status(code) }
                    (i, misses) = (have == total ? count : have / Int64(DropCrypto.piece + DropCrypto.overhead), misses + 1)
                    try await Task.sleep(for: .seconds(1))
                } else { throw Failure.status(code) }
            } catch let e as URLError {
                misses += 1
                if misses > 5 { throw e }
                try await Task.sleep(for: .seconds(2 * misses))
            }
            await progress(min(i * Int64(DropCrypto.piece), size))
        }
    }

    /// Fetches and opens a relayed file piece by piece, handing each to `write`. The server sends at most 64 MiB per
    /// request, so it asks again from the next piece until all are in.
    static func download(_ tid: String, size: Int64, key: SymmetricKey, server: Link.Server, write: @MainActor (Data) throws -> Void) async throws {
        let count = DropCrypto.pieces(size)
        var i: Int64 = 0, misses = 0
        while i < count {
            let data: Data
            do {
                let (code, d) = try await call(server, "GET", "/v1/transfer/\(tid)?offset=\(DropCrypto.sealedOffset(i))")
                guard code == 200 else { throw Failure.status(code) }
                data = d
            } catch let e as URLError {
                misses += 1
                if misses > 5 { throw e }
                try await Task.sleep(for: .seconds(2 * misses))
                continue
            }
            var at = 0
            while i < count {
                let n = DropCrypto.plainLength(i, size: size) + DropCrypto.overhead
                guard data.count - at >= n else { break }
                guard let plain = DropCrypto.open(data.subdata(in: at..<at + n), index: i, transfer: tid, key: key) else { throw Failure.changed }
                try await write(plain)
                (at, i, misses) = (at + n, i + 1, 0)
            }
            if at == 0 { throw Failure.changed }   // not even one piece: it isn't what the phone said
        }
    }

    static func delete(_ tid: String, _ server: Link.Server) async {
        _ = try? await call(server, "DELETE", "/v1/transfer/\(tid)")
    }
}

/// Files dropped on Deck's menu bar icon go to the phone. A MenuBarExtra has no drop target of its own, so its status
/// window takes the drag: AppKit hands a window's drag messages to its delegate. Only a window with no delegate is used.
@MainActor final class StatusDrop: NSObject, NSWindowDelegate, NSDraggingDestination {
    static let shared = StatusDrop()

    /// Again whenever the screens change: macOS may make the status window anew.
    func install() {
        for w in NSApp.windows where w.className == "NSStatusBarWindow" && (w.delegate == nil || w.delegate === self) {
            w.registerForDraggedTypes([.fileURL])
            w.delegate = self
        }
    }

    func draggingEntered(_ sender: NSDraggingInfo) -> NSDragOperation {
        MailboxClient.shared.linked && !files(sender).isEmpty ? .copy : []
    }

    func performDragOperation(_ sender: NSDraggingInfo) -> Bool {
        let urls = files(sender)
        guard !urls.isEmpty else { return false }
        Drop.shared.send(urls)
        return true
    }

    private func files(_ s: NSDraggingInfo) -> [URL] {
        s.draggingPasteboard.readObjects(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) as? [URL] ?? []
    }
}
