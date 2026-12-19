import SwiftUI
import SwiftData
import Combine
import UserNotifications


/// Called for every new Activity. Shows a system notification, or holds it while you focus (not on a break or paused) unless urgent.
@MainActor enum Inbox {
    private static var held: [String] = []   // kinds of activities held back during focus
    private static var watch: AnyCancellable?
    private static var asked = false

    static func deliver(_ a: Activity) {
        startWatching()
        Island.shared.logged(kind: a.kind, text: a.text)   // the pill does its own focus filtering
        if holds(urgent: a.urgent, focusing: FocusTimer.shared.focusing) { held.append(a.kind); return }
        notify(a.text, file: a.fileURL)
    }

    nonisolated static func holds(urgent: Bool, focusing: Bool) -> Bool { focusing && !urgent }

    /// Call once at launch so banners show while Deck is in front and clicks open the right thing.
    static func start() {
        guard Bundle.main.bundleIdentifier != nil else { return } // notifications need a real app bundle
        UNUserNotificationCenter.current().delegate = InboxNotifications.shared
        UNUserNotificationCenter.current().setNotificationCategories(Companion.categories)
    }

    /// "While you focused: 3 downloads finished, 1 file converted"
    nonisolated static func summary(kinds: [String]) -> String {
        let names: [String: (String, String)] = [
            "download": ("download finished", "downloads finished"), "convert": ("file converted", "files converted"),
            "event": ("event", "events"), "task": ("task due", "tasks due"), "focus": ("focus session done", "focus sessions done"),
            "break": ("break reminder", "break reminders"), "info": ("update", "updates"),
        ]
        var order: [String] = [], counts: [String: Int] = [:]
        for k in kinds { if counts[k] == nil { order.append(k) }; counts[k, default: 0] += 1 }
        let parts = order.map { k -> String in
            let n = counts[k]!, name = names[k] ?? names["info"]!
            return "\(n) \(n == 1 ? name.0 : name.1)"
        }
        return "While you focused: " + parts.joined(separator: ", ")
    }

    private static func startWatching() {
        guard watch == nil else { return }
        let t = FocusTimer.shared
        // @Published sends new values, so this is `focusing` after each change.
        watch = Publishers.CombineLatest3(t.$running, t.$phase, t.$paused).map(FocusTimer.isFocusing)
            .removeDuplicates().dropFirst().sink { focusing in
                guard !focusing, !held.isEmpty else { return }
                let text = summary(kinds: held)
                held = []
                notify(text)
            }
    }

    private static func notify(_ text: String, file: String? = nil) {
        guard Bundle.main.bundleIdentifier != nil else { return } // notifications need a real app bundle
        let center = UNUserNotificationCenter.current()
        if center.delegate == nil { center.delegate = InboxNotifications.shared }
        Task {
            if !asked { asked = true; if await Permission.explain(.notifications) { _ = try? await center.requestAuthorization(options: [.alert, .sound]) } }
            let content = UNMutableNotificationContent()
            content.title = "Deck"
            content.body = text
            if let file { content.userInfo = ["file": file] }
            try? await center.add(UNNotificationRequest(identifier: UUID().uuidString, content: content, trigger: nil))
        }
    }

    static let kindNames: [String: String] = ["download": "Downloads", "convert": "Files", "event": "Events", "task": "Tasks",
                                              "focus": "Focus", "break": "Breaks", "info": "Other"]
}

/// Shows banners even while Deck is the front app. Clicking one opens its file, or the Inbox.
final class InboxNotifications: NSObject, UNUserNotificationCenterDelegate {
    static let shared = InboxNotifications()

    func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification,
                                withCompletionHandler done: @escaping (UNNotificationPresentationOptions) -> Void) {
        done([.banner, .list, .sound])
    }

    func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse,
                                withCompletionHandler done: @escaping () -> Void) {
        let info = response.notification.request.content.userInfo
        let path = info["file"] as? String, reveal = info["reveal"] as? String, link = info["url"] as? String
        let sms = info["sms"] as? String, phone = info["phone"] != nil
        let textKey = info["textKey"] as? String, textTo = info["textTo"] as? String ?? ""
        let reply = (response as? UNTextInputNotificationResponse)?.userText
        if response.actionIdentifier == UNNotificationDismissActionIdentifier {
            let key = response.notification.request.identifier
            let fromPhone = response.notification.request.content.categoryIdentifier == Companion.phoneCategory
            DispatchQueue.main.async {
                MainActor.assumeIsolated { if fromPhone { Companion.shared.dismissed([key]) } }
                done()
            }
            return
        }
        DispatchQueue.main.async {
            MainActor.assumeIsolated {
                if let textKey, let reply {
                    Companion.shared.replyText(key: textKey, to: textTo, reply)
                } else if let sms, let reply {
                    Companion.shared.reply(to: sms, reply)
                } else if let url = link.flatMap(Companion.webURL) {
                    NSWorkspace.shared.open(url)
                } else if let reveal, FileManager.default.fileExists(atPath: reveal) {
                    NSWorkspace.shared.activateFileViewerSelecting([URL(fileURLWithPath: reveal)])
                } else if phone {
                    MainWindow.show(.phone)
                } else if let path, FileManager.default.fileExists(atPath: path) {
                    NSWorkspace.shared.open(URL(fileURLWithPath: path))
                } else {
                    UserDefaults.standard.set(Place.inbox.rawValue, forKey: "place")
                    MainWindow.open()
                }
            }
            done()
        }
    }
}

