import SwiftUI
import EventKit

/// The pill, its alerts and the card it opens into. One black shape springs between sizes inside a fixed, clear
/// window. Messages and music are one view in both states, so their text and artwork slide to their new places as the
/// shape grows around them; other cards blur in.
struct IslandView: View {
    @ObservedObject var island: Island
    @State private var dropping = false

    var body: some View {
        let size = IslandGeometry.size(activity: island.activity, alert: island.alert, expanded: island.expanded, inline: island.inline, card: island.card,
                                       rows: island.others.count)
        let shape = RoundedRectangle(cornerRadius: min(22, size.height / 2), style: .continuous)
        VStack(spacing: 0) {
            if island.shown {
                // The strip up to the screen edge counts as the pill. Nearly clear: macOS passes the pointer through clear pixels.
                Color.black.opacity(0.01).frame(width: size.width, height: island.topGap)
                content
                    .frame(width: size.width, height: size.height, alignment: .top)
                    .background(Color.black, in: shape)
                    .overlay(shape.strokeBorder(dropping ? C.text2 : Color(hex: 0x222222), lineWidth: 1))
                    .clipShape(shape)
                    .contentShape(shape)
                    .onTapGesture { island.expand() }
                    // Files dropped on the pill go to the phone (Deck Drop).
                    .dropDestination(for: URL.self) { urls, _ in
                        let files = urls.filter(\.isFileURL)
                        guard !files.isEmpty, MailboxClient.shared.linked else { return false }
                        Drop.shared.send(files)
                        return true
                    } isTargeted: { dropping = $0 && MailboxClient.shared.linked }
            }
        }
        .contentShape(Rectangle())
        .onHover { island.hover($0) }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
        .animation(.smooth(duration: island.expanded ? 0.38 : 0.3), value: size)   // no bounce either way
        .onExitCommand { island.collapse() }
        .foregroundStyle(C.text)
        .preferredColorScheme(.dark)
    }

