import AppKit
import SwiftUI
import Combine

/// What the live pill shows at rest. Only one at a time, picked by `pick`.
enum IslandActivity: Equatable {
    case focus(left: String, progress: Double, rest: Bool, paused: Bool)
    case music(title: String, artist: String)
    case download(name: String, progress: Double)
    case meeting(PlanEvent, minutes: Int)   // minutes until it starts; 0 once it has
    case idle

    /// Focus session → music playing → a download running → a meeting within 10 minutes → idle.
    static func pick(focus: (left: String, progress: Double, rest: Bool, paused: Bool)?, music: (title: String?, artist: String?),
                     downloads: [DownloadItem], next: PlanEvent?, now: Date) -> IslandActivity {
        if let f = focus { return .focus(left: f.left, progress: f.progress, rest: f.rest, paused: f.paused) }
        if let t = music.title { return .music(title: t, artist: music.artist ?? "") }
        if let d = downloads.first(where: { $0.status == "active" }) { return .download(name: d.name, progress: d.progress) }
        if let e = next, let m = meetingMinutes(e, now: now) { return .meeting(e, minutes: m) }
        return .idle
    }

    /// Minutes until `e` starts when that's 10 or fewer (0 for the first 5 minutes after it started), else nil.
    static func meetingMinutes(_ e: PlanEvent, now: Date) -> Int? {
        let s = e.start.timeIntervalSince(now)
        guard s <= 600, s > -300, e.end > now else { return nil }
        return max(0, Int((s / 60).rounded(.up)))
    }
}

/// A short-lived message that pops the pill open for a few seconds.
struct IslandAlert: Identifiable, Equatable {
    enum Kind: String { case text, phone, battery, received, focus, meeting, download }
    let id = UUID()
    var kind: Kind
    var title: String
    var body = ""
    var address: String?   // a text's sender, for Reply

    /// The Settings switch that covers this kind.
    static func setting(_ k: Kind) -> String { k == .battery || k == .received ? "phone" : k.rawValue }

    /// During a focus session only texts and meetings get through.
    static func shows(_ k: Kind, enabled: Set<String>, focusing: Bool) -> Bool {
        enabled.contains(setting(k)) && (!focusing || k == .text || k == .meeting)
    }

    var symbol: String {
        switch kind {
        case .text: "message.fill"
        case .phone: "iphone"
        case .battery: "battery.25"
        case .received: "tray.and.arrow.down.fill"
        case .focus: "checkmark.circle.fill"
        case .meeting: "calendar"
        case .download: "arrow.down.circle.fill"
        }
    }
}

/// One alert on screen at a time; the rest wait their turn.
struct AlertQueue {
    static let seconds: TimeInterval = 3, maxWaiting = 5
    private(set) var current: IslandAlert?
    private(set) var waiting: [IslandAlert] = []
    private(set) var until: Date?

    mutating func push(_ a: IslandAlert, now: Date) {
        guard current != nil else { (current, until) = (a, now + Self.seconds); return }
        waiting.append(a)
        if waiting.count > Self.maxWaiting { waiting.removeFirst() }   // a burst keeps the newest
    }

    /// Once the current alert's time is up (or at once with `force`), shows the next one.
    mutating func advance(now: Date, force: Bool = false) {
        guard current != nil, force || now >= until ?? now else { return }
        current = waiting.isEmpty ? nil : waiting.removeFirst()
        until = current == nil ? nil : now + Self.seconds
    }
}

enum IslandGeometry {
    static let pill: CGFloat = 20

    /// The window for a pill of `size`: centred on the screen, the pill centred in the menu bar strip; bigger cards hang down from there.
    static func frame(_ size: CGSize, screen: CGRect, visible: CGRect) -> CGRect {
        let bar = screen.maxY - visible.maxY
        let height = bar > 0 ? bar : 24   // the menu bar hides itself: assume its usual height
        let top = screen.maxY - max(0, height - pill) / 2
        return CGRect(x: (screen.midX - size.width / 2).rounded(), y: top - size.height, width: size.width, height: size.height)
    }

    /// Collapsed pills stay ≤ 200 pt so long app menus keep their room.
    static func size(activity: IslandActivity, alert: IslandAlert?, expanded: Bool) -> CGSize {
        if expanded {
            if case .music = activity, alert == nil { return CGSize(width: 360, height: 168) }
            return CGSize(width: 380, height: alert?.kind == .text ? 160 : 132)
        }
        if alert != nil { return CGSize(width: 340, height: 44) }
        switch activity {
        case .idle: return CGSize(width: 28, height: pill)
        case .focus: return CGSize(width: 110, height: pill)
        default: return CGSize(width: 200, height: pill)
        }
    }
}

