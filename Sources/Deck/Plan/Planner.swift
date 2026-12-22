import SwiftUI
import SwiftData
import EventKit
#if canImport(FoundationModels)
import FoundationModels
#endif

struct PlanEvent: Identifiable, Equatable { let id: String; var title: String; var start: Date; var end: Date; var colorHex: UInt32? = nil }
struct PlanTask: Identifiable, Equatable { let id: String; var title: String; var due: Date?; var done: Bool; var hasTime = false }

/// Models this module stores with SwiftData; registered in Store.
enum DeckModels { static let all: [any PersistentModel.Type] = [Activity.self, FocusSession.self, Habit.self, WeekReview.self, JournalEntry.self, Deadline.self, ClassSlot.self] }

@Model final class Habit {
    var name: String
    var created: Date
    var days: [Date] = []   // start of each day it was done
    init(name: String) { self.name = name; self.created = .now }

    func done(on day: Date) -> Bool { days.contains { Calendar.current.isDate($0, inSameDayAs: day) } }
    /// Ticks or unticks any past day (or today). Future days are ignored.
    func toggle(_ day: Date = .now) {
        guard day <= .now else { return }
        if done(on: day) { days.removeAll { Calendar.current.isDate($0, inSameDayAs: day) } }
        else { days.append(Calendar.current.startOfDay(for: day)) }
    }
}

/// "Top 3 for next week", one record per week (keyed by the week's first day).
@Model final class WeekReview {
    var weekStart: Date
    var top: [String] = ["", "", ""]
    init(weekStart: Date) { self.weekStart = weekStart }
}

/// One line + mood per day. Both are sealed with Vault; only the day is stored in the clear.
@Model final class JournalEntry {
    var day: Date
    var sealed: Data
    init(day: Date, sealed: Data) { self.day = day; self.sealed = sealed }

    /// Nil when the entry can't be unlocked right now; then it is shown as locked and never overwritten.
    var content: (mood: Int, text: String)? {
        guard let s = Vault.openText(sealed) else { return nil }
        let parts = s.split(separator: "\n", maxSplits: 1, omittingEmptySubsequences: false)
        return (Int(parts.first ?? "") ?? 0, parts.count > 1 ? String(parts[1]) : "")
    }

    static func seal(mood: Int, text: String) -> Data? { try? Vault.seal("\(mood)\n\(text)") }
}

