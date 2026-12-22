import SwiftUI

// Nothing-style pieces, shared with the phone app's look: monochrome, dot-matrix numbers, small spaced capitals.
// Piloted in the quick panel and the Phone and Fans tiles.

/// The faint dot grid behind a header, as on the phone: 1 pt dots every 12 pt.
struct DotGrid: View {
    var color = Color.white.opacity(0.09)
    var body: some View {
        Canvas { ctx, size in
            let step: CGFloat = 12, r: CGFloat = 1
            var y = step / 2
            while y < size.height {
                var x = step / 2
                while x < size.width {
                    ctx.fill(Path(ellipseIn: CGRect(x: x - r, y: y - r, width: 2 * r, height: 2 * r)), with: .color(color))
                    x += step
                }
                y += step
            }
        }
        .accessibilityHidden(true)
    }
}

/// Small UPPERCASE mono label with letter spacing.
struct CapsLabel: View {
    let text: String
    var color = C.text2
    var body: some View { Text(text.uppercased()).font(F.mono(10)).tracking(1).foregroundStyle(color).lineLimit(1) }
}

/// A square toggle button, like a quick setting: icon and one word; on is inverted (white fill, black icon).
struct QuickButton: View {
    let icon: String
    let title: String
    var on = false
    var enabled = true
    let action: () -> Void
    @State private var hover = false

    var body: some View {
        Button(action: action) {
            VStack(alignment: .leading, spacing: 0) {
                Image(systemName: icon).font(.system(size: 16, weight: .medium)).frame(height: 20)
                Spacer(minLength: 8)
                Text(title.uppercased()).font(F.mono(10)).tracking(1).lineLimit(1).minimumScaleFactor(0.8)
            }
            .frame(maxWidth: .infinity, minHeight: 56, alignment: .leading)
            .padding(12)
            .foregroundStyle(on ? Color.black : C.text)
            .background(RoundedRectangle(cornerRadius: 12).fill(on ? C.text : C.tile))
            .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(on ? C.text : hover && enabled ? C.borderHover : C.border, lineWidth: 1))
            .contentShape(RoundedRectangle(cornerRadius: 12))
        }
        .buttonStyle(.plain)
        .disabled(!enabled)
        .opacity(enabled ? 1 : 0.35)
        .onHover { hover = $0 }
        .accessibilityLabel(title)
        .accessibilityAddTraits(on ? .isSelected : [])
    }
}
