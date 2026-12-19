import SwiftUI
import EventKit

/// The pill, its alerts and the card it opens into. One black shape springs between sizes inside a fixed, clear
/// window; the name, message and artwork glide to their new places (`morph`) and everything else blurs in or out.
struct IslandView: View {
    @ObservedObject var island: Island
    @Namespace private var ns

    var body: some View {
        let size = IslandGeometry.size(activity: island.activity, alert: island.alert, expanded: island.expanded, inline: island.inline, card: island.card)
        let shape = RoundedRectangle(cornerRadius: min(22, size.height / 2), style: .continuous)
        VStack(spacing: 0) {
            if island.shown {
                // The strip up to the screen edge counts as the pill. Nearly clear: macOS passes the pointer through clear pixels.
                Color.black.opacity(0.01).frame(width: size.width, height: island.topGap)
                content
                    .frame(width: size.width, height: size.height)
                    .background(Color.black, in: shape)
                    .overlay(shape.strokeBorder(Color(hex: 0x222222), lineWidth: 1))
                    .clipShape(shape)
                    .contentShape(shape)
                    .onTapGesture { island.expand() }
            }
        }
        .contentShape(Rectangle())
        .onHover { island.hover($0) }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
        .animation(.spring(response: 0.42, dampingFraction: 0.8), value: size)
        .environment(\.islandNS, ns)
        .onExitCommand { island.collapse() }
        .foregroundStyle(C.text)
        .preferredColorScheme(.dark)
    }

    @ViewBuilder private var content: some View {
        if island.expanded {
            IslandCard(island: island).padding(IslandGeometry.cardPad).transition(.blurReplace)
        } else if let a = island.alert {
            if island.inline != nil {
                InlineAlert(alert: a, sides: island.inlineSides).transition(.blurReplace)
            } else {
                IslandAlertRow(alert: a, lines: 1).padding(.horizontal, 14).transition(.blurReplace)
            }
        } else {
            IslandPill(activity: island.activity).padding(.horizontal, 8).transition(.blurReplace)
        }
    }
}

/// The collapsed pill: one line for the current activity.
private struct IslandPill: View {
    let activity: IslandActivity

    var body: some View {
        switch activity {
        case let .focus(left, progress, rest, paused):
            HStack(spacing: 5) {
                Text(rest ? "☕︎" : "◉").font(.system(size: 10)).foregroundStyle(paused ? C.muted : C.lime)
                Text(left).font(F.mono(12)).foregroundStyle(paused ? C.text2 : C.text)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .overlay(alignment: .bottom) { ProgressLine(value: progress) }
        case let .music(title, _, playing):
            HStack(spacing: 6) {
                IslandArt(size: 14).morph("art")
                Marquee(text: title).opacity(playing ? 1 : 0.6).morph("song")
                if playing { LevelBars() } else {
                    Button { NowPlaying.shared.playPause() } label: {
                        Image(systemName: "play.fill").font(.system(size: 9)).foregroundStyle(C.lime)
                            .frame(width: 18, height: 18).contentShape(Rectangle())
                    }
                    .buttonStyle(.plain).accessibilityLabel("Play")
                }
            }
        case let .live(l):
            HStack(spacing: 6) {
                Text(l.app).font(F.ui(11, medium: true)).foregroundStyle(C.lime).lineLimit(1).fixedSize().morph("app")
                Text(l.title).font(F.ui(11)).lineLimit(1).morph("title")
                Spacer(minLength: 0)
            }
            .frame(maxHeight: .infinity)
            .overlay(alignment: .bottom) { if let p = l.progress { ProgressLine(value: p) } }
        case let .download(name, progress):
            HStack(spacing: 6) {
                Image(systemName: "arrow.down").font(.system(size: 9, weight: .semibold)).foregroundStyle(C.lime)
                Text(name).font(F.ui(11)).lineLimit(1).truncationMode(.middle)
                Spacer(minLength: 0)
                Text("\(Int(progress * 100))%").font(F.mono(11)).foregroundStyle(C.text2)
            }
            .frame(maxHeight: .infinity)
            .overlay(alignment: .bottom) { ProgressLine(value: progress) }
        case let .meeting(e, minutes):
            Text((minutes == 0 ? "Now · " : "In \(minutes) min · ") + e.title).font(F.ui(11)).lineLimit(1)
        case .idle:
            Circle().fill(C.lime).frame(width: 5, height: 5)
        }
    }
}

/// A thin lime line along the bottom of the pill.
private struct ProgressLine: View {
    let value: Double
    var body: some View {
        Rectangle().fill(C.lime).frame(height: 1.5).scaleEffect(x: max(0, min(1, value)), y: 1, anchor: .leading).padding(.horizontal, 6)
    }
}

private struct IslandArt: View {
    @ObservedObject private var music = NowPlaying.shared
    let size: CGFloat
    var body: some View {
        Group {
            if let art = music.artwork { Image(nsImage: art).resizable().scaledToFill() }
            else { Image(systemName: "music.note").font(.system(size: size * 0.6)).foregroundStyle(C.text2) }
        }
        .frame(width: size, height: size)
        .clipShape(RoundedRectangle(cornerRadius: size / 4))
    }
}

/// A few bars that bounce at 10 fps. Exists only while music plays and the pill is on screen.
private struct LevelBars: View {
    var body: some View {
        TimelineView(.periodic(from: .now, by: 0.1)) { t in
            let s = t.date.timeIntervalSinceReferenceDate
            HStack(spacing: 1.5) {
                ForEach(0..<4, id: \.self) { i in
                    Capsule().fill(C.lime).frame(width: 2, height: 3 + 7 * abs(sin(s * (2.1 + Double(i) * 0.9) + Double(i))))
                }
            }
            .frame(height: 10)
        }
        .accessibilityHidden(true)
    }
}

/// A title too long for the pill scrolls back and forth while it is on screen.
private struct Marquee: View {
    let text: String
    @State private var offset: CGFloat = 0
    @State private var overflow: CGFloat = 0

