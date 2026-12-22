package com.nav.deck

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

class QuickParseTests {
    // Monday 16 Nov 2026, 10:00. Pinned so the tests don't depend on when they run.
    private val now = LocalDateTime.of(2026, 11, 16, 10, 0)
    private fun p(s: String, at: LocalDateTime = now) = QuickParse.parse(s, at)
    private fun at(month: Int, day: Int, h: Int = 0, m: Int = 0, year: Int = 2026) = LocalDateTime.of(year, month, day, h, m)

    // MARK: Deck's Mac cases (Tests/DeckTests/PlanFocusTests.swift)

    @Test fun dentistTomorrow() {
        val r = p("Dentist tomorrow 3pm")
        assertEquals("Dentist", r.title)
        assertTrue(r.hasTime)
        assertEquals(at(11, 17, 15), r.start)
    }

    @Test fun weekdayWithTime() {
        val r = p("Lunch with Sam Friday 1pm")
        assertEquals("Lunch with Sam", r.title)
        assertEquals(at(11, 20, 13), r.start)
    }

    @Test fun dueNextMondayHasNoTime() {
        val r = p("Report due next Monday")
        assertEquals("Report", r.title)
        assertFalse(r.hasTime)
        assertEquals(at(11, 23), r.start)
    }

    @Test fun noDateAtAll() {
        val r = p("  Buy milk ")
        assertEquals("Buy milk", r.title)
        assertNull(r.start)
        assertFalse(r.hasTime)
    }

    @Test fun timeOnlyIsToday() {
        val r = p("call mom at 5pm")
        assertEquals("Call mom", r.title)
        assertEquals(at(11, 16, 17), r.start)
    }

    @Test fun timeThatPassedMovesToTomorrow() {
        assertEquals(at(11, 17, 17), p("call mom at 5pm", at = at(11, 16, 18)).start)
    }

    @Test fun noonTomorrow() {
        val r = p("Meet Jo at noon tomorrow")
        assertEquals("Meet Jo", r.title)
        assertEquals(at(11, 17, 12), r.start)
    }

    // MARK: Durations

    @Test fun theUsualSentence() {
        val r = p("meeting with prof tomorrow at 3 for an hour")
        assertEquals("Meeting with prof", r.title)
        assertEquals(at(11, 17, 15), r.start)
        assertEquals(60, r.minutes)
    }

    @Test fun minutesAndHours() {
        assertEquals(15, p("Standup at 9:30 for 15 min").minutes)
        assertEquals(120, p("Group study friday 4pm for 2 hours").minutes)
        assertEquals(90, p("Lab tomorrow 2pm for 1.5 hrs").minutes)
        assertEquals(30, p("Call tomorrow 11am for half an hour").minutes)
        // The screenshot bug: "about" between "for" and the length.
        p("rrc antony meet tomorrow 11:30pm for about half an hour").let { assertEquals(30, it.minutes); assertEquals("RRC antony meet", it.title) }
        assertEquals(30, p("Call tomorrow 11am for half hour").minutes)
        assertEquals(90, p("Call tomorrow 11am for an hour and a half").minutes)
        assertEquals(45, p("Call tomorrow 11am for around 45 min").minutes)
        assertEquals(QuickParse.DEFAULT_MINUTES, p("Dentist tomorrow 3pm").minutes)
    }

    @Test fun clockTimeThatPassedMovesToTomorrow() {
        val r = p("Standup at 9:30 for 15 min")
        assertEquals("Standup", r.title)
        assertEquals(at(11, 17, 9, 30), r.start)
    }

    // MARK: Dates

    @Test fun dayFirstNumericDate() {
        val r = p("Viva 17/11 at 2pm")
        assertEquals("Viva", r.title)
        assertEquals(at(11, 17, 14), r.start)
    }

