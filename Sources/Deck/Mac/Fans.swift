import AppKit
import ServiceManagement

struct Fan: Identifiable, Equatable {
    let id: Int
    var rpm, min, max: Double
    /// 0…1 of the way from min to max, for the bar.
    var level: Double { max > min ? (rpm - min) / (max - min) : 0 }
}

/// Fan speeds and temperatures from the SMC (read here, no root), fan changes through DeckHelper (root).
///
/// Cost rules: the SMC key list is enumerated once per Mac and cached ("smcTempKeys2"). Values are read off the main
/// thread once a second while a fan view or the menu bar readout is on screen, every 2 s (only the needed sensors) while
/// a sensor-based rule runs, and not at all otherwise.
@MainActor final class Fans: ObservableObject {
    static let shared = Fans()
    static let historyLength = 120   // 2 minutes at one reading a second

    @Published private(set) var fans: [Fan] = []
    @Published private(set) var hasFans = true
    @Published private(set) var readings: [String: Double] = [:]
    @Published private(set) var labels: [String: Sensor] = [:]
    @Published private(set) var history: [String: [Double]] = [:]
    @Published private(set) var rules: [FanRule] = []                 // by fan index; missing means Automatic
    @Published private(set) var profiles: [FanProfile] = []           // the person's own presets
    @Published var failed = false
    @Published var notice: String?

    private nonisolated(unsafe) static let smc = SMC()
    private static let queue = DispatchQueue(label: "com.nav.deck.fans", qos: .utility)
    private var tempKeys: [String] = []
    private var keysLoading = false
    private var viewers = 0
    private var timer: Timer?
    private var reading = false
    private var followers: [Int: SensorFollower] = [:]
    private var helper: NSXPCConnection?
    private var forced = false

    private init() {
        rules = Self.load("fanRules") ?? []
        profiles = Self.load("fanProfiles") ?? []
        NotificationCenter.default.addObserver(forName: NSApplication.willTerminateNotification, object: nil, queue: .main) { _ in
            MainActor.assumeIsolated { Fans.shared.resetOnQuit() }
        }
    }

    // MARK: reading

    /// Counted: the Mac screen and the menu bar readout each call start() on appear and stop() on disappear.
    func start() { viewers += 1; loadKeys(); retime() }

    func stop() {
        viewers = max(0, viewers - 1)
        if viewers == 0 { history = [:] }
        retime()
    }

    /// At launch: put a saved rule back (the helper handed the fans back to macOS when Deck last quit).
    func restore() {
        guard rules.contains(where: { $0 != .auto }), Blocker.helper.status == .enabled else { return }
        loadKeys()
        Self.queue.async {
            let fans = Self.readFans()
            DispatchQueue.main.async { MainActor.assumeIsolated { Fans.shared.fans = fans; Fans.shared.reapply(); Fans.shared.retime() } }
        }
    }

    private func loadKeys() {
        guard !keysLoading else { return }
        keysLoading = true
        UserDefaults.standard.removeObject(forKey: "smcTempKeys")   // the older, narrower list
        if let saved = UserDefaults.standard.stringArray(forKey: "smcTempKeys2"), !saved.isEmpty { return setKeys(saved) }
        // Listing every SMC key burns a full core for a second or two, so it happens once per Mac and is remembered.
        Self.queue.async {
            let keys = Self.smc.map { smc in smc.allKeys().filter { $0.hasPrefix("T") && smc.value($0) != nil } } ?? []
            DispatchQueue.main.async { MainActor.assumeIsolated {
                if !keys.isEmpty { UserDefaults.standard.set(keys, forKey: "smcTempKeys2") }
                Fans.shared.setKeys(keys)
            } }
        }
    }

    private func setKeys(_ keys: [String]) {
        tempKeys = keys
        let brand = Self.sysctl("machdep.cpu.brand_string") ?? ""
        labels = SensorMap.label(keys: keys, chip: SensorMap.family(brand),
                                 pCores: Self.sysctlInt("hw.perflevel0.physicalcpu") ?? 0,
                                 eCores: Self.sysctlInt("hw.perflevel1.physicalcpu") ?? 0)
    }

    private func retime() {
        let every: TimeInterval? = viewers > 0 ? 1 : rules.contains(where: \.isSensor) ? 2 : nil
        if timer?.timeInterval == every { return }
        timer?.invalidate(); timer = nil
        guard let every else { return }
        tick()
        timer = Timer.scheduledTimer(withTimeInterval: every, repeats: true) { _ in MainActor.assumeIsolated { Fans.shared.tick() } }
    }