    var body: some View {
        GeometryReader { g in
            Text(text).font(F.ui(11, medium: true)).lineLimit(1).fixedSize()
                .offset(x: offset)
                .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { overflow = max(0, $0 - g.size.width) }
                .frame(maxHeight: .infinity)
        }
        .clipped()
        .task(id: "\(text)|\(overflow)") {
            // A long title keeps scrolling so all of it can be read: rest, glide to the end, rest, glide back.
            offset = 0
            guard overflow > 0 else { return }
            let d = Double(overflow) / 25
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(2))
                guard !Task.isCancelled else { return }
                withAnimation(.linear(duration: d)) { offset = -overflow }
                try? await Task.sleep(for: .seconds(d + 1.5))
                guard !Task.isCancelled else { return }
                withAnimation(.easeInOut(duration: 0.5)) { offset = 0 }
                try? await Task.sleep(for: .seconds(0.5))
            }
        }
        .accessibilityLabel(text)
    }
}

/// An alert inside the menu bar: who or which app on the left of the centre dot, the message on its right.
private struct InlineAlert: View {
    let alert: IslandAlert
    let sides: (left: CGFloat, right: CGFloat)
    var body: some View {
        HStack(spacing: 0) {
            Text(alert.title).font(F.ui(11, medium: true)).lineLimit(1).truncationMode(.tail)
                .frame(width: sides.left, alignment: .trailing).morph("title").frame(maxWidth: .infinity, alignment: .trailing)
            Circle().fill(C.lime).frame(width: 5, height: 5).morph("icon").padding(.horizontal, IslandGeometry.dotGap - 2.5)
            Text(alert.body).font(F.ui(11)).foregroundStyle(C.text2).lineLimit(1).truncationMode(.tail)
                .frame(width: sides.right, alignment: .leading).morph("body").frame(maxWidth: .infinity, alignment: .leading)
        }
        .padding(.horizontal, IslandGeometry.edge)
        .frame(maxHeight: .infinity)
        .accessibilityElement(children: .combine)
    }
}

private struct IslandAlertRow: View {
    let alert: IslandAlert
    let lines: Int
    var body: some View {
        HStack(spacing: 10) {
            Image(systemName: alert.symbol).font(.system(size: 13)).foregroundStyle(C.lime).frame(width: 18).morph("icon")
            VStack(alignment: .leading, spacing: 2) {
                Text(alert.title).font(F.ui(12, medium: true)).lineLimit(lines).morph("title")
                if !alert.body.isEmpty { Text(alert.body).font(F.label).foregroundStyle(C.text2).lineLimit(lines).morph("body") }
            }
            Spacer(minLength: 0)
        }
        .frame(maxHeight: lines == 1 ? .infinity : nil)
    }
}

/// The open card: controls for the alert or activity.
private struct IslandCard: View {
    @ObservedObject var island: Island

