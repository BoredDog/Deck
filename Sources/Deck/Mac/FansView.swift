import SwiftUI
import ServiceManagement

private let hot = Color(hex: 0xf85149)
private func heat(_ c: Double) -> Color { c < 70 ? C.ok : c <= 90 ? C.warn : hot }

/// Fans (with control through the helper) and every temperature sensor. Reads only while on screen.
struct FansTile: View {
    @ObservedObject private var f = Fans.shared
    @State private var helper = Blocker.helper.status
    @State private var dragging: [Int: Double] = [:]
    @State private var showRaw = false
    @State private var presetName = ""
    @Environment(\.accent) private var accent

    private enum Mode: String, CaseIterable { case auto = "Auto", custom = "Custom", sensor = "Sensor" }

    var body: some View {
        LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 8, alignment: .top), count: 2), spacing: 8) {
            fansCard.fixedSize(horizontal: false, vertical: true)   // its own height, not the taller sensors card's
            sensorsCard
        }
        .onAppear { f.start(); helper = Blocker.helper.status }
        .onDisappear { f.stop() }
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.didBecomeActiveNotification)) { _ in
            helper = Blocker.helper.status   // back from System Settings
        }
    }

    // MARK: fans

    private var fansCard: some View {
        Tile {
            TileLabel(text: "Fans")
            if !f.hasFans {
                Text("This Mac has no fan — it stays quiet by design.").font(F.body).foregroundStyle(C.text2)
            } else {
                ForEach(f.fans) { fan in fanRow(fan) }
                if helper == .enabled { presets }
                helperRow
                if let n = f.notice { Text(n).font(F.label).foregroundStyle(C.warn) }
            }
        }
    }

    private func fanRow(_ fan: Fan) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(alignment: .firstTextBaseline, spacing: 6) {
                // Apple Silicon fans stop completely when the Mac is cool.
                if fan.rpm < 1 {
                    Text("Resting").font(F.big).tracking(-0.8)
                    Text("the fan is off while your Mac is cool").font(F.label).foregroundStyle(C.text2)
                } else {
                    Text("\(Int(fan.rpm.rounded()))").font(F.mono(32)).tracking(-0.8)
                    Text("rpm").font(F.mono(11)).foregroundStyle(C.text2)
                }
                Spacer()
                if f.fans.count > 1 { Text("Fan \(fan.id + 1)").font(F.label).foregroundStyle(C.text2) }
            }
            Bar4(value: fan.level, color: accent.accent)
            Text("min \(Int(fan.min)) · max \(Int(fan.max)) rpm").font(F.mono(11)).foregroundStyle(C.muted)
            if helper == .enabled { control(fan) }
        }
    }

    @ViewBuilder private func control(_ fan: Fan) -> some View {
        let rule = f.rule(fan.id)
        PillPicker(selection: Binding(get: { mode(rule) }, set: { m in
            switch m {
            case .auto: f.set(.auto, for: fan.id)
            case .custom: f.set(.constant(rpm: FanMath.curve(0.4, start: 0, end: 1, min: fan.min, max: fan.max).rounded()), for: fan.id)
            case .sensor: f.set(.sensor(source: "avg", start: 50, end: 85), for: fan.id)
            }
        }), options: Mode.allCases.map { ($0.rawValue, $0) })
        switch rule {
        case .auto:
            Text("macOS decides.").font(F.label).foregroundStyle(C.text2)
        case .constant(let rpm):
            let value = Binding(get: { dragging[fan.id] ?? min(max(rpm, fan.min), fan.max) }, set: { dragging[fan.id] = $0 })
            HStack {
                Slider(value: value, in: fan.min...fan.max) { editing in
                    if !editing {   // one helper call per drag
                        f.set(.constant(rpm: value.wrappedValue.rounded()), for: fan.id)
                        dragging[fan.id] = nil
                    }
                }
                Text("\(Int(value.wrappedValue)) rpm").font(F.mono(11)).foregroundStyle(C.text2).frame(width: 72, alignment: .trailing)
            }
        case .sensor(let source, let start, let end):
            HStack(spacing: 8) {
                Text("Follow").font(F.label).foregroundStyle(C.text2)
                Menu {
                    ForEach(["avg", "max"] + f.sensors.filter(\.labelled).map(\.key), id: \.self) { k in
                        Button(f.name(k)) { f.set(.sensor(source: k, start: start, end: end), for: fan.id) }
                    }
                } label: { Text(f.name(source)) }
                .menuStyle(.button).buttonStyle(.pill).fixedSize()
                Spacer()
                if let t = f.temperature(source) { Text("now \(Int(t.rounded()))°C").font(F.mono(11)).foregroundStyle(heat(t)) }
            }
            HStack(spacing: 8) {
                Text("Min fan at").font(F.label).foregroundStyle(C.text2)
                PillStepper(value: Binding(get: { Int(start) }, set: { f.set(.sensor(source: source, start: Double($0), end: end), for: fan.id) }),
                            range: 20...(Int(end) - 1))
                Text("°C, max at").font(F.label).foregroundStyle(C.text2)
                PillStepper(value: Binding(get: { Int(end) }, set: { f.set(.sensor(source: source, start: start, end: Double($0)), for: fan.id) }),
                            range: (Int(start) + 1)...105)
                Text("°C").font(F.label).foregroundStyle(C.text2)
            }
        }
    }

    private func mode(_ r: FanRule) -> Mode {
        switch r { case .auto: .auto; case .constant: .custom; case .sensor: .sensor }
    }

    private var presets: some View {
        VStack(alignment: .leading, spacing: 8) {
            TileLabel(text: "Presets")
            let active = f.activeProfile
            FlowPills(items: FanProfile.builtIn + f.profiles, active: active) { f.apply($0) } delete: { p in
                f.profiles.contains(p) ? { f.deleteProfile(p.name) } : nil
            }
            HStack(spacing: 6) {
                TextField("Save current as…", text: $presetName).deckField().onSubmit(save)
                Button("Save", action: save).buttonStyle(.pill).disabled(presetName.trimmingCharacters(in: .whitespaces).isEmpty)
            }
        }
        .padding(.top, 4)
    }

    private func save() { f.saveProfile(presetName); presetName = "" }

    @ViewBuilder private var helperRow: some View {
        switch helper {
        case .enabled:
            if f.failed { Text("The fan didn't change. Try again in a moment.").font(F.label).foregroundStyle(C.warn) }
        case .requiresApproval:
            Text("Turn on Deck in System Settings → General → Login Items to control the fan.").font(F.label).foregroundStyle(C.text2)
            Button("Open Login Items") { SMAppService.openSystemSettingsLoginItems() }.buttonStyle(.pill)
        default:
            Text("Fan control uses the same one-time helper as website blocking.").font(F.label).foregroundStyle(C.muted)
            Button("Set up") { Blocker.setUpHelper(); helper = Blocker.helper.status }.buttonStyle(.pill)
        }
    }

    // MARK: sensors

    private var sensorsCard: some View {
        Tile {
            TileLabel(text: "Sensors")
            let all = f.sensors
            if all.isEmpty {
                Text("Reading sensors…").font(F.label).foregroundStyle(C.text2)
            } else {
                VStack(spacing: 0) {
                    row("avg", f.name("avg"), f.temperature("avg"))
                    row("max", f.name("max"), f.temperature("max"))
                }
                ForEach(SensorGroup.allCases, id: \.self) { g in
                    let list = all.filter { $0.group == g && ($0.labelled || showRaw) }
                    if !list.isEmpty {
                        Text(g.rawValue).font(F.label).foregroundStyle(C.muted).padding(.top, 6)
                        VStack(spacing: 0) {
                            ForEach(list) { s in row(s.key, s.name, f.temperature(s.key), divider: s.id != list.last?.id) }
                        }
                    }
                }
                let raw = all.filter { !$0.labelled }.count
                if raw > 0 {
                    Button(showRaw ? "Hide unnamed sensors" : "Show \(raw) unnamed sensors") { showRaw.toggle() }.buttonStyle(.pill)
                }
            }
        }
    }

    private func row(_ key: String, _ name: String, _ c: Double?, divider: Bool = true) -> some View {
        Row(divider: divider) {
            Dot(color: heat(c ?? 0))
            Text(name).font(F.ui(13)).lineLimit(1)
            Spacer()
            Sparkline(values: f.history[key] ?? [], color: (c ?? 0) > 90 ? hot : accent.accent)
            Text(c.map { "\(Int($0.rounded()))°C" } ?? "–").font(F.mono(13))
                .foregroundStyle((c ?? 0) > 90 ? hot : C.text).frame(width: 44, alignment: .trailing)
        }
    }
}