    private func tick() {
        guard !reading else { return }
        guard Self.smc != nil else { hasFans = false; return }
        reading = true
        let keys = viewers > 0 ? tempKeys : neededKeys()
        Self.queue.async {
            let fans = Self.readFans()
            var r: [String: Double] = [:]
            for k in keys { r[k] = Self.smc?.value(k) }
            DispatchQueue.main.async { MainActor.assumeIsolated { Fans.shared.took(fans, r) } }
        }
    }

    private func took(_ fans: [Fan], _ r: [String: Double]) {
        reading = false
        self.fans = fans
        hasFans = !fans.isEmpty
        readings = r
        if viewers > 0 {
            let s = SensorMap.summary(r, labels: labels)
            var h = history
            for (k, v) in r.compactMapValues(SensorMap.valid).merging(["avg": s.avg, "max": s.max].compactMapValues { $0 }, uniquingKeysWith: { a, _ in a }) {
                h[k, default: []].append(v)
                if h[k]!.count > Self.historyLength { h[k]!.removeFirst() }
            }
            history = h
        }
        follow()
    }

    private nonisolated static func readFans() -> [Fan] {
        guard let smc, FanMath.hasFans(smc.value("FNum")) else { return [] }
        return (0..<Int(smc.value("FNum") ?? 0)).compactMap { i in
            guard let lo = smc.value("F\(i)Mn"), let hi = smc.value("F\(i)Mx") else { return nil }
            return Fan(id: i, rpm: smc.value("F\(i)Ac") ?? 0, min: lo, max: hi)
        }
    }

    /// Sensors the running rules need when nothing is on screen.
    private func neededKeys() -> [String] {
        let sources = rules.compactMap { if case .sensor(let s, _, _) = $0 { s } else { nil } }
        if sources.contains(where: { $0 == "avg" || $0 == "max" }) { return tempKeys }
        return sources
    }

    // MARK: sensors, for the views

    func temperature(_ source: String) -> Double? {
        switch source {
        case "avg": SensorMap.summary(readings, labels: labels).avg
        case "max": SensorMap.summary(readings, labels: labels).max
        default: SensorMap.valid(readings[source])
        }
    }

    func name(_ source: String) -> String {
        source == "avg" ? "CPU core average" : source == "max" ? "Hottest sensor" : labels[source]?.name ?? source
    }

    /// Sensors with a live reading, in group order then by name.
    var sensors: [Sensor] {
        labels.values.filter { SensorMap.valid(readings[$0.key]) != nil }.sorted {
            let a = SensorGroup.allCases.firstIndex(of: $0.group)!, b = SensorGroup.allCases.firstIndex(of: $1.group)!
            return a != b ? a < b : $0.labelled != $1.labelled ? $0.labelled : $0.name.localizedStandardCompare($1.name) == .orderedAscending
        }
    }

    /// "62° · 2400 rpm" for the menu bar: CPU core average and the first fan.
    var readout: String { Self.readout(temp: temperature("avg") ?? temperature("max"), rpm: fans.first?.rpm) }

    nonisolated static func readout(temp: Double?, rpm: Double?) -> String {
        [temp.map { "\(Int($0.rounded()))°" }, rpm.map { $0 < 1 ? "fan off" : "\(Int($0.rounded())) rpm" }].compactMap { $0 }.joined(separator: " · ")
    }

    // MARK: rules (through the helper)

    func rule(_ fan: Int) -> FanRule { fan < rules.count ? rules[fan] : .auto }

    func set(_ rule: FanRule, for fan: Int, save: Bool = true) {
        if rules.count <= fan { rules += Array(repeating: .auto, count: fan + 1 - rules.count) }
        rules[fan] = rule
        followers[fan] = nil
        notice = nil
        if save { Self.store(rules, "fanRules") }
        apply(fan)
        retime()
    }

    func apply(_ profile: FanProfile) {
        for fan in fans { set(profile.rule(fan.id), for: fan.id) }
    }

    /// The preset that matches what every fan does now, if any.
    var activeProfile: String? {
        (FanProfile.builtIn + profiles).first { p in fans.allSatisfy { p.rule($0.id) == rule($0.id) } }?.name
    }

    func saveProfile(_ name: String) {
        let name = name.trimmingCharacters(in: .whitespaces)
        guard !name.isEmpty, !FanProfile.builtIn.contains(where: { $0.name == name }) else { return }
        profiles.removeAll { $0.name == name }
        profiles.append(FanProfile(name: name, rules: fans.map { rule($0.id) }))
        Self.store(profiles, "fanProfiles")
    }

