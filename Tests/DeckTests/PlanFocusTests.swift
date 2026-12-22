import XCTest
@testable import Deck

final class PlanFocusTests: XCTestCase {
    let cal = Calendar.current

    // MARK: quick add

    func testTimeMakesEvent() {
        let now = Date()
        let p = QuickAdd.parse("Dentist tomorrow 3pm", now: now)
        XCTAssertEqual(p.title, "Dentist")
        XCTAssertTrue(p.hasTime)
        let tomorrow = cal.date(byAdding: .day, value: 1, to: now)!
        XCTAssertEqual(p.date, cal.date(bySettingHour: 15, minute: 0, second: 0, of: tomorrow))
    }

    func testWeekdayWithTime() {
        let p = QuickAdd.parse("Lunch with Sam Friday 1pm", now: Date())
        XCTAssertEqual(p.title, "Lunch with Sam")
        XCTAssertTrue(p.hasTime)
        XCTAssertEqual(cal.component(.weekday, from: p.date!), 6)
        XCTAssertEqual(cal.component(.hour, from: p.date!), 13)
    }

    func testDayWithoutTimeIsStartOfDay() {
        let p = QuickAdd.parse("Report due next Monday", now: Date())
        XCTAssertEqual(p.title, "Report")
        XCTAssertFalse(p.hasTime)
        XCTAssertEqual(p.date, cal.startOfDay(for: p.date!))
        XCTAssertEqual(cal.component(.weekday, from: p.date!), 2)
    }

    func testNoDate() {
        let p = QuickAdd.parse("  Buy milk ", now: Date())
        XCTAssertEqual(p.title, "Buy milk")
        XCTAssertNil(p.date)
        XCTAssertFalse(p.hasTime)
    }

    func testPassedTimeMovesToTomorrow() {
        let p = QuickAdd.parse("call mom at 5pm", now: Date())
        XCTAssertEqual(p.title, "Call mom")
        XCTAssertTrue(p.hasTime)
        XCTAssertEqual(cal.component(.hour, from: p.date!), 17)
        XCTAssertGreaterThan(p.date!, Date())
    }

    func testNoonCountsAsTime() {
        let p = QuickAdd.parse("Meet Jo at noon tomorrow", now: Date())
        XCTAssertEqual(p.title, "Meet Jo")
        XCTAssertTrue(p.hasTime)
    }

    func testDurations() {
        let cases = ["Gym tomorrow 6pm for an hour": 60, "Gym tomorrow 6pm for one hr": 60, "Gym tomorrow 6pm for half an hour": 30,
                     "Gym tomorrow 6pm for about half an hour": 30, "Gym tomorrow 6pm for half hour": 30,
                     "Gym tomorrow 6pm for an hour and a half": 90, "Gym tomorrow 6pm for around 45 min": 45,
                     "Gym tomorrow 6pm for 30 min": 30, "Gym tomorrow 6pm for 45 mins": 45, "Gym tomorrow 6pm for 20 minutes": 20,
                     "Gym tomorrow 6pm for 15m": 15, "Gym tomorrow 6pm for 2 hours": 120, "Gym tomorrow 6pm for 2 hrs": 120,
                     "Gym tomorrow 6pm for 3h": 180, "Gym tomorrow 6pm for 1.5 hours": 90, "Gym tomorrow 6pm": 60]
        for (text, minutes) in cases {
            let p = QuickAdd.parse(text, now: Date())
            XCTAssertEqual(p.minutes, minutes, text)
            XCTAssertEqual(p.title, "Gym", text)
            XCTAssertEqual(cal.component(.hour, from: p.date!), 18, text)
        }
        XCTAssertEqual(QuickAdd.parse("Buy milk for 2 hours", now: Date()).title, "Buy milk")
    }

    func testMeetingForAnHour() {
        let now = Date()
        let p = QuickAdd.parse("meeting with prof tomorrow at 3 for an hour", now: now)
        XCTAssertEqual(p.title, "Meeting with prof")
        XCTAssertTrue(p.hasTime)
        let tomorrow = cal.date(byAdding: .day, value: 1, to: now)!
        XCTAssertEqual(p.date, cal.date(bySettingHour: 15, minute: 0, second: 0, of: tomorrow))
        XCTAssertEqual(p.date!.addingTimeInterval(Double(p.minutes * 60)), cal.date(bySettingHour: 16, minute: 0, second: 0, of: tomorrow))
    }

