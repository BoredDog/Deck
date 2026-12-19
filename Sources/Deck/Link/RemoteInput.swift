import AppKit
import CoreGraphics

/// The phone as a remote: pointer, clicks, scrolling, typing and slide keys, posted as system input events.
/// macOS drops these silently unless Deck has Accessibility (Settings → Phone says so).
enum RemoteInput {
    struct Key: Equatable { let code: CGKeyCode, flags: CGEventFlags }

    /// Named keys the phone may send.
    static let keys: [String: CGKeyCode] = [
        "return": 36, "tab": 48, "space": 49, "backspace": 51, "escape": 53,
        "left": 123, "right": 124, "down": 125, "up": 126, "delete": 117, "home": 115, "end": 119,
        // shortcut: US-layout key positions, so ⌘ plus a letter can be a real shortcut; other layouts may differ.
        "a": 0, "s": 1, "d": 2, "f": 3, "h": 4, "g": 5, "z": 6, "x": 7, "c": 8, "v": 9, "b": 11, "q": 12, "w": 13,
        "e": 14, "r": 15, "y": 16, "t": 17, "1": 18, "2": 19, "3": 20, "4": 21, "6": 22, "5": 23, "=": 24, "9": 25,
        "7": 26, "-": 27, "8": 28, "0": 29, "]": 30, "o": 31, "u": 32, "[": 33, "i": 34, "p": 35, "l": 37, "j": 38,
        "'": 39, "k": 40, ";": 41, "\\": 42, ",": 43, "/": 44, "n": 45, "m": 46, ".": 47, "`": 50,
    ]
    static let modifiers: [String: CGEventFlags] = ["cmd": .maskCommand, "ctrl": .maskControl, "alt": .maskAlternate, "shift": .maskShift]

    /// A named key with held modifiers; a capital letter adds Shift. Nil for anything not in `keys`.
    static func shortcut(_ name: String, mods: [String]) -> Key? {
        guard let code = keys[name] ?? keys[name.lowercased()] else { return nil }
        var flags = CGEventFlags(mods.compactMap { modifiers[$0] })
        if name.count == 1, name != name.lowercased() { flags.insert(.maskShift) }
        return Key(code: code, flags: flags)
    }

    /// `next`, `previous`, `start` or `end` for the app in front: arrows to move, its own play shortcut to start, Esc to end.
    static func slideKey(_ action: String, app bundleID: String?) -> Key? {
        switch action {
        case "next": return Key(code: 124, flags: [])
        case "previous": return Key(code: 123, flags: [])
        case "end": return Key(code: 53, flags: [])
        case "start":
            switch bundleID {
            case "com.apple.iWork.Keynote": return Key(code: 35, flags: [.maskAlternate, .maskCommand])        // ⌥⌘P
            case "com.microsoft.Powerpoint": return Key(code: 36, flags: [.maskShift, .maskCommand])           // ⇧⌘↩
            default: return Key(code: 36, flags: [.maskCommand])                                               // ⌘↩, Google Slides
            }
        default: return nil
        }
    }

    /// `p` moved by (dx, dy), kept inside `screens` (global display coordinates, top-left origin).
    static func moved(_ p: CGPoint, dx: Double, dy: Double, screens: [CGRect]) -> CGPoint {
        let to = CGPoint(x: p.x + dx, y: p.y + dy)
        guard !screens.isEmpty, !screens.contains(where: { $0.contains(to) }) else { return to }
        // Off every screen: stop at the edge of the screen it was on.
        let r = screens.first { $0.contains(p) } ?? screens[0]
        return CGPoint(x: min(max(to.x, r.minX), r.maxX - 1), y: min(max(to.y, r.minY), r.maxY - 1))
    }

    // MARK: posting

    private static let source = CGEventSource(stateID: .hidSystemState)
    private static var lastClick = (at: Date.distantPast, count: Int64(0))

    private static var pointer: CGPoint { CGEvent(source: nil)?.location ?? .zero }