/// Preset pills that wrap; the person's own presets can be deleted from their context menu.
private struct FlowPills: View {
    let items: [FanProfile]
    let active: String?
    let pick: (FanProfile) -> Void
    let delete: (FanProfile) -> (() -> Void)?
    @Environment(\.accent) private var accent

    var body: some View {
        WrapLayout(spacing: 8) {
            ForEach(items) { p in
                Button(p.name) { pick(p) }
                    .buttonStyle(.pill)
                    .overlay(Capsule().strokeBorder(active == p.name ? accent.accent : .clear, lineWidth: 1))
                    .contextMenu { if let d = delete(p) { Button("Delete preset", action: d) } }
            }
        }
    }
}

/// The last two minutes of one sensor, newest on the right.
struct Sparkline: View {
    let values: [Double]
    var color: Color

    var body: some View {
        Canvas { ctx, size in
            guard values.count > 1, let lo = values.min(), let hi = values.max() else { return }
            let span = max(hi - lo, 5), offset = Fans.historyLength - values.count
            var p = Path()
            for (i, v) in values.enumerated() {
                let pt = CGPoint(x: size.width * CGFloat(i + offset) / CGFloat(Fans.historyLength - 1),
                                 y: size.height * (1 - CGFloat((v - lo) / span)))
                if i == 0 { p.move(to: pt) } else { p.addLine(to: pt) }
            }
            ctx.stroke(p, with: .color(color), lineWidth: 1)
        }
        .frame(width: 60, height: 14)
        .accessibilityHidden(true)
    }
}