/// The live pill at the top centre of the screen, for Macs without a notch. Event-driven: it listens to the models'
/// changes and runs no timer of its own except one-shot delays (alert expiry, hover, window shrink).
@MainActor final class Island: ObservableObject {
    static let shared = Island()
    static let onKey = "islandOn", fullScreenKey = "islandFullScreen", idleKey = "islandIdle", alertsKey = "islandAlerts"
    static let allAlerts = "text,phone,meeting,focus,download"

    @Published private(set) var activity = IslandActivity.idle
    @Published private(set) var alert: IslandAlert?
    @Published private(set) var expanded = false
    /// False while hidden: the view then draws nothing, so its animations stop too.
    @Published private(set) var shown = false

    private var queue = AlertQueue()
    private var panel: IslandPanel?
    private var subs: Set<AnyCancellable> = []
    private var observers: [NSObjectProtocol] = []
    private var fullScreen = false
    private var alertTask, hoverTask: Task<Void, Never>?
    private var d: UserDefaults { .standard }

    private init() {}

    /// Turns the pill on or off and applies Settings. Called at launch and when Settings change.
    func apply() {
        guard d.object(forKey: Self.onKey) as? Bool ?? true else { stop(); return }
        if panel == nil { start() }
        var b: NSWindow.CollectionBehavior = [.canJoinAllSpaces, .stationary, .ignoresCycle]
        if d.bool(forKey: Self.fullScreenKey) { b.insert(.fullScreenAuxiliary) }
        panel?.collectionBehavior = b
        checkFullScreen()
    }

    private func start() {
        let p = IslandPanel()
        let host = NSHostingView(rootView: IslandView(island: self))
        host.sizingOptions = []   // the window's size is set here, never by SwiftUI
        p.contentView = host
        panel = p
        let planner = Planner.shared
        if planner.nextEvent == nil { Task { await planner.refresh() } }
        Publishers.Merge4(FocusTimer.shared.objectWillChange, NowPlaying.shared.objectWillChange,
                          Downloads.shared.objectWillChange, planner.objectWillChange)
            .debounce(for: .milliseconds(50), scheduler: RunLoop.main)   // fires before the change: read the models just after
            .sink { _ in Island.shared.update() }
            .store(in: &subs)
        let nc = NotificationCenter.default, ws = NSWorkspace.shared.notificationCenter
        observers = [nc.addObserver(forName: NSApplication.didChangeScreenParametersNotification, object: nil, queue: .main) { _ in
            MainActor.assumeIsolated { Island.shared.layout() }
        }] + [NSWorkspace.activeSpaceDidChangeNotification, NSWorkspace.didActivateApplicationNotification].map {
            ws.addObserver(forName: $0, object: nil, queue: .main) { _ in MainActor.assumeIsolated { Island.shared.checkFullScreen() } }
        }
        update()
    }

    private func stop() {
        subs = []
        for o in observers { NotificationCenter.default.removeObserver(o); NSWorkspace.shared.notificationCenter.removeObserver(o) }
        observers = []
        [alertTask, hoverTask].forEach { $0?.cancel() }
        panel?.orderOut(nil)
        panel = nil
        (queue, alert, expanded, shown, activity) = (AlertQueue(), nil, false, false, .idle)
    }

    private func update() {
        let f = FocusTimer.shared, m = NowPlaying.shared
        let a = IslandActivity.pick(focus: f.running ? (f.remainingText, f.progress, f.phase == .rest, f.paused) : nil,
                                    music: (m.isPlaying ? m.title : nil, m.artist), downloads: Downloads.shared.items,
                                    next: Planner.shared.nextEvent, now: .now)
        // An open card stays put when its activity ends (e.g. pausing the music from it) until the pointer leaves.
        guard a != activity, !(expanded && a == .idle) else { return }
        activity = a
        layout()
    }

    // MARK: alerts

    /// Deck's own announcements (Inbox.deliver): a meeting starting, a focus session done, a download finished.
    func logged(kind: String, text: String) {
        guard let k: IslandAlert.Kind = ["event": .meeting, "focus": .focus, "download": .download][kind] else { return }
        post(IslandAlert(kind: k, title: text))
    }

    func post(_ a: IslandAlert) {
        let enabled = Set((d.string(forKey: Self.alertsKey) ?? Self.allAlerts).split(separator: ",").map(String.init))
        guard panel != nil, IslandAlert.shows(a.kind, enabled: enabled, focusing: FocusTimer.shared.focusing) else { return }
        queue.push(a, now: .now)
        showQueue()
    }

    private func showQueue() {
        if alert != queue.current { alert = queue.current; layout() }
        alertTask?.cancel()
        guard let until = queue.until else { return }
        alertTask = Task {
            try? await Task.sleep(for: .seconds(max(0, until.timeIntervalSinceNow)))
            guard !Task.isCancelled, !expanded else { return }   // an opened alert waits for collapse()
            queue.advance(now: .now)
            showQueue()
        }
    }

    // MARK: hover, click, reply

