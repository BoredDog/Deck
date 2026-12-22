import XCTest
@testable import Deck

final class FanRulesTests: XCTestCase {
    // Temperature keys this 13" M2 MacBook Pro (Mac14,7, macOS 27) reports with a live value.
    let m2 = ["TB0T", "TB1T", "TB2T", "TCHP", "TCMz", "TH0a", "TH0b", "TH0x", "TW0P", "Te04", "Te05", "Te06",
              "Tg0e", "Tg0f", "Tp01", "Tp05", "Tp09", "Tp0D", "Tp0b", "Tp0f", "Ts0P", "Ts1P", "TsOP", "Tz11"]

    func testFamily() {
        XCTAssertEqual(SensorMap.family("Apple M2"), "M2")
        XCTAssertEqual(SensorMap.family("Apple M1 Pro"), "M1")
        XCTAssertNil(SensorMap.family("Intel(R) Core(TM) i7-9750H CPU @ 2.60GHz"))
    }

    func testLabelsM2() {
        let l = SensorMap.label(keys: m2, chip: "M2", pCores: 4, eCores: 4)
        XCTAssertEqual(l["Tp01"]?.name, "CPU Performance Core 1")
        XCTAssertEqual(l["Tp0D"]?.name, "CPU Performance Core 4")
        XCTAssertEqual(l["Tp0b"]?.labelled, false)                 // past the 4 real P-cores: raw key, Other
        XCTAssertEqual(l["Tp0b"]?.group, .other)
        XCTAssertEqual(l["Te04"]?.name, "CPU Efficiency Core 1")   // M2 table keys absent, Te.. fallback
        XCTAssertEqual(l["Tg0f"]?.name, "GPU 2")
        XCTAssertEqual(l["TB0T"]?.name, "Battery")
        XCTAssertEqual(l["TB2T"]?.name, "Battery Cell 2")
        XCTAssertEqual(l["TH0x"]?.name, "SSD")
        XCTAssertEqual(l["TH0a"]?.group, .storage)
        XCTAssertEqual(l["TW0P"]?.name, "Airport Proximity")
        XCTAssertEqual(l["Tz11"]?.name, "Tz11")
        XCTAssertEqual(l.count, m2.count)
    }

    func testLabelsM1AndIntel() {
        let m1 = SensorMap.label(keys: ["Tp09", "Tp0T", "Tp01", "Tp05", "Tg05"], chip: "M1", pCores: 4, eCores: 4)
        XCTAssertEqual(m1["Tp09"]?.name, "CPU Efficiency Core 1")
        XCTAssertEqual(m1["Tp05"]?.name, "CPU Performance Core 2")
        let intel = SensorMap.label(keys: ["TC0P", "TC1C", "TC2C"], chip: nil, pCores: 0, eCores: 0)
        XCTAssertEqual(intel["TC2C"]?.name, "CPU Core 2")
        XCTAssertEqual(intel["TC0P"]?.group, .cpu)
    }

    func testSummary() {
        let l = SensorMap.label(keys: ["Tp01", "Tp05", "TB0T", "Tz11"], chip: "M2", pCores: 4, eCores: 4)
        let s = SensorMap.summary(["Tp01": 80, "Tp05": 60, "TB0T": 35, "Tz11": 120, "Tq": 0], labels: l)
        XCTAssertEqual(s.avg, 70)
        XCTAssertEqual(s.max, 80)                     // unnamed Tz11 doesn't count while named ones exist
        XCTAssertNil(SensorMap.summary([:], labels: l).avg)
        XCTAssertNil(SensorMap.valid(0)); XCTAssertNil(SensorMap.valid(200)); XCTAssertEqual(SensorMap.valid(40), 40)
    }

    func testCurve() {
        XCTAssertEqual(FanMath.curve(40, start: 50, end: 80, min: 1200, max: 7200), 1200)
        XCTAssertEqual(FanMath.curve(65, start: 50, end: 80, min: 1200, max: 7200), 4200)
        XCTAssertEqual(FanMath.curve(99, start: 50, end: 80, min: 1200, max: 7200), 7200)
        XCTAssertEqual(FanMath.curve(70, start: 70, end: 70, min: 1200, max: 7200), 7200)   // bad range: no divide by zero
    }

