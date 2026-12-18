import Foundation

/// The phone's copy of Deck's notes (docs/sync.md "Notes"): the `notes` message, and the phone's note.save / note.delete ops.
/// Private notes never leave the Mac; the phone only ever writes plain `.md` files in the notes folder.
enum PhoneNotes {
    static let maxBody = 100_000
    static let maxMessage = 6_000_000

    struct Item: Hashable { var id: String, title: String, body: String, modified: Int64 }

    /// Every plain note, `id` = its file name in the notes folder.
    static func items() -> [Item] {
        NoteFiles.list().filter { !$0.isPrivate }.map { Item(id: $0.url.lastPathComponent, title: $0.title, body: $0.text, modified: mtime($0.url)) }
    }

    /// The `notes` message fields, newest first. A body over 100 KB is cut and marked `truncated`; past 6,000,000 bytes in all,
    /// the oldest bodies are dropped (and marked too, so the phone keeps them read-only).
    static func message(_ items: [Item]) -> [String: Any] {
        var notes = items.sorted { $0.modified > $1.modified }.map { n -> [String: Any] in
            var d: [String: Any] = ["id": n.id, "folder": "", "title": n.title, "body": n.body, "modified": n.modified]
            if n.body.utf8.count > maxBody { d["body"] = cut(n.body, maxBody); d["truncated"] = true }
            return d
        }
        func size(_ d: [String: Any]) -> Int { ((try? JSONSerialization.data(withJSONObject: d)) ?? Data()).count + 1 }
        var sizes = notes.map(size)
        var total = sizes.reduce(256, +)   // 256: the envelope (v, id, at, from, type)
        var i = notes.count - 1
        while total > maxMessage, i >= 0 {
            notes[i]["body"] = ""
            notes[i]["truncated"] = true
            let s = size(notes[i])
            total += s - sizes[i]
            sizes[i] = s
            i -= 1
        }
        return ["notes": notes]
    }

    /// The longest start of `s` within `bytes` UTF-8 bytes, never splitting a character.
    static func cut(_ s: String, _ bytes: Int) -> String {
        var n = 0, end = s.startIndex
        for i in s.indices {
            n += s[i].utf8.count
            if n > bytes { break }
            end = s.index(after: i)
        }
        return String(s[..<end])
    }

    /// The phone's edit started from `base`. The note changed on the Mac since, unless its time is still `base`
    /// or the time of the phone's own last write (a second save from the phone before its copy caught up).
    static func conflict(modified: Int64, base: Int64, phoneWrote: Int64?) -> Bool { modified > base && modified != phoneWrote }

    // MARK: ops

    private static let aliasKey = "linkNoteAliases", wroteKey = "linkNoteWrote"

    static func mtime(_ url: URL) -> Int64 {
        Link.ms((try? FileManager.default.attributesOfItem(atPath: url.path)[.modificationDate] as? Date) ?? .distantPast)
    }

    /// A note the phone may touch: a plain `.md` file right in the notes folder.
    private static func url(_ id: String?) -> URL? {
        guard let id, !id.isEmpty, NoteFiles.cleanName(id) == id, id.hasSuffix(".md") else { return nil }
        return NoteFiles.folder.appendingPathComponent(id)
    }

    /// Saves the phone's note. Never overwrites a note changed on the Mac since `base`: the phone's text becomes
    /// "<title> (from phone)" instead. `local` names a note made on the phone, so its later saves find the file it became.
    @MainActor static func save(id: String?, local: String?, title: String, body: String, base: Int64) {
        let d = UserDefaults.standard, fm = FileManager.default
        var aliases = d.dictionary(forKey: aliasKey) as? [String: String] ?? [:]
        var wrote = d.dictionary(forKey: wroteKey) as? [String: Double] ?? [:]
        let clean = NoteFiles.cleanName(title), name = clean.isEmpty ? "Untitled note" : clean
        let key = id ?? local.map { "local:" + $0 }
        let target = url(key.flatMap { aliases[$0] } ?? id)
        var dest: URL
        if let target, fm.fileExists(atPath: target.path),
           !conflict(modified: mtime(target), base: base, phoneWrote: wrote[target.lastPathComponent].map { Int64($0) }) {
            guard (try? NoteFiles.write(body, to: target)) != nil else { return }
            dest = target == NoteFiles.inboxURL ? target : NoteFiles.rename(target, to: name)
            if dest != target {   // renamed: the phone's copy still says the old name until the next notes message
                for (k, v) in aliases where v == target.lastPathComponent { aliases[k] = dest.lastPathComponent }
                aliases[target.lastPathComponent] = dest.lastPathComponent
            }
        } else {
            let fresh = id == nil && key.flatMap { aliases[$0] } == nil
            dest = fm.freeURL(in: NoteFiles.folder, name: fresh ? name : name + " (from phone)", ext: "md")
            guard (try? NoteFiles.write(body, to: dest)) != nil else { return }
        }
        if id == nil, let local { aliases["local:" + local] = dest.lastPathComponent }
        wrote[dest.lastPathComponent] = Double(mtime(dest))
        // shortcut: both maps are cleared past 500 entries, which only costs a "(from phone)" copy on a rare stale save.
        d.set(aliases.count > 500 ? [:] : aliases, forKey: aliasKey)
        d.set(wrote.count > 500 ? [:] : wrote, forKey: wroteKey)
        NotificationCenter.default.post(name: .notesChanged, object: nil)
    }

    /// Moves the note to the Trash, unless it changed on the Mac since `base` (then the delete is ignored). Never the Inbox.
    @MainActor static func delete(id: String?, local: String?, base: Int64) {
        let d = UserDefaults.standard, fm = FileManager.default
        let aliases = d.dictionary(forKey: aliasKey) as? [String: String] ?? [:]
        let wrote = d.dictionary(forKey: wroteKey) as? [String: Double] ?? [:]
        let key = id ?? local.map { "local:" + $0 }
        guard let target = url(key.flatMap { aliases[$0] } ?? id), target != NoteFiles.inboxURL, fm.fileExists(atPath: target.path),
              !conflict(modified: mtime(target), base: base, phoneWrote: wrote[target.lastPathComponent].map { Int64($0) }) else { return }
        try? fm.trashItem(at: target, resultingItemURL: nil)
        NotificationCenter.default.post(name: .notesChanged, object: nil)
    }
}