    // MARK: typos and tidy titles (same cases as the phone's QuickParseTests.kt)

    func testTyposInDayWords() {
        let now = Date()
        let want = QuickAdd.parse("Gym tomorrow 6pm", now: now)
        for s in ["Gym tomorow 6pm", "Gym tommorow 6pm", "Gym tmrw 6pm", "Gym tmw 6pm", "Gym 2moro 6pm"] {
            let p = QuickAdd.parse(s, now: now)
            XCTAssertEqual(p.date, want.date, s)
            XCTAssertEqual(p.title, "Gym", s)
        }
        for (typo, day) in ["wendesday": "wednesday", "thrusday": "thursday", "fridya": "friday"] {
            XCTAssertEqual(QuickAdd.parse("Gym \(typo) 6pm", now: now).date, QuickAdd.parse("Gym \(day) 6pm", now: now).date, typo)
        }
    }

    /// 2026-12-22: "tomm" wasn't tomorrow, and "3-5pm" started at 5pm. The phone's table in QuickParseTests.kt has the rest.
    func testShorthandAndRanges() {
        let now = Date()
        let want = QuickAdd.parse("Gym tomorrow 6pm", now: now)
        for s in ["Gym tomm 6pm", "Gym tmrrw 6pm", "Gym tomo 6pm", "Gym 2morrow 6pm", "Gym tommorrow 6pm", "Gym tmrow 6pm", "Gym Tomm 6PM"] {
            let p = QuickAdd.parse(s, now: now)
            XCTAssertEqual(p.date, want.date, s)
            XCTAssertEqual(p.title, "Gym", s)
        }
        let tomorrow = cal.date(byAdding: .day, value: 1, to: now)!
        for (s, h, m, minutes) in [("study tomm 3-5pm", 15, 0, 120), ("study tomorrow 10:30-11:45", 10, 30, 75),
                                   ("call tomm 3p", 15, 0, 60), ("run tomm morning", 9, 0, 60), ("call tomm at 3:30", 15, 30, 60)] {
            let p = QuickAdd.parse(s, now: now)
            XCTAssertTrue(p.hasTime, s)
            XCTAssertEqual(p.date, cal.date(bySettingHour: h, minute: m, second: 0, of: tomorrow), s)
            XCTAssertEqual(p.minutes, minutes, s)
        }
        let party = QuickAdd.parse("party tonite", now: now)
        XCTAssertEqual(party.title, "Party")
        XCTAssertFalse(party.hasTime)
        XCTAssertEqual(party.date, cal.startOfDay(for: now))
    }

    func testTyposInLengths() {
        XCTAssertEqual(QuickAdd.parse("Call tomorrow 11am for hlaf an hour", now: Date()).minutes, 30)
        XCTAssertEqual(QuickAdd.parse("Call tomorrow 11am for an hoir", now: Date()).minutes, 60)
        let p = QuickAdd.parse("Call tomorrow 11am for 20 minuts", now: Date())
        XCTAssertEqual(p.minutes, 20)
        XCTAssertEqual(p.title, "Call")
    }

    func testTheScreenshotSentence() {
        let p = QuickAdd.parse("rrc antony meet tonight 11:30 for about half an hour", now: Date())
        XCTAssertEqual(p.title, "RRC antony meet")
        XCTAssertEqual(cal.component(.hour, from: p.date!), 23)
        XCTAssertEqual(p.minutes, 30)
        let q = QuickAdd.parse("rrc antony meet tmrw 1130pm for abt half an hr", now: Date())
        XCTAssertEqual(q.title, "RRC antony meet")
        XCTAssertEqual(q.minutes, 30)
        XCTAssertEqual(cal.component(.minute, from: q.date!), 30)
    }

