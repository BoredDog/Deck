import XCTest
import Network
@testable import Deck

final class LinkTests: XCTestCase {
    private let key = Data(0..<32)
    private let time = "1794907800"
    private let body = Data(#"{"ops":[]}"#.utf8)
    private var at: Date { Date(timeIntervalSince1970: 1_794_907_800) }

    func testVectorFromSyncDoc() {
        XCTAssertEqual(Link.base64url(key), "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8")
        XCTAssertEqual(Link.signature(key: key, time: time, body: body), "6a0da27f44e8c682ec9a691f34d1543b8e6bed5183e6356c0e2c4c6ac88f3d11")
    }

    func testTimeWindowAndSignature() {
        let sig = Link.signature(key: key, time: time, body: body)
        XCTAssertTrue(Link.verify(key: key, time: time, sig: sig, body: body, now: at))
        XCTAssertTrue(Link.verify(key: key, time: time, sig: sig, body: body, now: at + 300))
        XCTAssertFalse(Link.verify(key: key, time: time, sig: sig, body: body, now: at + 301))
        XCTAssertFalse(Link.verify(key: key, time: time, sig: sig, body: body, now: at - 301))
        XCTAssertFalse(Link.verify(key: key, time: time, sig: sig, body: Data(#"{"ops":[1]}"#.utf8), now: at))
        XCTAssertFalse(Link.verify(key: Data(repeating: 1, count: 32), time: time, sig: sig, body: body, now: at))
        XCTAssertFalse(Link.verify(key: key, time: time, sig: "zz", body: body, now: at))
    }

    func testAddressFilter() {
        XCTAssertTrue(Link.isTailscale(NWEndpoint.Host("100.64.0.1")))
        XCTAssertTrue(Link.isTailscale(NWEndpoint.Host("100.127.255.254")))
        XCTAssertFalse(Link.isTailscale(NWEndpoint.Host("100.128.0.1")))
        XCTAssertFalse(Link.isTailscale(NWEndpoint.Host("192.168.1.5")))
        XCTAssertTrue(Link.isTailscale(NWEndpoint.Host("fd7a:115c:a1e0::1")))
        XCTAssertFalse(Link.isTailscale(NWEndpoint.Host("fd7a:115c:a1e1::1")))
        XCTAssertTrue(Link.isTailscale(NWEndpoint.Host("::ffff:100.64.0.1")))
    }

    func testDeadlineKey() {
        XCTAssertEqual(Link.key(sourceUID: "uid-1", title: "Essay", due: at), "uid-1")
        XCTAssertEqual(Link.key(sourceUID: nil, title: "Essay", due: at.addingTimeInterval(0.7)), "Essay|1794907800")
    }

    private func ops(_ json: String) throws -> [Link.Incoming] {
        try JSONDecoder().decode(Link.Body.self, from: Data(json.utf8)).ops
    }

    func testOpsDecodeAndSkipBadOnes() throws {
        let list = try ops("""
        {"ops":[{"id":"1","type":"note","text":"call mum"},
                {"id":"2","type":"task.add","title":"Milk","due":1794907800000,"hasTime":true},
                {"id":"3","type":"task.add","title":"Undated","due":null,"hasTime":false},
                {"id":"4","type":"teleport","to":"mars"},
                {"id":"5","type":"task.done"},
                {"id":"6","type":"deadline.progress","key":"k","progress":"done"},
                {"id":"7","type":"deadline.progress","key":"k","progress":"maybe"},
                {"id":"8","type":"focus.start","minutes":"lots"},
                {"id":"9","type":"focus.start","minutes":25},
                {"id":"10","type":"deadline.add","title":"Exam","course":"CS1","due":1794907800000,"kind":"exam"},
                {"id":"11","type":"focus.stop"},
                "not an object"]}
        """)
        var seen: [String] = []
        XCTAssertEqual(Link.fresh(list, seen: &seen), [
            .note("call mum"), .taskAdd(title: "Milk", due: at, hasTime: true), .taskAdd(title: "Undated", due: nil, hasTime: false),
            .deadlineProgress(key: "k", progress: "done"), .focusStart(25),
            .deadlineAdd(title: "Exam", course: "CS1", due: at, kind: "exam"), .focusStop,
        ])
    }

    func testOpIdDedupe() throws {
        let list = try ops(#"{"ops":[{"id":"a","type":"focus.stop"},{"id":"a","type":"focus.stop"},{"type":"focus.stop"}]}"#)
        var seen: [String] = []
        XCTAssertEqual(Link.fresh(list, seen: &seen), [.focusStop], "a repeat and an op without an id are skipped")
        XCTAssertEqual(Link.fresh(list, seen: &seen), [], "resent after a lost reply")
        seen = (0..<1000).map(String.init)
        _ = Link.fresh(try ops(#"{"ops":[{"id":"new","type":"focus.stop"}]}"#), seen: &seen)
        XCTAssertEqual(seen.count, 1000)
        XCTAssertEqual(seen.first, "1")
        XCTAssertEqual(seen.last, "new")
    }

    func testSnapshotShape() throws {
        let cal = Calendar.current
        let soon = at + 3600, far = at + 30 * 86_400
        let tasks = [PlanTask(id: "far", title: "Far", due: far, done: false), PlanTask(id: "none", title: "None", due: nil, done: false),
                     PlanTask(id: "soon", title: "Soon", due: soon, done: false, hasTime: true)]
        let old = Deadline(title: "Old", due: at - 10 * 86_400)
        let next = Deadline(title: "Essay", course: "CS1", due: at + 86_400)
        let done = Deadline(title: "Lab", due: at - 86_400)
        done.done = true
        done.sourceUID = "moodle-1"
        let snap = Link.snapshot(now: at, mac: "Mac", tasks: tasks, deadlines: [next, old, done], inbox: "# Inbox\n\n- a\n- b\n\n- c\n- d\n- e\n- f\n",
                                 focus: .init(running: true, paused: false, rest: false, remaining: 1500),
                                 sessions: [(at, 25), (at - 60, 25), (cal.date(byAdding: .day, value: -1, to: at)!, 25)])
        let json = try JSONSerialization.jsonObject(with: JSONSerialization.data(withJSONObject: snap)) as! [String: Any]
        XCTAssertEqual(Set(json.keys), ["at", "mac", "tasks", "deadlines", "inbox", "focus"])
        XCTAssertEqual(json["at"] as? Int64, 1_794_907_800_000)

        let t = json["tasks"] as! [[String: Any]]
        XCTAssertEqual(t.map { $0["id"] as! String }, ["soon", "none"], "dated within 7 days first, then undated")
        XCTAssertEqual(Set(t[0].keys), ["id", "title", "due", "hasTime"])
        XCTAssertTrue(t[1]["due"] is NSNull)

        let d = json["deadlines"] as! [[String: Any]]
        XCTAssertEqual(d.map { $0["key"] as! String }, ["moodle-1", "Essay|\(Int(at.timeIntervalSince1970) + 86_400)"])
        XCTAssertEqual(Set(d[0].keys), ["key", "title", "course", "courseName", "due", "kind", "progress"])
        XCTAssertEqual(d[0]["progress"] as? String, "done")

        XCTAssertEqual(json["inbox"] as? [String], ["- b", "- c", "- d", "- e", "- f"])

        let f = json["focus"] as! [String: Any]
        XCTAssertEqual(Set(f.keys), ["running", "paused", "phase", "endsAt", "remaining", "todayMinutes", "streak"])
        XCTAssertEqual(f["endsAt"] as? Int64, 1_794_907_800_000 + 1_500_000)
        XCTAssertEqual(f["phase"] as? String, "focus")
        XCTAssertEqual(f["todayMinutes"] as? Int, cal.isDate(at - 60, inSameDayAs: at) ? 50 : 25)
        XCTAssertEqual(f["streak"] as? Int, 2)

        let paused = Link.snapshot(now: at, mac: "Mac", tasks: [], deadlines: [], inbox: "",
                                   focus: .init(running: true, paused: true, rest: false, remaining: 60), sessions: [])
        XCTAssertTrue((paused["focus"] as! [String: Any])["endsAt"] is NSNull)
    }

    func testHTTPParsing() {
        let sig = Link.signature(key: key, time: time, body: body)
        let raw = Data("POST /v1/sync HTTP/1.1\r\nHost: 100.64.0.2:7419\r\nContent-Length: \(body.count)\r\nX-Deck-Time: \(time)\r\nX-Deck-Sig: \(sig)\r\n\r\n".utf8) + body
        XCTAssertEqual(Link.parse(raw.prefix(20)), .incomplete)
        XCTAssertEqual(Link.parse(raw.dropLast(2)), .incomplete)
        guard case .request(let r) = Link.parse(raw + Data("extra".utf8)) else { return XCTFail() }
        XCTAssertEqual(r.body, body, "exactly Content-Length bytes")
        XCTAssertNil(Link.reject(r, key: key, now: at))
        XCTAssertEqual(Link.reject(r, key: key, now: at + 400), 401)
        var other = r
        other.path = "/"
        XCTAssertEqual(Link.reject(other, key: key, now: at), 404)
        XCTAssertEqual(Link.parse(Data("POST /v1/sync HTTP/1.1\r\nContent-Length: 2000000\r\n\r\n".utf8)), .failed(413))
        XCTAssertEqual(Link.parse(Data("nonsense\r\n\r\n".utf8)), .failed(400))
        XCTAssertTrue(String(decoding: Link.response(200, body), as: UTF8.self).hasPrefix("HTTP/1.1 200 OK\r\n"))
    }

    func testLinkURL() {
        XCTAssertEqual(Link.url(host: "100.101.102.103", key: key, name: "Nav's MacBook Air"),
                       "deck://link?h=100.101.102.103&p=7419&k=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8&n=Nav%27s%20MacBook%20Air")
    }
}