    func hover(_ inside: Bool) {
        hoverTask?.cancel()
        if !inside, panel?.allowKey == true { return }   // typing a reply: stay open until it's sent or Escape
        hoverTask = Task {
            try? await Task.sleep(for: .milliseconds(inside ? 150 : 300))
            guard !Task.isCancelled else { return }
            inside ? expand() : collapse()
        }
    }

    func expand() {
        hoverTask?.cancel()
        guard !expanded, alert != nil || activity != .idle else { return }
        expanded = true
        layout()
    }

    func collapse() {
        hoverTask?.cancel()
        guard expanded else { return }
        expanded = false
        if let p = panel, p.allowKey { p.allowKey = false; p.resignKey() }
        if alert != nil { queue.advance(now: .now, force: true); showQueue() }   // an alert you opened is done
        update()
        layout()
    }

    /// The panel takes the keyboard only while a reply is being typed.
    func startReply() { panel?.allowKey = true; panel?.makeKey() }

    func sendReply(_ text: String) {
        if let to = alert?.address { Companion.shared.reply(to: to, text) }
        collapse()
    }

    // MARK: window

    private func layout() {
        guard let p = panel, let screen = NSScreen.screens.first else { return }   // the first screen has the menu bar
        let hideIdle = d.string(forKey: Self.idleKey) == "hide"
        let show = !(fullScreen && !d.bool(forKey: Self.fullScreenKey)) && !(activity == .idle && alert == nil && !expanded && hideIdle)
        if shown != show { shown = show }
        guard show else { p.orderOut(nil); return }
        let target = IslandGeometry.frame(IslandGeometry.size(activity: activity, alert: alert, expanded: expanded),
                                           screen: screen.frame, visible: screen.visibleFrame)
        // The window itself grows and shrinks (top edge and centre fixed) and the pill fills it: one smooth motion,
        // nothing to clip or re-centre. Appearing starts from the small pill.
        if !p.isVisible { p.setFrame(target, display: false); p.orderFrontRegardless(); return }
        NSAnimationContext.runAnimationGroup { ctx in
            ctx.duration = 0.34
            ctx.timingFunction = CAMediaTimingFunction(controlPoints: 0.22, 1.0, 0.36, 1.0)   // quick start, soft settle
            p.animator().setFrame(target, display: true)
        }
    }

    /// Full screen = the frontmost app has a normal window as big as the screen. Checked only when the space or app changes.
    private func checkFullScreen() {
        var full = false
        if !d.bool(forKey: Self.fullScreenKey), let pid = NSWorkspace.shared.frontmostApplication?.processIdentifier,
           let size = NSScreen.screens.first?.frame.size,
           let list = CGWindowListCopyWindowInfo([.optionOnScreenOnly, .excludeDesktopElements], kCGNullWindowID) as? [[String: Any]] {
            full = list.contains { w in
                guard w[kCGWindowOwnerPID as String] as? pid_t == pid, w[kCGWindowLayer as String] as? Int == 0,
                      let b = w[kCGWindowBounds as String] as? NSDictionary, let r = CGRect(dictionaryRepresentation: b) else { return false }
                return r.size == size
            }
        }
        fullScreen = full
        layout()
    }

    /// A join link for a meeting: the event's URL, else the first link in its location or notes (Teams, Zoom, Meet).
    nonisolated static func joinLink(url: URL?, texts: [String?]) -> URL? {
        if let url { return url }
        let text = texts.compactMap { $0 }.joined(separator: "\n")
        let detector = try? NSDataDetector(types: NSTextCheckingResult.CheckingType.link.rawValue)
        return detector?.matches(in: text, range: NSRange(text.startIndex..., in: text)).compactMap(\.url)
            .first { ["http", "https"].contains($0.scheme?.lowercased() ?? "") }
    }
}

/// Borderless, never activates Deck, above the menu bar on every space.
final class IslandPanel: NSPanel {
    var allowKey = false
    override var canBecomeKey: Bool { allowKey }
    override var canBecomeMain: Bool { false }
    /// It belongs in the menu bar strip; don't let AppKit move it below the bar.
    override func constrainFrameRect(_ frameRect: NSRect, to screen: NSScreen?) -> NSRect { frameRect }

    init() {
        super.init(contentRect: .zero, styleMask: [.borderless, .nonactivatingPanel], backing: .buffered, defer: true)
        isOpaque = false
        backgroundColor = .clear
        hasShadow = false
        // No isFloatingPanel: setting it resets the level to .floating, under the menu bar, and macOS then pushes the pill below it.
        level = NSWindow.Level(rawValue: Int(CGWindowLevelForKey(.mainMenuWindow)) + 1)
        hidesOnDeactivate = false
        isReleasedWhenClosed = false
        isMovable = false
        animationBehavior = .none
    }

    /// Clicking elsewhere while replying closes the card.
    override func resignKey() {
        super.resignKey()
        MainActor.assumeIsolated { Island.shared.collapse() }
    }
}
