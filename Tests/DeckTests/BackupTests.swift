import XCTest
@testable import Deck

final class BackupTests: XCTestCase {
    func testDeviceName() {
        XCTAssertEqual(BackupUpload.device("Nav’s MacBook Pro"), "Navs MacBook Pro")
        XCTAssertEqual(BackupUpload.device("José's  Mac/Studio"), "Joses MacStudio")
        XCTAssertEqual(BackupUpload.device(".hidden"), "hidden")
        XCTAssertEqual(BackupUpload.device("💻"), "Mac")
        XCTAssertEqual(BackupUpload.device(String(repeating: "a", count: 50)).count, 40)
    }

    func testFileName() {
        XCTAssertEqual(BackupUpload.fileName("report.pdf"), "report.pdf")
        XCTAssertEqual(BackupUpload.fileName("report.pdf", copy: 2), "report (2).pdf")
        XCTAssertEqual(BackupUpload.fileName("notes", copy: 3), "notes (3)")
        XCTAssertEqual(BackupUpload.fileName(".bashrc"), "bashrc")
        XCTAssertEqual(BackupUpload.fileName(".."), "file")
        XCTAssertEqual(BackupUpload.fileName("a/b\\c.txt"), "b-c.txt")   // last path part only
        XCTAssertEqual(BackupUpload.fileName("tab\there.txt"), "tab-here.txt")
        let long = BackupUpload.fileName(String(repeating: "x", count: 300) + ".jpeg", copy: 12)
        XCTAssertEqual(long.unicodeScalars.count, 200)
        XCTAssertTrue(long.hasSuffix("x (12).jpeg"))
        // Bytes, not characters: 2-byte "é" and 4-byte emoji stop at 250 bytes, whole characters, extension kept.
        for s in [String(repeating: "é", count: 200) + ".jpg", String(repeating: "😀", count: 100) + ".heic"] {
            let n = BackupUpload.fileName(s, copy: 3)
            XCTAssertLessThanOrEqual((n + ".part").utf8.count, 255, n)
            XCTAssertTrue(n.hasSuffix(" (3)" + "." + (s as NSString).pathExtension))
            XCTAssertEqual(String(decoding: Array(n.utf8), as: UTF8.self), n)
        }
        XCTAssertEqual(BackupUpload.fileName("clip.part"), "clip_part")
        XCTAssertEqual(BackupUpload.fileName("clip.part", copy: 2), "clip (2)_part")
        XCTAssertEqual(BackupUpload.day(Date(timeIntervalSince1970: 1_797_000_000)).count, 10)
    }

    func testChunkPlan() {
        let m = BackupUpload.chunkSize
        XCTAssertEqual(BackupUpload.chunk(at: 0, total: 5), 0..<5)
        XCTAssertEqual(BackupUpload.chunk(at: 0, total: 20 * 1024 * 1024), 0..<m)
        XCTAssertEqual(BackupUpload.chunk(at: 2 * m, total: 2 * m + 5), 2 * m..<2 * m + 5)
        XCTAssertEqual(m, 4 << 20)   // headroom under the server's 8 MiB body cap
        XCTAssertEqual(BackupUpload.chunk(at: 3, total: 10), 3..<10)   // resume from the server's size
        XCTAssertNil(BackupUpload.chunk(at: 10, total: 10))
        XCTAssertNil(BackupUpload.chunk(at: 12, total: 10))
    }

    func testQueryEncoding() {
        XCTAssertEqual(BackupUpload.query([("path", "Shared/a+b c&d=e.pdf")]), "path=Shared%2Fa%2Bb%20c%26d%3De.pdf")
    }
}