    @Test fun dayMonthWithoutTime() {
        val r = p("Submit lab report 5 dec")
        assertEquals("Submit lab report", r.title)
        assertFalse(r.hasTime)
        assertEquals(at(12, 5), r.start)
    }

    @Test fun pastMonthRollsToNextYear() {
        assertEquals(at(1, 10, 9, year = 2027), p("Exam Jan 10 9am").start)
    }

    @Test fun inSomeDays() {
        assertEquals(at(11, 19), p("Group study in 3 days").start)
        assertEquals(at(11, 30), p("Return books in 2 weeks").start)
    }

    @Test fun dayAfterTomorrow() {
        val r = p("Haircut day after tomorrow 6pm")
        assertEquals("Haircut", r.title)
        assertEquals(at(11, 18, 18), r.start)
    }

    @Test fun invalidDateStaysInTitle() {
        val r = p("Pay 31/02")
        assertNull(r.start)
        assertEquals("Pay 31/02", r.title)
    }

    // MARK: Times and titles

    @Test fun bareAtHourMeansAfternoonUpToSeven() {
        assertEquals(at(11, 16, 19), p("Call at 7").start)
        assertEquals(at(11, 17, 9), p("Gym tomorrow at 9").start)
    }

    @Test fun fillerInTheMiddleGoesWithItsTime() {
        assertEquals("Lunch with Sam", p("Lunch at 1pm with Sam").title)
        assertEquals("Lunch with Sam", p("Lunch on Friday with Sam").title)
    }

    @Test fun weekdayNamesInsideWordsAreIgnored() {
        val r = p("Monitor review Friday 1pm")
        assertEquals("Monitor review", r.title)
        assertEquals(at(11, 20, 13), r.start)
    }

    @Test fun sameWeekdayLaterTodayStaysToday() {
        assertEquals(at(11, 16, 15), p("Sync Monday 3pm").start)
    }

    @Test fun sameWeekdayEarlierTodayMeansNextWeek() {
        assertEquals(at(11, 23, 9), p("Sync Monday 9am").start)
    }

    @Test fun amPmWithDotsAndSpaces() {
        assertEquals(at(11, 17, 7, 45), p("Flight tomorrow 7:45 a.m.").start)
        assertEquals("Flight", p("Flight tomorrow 7:45 a.m.").title)
    }

    @Test fun commaBeforeDateIsDropped() {
        assertEquals("Lunch with Sam", p("Lunch with Sam, Friday 1pm").title)
    }

    // MARK: Typos (same cases as PlanFocusTests.swift)

    @Test fun typosInDayWords() {
        for (s in listOf("Gym tomorow 6pm", "Gym tommorow 6pm", "Gym tmrw 6pm", "Gym tmw 6pm", "Gym 2moro 6pm")) {
            assertEquals(s, at(11, 17, 18), p(s).start)
            assertEquals(s, "Gym", p(s).title)
        }
        assertEquals(at(11, 18, 18), p("Gym wendesday 6pm").start)
        assertEquals(at(11, 19, 18), p("Gym thrusday 6pm").start)
        assertEquals(at(11, 20, 18), p("Gym fridya 6pm").start)
    }

    @Test fun typosInLengths() {
        assertEquals(30, p("Call tomorrow 11am for hlaf an hour").minutes)
        assertEquals(60, p("Call tomorrow 11am for an hoir").minutes)
        assertEquals(20, p("Call tomorrow 11am for 20 minuts").minutes)
        assertEquals("Call", p("Call tomorrow 11am for 20 minuts").title)
    }

    @Test fun theScreenshotSentence() {
        val r = p("rrc antony meet tonight 11:30 for about half an hour")
        assertEquals("RRC antony meet", r.title)
        assertEquals(at(11, 16, 23, 30), r.start)
        assertEquals(30, r.minutes)
        assertEquals(at(11, 17, 23, 30), p("rrc antony meet tmrw 1130pm for abt half an hr").start)
        assertEquals(30, p("rrc antony meet tmrw 1130pm for abt half an hr").minutes)
    }

