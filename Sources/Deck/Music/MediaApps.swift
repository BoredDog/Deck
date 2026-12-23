import AppKit
import ApplicationServices

/// Per-app controls in the list of apps making sound: play/pause where macOS allows it, and Show, which brings the app
/// forward and, in a browser, switches to the tab that's playing.
@MainActor enum MediaApps {
    static let browsers: Set<String> = ["org.mozilla.firefox", "com.google.Chrome", "com.apple.Safari"]
    private static let players: Set<String> = ["com.spotify.client", "com.apple.Music"]

    /// MediaRemote reaches only the app macOS treats as now playing; Spotify and Music also take AppleScript.
    static func canPlayPause(_ id: String) -> Bool { NowPlaying.shared.bundleID == id || players.contains(id) }

    static func playPause(_ id: String) {
        if NowPlaying.shared.bundleID == id { return NowPlaying.shared.playPause() }
        guard players.contains(id) else { return }
        Task.detached { _ = NowPlaying.script("tell application id \"\(id)\" to playpause") }
    }

    static func show(_ id: String) {
        guard let app = NSRunningApplication.runningApplications(withBundleIdentifier: id).first else { return }
        guard browsers.contains(id) else { app.activate(); return }
        let title = NowPlaying.shared.bundleID == id ? NowPlaying.shared.title : nil
        let pid = app.processIdentifier
        Task {
            // By title through AppleScript first (sees every window, on any desktop), then the tab bar through Accessibility.
            // Firefox has no AppleScript for tabs.
            var script = title != nil && id != "org.mozilla.firefox"
            if script { script = await Permission.explain(.automation) }
            await Task.detached {
                if script, let title, scriptTab(id, title: title) { return }
                if AXIsProcessTrusted() { _ = axTab(pid: pid, title: title) }
            }.value
            app.activate()
        }
    }

    // MARK: AppleScript (Chrome, Safari): the tab whose title holds the playing title

    nonisolated static func scriptTab(_ id: String, title: String) -> Bool {
        let t = quoted(String(title.prefix(60)))
        let body = id == "com.apple.Safari"
            ? "if name of t contains \(t) then\n set current tab of w to t\n set index of w to 1\n return \"ok\"\n end if"
            : "set i to i + 1\n if title of t contains \(t) then\n set active tab index of w to i\n set index of w to 1\n return \"ok\"\n end if"
        let source = """
        tell application id "\(id)"
            repeat with w in windows
                set i to 0
                repeat with t in tabs of w
                    \(body)
                end repeat
            end repeat
        end tell
        """
        return NowPlaying.script(source) == "ok"
    }

    /// An AppleScript string literal: backslashes and quotes escaped, so a page title can't end it early.
    nonisolated static func quoted(_ s: String) -> String {
        "\"" + s.replacingOccurrences(of: "\\", with: "\\\\").replacingOccurrences(of: "\"", with: "\\\"") + "\""
    }

    // MARK: Accessibility (any browser): the tab bar's tabs

    /// Presses the tab that matches `title`, else the first one marked as playing sound ("Audio playing" in Chrome,
    /// "Playing" in Firefox, a Mute button in Safari and Firefox), and raises its window.
    nonisolated static func axTab(pid: pid_t, title: String?) -> Bool {
        let app = AXUIElementCreateApplication(pid)
        var tabs: [(tab: AXUIElement, window: AXUIElement, text: String)] = []
        for w in elements(app, kAXWindowsAttribute) {
            collectTabs(w, window: w, depth: 0, into: &tabs)
        }
        let match = title.flatMap { t in tabs.first { $0.text.localizedCaseInsensitiveContains(String(t.prefix(60))) } }
            ?? tabs.first { playing($0.text) }
        guard let match else { return false }
        AXUIElementPerformAction(match.tab, kAXPressAction as CFString)
        AXUIElementPerformAction(match.window, kAXRaiseAction as CFString)
        return true
    }

    /// What marks a tab as making sound, in the words each browser uses (lowercased).
    nonisolated static func playing(_ text: String) -> Bool {
        let t = text.lowercased()
        return t.contains("playing") || t.contains("mute tab") || t.contains("mute this tab")
    }

    /// Tabs are radio buttons in the window's chrome; web pages are never searched (they're big and hold no tabs).
    nonisolated private static func collectTabs(_ e: AXUIElement, window: AXUIElement, depth: Int,
                                                into tabs: inout [(tab: AXUIElement, window: AXUIElement, text: String)]) {
        guard depth < 12, tabs.count < 2000 else { return }
        let role = string(e, kAXRoleAttribute)
        if role == "AXWebArea" { return }
        if role == kAXRadioButtonRole || string(e, kAXSubroleAttribute) == "AXTabButton" {
            tabs.append((e, window, text(e, depth: 2)))
            return
        }
        for c in elements(e, kAXChildrenAttribute) { collectTabs(c, window: window, depth: depth + 1, into: &tabs) }
    }

    /// The element's title, description and value, and those of its children (a tab's "Playing" label or Mute button).
    nonisolated private static func text(_ e: AXUIElement, depth: Int) -> String {
        var parts = [kAXTitleAttribute, kAXDescriptionAttribute, kAXValueAttribute, kAXHelpAttribute].compactMap { string(e, $0) }
        if depth > 0 { parts += elements(e, kAXChildrenAttribute).map { text($0, depth: depth - 1) } }
        return parts.joined(separator: " ")
    }

    nonisolated private static func string(_ e: AXUIElement, _ attr: String) -> String? {
        var v: CFTypeRef?
        guard AXUIElementCopyAttributeValue(e, attr as CFString, &v) == .success else { return nil }
        return v as? String
    }

    nonisolated private static func elements(_ e: AXUIElement, _ attr: String) -> [AXUIElement] {
        var v: CFTypeRef?
        guard AXUIElementCopyAttributeValue(e, attr as CFString, &v) == .success else { return [] }
        return v as? [AXUIElement] ?? []
    }
}
