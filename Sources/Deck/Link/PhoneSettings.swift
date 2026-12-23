import SwiftUI
import CoreImage.CIFilterBuiltins

/// Settings → Phone: set the mailbox server once, then link a phone with a QR code, or see when it was last heard from and unlink it.
struct PhoneSettings: View {
    @ObservedObject private var client = MailboxClient.shared
    @State private var serverText = ""
    @State private var editing = false
    @State private var testing = false
    @State private var result: (ok: Bool, text: String)?
    @State private var keychainFailed = false

    var body: some View {
        Tile {
            if let server = client.server, !editing {
                HStack(spacing: 8) {
                    Dot(color: C.ok).accessibilityLabel("Server set")
                    Text("Mailbox · " + (server.base.host() ?? "")).font(F.label).foregroundStyle(C.text2).lineLimit(1)
                    Spacer(minLength: 0)
                    if !client.linked {
                        Button("Change") { (editing, result) = (true, nil) }.buttonStyle(.plain).font(F.label).foregroundStyle(C.text2).fixedSize()
                    }
                }
            } else {
                Text("Your phone and Mac talk through the mailbox on your home server. Paste the server link from its setup; it starts with deck-server://")
                    .font(F.label).foregroundStyle(C.text2).fixedSize(horizontal: false, vertical: true)
                HStack(spacing: 8) {
                    TextField("deck-server://homeserver.….ts.net/deck?t=…", text: $serverText).deckField().onSubmit(test)
                    Button(testing ? "Testing…" : "Test", action: test).buttonStyle(.pill)
                        .disabled(testing || serverText.trimmingCharacters(in: .whitespaces).isEmpty)
                    if editing { Button("Cancel") { (editing, result) = (false, nil) }.buttonStyle(.pill) }
                }
            }
            if let result { Text(result.text).font(F.label).foregroundStyle(result.ok ? C.ok : C.warn).fixedSize(horizontal: false, vertical: true) }

            if client.linked {
                HStack {
                    TimelineView(.everyMinute) { ctx in
                        Text(client.lastSync.map { "● Linked · phone seen " + Moodle.ago($0, now: ctx.date) } ?? "Waiting for your phone — scan the code")
                            .font(F.mono(12)).foregroundStyle(client.lastSync != nil && client.problem == nil ? C.ok : C.text2)
                    }
                    Spacer()
                    Button("Unlink") { client.unlink() }.buttonStyle(.pill).help("Forget this phone; it can't sync until you link again")
                }
                if let problem = client.problem { Text(problem).font(F.label).foregroundStyle(C.warn) }
                RemoteStatus()
                NearLock()
                LookSetting()
                ScanFolder()
            } else {
                Text("Use Deck on your phone with your Mac's tasks, notes, focus and deadlines. Everything is encrypted on your devices; the server only sees scrambled bytes.")
                    .font(F.body).foregroundStyle(C.text2).fixedSize(horizontal: false, vertical: true)
                Button("Link a phone") { Task { await link() } }.buttonStyle(.primary).disabled(client.server == nil || editing)
            }
            if keychainFailed {
                Text("Deck couldn't save the link key in your Keychain.").font(F.label).foregroundStyle(C.warn)
            }
            LinkCode()
        }
        .fixedSize(horizontal: false, vertical: true)
    }

    private func test() {
        Task {
            testing = true
            result = await client.setServer(serverText)
            testing = false
            if result?.ok == true { (serverText, editing) = ("", false) }
        }
    }

    private func link() async {
        guard let ok = await Self.link() else { return }
        keychainFailed = !ok
        result = nil
    }

    /// Makes a new key (replacing any linked phone) after the one-time explainer. nil if not asked or no server; false if the Keychain failed.
    static func link() async -> Bool? {
        guard MailboxClient.shared.server != nil, await Permission.explain(.phoneLink) else { return nil }
        return MailboxClient.shared.link() != nil
    }

    /// One pixel per module, black on white; scaled up without smoothing so it stays crisp.
    static func qr(_ text: String) -> CGImage? {
        let f = CIFilter.qrCodeGenerator()
        f.message = Data(text.utf8)
        f.correctionLevel = "M"
        guard let out = f.outputImage else { return nil }
        return CIContext().createCGImage(out, from: out.extent)
    }
}

/// The QR code and Copy link, until the phone first makes contact; the key never leaves the Keychain otherwise.
struct LinkCode: View {
    @ObservedObject private var client = MailboxClient.shared

    var body: some View {
        if client.linked, client.lastSync == nil, let server = client.server, let key = LinkKey.load() {
            let code = Link.url(server: server, key: key, name: Link.macName)
            HStack(alignment: .top, spacing: 16) {
                if let qr = PhoneSettings.qr(code) {
                    Image(decorative: qr, scale: 1).interpolation(.none).resizable()
                        .frame(width: 180, height: 180)
                        .padding(12).background(RoundedRectangle(cornerRadius: 8).fill(.white))
                        .accessibilityLabel("QR code for linking your phone")
                }
                VStack(alignment: .leading, spacing: 8) {
                    Text("Scan this with your phone's camera.").font(F.body)
                    Button("Copy link") { copy(code) }.buttonStyle(.pill).help("Copy the link to paste into Deck on your phone")
                }
            }
        }
    }

    /// Marked concealed so clipboard history skips it: the link holds the key.
    private func copy(_ text: String) {
        let pb = NSPasteboard.general
        pb.declareTypes([.string, NSPasteboard.PasteboardType("org.nspasteboard.ConcealedType")], owner: nil)
        pb.setString(text, forType: .string)
        pb.setString("", forType: NSPasteboard.PasteboardType("org.nspasteboard.ConcealedType"))
    }
}

/// Where scans sent from the phone land: this folder's course subfolder when the scan names a course, else the folder.
struct ScanFolder: View {
    @AppStorage(Drop.scanFolderKey) private var path = ""

    var body: some View {
        HStack(spacing: 8) {
            Text("Scans go to").font(F.label).foregroundStyle(C.text2)
            Text(path.isEmpty ? "Downloads" : (path as NSString).lastPathComponent).font(F.label).lineLimit(1).truncationMode(.middle)
                .help(path)
            Spacer()
            if !path.isEmpty { Button("Use Downloads") { path = "" }.buttonStyle(.pill) }
            Button("Choose…", action: choose).buttonStyle(.pill)
        }
    }

    private func choose() {
        let panel = NSOpenPanel()
        (panel.canChooseDirectories, panel.canChooseFiles, panel.canCreateDirectories) = (true, false, true)
        panel.prompt = "Choose"
        NSApp.activate(ignoringOtherApps: true)
        if panel.runModal() == .OK, let url = panel.url { path = url.path }
    }
}

/// The phone as a remote: says plainly when Accessibility is missing, and when the phone is connected on the same Wi-Fi.
struct RemoteStatus: View {
    @ObservedObject private var direct = DirectServer.shared
    @State private var trusted = AXIsProcessTrusted()

    var body: some View {
        Group {
            if !trusted {
                HStack {
                    Text("The phone remote needs Accessibility to move the pointer, type and change slides.")
                        .font(F.label).foregroundStyle(C.warn).fixedSize(horizontal: false, vertical: true)
                    Spacer()
                    Button("Allow") { RemoteInput.askAccess() }.buttonStyle(.pill)
                }
            } else if direct.connected {
                Text("● Phone connected as a remote").font(F.mono(12)).foregroundStyle(C.ok)
            }
        }
        .onReceive(Timer.publish(every: 2, on: .main, in: .common).autoconnect()) { _ in trusted = AXIsProcessTrusted() }
    }
}