    func deleteProfile(_ name: String) {
        profiles.removeAll { $0.name == name }
        Self.store(profiles, "fanProfiles")
    }

    private func apply(_ i: Int) {
        guard let fan = fans.first(where: { $0.id == i }) else { return }
        switch rule(i) {
        case .auto: call { $0.setFanAuto(index: i, reply: $1) }
        case .constant(let rpm): force(i, FanMath.clamp(Int(min(rpm, 1e6)), min: fan.min, max: fan.max))
        case .sensor: follow()
        }
    }

    private func follow() {
        let now = Date()
        for fan in fans {
            guard case .sensor(let source, let start, let end) = rule(fan.id) else { continue }
            var f = followers[fan.id] ?? SensorFollower(now: now)
            switch f.step(temp: temperature(source), now: now, start: start, end: end, min: fan.min, max: fan.max) {
            case .set(let rpm): force(fan.id, rpm)
            case .keep: break
            case .auto:
                // Safety: a sensor that stops answering must not leave the fan stuck. Not saved, so a relaunch tries again.
                set(.auto, for: fan.id, save: false)
                notice = "\(name(source)) stopped reporting, so the fan is back on Automatic."
                continue
            }
            followers[fan.id] = f
        }
    }

    private func force(_ i: Int, _ rpm: Int) {
        forced = true
        call { $0.setFan(index: i, rpm: rpm, reply: $1) }
    }

    private func reapply() {
        followers = [:]
        for fan in fans where rule(fan.id) != .auto { apply(fan.id) }
    }

    /// The helper also resets on its own once Deck's connection closes or Deck crashes; this is the polite, immediate version.
    private func resetOnQuit() {
        guard forced, let c = helper,
              let proxy = c.synchronousRemoteObjectProxyWithErrorHandler({ _ in }) as? FanHelperProtocol else { return }
        proxy.resetAllFans { _ in }
    }

    /// Keeps one connection open while Deck controls a fan: the helper hands fans back when it closes.
    private func call(_ body: (FanHelperProtocol, @escaping (Bool) -> Void) -> Void) {
        if helper == nil {
            let c = NSXPCConnection(machServiceName: "com.nav.deck.helper", options: .privileged)
            c.remoteObjectInterface = NSXPCInterface(with: FanHelperProtocol.self)
            // The helper restarted (it hands fans back to automatic when it does): put the chosen speeds back.
            c.interruptionHandler = { DispatchQueue.main.async { MainActor.assumeIsolated { Fans.shared.reapply() } } }
            // Gone for good, and the helper resets fans when that happens. Show Automatic; the saved rule stays for next launch.
            c.invalidationHandler = { DispatchQueue.main.async { MainActor.assumeIsolated {
                let f = Fans.shared
                f.helper = nil; f.forced = false; f.followers = [:]
                f.rules = f.rules.map { _ in .auto }
                f.retime()
            } } }
            c.resume()
            helper = c
        }
        let done: (Bool) -> Void = { ok in DispatchQueue.main.async { MainActor.assumeIsolated { Fans.shared.failed = !ok } } }
        guard let proxy = helper?.remoteObjectProxyWithErrorHandler({ _ in done(false) }) as? FanHelperProtocol else { return done(false) }
        body(proxy, done)
    }

    // MARK: small helpers

    private static func load<T: Decodable>(_ key: String) -> T? {
        UserDefaults.standard.data(forKey: key).flatMap { try? JSONDecoder().decode(T.self, from: $0) }
    }

    private static func store<T: Encodable>(_ value: T, _ key: String) {
        UserDefaults.standard.set(try? JSONEncoder().encode(value), forKey: key)
    }

    private static func sysctl(_ name: String) -> String? {
        var size = 0
        guard sysctlbyname(name, nil, &size, nil, 0) == 0, size > 0 else { return nil }
        var buf = [CChar](repeating: 0, count: size)
        return sysctlbyname(name, &buf, &size, nil, 0) == 0 ? String(cString: buf) : nil
    }

    private static func sysctlInt(_ name: String) -> Int? {
        var v: Int32 = 0, size = MemoryLayout<Int32>.size
        return sysctlbyname(name, &v, &size, nil, 0) == 0 ? Int(v) : nil
    }
}

/// The fan half of DeckHelperProtocol (Sources/DeckHelper/main.swift). XPC matches by selector, so these must match it.
@objc(FanHelperProtocol) protocol FanHelperProtocol {
    func setFan(index: Int, rpm: Int, reply: @escaping (Bool) -> Void)
    func setFanAuto(index: Int, reply: @escaping (Bool) -> Void)
    func resetAllFans(reply: @escaping (Bool) -> Void)
}
