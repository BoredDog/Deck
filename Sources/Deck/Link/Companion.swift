import AppKit
import CoreLocation
import AudioToolbox
import UniformTypeIdentifiers
import UserNotifications

/// The companion half of the phone link (docs/sync.md "Companion messages"): the phone's battery, notifications and texts
/// on this Mac, and things sent across. Kept sealed with Vault in Application Support/Deck, so the Phone page survives relaunch.
@MainActor final class Companion: ObservableObject {
    static let shared = Companion()

    struct Phone: Codable, Equatable {
        var name: String, battery: Int, charging: Bool
        /// The phone sends texts as notifications (`notify.text`): then only those alert, not `sms.threads`. Nil from older phones.
        var textAlerts: Bool? = nil
    }
    struct Note: Codable, Identifiable, Equatable { var id: String, app: String, title: String, text: String, at: Date }
    struct Sms: Codable, Identifiable, Equatable { var id: String, at: Double, body: String, out: Bool }
    struct Chat: Codable, Identifiable, Equatable {
        var id: String, address: String, name: String?, messages: [Sms]
        var title: String { name ?? address }
    }

    @Published private(set) var phone: Phone?
    @Published private(set) var notes: [Note] = []
    /// Nil until the phone first sends its texts: that first copy is a baseline, nothing in it counts as new.
    @Published private(set) var chats: [Chat]?
    /// Where the phone said it is (`location`), or why it couldn't; nil until you ask.
    @Published private(set) var place: Place?
    @Published private(set) var locating = false

    /// A `location` reply. `reason` is set when `ok` is false.
    struct Place: Equatable {
        var ok: Bool, lat = 0.0, lon = 0.0, accuracy = 0.0, fixed = Date.distantPast, lastKnown = false, reason = ""
        var coordinate: CLLocationCoordinate2D { .init(latitude: lat, longitude: lon) }
    }
    /// The last send's outcome, shown on the Phone page.
    @Published var status: String?

    nonisolated static let maxFile = 6_000_000   // 6 MiB would base64 to 8 MiB and overflow the server cap once sealed
    nonisolated static let smsCategory = "deck.sms"
    /// A phone notification: macOS tells Deck when you dismiss it, so the phone clears it too.
    nonisolated static let phoneCategory = "deck.phone"
    private static var file: URL { Vault.folder.appendingPathComponent("phone.sealed") }
    private var asked = false
    /// This poll's phone notifications, shown by `flush()` once the whole batch is in.
    private var pending: [Note] = []
    /// This poll's `notify.text` messages, each with its notification key as `id` (several may share one).
    private var pendingTexts: [Note] = []

    private init() { load() }

    // MARK: phone → Mac

    /// Every field any companion message may carry; each type reads its own.
    private struct Fields: Decodable {
        var phone: Phone?
        var key, app, appName, title, text, kind, name, data, number: String?
        var at: Double?
        var threads: [Chat]?
        var ok, lastKnown: Bool?
        var lat, lon, accuracy, fixed, progress: Double?
        var reason: String?
    }

    /// `live.update` as an Island activity; nil without a key or any title/text. Keys are prefixed so they can't clash with the Mac's own.
    nonisolated private static func liveActivity(_ f: Fields) -> IslandLive? {
        guard let key = f.key, !key.isEmpty, !(f.title ?? "").isEmpty || !(f.text ?? "").isEmpty else { return nil }
        return IslandLive(key: "phone:" + key, app: f.app ?? "Phone", title: f.title ?? "", text: f.text ?? "", progress: f.progress.map { min(max($0, 0), 1) })
    }

    nonisolated static func place(_ plain: Data) -> Place? {
        guard let f = try? JSONDecoder().decode(Fields.self, from: plain) else { return nil }
        guard f.ok == true, let lat = f.lat, let lon = f.lon, abs(lat) <= 90, abs(lon) <= 180 else {
            return Place(ok: false, reason: f.reason ?? "The phone couldn't find where it is.")
        }
        return Place(ok: true, lat: lat, lon: lon, accuracy: max(f.accuracy ?? 0, 0), fixed: Date(timeIntervalSince1970: (f.fixed ?? 0) / 1000), lastKnown: f.lastKnown ?? false)
    }

    nonisolated static func liveActivity(_ plain: Data) -> IslandLive? {
        (try? JSONDecoder().decode(Fields.self, from: plain)).flatMap(liveActivity)
    }

