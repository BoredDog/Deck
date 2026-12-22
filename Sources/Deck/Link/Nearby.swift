import AppKit
import SwiftUI
import CoreBluetooth
import CryptoKit

/// "Lock when my phone leaves" (docs/sync.md "Phone nearby"): the phone sends a short code over Bluetooth that changes
/// every 10 minutes; only this Mac, holding the link key, can tell it's yours. Pure, so both sides check one test vector.
enum Near {
    static let service = CBUUID(string: "5C2DE9E4-7BFE-4174-BAE9-D6004BFB13B8")
    static let window: TimeInterval = 600

    /// `nk` = HMAC-SHA256(K, "deck/near/v1"): used only here, so a code never says anything about the link key.
    static func key(_ linkKey: Data) -> SymmetricKey {
        SymmetricKey(data: Data(HMAC<SHA256>.authenticationCode(for: Data("deck/near/v1".utf8), using: SymmetricKey(data: linkKey))))
    }

    static func window(_ d: Date) -> Int64 { Int64((d.timeIntervalSince1970 / window).rounded(.down)) }

    /// First 8 bytes of HMAC-SHA256(nk, "deck/near/" || window as 8 bytes big-endian).
    static func token(_ linkKey: Data, window w: Int64) -> Data {
        let msg = Data("deck/near/".utf8) + withUnsafeBytes(of: w.bigEndian) { Data($0) }
        return Data(HMAC<SHA256>.authenticationCode(for: msg, using: key(linkKey)).prefix(8))
    }

    /// The current window or one either side, so clocks a few minutes apart still agree. A recorded code stops working after that.
    static func valid(_ code: Data, linkKey: Data, now: Date) -> Bool {
        guard code.count == 8 else { return false }
        let w = window(now)
        return (w - 1...w + 1).contains { token(linkKey, window: $0) == code }
    }
}

/// When to lock. The phone counts as near while its smoothed signal is at or above `threshold`. Locks once it has been
/// gone or weak for `grace`, and only if it was near at least once since the Mac was unlocked: a phone left at home never locks you out.
struct Presence {
    enum Pause: Hashable { case locked, asleep, bluetooth }

    var threshold: Double
    var grace: TimeInterval = 60   // 30 s could lock someone still at the Mac (phone in a pocket, Android pausing Deck)
    private(set) var smoothed: Double?
    private(set) var lastHeard: Date?
    private(set) var lastNear: Date?
    private(set) var seen = false
    private(set) var pauses: Set<Pause> = []

    /// A valid code with its signal strength. 127 means macOS couldn't read the strength.
    mutating func heard(rssi: Int, at: Date) {
        guard rssi < 0 else { return }
        // A gap of over 10 s starts the average over, so an old weak reading doesn't drag down a phone that just came back.
        if let last = lastHeard, at.timeIntervalSince(last) > 10 { smoothed = nil }
        smoothed = smoothed.map { $0 * 0.7 + Double(rssi) * 0.3 } ?? Double(rssi)
        lastHeard = at
        if smoothed! >= threshold { lastNear = at; seen = true }
    }

    mutating func pause(_ p: Pause) { pauses.insert(p) }

    mutating func resume(_ p: Pause, at: Date) {
        guard pauses.remove(p) != nil else { return }
        smoothed = nil
        // After an unlock the phone must be seen again; after a sleep or Bluetooth off, it gets a fresh grace period.
        if p == .locked { seen = false; lastNear = nil } else if seen { lastNear = at }
    }

    func shouldLock(at: Date) -> Bool {
        guard pauses.isEmpty, seen, let lastNear else { return false }
        return at.timeIntervalSince(lastNear) >= grace
    }

    /// For the dot in Settings: heard and strong enough in the last 10 s.
    func near(at: Date) -> Bool { lastNear.map { at.timeIntervalSince($0) < 10 } ?? false }
}

/// Scans for the phone's code while "Lock when my phone leaves" is on and a phone is linked.
@MainActor final class Nearby: NSObject, ObservableObject, CBCentralManagerDelegate {
    static let shared = Nearby()
    static let onKey = "nearLock"
    static let rangeKey = "nearRange"
    /// Lock distance: the signal (dBm) under which the phone counts as gone.
    static let ranges: [(String, Int)] = [("Close", -70), ("Same room", -80), ("Far", -90)]

    /// For Settings: the smoothed signal while the phone is near, nil otherwise.
    @Published private(set) var rssi: Int?
    @Published private(set) var bluetooth: CBManagerState = .unknown

    private var central: CBCentralManager?
    private var presence = Presence(threshold: -80)
    private var key: Data?
    private var timer: Timer?
    private var watching = false

    static var on: Bool { UserDefaults.standard.bool(forKey: onKey) }

