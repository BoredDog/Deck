import XCTest
@testable import Deck

final class PhoneNotesTests: XCTestCase {
    func testRemindMeMakesAReminderAndLeavesTheTitle() {
        XCTAssertTrue(QuickAdd.isReminder("Remind me to call mum tomorrow 5pm"))
        XCTAssertTrue(QuickAdd.isReminder("call mum tomorrow, remind me"))
        XCTAssertFalse(QuickAdd.isReminder("Lunch with Sam Friday 1pm"))
        XCTAssertFalse(QuickAdd.isReminder("reminders review"))
        let p = QuickAdd.parse("Remind me to call mum tomorrow 5pm", now: Date())
        XCTAssertEqual(p.title, "Call mum")
        XCTAssertTrue(p.hasTime)
        XCTAssertEqual(QuickAdd.parse("remind me buy milk", now: Date()).title, "Buy milk")
    }

    func testOrdinalDayWithoutAMonth() {
        let cal = Calendar.current
        let now = cal.date(from: DateComponents(year: 2026, month: 11, day: 16, hour: 10))!
        let p = QuickAdd.parse("dinner on 22nd 8pm", now: now)
        XCTAssertEqual(p.title, "Dinner")
        XCTAssertTrue(p.hasTime)
        XCTAssertEqual(p.date, cal.date(from: DateComponents(year: 2026, month: 11, day: 22, hour: 20)))
        let bins = QuickAdd.parse("bins the 3rd", now: now)
        XCTAssertEqual(bins.date, cal.date(from: DateComponents(year: 2026, month: 12, day: 3)), "past this month: next month")
        XCTAssertFalse(bins.hasTime)
        XCTAssertEqual(bins.title, "Bins")
        XCTAssertEqual(QuickAdd.parse("party on the 31st", now: now).date, cal.date(from: DateComponents(year: 2026, month: 12, day: 31)),
                       "November has no 31st")
        XCTAssertEqual(QuickAdd.dayOfMonth(16, from: now, cal: cal), cal.date(from: DateComponents(year: 2026, month: 11, day: 16)))
    }

    func testSnapshotCarriesEvents() {
        let e: [String: Any] = ["title": "Talk", "start": 1, "end": 2, "allDay": false, "calendar": "Work", "color": "#FF8800"]
        let s = Link.snapshot(now: .now, mac: "Mac", tasks: [], deadlines: [], inbox: "",
                              focus: .init(running: false, paused: false, rest: false, remaining: 0), sessions: [], events: [e])
        XCTAssertEqual((s["events"] as? [[String: Any]])?.first?["title"] as? String, "Talk")
        XCTAssertEqual(Link.hex(red: 1, green: 0.5, blue: 0), "#FF8000")
    }

    func testConflictRule() {
        XCTAssertFalse(PhoneNotes.conflict(modified: 1000, base: 1000, phoneWrote: nil), "unchanged since the phone's copy")
        XCTAssertTrue(PhoneNotes.conflict(modified: 2000, base: 1000, phoneWrote: nil), "changed on the Mac since")
        XCTAssertFalse(PhoneNotes.conflict(modified: 2000, base: 1000, phoneWrote: 2000), "the phone's own earlier save")
        XCTAssertTrue(PhoneNotes.conflict(modified: 3000, base: 1000, phoneWrote: 2000), "the Mac changed it after the phone's save")
        XCTAssertFalse(PhoneNotes.conflict(modified: 500, base: 1000, phoneWrote: nil))
    }

    func testNotesMessageCapsBodies() throws {
        let big = String(repeating: "é", count: 60_000)   // 120,000 bytes
        let m = PhoneNotes.message([.init(id: "a.md", title: "A", body: "hi", modified: 1), .init(id: "b.md", title: "B", body: big, modified: 2)])
        let notes = m["notes"] as! [[String: Any]]
        XCTAssertEqual(notes.map { $0["id"] as! String }, ["b.md", "a.md"], "newest first")
        XCTAssertEqual((notes[0]["body"] as! String).utf8.count, 100_000)
        XCTAssertEqual(notes[0]["truncated"] as? Bool, true)
        XCTAssertNil(notes[1]["truncated"])
        XCTAssertEqual(notes[1]["folder"] as? String, "")
    }

    func testNotesMessageDropsOldestBodiesPastTheLimit() throws {
        let body = String(repeating: "x", count: 90_000)
        let items = (0..<80).map { PhoneNotes.Item(id: "\($0).md", title: "\($0)", body: body, modified: Int64($0)) }
        let m = PhoneNotes.message(items)
        let data = try JSONSerialization.data(withJSONObject: m)
        XCTAssertLessThanOrEqual(data.count, PhoneNotes.maxMessage)
        let notes = m["notes"] as! [[String: Any]]
        XCTAssertEqual(notes.first?["body"] as? String, body, "the newest keep their bodies")
        XCTAssertEqual(notes.last?["body"] as? String, "")
        XCTAssertEqual(notes.last?["truncated"] as? Bool, true)
    }

    func testCutNeverSplitsACharacter() {
        XCTAssertEqual(PhoneNotes.cut("aé", 2), "a")
        XCTAssertEqual(PhoneNotes.cut("aé", 3), "aé")
    }

    func testNoteOpsDecode() throws {
        let json = #"[{"id":"1","at":0,"type":"note.save","noteId":null,"local":"L","title":"T","body":"B","base":0},{"id":"2","at":0,"type":"note.delete","noteId":"a.md","base":5}]"#
        let ops = try JSONDecoder().decode([Link.Incoming].self, from: Data(json.utf8))
        XCTAssertEqual(ops[0].op, .noteSave(id: nil, local: "L", title: "T", body: "B", base: 0))
        XCTAssertEqual(ops[1].op, .noteDelete(id: "a.md", local: nil, base: 5))
    }
}
