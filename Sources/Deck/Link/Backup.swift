import Foundation

/// "Back up to home server" (docs/sync.md "Backups to the home server"): files from the Phone page and the Finder Service
/// go to `<Mac name>/Shared/<yyyy-MM-dd>/` on the server, one at a time, with progress in `status` and a notification at the end.
@MainActor final class Backup: ObservableObject {
    static let shared = Backup()
    /// Progress, the result, or why it stopped.
    @Published private(set) var status: String?
    private var queue: [URL] = []
    private var worker: Task<Void, Never>?

    func add(_ urls: [URL]) {
        guard let server = MailboxClient.shared.server else {
            status = "Set up the home server first in Settings → Phone."
            Companion.shared.post(title: "Backup failed", body: status ?? "")
            return
        }
        queue += urls
        guard worker == nil else { return }
        worker = Task { await run(server) }
    }

    private func run(_ server: Link.Server) async {
        let device = BackupUpload.device(Host.current().localizedName ?? "Mac")
        var done = 0, failed = 0, problem: String?
        while !queue.isEmpty {
            let url = queue.removeFirst(), name = url.lastPathComponent
            status = "Backing up \(name)"
            do {
                try await BackupUpload.file(url, to: server, device: device, day: .now) { p in
                    Backup.shared.status = "Backing up \(name) · \(Int(p * 100))%"
                }
                done += 1
            } catch {
                failed += 1
                problem = "Couldn't back up \(name): \(BackupUpload.text(error))"
                // The rest would fail the same way.
                if case BackupUpload.Failure.token = error { failed += queue.count; queue.removeAll() }
                if case BackupUpload.Failure.full = error { failed += queue.count; queue.removeAll() }
            }
        }
        let summary = "Backed up \(done) file\(done == 1 ? "" : "s")"
        if let problem {
            status = (done > 0 ? summary + " · " : "") + (failed > 1 ? "\(failed) failed · " : "") + problem
            Companion.shared.post(title: "Backup failed", body: status ?? "")
        } else {
            status = summary
            Companion.shared.post(title: "Backed up", body: summary)
        }
        worker = nil
    }
}

/// The chunked upload and its naming rules. Pure parts are static so tests can reach them.
enum BackupUpload {
    static let chunkSize: Int64 = 4 << 20   // well under the server's 8 MiB body cap

    enum Failure: Error { case token, full, folder, empty, changed, exists, status(Int) }

    static func text(_ e: Error) -> String {
        switch e as? Failure {
        case .token: "Server rejected the token"
        case .full: "Home server is almost full"
        case .folder: "Folders aren't supported yet; zip it first"
        case .empty: "Empty files can't be backed up"
        case .changed: "The file changed while it was backing up"
        case .exists: "Too many files with that name today"
        case .status(let c): "The server answered with error \(c)"
        case nil: e is URLError ? "Couldn't reach the home server" : "Couldn't read the file"
        }
    }

    /// The server's device rule: 1–40 of ASCII letters, digits, space, `_ - .`, not starting with `.`.
    static func device(_ name: String) -> String {
        let ok = Set("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789 _-.")
        var s = String(name.folding(options: .diacriticInsensitive, locale: nil).filter { ok.contains($0) })
        while s.contains("  ") { s = s.replacingOccurrences(of: "  ", with: " ") }
        s = String(s.drop { $0 == "." || $0 == " " }.prefix(40)).trimmingCharacters(in: .whitespaces)
        return s.isEmpty ? "Mac" : s
    }

    /// The one file-name cleaner, for backups and for files from the phone: the last path part only, no `/ \ :` or
    /// control characters, no leading `.`, at most 200 characters and 250 UTF-8 bytes (so `<name>.part` fits the
    /// filesystem's 255), never ending in `.part` (the server's temp files), with ` (n)` before the extension for copy n > 1.
    /// The stem is cut, never the extension, and only whole characters.
    static func fileName(_ original: String, copy n: Int = 1, fallback: String = "file") -> String {
        var s = String((original as NSString).lastPathComponent.map { "/\\:".contains($0) || ($0.asciiValue ?? 32) < 32 ? "-" : $0 })
            .trimmingCharacters(in: .whitespaces)
        while s.hasPrefix(".") { s.removeFirst() }
        s = s.trimmingCharacters(in: .whitespaces)
        if s.isEmpty { s = fallback }
        let e = (s as NSString).pathExtension
        let ext = e.isEmpty || e.unicodeScalars.count > 16 ? "" : "." + e
        let tail = (n > 1 ? " (\(n))" : "") + ext
        var stem = String(s.dropLast(ext.count))
        while !stem.isEmpty, (stem + tail).unicodeScalars.count > 200 || (stem + tail).utf8.count > 250 { stem.removeLast() }
        let out = stem + tail
        return out.hasSuffix(".part") ? out.dropLast(5) + "_part" : out
    }

