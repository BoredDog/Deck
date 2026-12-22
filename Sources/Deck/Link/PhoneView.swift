import MapKit
import SwiftUI

/// The Phone page: the linked phone's texts and notifications, and things to send to it.
struct PhoneView: View {
    @ObservedObject private var client = MailboxClient.shared
    @ObservedObject private var companion = Companion.shared
    @AppStorage("phoneTab") private var tab = "Messages"
    @State private var showCode = false
    @State private var keychainFailed = false
    @State private var confirmRelink = false

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            HStack(alignment: .top) {
                PhoneHeader()
                if client.linked {
                    Button("Link again") { confirmRelink = true }.buttonStyle(.pill).disabled(client.server == nil)
                        .confirmationDialog("Link a new phone?", isPresented: $confirmRelink) {
                            Button("Link again", role: .destructive) { Task { await link() } }
                        } message: { Text("This replaces the phone linked now. It stops syncing until it scans the new code.") }
                }
            }
            if !client.linked {
                Tile {
                    if client.server != nil {
                        Text("Link your phone to see its texts and notifications here, and send things to it.").font(F.body).foregroundStyle(C.text2)
                            .fixedSize(horizontal: false, vertical: true)
                        Button("Link a phone") { Task { await link() } }.buttonStyle(.primary)
                    } else {
                        EmptyState(text: "Set up the mailbox on your home server first, in Settings → Phone.", action: "Open Settings") {
                            MainWindow.show(.settings)
                        }
                    }
                }
                .fixedSize(horizontal: false, vertical: true)
                if client.server != nil { BackupZone() }
            } else {
                PillPicker(selection: $tab, options: [("Messages", "Messages"), ("Notifications", "Notifications"), ("Send", "Send"), ("Find", "Find phone")])
                switch tab {
                case "Notifications": PhoneNotifications()
                case "Send": PhoneSend()
                case "Find": PhoneFind()
                default: PhoneMessages()
                }
            }
        }
        .sheet(isPresented: $showCode) {
            VStack(alignment: .leading, spacing: 12) {
                Text("Link a phone").font(F.ui(17, medium: true))
                if keychainFailed {
                    Text("Deck couldn't save the link key in your Keychain.").font(F.label).foregroundStyle(C.warn)
                } else if client.lastSync != nil {
                    Text("Your phone is linked.").font(F.body).foregroundStyle(C.ok)
                }
                LinkCode()
                HStack { Spacer(); Button("Done") { showCode = false }.buttonStyle(.primary).keyboardShortcut(.defaultAction) }
            }
            .padding(20)
            .frame(width: 420)
        }
    }

    private func link() async {
        guard let ok = await PhoneSettings.link() else { return }
        keychainFailed = !ok
        showCode = true
    }
}

private struct PhoneHeader: View {
    @ObservedObject private var client = MailboxClient.shared
    @ObservedObject private var companion = Companion.shared

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(companion.phone?.name ?? "Phone").font(F.ui(22, medium: true)).foregroundStyle(C.text)
            TimelineView(.everyMinute) { ctx in
                HStack(spacing: 6) {
                    if let p = companion.phone {
                        Image(systemName: p.charging ? "battery.100percent.bolt" : "battery.\(min(100, (p.battery + 12) / 25 * 25))percent")
                            .accessibilityLabel(p.charging ? "Charging" : "Battery")
                        Text("\(p.battery)%  ·")
                    }
                    Text(client.lastSync.map { "seen " + Moodle.ago($0, now: ctx.date) } ?? (client.linked ? "waiting for your phone" : "not linked"))
                }
                .font(F.body).foregroundStyle(C.text2)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}

/// Today's times as a clock, older ones as a date.
private func when(_ ms: Double) -> String {
    let d = Date(timeIntervalSince1970: ms / 1000)
    return Calendar.current.isDateInToday(d) ? clock(d) : d.formatted(.dateTime.day().month(.abbreviated))
}

private struct PhoneMessages: View {
    @ObservedObject private var companion = Companion.shared
    @Environment(\.accent) private var accent
    @State private var selected: String?
    @State private var text = ""
    @State private var sending = false

