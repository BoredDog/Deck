import AppKit
import SwiftUI
import Combine

/// What the live pill shows at rest. Only one at a time, picked by `pick`.
enum IslandActivity: Equatable {
    case call(PhoneCall)
    case focus(left: String, progress: Double, rest: Bool, paused: Bool)
    case live(IslandLive)
    case music(title: String, artist: String, playing: Bool = true)
    case download(name: String, progress: Double)
    case meeting(PlanEvent, minutes: Int)   // minutes until it starts; 0 once it has
    case idle

    /// A phone call → focus session → a phone live activity → music (playing or just paused) → a download running → a meeting within 10 minutes → idle.
    static func pick(call: PhoneCall? = nil, focus: (left: String, progress: Double, rest: Bool, paused: Bool)?, live: IslandLive? = nil,
                     music: (title: String?, artist: String?), musicPlaying: Bool = true,
                     downloads: [DownloadItem], next: PlanEvent?, now: Date) -> IslandActivity {
        if let call { return .call(call) }
        if let f = focus { return .focus(left: f.left, progress: f.progress, rest: f.rest, paused: f.paused) }
        if let live { return .live(live) }
        if let t = music.title { return .music(title: t, artist: music.artist ?? "", playing: musicPlaying) }
        if let d = downloads.first(where: { $0.status == "active" }) { return .download(name: d.name, progress: d.progress) }
        if let e = next, let m = meetingMinutes(e, now: now) { return .meeting(e, minutes: m) }
        return .idle
    }

    /// A ringing call keeps its Answer and Decline on screen, over any alert.
    var ringing: Bool { if case let .call(c) = self { c.phase == .ringing } else { false } }
    var isCall: Bool { if case .call = self { true } else { false } }

    /// Minutes until `e` starts when that's 10 or fewer (0 for the first 5 minutes after it started), else nil.
    static func meetingMinutes(_ e: PlanEvent, now: Date) -> Int? {
        let s = e.start.timeIntervalSince(now)
        guard s <= 600, s > -300, e.end > now else { return nil }
        return max(0, Int((s / 60).rounded(.up)))
    }
}

/// An ongoing phone notification (a food order, a ride, a timer) mirrored from the phone's `live.update`.
struct IslandLive: Equatable {
    var key: String
    var app: String
    var title: String
    var text = ""
    var progress: Double?   // 0...1 when the app shows a progress bar
}

/// A short-lived message that pops the pill open for a few seconds.
struct IslandAlert: Identifiable, Equatable {
    enum Kind: String { case text, phone, battery, received, focus, meeting, download }
    let id = UUID()
    var kind: Kind
    var title: String
    var body = ""
    var address: String?   // a text's sender, for Reply
    var app: String?       // the phone app it came from, for the card's header
    var replyKey: String?  // a text from a phone notification: Reply goes through that notification (notify.reply)
    var reveal: URL?       // a file that came in: Show reveals it in Finder

    /// Texts can be answered from the card.
    var canReply: Bool { kind == .text && (address != nil || replyKey != nil) }

    /// The card's header: the app, else where it came from.
    var source: String { app ?? ([.battery, .received, .phone].contains(kind) ? "Phone" : "Deck") }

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
    static let maxWaiting = 5
    /// 3 s for a short line, up to 5 s for a long one.
    static func seconds(_ a: IslandAlert) -> TimeInterval { 3 + min(2, Double(a.body.count) / 40) }
    private(set) var current: IslandAlert?
    private(set) var waiting: [IslandAlert] = []
    private(set) var until: Date?

    mutating func push(_ a: IslandAlert, now: Date) {
        guard current != nil else { (current, until) = (a, now + Self.seconds(a)); return }
        waiting.append(a)
        if waiting.count > Self.maxWaiting { waiting.removeFirst() }   // a burst keeps the newest
    }

    /// Once the current alert's time is up (or at once with `force`), shows the next one.
    mutating func advance(now: Date, force: Bool = false) {
        guard current != nil, force || now >= until ?? now else { return }
        current = waiting.isEmpty ? nil : waiting.removeFirst()
        until = current.map { now + Self.seconds($0) }
    }
}

enum IslandGeometry {
    static let pill: CGFloat = 20

    /// The gap above the pill that centres it in the menu bar strip.
    static func topGap(screen: CGRect, visible: CGRect) -> CGFloat {
        let bar = screen.maxY - visible.maxY
        return max(0, (bar > 0 ? bar : 24) - pill) / 2   // the menu bar hides itself: assume its usual height
    }

