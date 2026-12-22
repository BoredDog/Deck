import Foundation

/// What one fan does. Saved as JSON, so a chosen rule survives relaunch.
enum FanRule: Codable, Equatable {
    case auto
    case constant(rpm: Double)                                  // clamped to the fan's min…max when sent
    case sensor(source: String, start: Double, end: Double)    // source: an SMC key, "avg" or "max"

    var isSensor: Bool { if case .sensor = self { return true } else { return false } }
}

/// A named set of rules, one per fan; the last rule covers any extra fans.
struct FanProfile: Codable, Equatable, Identifiable {
    var name: String
    var rules: [FanRule]
    var id: String { name }

    func rule(_ fan: Int) -> FanRule { rules.isEmpty ? .auto : rules[min(fan, rules.count - 1)] }

    static let builtIn = [
        FanProfile(name: "Automatic", rules: [.auto]),
        FanProfile(name: "Quiet", rules: [.sensor(source: "avg", start: 65, end: 95)]),
        FanProfile(name: "Balanced", rules: [.sensor(source: "avg", start: 50, end: 85)]),
        FanProfile(name: "Max cooling", rules: [.constant(rpm: 99_999)]),   // clamps to the fan's max
    ]
}

extension FanMath {
    /// Linear fan curve: min RPM at or below `start`, max RPM at or above `end`.
    static func curve(_ t: Double, start: Double, end: Double, min lo: Double, max hi: Double) -> Double {
        guard end > start else { return t >= end ? hi : lo }
        return lo + Swift.max(0, Swift.min(1, (t - start) / (end - start))) * (hi - lo)
    }
}

/// Runs one sensor-based fan: 3 °C hysteresis on the way down, smoothing, and Auto after 10 s without a reading.
struct SensorFollower {
    static let hysteresis = 3.0, giveUp: TimeInterval = 10, minChange = 50

    enum Step: Equatable { case set(Int), keep, auto }

    private(set) var held: Double?     // temperature the curve uses: follows rises at once, falls only past 3 °C
    private(set) var smooth: Double?
    private var sent: Int?
    private var lastGood: Date

    init(now: Date = Date()) { lastGood = now }

    mutating func step(temp: Double?, now: Date, start: Double, end: Double, min lo: Double, max hi: Double) -> Step {
        guard let temp else { return now.timeIntervalSince(lastGood) >= Self.giveUp ? .auto : .keep }
        lastGood = now
        let h = Swift.min(Swift.max(held ?? temp, temp), temp + Self.hysteresis)
        held = h
        let target = FanMath.curve(h, start: start, end: end, min: lo, max: hi)
        // Half the gap per step; snap once close so it settles instead of creeping.
        var next = smooth.map { $0 + (target - $0) / 2 } ?? target
        if abs(target - next) < 25 { next = target }
        smooth = next
        let rpm = FanMath.clamp(Int(next.rounded()), min: lo, max: hi)
        if let sent, abs(rpm - sent) < Self.minChange { return .keep }
        sent = rpm
        return .set(rpm)
    }
}

extension FanProfile {
    /// One word, for the panels' Fans button and mode pills.
    var short: String {
        switch name { case "Automatic": "Auto"; case "Max cooling": "Max"; default: name }
    }

    /// The built-in mode after `current` (a preset's name), for the Fans button: Automatic after the last, or after a custom one.
    static func next(after current: String?) -> FanProfile {
        let i = builtIn.firstIndex { $0.name == current }.map { $0 + 1 } ?? 0
        return builtIn[i % builtIn.count]
    }
}
