import Foundation

enum SensorGroup: String, CaseIterable { case cpu = "CPU", gpu = "GPU", battery = "Battery", storage = "Storage", other = "Other" }

struct Sensor: Identifiable, Equatable {
    let key: String          // SMC key, or "avg" / "max" for the two summaries
    let name: String
    let group: SensorGroup
    let labelled: Bool       // false: an SMC key nobody has named, shown as the raw key
    var id: String { key }
}

/// Friendly names for SMC temperature keys. Pure, so it's tested.
///
/// Mapping (core keys follow exelban/stats, MIT, Modules/Sensors/values.swift; Apple doesn't document any of it):
/// - CPU cores: a per-chip list of candidate keys, numbered in order and capped at the real core count
///   (sysctl hw.perflevel0/1.physicalcpu). Efficiency cores also fall back to any "Te.." key (M2 on macOS 26+).
///   M1  P Tp01 Tp05 Tp0D Tp0H Tp0L Tp0P Tp0X Tp0b · E Tp09 Tp0T
///   M2  P Tp01 Tp05 Tp09 Tp0D Tp0X Tp0b Tp0f Tp0j · E Tp1h Tp1t Tp1p Tp1l
///   M3  P Tf04 Tf09 Tf0A Tf0B Tf0D Tf0E Tf44 Tf49 Tf4A Tf4B Tf4D Tf4E · E Te05 Te0L Te0P Te0S
///   M4  P Tp01 Tp05 Tp09 Tp0D Tp0V Tp0Y Tp0b Tp0e · E Te05 Te0S Te09 Te0H
///   Intel TC1C…TC9C "CPU Core n"
/// - GPU: every "Tg.." key (plus M3's Tf1./Tf2. list), "GPU n".
/// - Battery: TB0T "Battery", TB1T/TB2T… "Battery Cell n".
/// - Storage: TH0x "SSD", other "TH.." keys "SSD n".
/// - Other: TW0P "Airport Proximity", Ts1P/TsOP "Palm Rest 1/2", TaLP/TaRF "Airflow Left/Right",
///   Intel TC0P/TC0D/TG0P/TG0D/TA0P/Tm0P. Everything else keeps its raw key in Other.
enum SensorMap {
    private static let cores: [String: (p: [String], e: [String])] = [
        "M1": (["Tp01", "Tp05", "Tp0D", "Tp0H", "Tp0L", "Tp0P", "Tp0X", "Tp0b"], ["Tp09", "Tp0T"]),
        "M2": (["Tp01", "Tp05", "Tp09", "Tp0D", "Tp0X", "Tp0b", "Tp0f", "Tp0j"], ["Tp1h", "Tp1t", "Tp1p", "Tp1l"]),
        "M3": (["Tf04", "Tf09", "Tf0A", "Tf0B", "Tf0D", "Tf0E", "Tf44", "Tf49", "Tf4A", "Tf4B", "Tf4D", "Tf4E"], ["Te05", "Te0L", "Te0P", "Te0S"]),
        "M4": (["Tp01", "Tp05", "Tp09", "Tp0D", "Tp0V", "Tp0Y", "Tp0b", "Tp0e"], ["Te05", "Te0S", "Te09", "Te0H"]),
    ]
    private static let m3GPU = ["Tf14", "Tf18", "Tf19", "Tf1A", "Tf24", "Tf28", "Tf29", "Tf2A"]
    private static let fixed: [String: (String, SensorGroup)] = [
        "TB0T": ("Battery", .battery), "TH0x": ("SSD", .storage),
        "TW0P": ("Airport Proximity", .other), "Ts1P": ("Palm Rest 1", .other), "TsOP": ("Palm Rest 2", .other),
        "TaLP": ("Airflow Left", .other), "TaRF": ("Airflow Right", .other),
        "TC0P": ("CPU Proximity", .cpu), "TC0D": ("CPU Die", .cpu), "TG0P": ("GPU Proximity", .gpu), "TG0D": ("GPU Die", .gpu),
        "TA0P": ("Ambient", .other), "Tm0P": ("Memory Proximity", .other),
    ]

    /// "Apple M2 Pro" → "M2"; Intel and unknown chips → nil.
    static func family(_ brand: String) -> String? {
        brand.split(separator: " ").first { $0.count == 2 && $0.hasPrefix("M") }.map(String.init)
    }

    /// Names every key once (call when the key list is known, not on every read).
    static func label(keys: [String], chip: String?, pCores: Int, eCores: Int) -> [String: Sensor] {
        let present = Set(keys)
        let sorted = keys.sorted()
        var out: [String: Sensor] = [:]
        func add(_ k: String, _ name: String, _ g: SensorGroup) {
            if out[k] == nil { out[k] = Sensor(key: k, name: name, group: g, labelled: true) }
        }
        func number(_ candidates: [String], cap: Int, _ title: String, _ g: SensorGroup) {
            var seen = Set<String>(), n = 0
            for k in candidates where present.contains(k) && out[k] == nil && seen.insert(k).inserted && n < cap {
                n += 1; add(k, "\(title) \(n)", g)
            }
        }
        let table = chip.flatMap { cores[$0] }
        number(table?.p ?? [], cap: pCores, "CPU Performance Core", .cpu)
        number((table?.e ?? []) + sorted.filter { $0.hasPrefix("Te") }, cap: eCores, "CPU Efficiency Core", .cpu)
        number((0...9).map { "TC\($0)C" }, cap: 99, "CPU Core", .cpu)
        for (k, v) in fixed where present.contains(k) { add(k, v.0, v.1) }
        number((chip == "M3" ? m3GPU : []) + sorted.filter { $0.hasPrefix("Tg") }, cap: 99, "GPU", .gpu)
        number(sorted.filter { $0.hasPrefix("TB") && $0.hasSuffix("T") }, cap: 99, "Battery Cell", .battery)
        number(sorted.filter { $0.hasPrefix("TH") }, cap: 99, "SSD", .storage)
        for k in keys where out[k] == nil { out[k] = Sensor(key: k, name: k, group: .other, labelled: false) }
        return out
    }

    /// Idle or unused sensors read 0, negative or nonsense.
    static func valid(_ v: Double?) -> Double? { v.flatMap { $0 > 1 && $0 < 130 ? $0 : nil } }

    /// CPU core average (named CPU sensors; any Tp/Te/TC key if none are named) and the hottest named sensor.
    static func summary(_ readings: [String: Double], labels: [String: Sensor]) -> (avg: Double?, max: Double?) {
        let valid = readings.compactMapValues(valid)
        var cpu = valid.filter { labels[$0.key]?.group == .cpu && labels[$0.key]?.labelled == true }.map(\.value)
        if cpu.isEmpty { cpu = valid.filter { ["Tp", "Te", "TC"].contains(String($0.key.prefix(2))) }.map(\.value) }
        let named = valid.filter { labels[$0.key]?.labelled == true }.map(\.value)
        return (cpu.isEmpty ? nil : cpu.reduce(0, +) / Double(cpu.count), named.max() ?? valid.values.max())
    }
}
