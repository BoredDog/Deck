import SwiftUI
import SwiftData
import EventKit

/// Tiles the menu bar panel and the quick panel can show. Each panel keeps its own comma-separated list of the ones turned on.
enum PanelTile: String, CaseIterable, Identifiable {
    case quickAdd, focus, next, today, download, nowPlaying, equalizer, note, clipboard, awake, tasks, weather, mac, drop, phone, fans
    var id: String { rawValue }

    static let menuBarKey = "menuBarTiles", quickPanelKey = "quickPanelTiles"
    /// In the order each panel shows them.
    static let menuBar: [PanelTile] = [.quickAdd, .focus, .next, .today, .phone, .nowPlaying, .note, .fans, .download, .clipboard, .equalizer, .awake]
    static let quickPanel: [PanelTile] = [.phone, .fans, .nowPlaying, .focus, .next, .today, .quickAdd, .tasks, .note, .download, .clipboard, .awake, .weather, .mac, .drop]
    /// Everything but clipboard history, which stays private unless asked for.
    static let defaults = allCases.filter { $0 != .clipboard }.map(\.rawValue).joined(separator: ",")

    var name: String {
        switch self {
        case .quickAdd: "Quick add"
        case .focus: "Focus timer"
        case .next: "Next event"
        case .today: "Classes and deadlines"
        case .download: "Current download"
        case .nowPlaying: "Now playing"
        case .equalizer: "Equalizer"
        case .note: "Quick note"
        case .clipboard: "Clipboard history"
        case .awake: "Keep awake"
        case .tasks: "Today's tasks"
        case .weather: "Weather"
        case .mac: "Mac status"
        case .drop: "Drop spots"
        case .phone: "Phone"
        case .fans: "Fans"
        }
    }

    /// Tiles added after someone customised their panels are switched on once, so they can find them.
    static func addNewTiles(_ d: UserDefaults = .standard) {
        // The equalizer became an extra: fold it once for people who had it open, then their choice sticks again.
        if !d.bool(forKey: "menuEQFolded") { d.set(true, forKey: "menuEQFolded"); d.set(false, forKey: CollapsedEqualizer.openKey) }
        for (tile, flag) in [(PanelTile.today, "panelTilesAddedToday"), (.quickAdd, "panelTilesAddedQuickAdd"),
                           (.phone, "panelTilesAddedPhone"), (.fans, "panelTilesAddedFans")] where !d.bool(forKey: flag) {
            d.set(true, forKey: flag)
            for key in [menuBarKey, quickPanelKey] { if let list = d.string(forKey: key) { d.set(set(tile, true, in: list), forKey: key) } }
        }
    }

    static func isOn(_ t: PanelTile, in list: String) -> Bool { list.split(separator: ",").contains { $0 == t.rawValue } }

    static func set(_ t: PanelTile, _ on: Bool, in list: String) -> String {
        var s = Set(list.split(separator: ",").map(String.init))
        if on { s.insert(t.rawValue) } else { s.remove(t.rawValue) }
        return allCases.map(\.rawValue).filter(s.contains).joined(separator: ",")
    }
}

