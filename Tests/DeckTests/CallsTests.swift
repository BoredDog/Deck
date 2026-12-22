import XCTest
@testable import Deck

final class CallsTests: XCTestCase {
    private let now = Date(timeIntervalSince1970: 1_000_000)

    func testHandsFreeRingingActiveEnded() {
        var s = CallState()
        s.apply(.hfConnected(true), now: now)
        s.apply(.hfRinging(number: nil), now: now)
        s.apply(.hfRinging(number: "+91 98765 43210"), now: now)
        XCTAssertEqual(s.call, PhoneCall(phase: .ringing, number: "+91 98765 43210"))
        XCTAssertEqual(s.call?.title, "+91 98765 43210")
        s.apply(.hfActive(true), now: now + 3)
        XCTAssertEqual(s.call?.phase, .active)
        XCTAssertEqual(s.call?.since, now + 3)
        s.apply(.hfSetupEnded, now: now + 3)
        XCTAssertNotNil(s.call, "callsetup=0 after answering doesn't end an active call")
        s.apply(.hfAudio(onMac: false), now: now + 5)
        XCTAssertEqual(s.call?.onMac, false)
        s.apply(.hfActive(false), now: now + 60)
        XCTAssertNil(s.call)
    }

    func testMissedCallAndDisconnectClear() {
        var s = CallState()
        s.apply(.hfConnected(true), now: now)
        s.apply(.hfRinging(number: "123456789"), now: now)
        s.apply(.hfSetupEnded, now: now + 30)
        XCTAssertNil(s.call, "rang out or declined")
        s.apply(.hfActive(true), now: now)
        s.apply(.hfConnected(false), now: now)
        XCTAssertNil(s.call)
        XCTAssertFalse(s.handsFree)
    }

    func testForwardedOnlyNamesTheHandsFreeCall() {
        var s = CallState()
        s.apply(.hfConnected(true), now: now)
        s.apply(.hfRinging(number: "+919876543210"), now: now)
        s.apply(.ring(key: "k", name: "Mum", number: "098765 43210"), now: now + 1)
        XCTAssertEqual(s.call?.name, "Mum")
        XCTAssertTrue(s.call?.handsFree == true, "one call, not a second alert")
        s.apply(.end(key: "k"), now: now + 2)
        XCTAssertNotNil(s.call, "the forwarded end doesn't end the hands-free call")
    }

    func testForwardedNameArrivingFirstIsUsed() {
        var s = CallState()
        s.apply(.hfConnected(true), now: now)
        s.apply(.ring(key: "k", name: "Sam", number: nil), now: now)
        XCTAssertNil(s.call, "hands-free rings it")
        s.apply(.hfRinging(number: "555 0100 2000"), now: now + 1)
        XCTAssertEqual(s.call?.name, "Sam")
        s.apply(.fallback(key: "k"), now: now + 2)
        XCTAssertTrue(s.call?.handsFree == true)
    }

    func testOldHintAndOtherNumberDontName() {
        var s = CallState()
        s.apply(.hfConnected(true), now: now)
        s.apply(.ring(key: "k", name: "Sam", number: "111111111"), now: now)
        s.apply(.hfRinging(number: "222222222"), now: now + 1)
        XCTAssertNil(s.call?.name)
        s = CallState()
        s.apply(.hfConnected(true), now: now)
        s.apply(.ring(key: "k", name: "Sam", number: nil), now: now)
        s.apply(.hfRinging(number: "222222222"), now: now + 120)
        XCTAssertNil(s.call?.name, "a hint over a minute old is dropped")
    }

    func testFallbackWhenHandsFreeNeverRings() {
        var s = CallState()
        s.apply(.hfConnected(true), now: now)
        s.apply(.ring(key: "k", name: "Sam", number: nil), now: now)
        s.apply(.fallback(key: "k"), now: now + 2)
        XCTAssertEqual(s.call, PhoneCall(phase: .ringing, name: "Sam", key: "k"))
        s.apply(.hfRinging(number: nil), now: now + 3)
        XCTAssertEqual(s.call?.name, "Sam")
        XCTAssertTrue(s.call?.handsFree == true, "hands-free takes the call over, keeping the name")
    }