    func testRealWordsNearKeywordsStayAsTyped() {
        XCTAssertEqual(QuickAdd.parse("Monica tomorrow", now: Date()).title, "Monica")
        XCTAssertEqual(QuickAdd.parse("call your mum soon", now: Date()).title, "Call your mum soon")
        XCTAssertNil(QuickAdd.parse("call your mum soon", now: Date()).date)
        XCTAssertEqual(QuickAdd.parse("dinner for four tomorrow 7pm", now: Date()).title, "Dinner for four")
        XCTAssertEqual(QuickAdd.parse("book the hall friday", now: Date()).title, "Book the hall")
        XCTAssertEqual(QuickAdd.parse("Sat with Sam tomorrow 3pm", now: Date()).title, "Sat with Sam")
    }

    func testTidyTitles() {
        let cases = ["rrc meet with Antony tomorrow 3pm": "RRC meet with Antony", "  gym   with Sam,  tomorrow 3pm": "Gym with Sam",
                     "call Dr Patel tomorrow": "Call Dr Patel", "dr smith tomorrow": "Dr smith",
                     "cs lab with iPhone team friday 2pm": "CS lab with iPhone team", "buy milk!": "Buy milk"]
        for (text, title) in cases { XCTAssertEqual(QuickAdd.parse(text, now: Date()).title, title, text) }
    }

    // MARK: on-device polish (stubbed: no model calls in tests)

    func testPolishKeptOnlyWhenItMeansTheSameTime() async {
        let raw = "rrc antony meet tmrw 1130pm for abt half an hr"
        let good = await QuickAdd.polished(raw, now: Date()) { _ in "RRC meeting with Antony tomorrow 11:30pm for half an hour" }
        XCTAssertEqual(good.title, "RRC meeting with Antony")
        for bad in ["RRC meeting with Antony tomorrow 10:30pm for half an hour", "RRC meeting with Antony tomorrow 11:30pm for an hour",
                    "RRC meeting with Antony Friday 11:30pm for half an hour", "tomorrow 11:30pm for half an hour"] {
            let p = await QuickAdd.polished(raw, now: Date()) { _ in bad }
            XCTAssertEqual(p.title, "RRC antony meet", bad)
        }
        let none = await QuickAdd.polished(raw, now: Date()) { _ in nil }
        XCTAssertEqual(none.title, "RRC antony meet")
        XCTAssertEqual(none.minutes, 30)
    }

    // MARK: streaks

    private func day(_ offset: Int, from base: Date = Date()) -> Date {
        cal.date(byAdding: .day, value: offset, to: cal.startOfDay(for: base))!
    }

    func testStreak() {
        XCTAssertEqual(Days.streak([]), 0)
        XCTAssertEqual(Days.streak([day(0), day(-1), day(-2)]), 3)
        XCTAssertEqual(Days.streak([day(-1), day(-2)]), 2, "today not done yet keeps the streak")
        XCTAssertEqual(Days.streak([day(0), day(-2)]), 1, "a gap breaks it")
        XCTAssertEqual(Days.streak([day(-2), day(-3)]), 0)
        XCTAssertEqual(Days.streak([day(0), day(0).addingTimeInterval(3600)]), 1, "same day twice counts once")
    }

    // MARK: heatmap

    func testHeatmapBuckets() {
        let today = Date()
        let weekStart = cal.dateInterval(of: .weekOfYear, for: today)!.start
        let grid = Days.heatmap([weekStart, weekStart.addingTimeInterval(3600), day(-7, from: weekStart), day(-100)], weeks: 12, today: today)
        XCTAssertEqual(grid.count, 12)
        XCTAssertTrue(grid.allSatisfy { $0.count == 7 })
        XCTAssertEqual(grid[11][0], 2, "two ticks on the first day of this week")
        XCTAssertEqual(grid[10][0], 1, "one week back")
        XCTAssertEqual(grid.joined().reduce(0, +), 3, "older than 12 weeks is dropped")
    }

    // MARK: website blocking

    func testValidDomains() {
        XCTAssertEqual(Blocker.validDomains(["https://www.YouTube.com/watch?v=1", "reddit.com", " news.ycombinator.com "]),
                       ["youtube.com", "reddit.com", "news.ycombinator.com"])
        XCTAssertEqual(Blocker.validDomains(["evil.com; rm -rf /", "a'b.com", "x\"y.com", "localhost", "", ".com"]), [])
    }
}
