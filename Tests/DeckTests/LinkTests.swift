import XCTest
import CryptoKit
@testable import Deck

final class LinkTests: XCTestCase {
    private let key = Data(0..<32)
    private var at: Date { Date(timeIntervalSince1970: 1_794_907_800) }

    func testVectorsFromSyncDoc() throws {
        XCTAssertEqual(Link.base64url(key), "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8")
        XCTAssertEqual(Link.box(key), "145e0dce2c533b8b5f1d0b0fde5e860a")
        XCTAssertEqual(Link.enc(key).withUnsafeBytes { Data($0) }.map { String(format: "%02x", $0) }.joined(),
                       "5c09a971deef14ec0094c63985492ced7ae04ba6897ac1a4ae90f64701d00ffb")
        let plain = Data(#"{"v":1,"id":"t","at":0,"from":"phone","type":"ops","ops":[]}"#.utf8)
        let blob = try Link.seal(plain, key: key, to: "mac", nonce: AES.GCM.Nonce(data: Data(repeating: 7, count: 12)))
        XCTAssertEqual(blob.base64EncodedString(),
                       "BwcHBwcHBwcHBwcHzHZTbqz8IFhc6MiSfG4URMGTnr141axLN9VpPgfQjQRlPgK2GvJ67BbtKq335IpWITUsnGuIUleJPqDu6fEAXN78wYdHw4YdJrT9Ug==")
        XCTAssertEqual(Link.open(blob, key: key, to: "mac"), plain)
    }

    func testSealRoundTripAndRejections() throws {
        let plain = Link.message("snapshot", ["mac": "Mac"])
        let blob = try Link.seal(plain, key: key, to: "phone")
        XCTAssertEqual(Link.open(blob, key: key, to: "phone"), plain)
        XCTAssertNil(Link.open(blob, key: key, to: "mac"), "posted to the other queue")
        XCTAssertNil(Link.open(blob, key: Data(repeating: 1, count: 32), to: "phone"), "another box's key")
        var tampered = blob
        tampered[20] ^= 1
        XCTAssertNil(Link.open(tampered, key: key, to: "phone"))
        XCTAssertNil(Link.open(blob.prefix(20), key: key, to: "phone"))
        let json = try JSONSerialization.jsonObject(with: plain) as! [String: Any]
        XCTAssertEqual(json["v"] as? Int, 1)
        XCTAssertEqual(json["from"] as? String, "mac")
        XCTAssertEqual(json["type"] as? String, "snapshot")
        XCTAssertEqual(json["mac"] as? String, "Mac")
        XCTAssertNotNil(json["id"] as? String)
    }

    func testMessageDedupeAndAge() throws {
        func m(_ id: String, _ at: Date) throws -> Link.Message {
            try JSONDecoder().decode(Link.Message.self, from: Data(#"{"v":1,"id":"\#(id)","at":\#(Link.ms(at)),"from":"phone","type":"ops","ops":[]}"#.utf8))
        }
        var seen: [String] = []
        XCTAssertTrue(Link.accept(try m("a", at), seen: &seen, now: at))
        XCTAssertFalse(Link.accept(try m("a", at), seen: &seen, now: at), "seen before")
        XCTAssertTrue(Link.accept(try m("b", at - 14 * 86_400), seen: &seen, now: at))
        XCTAssertFalse(Link.accept(try m("c", at - 14 * 86_400 - 1), seen: &seen, now: at), "older than 14 days")
        seen = (0..<2000).map(String.init)
        XCTAssertTrue(Link.accept(try m("new", at), seen: &seen, now: at))
        XCTAssertEqual(seen.count, 2000)
        XCTAssertEqual(seen.last, "new")
    }

    func testServerLink() {
        let s = Link.server(" deck-server://homeserver.tail1db1ef.ts.net/deck?t=abc_DEF-123 \n")
        XCTAssertEqual(s?.base.absoluteString, "https://homeserver.tail1db1ef.ts.net/deck")
        XCTAssertEqual(s?.token, "abc_DEF-123")
        XCTAssertEqual(Link.server("deck-server://Home.x.ts.net/deck/?t=a")?.base.absoluteString, "https://home.x.ts.net/deck")
        XCTAssertEqual(Link.server("deck-server://home.x.ts.net?t=a")?.base.absoluteString, "https://home.x.ts.net")
        XCTAssertNil(Link.server("deck-server://evil.example.com/deck?t=a"), "not a Tailscale Funnel host")
        XCTAssertNil(Link.server("deck-server://ts.net.evil.com/deck?t=a"))
        XCTAssertNil(Link.server("deck-server://.ts.net/deck?t=a"))
        XCTAssertNil(Link.server("https://home.x.ts.net/deck?t=a"), "not a server link")
        XCTAssertNil(Link.server("deck-server://home.x.ts.net/deck"), "no token")
        XCTAssertNil(Link.server("deck-server://home.x.ts.net/deck?t=a%0D%0AX:1"), "header injection")
        XCTAssertNil(Link.server("deck-server://me@home.x.ts.net/deck?t=a"))
    }

    func testDeadlineKey() {
        XCTAssertEqual(Link.key(sourceUID: "uid-1", title: "Essay", due: at), "uid-1")
        XCTAssertEqual(Link.key(sourceUID: nil, title: "Essay", due: at.addingTimeInterval(0.7)), "Essay|1794907800")
    }

    private func ops(_ json: String) throws -> [Link.Incoming] {
        let m = try JSONDecoder().decode(Link.Message.self, from: Data((#"{"v":1,"id":"m","at":0,"from":"phone","type":"ops","# + json.dropFirst()).utf8))
        return try XCTUnwrap(m.ops)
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
                {"id":"9","at":1794907800000,"type":"focus.start","minutes":25},
                {"id":"10","type":"deadline.add","title":"Exam","course":"CS1","due":1794907800000,"kind":"exam"},
                {"id":"11","at":1794907800000,"type":"focus.stop"},
                "not an object"]}
        """)
        var seen: [String] = []
        XCTAssertEqual(Link.fresh(list, seen: &seen, now: at), [
            .note("call mum"), .taskAdd(title: "Milk", due: at, hasTime: true), .taskAdd(title: "Undated", due: nil, hasTime: false),
            .deadlineProgress(key: "k", progress: "done"), .focusStart(25),
            .deadlineAdd(title: "Exam", course: "CS1", due: at, kind: "exam"), .focusStop,
        ])
    }

    func testOpIdDedupe() throws {
        let list = try ops(#"{"ops":[{"id":"a","type":"note","text":"x"},{"id":"a","type":"note","text":"x"},{"type":"note","text":"x"}]}"#)
        var seen: [String] = []
        XCTAssertEqual(Link.fresh(list, seen: &seen), [.note("x")], "a repeat and an op without an id are skipped")
        XCTAssertEqual(Link.fresh(list, seen: &seen), [], "resent after a lost reply")
        seen = (0..<1000).map(String.init)
        _ = Link.fresh(try ops(#"{"ops":[{"id":"new","type":"focus.stop"}]}"#), seen: &seen)
        XCTAssertEqual(seen.count, 1000)
        XCTAssertEqual(seen.first, "1")
        XCTAssertEqual(seen.last, "new")
        let old = try ops(#"{"ops":[{"id":"p","at":0,"type":"media.toggle"},{"id":"q","at":0,"type":"note","text":"x"}]}"#)
        XCTAssertEqual(Link.fresh(old, seen: &seen, now: Date(timeIntervalSince1970: 601)), [.note("x")], "a late music command isn't run")
        XCTAssertEqual(seen.suffix(2), ["p", "q"], "but it is acknowledged")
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
        XCTAssertEqual(Set(json.keys), ["at", "mac", "tasks", "deadlines", "inbox", "focus", "media", "events", "applied"])
        XCTAssertEqual(json["at"] as? Int64, 1_794_907_800_000)

        let t = json["tasks"] as! [[String: Any]]
        XCTAssertEqual(t.map { $0["id"] as! String }, ["soon", "none", "far"], "dated within 7 days first, then undated, then later")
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

    func testAppliedIdsGoBackInTheSnapshot() throws {
        let old = try ops(#"{"ops":[{"id":"a","type":"note","text":"x"},{"id":"b","type":"focus.stop"},{"id":"c","type":"nope"}]}"#)
        var seen = (0..<300).map { "old\($0)" }
        XCTAssertEqual(Link.fresh(old, seen: &seen), [.note("x"), .focusStop], "an old focus op is not dropped any more")
        UserDefaults.standard.set(seen, forKey: Link.seenKey)
        defer { UserDefaults.standard.removeObject(forKey: Link.seenKey) }
        let applied = Link.applied()
        XCTAssertEqual(applied.count, 200)
        XCTAssertEqual(Array(applied.suffix(3)), ["a", "b", "c"], "skipped ids are acknowledged too, so the phone stops drawing them")
        let snap = Link.snapshot(now: at, mac: "Mac", tasks: [], deadlines: [], inbox: "",
                                 focus: .init(running: false, paused: false, rest: false, remaining: 0), sessions: [], applied: applied)
        XCTAssertEqual(snap["applied"] as? [String], applied)
    }

    func testLinkURL() throws {
        let server = try XCTUnwrap(Link.server("deck-server://homeserver.tail1db1ef.ts.net/deck?t=tok_1"))
        XCTAssertEqual(Link.url(server: server, key: key, name: "Nav's MacBook Air"),
                       "deck://link?u=https%3A%2F%2Fhomeserver.tail1db1ef.ts.net%2Fdeck&t=tok_1&k=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8&n=Nav%27s%20MacBook%20Air")
    }

    // MARK: companion

    func testMediaOpsDecodeAndClamp() throws {
        let now = Link.ms(at)
        let list = try ops("""
        {"ops":[{"id":"a","at":\(now),"type":"media.toggle"},{"id":"b","at":\(now),"type":"media.next"},
                {"id":"c","at":\(now),"type":"media.previous"},{"id":"d","at":\(now),"type":"media.volume","value":150},
                {"id":"e","at":\(now),"type":"media.volume"},{"id":"f","at":\(now - 120_000),"type":"media.toggle"}]}
        """)
        var seen: [String] = []
        XCTAssertEqual(Link.fresh(list, seen: &seen, now: at), [.mediaToggle, .mediaNext, .mediaPrevious, .mediaVolume(100), .mediaToggle],
                       "volume is clamped; one without a value is skipped")
    }

    func testMacLockAndLookOps() throws {
        let now = Link.ms(at)
        let list = try ops("""
        {"ops":[{"id":"a","at":\(now),"type":"mac.lock"},{"id":"b","at":\(now),"type":"mac.look"},
                {"id":"c","at":\(now - 700_000),"type":"mac.lock"},{"id":"d","at":\(now - 700_000),"type":"mac.look"}]}
        """)
        var seen: [String] = []
        XCTAssertEqual(Link.fresh(list, seen: &seen, now: at), [.macLock, .macLook], "a lock or photo asked for over 10 minutes ago isn't run")
    }

    func testCameraShotShrinksToJPEG() throws {
        let big = NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: 3000, pixelsHigh: 2000, bitsPerSample: 8, samplesPerPixel: 4,
                                   hasAlpha: true, isPlanar: false, colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0)!
        let png = try XCTUnwrap(big.representation(using: .png, properties: [:]))
        let jpeg = try CameraShot.small(png)
        XCTAssertEqual(Array(jpeg.prefix(2)), [0xFF, 0xD8], "a JPEG")
        let rep = try XCTUnwrap(NSBitmapImageRep(data: jpeg))
        XCTAssertEqual(rep.pixelsWide, 1280)
        XCTAssertEqual(rep.pixelsHigh, 853)
    }

    func testMediaSnapshotShape() throws {
        XCTAssertTrue(Link.media(title: nil, artist: "A", app: "Music", playing: true, volume: 40) is NSNull)
        let m = try XCTUnwrap(Link.media(title: "Song", artist: nil, app: "Spotify", playing: true, volume: nil) as? [String: Any])
        XCTAssertEqual(Set(m.keys), ["title", "artist", "app", "playing", "volume"])
        XCTAssertEqual(m["title"] as? String, "Song")
        XCTAssertEqual(m["artist"] as? String, "")
        XCTAssertEqual(m["playing"] as? Bool, true)
        XCTAssertEqual(m["volume"] as? Int, 0)
        let snap = Link.snapshot(now: at, mac: "Mac", tasks: [], deadlines: [], inbox: "",
                                 focus: .init(running: false, paused: false, rest: false, remaining: 0), sessions: [])
        XCTAssertTrue(snap["media"] is NSNull)
        XCTAssertNoThrow(try JSONSerialization.data(withJSONObject: snap.merging(["media": m]) { $1 }))
    }

    private func chat(_ id: String, _ msgs: [(String, Double, Bool)]) -> Companion.Chat {
        Companion.Chat(id: id, address: "+44 \(id)", name: nil, messages: msgs.map { Companion.Sms(id: $0.0, at: $0.1, body: "b", out: $0.2) })
    }

    func testNewIncomingTexts() {
        let old = [chat("1", [("a", 100, false), ("b", 200, true)])]
        XCTAssertTrue(Companion.newIncoming(old: nil, new: old).isEmpty, "the first copy after linking is a baseline")
        let new = [chat("1", [("a", 100, false), ("b", 200, true), ("c", 300, false), ("d", 310, true)]),
                   chat("2", [("old", 50, false), ("e", 400, false)])]
        XCTAssertEqual(Companion.newIncoming(old: old, new: new).map(\.1.id), ["c", "e"],
                       "only unseen incoming texts newer than the last incoming one the Mac had")
        XCTAssertEqual(Companion.newIncoming(old: [], new: new).map(\.1.id), ["a", "c", "old", "e"])
        XCTAssertTrue(Companion.newIncoming(old: new, new: new).isEmpty)
    }

    func testEmptyThreadsResetTheBaseline() {
        let old = [chat("1", [("a", 100, false)])]
        let off = Companion.threads(old: old, new: [])
        XCTAssertNil(off.chats, "Texts turned off: no copy, no baseline")
        XCTAssertTrue(off.alerts.isEmpty)
        let back = Companion.threads(old: off.chats, new: [chat("1", [("a", 100, false), ("b", 200, false)])])
        XCTAssertTrue(back.alerts.isEmpty, "turning Texts back on doesn't show old texts as new")
        XCTAssertEqual(back.chats?.count, 1)
        let many = Companion.threads(old: [], new: [chat("1", (0..<8).map { ("m\($0)", Double($0), false) })])
        XCTAssertEqual(many.alerts.map(\.1.id), ["m3", "m4", "m5", "m6", "m7"], "at most 5 banners, the newest")
    }

    func testTextAlertsComeFromOneSource() throws {
        let phone = { (t: Bool?) in Companion.Phone(name: "Nord", battery: 80, charging: false, textAlerts: t) }
        XCTAssertTrue(Companion.threadsAlert(nil), "no phone status yet: sms.threads alerts")
        XCTAssertTrue(Companion.threadsAlert(phone(nil)), "an older phone without the flag")
        XCTAssertTrue(Companion.threadsAlert(phone(false)), "no notification access: sms.threads alerts")
        XCTAssertFalse(Companion.threadsAlert(phone(true)), "texts come as notifications: sms.threads only fills the chats")
        // The flag survives the phone's status JSON, and an older status without it still decodes.
        let old = try JSONDecoder().decode(Companion.Phone.self, from: Data(#"{"name":"Nord","battery":5,"charging":true}"#.utf8))
        XCTAssertNil(old.textAlerts)
        let new = try JSONDecoder().decode(Companion.Phone.self, from: Data(#"{"name":"Nord","battery":5,"charging":true,"textAlerts":true}"#.utf8))
        XCTAssertEqual(new.textAlerts, true)
    }

    func testNotifyTextBecomesAnAlert() {
        let n = Companion.textAlert(Data(#"{"type":"notify.text","key":"0|com.google.android.apps.messaging|7|null|10","title":"Sam in Family","text":"hi","at":1800000000000}"#.utf8))
        XCTAssertEqual(n?.id, "0|com.google.android.apps.messaging|7|null|10", "the key Reply sends back")
        XCTAssertEqual(n?.app, "Messages")
        XCTAssertEqual(n?.title, "Sam in Family")
        XCTAssertEqual(n?.at, Date(timeIntervalSince1970: 1_800_000_000))
        XCTAssertNil(Companion.textAlert(Data(#"{"key":"k","title":"Sam","text":""}"#.utf8)), "nothing to show")
        XCTAssertNil(Companion.textAlert(Data(#"{"title":"Sam","text":"hi"}"#.utf8)), "no key to reply through")
        XCTAssertTrue(IslandAlert(kind: .text, title: "Sam", replyKey: "k").canReply)
        XCTAssertTrue(IslandAlert(kind: .text, title: "Sam", address: "+1").canReply)
        XCTAssertFalse(IslandAlert(kind: .text, title: "Sam").canReply)
        XCTAssertFalse(IslandAlert(kind: .phone, title: "Sam", replyKey: "k").canReply)
    }

    func testNotificationBannersPerBatch() {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let list = (0..<8).map { Companion.Note(id: "k\($0)", app: "A", title: "", text: "", at: now - Double(8 - $0) * 60) }
            + [Companion.Note(id: "stale", app: "A", title: "", text: "", at: now - 3601)]
        XCTAssertEqual(Companion.banners(list, now: now).map(\.id), ["k3", "k4", "k5", "k6", "k7"])
        XCTAssertTrue(Companion.banners([list.last!], now: now).isEmpty, "older than an hour: list only, no banner")
    }

    func testNotificationListIsCappedNewestFirst() {
        var list: [Companion.Note] = []
        for i in 0..<105 { list = Companion.adding(.init(id: "k\(i)", app: "A", title: "", text: "", at: at), to: list) }
        XCTAssertEqual(list.count, 100)
        XCTAssertEqual(list.first?.id, "k104")
        XCTAssertEqual(list.last?.id, "k5")
        list = Companion.adding(.init(id: "k50", app: "A", title: "updated", text: "", at: at), to: list)
        XCTAssertEqual(list.count, 100, "same key replaces the old entry")
        XCTAssertEqual(list.first?.title, "updated")
    }

    func testDownloadNameIsSafe() {
        let name = { BackupUpload.fileName($0, fallback: "From phone") }
        XCTAssertEqual(name("photo.jpg"), "photo.jpg")
        XCTAssertEqual(name("../../.ssh/authorized_keys"), "authorized_keys")
        XCTAssertEqual(name("a:b.txt"), "a-b.txt")
        XCTAssertEqual(name(".zshrc"), "zshrc")
        XCTAssertEqual(name(".."), "From phone")
        XCTAssertEqual(name(""), "From phone")
    }

    func testShareKindAndSize() {
        XCTAssertNotNil(Companion.webURL("  https://example.com/a?b=1 \n"))
        XCTAssertNotNil(Companion.webURL("HTTP://example.com"))
        XCTAssertNil(Companion.webURL("see https://example.com"), "text with a link in it is text")
        XCTAssertNil(Companion.webURL("file:///etc/passwd"))
        XCTAssertNil(Companion.webURL("javascript:alert(1)"))
        XCTAssertNil(Companion.webURL("hello"))
    }

    func testLocationAndLiveMessages() {
        func j(_ s: String) -> Data { Data(s.utf8) }
        let p = Companion.place(j(#"{"ok":true,"lat":51.5,"lon":-0.12,"accuracy":12.5,"fixed":1000,"lastKnown":true}"#))
        XCTAssertEqual(p?.lat, 51.5); XCTAssertEqual(p?.accuracy, 12.5); XCTAssertEqual(p?.lastKnown, true)
        XCTAssertEqual(p?.fixed, Date(timeIntervalSince1970: 1))
        XCTAssertEqual(Companion.place(j(#"{"ok":false,"reason":"Location is switched off"}"#)), Companion.Place(ok: false, reason: "Location is switched off"))
        XCTAssertEqual(Companion.place(j(#"{"ok":true,"lat":999,"lon":0}"#))?.ok, false, "a bad coordinate is not shown")
        let l = Companion.liveActivity(j(#"{"key":"k","app":"Zomato","title":"Arriving 12 min","text":"Rider on the way","progress":1.7}"#))
        XCTAssertEqual(l, IslandLive(key: "phone:k", app: "Zomato", title: "Arriving 12 min", text: "Rider on the way", progress: 1))
        XCTAssertNil(Companion.liveActivity(j(#"{"key":"k","progress":null}"#)))
        XCTAssertNil(Companion.liveActivity(j(#"{"title":"x"}"#)))
        XCTAssertNil(Companion.liveActivity(j(#"{"key":"k","title":"T","progress":null}"#))?.progress)
    }
}
