import AppKit
import IOBluetooth
import OSLog
import SwiftUI

/// A phone call on the Island: ringing, then active, then gone (nil).
struct PhoneCall: Equatable {
    enum Phase: Equatable { case ringing, active }
    var phase: Phase
    var name: String?
    var number: String?
    /// Set when the call came only from the phone's notification (`call.ring`): Answer and Decline go back to the phone, voice stays there.
    var key: String?
    var since: Date?
    var muted = false
    var onMac = true

    var title: String { name ?? number ?? (phase == .ringing ? "Incoming call" : "Call") }
    var handsFree: Bool { key == nil }

    /// 0:42, 12:05, 1:02:09.
    static func clock(_ s: TimeInterval) -> String {
        let n = max(0, Int(s)), h = n / 3600, m = n / 60 % 60, sec = n % 60
        return h > 0 ? String(format: "%d:%02d:%02d", h, m, sec) : String(format: "%d:%02d", m, sec)
    }
}

/// What hands-free and the phone's forwarded notification say. Pure, so the Island's call state is testable.
enum CallEvent: Equatable {
    case hfConnected(Bool)
    case hfRinging(number: String?)
    case hfSetupEnded
    case hfActive(Bool)
    case hfAudio(onMac: Bool)
    case hfInfo(number: String?, name: String?)
    case ring(key: String, name: String?, number: String?)
    case end(key: String)
    /// A forwarded ring that hands-free never matched: show it after all.
    case fallback(key: String)
}

struct CallState: Equatable {
    var call: PhoneCall?
    var handsFree = false
    /// The newest forwarded ring while hands-free is connected: it only supplies the caller's name.
    var hint: Hint?
    struct Hint: Equatable { var key: String, name: String?, number: String?, at: Date }

    static let hintLife: TimeInterval = 60

    mutating func apply(_ e: CallEvent, now: Date) {
        if let h = hint, now.timeIntervalSince(h.at) > Self.hintLife { hint = nil }
        switch e {
        case .hfConnected(let on):
            handsFree = on
            if !on, call?.handsFree == true { call = nil }
        case .hfRinging(let number):
            // shortcut: a second call while one is active (call waiting) isn't shown; End and the phone handle it.
            if call?.phase == .active, call?.handsFree == true { return }
            var c = call?.phase == .ringing ? call! : PhoneCall(phase: .ringing)
            c.key = nil
            c.number = Self.clean(number) ?? c.number
            call = c
            nameFromHint()
        case .hfSetupEnded:
            if call?.phase == .ringing, call?.handsFree == true { call = nil }   // missed or declined
        case .hfActive(let on):
            if on {
                if call?.phase == .active, call?.handsFree == true { return }
                var c = call ?? PhoneCall(phase: .active)
                (c.phase, c.key, c.since) = (.active, nil, now)
                call = c
                nameFromHint()
            } else if call?.handsFree == true { call = nil }
        case .hfAudio(let onMac):
            if call?.handsFree == true { call?.onMac = onMac }
        case .hfInfo(let number, let name):
            guard call?.handsFree == true else { return }
            if call?.number == nil { call?.number = Self.clean(number) }
            if call?.name == nil { call?.name = Self.clean(name) }
        case .ring(let key, let name, let number):
            if handsFree, call?.key == nil {
                hint = Hint(key: key, name: Self.clean(name), number: Self.clean(number), at: now)
                nameFromHint()
            } else if call == nil || call?.key == key {
                call = PhoneCall(phase: .ringing, name: Self.clean(name), number: Self.clean(number), key: key)
            }
        case .end(let key):
            if hint?.key == key { hint = nil }
            if call?.key == key { call = nil }
        case .fallback(let key):
            guard call == nil, let h = hint, h.key == key else { return }
            call = PhoneCall(phase: .ringing, name: h.name, number: h.number, key: key)
        }
    }

    /// The forwarded name for the hands-free call, when the numbers agree (or either is unknown).
    private mutating func nameFromHint() {
        guard let h = hint, let c = call, c.handsFree, Self.same(c.number, h.number) else { return }
        if let n = h.name { call?.name = n }
        if c.number == nil { call?.number = h.number }
    }

