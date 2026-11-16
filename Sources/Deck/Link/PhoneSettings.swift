import SwiftUI
import CoreImage.CIFilterBuiltins

/// The Tailscale app's command line, used only to read this Mac's address and to turn Tailscale on.
enum Tailscale {
    static let app = "/Applications/Tailscale.app/Contents/MacOS/Tailscale"
    static var installed: Bool { FileManager.default.isExecutableFile(atPath: app) }

    /// This Mac's Tailscale IPv4, or nil when Tailscale is stopped or doesn't answer.
    static func ip() async -> String? {
        await run(["ip", "-4"], seconds: 5)?.split(whereSeparator: \.isNewline).map(String.init).first { $0.hasPrefix("100.") }
    }

    static func up() async { _ = await run(["up"], seconds: 20) }

    private static func run(_ args: [String], seconds: Double) async -> String? {
        let job = Task { try await Engine.run(app, args, offline: false) }
        let timeout = Task { try await Task.sleep(for: .seconds(seconds)); job.cancel() }
        defer { timeout.cancel() }
        return try? await job.value
    }
}

/// Settings → Phone: link a phone with a QR code, or see when it last synced and unlink it.
struct PhoneSettings: View {
    private enum Problem { case notInstalled, stopped, keychain }
    @ObservedObject private var server = LinkServer.shared
    @State private var code: String?
    @State private var problem: Problem?
    @State private var busy = false

    var body: some View {
        Tile {
            if server.linked {
                HStack {
                    TimelineView(.everyMinute) { ctx in
                        Text("● Linked · " + (server.lastSync.map { "last sync " + Moodle.ago($0, now: ctx.date) } ?? "not synced yet"))
                            .font(F.mono(12)).foregroundStyle(server.lastSync == nil ? C.text2 : C.ok)
                    }
                    Spacer()
                    Button("Unlink") { server.unlink(); code = nil }.buttonStyle(.pill).help("Forget this phone; it can't sync until you link again")
                }
            } else {
                Text("Use Deck on your phone with your Mac's tasks, notes, focus and deadlines. Both need Tailscale.")
                    .font(F.body).foregroundStyle(C.text2).fixedSize(horizontal: false, vertical: true)
                Button("Link a phone") { Task { await link() } }.buttonStyle(.primary).disabled(busy)
            }
            switch problem {
            case .notInstalled:
                Text("Tailscale isn't on this Mac. Get it free from tailscale.com/download or the App Store, then sign in.")
                    .font(F.label).foregroundStyle(C.warn).fixedSize(horizontal: false, vertical: true)
            case .stopped:
                HStack {
                    Text("Tailscale is off.").font(F.label).foregroundStyle(C.warn)
                    Spacer()
                    Button("Turn on Tailscale") { Task { busy = true; await Tailscale.up(); busy = false; await link() } }
                        .buttonStyle(.pill).disabled(busy)
                }
            case .keychain:
                Text("Deck couldn't save the link key in your Keychain.").font(F.label).foregroundStyle(C.warn)
            case nil: EmptyView()
            }
            if let code, server.linked {
                HStack(alignment: .top, spacing: 16) {
                    if let qr = Self.qr(code) {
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
        .fixedSize(horizontal: false, vertical: true)
        // The phone made contact, so the code has done its job.
        .onChange(of: server.lastSync) { code = nil }
    }

    private func link() async {
        busy = true
        defer { busy = false }
        guard Tailscale.installed else { problem = .notInstalled; return }
        guard let ip = await Tailscale.ip() else { problem = .stopped; return }
        problem = nil
        guard await Permission.explain(.phoneLink) else { return }
        guard let key = server.link() else { problem = .keychain; return }
        code = Link.url(host: ip, key: key, name: Link.macName)
    }

    /// Marked concealed so clipboard history skips it: the link holds the key.
    private func copy(_ text: String) {
        let pb = NSPasteboard.general
        pb.declareTypes([.string, NSPasteboard.PasteboardType("org.nspasteboard.ConcealedType")], owner: nil)
        pb.setString(text, forType: .string)
        pb.setString("", forType: NSPasteboard.PasteboardType("org.nspasteboard.ConcealedType"))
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