/// The small panel under the menu bar icon.
struct MenuBarPanel: View {
    @ObservedObject private var awake = KeepAwake.shared
    @Query(filter: #Predicate<Activity> { !$0.read }) private var unread: [Activity]
    @AppStorage(PanelTile.menuBarKey) private var tiles = PanelTile.defaults
    @State private var height: CGFloat = 0

    var body: some View {
        let on = { PanelTile.isOn($0, in: tiles) }
        VStack(spacing: 8) {
            if on(.quickAdd) { QuickAddTile() }
            if on(.focus) || on(.next) {
                HStack(alignment: .top, spacing: 8) {
                    if on(.focus) { FocusTile().frame(maxHeight: .infinity) }
                    if on(.next) { NextTile().frame(maxHeight: .infinity) }
                }
                .fixedSize(horizontal: false, vertical: true)
            }
            if on(.today) { StudyTodayTile() }
            if on(.phone) { PhonePanelTile(actions: true) }
            if on(.nowPlaying) { NowPlayingTile() }
            if on(.note) { QuickNoteTile() }
            if on(.fans) { FansPanelTile() }
            // Extras: smaller, below the everyday tiles.
            if on(.download) { DownloadTile() }
            if on(.clipboard) { ClipboardTile() }
            if on(.equalizer) { CollapsedEqualizer() }
            if on(.awake) { Tile { KeepAwakeControls() }.fixedSize(horizontal: false, vertical: true) }
            HStack {
                Text(unread.isEmpty ? "All caught up" : "\(unread.count) unread").font(F.mono(11)).foregroundStyle(C.text2)
                Spacer()
                FanReadout().foregroundStyle(C.text2)   // shows only when turned on in Settings; reads sensors only while the panel is open
                Button("Open Deck") { MainWindow.open() }.buttonStyle(.primary)
            }
            .padding(.horizontal, 4)
        }
        .padding(8)
        .frame(width: 320)
        .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { height = $0 }
        // If the window is ever taller than the panel for a moment, the panel stays at the top instead of re-centring.
        .frame(maxHeight: .infinity, alignment: .top)
        .background(PanelWindowFitter(height: height))
        .background(C.bg)
        .foregroundStyle(C.text)
        .onAppear { Clipboard.shared.start(); Fans.shared.start() }
        .onDisappear { Fans.shared.stop() }
        .showsNowPlaying()
    }
}

/// The menu bar window grows with its content but never shrinks back, and each resize nudges it down the screen.
/// This keeps the window exactly as tall as the panel with its top edge where macOS first put it, in the same
/// pass as the resize so nothing is drawn in between.
private struct PanelWindowFitter: NSViewRepresentable {
    let height: CGFloat
    func makeNSView(context: Context) -> FitView { FitView() }
    func updateNSView(_ view: FitView, context: Context) { view.height = height; view.fit() }

    final class FitView: NSView {
        var height: CGFloat = 0
        private var top: CGFloat?
        private var fitting = false
        private var observers: [NSObjectProtocol] = []

        override func viewDidMoveToWindow() {
            let nc = NotificationCenter.default
            observers.forEach(nc.removeObserver)
            observers = []
            guard let window else { return }
            // Each time the panel opens, macOS places it under the menu bar: that top edge is the one to keep.
            observers.append(nc.addObserver(forName: NSWindow.didBecomeKeyNotification, object: window, queue: nil) { [weak self] _ in
                MainActor.assumeIsolated { self?.top = self?.window?.frame.maxY; self?.fit() }
            })
            observers.append(nc.addObserver(forName: NSWindow.didResizeNotification, object: window, queue: nil) { [weak self] _ in
                MainActor.assumeIsolated { self?.fit() }
            })
        }

        func fit() {
            guard let w = window, height > 0, !fitting else { return }
            let h = w.frameRect(forContentRect: NSRect(x: 0, y: 0, width: w.frame.width, height: height)).height
            let f = NSRect(x: w.frame.minX, y: (top ?? w.frame.maxY) - h, width: w.frame.width, height: h)
            guard abs(f.height - w.frame.height) > 0.5 || abs(f.minY - w.frame.minY) > 0.5 else { return }
            fitting = true
            w.setFrame(f, display: true, animate: false)
            fitting = false
        }
    }
}

/// On/off switches for each tile of a panel, for Settings.
struct PanelTileSwitches: View {
    let key: String
    let tiles: [PanelTile]
    @AppStorage private var list: String

    init(key: String, tiles: [PanelTile]) {
        self.key = key
        self.tiles = tiles
        _list = AppStorage(wrappedValue: PanelTile.defaults, key)
    }