    @ViewBuilder private var content: some View {
        if case let .call(c) = island.activity, c.phase == .ringing || island.alert == nil {
            CallView(call: c, expanded: island.expanded).transition(.blurReplace)
        } else if let a = island.alert, island.expanded || island.inline != nil {
            // An alert over music: the music goes at once, the alert fades in as the pill finishes growing, and back.
            AlertMorph(island: island, alert: a, expanded: island.expanded).transition(.late)
        } else if island.alert == nil, case let .music(title, artist, playing) = island.activity {
            MusicMorph(title: title, artist: artist, playing: playing, expanded: island.expanded, others: island.others).transition(.late)
        } else if island.expanded {
            IslandCard(island: island).padding(IslandGeometry.cardPad).transition(.blurReplace)
        } else if let a = island.alert {
            IslandAlertRow(alert: a, lines: 1).padding(.horizontal, 14).transition(.blurReplace)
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
        case .call: EmptyView()   // CallView
        case let .focus(left, progress, rest, paused):
            HStack(spacing: 5) {
                Text(rest ? "☕︎" : "◉").font(.system(size: 10)).foregroundStyle(paused ? C.muted : C.lime)
                Text(left).font(F.mono(12)).foregroundStyle(paused ? C.text2 : C.text)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .overlay(alignment: .bottom) { ProgressLine(value: progress) }
        case .music: EmptyView()   // MusicMorph
        case let .live(l):
            HStack(spacing: 6) {
                Text(l.app).font(F.ui(11, medium: true)).foregroundStyle(C.lime).lineLimit(1).fixedSize()
                Text(l.title).font(F.ui(11)).lineLimit(1)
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
            Circle().fill(C.lime).frame(width: 5, height: 5).frame(maxWidth: .infinity, maxHeight: .infinity)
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
    var size: CGFloat = 11
    @State private var offset: CGFloat = 0
    @State private var textWidth: CGFloat = 0
    @State private var boxWidth: CGFloat = 0
    private var overflow: CGFloat { max(0, textWidth - boxWidth) }

    // No GeometryReader: text inside one doesn't follow the pill's grow animation, so it slid under the artwork.
    var body: some View {
        Text(text).font(F.ui(size, medium: true)).lineLimit(1).fixedSize()
            .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { textWidth = $0 }
            .offset(x: offset)
            .frame(minWidth: 0, maxWidth: .infinity, alignment: .leading)
            .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { boxWidth = $0 }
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

private struct IslandAlertRow: View {
    let alert: IslandAlert
    let lines: Int
    var body: some View {
        HStack(spacing: 10) {
            Image(systemName: alert.symbol).font(.system(size: 13)).foregroundStyle(C.lime).frame(width: 18)
            VStack(alignment: .leading, spacing: 2) {
                Text(alert.title).font(F.ui(12, medium: true)).lineLimit(lines)
                if !alert.body.isEmpty { Text(alert.body).font(F.label).foregroundStyle(C.text2).lineLimit(lines) }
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
                IslandAlertRow(alert: a, lines: 3)   // an opened alert normally shows as AlertMorph
            } else {
                switch island.activity {
                case .call: EmptyView()   // CallView
                case .focus: IslandFocusCard()
                case .music: EmptyView()   // MusicMorph
                case let .live(l):
                    VStack(alignment: .leading, spacing: 6) {
                        Text(l.app).font(F.label).foregroundStyle(C.lime)
                        Text(l.title).font(F.ui(13, medium: true)).lineLimit(1)
                        if !l.text.isEmpty { Text(l.text).font(F.label).foregroundStyle(C.text2).lineLimit(1) }
                        if let p = l.progress { Bar4(value: p) }
                        if l.key.hasPrefix("drop:") {
                            Button("Cancel") { Drop.shared.cancel(String(l.key.dropFirst(5))) }.buttonStyle(.pill)
                        }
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

/// A message: in the bar it's "icon Sender: message" on one line, the message cut short to fit; opened, the same sender
/// and message slide into a notification-style card (app and time above, Reply below) while the shape grows around them.
private struct AlertMorph: View {
    @ObservedObject var island: Island
    let alert: IslandAlert
    let expanded: Bool
    @State private var reply = ""
    @State private var replying = false
    @FocusState private var typing: Bool

    var body: some View {
        let layout = expanded ? AnyLayout(VStackLayout(alignment: .leading, spacing: 2)) : AnyLayout(HStackLayout(spacing: 0))
        layout {
            if expanded {
                HStack(spacing: 6) {
                    Image(systemName: alert.symbol).font(.system(size: 10)).foregroundStyle(C.lime)
                    Text(alert.source).font(F.ui(11, medium: true)).foregroundStyle(C.text2).lineLimit(1)
                    Spacer(minLength: 0)
                    Text("now").font(F.ui(11)).foregroundStyle(C.muted)
                }
                .frame(height: 14).padding(.bottom, 6).transition(.late)
            } else {
                Image(systemName: alert.symbol).font(.system(size: 10)).foregroundStyle(C.lime).frame(width: 12)
                    .padding(.trailing, 6).transition(.late)
            }
            Text(alert.title).font(F.ui(12, medium: true)).lineLimit(1).layoutPriority(1)
            if !expanded, !alert.body.isEmpty {
                Text(":").font(F.ui(12, medium: true)).padding(.trailing, 4).transition(.late)
            }
            Text(alert.body).font(F.ui(12)).foregroundStyle(C.text2).lineLimit(expanded ? 4 : 1)
                .fixedSize(horizontal: false, vertical: expanded)
            if expanded, alert.canReply {
                HStack(spacing: 6) {
                    if replying {
                        TextField("Reply", text: $reply).deckField().focused($typing).onSubmit(send)
                        Button("Send", action: send).buttonStyle(.pill).disabled(reply.trimmingCharacters(in: .whitespaces).isEmpty)
                    } else {
                        Button("Reply") { island.startReply(); replying = true; typing = true }.buttonStyle(.pill)
                    }
                }
                .frame(height: 26).padding(.top, 8).transition(.late)
            }
            if expanded, let url = alert.reveal {
                Button("Show") { NSWorkspace.shared.activateFileViewerSelecting([url]); island.collapse() }.buttonStyle(.pill)
                    .frame(height: 26).padding(.top, 8).transition(.late)
            }
        }
        .padding(.horizontal, expanded ? IslandGeometry.cardPad : IslandGeometry.edge)
        .padding(.vertical, expanded ? IslandGeometry.cardPad : 0)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: expanded ? .topLeading : .center)
    }

    private func send() {
        guard !reply.trimmingCharacters(in: .whitespaces).isEmpty else { return }
        island.sendReply(reply)
    }
}

/// A phone call. Ringing: the caller with Decline and Answer, open or not. Active: the caller and a timer in the pill;
/// opened, Mute, Use phone (or Use Mac) and End. A call forwarded from the phone has no voice here, so it only rings.
private struct CallView: View {
    let call: PhoneCall
    let expanded: Bool
    private let red = Color(hex: 0xf85149)

    var body: some View {
        if call.phase == .ringing {
            HStack(spacing: 10) {
                Image(systemName: "phone.fill").font(.system(size: 12)).foregroundStyle(C.lime).frame(width: 16)
                VStack(alignment: .leading, spacing: 1) {
                    Text(call.title).font(F.ui(13, medium: true)).lineLimit(1)
                    Text(call.handsFree ? "Calling" : "Calling · answers on the phone").font(F.ui(10)).foregroundStyle(C.text2).lineLimit(1)
                }
                Spacer(minLength: 0)
                round("phone.down.fill", "Decline", fill: red, ink: .white) { Calls.shared.decline() }
                round("phone.fill", "Answer", fill: C.lime, ink: .black) { Calls.shared.answer() }
            }
            .padding(.leading, 14).padding(.trailing, 6)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        } else if expanded {
            VStack(alignment: .leading, spacing: 10) {
                HStack {
                    Text(call.title).font(F.ui(14, medium: true)).lineLimit(1)
                    Spacer(minLength: 8)
                    timer.font(F.mono(12)).foregroundStyle(C.text2)
                }
                HStack(spacing: 8) {
                    Button(call.muted ? "Unmute" : "Mute") { Calls.shared.toggleMute() }.buttonStyle(.pill)
                    Button(call.onMac ? "Use phone" : "Use Mac") { Calls.shared.toggleAudio() }.buttonStyle(.pill)
                    Spacer(minLength: 0)
                    Button { Calls.shared.end() } label: {
                        Text("End").font(F.ui(12, medium: true)).foregroundStyle(.white)
                            .padding(.horizontal, 14).padding(.vertical, 6).background(red, in: Capsule())
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(IslandGeometry.cardPad)
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        } else {
            HStack(spacing: 6) {
                Image(systemName: call.muted ? "mic.slash.fill" : "phone.fill").font(.system(size: 9)).foregroundStyle(C.lime)
                Text(call.title).font(F.ui(11)).lineLimit(1)
                Spacer(minLength: 0)
                timer.font(F.mono(11)).foregroundStyle(C.text2)
            }
            .padding(.horizontal, 10)
            .frame(maxHeight: .infinity)
        }
    }

    private var timer: some View {
        TimelineView(.periodic(from: .now, by: 1)) { t in Text(PhoneCall.clock(t.date.timeIntervalSince(call.since ?? t.date))) }
    }

    private func round(_ symbol: String, _ label: String, fill: Color, ink: Color, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: symbol).font(.system(size: 13, weight: .semibold)).foregroundStyle(ink)
                .frame(width: 32, height: 32).background(fill, in: Circle()).contentShape(Circle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label)
    }
}

/// Music: the pill's artwork grows and its title slides over as the shape opens; the controls fade in underneath.
private struct MusicMorph: View {
    let title: String, artist: String, playing: Bool, expanded: Bool
    var others: [Equalizer.App] = []
    @State private var volume: Double = 50

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: expanded ? 12 : 6) {
                IslandArt(size: expanded ? 48 : 14)
                VStack(alignment: .leading, spacing: 2) {
                    Marquee(text: title, size: 12).frame(height: 15).opacity(playing || expanded ? 1 : 0.6)
                    if expanded { Text(artist).font(F.label).foregroundStyle(C.text2).lineLimit(1).transition(.late) }
                }
                if expanded, let id = NowPlaying.shared.bundleID {
                    Spacer(minLength: 0)
                    AppButton(icon: "arrow.up.forward.app", label: "Show where it's playing") { MediaApps.show(id) }.transition(.late)
                }
                if !expanded {
                    Group {
                        if playing { LevelBars() } else {
                            Button { NowPlaying.shared.playPause() } label: {
                                Image(systemName: "play.fill").font(.system(size: 9)).foregroundStyle(C.lime)
                                    .frame(width: 18, height: 18).contentShape(Rectangle())
                            }
                            .buttonStyle(.plain).accessibilityLabel("Play")
                        }
                    }
                    .transition(.late)
                }
            }
            if expanded {
                Group {
                    HStack(spacing: 36) {
                        control("backward.fill", "Previous") { NowPlaying.shared.previous() }
                        Button { NowPlaying.shared.playPause() } label: {
                            Image(systemName: playing ? "pause.fill" : "play.fill").font(.system(size: 15, weight: .semibold))
                                .foregroundStyle(.black).frame(width: 38, height: 38).background(C.lime, in: Circle()).contentShape(Circle())
                        }
                        .buttonStyle(.plain).accessibilityLabel(playing ? "Pause" : "Play")
                        control("forward.fill", "Next") { NowPlaying.shared.next() }
                    }
                    .frame(maxWidth: .infinity)
                    HStack(spacing: 8) {
                        Image(systemName: "speaker.fill").font(.system(size: 9)).foregroundStyle(C.text2)
                        Slider(value: Binding(get: { volume }, set: { volume = $0; SystemVolume.set(Int($0)) }), in: 0...100)
                            .controlSize(.mini).tint(C.lime).accessibilityLabel("Volume")
                        Image(systemName: "speaker.wave.3.fill").font(.system(size: 9)).foregroundStyle(C.text2)
                    }
                    if !others.isEmpty {
                        VStack(spacing: 0) {
                            ForEach(others) { a in
                                HStack(spacing: 8) {
                                    if let icon = a.icon { Image(nsImage: icon).resizable().frame(width: 14, height: 14) }
                                    Text(a.name).font(F.label).foregroundStyle(C.text).lineLimit(1)
                                    Spacer(minLength: 0)
                                    AppButton(icon: "playpause.fill", label: "Play or pause \(a.name)", enabled: MediaApps.canPlayPause(a.id)) {
                                        MediaApps.playPause(a.id)
                                    }
                                    AppButton(icon: "arrow.up.forward.app", label: "Show \(a.name)") { MediaApps.show(a.id) }
                                }
                                .frame(height: IslandGeometry.otherRow)
                            }
                        }
                    }
                }
                .transition(.late)
            }
        }
        .padding(.horizontal, expanded ? IslandGeometry.cardPad : 8)
        .padding(.vertical, expanded ? IslandGeometry.cardPad : 0)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: expanded ? .topLeading : .leading)
        .onChange(of: expanded) { if expanded { volume = Double(SystemVolume.get() ?? 50) } }
    }

    private func control(_ symbol: String, _ label: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: symbol).font(.system(size: 16)).foregroundStyle(C.text).frame(width: 36, height: 36).contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label)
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

extension AnyTransition {
    /// For parts that exist in only one size of the pill: they fade in once the shape has nearly reached its new size
    /// and vanish at once when it starts to change, so they never float in the wrong place mid-animation.
    static var late: AnyTransition {
        .asymmetric(insertion: .opacity.animation(.easeOut(duration: 0.18).delay(0.2)),
                    removal: .opacity.animation(.easeIn(duration: 0.06)))
    }
}