    private static var screens: [CGRect] {
        var ids = [CGDirectDisplayID](repeating: 0, count: 16)
        var n: UInt32 = 0
        guard CGGetActiveDisplayList(16, &ids, &n) == .success else { return [] }
        return ids.prefix(Int(n)).map { CGDisplayBounds($0) }
    }

    static func move(dx: Double, dy: Double) {
        let to = moved(pointer, dx: dx, dy: dy, screens: screens)
        CGEvent(mouseEventSource: source, mouseType: .mouseMoved, mouseCursorPosition: to, mouseButton: .left)?.post(tap: .cghidEventTap)
    }

    /// A second click within 0.4 s counts as a double-click, as on a trackpad.
    static func click(right: Bool = false) {
        let at = pointer
        let now = Date()
        let count: Int64 = !right && now.timeIntervalSince(lastClick.at) < 0.4 ? min(lastClick.count + 1, 3) : 1
        lastClick = right ? (.distantPast, 0) : (now, count)
        let (down, up, button): (CGEventType, CGEventType, CGMouseButton) = right ? (.rightMouseDown, .rightMouseUp, .right) : (.leftMouseDown, .leftMouseUp, .left)
        for type in [down, up] {
            let e = CGEvent(mouseEventSource: source, mouseType: type, mouseCursorPosition: at, mouseButton: button)
            e?.setIntegerValueField(.mouseEventClickState, value: count)
            e?.post(tap: .cghidEventTap)
        }
    }

    /// Finger movement in points: fingers up scrolls the page down, like a trackpad with natural scrolling.
    static func scroll(dx: Double, dy: Double) {
        CGEvent(scrollWheelEvent2Source: source, units: .pixel, wheelCount: 2, wheel1: Int32(dy.rounded()), wheel2: Int32(dx.rounded()), wheel3: 0)?
            .post(tap: .cghidEventTap)
    }

    static func press(_ key: Key) {
        for down in [true, false] {
            let e = CGEvent(keyboardEventSource: source, virtualKey: key.code, keyDown: down)
            e?.flags = key.flags
            e?.post(tap: .cghidEventTap)
        }
    }

    static func key(_ name: String, mods: [String] = []) {
        if let k = shortcut(name, mods: mods) { press(k) }
    }

    /// Any text, emoji included, sent as Unicode in pieces of up to 20 UTF-16 units (the most one event carries).
    static func type(_ text: String) {
        var units = Array(text.utf16)
        while !units.isEmpty {
            var n = min(20, units.count)
            if n < units.count, UTF16.isLeadSurrogate(units[n - 1]) { n -= 1 }   // never split a surrogate pair
            let piece = Array(units.prefix(n))
            units.removeFirst(n)
            for down in [true, false] {
                let e = CGEvent(keyboardEventSource: source, virtualKey: 0, keyDown: down)
                piece.withUnsafeBufferPointer { e?.keyboardSetUnicodeString(stringLength: $0.count, unicodeString: $0.baseAddress) }
                e?.post(tap: .cghidEventTap)
            }
        }
    }

    @MainActor static func slides(_ action: String) {
        let app = NSWorkspace.shared.frontmostApplication
        guard let k = slideKey(action, app: app?.bundleIdentifier) else { return }
        press(k)
        // Ending a full-screen show (End, or Next past the last slide) can leave another app in front: bring the
        // presenting app back if it lost the front within a second.
        guard action != "start", let app else { return }
        Task { @MainActor in
            try? await Task.sleep(for: .seconds(1))
            if NSWorkspace.shared.frontmostApplication != app { app.activate() }
        }
    }

    /// Asks for Accessibility after Deck's one-time note, and opens its page in System Settings.
    @MainActor static func askAccess() {
        Task { @MainActor in
            guard await Permission.explain(.remoteControl) else { return }
            _ = AXIsProcessTrustedWithOptions(["AXTrustedCheckOptionPrompt": true] as CFDictionary)
            NSWorkspace.shared.open(URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_Accessibility")!)
        }
    }
}
