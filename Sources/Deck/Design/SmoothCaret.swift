import AppKit
import QuartzCore

/// A caret that glides to its new place instead of jumping (select all + Delete slides it back to the start),
/// drawn as a layer over a text view whose own caret is made clear. Blinks like the system one, holds still while
/// moving, and doesn't slide when Reduce Motion is on.
@MainActor
final class SmoothCaret {
    private weak var view: NSView?
    private let rect: () -> CGRect?   // the caret's place in `view`, nil to hide
    private let focused: () -> Bool
    private let bar = CALayer()
    private var blink: Timer?
    private var placed = false

    private init(_ view: NSView, color: NSColor, rect: @escaping () -> CGRect?, focused: @escaping () -> Bool) {
        (self.view, self.rect, self.focused) = (view, rect, focused)
        view.wantsLayer = true
        bar.backgroundColor = color.cgColor
        bar.cornerRadius = 1
        bar.opacity = 0
        bar.zPosition = 100
        view.layer?.addSublayer(bar)
        blink = Timer.scheduledTimer(withTimeInterval: 0.53, repeats: true) { [weak self] _ in
            MainActor.assumeIsolated { self?.tick() }
        }
    }

    /// Moves to the current caret place: slides if it was already showing, appears in place otherwise.
    func move() {
        guard let view, focused(), let r = rect() else { return hide() }
        CATransaction.begin()
        CATransaction.setDisableActions(!placed || NSWorkspace.shared.accessibilityDisplayShouldReduceMotion)
        CATransaction.setAnimationDuration(0.12)
        CATransaction.setAnimationTimingFunction(CAMediaTimingFunction(name: .easeOut))
        bar.frame = view.convertToLayer(CGRect(x: r.minX.rounded(), y: r.minY, width: 2, height: max(r.height, 14)))
        CATransaction.commit()
        show(true)
        placed = true
        blink?.fireDate = .now + 0.6   // stays lit while moving, like the system caret
    }

    private func tick() {
        guard view != nil else { blink?.invalidate(); return }
        guard view?.window?.isKeyWindow == true, focused(), rect() != nil else { return hide() }
        show(bar.opacity < 0.5)
    }

    private func show(_ on: Bool) {
        CATransaction.begin()
        CATransaction.setAnimationDuration(0.15)
        bar.opacity = on ? 1 : 0
        CATransaction.commit()
    }

    private func hide() {
        placed = false
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        bar.opacity = 0
        CATransaction.commit()
    }

    // MARK: attaching

    private static var carets: [ObjectIdentifier: SmoothCaret] = [:]

    /// For a text view with its own layout (the note editor): call `move()` on the returned caret when its selection changes.
    @discardableResult
    static func attach(_ view: NSView, color: NSColor, rect: @escaping () -> CGRect?, focused: @escaping () -> Bool) -> SmoothCaret {
        if let c = carets[ObjectIdentifier(view)], c.view === view { return c }
        carets = carets.filter { $0.value.view != nil }   // drop carets whose views are gone
        let c = SmoothCaret(view, color: color, rect: rect, focused: focused)
        carets[ObjectIdentifier(view)] = c
        return c
    }

    /// Every NSTextView in Deck, the field editor behind every text field included. Once, at launch.
    static func installForTextViews() {
        NotificationCenter.default.addObserver(forName: NSTextView.didChangeSelectionNotification, object: nil, queue: .main) { n in
            MainActor.assumeIsolated {
                guard let tv = n.object as? NSTextView, tv.isEditable else { return }
                if carets[ObjectIdentifier(tv)]?.view !== tv {
                    let color = tv.insertionPointColor
                    tv.insertionPointColor = .clear
                    attach(tv, color: color ?? .textColor, rect: { [weak tv] in tv.flatMap(caretRect) },
                           focused: { [weak tv] in tv.map { $0.window?.firstResponder === $0 } ?? false })
                }
                carets[ObjectIdentifier(tv)]?.move()
            }
        }
    }

    /// The caret at the selection's end (where it slides from after select all), in the text view's coordinates.
    private static func caretRect(_ tv: NSTextView) -> CGRect? {
        guard let window = tv.window, let sel = tv.selectedRanges.last?.rangeValue else { return nil }
        let screen = tv.firstRect(forCharacterRange: NSRange(location: sel.upperBound, length: 0), actualRange: nil)
        guard screen != .zero else { return nil }
        let r = tv.convert(window.convertFromScreen(screen), from: nil)
        let font = tv.font ?? .systemFont(ofSize: NSFont.systemFontSize)
        // An empty field gives a zero-height rect: use the font's line height there.
        return r.height > 1 ? r : CGRect(x: r.minX, y: r.minY, width: 0, height: font.ascender - font.descender)
    }
}