    private static func clean(_ s: String?) -> String? {
        let t = s?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return t.isEmpty ? nil : t
    }

    /// Same phone number, ignoring formatting and the country code (the last 9 digits); unknown matches anything.
    static func same(_ a: String?, _ b: String?) -> Bool {
        let da = (a ?? "").filter(\.isNumber), db = (b ?? "").filter(\.isNumber)
        guard da.count >= 6, db.count >= 6 else { return true }
        return da.suffix(9) == db.suffix(9)
    }
}

/// Phone calls on this Mac. Over Bluetooth hands-free, the Mac acts like a car kit: it answers and carries the voice.
/// Without it, the phone forwards its incoming-call notification (`call.ring`) and Answer/Decline go back to the phone.
@MainActor final class Calls: ObservableObject {
    static let shared = Calls()
    static let onKey = "callsOn", deviceKey = "callsDevice"
    nonisolated static let log = Logger(subsystem: "com.nav.deck", category: "calls")

    @Published private(set) var state = CallState()
    var call: PhoneCall? { state.call }
    /// True while the hands-free link to the phone is up.
    var connected: Bool { state.handsFree }

    private var hf: IOBluetoothHandsFreeDevice?
    private var delegate: HandsFreeDelegate?
    private var retry: Task<Void, Never>?
    private var delay: TimeInterval = 30
    private var answeredHere = false
    private var wake: NSObjectProtocol?
    private var d: UserDefaults { .standard }

    private init() {}

    var on: Bool { d.bool(forKey: Self.onKey) }

    /// Paired phones, as (address, name).
    static func phones() -> [(String, String)] {
        ((IOBluetoothDevice.pairedDevices() as? [IOBluetoothDevice]) ?? [])
            .filter { $0.deviceClassMajor == UInt32(kBluetoothDeviceClassMajorPhone) }
            .compactMap { dev in dev.addressString.map { ($0, dev.nameOrAddress ?? $0) } }
    }

    /// The chosen phone, else the one named like the linked phone, else the only paired phone.
    func device() -> String? {
        let list = Self.phones()
        if let a = d.string(forKey: Self.deviceKey), list.contains(where: { $0.0 == a }) { return a }
        if let name = Companion.shared.phone?.name.lowercased(),
           let m = list.first(where: { $0.1.lowercased() == name || $0.1.lowercased().contains(name) || name.contains($0.1.lowercased()) }) { return m.0 }
        return list.count == 1 ? list[0].0 : nil
    }

    /// At launch and when Settings change: connects to the chosen phone, or lets go.
    func apply() {
        disconnect()
        guard on, let address = device(), let dev = IOBluetoothDevice(addressString: address) else { return }
        if wake == nil {
            wake = NSWorkspace.shared.notificationCenter.addObserver(forName: NSWorkspace.didWakeNotification, object: nil, queue: .main) { _ in
                MainActor.assumeIsolated { Calls.shared.reconnectNow() }
            }
        }
        let del = HandsFreeDelegate { e in MainActor.assumeIsolated { Calls.shared.event(e) } }
        guard let h = IOBluetoothHandsFreeDevice(device: dev, delegate: del) else {
            Self.log.error("hands-free: couldn't make a device for \(address, privacy: .public)")
            return
        }
        (hf, delegate, delay) = (h, del, 30)
        Self.log.info("hands-free: connecting to \(dev.nameOrAddress ?? address, privacy: .public)")
        h.connect()
    }

    private func disconnect() {
        retry?.cancel()
        retry = nil
        if let h = hf { h.delegate = nil; h.disconnect() }
        (hf, delegate) = (nil, nil)
        send(.hfConnected(false))
    }

    private func reconnectNow() {
        guard on, hf != nil, !connected else { return }
        delay = 30
        hf?.connect()
    }

    /// Out of range or refused: try again in 30 s, doubling up to 5 min, so it never spins.
    private func later() {
        retry?.cancel()
        retry = Task {
            try? await Task.sleep(for: .seconds(delay))
            guard !Task.isCancelled, on, let h = hf, !connected else { return }
            delay = min(delay * 2, 300)
            Self.log.info("hands-free: retrying")
            h.connect()
        }
    }