    func receive(_ type: String, _ plain: Data) {
        guard let f = try? JSONDecoder().decode(Fields.self, from: plain) else { return }
        let from = phone?.name ?? "your phone"
        switch type {
        case "ops":
            if let p = f.phone, p != phone {
                if Self.lowBattery(old: phone, new: p) { Island.shared.post(IslandAlert(kind: .battery, title: "\(p.name) battery low", body: "\(p.battery)%")) }
                phone = p
                save()
            }
        case "notify.post":
            guard let key = f.key else { return }
            let n = Note(id: key, app: f.appName ?? f.app ?? "Phone", title: f.title ?? "", text: f.text ?? "",
                         at: f.at.map { Date(timeIntervalSince1970: $0 / 1000) } ?? .now)
            notes = Self.adding(n, to: notes)
            save()
            pending = pending.filter { $0.id != key } + [n]
        case "notify.text":
            if let n = Self.textAlert(f) { pendingTexts.append(n) }
        case "notify.remove":
            guard let key = f.key else { return }
            notes.removeAll { $0.id == key }
            pending.removeAll { $0.id == key }
            save()
            if canNotify { UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: [key]) }
        case "sms.threads":
            guard let new = f.threads else { return }
            let (kept, alerts) = Self.threads(old: chats, new: new)
            for (chat, m) in alerts where Self.threadsAlert(phone) {
                post(id: "sms-" + m.id, title: chat.title, body: m.body, info: ["sms": chat.address, "phone": true],
                     sound: true, category: Self.smsCategory)
                Island.shared.post(IslandAlert(kind: .text, title: chat.title, body: m.body, address: chat.address, app: "Messages"))
            }
            chats = kept
            save()
        case "share":
            guard let text = f.text ?? (f.kind == "file" ? "" : nil) else { return }
            switch f.kind {
            case "url":
                NoteFiles.appendToInbox(text)
                post(title: "Link from \(from)", body: text, info: Self.webURL(text).map { ["url": $0.absoluteString] } ?? [:])
                Island.shared.post(IslandAlert(kind: .received, title: "Link from \(from)", body: text))
            case "text":
                copy(text)
                post(title: "Text from \(from)", body: "Copied to your clipboard: " + text)
                Island.shared.post(IslandAlert(kind: .received, title: "Text from \(from) copied", body: text))
            case "file":
                guard let data = f.data.flatMap({ Data(base64Encoded: $0) }) else { return }
                let fm = FileManager.default, folder = fm.urls(for: .downloadsDirectory, in: .userDomainMask)[0]
                let name = BackupUpload.fileName(f.name ?? "", fallback: "From phone") as NSString
                // Written under a hidden name and quarantined before it gets its real one, so it never shows up unchecked.
                var temp = fm.partialURL(in: folder, ext: "")
                do {
                    try data.write(to: temp, options: .withoutOverwriting)
                    // Like a browser download: Gatekeeper checks it before it runs.
                    var q = URLResourceValues()
                    q.quarantineProperties = [kLSQuarantineAgentNameKey as String: "Deck", kLSQuarantineTypeKey as String: kLSQuarantineTypeOtherDownload]
                    try temp.setResourceValues(q)
                    let url = try fm.finish(temp, in: folder, name: name.deletingPathExtension, ext: name.pathExtension)
                    post(title: "File from \(from)", body: url.lastPathComponent + " is in Downloads", info: ["reveal": url.path])
                    Island.shared.post(IslandAlert(kind: .received, title: "File from \(from)", body: url.lastPathComponent))
                } catch {
                    try? fm.removeItem(at: temp)
                    post(title: "Couldn't save a file from \(from)", body: name as String)
                }
            default: break
            }
        case "clipboard":
            guard let text = f.text else { return }
            copy(text)
            post(title: "Clipboard from \(from)", body: text)
            Island.shared.post(IslandAlert(kind: .received, title: "Clipboard from \(from)", body: text))
        case "location":
            place = Self.place(plain)
            locating = false
        case "live.update":
            if let l = Self.liveActivity(f) { Island.shared.live(l) }
        case "live.end":
            if let k = f.key { Island.shared.endLive(key: "phone:" + k) }
        case "call.ring", "call.end":
            if let c = Self.call(f) { Calls.shared.forwarded(type, key: c.key, name: c.name, number: c.number, at: c.at) }
        default: break
        }
    }

    // MARK: Mac → phone

    func sendSms(_ chat: Chat, _ text: String) async -> Bool {
        let body = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !body.isEmpty, await send("sms.send", ["to": chat.address, "body": body, "id": UUID().uuidString.lowercased()], done: nil)
        else { return false }
        // Shown at once; the phone's fresh sms.threads replaces it.
        if var list = chats, let i = list.firstIndex(where: { $0.id == chat.id }) {
            list[i].messages.append(Sms(id: "local-" + UUID().uuidString, at: Double(Link.ms(.now)), body: body, out: true))
            chats = list
        }
        return true
    }

    /// The Reply field on a text's notification.
    func reply(to address: String, _ text: String) {
        let chat = chats?.first { $0.address == address } ?? Chat(id: address, address: address, name: nil, messages: [])
        Task { if !(await sendSms(chat, text)) { post(title: "Text not sent", body: status ?? "") } }
    }

    /// Reply to a text that came as a phone notification: the phone answers through that notification, so RCS stays RCS.
    func replyText(key: String, to: String, _ text: String) {
        let body = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !body.isEmpty else { return }
        Task {
            if !(await send("notify.reply", ["key": key, "to": to, "text": body], done: "Reply sent to \(phoneName)")) {
                post(title: "Text not sent", body: status ?? "")
            }
        }
    }

    func sendText(_ text: String) async -> Bool {
        let t = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !t.isEmpty else { return false }
        return await send("share", ["kind": Self.webURL(t) == nil ? "text" : "url", "text": t], done: "Sent to \(phoneName)")
    }

    func sendClipboard() async {
        guard let t = NSPasteboard.general.string(forType: .string), !t.isEmpty else { status = "Your clipboard has no text to send."; return }
        await send("clipboard", ["text": t], done: "Clipboard sent to \(phoneName)")
    }

    func locate() async {
        locating = true
        if await send("locate", done: "Asking \(phoneName) where it is…") { return }
        locating = false
    }

    func ring() async { await send("ring", done: "Ringing \(phoneName). Stop it there.") }

    /// Returns the line to show (also kept in `status`).
    @discardableResult func sendFile(_ url: URL) async -> String {
        let v = try? url.resourceValues(forKeys: [.fileSizeKey, .isDirectoryKey])
        if v?.isDirectory == true { status = "Only files can be sent, not folders." }
        else if Self.tooBig(v?.fileSize ?? 0) { status = "Too big to send (max 6 MB)" }
        else if let data = try? Data(contentsOf: url) {
            let mime = UTType(filenameExtension: url.pathExtension)?.preferredMIMEType ?? "application/octet-stream"
            await send("share", ["kind": "file", "name": url.lastPathComponent, "mime": mime, "data": data.base64EncodedString()],
                       done: "Sent \(url.lastPathComponent)")
        } else { status = "Couldn't read \(url.lastPathComponent)." }
        return status ?? ""
    }

    @discardableResult private func send(_ type: String, _ fields: [String: Any] = [:], done: String?) async -> Bool {
        guard MailboxClient.shared.linked else { status = "Link a phone first in Settings → Phone."; return false }
        let ok = await MailboxClient.shared.send(type, fields)
        status = ok ? done : "Couldn't reach the mailbox. Try again."
        return ok
    }

    private var phoneName: String { phone?.name ?? "your phone" }

    // MARK: lists

    func clearNotes() {
        dismissed(notes.map(\.id))
        if canNotify { UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: notes.map(\.id)) }
        notes = []
        save()
    }

    /// Phone notifications dismissed here (a banner closed, or the list cleared): the phone clears them as well.
    func dismissed(_ keys: [String]) {
        guard !keys.isEmpty, MailboxClient.shared.linked else { return }
        notes.removeAll { keys.contains($0.id) }
        save()
        Task { _ = await MailboxClient.shared.send("notify.dismiss", keys.count == 1 ? ["key": keys[0]] : ["keys": keys]) }
    }

    /// Unlinking forgets everything the phone sent.
    func forget() {
        (phone, notes, chats, status) = (nil, [], nil, nil)
        try? FileManager.default.removeItem(at: Self.file)
    }

    /// Newest first, one entry per key, at most 100.
    nonisolated static func adding(_ n: Note, to list: [Note]) -> [Note] {
        Array(([n] + list.filter { $0.id != n.id }).prefix(100))
    }

    /// The banners to show for one poll's phone notifications: the newest 5, none older than an hour, so a day offline
    /// doesn't bring a flood. The rest are still in the Phone page's list.
    nonisolated static func banners(_ list: [Note], now: Date) -> [Note] {
        Array(list.filter { now.timeIntervalSince($0.at) <= 3600 }.sorted { $0.at < $1.at }.suffix(5))
    }

    /// Shows this poll's phone notifications. MailboxClient calls it after each batch.
    func flush() {
        for n in Self.banners(pending, now: .now) {
            post(id: n.id, title: n.title.isEmpty ? n.app : "\(n.app): \(n.title)", body: n.text, info: ["phone": true], sound: true,
                 category: Self.phoneCategory)
            Island.shared.post(IslandAlert(kind: .phone, title: n.title.isEmpty ? n.app : n.title, body: n.text, app: n.app))
        }
        pending = []
        for n in Self.banners(pendingTexts, now: .now) {
            post(id: "text-\(n.id)-\(Link.ms(n.at))", title: n.title, body: n.text, info: ["textKey": n.id, "textTo": n.title, "phone": true],
                 sound: true, category: Self.smsCategory)
            Island.shared.post(IslandAlert(kind: .text, title: n.title, body: n.text, app: "Messages", replyKey: n.id))
        }
        pendingTexts = []
    }

    /// `notify.text` as an alert (app "Messages", `id` = the notification key); nil without a key or text.
    nonisolated private static func textAlert(_ f: Fields) -> Note? {
        guard let key = f.key, !key.isEmpty, let text = f.text, !text.isEmpty else { return nil }
        return Note(id: key, app: "Messages", title: f.title ?? "", text: text, at: f.at.map { Date(timeIntervalSince1970: $0 / 1000) } ?? .now)
    }

    typealias ForwardedCall = (key: String, name: String?, number: String?, at: Double?)

    /// `call.ring` / `call.end`; nil without a key.
    nonisolated private static func call(_ f: Fields) -> ForwardedCall? {
        guard let key = f.key, !key.isEmpty else { return nil }
        return (key, f.name, f.number, f.at)
    }

    nonisolated static func call(_ plain: Data) -> ForwardedCall? {
        (try? JSONDecoder().decode(Fields.self, from: plain)).flatMap(call)
    }

    nonisolated static func textAlert(_ plain: Data) -> Note? {
        (try? JSONDecoder().decode(Fields.self, from: plain)).flatMap(textAlert)
    }

    /// Whether new texts in `sms.threads` alert: only while the phone doesn't send them as notifications, so a text never alerts twice.
    nonisolated static func threadsAlert(_ phone: Phone?) -> Bool { phone?.textAlerts != true }

    /// What an `sms.threads` message does: the Mac's new copy (nil when the phone sent none, e.g. Texts turned off, so
    /// turning it back on starts from a fresh baseline) and the texts to show a banner for (at most 5).
    nonisolated static func threads(old: [Chat]?, new: [Chat]) -> (chats: [Chat]?, alerts: [(Chat, Sms)]) {
        (new.isEmpty ? nil : new, Array(newIncoming(old: old, new: new).suffix(5)))
    }

    /// Incoming texts in `new` that the Mac hadn't seen: not sent from the phone, an unknown id, and newer than any
    /// incoming text in `old`. Nothing is new when there was no old copy (just linked).
    nonisolated static func newIncoming(old: [Chat]?, new: [Chat]) -> [(Chat, Sms)] {
        guard let old else { return [] }
        let seen = Set(old.flatMap { $0.messages.map(\.id) })
        let newest = old.flatMap(\.messages).filter { !$0.out }.map(\.at).max() ?? 0
        return new.flatMap { c in c.messages.filter { !$0.out && !seen.contains($0.id) && $0.at > newest }.map { (c, $0) } }
    }

    nonisolated static func tooBig(_ bytes: Int) -> Bool { bytes > maxFile }

    /// True when the phone just dropped to 20 % or less and isn't charging.
    nonisolated static func lowBattery(old: Phone?, new: Phone) -> Bool {
        new.battery <= 20 && !new.charging && (old.map { $0.battery > 20 || $0.charging } ?? true)
    }

    /// The newest text the phone received, for the menu bar panel and the Island.
    nonisolated static func latestText(_ chats: [Chat]?) -> (Chat, Sms)? {
        (chats ?? []).flatMap { c in c.messages.filter { !$0.out }.map { (c, $0) } }.max { $0.1.at < $1.1.at }
    }

    /// A lone http(s) link, else nil (then it's plain text).
    nonisolated static func webURL(_ text: String) -> URL? {
        let t = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !t.contains(where: \.isWhitespace), let u = URL(string: t), ["http", "https"].contains(u.scheme?.lowercased() ?? ""),
              u.host?.isEmpty == false else { return nil }
        return u
    }

    // MARK: notifications

    nonisolated static var categories: Set<UNNotificationCategory> {
        let reply = UNTextInputNotificationAction(identifier: "reply", title: "Reply", options: [],
                                                  textInputButtonTitle: "Send", textInputPlaceholder: "Text message")
        return [UNNotificationCategory(identifier: smsCategory, actions: [reply], intentIdentifiers: []),
                UNNotificationCategory(identifier: phoneCategory, actions: [], intentIdentifiers: [], options: .customDismissAction)]
    }

    private var canNotify: Bool { Bundle.main.bundleIdentifier != nil }   // needs a real app bundle

    func post(id: String = UUID().uuidString, title: String, body: String, info: [String: Any] = [:], sound: Bool = false, category: String? = nil) {
        guard canNotify else { return }
        let center = UNUserNotificationCenter.current()
        Task {
            if !asked { asked = true; if await Permission.explain(.notifications) { _ = try? await center.requestAuthorization(options: [.alert, .sound]) } }
            let c = UNMutableNotificationContent()
            (c.title, c.body, c.userInfo) = (title, body, info)
            if sound { c.sound = .default }
            if let category { c.categoryIdentifier = category }
            try? await center.add(UNNotificationRequest(identifier: id, content: c, trigger: nil))
        }
    }

    private func copy(_ text: String) {
        NSPasteboard.general.clearContents()
        NSPasteboard.general.setString(text, forType: .string)
    }

    // MARK: saved copy

    private struct Saved: Codable { var phone: Phone?, notes: [Note], chats: [Chat]? }

    /// Sealed with the Vault key; without one it stays in memory only, never on disk in the clear.
    private func save() {
        guard let data = try? JSONEncoder().encode(Saved(phone: phone, notes: notes, chats: chats)), let sealed = try? Vault.seal(data) else { return }
        try? sealed.write(to: Self.file, options: .atomic)
    }

    private func load() {
        guard let sealed = try? Data(contentsOf: Self.file), let data = try? Vault.open(sealed),
              let s = try? JSONDecoder().decode(Saved.self, from: data) else { return }
        (phone, notes, chats) = (s.phone, s.notes, s.chats)
    }
}