    var body: some View {
        VStack(spacing: 0) {
            ForEach(tiles) { t in
                Row(divider: t != tiles.last) {
                    Text(t.name).font(F.body)
                    Spacer()
                    Toggle(t.name, isOn: Binding(get: { PanelTile.isOn(t, in: list) }, set: { list = PanelTile.set(t, $0, in: list) }))
                        .labelsHidden().toggleStyle(.switch).controlSize(.small)
                }
            }
        }
    }
}

// Pieces shared by the menu bar panel and the quick panel.

struct FocusTile: View {
    @ObservedObject private var focus = FocusTimer.shared
    var body: some View {
        Tile {
            TileLabel(text: "Focus")
            Text(focus.remainingText).font(F.mono(20))
            Button(focus.running ? "Stop" : "Start") { focus.running ? focus.stop() : focus.start() }.buttonStyle(.pill)
                .help(focus.running ? "Stop this focus session" : "Start a focus session")
        }
    }
}

struct NextTile: View {
    @ObservedObject private var planner = Planner.shared
    var body: some View {
        Tile {
            TileLabel(text: "Next")
            if let e = planner.nextEvent {
                Text(e.title).font(F.body).lineLimit(2)
                Text(clock(e.start)).font(F.mono(11)).foregroundStyle(C.text2)
            } else {
                Text("Nothing coming up.").font(F.body).foregroundStyle(C.text2)
            }
        }
    }
}

/// Shows only while something is downloading.
struct DownloadTile: View {
    @ObservedObject private var downloads = Downloads.shared
    var body: some View {
        if let d = downloads.items.first(where: { $0.status == "active" }) {
            Tile {
                HStack { Text(d.name).font(F.body).lineLimit(1); Spacer(); Text("\(bytes(d.speed))/s").font(F.mono(11)).foregroundStyle(C.text2) }
                Bar4(value: d.progress)
            }
            .fixedSize(horizontal: false, vertical: true)
        }
    }
}

/// Shows only while a music app is open.
struct NowPlayingTile: View {
    /// Tap the card to see every app making sound, each with its own volume.
    @State private var expanded = false
    var body: some View {
        VStack(spacing: 8) {
            NowPlayingCard(height: 150) { expanded.toggle() }  // no animation: it makes the menu bar window drift
            if expanded {
                Tile {
                    TileLabel(text: "Playing now")
                    AppVolumes(eq: Equalizer.shared)
                }
                .fixedSize(horizontal: false, vertical: true)
            }
        }
    }
}

/// "Lunch with Sam Friday 1pm" straight into your calendar (Outlook's when there is one), with a preview of what it'll add.
struct QuickAddTile: View {
    @ObservedObject private var planner = Planner.shared
    @AppStorage("quickAddCalendar") private var calendarID = ""
    @State private var text = ""
    @State private var added = false
    @State private var polished: (text: String, parsed: QuickAdd.Parsed)?

    var body: some View {
        // The on-device model's cleaner title once it arrives; the rules' reading until then (and if Return comes first).
        let p = polished.flatMap { $0.text == text ? $0.parsed : nil } ?? QuickAdd.parse(text, now: .now)
        let calendar = planner.calendarAccess ? planner.quickAddCalendar(id: calendarID) : nil
        let calendars = planner.calendarAccess ? planner.writableCalendars : []
        Tile {
            HStack(alignment: .top) {
                TileLabel(text: "Quick add")
                Spacer()
                if calendars.count > 1 {
                    DeckDropdown(selection: Binding(get: { calendar?.calendarIdentifier ?? "" }, set: { calendarID = $0 }),
                                 options: calendars.map { (name($0, among: calendars), $0.calendarIdentifier) })
                        .help("The calendar quick add puts events in")
                }
            }
            TextField("Lunch with Sam Friday 1pm", text: $text)
                .deckField()
                .onSubmit { add(p, to: calendar, reminder: QuickAdd.isReminder(text)) }
                .help("Press Return to add it to your calendar")
                .task(id: text) {
                    let typed = text
                    guard !typed.trimmingCharacters(in: .whitespaces).isEmpty else { return }
                    try? await Task.sleep(for: .milliseconds(400))   // wait for a pause in typing
                    guard !Task.isCancelled else { return }
                    let p = await QuickAdd.polished(typed, now: .now)
                    if !Task.isCancelled, typed == text { polished = (typed, p) }
                }
            // Always one line, so the panel never changes height on its own when "Added" goes away.
            if !text.trimmingCharacters(in: .whitespaces).isEmpty {
                let reminder = QuickAdd.isReminder(text)
                Text(reminder ? reminderPreview(p) : preview(p, calendar: calendar)).font(F.mono(11))
                    .foregroundStyle(p.date == nil && !reminder ? C.warn : C.text2).lineLimit(1)
            } else {
                Text(added ? "Added" : "Return adds it to your calendar").font(F.mono(11)).foregroundStyle(added ? C.ok : C.muted).lineLimit(1)
            }
        }
        .fixedSize(horizontal: false, vertical: true)
    }

    private func preview(_ p: QuickAdd.Parsed, calendar: EKCalendar?) -> String {
        guard let d = p.date else { return "Add a day or time" }
        let day = d.formatted(.dateTime.weekday(.abbreviated).day().month(.abbreviated))
        let time = p.hasTime ? clock(d) + "–" + clock(d + Double(p.minutes * 60)) : "All day"
        return ([p.title, day, time] + (calendar.map { [Planner.isOutlook($0) ? "Outlook" : $0.title] } ?? [])).joined(separator: " · ")
    }