    /// The window for a pill of `size`: centred on the screen and reaching the very top edge, so the pointer pushed
    /// up against the edge is still on the pill; the pill sits `topGap` lower, centred in the bar. Cards hang down from there.
    static func frame(_ size: CGSize, screen: CGRect, visible: CGRect) -> CGRect {
        let h = size.height + topGap(screen: screen, visible: visible)
        return CGRect(x: (screen.midX - size.width / 2).rounded(), y: screen.maxY - h, width: size.width, height: h)
    }

    /// The window never changes size: it's big enough for any card, and SwiftUI springs the black shape inside it
    /// (like the Dynamic Island) so text and artwork can glide to their new places. Its clear parts let clicks through.
    static func window(screen: CGRect, visible: CGRect) -> CGRect {
        frame(CGSize(width: min(screen.width, 760), height: 230), screen: screen, visible: visible)
    }

    static let edge: CGFloat = 10, cardWidth: CGFloat = 360, cardPad: CGFloat = 14
    /// One other app making sound, under the opened music card.
    static let otherRow: CGFloat = 28
    /// An alert in the bar is at least this much wider than the pill it replaces, so it's plain to see that something
    /// came in (like the Dynamic Island), and at most `inlineMax` wide.
    static let grow: CGFloat = 40, inlineMax: CGFloat = 440

    /// The width of an alert in the bar: its one line ("icon Sender: message", `text` wide) plus the edges, at least
    /// `grow` wider than the current pill, at most `inlineMax` and the free menu bar space (`room`); the message is cut
    /// short to fit. Nil when the bar has no room to grow: it then hangs below.
    static func inlineWidth(text: CGFloat, activity: IslandActivity, room: CGFloat) -> CGFloat? {
        let least = size(activity: activity, alert: nil, expanded: false).width + grow
        guard room >= least else { return nil }
        return min(max(ceil(text) + 2 * edge, least), room, inlineMax)
    }

    /// An opened alert's card, fitted to its text like a macOS notification: header, sender, up to 4 lines, Reply.
    static func cardHeight(bodyHeight: CGFloat, reply: Bool) -> CGFloat {
        (2 * cardPad + 14 + 8 + 17 + (bodyHeight > 0 ? 2 + bodyHeight : 0) + (reply ? 10 + 26 : 0)).rounded(.up)
    }

    /// Collapsed pills stay ≤ 200 pt so long app menus keep their room. An alert sits in the bar `inline` wide
    /// (see `inlineWidth`) or, with no room in the bar, hangs below it.
    static func size(activity: IslandActivity, alert: IslandAlert?, expanded: Bool, inline: CGFloat? = nil, card: CGFloat? = nil, rows: Int = 0) -> CGSize {
        if activity.ringing { return CGSize(width: 320, height: 44) }
        if expanded {
            if alert != nil { return CGSize(width: cardWidth, height: card ?? 84) }
            if case .music = activity { return CGSize(width: 360, height: 168 + (rows > 0 ? 10 + CGFloat(rows) * otherRow : 0)) }
            if case .live = activity { return CGSize(width: 360, height: 96) }
            if case .call = activity { return CGSize(width: 340, height: 96) }
            return CGSize(width: 380, height: 132)
        }
        if alert != nil {
            guard let inline else { return CGSize(width: 340, height: 44) }
            return CGSize(width: inline, height: pill)
        }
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
    @Published private(set) var topGap: CGFloat = 2
    /// Width of an in-bar alert ("icon Sender: message"); nil = no room in the bar, so it hangs below.
    @Published private(set) var inline: CGFloat?
    @Published private(set) var card: CGFloat?
    /// Opened on music: the other apps making sound (at most 3), each a row under the controls.
    @Published private(set) var others: [Equalizer.App] = []
    private var othersTask: Task<Void, Never>?
    /// Where the black shape is (or is heading), in screen points, top strip included: what hovering is checked against.
    private var shapeRect = CGRect.zero

    private var lives: [IslandLive] = []   // newest last
    private var pausedAt: Date?
    private var pausedTask: Task<Void, Never>?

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
        Publishers.Merge5(FocusTimer.shared.objectWillChange, NowPlaying.shared.objectWillChange,
                          Downloads.shared.objectWillChange, planner.objectWillChange, Calls.shared.objectWillChange)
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
        [alertTask, hoverTask, pausedTask].forEach { $0?.cancel() }
        lives = []
        panel?.orderOut(nil)
        panel = nil
        (queue, alert, expanded, shown, activity) = (AlertQueue(), nil, false, false, .idle)
    }

