import XCTest
@testable import Deck

@MainActor final class IslandTests: XCTestCase {
    private let now = Date(timeIntervalSince1970: 1_000_000)
    private func event(in minutes: Double) -> PlanEvent {
        PlanEvent(id: "e", title: "Standup", start: now + minutes * 60, end: now + (minutes + 30) * 60)
    }
    private func download(_ status: String) -> DownloadItem {
        DownloadItem(id: "g", name: "file.zip", total: 100, done: 40, speed: 1, status: status)
    }

    func testActivityPriority() {
        let focus = (left: "18:42", progress: 0.3, rest: false, paused: false)
        let music = (title: String?.some("Song"), artist: String?.some("Band"))
        let soon = event(in: 5)
        XCTAssertEqual(IslandActivity.pick(focus: focus, music: music, downloads: [download("active")], next: soon, now: now),
                       .focus(left: "18:42", progress: 0.3, rest: false, paused: false))
        XCTAssertEqual(IslandActivity.pick(focus: nil, music: music, downloads: [download("active")], next: soon, now: now),
                       .music(title: "Song", artist: "Band"))
        XCTAssertEqual(IslandActivity.pick(focus: nil, music: (nil, nil), downloads: [download("paused"), download("active")], next: soon, now: now),
                       .download(name: "file.zip", progress: 0.4))
        XCTAssertEqual(IslandActivity.pick(focus: nil, music: (nil, nil), downloads: [download("paused")], next: soon, now: now),
                       .meeting(soon, minutes: 5))
        XCTAssertEqual(IslandActivity.pick(focus: nil, music: (nil, nil), downloads: [], next: event(in: 11), now: now), .idle)
        XCTAssertEqual(IslandActivity.meetingMinutes(event(in: -2), now: now), 0, "just started")
        XCTAssertNil(IslandActivity.meetingMinutes(event(in: -6), now: now))
    }

    func testAlertQueueShowsOneAtATimeAndExpires() {
        var q = AlertQueue()
        let a = IslandAlert(kind: .text, title: "A"), b = IslandAlert(kind: .phone, title: "B")
        q.push(a, now: now)
        q.push(b, now: now + 1)
        XCTAssertEqual(q.current, a)
        XCTAssertEqual(q.waiting, [b])
        q.advance(now: now + 1.5)
        XCTAssertEqual(q.current, a, "not expired yet")
        q.advance(now: now + 3)
        XCTAssertEqual(q.current, b, "a short one stays 3 s")
        XCTAssertEqual(q.until, now + 6)
        XCTAssertEqual(AlertQueue.seconds(IslandAlert(kind: .text, title: "x", body: String(repeating: "y", count: 400))), 5, "long ones capped")
        q.advance(now: now + 4, force: true)
        XCTAssertNil(q.current)
        XCTAssertNil(q.until)
        for i in 0..<8 { q.push(IslandAlert(kind: .phone, title: "\(i)"), now: now) }
        XCTAssertEqual(q.waiting.count, AlertQueue.maxWaiting)
        XCTAssertEqual(q.waiting.last?.title, "7", "a burst keeps the newest")
    }

    func testAlertInBarGrowsPastThePill() {
        let music = IslandActivity.music(title: "Song", artist: "Band")
        let pill = IslandGeometry.size(activity: music, alert: nil, expanded: false).width
        // "Sam: hi" over music: wider than the music pill even though the text is short, so the change shows.
        XCTAssertEqual(IslandGeometry.inlineWidth(text: 60, activity: music, room: 800), pill + IslandGeometry.grow)
        // A long message is cut short: at most inlineMax, and never past the free menu bar space.
        XCTAssertEqual(IslandGeometry.inlineWidth(text: 1000, activity: music, room: 800), IslandGeometry.inlineMax)
        XCTAssertEqual(IslandGeometry.inlineWidth(text: 300, activity: music, room: 290), 290)
        XCTAssertEqual(IslandGeometry.inlineWidth(text: 280, activity: music, room: 800), 300, "fits its text plus the edges")
        // No room to grow past the music pill: it hangs below instead.
        XCTAssertNil(IslandGeometry.inlineWidth(text: 60, activity: music, room: pill + 10))
        // From the idle dot it just fits the text.
        XCTAssertEqual(IslandGeometry.inlineWidth(text: 100, activity: .idle, room: 800), 120)
    }