struct InboxView: View {
    @Query(sort: \Activity.date, order: .reverse) private var all: [Activity]
    @Environment(\.modelContext) private var context
    @Environment(\.accent) private var accent
    @State private var kind: String?

    var body: some View {
        TimelineView(.periodic(from: .now, by: 60)) { t in
            let shown = all.filter { ($0.snoozedUntil ?? .distantPast) <= t.date && (kind == nil || $0.kind == kind) }
            VStack(alignment: .leading, spacing: 16) {
                HStack(alignment: .top) {
                    ScreenHeader(title: "Inbox", subtitle: "Everything Deck did for you, in one calm list.")
                    Button("Mark all read") { all.forEach { $0.read = true }; try? context.save() }
                        .buttonStyle(.pill).disabled(!all.contains { !$0.read })
                }
                filters
                let today = shown.filter { Calendar.current.isDateInToday($0.date) }
                let earlier = shown.filter { !Calendar.current.isDateInToday($0.date) }
                if shown.isEmpty {
                    Tile {
                        if let kind {
                            EmptyState(text: "Nothing in \(Inbox.kindNames[kind] ?? kind.capitalized) right now.", action: "Show all") { self.kind = nil }
                        } else {
                            EmptyState(text: "Nothing here yet. Finished downloads, conversions and reminders show up here.")
                        }
                    }
                    .fixedSize(horizontal: false, vertical: true)
                }
                if !today.isEmpty { section("Today", today) }
                if !earlier.isEmpty { section("Earlier", earlier) }
            }
        }
    }

    private var filters: some View {
        let kinds = Array(Set(all.map(\.kind))).sorted()
        return WrapLayout(spacing: 6) {
            TabPill(title: "All", selected: kind == nil) { kind = nil }
            ForEach(kinds, id: \.self) { k in TabPill(title: Inbox.kindNames[k] ?? k.capitalized, selected: kind == k) { kind = k } }
        }
    }

    private func section(_ title: String, _ items: [Activity]) -> some View {
        Tile {
            TileLabel(text: title)
            VStack(spacing: 0) {
                ForEach(items) { a in row(a, last: a.id == items.last?.id) }
            }
        }
    }

    private func row(_ a: Activity, last: Bool) -> some View {
        Row(divider: !last) {
            Text(Calendar.current.isDateInToday(a.date) ? clock(a.date) : a.date.formatted(.dateTime.day().month(.abbreviated)))
                .font(F.mono(11)).foregroundStyle(C.muted).frame(width: 52, alignment: .leading)
            Dot(color: a.read ? .clear : accent.accent)
            Text(a.text).font(F.body).foregroundStyle(a.read ? C.text2 : C.text).lineLimit(2)
            Spacer()
            if let path = a.fileURL {
                let url = URL(fileURLWithPath: path)
                Button("Open") { NSWorkspace.shared.open(url); markRead(a) }.buttonStyle(.pill)
                Button { NSWorkspace.shared.activateFileViewerSelecting([url]) } label: { Image(systemName: "folder") }
                    .buttonStyle(.pill).accessibilityLabel("Show in Finder").help("Show in Finder")
            }
            MenuButton(items: [
                ("For 1 hour", { snooze(a, until: .now.addingTimeInterval(3600)) }),
                ("Until tomorrow", {
                    let morning = Calendar.current.date(bySettingHour: 9, minute: 0, second: 0,
                                                        of: Calendar.current.date(byAdding: .day, value: 1, to: .now)!)!
                    snooze(a, until: morning)
                }),
            ]) { Text("Snooze") }
            .buttonStyle(.pill)
            .help("Hide this for a while")
            if !a.read { Button("Done") { markRead(a) }.buttonStyle(.pill) }
        }
    }

    private func markRead(_ a: Activity) { a.read = true; try? context.save() }
    private func snooze(_ a: Activity, until: Date) { a.snoozedUntil = until; try? context.save() }
}