    private func update() {
        let f = FocusTimer.shared, m = NowPlaying.shared
        // Paused music keeps its pill (with a play button) for 10 minutes, then the pill goes back to the dot.
        if m.isPlaying || m.title == nil { pausedAt = nil; pausedTask?.cancel() } else if pausedAt == nil {
            pausedAt = .now
            pausedTask = Task { try? await Task.sleep(for: .seconds(601)); if !Task.isCancelled { update() } }
        }
        let keepPaused = pausedAt.map { Date.now.timeIntervalSince($0) < 600 } ?? false
        let a = IslandActivity.pick(call: Calls.shared.call, focus: f.running ? (f.remainingText, f.progress, f.phase == .rest, f.paused) : nil,
                                    live: lives.last, music: (m.isPlaying || keepPaused ? m.title : nil, m.artist),
                                    musicPlaying: m.isPlaying, downloads: Downloads.shared.items,
                                    next: Planner.shared.nextEvent, now: .now)
        // An open card stays put when its activity ends (e.g. pausing the music from it) until the pointer leaves;
        // a call's card closes when the call ends, as its buttons mean nothing then.
        let callEnded = activity.isCall && !a.isCall
        guard a != activity, callEnded || !(expanded && a == .idle) else { return }
        if callEnded { expanded = false }
        activity = a
        layout()
    }

    // MARK: live activities (from the phone)

    func live(_ l: IslandLive) {
        lives.removeAll { $0.key == l.key }
        lives.append(l)
        if panel != nil { update() }
    }

