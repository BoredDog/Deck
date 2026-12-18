import SwiftUI
import SwiftData

enum NotesModels { static let all: [any PersistentModel.Type] = [] }

/// Notes are plain files in ~/Documents/Deck Notes. Private notes are encrypted `.decknote` files.
enum NoteFiles {
    static let privateExt = "decknote"
    static let inboxName = "Inbox"

    struct Note: Identifiable, Equatable {
        var url: URL
        var modified: Date
        var text: String     // empty for private notes until opened, so search never decrypts everything
        var id: URL { url }
        var title: String { url.deletingPathExtension().lastPathComponent }
        var isPrivate: Bool { url.pathExtension == NoteFiles.privateExt }
    }

    static var folder: URL {
        let url = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0].appendingPathComponent("Deck Notes")
        try? FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        return url
    }

    static var inboxURL: URL { folder.appendingPathComponent("\(inboxName).md") }

    static func list() -> [Note] {
        let urls = (try? FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: [.contentModificationDateKey],
                                                                  options: .skipsHiddenFiles)) ?? []
        return urls.filter { ["md", privateExt].contains($0.pathExtension) }.map { url in
            let date = (try? url.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast
            let text = url.pathExtension == "md" ? ((try? String(contentsOf: url, encoding: .utf8)) ?? "") : ""
            return Note(url: url, modified: date, text: text)
        }.sorted { $0.modified > $1.modified }
    }

    /// Nil when the file exists but can't be read or unlocked; then it must be left untouched.
    static func read(_ url: URL) -> String? {
        guard let data = try? Data(contentsOf: url) else { return FileManager.default.fileExists(atPath: url.path) ? nil : "" }
        if url.pathExtension == privateExt { return Vault.openText(data) }
        return String(decoding: data, as: UTF8.self)
    }

    static func write(_ text: String, to url: URL) throws {
        let data = url.pathExtension == privateExt ? try Vault.seal(text) : Data(text.utf8)
        try data.write(to: url, options: .atomic)
    }

    static func create(named name: String = "Untitled note") -> URL {
        let url = FileManager.default.freeURL(in: folder, name: name, ext: "md")
        try? Data().write(to: url)
        return url
    }

    /// Switches a note between plain and private. The old file is removed only after the new one reads back the same,
    /// so no plain copy is left behind and nothing is lost if encrypting fails.
    static func setPrivate(_ on: Bool, _ url: URL) throws -> URL {
        guard let text = read(url) else { throw Vault.Unavailable() }
        let new = FileManager.default.freeURL(in: url.deletingLastPathComponent(), name: url.deletingPathExtension().lastPathComponent,
                                              ext: on ? privateExt : "md")
        do {
            try write(text, to: new)
            guard read(new) == text else { throw CocoaError(.fileWriteUnknown) }
        } catch {
            try? FileManager.default.removeItem(at: new)
            throw error
        }
        try FileManager.default.removeItem(at: url)
        return new
    }

    /// A safe file name: no folder separators, no leading dots (hidden files).
    static func cleanName(_ name: String) -> String {
        var s = name.replacingOccurrences(of: "/", with: "-").replacingOccurrences(of: ":", with: "-")
        while let c = s.first, c == "." || c.isWhitespace { s.removeFirst() }
        return s.trimmingCharacters(in: .whitespaces)
    }

    static func rename(_ url: URL, to name: String) -> URL {
        let clean = cleanName(name)
        guard !clean.isEmpty, clean != url.deletingPathExtension().lastPathComponent else { return url }
        let new = FileManager.default.freeURL(in: url.deletingLastPathComponent(), name: clean, ext: url.pathExtension)
        return (try? FileManager.default.moveItem(at: url, to: new)) != nil ? new : url
    }

    /// Adds one line to the Inbox note (quick capture, menu bar).
    static func appendToInbox(_ text: String) {
        let line = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !line.isEmpty else { return }
        guard var body = read(inboxURL) else { return }
        if !body.isEmpty && !body.hasSuffix("\n") { body += "\n" }
        body += "- \(Date.now.formatted(date: .abbreviated, time: .shortened))  \(line)\n"
        try? write(body, to: inboxURL)
        NotificationCenter.default.post(name: .notesChanged, object: nil)
    }
}

extension Notification.Name {
    static let notesChanged = Notification.Name("DeckNotesChanged")
    /// Edited in the Notes screen: only the phone link listens (the Notes screen itself already has the change).
    static let notesEdited = Notification.Name("DeckNotesEdited")
}

struct NotesView: View {
    @State private var notes: [NoteFiles.Note] = []
    @State private var selected: URL?
    @State private var text = ""
    @State private var name = ""
    @State private var search = ""
    @State private var saveTask: Task<Void, Never>?
    @State private var typed = false   // typing not saved yet
    @State private var locked = false   // a private note that can't be unlocked right now: shown read-only, never saved
    @AppStorage("notesPreview") private var preview = false
    @Environment(\.accent) private var accent

    private var shown: [NoteFiles.Note] {
        let q = search.trimmingCharacters(in: .whitespaces)
        guard !q.isEmpty else { return notes }
        return notes.filter { $0.title.localizedCaseInsensitiveContains(q) || $0.text.localizedCaseInsensitiveContains(q) }
    }