    func testForwardedOnlyWithoutHandsFree() {
        var s = CallState()
        s.apply(.ring(key: "k", name: "  ", number: "12345"), now: now)
        XCTAssertEqual(s.call, PhoneCall(phase: .ringing, number: "12345", key: "k"))
        XCTAssertFalse(s.call!.handsFree)
        s.apply(.ring(key: "other", name: "B", number: nil), now: now)
        XCTAssertEqual(s.call?.key, "k", "the first call stays")
        s.apply(.end(key: "other"), now: now)
        XCTAssertNotNil(s.call)
        s.apply(.end(key: "k"), now: now)
        XCTAssertNil(s.call)
        s.apply(.hfActive(false), now: now)
        s.apply(.hfAudio(onMac: false), now: now)
        XCTAssertNil(s.call)
    }

    func testTitlesAndClock() {
        XCTAssertEqual(PhoneCall(phase: .ringing).title, "Incoming call")
        XCTAssertEqual(PhoneCall(phase: .active).title, "Call")
        XCTAssertEqual(PhoneCall.clock(42), "0:42")
        XCTAssertEqual(PhoneCall.clock(725), "12:05")
        XCTAssertEqual(PhoneCall.clock(3729), "1:02:09")
        XCTAssertEqual(PhoneCall.clock(-3), "0:00")
        XCTAssertTrue(CallState.same("+91 98765-43210", "9876543210"))
        XCTAssertFalse(CallState.same("9876543210", "9876543211"))
        XCTAssertTrue(CallState.same(nil, "9876543210"))
    }

    func testIslandPutsACallFirstAndRingingOverAlerts() {
        let ring = PhoneCall(phase: .ringing, name: "Mum")
        XCTAssertEqual(IslandActivity.pick(call: ring, focus: ("1:00", 0.5, false, false), music: ("Song", nil), downloads: [], next: nil, now: now), .call(ring))
        XCTAssertTrue(IslandActivity.call(ring).ringing)
        let alert = IslandAlert(kind: .text, title: "Sam", body: "hi")
        XCTAssertEqual(IslandGeometry.size(activity: .call(ring), alert: alert, expanded: false, inline: 300), CGSize(width: 320, height: 44))
        let active = PhoneCall(phase: .active, since: now)
        XCTAssertFalse(IslandActivity.call(active).ringing)
        XCTAssertEqual(IslandGeometry.size(activity: .call(active), alert: nil, expanded: true), CGSize(width: 340, height: 96))
    }

    func testForwardedMessageDecodeAndStaleness() {
        let plain = Data(#"{"v":1,"id":"x","at":999000000,"from":"phone","type":"call.ring","key":"0|com.google.android.dialer|1","name":"Mum","number":"+91 98765 43210"}"#.utf8)
        let c = Companion.call(plain)
        XCTAssertEqual(c?.key, "0|com.google.android.dialer|1")
        XCTAssertEqual(c?.name, "Mum")
        XCTAssertEqual(c?.number, "+91 98765 43210")
        XCTAssertNil(Companion.call(Data(#"{"type":"call.end"}"#.utf8)))
        XCTAssertTrue(Calls.ringing(at: c?.at, now: Date(timeIntervalSince1970: 999_000 + 10)))
        XCTAssertFalse(Calls.ringing(at: c?.at, now: Date(timeIntervalSince1970: 999_000 + 60)), "waited in the mailbox: long over")
        XCTAssertTrue(Calls.ringing(at: nil, now: now))
    }

    /// The delegate's methods must match IOBluetooth's selectors exactly, or they are never called.
    func testHandsFreeDelegateAnswersEverySelector() {
        for sel in ["handsFree:connected:", "handsFree:disconnected:", "handsFree:scoConnectionOpened:", "handsFree:scoConnectionClosed:",
                    "handsFree:isCallActive:", "handsFree:callSetupMode:", "handsFree:incomingCallFrom:", "handsFree:currentCall:",
                    "handsFree:ringAttempt:", "handsFree:isServiceAvailable:"] {
            XCTAssertTrue(HandsFreeDelegate.instancesRespond(to: NSSelectorFromString(sel)), sel)
        }
    }
}