    // MARK: events

    private func event(_ e: HandsFreeDelegate.Event) {
        Self.log.info("hands-free event: \(String(describing: e), privacy: .public)")
        switch e {
        case .connected(let status):
            send(.hfConnected(status == 0))
            if status == 0 { delay = 30; retry?.cancel() } else { later() }
        case .disconnected:
            answeredHere = false
            send(.hfConnected(false))
            later()
        case .callSetup(let mode):
            if mode == 1 { send(.hfRinging(number: nil)) } else if mode == 0 { send(.hfSetupEnded) }
        case .incoming(let number): send(.hfRinging(number: number))
        case .callActive(let active):
            send(.hfActive(active))
            if active {
                hf?.currentCallList()
                // Answered here: make sure the voice is on the Mac.
                if answeredHere, hf?.isSCOConnected() == false { hf?.transferAudioToComputer() }
                if let h = hf { send(.hfAudio(onMac: h.isSCOConnected())) }
            } else { answeredHere = false }
        case .sco(let open): send(.hfAudio(onMac: open))
        case .currentCall(let number, let name): send(.hfInfo(number: number, name: name))
        case .other: break
        }
    }

    private func send(_ e: CallEvent) {
        state.apply(e, now: .now)   // the Island follows `state` (objectWillChange)
    }

    // MARK: from the phone (call.ring, call.end)

    func forwarded(_ type: String, key: String, name: String?, number: String?, at: Double?) {
        Self.log.info("forwarded \(type, privacy: .public)")
        if type == "call.ring" {
            guard Self.ringing(at: at, now: .now) else { return }
            send(.ring(key: key, name: name, number: number))
            // Hands-free should have rung by now; if it didn't within 2 s, show the phone's own call instead.
            if connected, call == nil {
                Task { try? await Task.sleep(for: .seconds(2)); send(.fallback(key: key)) }
            }
        } else { send(.end(key: key)) }
    }

    /// A forwarded ring that waited in the mailbox (the Mac was asleep) is long over: calls ring for about 30 s.
    nonisolated static func ringing(at: Double?, now: Date) -> Bool {
        guard let at else { return true }
        return now.timeIntervalSince1970 - at / 1000 < 45
    }

    // MARK: buttons

    func answer() {
        guard let c = call else { return }
        if let key = c.key { reply("call.answer", key) } else { answeredHere = true; hf?.acceptCall() }
    }

    func decline() {
        guard let c = call else { return }
        if let key = c.key { reply("call.decline", key) } else { hf?.endCall() }
    }

    func end() { hf?.endCall() }

    /// Only the Mac's microphone for this call.
    func toggleMute() {
        guard let h = hf, var c = state.call else { return }
        c.muted.toggle()
        h.isInputMuted = c.muted
        state.call = c
    }

    func toggleAudio() {
        guard let h = hf, let c = call else { return }
        if c.onMac { h.transferAudioToPhone() } else { h.transferAudioToComputer() }
        send(.hfAudio(onMac: !c.onMac))
    }

    /// A forwarded call: the phone presses its own Answer or Decline. The voice stays on the phone, so the pill lets go.
    private func reply(_ type: String, _ key: String) {
        send(.end(key: key))
        let fields: [String: Any] = ["key": key]
        if DirectServer.shared.send(type, fields) { return }
        Task { _ = await MailboxClient.shared.send(type, fields) }
    }
}

/// IOBluetooth's delegate. It calls back on the main run loop; every event is logged by `Calls`.
final class HandsFreeDelegate: NSObject, IOBluetoothHandsFreeDeviceDelegate {
    enum Event: CustomStringConvertible {
        case connected(Int), disconnected(Int), callSetup(Int), callActive(Bool), incoming(String?), sco(Bool)
        case currentCall(number: String?, name: String?), other(String)
        var description: String {
            switch self {
            case .connected(let s): "connected status=\(s)"
            case .disconnected(let s): "disconnected status=\(s)"
            case .callSetup(let m): "callSetup \(m)"
            case .callActive(let a): "callActive \(a)"
            case .incoming(let n): "incoming from \(n == nil ? "unknown" : "a number")"
            case .sco(let o): o ? "audio opened" : "audio closed"
            case .currentCall(let n, let name): "currentCall number=\(n != nil) name=\(name != nil)"
            case .other(let s): s
            }
        }
    }