    var body: some View {
        Group {
            if let a = island.alert {
                IslandNoticeCard(island: island, alert: a)
            } else {
                switch island.activity {
                case .focus: IslandFocusCard()
                case .music: IslandMusicCard()
                case let .live(l):
                    VStack(alignment: .leading, spacing: 6) {
                        Text(l.app).font(F.label).foregroundStyle(C.lime).morph("app")
                        Text(l.title).font(F.ui(13, medium: true)).lineLimit(1).morph("title")
                        if !l.text.isEmpty { Text(l.text).font(F.label).foregroundStyle(C.text2).lineLimit(1) }
                        if let p = l.progress { Bar4(value: p) }
                    }
                case let .download(name, progress):
                    VStack(alignment: .leading, spacing: 8) {
                        Text("Downloading").font(F.label).foregroundStyle(C.text2)
                        Text(name).font(F.ui(13, medium: true)).lineLimit(2)
                        Bar4(value: progress)
                        Text("\(Int(progress * 100))%").font(F.mono(11)).foregroundStyle(C.text2)
                    }
                case let .meeting(e, _): IslandMeetingCard(event: e)
                case .idle: EmptyView()
                }
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
    }
}

private struct IslandFocusCard: View {
    @ObservedObject private var focus = FocusTimer.shared
    var body: some View {
        HStack(alignment: .top, spacing: 12) {
            VStack(alignment: .leading, spacing: 4) {
                Text(focus.phase == .rest ? "Break" : focus.paused ? "Paused" : "Focus").font(F.label).foregroundStyle(C.text2)
                Text(focus.remainingText).font(F.mono(34))
                Bar4(value: focus.progress)
            }
            VStack(spacing: 6) {
                if focus.running {
                    Button(focus.paused ? "Resume" : "Pause") { focus.paused ? focus.resume() : focus.pause() }.buttonStyle(.pill)
                    Button("Stop") { focus.stop() }.buttonStyle(.pill)
                }
            }
        }
    }
}

private struct IslandMusicCard: View {
    @ObservedObject private var music = NowPlaying.shared
    @State private var volume: Double = 50

    var body: some View {
        VStack(spacing: 10) {
            HStack(spacing: 12) {
                IslandArt(size: 48).morph("art")
                VStack(alignment: .leading, spacing: 2) {
                    Text(music.title ?? "Nothing playing").font(F.ui(13, medium: true)).lineLimit(1).morph("song")
                    Text(music.artist ?? "").font(F.label).foregroundStyle(C.text2).lineLimit(1)
                }
                Spacer(minLength: 0)
            }
            // Controls centred across the whole card, like a phone's music island.
            HStack(spacing: 36) {
                control("backward.fill", "Previous") { music.previous() }
                Button { music.playPause() } label: {
                    Image(systemName: music.isPlaying ? "pause.fill" : "play.fill").font(.system(size: 15, weight: .semibold))
                        .foregroundStyle(.black).frame(width: 38, height: 38).background(C.lime, in: Circle()).contentShape(Circle())
                }
                .buttonStyle(.plain).accessibilityLabel(music.isPlaying ? "Pause" : "Play")
                control("forward.fill", "Next") { music.next() }
            }
            .frame(maxWidth: .infinity)
            HStack(spacing: 8) {
                Image(systemName: "speaker.fill").font(.system(size: 9)).foregroundStyle(C.text2)
                Slider(value: Binding(get: { volume }, set: { volume = $0; SystemVolume.set(Int($0)) }), in: 0...100)
                    .controlSize(.mini).tint(C.lime).accessibilityLabel("Volume")
                Image(systemName: "speaker.wave.3.fill").font(.system(size: 9)).foregroundStyle(C.text2)
            }
        }
        .onAppear { volume = Double(SystemVolume.get() ?? 50) }
    }

    private func control(_ symbol: String, _ label: String, lime: Bool = false, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: symbol).font(.system(size: 16)).foregroundStyle(lime ? C.lime : C.text)
                .frame(width: 36, height: 36).contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label)
    }
}

private struct IslandMeetingCard: View {
    let event: PlanEvent
    var body: some View {
        let ek = Planner.shared.store.event(withIdentifier: event.id)
        let link = Island.joinLink(url: ek?.url, texts: [ek?.location, ek?.notes])
        VStack(alignment: .leading, spacing: 4) {
            Text(event.title).font(F.ui(14, medium: true)).lineLimit(2)
            Text("\(clock(event.start))–\(clock(event.end))").font(F.mono(12)).foregroundStyle(C.text2)
            if let loc = ek?.location, !loc.isEmpty { Text(loc).font(F.label).foregroundStyle(C.text2).lineLimit(1) }
            if let link { Button("Join") { NSWorkspace.shared.open(link) }.buttonStyle(.pill).padding(.top, 4) }
        }
    }
}