/// The Mac's output volume (0–100), as the volume keys set it.
enum SystemVolume {
    private static func address() -> AudioObjectPropertyAddress {
        AudioObjectPropertyAddress(mSelector: kAudioHardwareServiceDeviceProperty_VirtualMainVolume, mScope: kAudioDevicePropertyScopeOutput,
                                   mElement: kAudioObjectPropertyElementMain)
    }

    static func get() -> Int? {
        guard let dev = Equalizer.defaultOutput(),
              let v = Equalizer.prop(dev, kAudioHardwareServiceDeviceProperty_VirtualMainVolume, as: Float32.self, scope: kAudioDevicePropertyScopeOutput)
        else { return nil }
        return Int((v * 100).rounded())
    }

    static func set(_ percent: Int) {
        var v = Float32(min(max(percent, 0), 100)) / 100
        var a = address()
        if let dev = Equalizer.defaultOutput(), AudioObjectSetPropertyData(dev, &a, 0, nil, UInt32(MemoryLayout<Float32>.size), &v) == noErr { return }
        // Some outputs (HDMI, some USB) have no volume Deck can set directly: ask macOS the AppleScript way.
        let p = Process()
        p.executableURL = URL(fileURLWithPath: "/usr/bin/osascript")
        p.arguments = ["-e", "set volume output volume \(min(max(percent, 0), 100))"]
        try? p.run()
    }
}