    private func reminderPreview(_ p: QuickAdd.Parsed) -> String {
        let due = p.date.map { d in d.formatted(.dateTime.weekday(.abbreviated).day().month(.abbreviated)) + (p.hasTime ? " " + clock(d) : "") }
        return ([p.title, "Reminder"] + (due.map { [$0] } ?? [])).joined(separator: " · ")
    }

    /// Calendars often share a title ("Calendar"), so those get their account's name too.
    private func name(_ c: EKCalendar, among all: [EKCalendar]) -> String {
        all.filter { $0.title == c.title }.count > 1 ? "\(c.title) · \(c.source.title)" : c.title
    }

    /// "remind me to …" becomes an Apple Reminder (a day is optional); anything else an event.
    private func add(_ p: QuickAdd.Parsed, to calendar: EKCalendar?, reminder: Bool) {
        guard !p.title.isEmpty, reminder || p.date != nil else { return }
        Task {
            if reminder {
                if !planner.reminderAccess { await planner.requestAccess() }
                guard planner.reminderAccess else { return }
                planner.addTask(p.title, due: p.date, hasTime: p.hasTime)
            } else if let date = p.date {
                if !planner.calendarAccess { await planner.requestAccess() }
                guard planner.calendarAccess else { return }
                // Asked just now: the calendar wasn't known when Return was pressed.
                let cal = calendar ?? planner.quickAddCalendar(id: calendarID)
                guard planner.addQuickEvent(p.title, start: date, minutes: p.minutes, allDay: !p.hasTime, calendar: cal) else { return }
            }
            text = ""
            added = true
            try? await Task.sleep(for: .seconds(2))
            added = false
        }
    }
}

struct QuickNoteTile: View {
    @State private var note = ""
    var body: some View {
        Tile {
            TextField("Jot a note, press Return to save", text: $note)
                .deckField()
                .onSubmit { NoteFiles.appendToInbox(note); note = "" }
                .help("Saves to your Inbox note in Notes")
        }
        .fixedSize(horizontal: false, vertical: true)
    }
}

struct ClipboardTile: View {
    var limit = 3
    @ObservedObject private var clipboard = Clipboard.shared
    @Environment(\.openWindow) private var openWindow

    var body: some View {
        let shown = Array(clipboard.items.prefix(limit))
        Tile {
            HStack {
                TileLabel(text: "Copied lately")
                Spacer()
                if clipboard.items.count > limit {
                    // Everything else lives in its own window, so the panel stays short.
                    Button("Show all \(clipboard.items.count)") { NSApp.activate(ignoringOtherApps: true); openWindow(id: "clipboard") }
                        .buttonStyle(.plain).font(F.label).foregroundStyle(C.text2)
                        .help("Open everything you copied lately in its own window")
                }
                if !shown.isEmpty { Button("Clear") { clipboard.clear() }.buttonStyle(.pill).help("Forget everything copied") }
            }
            if shown.isEmpty {
                Text(clipboard.on ? "Things you copy show up here for a day." : "Clipboard history is off. Turn it on in Settings.").font(F.label).foregroundStyle(C.text2)
            }
            list(shown)
        }
        .fixedSize(horizontal: false, vertical: true)
    }

    private func list(_ shown: [Clipboard.Item]) -> some View {
        VStack(spacing: 0) {
            ForEach(Array(shown.enumerated()), id: \.element.id) { i, item in
                Button { clipboard.copy(item) } label: {
                    Row(divider: i < shown.count - 1) {
                        Text(clock(item.date)).font(F.mono(11)).foregroundStyle(C.muted)
                        if let data = item.image, let img = NSImage(data: data) {
                            Image(nsImage: img).resizable().scaledToFill().frame(width: 28, height: 28)
                                .clipShape(RoundedRectangle(cornerRadius: 4))
                            Text("Picture").font(F.label).foregroundStyle(C.text2)
                        } else {
                            Text(item.text?.trimmingCharacters(in: .whitespacesAndNewlines) ?? "").font(F.label).lineLimit(1)
                        }
                        Spacer()
                    }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .help("Click to copy again")
            }
        }
    }
}
