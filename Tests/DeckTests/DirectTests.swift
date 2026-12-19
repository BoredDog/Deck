import XCTest
import CryptoKit
@testable import Deck

/// The direct same-Wi-Fi link (docs/sync.md "Direct link"). The phone's DirectTests.kt checks the same vectors.
final class DirectTests: XCTestCase {
    private let key = Data(0..<32)
    private let challenge = Data(repeating: 1, count: 32)
    private func hex(_ d: Data) -> String { d.map { String(format: "%02x", $0) }.joined() }

    func testVectorsFromSyncDoc() {
        XCTAssertEqual(hex(Direct.key(key)), "76c6190475f9f21da2371715be66bcb2dea1d05faf983dad93e3c43b271e5399")
        XCTAssertEqual(Direct.serviceName(key), "Deck c15571d3")
        let s = Direct.session(key, challenge: challenge)
        XCTAssertEqual(s.withUnsafeBytes { hex(Data($0)) }, "3ab085d220f49e8e1045b5d53e95c09bd95157d3bbadce8e12f780f6eec28659")
        let hello = Direct.seal(Data(#"{"type":"hello"}"#.utf8), seq: 0, key: s, dir: "p2m", nonce: try! AES.GCM.Nonce(data: Data(repeating: 7, count: 12)))
        XCTAssertEqual(hello.base64EncodedString(), "BwcHBwcHBwcHBwcHsdgiKmSCLbDIA/AKnIsCWMV9cqhaMVmRxhrRc7QynONoRQbuojQ69A==")
        let ok = Data(base64Encoded: "CQkJCQkJCQkJCQkJru2Us541wuqpP9j4zEyzsrErVlc4IQc754QcIgrmEEf7/jerPA==")!
        XCTAssertEqual(Direct.open(ok, seq: 0, key: s, dir: "m2p"), Data(#"{"type":"ok"}"#.utf8))
    }

    func testOpenRejects() {
        let s = Direct.session(key, challenge: challenge)
        let blob = Direct.seal(Data("{}".utf8), seq: 3, key: s, dir: "p2m")
        XCTAssertEqual(Direct.open(blob, seq: 3, key: s, dir: "p2m"), Data("{}".utf8))
        XCTAssertNil(Direct.open(blob, seq: 2, key: s, dir: "p2m"), "a replayed or skipped sequence number")
        XCTAssertNil(Direct.open(blob, seq: 3, key: s, dir: "m2p"), "reflected back to its sender")
        XCTAssertNil(Direct.open(blob, seq: 3, key: Direct.session(key, challenge: Data(repeating: 2, count: 32)), dir: "p2m"), "another connection")
        XCTAssertNil(Direct.open(blob, seq: 3, key: Direct.session(Data(repeating: 9, count: 32), challenge: challenge), dir: "p2m"), "another link key")
        var tampered = blob
        tampered[15] ^= 1
        XCTAssertNil(Direct.open(tampered, seq: 3, key: s, dir: "p2m"))
        XCTAssertNil(Direct.open(blob.prefix(20), seq: 3, key: s, dir: "p2m"))
    }

    func testFraming() {
        let f = Direct.frame(Data([1, 2, 3]))
        XCTAssertEqual(f, Data([0, 0, 0, 3, 1, 2, 3]))
        XCTAssertEqual(Direct.length(Data([0, 1, 0, 0])), 65_536)
    }

    /// A phone's side, as Remote on Android does it.
    private struct Phone {
        let s: SymmetricKey
        var seq: UInt64 = 0
        init(key: Data, challenge: Data) { s = Direct.session(key, challenge: challenge) }
        mutating func seal(_ json: String) -> Data { defer { seq += 1 }; return Direct.seal(Data(json.utf8), seq: seq, key: s, dir: "p2m") }
    }

    func testSessionHandshakeAndOrder() {
        var mac = DirectSession(linkKey: key, challenge: challenge)
        var phone = Phone(key: key, challenge: challenge)
        XCTAssertFalse(mac.authed)
        XCTAssertEqual(mac.limit, Direct.maxHello)
        let hello = phone.seal(#"{"type":"hello"}"#)
        XCTAssertEqual(mac.receive(hello)?["type"] as? String, "hello")
        XCTAssertTrue(mac.authed)
        XCTAssertEqual(mac.limit, Direct.maxFrame)
        XCTAssertNil(mac.receive(hello), "the hello again: replayed")
        let move = phone.seal(#"{"type":"move","dx":3,"dy":-2}"#)
        XCTAssertEqual(mac.receive(move)?["dx"] as? Int, 3)

        // The Mac's replies open on the phone in order.
        let first = mac.send(["type": "ok"]), second = mac.send(["type": "state"])
        XCTAssertEqual(Direct.length(first), first.count - 4)
        XCTAssertNotNil(Direct.open(first.dropFirst(4), seq: 0, key: phone.s, dir: "m2p"))
        XCTAssertNil(Direct.open(second.dropFirst(4), seq: 0, key: phone.s, dir: "m2p"))
        XCTAssertNotNil(Direct.open(second.dropFirst(4), seq: 1, key: phone.s, dir: "m2p"))
    }

    func testSessionRejectsWithoutProof() {
        var mac = DirectSession(linkKey: key, challenge: challenge)
        var phone = Phone(key: key, challenge: challenge)
        XCTAssertNil(mac.receive(phone.seal(#"{"type":"move","dx":1,"dy":1}"#)), "anything before hello")

        var mac2 = DirectSession(linkKey: key, challenge: challenge)
        var stranger = Phone(key: Data(repeating: 5, count: 32), challenge: challenge)
        XCTAssertNil(mac2.receive(stranger.seal(#"{"type":"hello"}"#)), "wrong key")
        XCTAssertFalse(mac2.authed)

        // A hello recorded from an earlier connection doesn't open under a new challenge.
        var old = Phone(key: key, challenge: Data(repeating: 3, count: 32))
        var mac3 = DirectSession(linkKey: key)
        XCTAssertNil(mac3.receive(old.seal(#"{"type":"hello"}"#)))

        var mac4 = DirectSession(linkKey: key, challenge: challenge)
        var big = Phone(key: key, challenge: challenge)
        XCTAssertNil(mac4.receive(big.seal(#"{"type":"hello","pad":""# + String(repeating: "x", count: 5000) + #""}"#)), "too big before the handshake")
        XCTAssertEqual(DirectSession(linkKey: key).challenge.count, 32)
        XCTAssertNotEqual(DirectSession(linkKey: key).challenge, DirectSession(linkKey: key).challenge)
    }

    func testSlideKeys() {
        XCTAssertEqual(RemoteInput.slideKey("next", app: nil), .init(code: 124, flags: []))
        XCTAssertEqual(RemoteInput.slideKey("previous", app: "com.apple.iWork.Keynote"), .init(code: 123, flags: []))
        XCTAssertEqual(RemoteInput.slideKey("end", app: nil), .init(code: 53, flags: []))
        XCTAssertEqual(RemoteInput.slideKey("start", app: "com.apple.iWork.Keynote"), .init(code: 35, flags: [.maskAlternate, .maskCommand]))
        XCTAssertEqual(RemoteInput.slideKey("start", app: "com.microsoft.Powerpoint"), .init(code: 36, flags: [.maskShift, .maskCommand]))
        XCTAssertEqual(RemoteInput.slideKey("start", app: "com.google.Chrome"), .init(code: 36, flags: [.maskCommand]))
        XCTAssertNil(RemoteInput.slideKey("jump", app: nil))
    }

    func testPointerStaysOnScreen() {
        let screens = [CGRect(x: 0, y: 0, width: 1000, height: 800), CGRect(x: 1000, y: 0, width: 500, height: 400)]
        XCTAssertEqual(RemoteInput.moved(CGPoint(x: 10, y: 10), dx: 5, dy: 5, screens: screens), CGPoint(x: 15, y: 15))
        XCTAssertEqual(RemoteInput.moved(CGPoint(x: 990, y: 100), dx: 50, dy: 0, screens: screens), CGPoint(x: 1040, y: 100), "onto the second screen")
        XCTAssertEqual(RemoteInput.moved(CGPoint(x: 10, y: 10), dx: -50, dy: -50, screens: screens), CGPoint(x: 0, y: 0))
        XCTAssertEqual(RemoteInput.moved(CGPoint(x: 1200, y: 300), dx: 0, dy: 300, screens: screens), CGPoint(x: 1200, y: 399))
    }

    func testSlidesOpDecodes() throws {
        func op(_ json: String) throws -> Link.Op? { try JSONDecoder().decode(Link.Incoming.self, from: Data(json.utf8)).op }
        XCTAssertEqual(try op(#"{"id":"a","type":"slides.next"}"#), .slides("next"))
        XCTAssertEqual(try op(#"{"id":"a","type":"slides.end"}"#), .slides("end"))
        XCTAssertNil(try op(#"{"id":"a","type":"slides.jump"}"#))
        XCTAssertTrue(Link.Op.slides("start").live)
    }

    func testShortcutKeys() {
        XCTAssertEqual(RemoteInput.shortcut("c", mods: ["cmd"]), .init(code: 8, flags: .maskCommand))
        XCTAssertEqual(RemoteInput.shortcut("Z", mods: ["cmd"]), .init(code: 6, flags: [.maskCommand, .maskShift]))
        XCTAssertEqual(RemoteInput.shortcut("tab", mods: ["ctrl", "nonsense"]), .init(code: 48, flags: .maskControl))
        XCTAssertNil(RemoteInput.shortcut("é", mods: ["cmd"]))
    }
}