    func testHysteresisAndSmoothing() {
        var f = SensorFollower(now: Date(timeIntervalSince1970: 0))
        func step(_ t: Double, _ s: Double) -> SensorFollower.Step {
            f.step(temp: t, now: Date(timeIntervalSince1970: s), start: 50, end: 80, min: 1200, max: 7200)
        }
        XCTAssertEqual(step(65, 1), .set(4200))
        XCTAssertEqual(f.held, 65)
        XCTAssertEqual(step(63, 2), .keep)            // within 3 °C going down: held, no change
        XCTAssertEqual(f.held, 65)
        _ = step(60, 3)
        XCTAssertEqual(f.held, 63)                    // falls, but stays 3 °C above the reading
        XCTAssertEqual(step(80, 4), .set(5600))       // rising: half the gap per step (4000 → 7200), no jump
        XCTAssertEqual(f.held, 80)
    }

    func testClampAndSettle() {
        var f = SensorFollower(now: Date(timeIntervalSince1970: 0))
        var last: Int?
        for s in 1...20 {
            if case .set(let r) = f.step(temp: 120, now: Date(timeIntervalSince1970: Double(s)), start: 50, end: 80, min: 1199, max: 7199) { last = r }
        }
        XCTAssertEqual(last, 7199)                    // settles exactly at max, never above
        XCTAssertEqual(FanMath.clamp(99_999, min: 1199, max: 7199), 7199)
        XCTAssertEqual(FanMath.clamp(0, min: 1199, max: 7199), 1199)
    }

    func testFallbackAfterTenSeconds() {
        var f = SensorFollower(now: Date(timeIntervalSince1970: 0))
        func step(_ t: Double?, _ s: Double) -> SensorFollower.Step {
            f.step(temp: t, now: Date(timeIntervalSince1970: s), start: 50, end: 80, min: 1200, max: 7200)
        }
        XCTAssertEqual(step(60, 0), .set(3200))
        XCTAssertEqual(step(nil, 5), .keep)
        XCTAssertEqual(step(60, 6), .keep)            // a good reading resets the clock
        XCTAssertEqual(step(nil, 15), .keep)
        XCTAssertEqual(step(nil, 16), .auto)
    }

    func testProfilesAndCodable() throws {
        let p = FanProfile(name: "Mine", rules: [.constant(rpm: 3000), .auto])
        XCTAssertEqual(p.rule(0), .constant(rpm: 3000))
        XCTAssertEqual(p.rule(5), .auto)
        XCTAssertEqual(FanProfile(name: "x", rules: []).rule(0), .auto)
        XCTAssertEqual(FanProfile.builtIn.map(\.name), ["Automatic", "Quiet", "Balanced", "Max cooling"])
        let rules: [FanRule] = [.auto, .constant(rpm: 2400), .sensor(source: "avg", start: 50, end: 85)]
        XCTAssertEqual(try JSONDecoder().decode([FanRule].self, from: JSONEncoder().encode(rules)), rules)
    }

    func testReadout() {
        XCTAssertEqual(Fans.readout(temp: 61.6, rpm: 2400), "62° · 2400 rpm")
        XCTAssertEqual(Fans.readout(temp: 45, rpm: 0), "45° · fan off")
        XCTAssertEqual(Fans.readout(temp: nil, rpm: nil), "")
    }

    func testAppleBatteryHealth() {
        let json = #"{"SPPowerDataType":[{"_name":"spbattery_information","sppower_battery_health_info":{"sppower_battery_cycle_count":479,"sppower_battery_health_maximum_capacity":"83%"}}]}"#
        XCTAssertEqual(SystemMonitor.parseAppleHealth(Data(json.utf8)), 0.83)
        XCTAssertNil(SystemMonitor.parseAppleHealth(Data(#"{"SPPowerDataType":[]}"#.utf8)))
        XCTAssertNil(SystemMonitor.parseAppleHealth(Data("nope".utf8)))
    }

    func testFansButtonCyclesTheBuiltInModes() {
        XCTAssertEqual(["Automatic", "Quiet", "Balanced", "Max cooling"].map { FanProfile.next(after: $0).name },
                       ["Quiet", "Balanced", "Max cooling", "Automatic"])
        XCTAssertEqual(FanProfile.next(after: nil).name, "Automatic")        // a custom rule: back to Automatic
        XCTAssertEqual(FanProfile.next(after: "My preset").name, "Automatic")
        XCTAssertEqual(FanProfile.builtIn.map(\.short), ["Auto", "Quiet", "Balanced", "Max"])
    }
}
