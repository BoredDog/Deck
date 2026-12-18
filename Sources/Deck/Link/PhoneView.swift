import SwiftUI

/// The Phone page: the linked phone's texts and notifications, and things to send to it.
struct PhoneView: View {
    @ObservedObject private var client = MailboxClient.shared
    @ObservedObject private var companion = Companion.shared
    @AppStorage("phoneTab") private var tab = "Messages"

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            PhoneHeader()
            if !client.linked {
                Tile {
                    EmptyState(text: "Link your phone to see its texts and notifications here, and send things to it.", action: "Link a phone") {
                        MainWindow.show(.settings)
                    }
                }
                .fixedSize(horizontal: false, vertical: true)
                if client.server != nil { BackupZone() }
            } else {
                PillPicker(selection: $tab, options: [("Messages", "Messages"), ("Notifications", "Notifications"), ("Send", "Send")])
                switch tab {
                case "Notifications": PhoneNotifications()
                case "Send": PhoneSend()
                default: PhoneMessages()
                }
            }
        }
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
                EmptyState(text: companion.chats == nil ? "Your texts show up here once your phone shares them. Turn on Messages in Deck on your phone."
                                                        : "No texts on your phone yet.")
            }
            .fixedSize(horizontal: false, vertical: true)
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
                Text("Your phone's notifications show up here. Turn them on in Deck on your phone.").font(F.body).foregroundStyle(C.text2)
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

private struct PhoneSend: View {
    @ObservedObject private var companion = Companion.shared
    @State private var text = ""

    var body: some View {
        VStack(spacing: 8) {
            DropZone(prompt: "Drop a file to send it to your phone (up to 6 MB)", allowFolders: false) { urls in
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

/// The menu bar panel's phone row: battery and two quick actions. Only while a phone is linked.
struct PhoneRow: View {
    @ObservedObject private var client = MailboxClient.shared
    @ObservedObject private var companion = Companion.shared

    var body: some View {
        if client.linked {
            Tile {
                HStack(spacing: 8) {
                    Image(systemName: "iphone").foregroundStyle(C.text2)
                    Text(companion.phone.map { "\($0.battery)%" } ?? "Phone").font(F.mono(12)).lineLimit(1)
                    if companion.phone?.charging == true { Image(systemName: "bolt.fill").font(.system(size: 10)).foregroundStyle(C.text2).accessibilityLabel("Charging") }
                    Spacer(minLength: 0)
                    Button("Ring") { Task { await companion.ring() } }.buttonStyle(.pill).help("Ring your phone")
                    Button("Send clipboard") { Task { await companion.sendClipboard() } }.buttonStyle(.pill)
                        .help("Put the text you copied on your phone's clipboard")
                }
            }
            .fixedSize(horizontal: false, vertical: true)
        }
    }
}