    @Test fun realWordsNearKeywordsStayAsTyped() {
        assertEquals("Monica", p("Monica tomorrow").title)
        assertEquals("Call your mum soon", p("call your mum soon").title)
        assertNull(p("call your mum soon").start)
        assertEquals("Dinner for four", p("dinner for four tomorrow 7pm").title)
        assertEquals("Book the hall", p("book the hall friday").title)
        assertEquals("Sat with Sam", p("Sat with Sam tomorrow 3pm").title)
        assertEquals("Reply to text", p("reply to text friday").title)
    }

    // MARK: Tidy titles

    @Test fun tidyTitles() {
        assertEquals("RRC meet with Antony", p("rrc meet with Antony tomorrow 3pm").title)
        assertEquals("Gym with Sam", p("  gym   with Sam,  tomorrow 3pm").title)
        assertEquals("Call Dr Patel", p("call Dr Patel tomorrow").title)
        assertEquals("Dr smith", p("dr smith tomorrow").title)
        assertEquals("CS lab with iPhone team", p("cs lab with iPhone team friday 2pm").title)
        assertEquals("Buy milk", p("buy milk!").title)
    }

    // MARK: Smart polish acceptance (Mac: testPolishKeptOnlyWhenItMeansTheSameTime). No model calls in tests.

    @Test fun polishKeptOnlyWhenItMeansTheSameTime() {
        val raw = "rrc antony meet tmrw 1130pm for abt half an hr"
        assertEquals("RRC antony meet", p(raw).title)
        assertEquals(
            "RRC meeting with Antony",
            QuickParse.polishedTitle(raw, "RRC meeting with Antony tomorrow 11:30pm for half an hour", now),
        )
        for (bad in listOf(
            "RRC meeting with Antony tomorrow 10:30pm for half an hour",   // other time
            "RRC meeting with Antony tomorrow 11:30pm for an hour",        // other length
            "RRC meeting with Antony Friday 11:30pm for half an hour",     // other day
            "tomorrow 11:30pm for half an hour",                           // title gone
            "Dentist tomorrow 11:30pm for half an hour",                   // title swapped
        )) assertNull(bad, QuickParse.polishedTitle(raw, bad, now))
    }

    @Test fun polishExpandsWordsWithoutADate() {
        assertEquals("Dentist appointment", QuickParse.polishedTitle("dentist apt", "Dentist appointment", now))
        assertNull(QuickParse.polishedTitle("dentist apt", "Dentist appointment Friday", now))
    }

    @Test fun polishOutputCleanUp() {
        assertEquals("Call Mum tomorrow at 5", SmartPolish.clean("\n\"Call Mum tomorrow at 5\"\nSure!"))
        assertEquals("Dentist appointment Friday 3pm", SmartPolish.clean("dentist apt fri 3pm -> Dentist appointment Friday 3pm"))
        assertNull(SmartPolish.clean("  \n "))
    }

    // MARK: a day of the month without a month (the 2026-12-18 bug: "dinner on 22nd 8pm" went to tomorrow)

    @Test fun ordinalDayThisMonth() {
        val r = p("dinner on 22nd 8pm")
        assertEquals("Dinner", r.title)
        assertEquals(at(11, 22, 20), r.start)
        assertEquals(at(11, 16), p("pay rent on the 16th").start)
        assertEquals("Pay rent", p("pay rent on the 16th").title)
    }

    @Test fun ordinalDayPastMovesToNextMonth() {
        assertEquals(at(12, 3), p("bins the 3rd").start)
        assertEquals(at(12, 1), p("invoice 1st").start)
        // November has no 31st, so the next month that does.
        assertEquals(at(12, 31), p("party on the 31st").start)
        assertEquals(at(1, 31, year = 2027), p("x 31st", LocalDateTime.of(2026, 12, 31, 23, 0).plusDays(1)).start)
    }

