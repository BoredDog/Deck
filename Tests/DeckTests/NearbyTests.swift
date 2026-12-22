import XCTest
@testable import Deck

final class NearbyTests: XCTestCase {
    private let k = Data(0..<32)

    func testTokenVectorsFromSyncDoc() {
        func hex(_ d: Data) -> String { d.map { String(format: "%02x", $0) }.joined() }
        XCTAssertEqual(hex(Near.key(k).withUnsafeBytes { Data($0) }), "cb390ed310f0dc465ae175f7b4fbaaf9eef38cc17ec51098abebf608931bc9ab")
        XCTAssertEqual(hex(Near.token(k, window: 2_944_000)), "202facd78d3743c0")
        XCTAssertEqual(hex(Near.token(k, window: 2_944_001)), "05c1c204e6a2d080")
    }

    func testTokenAcceptsOneWindowEitherSideOnly() {
        let now = Date(timeIntervalSince1970: 2_944_000 * 600 + 300)
        XCTAssertEqual(Near.window(now), 2_944_000)
        for w: Int64 in [2_943_999, 2_944_000, 2_944_001] { XCTAssertTrue(Near.valid(Near.token(k, window: w), linkKey: k, now: now)) }
        XCTAssertFalse(Near.valid(Near.token(k, window: 2_943_998), linkKey: k, now: now))   // replayed too late
        XCTAssertFalse(Near.valid(Near.token(Data(repeating: 1, count: 32), window: 2_944_000), linkKey: k, now: now))   // another link
        XCTAssertFalse(Near.valid(Data([1, 2, 3]), linkKey: k, now: now))
    }

    func testLocksOnlyAfterGraceAndOnlyOnceSeen() {
        let t0 = Date(timeIntervalSince1970: 1000)
        var p = Presence(threshold: -80)
        // Never seen since unlock: never locks, however long.
        XCTAssertFalse(p.shouldLock(at: t0 + 3600))
        p.heard(rssi: -90, at: t0)   // too weak to arm
        XCTAssertFalse(p.shouldLock(at: t0 + 3600))
        p.heard(rssi: -60, at: t0 + 20)
        XCTAssertTrue(p.seen)
        XCTAssertFalse(p.shouldLock(at: t0 + 79))
        XCTAssertTrue(p.shouldLock(at: t0 + 80))
    }

    func testWeakSignalCountsAsGone() {
        let t0 = Date(timeIntervalSince1970: 1000)
        var p = Presence(threshold: -80)
        p.heard(rssi: -60, at: t0)
        // Walking away: still heard, but the smoothed signal sinks under the threshold.
        for i in 1...70 { p.heard(rssi: -95, at: t0 + Double(i)) }
        XCTAssertTrue(p.shouldLock(at: t0 + 70))
        // One weak blip among strong ones doesn't drop the average under.
        var q = Presence(threshold: -80)
        for i in 0..<10 { q.heard(rssi: -65, at: t0 + Double(i)) }
        q.heard(rssi: -95, at: t0 + 10)
        XCTAssertEqual(q.lastNear, t0 + 10)
    }

    func testPausesAndUnlockRearm() {
        let t0 = Date(timeIntervalSince1970: 1000)
        var p = Presence(threshold: -80)
        p.heard(rssi: -60, at: t0)
        p.pause(.asleep)
        XCTAssertFalse(p.shouldLock(at: t0 + 300))
        // Waking gives a fresh grace period instead of locking at once.
        p.resume(.asleep, at: t0 + 300)
        XCTAssertFalse(p.shouldLock(at: t0 + 310))
        XCTAssertFalse(p.shouldLock(at: t0 + 340))
        XCTAssertTrue(p.shouldLock(at: t0 + 360))
        // Locked, then unlocked with the phone away: not armed until the phone is seen again.
        p.pause(.locked)
        p.resume(.locked, at: t0 + 400)
        XCTAssertFalse(p.shouldLock(at: t0 + 4000))
        p.heard(rssi: -60, at: t0 + 4000)
        XCTAssertTrue(p.shouldLock(at: t0 + 4060))
        p.pause(.bluetooth)
        XCTAssertFalse(p.shouldLock(at: t0 + 5000))
    }

    func testUnknownSignalIgnored() {
        var p = Presence(threshold: -80)
        p.heard(rssi: 127, at: .now)
        XCTAssertFalse(p.seen)
    }
}
