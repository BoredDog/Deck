import SwiftUI
import AppKit

extension Color {
    init(hex: UInt32) {
        self.init(.sRGB,
                  red: Double((hex >> 16) & 0xff) / 255,
                  green: Double((hex >> 8) & 0xff) / 255,
                  blue: Double(hex & 0xff) / 255)
    }
}

/// Fixed palette from the design brief. Lime is only for progress and wins.
enum C {
    static let bg = Color(hex: 0x000000)
    static let tile = Color(hex: 0x0c0c0c)
    static let border = Color(hex: 0x262626)
    static let borderHover = Color(hex: 0x4a4a4a)
    static let line = Color(hex: 0x1f1f1f)
    static let text = Color(hex: 0xededed)
    static let text2 = Color(hex: 0x888888)
    static let muted = Color(hex: 0x5e5e5e)
    static let lime = Color(hex: 0xc6ff3d)
    static let onLime = Color(hex: 0x1a2400)
    static let ok = Color(hex: 0x3fb950)
    static let warn = Color(hex: 0xf5a623)
}

/// The switchable secondary accent. Only these five values change between themes.
struct Accent: Identifiable, Equatable {
    let id: String
    let surface, border, soft, accent, fill: Color

    static let all: [Accent] = [
        Accent(id: "Deep teal", surface: Color(hex: 0x071a1a), border: Color(hex: 0x12302f), soft: Color(hex: 0x7fb3ab), accent: Color(hex: 0x4fc9b8), fill: Color(hex: 0x0c2524)),
        Accent(id: "Midnight", surface: Color(hex: 0x0a1022), border: Color(hex: 0x18213d), soft: Color(hex: 0x8796c4), accent: Color(hex: 0x6f86d6), fill: Color(hex: 0x111a33)),
        Accent(id: "Moss", surface: Color(hex: 0x0f1309), border: Color(hex: 0x222b12), soft: Color(hex: 0x9aa874), accent: Color(hex: 0xa8c95a), fill: Color(hex: 0x171e0c)),
        Accent(id: "Graphite", surface: Color(hex: 0x151515), border: Color(hex: 0x2b2b2b), soft: Color(hex: 0xa3a3a3), accent: Color(hex: 0xd4d4d4), fill: Color(hex: 0x1e1e1e)),
        // Nothing's look with lime in place of its red: plain buttons are grey, lime only on what's on or selected.
        Accent(id: "Nothing", surface: Color(hex: 0x111111), border: Color(hex: 0x333333), soft: Color(hex: 0xd9d9d9), accent: Color(hex: 0xc6ff3d), fill: Color(hex: 0x1a1a1a)),
        Accent(id: "Plum", surface: Color(hex: 0x140e1c), border: Color(hex: 0x2a1e38), soft: Color(hex: 0xae9bc8), accent: Color(hex: 0xb08cf5), fill: Color(hex: 0x1d1428)),
    ]

    /// The default look. Not first in `all`: course colours are indexes into it.
    static let standardID = "Nothing"
    static func named(_ id: String) -> Accent { all.first { $0.id == id } ?? all.first { $0.id == standardID }! }
}

private struct AccentKey: EnvironmentKey { static let defaultValue = Accent.named(Accent.standardID) }
extension EnvironmentValues {
    var accent: Accent {
        get { self[AccentKey.self] }
        set { self[AccentKey.self] = newValue }
    }
}

/// Nothing-style type, as on the phone: Space Grotesk for text, Doto (round dot matrix) for big numbers and titles,
/// JetBrains Mono for small labels. All bundled in Deck.app/Contents/Resources/Fonts (ATSApplicationFontsPath);
/// `swift test` has none of them, so each falls back to Inter or the system font. Only weights 400 and 500.
enum F {
    private static let hasInter = NSFont(name: "Inter", size: 12) != nil
    private static let hasMono = NSFont(name: "JetBrains Mono", size: 12) != nil
    private static let hasDoto = NSFontManager.shared.availableFontFamilies.contains("Doto")
    private static let hasGrotesk = NSFontManager.shared.availableFontFamilies.contains("Space Grotesk")
    private static let rond = 0x524F_4E44, wght = 0x7767_6874   // 'ROND', 'wght' axis tags

    static func ui(_ size: CGFloat, medium: Bool = false) -> Font {
        if hasGrotesk { return variable("Space Grotesk", size, [wght: medium ? 500 : 400]) }
        let base: Font = hasInter ? .custom("Inter", size: size) : .system(size: size)
        return base.weight(medium ? .medium : .regular)
    }

    static func mono(_ size: CGFloat) -> Font {
        hasMono ? .custom("JetBrains Mono", size: size) : .system(size: size, design: .monospaced)
    }

    static let bigSize: CGFloat = 32
    static let label = ui(12)
    static let body = ui(13)

    /// Variable fonts default to an instance we don't want (Space Grotesk to Light), so the axes are set explicitly.
    private static func variable(_ family: String, _ size: CGFloat, _ axes: [Int: Double]) -> Font {
        let d = NSFontDescriptor(fontAttributes: [.family: family, .variation: axes])
        return NSFont(descriptor: d, size: size).map { Font($0 as CTFont) } ?? .system(size: size)
    }

    /// Doto, bold with round dots; the regular UI font, medium, without it.
    static func dot(_ size: CGFloat) -> Font { hasDoto ? variable("Doto", size, [rond: 100, wght: 800]) : ui(size, medium: true) }

    /// Digits and letters in Doto; symbols (%, °, –) in the text font, smaller: Doto's symbols blur at 3×5 dots.
    static func dotText(_ s: String, _ size: CGFloat) -> Text {
        var out = Text(verbatim: ""), run = "", dots = true
        func flush() { if !run.isEmpty { out = out + Text(verbatim: run).font(dots ? dot(size) : ui(size * 0.62, medium: true)) }; run = "" }
        for ch in s {
            let d = ch.isLetter || ch.isNumber || ch == " " || ch == "." || ch == ":"
            if d != dots { flush(); dots = d }
            run.append(ch)
        }
        flush()
        return out
    }
}