/// An opened alert, laid out like a macOS notification: app and time, sender, message, Reply for texts.
/// Its height comes from Island.card, measured to fit, so nothing floats in empty space.
private struct IslandNoticeCard: View {
    @ObservedObject var island: Island
    let alert: IslandAlert
    @State private var reply = ""
    @State private var replying = false
    @FocusState private var typing: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 6) {
                Image(systemName: alert.symbol).font(.system(size: 10)).foregroundStyle(C.lime).morph("icon")
                Text(alert.source).font(F.ui(11, medium: true)).foregroundStyle(C.text2).lineLimit(1)
                Spacer(minLength: 0)
                Text("now").font(F.ui(11)).foregroundStyle(C.muted)
            }
            .frame(height: 14)
            Text(alert.title).font(F.ui(13, medium: true)).lineLimit(1).frame(height: 17).morph("title").padding(.top, 8)
            if !alert.body.isEmpty {
                Text(alert.body).font(F.ui(12)).foregroundStyle(C.text2).lineLimit(4)
                    .fixedSize(horizontal: false, vertical: true).morph("body").padding(.top, 2)
            }
            if alert.kind == .text, alert.address != nil {
                HStack(spacing: 6) {
                    if replying {
                        TextField("Reply", text: $reply).deckField().focused($typing).onSubmit(send)
                        Button("Send", action: send).buttonStyle(.pill).disabled(reply.trimmingCharacters(in: .whitespaces).isEmpty)
                    } else {
                        Button("Reply") { island.startReply(); replying = true; typing = true }.buttonStyle(.pill)
                    }
                }
                .frame(height: 26).padding(.top, 10)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private func send() {
        guard !reply.trimmingCharacters(in: .whitespaces).isEmpty else { return }
        island.sendReply(reply)
    }
}

/// Settings › Island.
struct IslandSettings: View {
    @AppStorage(Island.onKey) private var on = true
    @AppStorage(Island.fullScreenKey) private var fullScreen = false
    @AppStorage(Island.idleKey) private var idle = "dot"
    @AppStorage(Island.alertsKey) private var alerts = Island.allAlerts
    private let kinds = [("Phone texts", "text"), ("Phone notifications", "phone"), ("Meetings", "meeting"), ("Focus", "focus"), ("Downloads", "download")]

    var body: some View {
        Tile {
            Toggle(isOn: $on) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("Live pill").font(F.body)
                    Text("Focus, music, downloads, meetings and phone alerts in a small pill at the top of the screen.")
                        .font(F.label).foregroundStyle(C.text2).fixedSize(horizontal: false, vertical: true)
                }
            }
            .toggleStyle(.trailingSwitch)
            Group {
                Rectangle().fill(C.line).frame(height: 0.5)
                Toggle("Show in full-screen apps", isOn: $fullScreen).toggleStyle(.trailingSwitch).font(F.body)
                HStack {
                    Text("When idle").font(F.body)
                    Spacer()
                    PillPicker(selection: $idle, options: [("Dot", "dot"), ("Hide", "hide")])
                }
                Rectangle().fill(C.line).frame(height: 0.5)
                TileLabel(text: "Alerts")
                ForEach(kinds, id: \.1) { name, key in
                    Toggle(name, isOn: Binding(get: { alerts.split(separator: ",").contains { $0 == key } }, set: { isOn in
                        var s = Set(alerts.split(separator: ",").map(String.init))
                        if isOn { s.insert(key) } else { s.remove(key) }
                        alerts = kinds.map(\.1).filter(s.contains).joined(separator: ",")
                    }))
                    .toggleStyle(.trailingSwitch).font(F.body)
                }
                Text("During a focus session only texts and meetings show.").font(F.label).foregroundStyle(C.text2)
            }
            .disabled(!on)
        }
        .fixedSize(horizontal: false, vertical: true)
        .onChange(of: on) { Island.shared.apply() }
        .onChange(of: fullScreen) { Island.shared.apply() }
        .onChange(of: idle) { Island.shared.apply() }
    }
}

/// Shared-element ids so the same text or artwork glides between the pill and the card instead of fading out and back in.
private struct IslandNSKey: EnvironmentKey { static let defaultValue: Namespace.ID? = nil }

extension EnvironmentValues {
    fileprivate var islandNS: Namespace.ID? {
        get { self[IslandNSKey.self] }
        set { self[IslandNSKey.self] = newValue }
    }
}

private struct Morph: ViewModifier {
    let id: String
    @Environment(\.islandNS) private var ns
    func body(content: Content) -> some View {
        if let ns { content.matchedGeometryEffect(id: id, in: ns) } else { content }
    }
}

extension View {
    fileprivate func morph(_ id: String) -> some View { modifier(Morph(id: id)) }
}