    var body: some View {
        let chats = companion.chats ?? []
        if let chat = chats.first(where: { $0.id == selected }) ?? chats.first {
            HStack(alignment: .top, spacing: 8) {
                Tile {
                    ScrollView {
                        VStack(spacing: 0) {
                            ForEach(chats) { c in
                                Button { selected = c.id } label: {
                                    Row(divider: c.id != chats.last?.id) {
                                        VStack(alignment: .leading, spacing: 2) {
                                            HStack {
                                                Text(c.title).font(F.ui(13, medium: c.id == chat.id)).lineLimit(1)
                                                Spacer()
                                                Text(c.messages.last.map { when($0.at) } ?? "").font(F.mono(11)).foregroundStyle(C.muted)
                                            }
                                            Text(c.messages.last?.body ?? "").font(F.label).foregroundStyle(C.text2).lineLimit(1)
                                        }
                                    }
                                    .foregroundStyle(c.id == chat.id ? accent.soft : C.text)
                                    .contentShape(Rectangle())
                                }
                                .buttonStyle(.plain)
                            }
                        }
                    }
                }
                .frame(width: 260)
                Tile {
                    Text(chat.title).font(F.ui(14, medium: true))
                    ScrollViewReader { proxy in
                        ScrollView {
                            LazyVStack(spacing: 6) {
                                ForEach(chat.messages) { m in bubble(m).id(m.id) }
                            }
                        }
                        .onAppear { proxy.scrollTo(chat.messages.last?.id, anchor: .bottom) }
                        .onChange(of: chat.messages.last?.id) { _, id in proxy.scrollTo(id, anchor: .bottom) }
                    }
                    HStack(spacing: 8) {
                        TextField("Text message", text: $text).deckField().onSubmit { send(chat) }
                        Button("Send") { send(chat) }.buttonStyle(.pill)
                            .disabled(sending || text.trimmingCharacters(in: .whitespaces).isEmpty)
                    }
                    if let s = companion.status { Text(s).font(F.label).foregroundStyle(C.text2) }
                }
            }
            .frame(height: 520)
        } else {
            Tile {
                EmptyState(text: companion.chats == nil ? "Your texts show up here once your phone shares them. On your phone, turn on Deck › More › Your Mac › Texts on Mac."
                                                        : "No texts on your phone yet.")
            }
            .fixedSize(horizontal: false, vertical: true)
            PhoneNotifications()   // so the page isn't empty while there are no texts
        }
    }

    private func bubble(_ m: Companion.Sms) -> some View {
        HStack {
            if m.out { Spacer(minLength: 60) }
            Text(m.body).font(F.body).textSelection(.enabled)
                .padding(.horizontal, 12).padding(.vertical, 8)
                .background(RoundedRectangle(cornerRadius: 14).fill(m.out ? accent.accent : C.line))
                .foregroundStyle(m.out ? C.bg : C.text)
                .help(when(m.at))
            if !m.out { Spacer(minLength: 60) }
        }
    }

    private func send(_ chat: Companion.Chat) {
        guard !sending, !text.trimmingCharacters(in: .whitespaces).isEmpty else { return }
        sending = true
        Task {
            if await companion.sendSms(chat, text) { text = "" }
            sending = false
        }
    }
}

private struct PhoneNotifications: View {
    @ObservedObject private var companion = Companion.shared

    var body: some View {
        Tile {
            HStack {
                TileLabel(text: "Recent from your phone")
                Spacer()
                if !companion.notes.isEmpty { Button("Clear") { companion.clearNotes() }.buttonStyle(.pill).help("Clear this list and the banners") }
            }
            if companion.notes.isEmpty {
                Text("Your phone's notifications show up here. On your phone, turn on Deck › More › Your Mac › Notifications on Mac.").font(F.body).foregroundStyle(C.text2)
            }
            VStack(spacing: 0) {
                ForEach(companion.notes) { n in
                    Row(divider: n.id != companion.notes.last?.id) {
                        Text(when(n.at.timeIntervalSince1970 * 1000)).font(F.mono(11)).foregroundStyle(C.muted).frame(width: 52, alignment: .leading)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(n.app).font(F.label).foregroundStyle(C.text2)
                            if !n.title.isEmpty { Text(n.title).font(F.body) }
                            if !n.text.isEmpty { Text(n.text).font(F.label).foregroundStyle(C.text2).lineLimit(3).textSelection(.enabled) }
                        }
                        Spacer()
                    }
                }
            }
        }
        .fixedSize(horizontal: false, vertical: true)
    }
}

/// Find phone: ring it, or ask where it is and see it on a map.
private struct PhoneFind: View {
    @ObservedObject private var companion = Companion.shared

    var body: some View {
        Tile {
            HStack(spacing: 8) {
                Button("Ring") { Task { await companion.ring() } }.buttonStyle(.pill).help("Play a loud sound on your phone until you stop it there")
                Button(companion.locating ? "Locating…" : "Locate") { Task { await companion.locate() } }.buttonStyle(.pill)
                    .disabled(companion.locating).help("Ask your phone where it is")
                Spacer()
            }
            if let s = companion.status { Text(s).font(F.label).foregroundStyle(C.text2) }
            if let p = companion.place {
                if p.ok { PlaceMap(place: p) }
                else { Text(p.reason).font(F.body).foregroundStyle(C.warn).fixedSize(horizontal: false, vertical: true) }
            }
        }
        .fixedSize(horizontal: false, vertical: true)
    }
}

private struct PlaceMap: View {
    let place: Companion.Place