/// Reads "Lunch with Sam Friday 1pm for 30 min" into a title, a date and a length in minutes (60 when not said).
enum QuickAdd {
    /// "for an hour", "for about half an hour", "for an hour and a half", "for 30 min", "for 1.5 hours", the same as the phone's QuickParse.kt.
    private static let duration = try! NSRegularExpression(
        pattern: #"\bfor\s+(?:(?:about|around|roughly|approx(?:imately)?|like|~)\s*)?(?:(half)\s+(?:an\s+)?(?:hour|hr)|(?:an?|one)\s+(?:hour|hr)(\s+and\s+a\s+half)?|(\d+(?:\.\d+)?)\s*(hours?|hrs?|h|minutes?|mins?|m))\b"#,
        options: .caseInsensitive)
    private static let timeWords = try! NSRegularExpression(
        pattern: #"\d{1,2}([:.]\d{2})?\s*(am|pm|a\.m\.|p\.m\.|p\b)|\d{1,2}:\d{2}|\bnoon\b|\bmidnight\b|\b(at|@)\s*\d{1,2}\b|\b(morning|afternoon|evening)\b"#,
        options: .caseInsensitive)
    private static let fillers: Set<String> = ["at", "on", "by", "due", "for", "from", "this", "next"]
    /// "remind me to call mum at 5" or "call mum at 5, remind me": a reminder, not an event (the phone's QuickParse.kt too).
    private static let remindMe = try! NSRegularExpression(pattern: #"\bremind\s+me(\s+to)?\b"#, options: .caseInsensitive)
    typealias Parsed = (title: String, date: Date?, hasTime: Bool, minutes: Int)
    /// "22nd", "on the 3rd": a day of the month with no month, which NSDataDetector misses (the phone's QuickParse.kt too).
    private static let ordinal = try! NSRegularExpression(
        pattern: #"\b(?:(?:on|by|due)\s+)?(?:the\s+)?(\d{1,2})(?:st|nd|rd|th)\b(?!\s+(?:of\s+)?(?:jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec))"#,
        options: .caseInsensitive)
    private static let monthBefore = try! NSRegularExpression(
        pattern: #"\b(?:jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\.?\s*$"#, options: .caseInsensitive)

    /// The next `day` of a month from `now`: this month if it hasn't passed, else the next month that has that day.
    static func dayOfMonth(_ day: Int, from now: Date, cal: Calendar = .current) -> Date? {
        guard (1...31).contains(day) else { return nil }
        let today = cal.component(.day, from: now)
        var month = cal.dateInterval(of: .month, for: now)!.start
        if day < today { month = cal.date(byAdding: .month, value: 1, to: month)! }
        for _ in 0..<12 {
            if cal.range(of: .day, in: .month, for: month)!.contains(day) { return cal.date(byAdding: .day, value: day - 1, to: month) }
            month = cal.date(byAdding: .month, value: 1, to: month)!
        }
        return nil
    }

    // Date and time words a typo can still reach, the same list as the phone. Left out because a real word sits one letter away:
    // noon (soon), next (text), this (thus), march (match), june (jane), july (jury), and every word under 4 letters.
    private static let keywords = ["today", "tonight", "tomorrow", "monday", "tuesday", "wednesday", "thursday", "friday",
        "saturday", "sunday", "january", "february", "april", "august", "september", "october", "november", "december",
        "midnight", "morning", "afternoon", "evening", "hour", "half", "minute", "about", "around"]
    /// Shorthand too far from its word for the typo rule. The same map as the phone (QuickParse.kt `aliases`).
    private static let aliases = [
        "tmrw": "tomorrow", "tmr": "tomorrow", "tmw": "tomorrow", "tmrow": "tomorrow", "tmrrw": "tomorrow", "tmrrow": "tomorrow",
        "tmro": "tomorrow", "tmoro": "tomorrow", "tmorow": "tomorrow", "tomm": "tomorrow", "tomo": "tomorrow", "tomoz": "tomorrow",
        "tomoro": "tomorrow", "tomrw": "tomorrow", "2moro": "tomorrow", "2morro": "tomorrow", "2morrow": "tomorrow",
        "2mrw": "tomorrow", "2mro": "tomorrow", "tdy": "today", "tday": "today", "2day": "today",
        "tonite": "tonight", "tonit": "tonight", "tnite": "tonight", "tonyt": "tonight", "2nite": "tonight", "2night": "tonight",
        "overmorrow": "day after tomorrow", "weds": "wednesday", "thrus": "thursday", "nxt": "next", "wk": "week", "wks": "weeks", "abt": "about",
    ]
    private static let notAcronyms: Set<String> = ["mr", "mrs", "ms", "dr", "st", "vs", "pls", "thx", "hmm"]

    /// "tomorow" → "tomorrow": the one keyword within 1 edit (2 from 7 letters), else the word as typed.
    private static func fix(_ word: String) -> String {
        let w = word.lowercased()
        if let a = aliases[w] { return a }
        let stem = w.hasSuffix("s") ? String(w.dropLast()) : w
        guard w.count >= 4, w.allSatisfy({ ("a"..."z").contains($0) }), !keywords.contains(w), !keywords.contains(stem) else { return word }
        let near = keywords.map { ($0, edits(w, $0)) }.filter { $0.1 <= (w.count >= 7 ? 2 : 1) }
        guard let best = near.map(\.1).min() else { return word }
        let top = near.filter { $0.1 == best }
        return top.count == 1 ? top[0].0 : word
    }

    /// Inserts, deletes, changes and swaps of two neighbours that turn a into b.
    private static func edits(_ a: String, _ b: String) -> Int {
        let a = Array(a), b = Array(b)
        var d = (0...a.count).map { i in (0...b.count).map { j in i == 0 ? j : j == 0 ? i : 0 } }
        for i in 1...a.count { for j in 1...b.count {
            d[i][j] = min(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + (a[i - 1] == b[j - 1] ? 0 : 1))
            if i > 1, j > 1, a[i - 1] == b[j - 2], a[i - 2] == b[j - 1] { d[i][j] = min(d[i][j], d[i - 2][j - 2] + 1) }
        } }
        return d[a.count][b.count]
    }

    /// Capital first letter, "rrc" → "RRC" (short, all lowercase, no vowels), no stray punctuation at the ends.
    static func tidy(_ title: String) -> String {
        let t = title.split(separator: " ").map { w in
            (2...4).contains(w.count) && w.allSatisfy({ ("a"..."z").contains($0) }) && !w.contains(where: { "aeiouy".contains($0) })
                && !notAcronyms.contains(String(w)) ? w.uppercased() : String(w)
        }.joined(separator: " ").trimmingCharacters(in: CharacterSet(charactersIn: " ,;-.:!?"))
        return t.prefix(1).uppercased() + t.dropFirst()
    }

    /// Relative words ("tomorrow") resolve against the system clock (NSDataDetector has no public reference date);
    /// `now` is used to push a time that already passed today ("call mom at 5pm" said at 6pm) to tomorrow.
    static func isReminder(_ raw: String) -> Bool {
        remindMe.firstMatch(in: raw, range: NSRange(raw.startIndex..., in: raw)) != nil
    }

    static func parse(_ raw: String, now: Date) -> Parsed {
        let raw = remindMe.stringByReplacingMatches(in: raw, range: NSRange(raw.startIndex..., in: raw), withTemplate: " ")
        let typed = raw.split(whereSeparator: \.isWhitespace).map(String.init)
        let fixed = typed.map { $0.replacing(#/[A-Za-z0-9]+/#) { fix(String($0.output)) } }
        var text = fixed.joined(separator: " ")
        // Fillers off the ends; a fixed word the parse didn't use goes back as typed, so "your" never becomes "hour" in a title.
        func title(_ rest: String) -> String {
            var words = rest.split(separator: " ").map(String.init)
            func bare(_ w: String) -> String { w.lowercased().trimmingCharacters(in: CharacterSet(charactersIn: ",.;-")) }
            while let w = words.last, fillers.contains(bare(w)) { words.removeLast() }
            while let w = words.first, fillers.contains(bare(w)) { words.removeFirst() }
            var next = 0
            let t = tidy(words.map { w in
                guard let k = fixed[next...].firstIndex(of: w) else { return w }
                next = k + 1
                return typed[k]
            }.joined(separator: " "))
            return t.isEmpty ? tidy(raw) : t
        }
        var minutes = 60
        if let m = duration.firstMatch(in: text, range: NSRange(text.startIndex..., in: text)), let r = Range(m.range, in: text) {
            func group(_ i: Int) -> String? { Range(m.range(at: i), in: text).map { String(text[$0]) } }
            let n = group(1) != nil ? 30 : group(2) != nil ? 90
                : group(3).flatMap(Double.init).map { group(4)!.lowercased().hasPrefix("h") ? Int($0 * 60) : Int($0) } ?? 60
            if n > 0 { minutes = n; text = text.replacingCharacters(in: r, with: " ").trimmingCharacters(in: .whitespaces) }
        }
        let cal = Calendar.current
        var day: Date?
        if let m = ordinal.firstMatch(in: text, range: NSRange(text.startIndex..., in: text)), let r = Range(m.range, in: text),
           let n = Range(m.range(at: 1), in: text).flatMap({ Int(text[$0]) }),
           monthBefore.firstMatch(in: text, range: NSRange(text.startIndex..<r.lowerBound, in: text)) == nil,
           let d = dayOfMonth(n, from: now, cal: cal) {
            day = d
            text = text.replacingCharacters(in: r, with: " ")
        }
        guard let det = try? NSDataDetector(types: NSTextCheckingResult.CheckingType.date.rawValue),
              let m = det.firstMatch(in: text, range: NSRange(text.startIndex..., in: text)),
              var date = m.date, let r = Range(m.range, in: text) else { return (title(text), day, false, minutes) }
        let phrase = String(text[r])
        let hasTime = timeWords.firstMatch(in: phrase, range: NSRange(phrase.startIndex..., in: phrase)) != nil
        if let day {   // the ordinal's day, with the time the detector found (if any)
            let t = cal.dateComponents([.hour, .minute], from: date)
            let at = hasTime ? cal.date(bySettingHour: t.hour ?? 0, minute: t.minute ?? 0, second: 0, of: day)! : day
            return (title(text.replacingCharacters(in: r, with: " ")), at, hasTime, minutes)
        }
        if hasTime {
            // "3-5pm" comes back as 3pm lasting 2 hours.
            if m.duration > 0, minutes == 60 { minutes = Int(m.duration / 60) }
            if date < now, now.timeIntervalSince(date) < 86_400 { date = cal.date(byAdding: .day, value: 1, to: date)! }
        } else {
            if m.duration > 0 { date += m.duration }   // "due next Monday" comes back as a range ending on Monday
            date = cal.startOfDay(for: date)
        }
        return (title(text.replacingCharacters(in: r, with: " ")), date, hasTime, minutes)
    }

    /// The polished line's reading when it means the same day, time and length as the raw text; otherwise the raw reading.
    static func polished(_ raw: String, now: Date, polisher: (String) async -> String? = polish) async -> Parsed {
        let plain = parse(raw, now: now)
        guard let line = await polisher(raw) else { return plain }
        let p = parse(line, now: now)
        // Same words in common catches a model that dropped or swapped the title; "apt" → "appointment" alone still passes.
        let shared = !Set(p.title.lowercased().split(separator: " ")).isDisjoint(with: plain.title.lowercased().split(separator: " "))
        return p.date == plain.date && p.hasTime == plain.hasTime && p.minutes == plain.minutes && shared ? p : plain
    }

    /// Apple's on-device model rewrites the line clean and correctly spelled. Nil without the model, on an error, or after 3 s.
    static func polish(_ raw: String) async -> String? {
        #if canImport(FoundationModels)
        guard #available(macOS 26, *), SystemLanguageModel.default.isAvailable else { return nil }
        return await withTaskGroup(of: String?.self) { g in
            g.addTask {
                let session = LanguageModelSession(instructions: polishInstructions)
                guard let out = try? await session.respond(to: raw, options: GenerationOptions(samplingMode: .greedy)) else { return nil }
                let line = out.content.split(whereSeparator: \.isNewline).first.map(String.init) ?? ""
                return line.trimmingCharacters(in: CharacterSet(charactersIn: "\"“” "))
            }
            g.addTask { try? await Task.sleep(for: .seconds(3)); return nil }
            defer { g.cancelAll() }
            return await g.next() ?? nil
        }
        #else
        return nil
        #endif
    }

    private static let polishInstructions = """
        You tidy lines typed into a calendar's quick add. Rewrite the line as one clean, correctly spelled English line.
        Keep every day, date, time and duration and every name exactly as meant. Write times like 11:30pm, durations like \
        "for half an hour", and acronyms in capitals. You may add a small linking word such as "with" when the line implies it. \
        Never invent details, never add a day, time, place or person that is not there. Reply with the line only.
        Examples:
        dentist apt fri 3pm -> Dentist appointment Friday 3pm
        call mum tmrw at 5 for 10 mins -> Call Mum tomorrow at 5 for 10 minutes
        """
}

/// Day math shared by habits, focus streaks and heatmaps.
enum Days {
    /// Days in a row ending today (or yesterday, so an unfinished today doesn't break the streak).
    static func streak(_ dates: [Date], today: Date = .now, cal: Calendar = .current) -> Int {
        let set = Set(dates.map { cal.startOfDay(for: $0) })
        var day = cal.startOfDay(for: today)
        if !set.contains(day) { day = cal.date(byAdding: .day, value: -1, to: day)! }
        var n = 0
        while set.contains(day) { n += 1; day = cal.date(byAdding: .day, value: -1, to: day)! }
        return n
    }

    /// Counts per day as `weeks` columns of 7 days, oldest first; the last column is the current week.
    static func heatmap(_ dates: [Date], weeks: Int = 12, today: Date = .now, cal: Calendar = .current) -> [[Int]] {
        var grid = Array(repeating: Array(repeating: 0, count: 7), count: weeks)
        let thisWeek = cal.dateInterval(of: .weekOfYear, for: today)!.start
        let first = cal.date(byAdding: .weekOfYear, value: -(weeks - 1), to: thisWeek)!
        for d in dates {
            guard let i = cal.dateComponents([.day], from: first, to: cal.startOfDay(for: d)).day, i >= 0, i < weeks * 7 else { continue }
            grid[i / 7][i % 7] += 1
        }
        return grid
    }

    static var weekStart: Date { Calendar.current.dateInterval(of: .weekOfYear, for: .now)!.start }
}

@MainActor final class Planner: ObservableObject {
    static let shared = Planner()
    let store = EKEventStore()
    @Published var nextEvent: PlanEvent?
    @Published var todayTasks: [PlanTask] = []
    @Published var todayEvents: [PlanEvent] = []
    @Published var completedThisWeek = 0
    @Published var calendarAccess = EKEventStore.authorizationStatus(for: .event) == .fullAccess
    @Published var reminderAccess = EKEventStore.authorizationStatus(for: .reminder) == .fullAccess
    private var notified: Set<String> = []
    private var ticker: Timer?

    var askedBefore: Bool {
        EKEventStore.authorizationStatus(for: .event) != .notDetermined && EKEventStore.authorizationStatus(for: .reminder) != .notDetermined
    }
    /// True while a calendar event is happening (break reminders stay quiet).
    var inEvent: Bool { todayEvents.contains { $0.start <= .now && $0.end > .now } }

    private init() {
        NotificationCenter.default.addObserver(forName: .EKEventStoreChanged, object: store, queue: .main) { _ in
            Task { @MainActor in await Planner.shared.refresh() }
        }
        // Once a minute: refresh and announce events starting within 10 minutes and tasks coming due.
        ticker = Timer.scheduledTimer(withTimeInterval: 60, repeats: true) { _ in
            Task { @MainActor in await Planner.shared.refresh(); Planner.shared.announce(); Deadlines.announce() }
        }
        // EventKit only shows what macOS last fetched from Outlook/Exchange. Every 5 min ask it to fetch again, so an event
        // deleted in Outlook leaves Deck (and the phone's copy of the Mac's events) without waiting for Calendar's schedule.
        Timer.scheduledTimer(withTimeInterval: 300, repeats: true) { _ in
            Task { @MainActor in Planner.shared.store.refreshSourcesIfNecessary() }
        }
    }

    /// Asks once; if the answer was already no, opens the right Privacy pane instead.
    func requestAccess() async {
        guard await Permission.explain(.calendar) else { return }
        let asked = askedBefore
        calendarAccess = (try? await store.requestFullAccessToEvents()) ?? false
        reminderAccess = (try? await store.requestFullAccessToReminders()) ?? false
        if asked && !(calendarAccess && reminderAccess) {
            let pane = calendarAccess ? "Privacy_Reminders" : "Privacy_Calendars"
            NSWorkspace.shared.open(URL(string: "x-apple.systempreferences:com.apple.preference.security?\(pane)")!)
        }
        await refresh()
    }

    func refresh() async {
        let cal = Calendar.current, now = Date.now
        let today = cal.startOfDay(for: now), tomorrow = cal.date(byAdding: .day, value: 1, to: today)!
        // Access may have been granted in System Settings since last time.
        calendarAccess = EKEventStore.authorizationStatus(for: .event) == .fullAccess
        reminderAccess = EKEventStore.authorizationStatus(for: .reminder) == .fullAccess
        if calendarAccess {
            let events = store.events(matching: store.predicateForEvents(withStart: today, end: cal.date(byAdding: .day, value: 8, to: today)!, calendars: nil))
                .filter { !$0.isAllDay }.sorted { $0.startDate < $1.startDate }.map(PlanEvent.init)
            todayEvents = events.filter { $0.start < tomorrow }
            nextEvent = events.first { $0.end > now }
        }
        if reminderAccess {
            let open = await reminders(store.predicateForIncompleteReminders(withDueDateStarting: nil, ending: nil, calendars: nil))
            todayTasks = open.filter { ($0.due ?? .distantPast) < tomorrow }
                .sorted { ($0.due ?? .distantFuture) < ($1.due ?? .distantFuture) }
            completedThisWeek = await reminders(store.predicateForCompletedReminders(withCompletionDateStarting: Days.weekStart, ending: now, calendars: nil)).count
        }
    }

    /// Every incomplete reminder, for the phone link.
    func openTasks() async -> [PlanTask] {
        guard reminderAccess else { return [] }
        return await reminders(store.predicateForIncompleteReminders(withDueDateStarting: nil, ending: nil, calendars: nil))
    }

    private func reminders(_ predicate: NSPredicate) async -> [PlanTask] {
        await withCheckedContinuation { cont in
            store.fetchReminders(matching: predicate) { list in
                cont.resume(returning: (list ?? []).map { r in
                    let c = r.dueDateComponents
                    return PlanTask(id: r.calendarItemIdentifier, title: r.title ?? "", due: c.flatMap { Calendar.current.date(from: $0) },
                                    done: r.isCompleted, hasTime: c?.hour != nil)
                })
            }
        }
    }

    private func announce() {
        let now = Date.now
        for e in todayEvents where e.start > now && e.start <= now + 600 && notified.insert("e\(e.id)\(e.start)").inserted {
            Store.log("\(e.title) starts at \(clock(e.start))", kind: "event", urgent: true)
        }
        // Only tasks that came due in the last 10 minutes, so a relaunch doesn't repeat old ones.
        for t in todayTasks where t.hasTime {
            guard let due = t.due, due <= now, due > now - 600, notified.insert("t\(t.id)").inserted else { continue }
            Store.log("\(t.title) is due now", kind: "task", urgent: true)
        }
    }

    // MARK: changes

    func addTask(_ title: String, due: Date? = nil, hasTime: Bool = false) {
        let r = EKReminder(eventStore: store)
        r.title = title
        r.calendar = store.defaultCalendarForNewReminders()
        if let due { r.dueDateComponents = dueComponents(due, hasTime: hasTime) }
        try? store.save(r, commit: true)
        Task { await refresh() }
    }

    func addEvent(_ title: String, start: Date, minutes: Int = 60) {
        let e = EKEvent(eventStore: store)
        e.title = title
        e.startDate = start
        e.endDate = start + Double(minutes * 60)
        e.calendar = store.defaultCalendarForNewEvents
        try? store.save(e, span: .thisEvent)
        Task { await refresh() }
    }

    /// "Type it like you'd say it": a time makes an event, a day makes a reminder due then, nothing makes a plain reminder.
    /// "remind me to …" always makes a reminder.
    func quickAdd(_ text: String) {
        let p = QuickAdd.parse(text, now: .now)
        guard !p.title.isEmpty else { return }
        if !QuickAdd.isReminder(text), let date = p.date, p.hasTime, calendarAccess { addEvent(p.title, start: date, minutes: p.minutes) }
        else { addTask(p.title, due: p.date, hasTime: p.hasTime) }
    }

    /// Calendars that take new events, Outlook's first.
    var writableCalendars: [EKCalendar] {
        store.calendars(for: .event).filter(\.allowsContentModifications).sorted { Self.isOutlook($0) && !Self.isOutlook($1) }
    }

    /// An Exchange account, or one named Outlook, Microsoft or Exchange.
    static func isOutlook(_ c: EKCalendar) -> Bool {
        c.source.sourceType == .exchange || ["Outlook", "Microsoft", "Exchange"].contains { c.source.title.localizedCaseInsensitiveContains($0) }
    }

    /// Quick add's calendar: the one picked before if it's still there, else Outlook's, else the default.
    func quickAddCalendar(id: String) -> EKCalendar? {
        let list = writableCalendars
        return list.first { $0.calendarIdentifier == id } ?? list.first(where: Self.isOutlook) ?? store.defaultCalendarForNewEvents
    }

    /// An event from quick add, with an alert 15 minutes before, or at 6 pm the evening before for an all-day one.
    func addQuickEvent(_ title: String, start: Date, minutes: Int, allDay: Bool, calendar: EKCalendar?) -> Bool {
        let e = EKEvent(eventStore: store)
        e.title = title
        e.isAllDay = allDay
        e.startDate = start
        e.endDate = allDay ? start : start + Double(minutes * 60)
        e.calendar = calendar ?? store.defaultCalendarForNewEvents
        e.addAlarm(EKAlarm(relativeOffset: allDay ? -6 * 3600 : -15 * 60))
        guard (try? store.save(e, span: .thisEvent)) != nil else { return false }
        Task { await refresh() }
        return true
    }

    func complete(_ task: PlanTask) {
        guard let r = store.calendarItem(withIdentifier: task.id) as? EKReminder else { return }
        r.isCompleted = true
        try? store.save(r, commit: true)
        Task { await refresh() }
    }

    func setDue(_ task: PlanTask, _ date: Date?) {
        guard let r = store.calendarItem(withIdentifier: task.id) as? EKReminder else { return }
        r.dueDateComponents = date.map { dueComponents($0, hasTime: false) }
        try? store.save(r, commit: true)
        Task { await refresh() }
    }

    /// Dropping a task on the timeline blocks an hour for it.
    func block(taskID: String, at start: Date) {
        guard let t = todayTasks.first(where: { $0.id == taskID }) else { return }
        addEvent(t.title, start: start)
    }

    private func dueComponents(_ d: Date, hasTime: Bool) -> DateComponents {
        Calendar.current.dateComponents(hasTime ? [.year, .month, .day, .hour, .minute] : [.year, .month, .day], from: d)
    }
}

private extension PlanEvent {
    init(_ e: EKEvent) {
        var hex: UInt32?
        if let c = e.calendar?.cgColor.flatMap({ NSColor(cgColor: $0)?.usingColorSpace(.sRGB) }) {
            hex = UInt32(c.redComponent * 255) << 16 | UInt32(c.greenComponent * 255) << 8 | UInt32(c.blueComponent * 255)
        }
        self.init(id: e.eventIdentifier ?? UUID().uuidString, title: e.title ?? "", start: e.startDate, end: e.endDate, colorHex: hex)
    }
}