    @Test fun ordinalWithMonthStillWorks() {
        assertEquals(at(12, 22), p("trip on the 22nd of December").start)
        assertEquals(at(12, 2), p("dec 2nd party").start)
    }

    // MARK: "remind me"

    @Test fun remindMeIsAReminderWithoutThePhrase() {
        assertTrue(QuickParse.isReminder("Remind me to call mum tomorrow 5pm"))
        assertTrue(QuickParse.isReminder("call mum, remind me"))
        assertFalse(QuickParse.isReminder("reminders review"))
        assertFalse(QuickParse.isReminder("Lunch with Sam Friday 1pm"))
        val r = p("Remind me to call mum tomorrow 5pm")
        assertEquals("Call mum", r.title)
        assertEquals(at(11, 17, 17), r.start)
        assertEquals("Call mum", p("call mum, remind me").title)
        assertEquals("Buy milk", p("remind me buy milk").title)
    }

    // MARK: the big table (2026-12-22: "tomm" wasn't tomorrow). Monday 16 Nov 2026, 10:00. Null start: no day or time.

    private class Case(val text: String, val title: String, val start: LocalDateTime?, val hasTime: Boolean = true, val minutes: Int = 60)

    @Test fun shorthandTyposTimesAndRanges() {
        fun c(text: String, title: String, start: LocalDateTime?, hasTime: Boolean = start?.let { it.hour != 0 || it.minute != 0 } ?: false, minutes: Int = 60) =
            Case(text, title, start, hasTime, minutes)
        val cases = listOf(
            // tomorrow, however it's typed
            c("meeting tomm at 3", "Meeting", at(11, 17, 15)),
            c("meeting tomm 3pm", "Meeting", at(11, 17, 15)),
            c("gym tmrw 6pm", "Gym", at(11, 17, 18)),
            c("gym tmr 6pm", "Gym", at(11, 17, 18)),
            c("gym tmrrw 6pm", "Gym", at(11, 17, 18)),
            c("gym tmrow 6pm", "Gym", at(11, 17, 18)),
            c("gym tomo 6pm", "Gym", at(11, 17, 18)),
            c("gym 2moro 6pm", "Gym", at(11, 17, 18)),
            c("gym 2morrow 6pm", "Gym", at(11, 17, 18)),
            c("gym tommorow 6pm", "Gym", at(11, 17, 18)),
            c("gym tomorow 6pm", "Gym", at(11, 17, 18)),
            c("gym tommorrow 6pm", "Gym", at(11, 17, 18)),
            c("Gym Tomm 6PM", "Gym", at(11, 17, 18)),
            // today, tonight, later
            c("lunch tdy 1pm", "Lunch", at(11, 16, 13)),
            c("lunch 2day 1pm", "Lunch", at(11, 16, 13)),
            c("party tonite at 9", "Party", at(11, 16, 21)),
            c("party tonight 11:30", "Party", at(11, 16, 23, 30)),
            c("party tonight", "Party", at(11, 16)),
            c("dinner tomorrow night at 8", "Dinner", at(11, 17, 20)),
            c("haircut day after tomorrow 6pm", "Haircut", at(11, 18, 18)),
            c("haircut overmorrow 6pm", "Haircut", at(11, 18, 18)),
            c("haircut day after tomm 6pm", "Haircut", at(11, 18, 18)),
            c("review next week", "Review", at(11, 23)),
            c("review nxt wk", "Review", at(11, 23)),
            c("exam in a week", "Exam", at(11, 23)),
            // weekdays, short and misspelt
            c("sync next mon 2pm", "Sync", at(11, 23, 14)),
            c("sync this fri 2pm", "Sync", at(11, 20, 14)),
            c("standup mon 2pm", "Standup", at(11, 16, 14)),
            c("standup tue 9am", "Standup", at(11, 17, 9)),
            c("standup tues 9am", "Standup", at(11, 17, 9)),
            c("standup wed 9am", "Standup", at(11, 18, 9)),
            c("standup weds 9am", "Standup", at(11, 18, 9)),
            c("standup thu 9am", "Standup", at(11, 19, 9)),
            c("standup thur 9am", "Standup", at(11, 19, 9)),
            c("standup thurs 9am", "Standup", at(11, 19, 9)),
            c("standup fri 9am", "Standup", at(11, 20, 9)),
            c("standup sat 9am", "Standup", at(11, 21, 9)),
            c("standup sun 9am", "Standup", at(11, 22, 9)),
            c("gym wendesday 6pm", "Gym", at(11, 18, 18)),
            c("gym thrusday 6pm", "Gym", at(11, 19, 18)),
            c("gym tuseday 6pm", "Gym", at(11, 17, 18)),
            c("gym saturady 6pm", "Gym", at(11, 21, 18)),
            // times
            c("call tomorrow 3 pm", "Call", at(11, 17, 15)),
            c("call tomorrow 3p", "Call", at(11, 17, 15)),
            c("call tomorrow 15:00", "Call", at(11, 17, 15)),
            c("call tomorrow at 1500", "Call", at(11, 17, 15)),
            c("call tomorrow at 3.30", "Call", at(11, 17, 15, 30)),
            c("call tomorrow 3:30pm", "Call", at(11, 17, 15, 30)),
            c("call tomorrow 3.30pm", "Call", at(11, 17, 15, 30)),
            c("call tomorrow at 3:30", "Call", at(11, 17, 15, 30)),
            c("call tomorrow at 07:30", "Call", at(11, 17, 7, 30)),
            c("call tomorrow noon", "Call", at(11, 17, 12)),
            c("call tomorrow midnight", "Call", at(11, 17), hasTime = true),
            c("call at 3 o'clock tomorrow", "Call", at(11, 17, 15)),
            c("call @ 3pm tomorrow", "Call", at(11, 17, 15)),
            c("call @3 tomorrow", "Call", at(11, 17, 15)),
            c("run tomorrow morning", "Run", at(11, 17, 9)),
            c("run tomorrow morning at 7", "Run", at(11, 17, 7)),
            c("drinks tomorrow evening", "Drinks", at(11, 17, 18)),
            c("drinks fri evening at 7", "Drinks", at(11, 20, 19)),
            c("call mum this evening", "Call mum", at(11, 16, 18)),
            c("call mum in the morning", "Call mum", at(11, 17, 9)),
            // lengths and ranges
            c("study tomorrow 3pm for an hour", "Study", at(11, 17, 15)),
            c("study tomorrow 3pm for 1.5h", "Study", at(11, 17, 15), minutes = 90),
            c("study tomorrow 3pm for 90 min", "Study", at(11, 17, 15), minutes = 90),
            c("study tomorrow 3pm for 1h30", "Study", at(11, 17, 15), minutes = 90),
            c("study tomorrow 3pm for 1 hr 15 mins", "Study", at(11, 17, 15), minutes = 75),
            c("study tomorrow 3-5pm", "Study", at(11, 17, 15), minutes = 120),
            c("study tomorrow 3 to 5", "Study", at(11, 17, 15), minutes = 120),
            c("study tomorrow from 3 to 5pm", "Study", at(11, 17, 15), minutes = 120),
            c("study tomorrow 10am-12pm", "Study", at(11, 17, 10), minutes = 120),
            c("study tomorrow 11-1pm", "Study", at(11, 17, 11), minutes = 120),
            c("study tomorrow 10:30-11:45", "Study", at(11, 17, 10, 30), minutes = 75),
            c("study tomorrow 10:30–11:45", "Study", at(11, 17, 10, 30), minutes = 75),
            c("study tomorrow between 2 and 4pm", "Study", at(11, 17, 14), minutes = 120),
            c("study 3pm-5pm tomorrow", "Study", at(11, 17, 15), minutes = 120),
            c("shift tomorrow 22:00-02:00", "Shift", at(11, 17, 22), minutes = 240),
            // dates
            c("dinner 22nd", "Dinner", at(11, 22)),
            c("dinner dec 22", "Dinner", at(12, 22)),
            c("dinner 22 Dec", "Dinner", at(12, 22)),
            c("dinner 22/12", "Dinner", at(12, 22)),
            c("dinner 12/22", "Dinner", at(12, 22)),
            c("dinner Tue 22 Dec 7pm", "Dinner", at(12, 22, 19)),
            c("dinner on the 22nd at 8", "Dinner", at(11, 22, 8)),   // 8 to 11 stay morning, like "at 9"
            // words that only look like dates or times
            c("tomato soup tomorrow", "Tomato soup", at(11, 17)),
            c("monitor setup friday", "Monitor setup", at(11, 20)),
            c("satisfy survey tomorrow", "Satisfy survey", at(11, 17)),
            c("Sunday school tomorrow 10am", "Sunday school", at(11, 17, 10)),
            c("read chapters 3-5 tomorrow", "Read chapters 3-5", at(11, 17)),
            c("pages 10-20 tomorrow", "Pages 10-20", at(11, 17)),
            c("questions 3 and 5", "Questions 3 and 5", null),
            c("buy milk", "Buy milk", null),
            c("Tom's party friday", "Tom's party", at(11, 20)),
            c("flat 3a viewing tomorrow", "Flat 3a viewing", at(11, 17)),
            c("take 2 tablets tomorrow", "Take 2 tablets", at(11, 17)),
            c("midway review friday", "Midway review", at(11, 20)),
            c("tomorrows plan", "Tomorrows plan", null),
            c("wedding friday 2pm", "Wedding", at(11, 20, 14)),
            c("version 2.10 release tomorrow", "Version 2.10 release", at(11, 17)),
            c("room 101 at 9 tomorrow", "Room 101", at(11, 17, 9)),
        )
        assertTrue(cases.size >= 60)
        val wrong = cases.mapNotNull { k ->
            val r = p(k.text)
            val got = "${r.title} | ${r.start} | ${r.hasTime} | ${r.minutes}"
            val want = "${k.title} | ${k.start} | ${k.hasTime} | ${k.minutes}"
            if (got != want) "${k.text}\n   got  $got\n   want $want" else null
        }
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    // MARK: the event page's day-and-time field reads back as the same event

    @Test fun eventTimesRoundTrip() {
        val zone = ZoneId.of("Europe/London")
        val b = at(12, 22, 15).atZone(zone).toInstant()
        val h = Happening("Viva", b, b.plusSeconds(90 * 60), false)
        assertEquals("22 Dec 15:00-16:30", whenText(h, zone))
        val r = p(whenText(h, zone))
        assertEquals(at(12, 22, 15), r.start)
        assertEquals(90, r.minutes)
        val t = Times.of(r, zone)!!
        assertEquals(b.toEpochMilli(), t.start)
        assertEquals(b.plusSeconds(90 * 60).toEpochMilli(), t.end)
        assertEquals("P5400S", t.duration)
        assertFalse(t.allDay)

        val allDay = Happening("Trip", at(12, 22).atZone(zone).toInstant(), at(12, 23).atZone(zone).toInstant(), true)
        assertEquals("22 Dec", whenText(allDay, zone))
        val d = Times.of(p(whenText(allDay, zone)), zone)!!
        assertEquals(Instant.parse("2026-12-22T00:00:00Z").toEpochMilli(), d.start)
        assertEquals(at(12, 23).toInstant(ZoneOffset.UTC).toEpochMilli(), d.end)
        assertEquals("UTC", d.zone)
        assertEquals("P1D", d.duration)
        assertTrue(d.allDay)
        assertNull(Times.of(p("buy milk"), zone))
    }
}