    func testCentredInMenuBar() {
        let screen = CGRect(x: 0, y: 0, width: 1440, height: 900), visible = CGRect(x: 0, y: 70, width: 1440, height: 806)
        // 24 pt bar: the pill is 2 pt below the top, and the window reaches up to the screen edge.
        XCTAssertEqual(IslandGeometry.frame(CGSize(width: 200, height: 20), screen: screen, visible: visible),
                       CGRect(x: 620, y: 878, width: 200, height: 22))
        XCTAssertEqual(IslandGeometry.topGap(screen: screen, visible: visible), 2)
        // A card hangs down from the same top edge.
        XCTAssertEqual(IslandGeometry.frame(CGSize(width: 380, height: 132), screen: screen, visible: visible).maxY, 900)
        // Menu bar auto-hidden: the usual 24 pt is assumed.
        XCTAssertEqual(IslandGeometry.topGap(screen: screen, visible: screen), 2)
        // A second screen to the left of the main one.
        let left = CGRect(x: -1920, y: 0, width: 1920, height: 1080)
        XCTAssertEqual(IslandGeometry.frame(CGSize(width: 100, height: 20), screen: left, visible: CGRect(x: -1920, y: 0, width: 1920, height: 1056)).midX, -960)
        XCTAssertLessThanOrEqual(IslandGeometry.size(activity: .music(title: "x", artist: ""), alert: nil, expanded: false).width, 200)
        // Opened music grows a row per other app making sound; closed, it doesn't.
        let music = IslandActivity.music(title: "x", artist: "")
        XCTAssertEqual(IslandGeometry.size(activity: music, alert: nil, expanded: true).height, 168)
        XCTAssertEqual(IslandGeometry.size(activity: music, alert: nil, expanded: true, rows: 2).height, 168 + 10 + 2 * IslandGeometry.otherRow)
        XCTAssertEqual(IslandGeometry.size(activity: music, alert: nil, expanded: false, rows: 2), IslandGeometry.size(activity: music, alert: nil, expanded: false))
        let alert = IslandAlert(kind: .text, title: "Sam", body: "hi")
        XCTAssertEqual(IslandGeometry.size(activity: .idle, alert: alert, expanded: false, inline: 80), CGSize(width: 80, height: IslandGeometry.pill), "in the bar, not below it")
        XCTAssertEqual(IslandGeometry.size(activity: .idle, alert: alert, expanded: false, inline: nil).height, 44, "no room: hangs below")
        // An opened alert fits its text: one line of message vs. a text with Reply.
        XCTAssertEqual(IslandGeometry.size(activity: .idle, alert: alert, expanded: true, card: IslandGeometry.cardHeight(bodyHeight: 15, reply: false)).height, 84)
        XCTAssertEqual(IslandGeometry.cardHeight(bodyHeight: 15, reply: true), 120)
        XCTAssertEqual(IslandAlert(kind: .phone, title: "Ananya", app: "WhatsApp").source, "WhatsApp")
        let live = IslandLive(key: "k", app: "Zomato", title: "Arriving in 5 min")
        XCTAssertEqual(IslandActivity.pick(focus: nil, live: live, music: ("Song", "Band"), downloads: [], next: nil, now: now), .live(live))
        XCTAssertEqual(IslandActivity.pick(focus: nil, music: ("Song", "Band"), musicPlaying: false, downloads: [], next: nil, now: now),
                       .music(title: "Song", artist: "Band", playing: false), "paused music keeps its pill")
    }

    func testFocusOnlyLetsTextsAndMeetingsThrough() {
        let all = Set(Island.allAlerts.split(separator: ",").map(String.init))
        XCTAssertTrue(IslandAlert.shows(.text, enabled: all, focusing: true))
        XCTAssertTrue(IslandAlert.shows(.meeting, enabled: all, focusing: true))
        for k in [IslandAlert.Kind.phone, .battery, .received, .focus, .download] {
            XCTAssertFalse(IslandAlert.shows(k, enabled: all, focusing: true))
            XCTAssertTrue(IslandAlert.shows(k, enabled: all, focusing: false))
        }
        XCTAssertFalse(IslandAlert.shows(.battery, enabled: all.subtracting(["phone"]), focusing: false), "battery follows Phone notifications")
        XCTAssertFalse(IslandAlert.shows(.text, enabled: [], focusing: false))
    }

    func testLowBatteryOnlyOnTheWayDown() {
        let p = { (b: Int, c: Bool) in Companion.Phone(name: "Pixel", battery: b, charging: c) }
        XCTAssertTrue(Companion.lowBattery(old: p(21, false), new: p(20, false)))
        XCTAssertFalse(Companion.lowBattery(old: p(20, false), new: p(19, false)), "already told")
        XCTAssertFalse(Companion.lowBattery(old: p(30, false), new: p(15, true)), "charging")
        XCTAssertTrue(Companion.lowBattery(old: p(15, true), new: p(15, false)), "unplugged while low")
    }

    func testJoinLinkAndLatestText() {
        XCTAssertEqual(Island.joinLink(url: nil, texts: ["Room 4", "Join: https://teams.microsoft.com/l/abc here"])?.host, "teams.microsoft.com")
        XCTAssertNil(Island.joinLink(url: nil, texts: ["Room 4", nil]))
        let chats = [Companion.Chat(id: "1", address: "+1", name: "Sam", messages: [.init(id: "a", at: 5, body: "old", out: false)]),
                     Companion.Chat(id: "2", address: "+2", name: nil, messages: [.init(id: "b", at: 9, body: "new", out: false),
                                                                                  .init(id: "c", at: 12, body: "mine", out: true)])]
        XCTAssertEqual(Companion.latestText(chats)?.1.body, "new")
        XCTAssertNil(Companion.latestText(nil))
    }
}
