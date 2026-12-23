import XCTest
import CryptoKit
@testable import Deck

/// Deck Drop (docs/sync.md "Deck Drop"). The phone's DropTests.kt checks the same vector.
final class DropTests: XCTestCase {
    private let key = Data(0..<32)
    private let tid = "0123456789abcdef0123456789abcdef"

    func testVectorFromSyncDoc() {
        let k = DropCrypto.key(key)
        XCTAssertEqual(k.withUnsafeBytes { Data($0) }.map { String(format: "%02x", $0) }.joined(),
                       "72946d21a35abc9c867c0ee4e90a527bd8f14cdb6f5f193e531ba16cdf95bc28")
        let blob = DropCrypto.seal(Data("Deck Drop".utf8), index: 1, transfer: tid, key: k, nonce: try! AES.GCM.Nonce(data: Data(repeating: 7, count: 12)))
        XCTAssertEqual(blob.base64EncodedString(), "BwcHBwcHBwcHBwcHSVbcCeK5CwbTZFEZZax6giSS3wmgpwX9HA==")
        XCTAssertEqual(DropCrypto.open(blob, index: 1, transfer: tid, key: k), Data("Deck Drop".utf8))
    }

    func testOpenRejects() {
        let k = DropCrypto.key(key)
        let blob = DropCrypto.seal(Data("abc".utf8), index: 2, transfer: tid, key: k)
        XCTAssertNil(DropCrypto.open(blob, index: 3, transfer: tid, key: k), "pieces can't be reordered")
        XCTAssertNil(DropCrypto.open(blob, index: 2, transfer: String(tid.reversed()), key: k), "or moved to another transfer")
        XCTAssertNil(DropCrypto.open(blob, index: 2, transfer: tid, key: DropCrypto.key(Data(repeating: 9, count: 32))))
        XCTAssertNil(DropCrypto.open(blob, index: 2, transfer: tid, key: Link.enc(key)), "the mailbox key isn't the drop key")
        var tampered = blob
        tampered[13] ^= 1
        XCTAssertNil(DropCrypto.open(tampered, index: 2, transfer: tid, key: k))
    }

    func testSizes() {
        let p = Int64(DropCrypto.piece)
        XCTAssertEqual(DropCrypto.pieces(0), 1, "an empty file is one empty piece")
        XCTAssertEqual(DropCrypto.sealedSize(0), 28)
        // The server's MAX_TRANSFER counts the sealed size: just under 16 GiB of file fits, 16 GiB doesn't.
        XCTAssertTrue(DropCrypto.sealedSize((16 << 30) - (1 << 20)) <= DropCrypto.relayMax)
        XCTAssertFalse(DropCrypto.sealedSize(16 << 30) <= DropCrypto.relayMax)
        XCTAssertEqual(DropCrypto.sealedSize(p), p + 28)
        XCTAssertEqual(DropCrypto.sealedSize(p + 1), p + 1 + 56)
        XCTAssertEqual(DropCrypto.plainLength(1, size: p + 5), 5)
        XCTAssertEqual(DropCrypto.plainLength(0, size: p + 5), Int(p))
        XCTAssertEqual(DropCrypto.sealedOffset(2), 2 * (p + 28))
        // A sealed upload is the pieces back to back.
        let size = 2 * p + 3, total = (0..<DropCrypto.pieces(size)).map { Int64(DropCrypto.plainLength($0, size: size) + 28) }.reduce(0, +)
        XCTAssertEqual(total, DropCrypto.sealedSize(size))
        XCTAssertLessThan(DropCrypto.sealedSize(p), 8 << 20, "one piece fits the server's 8 MiB body")
    }

    func testTransferIds() {
        XCTAssertTrue(DropCrypto.validTransfer(tid))
        for bad in ["", tid.uppercased(), tid + "0", String(tid.dropLast()), "../" + String(tid.dropFirst(3)), String(tid.dropLast()) + "/"] {
            XCTAssertFalse(DropCrypto.validTransfer(bad), bad)
        }
    }

    func testDirectChunkFitsAFrame() {
        var s = DirectSession(linkKey: key)
        let frame = s.send(["type": "chunk", "data": Data(repeating: 0xff, count: DropCrypto.chunk).base64EncodedString()])
        XCTAssertLessThanOrEqual(frame.count - 4, Direct.maxFrame)
    }

    func testIncomingNamesAndClashes() throws {
        XCTAssertEqual(DropCrypto.name("../../Library/LaunchAgents/.evil.plist"), "evil.plist")
        XCTAssertEqual(DropCrypto.name("a/b\\c.pdf"), "b-c.pdf")
        XCTAssertEqual(DropCrypto.name(nil), "From phone")
        XCTAssertEqual(DropCrypto.name(".."), "From phone")
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let fm = FileManager.default
        XCTAssertEqual(fm.freeURL(in: dir, name: "report", ext: "pdf").lastPathComponent, "report.pdf")
        fm.createFile(atPath: dir.appendingPathComponent("report.pdf").path, contents: nil)
        XCTAssertEqual(fm.freeURL(in: dir, name: "report", ext: "pdf").lastPathComponent, "report 2.pdf")
        fm.createFile(atPath: dir.appendingPathComponent("report 2.pdf").path, contents: nil)
        XCTAssertEqual(fm.freeURL(in: dir, name: "report", ext: "pdf").lastPathComponent, "report 3.pdf")
    }

    func testScanCourseFiling() {
        let courses = ["M26EC2.102", "Physics"]
        XCTAssertEqual(Organizer.courseFolder(name: "EC2.102 notes.pdf", text: "", courses: courses), "M26EC2.102", "the name first")
        XCTAssertEqual(Organizer.courseFolder(name: "Scan 18 Dec 18.42.pdf", text: "Assignment 3\nEC2-102 Signals", courses: courses), "M26EC2.102",
                       "then the PDF's text")
        XCTAssertEqual(Organizer.courseFolder(name: "phys notes.pdf", text: "EC2.102", courses: courses), "Physics", "a name match beats the text")
        XCTAssertNil(Organizer.courseFolder(name: "Scan 18 Dec.pdf", text: "Shopping list", courses: courses), "no match: the folder itself")
        XCTAssertNil(Organizer.courseFolder(name: "EC2.102.pdf", text: "", courses: []))
    }
}
