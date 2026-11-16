package com.nav.deck

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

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
        assertEquals("call mom", r.title)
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
        assertEquals("meeting with prof", r.title)
        assertEquals(at(11, 17, 15), r.start)
        assertEquals(60, r.minutes)
    }

    @Test fun minutesAndHours() {
        assertEquals(15, p("Standup at 9:30 for 15 min").minutes)
        assertEquals(120, p("Group study friday 4pm for 2 hours").minutes)
        assertEquals(90, p("Lab tomorrow 2pm for 1.5 hrs").minutes)
        assertEquals(30, p("Call tomorrow 11am for half an hour").minutes)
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
}