    static func day(_ date: Date) -> String {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "yyyy-MM-dd"
        return f.string(from: date)
    }

    /// The next chunk to send when the server has `offset` bytes of `total`; nil when there is nothing left.
    static func chunk(at offset: Int64, total: Int64) -> Range<Int64>? {
        offset >= 0 && offset < total ? offset..<min(offset + chunkSize, total) : nil
    }

    /// `+`, `&`, `=` and spaces must not reach the server's query parser as they are.
    static func query(_ items: [(String, String)]) -> String {
        let ok = CharacterSet(charactersIn: "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-._~")
        return items.map { "\($0)=\($1.addingPercentEncoding(withAllowedCharacters: ok) ?? "")" }.joined(separator: "&")
    }

    /// Uploads one file to `Shared/<day>/<name>`, resuming where the server left off. Runs off the main actor.
    static func file(_ url: URL, to server: Link.Server, device: String, day: Date,
                     progress: @escaping @MainActor (Double) -> Void) async throws {
        let v = try url.resourceValues(forKeys: [.isDirectoryKey, .fileSizeKey, .contentModificationDateKey])
        if v.isDirectory == true { throw Failure.folder }
        let total = Int64(v.fileSize ?? 0)
        guard total > 0 else { throw Failure.empty }   // the server takes 1 byte at least
        let mtime = Int64((v.contentModificationDate ?? .now).timeIntervalSince1970 * 1000)
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        names: for n in 1...99 {
            let q = [("device", device), ("path", "Shared/\(Self.day(day))/\(fileName(url.lastPathComponent, copy: n))")]
            let (_, s) = try await call(server, "status", q)
            // A finished file here isn't skipped on size alone: the first chunk's PUT asks the server, which compares
            // size and mtime and answers "done" (already backed up) or 409 exists (another file: next name).
            var offset = s.state == "partial" ? s.size ?? 0 : 0
            while let r = chunk(at: offset, total: total) {
                try handle.seek(toOffset: UInt64(r.lowerBound))
                guard let data = try handle.read(upToCount: r.count), data.count == r.count else { throw Failure.changed }
                let (code, reply) = try await call(server, "file", q + [("offset", "\(offset)"), ("total", "\(total)"), ("mtime", "\(mtime)")], body: data)
                if code == 409, reply.exists == true { continue names }
                if code == 200, reply.state == "done" { await progress(1); return }
                guard let size = reply.size, size != offset else { throw Failure.status(code) }   // no progress: don't spin
                offset = size
                await progress(Double(offset) / Double(total))
            }
            // A partial upload under this name is bigger than this file: it belongs to another one.
        }
        throw Failure.exists
    }

    private struct Reply: Decodable { var state: String?, size: Int64?, exists: Bool? }

    private static let session: URLSession = {
        let c = URLSessionConfiguration.ephemeral
        c.timeoutIntervalForRequest = 60
        return URLSession(configuration: c)
    }()

    /// GET without a body, PUT with one. 200 and 409 come back with their JSON; 401, 507 and others throw.
    private static func call(_ server: Link.Server, _ endpoint: String, _ items: [(String, String)], body: Data? = nil) async throws -> (Int, Reply) {
        guard let url = URL(string: server.base.absoluteString + "/v1/backup/" + endpoint + "?" + query(items)) else { throw Failure.status(0) }
        var r = URLRequest(url: url)
        r.setValue("Bearer \(server.token)", forHTTPHeaderField: "Authorization")
        let (data, response): (Data, URLResponse)
        if let body {
            r.httpMethod = "PUT"
            r.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
            (data, response) = try await session.upload(for: r, from: body)
        } else {
            (data, response) = try await session.data(for: r)
        }
        let code = (response as? HTTPURLResponse)?.statusCode ?? 0
        switch code {
        case 401: throw Failure.token
        case 507: throw Failure.full
        case 200, 409: return (code, (try? JSONDecoder().decode(Reply.self, from: data)) ?? Reply())
        default: throw Failure.status(code)
        }
    }
}