    var body: some View {
        let age = RelativeDateTimeFormatter().localizedString(for: place.fixed, relativeTo: .now)
        VStack(alignment: .leading, spacing: 8) {
            // Redrawn per fix: the camera follows the new pin.
            Map(initialPosition: .region(MKCoordinateRegion(center: place.coordinate, latitudinalMeters: max(place.accuracy * 4, 500), longitudinalMeters: max(place.accuracy * 4, 500)))) {
                MapCircle(center: place.coordinate, radius: max(place.accuracy, 5)).foregroundStyle(C.lime.opacity(0.2)).stroke(C.lime, lineWidth: 1)
                Marker("Phone", coordinate: place.coordinate)
            }
            .id("\(place.lat),\(place.lon),\(place.fixed.timeIntervalSince1970)")
            .frame(height: 260).clipShape(RoundedRectangle(cornerRadius: 10))
            HStack {
                Text("\(place.lastKnown ? "Last known, " : "")updated \(age) · within \(Int(place.accuracy)) m").font(F.label).foregroundStyle(C.text2)
                Spacer()
                Button("Open in Maps") {
                    if let u = URL(string: "maps://?ll=\(place.lat),\(place.lon)&q=Phone") { NSWorkspace.shared.open(u) }
                }.buttonStyle(.pill)
            }
        }
    }
}

private struct PhoneSend: View {
    @ObservedObject private var companion = Companion.shared
    @State private var text = ""

    var body: some View {
        VStack(spacing: 8) {
            DropZone(prompt: "Drop a file to send it to your phone", allowFolders: false) { urls in
                Task { for u in urls { await companion.sendFile(u) } }
            }
            Tile {
                HStack(spacing: 8) {
                    TextField("A link or some text", text: $text).deckField().onSubmit(sendText)
                    Button("Send", action: sendText).buttonStyle(.pill).disabled(text.trimmingCharacters(in: .whitespaces).isEmpty)
                }
                HStack(spacing: 8) {
                    Button("Send clipboard") { Task { await companion.sendClipboard() } }.buttonStyle(.pill)
                        .help("Put the text you copied on your phone's clipboard")
                    Button("Ring phone") { Task { await companion.ring() } }.buttonStyle(.pill)
                        .help("Play a loud sound on your phone until you stop it there")
                    Spacer()
                }
                if let s = companion.status { Text(s).font(F.label).foregroundStyle(C.text2) }
            }
            .fixedSize(horizontal: false, vertical: true)
            BackupZone()
        }
    }

    private func sendText() {
        let t = text
        Task { if await companion.sendText(t) { text = "" } }
    }
}

/// "Back up to home server": works without a linked phone, as long as the server is set.
private struct BackupZone: View {
    @ObservedObject private var backup = Backup.shared

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            DropZone(prompt: "Back up to home server: drop files here", allowFolders: false) { Backup.shared.add($0) }
            if let s = backup.status { Text(s).font(F.label).foregroundStyle(C.text2) }
        }
    }
}

/// The panels' phone tile: name, how it's connected, battery, and the call or text that came in last; a way to link one until then.
/// `actions` adds Ring and Send clipboard (the quick panel has those as buttons).
struct PhonePanelTile: View {
    var actions = false
    @ObservedObject private var client = MailboxClient.shared
    @ObservedObject private var companion = Companion.shared
    @ObservedObject private var direct = DirectServer.shared
    @ObservedObject private var calls = Calls.shared

    var body: some View {
        Tile {
            if client.linked {
                HStack {
                    CapsLabel(text: companion.phone?.name ?? "Phone")
                    Spacer(minLength: 8)
                    TimelineView(.everyMinute) { ctx in CapsLabel(text: link(now: ctx.date), color: C.muted) }
                }
                HStack(alignment: .firstTextBaseline, spacing: 6) {
                    Text(companion.phone.map { "\($0.battery)%" } ?? "–").font(F.dot(34)).monospacedDigit()
                    if companion.phone?.charging == true {
                        Image(systemName: "bolt.fill").font(.system(size: 11)).foregroundStyle(C.lime).accessibilityLabel("Charging")
                    }
                    if companion.phone?.quiet == true {
                        Image(systemName: "moon.fill").font(.system(size: 11)).foregroundStyle(C.text2).accessibilityLabel("Do Not Disturb on")
                    }
                    Spacer(minLength: 0)
                    if actions {
                        Button("Ring") { Task { await companion.ring() } }.buttonStyle(.pill).help("Ring your phone")
                        Button("Clipboard") { Task { await companion.sendClipboard() } }.buttonStyle(.pill)
                            .help("Put the text you copied on your phone's clipboard")
                    }
                }
                if let line = latest {
                    Text(line).font(F.text(12)).foregroundStyle(C.text2).lineLimit(1)
                }
            } else {
                HStack(spacing: 8) {
                    CapsLabel(text: "No phone linked")
                    Spacer(minLength: 0)
                    Button("Link a phone") { MainWindow.show(.phone) }.buttonStyle(.pill)
                }
            }
        }
        .fixedSize(horizontal: false, vertical: true)
    }

    /// Direct over the same Wi-Fi, through the home server, or not heard from for a while.
    private func link(now: Date) -> String {
        if direct.connected { return "Direct" }
        guard let seen = client.lastSync else { return "Waiting" }
        return now.timeIntervalSince(seen) < 600 ? "Via server" : "Seen " + Moodle.ago(seen, now: now)
    }

    private var latest: String? {
        if let c = calls.call { return "Call · " + (c.name ?? c.number ?? "Unknown") }
        return Companion.latestText(companion.chats).map { "\($0.0.title): \($0.1.body)" }
    }
}