    private var current: NoteFiles.Note? { notes.first { $0.url == selected } }

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            HStack(alignment: .top) {
                ScreenHeader(title: "Notes", subtitle: "Plain notes saved on this Mac." + (QuickCapture.shortcutText.map { " \($0) jots one down from anywhere." } ?? ""))
                Button("New note") { newNote() }.buttonStyle(.primary)
            }
            HStack(alignment: .top, spacing: 8) {
                Tile { list }.frame(width: 260)
                Tile { editor }
            }
            .frame(height: 560)
        }
        .onAppear { reload(); if selected == nil { open(notes.first?.url) } }
        .onDisappear { saveNow() }
        .onReceive(NotificationCenter.default.publisher(for: .notesChanged)) { _ in
            // Only unsaved typing is saved first: otherwise the file may hold a newer change (from the phone) to show.
            if typed { saveNow() }
            reload()
            if let url = selected, !locked {
                if !FileManager.default.fileExists(atPath: url.path) { open(notes.first?.url) }
                else if let body = NoteFiles.read(url), body != text { text = body }
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.willTerminateNotification)) { _ in saveNow() }
    }

    private var list: some View {
        VStack(alignment: .leading, spacing: 8) {
            TextField("Search notes", text: $search)
                .deckField()
            ScrollView {
                LazyVStack(spacing: 0) {
                    ForEach(shown) { n in
                        Button { open(n.url) } label: {
                            Row {
                                VStack(alignment: .leading, spacing: 2) {
                                    HStack(spacing: 6) {
                                        Text(n.title).font(F.ui(13, medium: n.url == selected)).lineLimit(1)
                                        if n.isPrivate { Image(systemName: "lock").font(.system(size: 10)).foregroundStyle(C.text2) }
                                    }
                                    Text(n.modified.formatted(date: .abbreviated, time: .shortened)).font(F.mono(11)).foregroundStyle(C.muted)
                                }
                                Spacer()
                            }
                            .foregroundStyle(n.url == selected ? accent.soft : C.text)
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                    }
                    if shown.isEmpty {
                        Text(notes.isEmpty ? "No notes yet." : "No notes match “\(search)”.")
                            .font(F.body).foregroundStyle(C.text2).padding(.top, 8)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                }
            }
        }
    }

    @ViewBuilder private var editor: some View {
        if let note = current {
            HStack {
                TextField("Name", text: $name)
                    .textFieldStyle(.plain).font(F.ui(16, medium: true))
                    .onSubmit { renameCurrent() }
                    .help("Rename: type a new name and press Return")
                Toggle("Private note", isOn: Binding(get: { note.isPrivate }, set: { setPrivate($0) }))
                    .toggleStyle(.switch).controlSize(.small).font(F.label).foregroundStyle(C.text2)
                    .disabled(locked)
                    .help("Private notes are locked with a key kept in your Keychain.")
                Toggle("Preview", isOn: $preview)
                    .toggleStyle(.switch).controlSize(.small).font(F.label).foregroundStyle(C.text2)
                Button { NSWorkspace.shared.activateFileViewerSelecting([note.url]) } label: { Image(systemName: "folder") }
                    .buttonStyle(.pill).accessibilityLabel("Show in Finder").help("Show in Finder")
            }
            Rectangle().fill(C.line).frame(height: 0.5)
            if locked {
                Text("This private note can't be opened right now. Unlock your Mac's Keychain, then pick it again.").font(F.body).foregroundStyle(C.text2)
                Spacer()
            } else {
                HStack(spacing: 12) {
                    NoteEditor(text: $text, noteID: note.url)
                        .onChange(of: text) { scheduleSave() }
                    if preview {
                        Rectangle().fill(C.line).frame(width: 0.5)
                        NotePreview(text: text)
                    }
                }
            }
        } else {
            EmptyState(text: notes.isEmpty ? "Make your first note with New note. Notes are plain files you can open anywhere." : "Pick a note on the left.")
        }
    }

    private func reload() { notes = NoteFiles.list() }

    private func open(_ url: URL?) {
        saveNow()
        selected = url
        let body = url.map(NoteFiles.read) ?? ""
        locked = body == nil
        text = body ?? ""
        name = url?.deletingPathExtension().lastPathComponent ?? ""
    }

    private func newNote() {
        let url = NoteFiles.create()
        NotificationCenter.default.post(name: .notesEdited, object: nil)
        reload()
        open(url)
    }

    private func scheduleSave() {
        typed = true
        saveTask?.cancel()
        saveTask = Task { @MainActor in
            try? await Task.sleep(for: .milliseconds(600))
            if !Task.isCancelled { saveNow() }
        }
    }

    private func saveNow() {
        saveTask?.cancel()
        typed = false
        guard !locked, let url = selected, FileManager.default.fileExists(atPath: url.path),
              let saved = NoteFiles.read(url), saved != text else { return }
        try? NoteFiles.write(text, to: url)
        NotificationCenter.default.post(name: .notesEdited, object: nil)
        if let i = notes.firstIndex(where: { $0.url == url }) {
            notes[i].modified = .now
            if !notes[i].isPrivate { notes[i].text = text }
        }
    }

    private func renameCurrent() {
        guard let url = selected else { return }
        saveNow()
        selected = NoteFiles.rename(url, to: name)
        name = selected?.deletingPathExtension().lastPathComponent ?? name
        reload()
        NotificationCenter.default.post(name: .notesEdited, object: nil)
    }

    private func setPrivate(_ on: Bool) {
        guard let url = selected, !locked else { return }
        saveNow()
        if let new = try? NoteFiles.setPrivate(on, url) { selected = new }
        reload()
        NotificationCenter.default.post(name: .notesEdited, object: nil)
    }
}