    private let on: (Event) -> Void
    init(_ on: @escaping (Event) -> Void) { self.on = on }

    func handsFree(_ device: IOBluetoothHandsFree!, connected status: NSNumber!) { on(.connected(status?.intValue ?? -1)) }
    func handsFree(_ device: IOBluetoothHandsFree!, disconnected status: NSNumber!) { on(.disconnected(status?.intValue ?? -1)) }
    func handsFree(_ device: IOBluetoothHandsFree!, scoConnectionOpened status: NSNumber!) { on(.sco(status?.intValue == 0)) }
    func handsFree(_ device: IOBluetoothHandsFree!, scoConnectionClosed status: NSNumber!) { on(.sco(false)) }
    func handsFree(_ device: IOBluetoothHandsFreeDevice!, isCallActive: NSNumber!) { on(.callActive(isCallActive?.intValue == 1)) }
    func handsFree(_ device: IOBluetoothHandsFreeDevice!, callSetupMode: NSNumber!) { on(.callSetup(callSetupMode?.intValue ?? 0)) }
    func handsFree(_ device: IOBluetoothHandsFreeDevice!, incomingCallFrom number: String!) { on(.incoming(number)) }
    func handsFree(_ device: IOBluetoothHandsFreeDevice!, ringAttempt: NSNumber!) { on(.other("ring")) }
    func handsFree(_ device: IOBluetoothHandsFreeDevice!, isServiceAvailable: NSNumber!) { on(.other("service \(isServiceAvailable?.intValue ?? -1)")) }
    func handsFree(_ device: IOBluetoothHandsFreeDevice!, callHoldState: NSNumber!) { on(.other("callHold \(callHoldState?.intValue ?? -1)")) }
    func handsFree(_ device: IOBluetoothHandsFreeDevice!, unhandledResultCode resultCode: String!) { on(.other("unhandled \(resultCode ?? "")")) }
    func handsFree(_ device: IOBluetoothHandsFreeDevice!, currentCall: [AnyHashable: Any]!) {
        on(.currentCall(number: currentCall?[IOBluetoothHandsFreeCallNumber] as? String, name: currentCall?[IOBluetoothHandsFreeCallName] as? String))
    }
}

/// Settings → Phone → Calls on this Mac.
struct CallsSettings: View {
    @AppStorage(Calls.onKey) private var on = false
    @AppStorage(Calls.deviceKey) private var device = ""
    @ObservedObject private var calls = Calls.shared
    @State private var phones: [(String, String)] = []

    var body: some View {
        Tile {
            Toggle(isOn: Binding(get: { on }, set: { v in Task { await turn(v) } })) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("Calls on this Mac").font(F.body)
                    Text("Answer your phone's calls here, over Bluetooth, and talk through the Mac.")
                        .font(F.label).foregroundStyle(C.text2).fixedSize(horizontal: false, vertical: true)
                }
            }
            .toggleStyle(.trailingSwitch)
            if on {
                if phones.isEmpty {
                    Text("Pair your phone with this Mac in System Settings → Bluetooth first.").font(F.label).foregroundStyle(C.warn)
                } else {
                    if phones.count > 1 {
                        PillPicker(selection: Binding(get: { calls.device() ?? "" }, set: { device = $0; calls.apply() }),
                                   options: phones.map { ($0.1, $0.0) })
                    }
                    Text(calls.connected ? "● Connected to \(name)" : "Not connected to \(name) · retrying")
                        .font(F.mono(12)).foregroundStyle(calls.connected ? C.ok : C.text2)
                }
            }
        }
        .fixedSize(horizontal: false, vertical: true)
        .onAppear { phones = Calls.phones() }
    }

    private var name: String { phones.first { $0.0 == calls.device() }?.1 ?? "your phone" }

    private func turn(_ v: Bool) async {
        if v, !(await Permission.explain(.calls)) { return }
        on = v
        phones = Calls.phones()
        Calls.shared.apply()
    }
}