/// Menu bar readout, "62° · 2400 rpm", shown only when turned on in Settings. Not hosted yet: the menu bar panel or
/// status item can include `FanReadout()`; it reads the SMC once a second only while it's on screen.
struct FanReadout: View {
    static let key = "fanReadout"
    @AppStorage(FanReadout.key) private var on = false
    @ObservedObject private var f = Fans.shared

    var body: some View {
        if on {
            Text(f.readout).font(F.mono(11)).monospacedDigit()
                .onAppear { f.start() }
                .onDisappear { f.stop() }
        }
    }
}

/// The panels' fan tile: temperature, each fan's speed, and the built-in modes. Hidden on Macs without a fan.
/// Reads nothing itself: each panel starts and stops `Fans` while it's open.
struct FansPanelTile: View {
    @ObservedObject private var f = Fans.shared

    var body: some View {
        if f.hasFans {
            Tile {
                HStack(alignment: .firstTextBaseline) {
                    CapsLabel(text: "Fans")
                    Spacer()
                    CapsLabel(text: f.temperature("avg") != nil ? "CPU" : "Hottest", color: C.muted)
                }
                HStack(alignment: .firstTextBaseline, spacing: 12) {
                    Text((f.temperature("avg") ?? f.temperature("max")).map { "\(Int($0.rounded()))°" } ?? "–").font(F.dot(34)).monospacedDigit()
                    Spacer(minLength: 0)
                    VStack(alignment: .trailing, spacing: 2) {
                        ForEach(f.fans) { fan in
                            Text((f.fans.count > 1 ? "\(fan.id + 1) · " : "") + (fan.rpm < 1 ? "resting" : "\(Int(fan.rpm.rounded())) rpm"))
                                .font(F.mono(11)).foregroundStyle(C.text2).monospacedDigit()
                        }
                    }
                }
                if Blocker.helper.status == .enabled {
                    PillPicker(selection: Binding(get: { f.activeProfile ?? "" }, set: { name in
                        if let p = FanProfile.builtIn.first(where: { $0.name == name }) { f.apply(p) }
                    }), options: FanProfile.builtIn.map { ($0.short, $0.name) })
                }
            }
            .fixedSize(horizontal: false, vertical: true)
        }
    }
}