    func endLive(key: String) {
        lives.removeAll { $0.key == key }
        if panel != nil { update() }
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
        if alert != queue.current { alert = queue.current; measureInline(); layout() }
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

    /// Opens only after the pointer rests on the pill for a moment; closes only once it is well clear of the card,
    /// so passing over the menu bar or brushing the card's edge doesn't make it jump.
    func hover(_ inside: Bool) {
        hoverTask?.cancel()
        if !inside, panel?.allowKey == true { return }   // typing a reply: stay open until it's sent or Escape
        hoverTask = Task {
            try? await Task.sleep(for: .milliseconds(inside ? 350 : 400))
            guard !Task.isCancelled, panel != nil else { return }
            if inside {
                if shapeRect.insetBy(dx: -2, dy: -2).contains(NSEvent.mouseLocation) { expand() }   // the top edge counts
                return
            }
            while shapeRect.insetBy(dx: -16, dy: -16).contains(NSEvent.mouseLocation) {
                try? await Task.sleep(for: .milliseconds(150))
                if Task.isCancelled { return }
            }
            collapse()
        }
    }

    func expand() {
        hoverTask?.cancel()
        guard !expanded, alert != nil || activity != .idle else { return }
        expanded = true
        if case .music = activity {
            othersTask = Task {
                while !Task.isCancelled {
                    Equalizer.shared.refreshApps()
                    let o = Array(Equalizer.shared.apps.filter { $0.id != NowPlaying.shared.bundleID }.prefix(3))
                    if o != others { others = o; layout() }
                    try? await Task.sleep(for: .seconds(3))
                }
            }
        }
        layout()
    }

    func collapse() {
        hoverTask?.cancel()
        guard expanded else { return }
        expanded = false
        othersTask?.cancel()
        others = []
        if let p = panel, p.allowKey { p.allowKey = false; p.resignKey() }
        if alert != nil { queue.advance(now: .now, force: true); showQueue() }   // an alert you opened is done
        update()
        layout()
    }

    /// The panel takes the keyboard only while a reply is being typed.
    func startReply() { panel?.allowKey = true; panel?.makeKey() }

    func sendReply(_ text: String) {
        if let k = alert?.replyKey { Companion.shared.replyText(key: k, to: alert?.title ?? "", text) }
        else if let to = alert?.address { Companion.shared.reply(to: to, text) }
        collapse()
    }

    // MARK: window

    private func layout() {
        guard let p = panel, let screen = NSScreen.screens.first else { return }   // the first screen has the menu bar
        let hideIdle = d.string(forKey: Self.idleKey) == "hide"
        let show = activity.ringing || !(fullScreen && !d.bool(forKey: Self.fullScreenKey)) && !(activity == .idle && alert == nil && !expanded && hideIdle)
        if shown != show { shown = show }
        let gap = IslandGeometry.topGap(screen: screen.frame, visible: screen.visibleFrame)
        if topGap != gap { topGap = gap }
        guard show else { p.orderOut(nil); return }
        shapeRect = IslandGeometry.frame(IslandGeometry.size(activity: activity, alert: alert, expanded: expanded, inline: inline, card: card, rows: others.count),
                                         screen: screen.frame, visible: screen.visibleFrame)
        let host = IslandGeometry.window(screen: screen.frame, visible: screen.visibleFrame)
        if p.frame != host { p.setFrame(host, display: true) }
        if !p.isVisible { p.orderFrontRegardless() }
    }

    /// Fits "icon Sender: message" into the free menu bar space around the centre: between the frontmost app's menus
    /// (known only with Accessibility access; otherwise about 38% of the screen is assumed) and the leftmost status icon.
    private func measureInline() {
        guard let a = alert, let screen = NSScreen.screens.first else { inline = nil; card = nil; return }
        let small = NSFont(name: "Inter", size: 12) ?? .systemFont(ofSize: 12)
        let line = ceil(small.ascender - small.descender + small.leading)
        let text = a.body.isEmpty ? 0 : ceil((a.body as NSString).boundingRect(
            with: CGSize(width: IslandGeometry.cardWidth - 2 * IslandGeometry.cardPad, height: .greatestFiniteMagnitude),
            options: .usesLineFragmentOrigin, attributes: [.font: small]).height)
        card = IslandGeometry.cardHeight(bodyHeight: min(text, 4 * line), reply: a.canReply || a.reveal != nil)
        let mid = screen.frame.midX
        var left = screen.frame.minX + screen.frame.width * 0.38, right = screen.frame.maxX
        if let pid = NSWorkspace.shared.frontmostApplication?.processIdentifier, AXIsProcessTrusted(),
           let end = Self.menusEnd(pid: pid) { left = end }
        let mine = panel?.windowNumber ?? -1
        if let list = CGWindowListCopyWindowInfo([.optionOnScreenOnly], kCGNullWindowID) as? [[String: Any]] {
            for w in list where w[kCGWindowLayer as String] as? Int == Int(CGWindowLevelForKey(.statusWindow))
                && w[kCGWindowNumber as String] as? Int != mine {
                guard let b = w[kCGWindowBounds as String] as? NSDictionary, let r = CGRect(dictionaryRepresentation: b),
                      r.minY < 2, r.minX > mid, r.width < 400 else { continue }
                right = min(right, r.minX)
            }
        }
        let font = NSFont(name: "Inter", size: 12) ?? .systemFont(ofSize: 12)
        func width(_ t: String, _ f: NSFont) -> CGFloat { ceil((t as NSString).size(withAttributes: [.font: f]).width) }
        let bold = NSFontManager.shared.convert(font, toHaveTrait: .boldFontMask)
        // The icon and its gap, the sender, then ": " and the message (as AlertMorph draws them).
        let line1 = 18 + width(a.title, bold) + (a.body.isEmpty ? 0 : width(":", bold) + 4 + width(a.body, font))
        inline = IslandGeometry.inlineWidth(text: line1, activity: activity, room: 2 * (min(mid - left, right - mid) - 8))
    }

    /// Right edge of the app's last menu title, from Accessibility.
    private static func menusEnd(pid: pid_t) -> CGFloat? {
        var bar: CFTypeRef?, kids: CFTypeRef?
        guard AXUIElementCopyAttributeValue(AXUIElementCreateApplication(pid), kAXMenuBarAttribute as CFString, &bar) == .success,
              let bar, AXUIElementCopyAttributeValue(bar as! AXUIElement, kAXChildrenAttribute as CFString, &kids) == .success,
              let items = kids as? [AXUIElement] else { return nil }
        return items.compactMap { item -> CGFloat? in
            var pos: CFTypeRef?, size: CFTypeRef?
            guard AXUIElementCopyAttributeValue(item, kAXPositionAttribute as CFString, &pos) == .success,
                  AXUIElementCopyAttributeValue(item, kAXSizeAttribute as CFString, &size) == .success else { return nil }
            var p = CGPoint.zero, s = CGSize.zero
            AXValueGetValue(pos as! AXValue, .cgPoint, &p); AXValueGetValue(size as! AXValue, .cgSize, &s)
            return p.x + s.width
        }.max()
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