    /// Starts or stops scanning to match the setting and the link. Call after either changes.
    func update() {
        guard Self.on, let k = LinkKey.load() else { return stop() }
        let range = UserDefaults.standard.object(forKey: Self.rangeKey) as? Int ?? -80
        if central != nil, k == key { presence.threshold = Double(range); return }
        stop()
        key = k
        presence = Presence(threshold: Double(range))
        if !watching { watch() }
        central = CBCentralManager(delegate: self, queue: nil)   // macOS asks for Bluetooth the first time
        timer = Timer.scheduledTimer(withTimeInterval: 2, repeats: true) { _ in MainActor.assumeIsolated { Nearby.shared.tick() } }
    }

    private func stop() {
        central?.stopScan()
        central = nil
        timer?.invalidate()
        timer = nil
        key = nil
        rssi = nil
    }

    private func tick() {
        let now = Date()
        rssi = presence.near(at: now) ? presence.smoothed.map { Int($0.rounded()) } : nil
        guard presence.shouldLock(at: now) else { return }
        presence.pause(.locked)   // until macOS says it unlocked
        Self.lockScreen()
    }

    /// The lock screen at once, whatever "Require password after sleep" says. login.framework's SACLockScreenImmediate is
    /// what the menu bar's Lock Screen uses and needs no permission; CGSession is gone from recent macOS. If it's ever
    /// missing, the display sleeps instead, which locks only when macOS asks for the password straight away.
    static func lockScreen() {
        typealias Lock = @convention(c) () -> Int32
        if let h = dlopen("/System/Library/PrivateFrameworks/login.framework/Versions/Current/login", RTLD_LAZY),
           let f = dlsym(h, "SACLockScreenImmediate") {
            _ = unsafeBitCast(f, to: Lock.self)()
            return
        }
        let p = Process()
        p.executableURL = URL(fileURLWithPath: "/usr/bin/pmset")
        p.arguments = ["displaysleepnow"]
        try? p.run()
    }

    /// Paused while the screen is locked or asleep: nobody is at the Mac, and scanning may be off.
    private func watch() {
        watching = true
        let d = DistributedNotificationCenter.default(), ws = NSWorkspace.shared.notificationCenter
        func on(_ c: NotificationCenter, _ name: Notification.Name, _ f: @escaping (inout Presence) -> Void) {
            c.addObserver(forName: name, object: nil, queue: .main) { _ in MainActor.assumeIsolated { f(&Nearby.shared.presence) } }
        }
        on(d, .init("com.apple.screenIsLocked")) { $0.pause(.locked) }
        on(d, .init("com.apple.screenIsUnlocked")) { $0.resume(.locked, at: .now) }
        on(ws, NSWorkspace.screensDidSleepNotification) { $0.pause(.asleep) }
        on(ws, NSWorkspace.screensDidWakeNotification) { $0.resume(.asleep, at: .now) }
    }

    nonisolated func centralManagerDidUpdateState(_ central: CBCentralManager) {
        MainActor.assumeIsolated {
            bluetooth = central.state
            if central.state == .poweredOn {
                presence.resume(.bluetooth, at: .now)
                // Every advertisement, repeats included, so the signal stays fresh. Filtered by service data below.
                central.scanForPeripherals(withServices: nil, options: [CBCentralManagerScanOptionAllowDuplicatesKey: true])
            } else {
                presence.pause(.bluetooth)   // off or not allowed: can't tell, so never lock
            }
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral,
                                    advertisementData: [String: Any], rssi RSSI: NSNumber) {
        guard let code = (advertisementData[CBAdvertisementDataServiceDataKey] as? [CBUUID: Data])?[Near.service] else { return }
        let rssi = RSSI.intValue
        MainActor.assumeIsolated {
            guard let key, Near.valid(code, linkKey: key, now: .now) else { return }
            presence.heard(rssi: rssi, at: .now)
        }
    }
}

/// Settings → Phone: the switch, how far the phone may go, and whether it is near right now (for testing).
struct NearLock: View {
    @ObservedObject private var near = Nearby.shared
    @AppStorage(Nearby.onKey) private var on = false
    @AppStorage(Nearby.rangeKey) private var range = -80

    var body: some View {
        Toggle(isOn: $on) { Text("Lock when my phone leaves").font(F.body) }
            .toggleStyle(.trailingSwitch)
            .onChange(of: on) { _, now in
                Task {
                    if now, !(await Permission.explain(.phoneNearby)) { on = false; return }
                    Nearby.shared.update()
                    MailboxClient.shared.requestSnapshot()   // tells the phone to start or stop its code
                }
            }
        if on {
            PillPicker(selection: $range, options: Nearby.ranges)
                .onChange(of: range) { Nearby.shared.update() }
            Text(status).font(F.mono(12)).foregroundStyle(near.rssi != nil ? C.ok : C.text2)
        }
    }

    private var status: String {
        switch near.bluetooth {
        case .poweredOff: "Bluetooth is off"
        case .unauthorized: "Bluetooth not allowed · System Settings › Privacy & Security › Bluetooth"
        case .unsupported: "This Mac has no Bluetooth LE"
        default: near.rssi.map { "● Phone nearby · \($0) dBm" } ?? "Phone not nearby"
        }
    }
}
