package com.nav.deck

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** Ported from Deck's Tests/DeckTests/MoodleTests.swift (same fixture). */
class MoodleTests {
    private val utc: ZoneId = ZoneOffset.UTC
    private val now: Instant = Instant.parse("2026-10-16T10:00:00Z")

    // A Moodle 4.x export with made-up data: CRLF endings, folded lines, escapes, UTC times.
    private val fixture = listOf(
        "BEGIN:VCALENDAR",
        "METHOD:PUBLISH",
        "PRODID:-//Moodle Pty Ltd//NONSGML Moodle Version 2024042200//EN",
        "VERSION:2.0",
        "BEGIN:VEVENT",
        "UID:1201@moodle.example.edu",
        "SUMMARY:Lab Report 3: Pendulum is due",
        "DESCRIPTION:Submit your report as a PDF\\, max 5 pages.\\nLate work loses 10%\\; no",
        "  exceptions.",
        "CLASS:PUBLIC",
        "DTSTART:20261020T235900Z",
        "DTEND:20261020T235900Z",
        "CATEGORIES:PHY101",
        "END:VEVENT",
        "BEGIN:VEVENT",
        "UID:1202@moodle.example.edu",
        "SUMMARY:Weekly check 4 closes",
        "DESCRIPTION:Quiz on chapters 3 and 4.",
        "DTSTART:20261018T170000Z",
        "DTEND:20261018T170000Z",
        "CATEGORIES:MA201",
        "END:VEVENT",
        "BEGIN:VEVENT",
        "UID:1203@moodle.example.edu",
        "SUMMARY:Weekly check 4 opens",
        "DTSTART:20261017T090000Z",
        "CATEGORIES:MA201",
        "END:VEVENT",
        "BEGIN:VEVENT",
        "UID:1204@moodle.example.edu",
        "SUMMARY:Midterm Exam",
        "DTSTART;TZID=Asia/Kolkata:20261023T100000",
        "DTEND;TZID=Asia/Kolkata:20261023T120000",
        "CATEGORIES:CS102",
        "END:VEVENT",
        "BEGIN:VEVENT",
        "UID:1205@moodle.example.edu",
        "SUMMARY:Team project demo",
        "DTSTART;VALUE=DATE:20261030",
        "CATEGORIES:CS102,Group A",
        "END:VEVENT",
        "END:VCALENDAR",
    ).joinToString("\r\n")

    private fun events() = Ics.parse(fixture, utc)

    // MARK: ICS

    @Test fun fixtureParses() {
        val e = events()
        assertEquals((1201..1205).map { "$it@moodle.example.edu" }, e.map { it.uid })
        val lab = e[0]
        assertEquals("Lab Report 3: Pendulum is due", lab.summary)
        assertEquals("Submit your report as a PDF, max 5 pages.\nLate work loses 10%; no exceptions.", lab.description)
        assertEquals(Instant.parse("2026-10-20T23:59:00Z"), lab.start)
        assertEquals(listOf("PHY101"), lab.categories)
        assertEquals("TZID Asia/Kolkata is UTC+5:30", Instant.parse("2026-10-23T04:30:00Z"), e[3].start)
        assertEquals(Instant.parse("2026-10-23T06:30:00Z"), e[3].end)
        assertTrue(e[4].allDay)
        assertEquals(listOf("CS102", "Group A"), e[4].categories)
    }

    @Test fun foldingWithTabAndLfOnly() {
        val e = Ics.parse("BEGIN:VEVENT\nUID:a\nSUMMARY:Very long\n\t title here\nDTSTART:20261020T120000Z\nEND:VEVENT")
        assertEquals("Very long title here", e.first().summary)
    }

    @Test fun unescape() {
        assertEquals(listOf("a,b;c\nd\\n"), Ics.unescape("a\\,b\\;c\\nd\\\\n"))
        assertEquals(listOf("A,B", "C"), Ics.unescape("A\\,B,C", list = true))
    }

    @Test fun dates() {
        assertEquals(Instant.parse("2026-10-20T12:00:00Z"), Ics.date("20261020T120000Z", emptyMap())?.first)
        assertEquals("BST in October", Instant.parse("2026-10-20T11:00:00Z"), Ics.date("20261020T120000", mapOf("TZID" to "Europe/London"))?.first)
        val allDay = Ics.date("20261020", mapOf("VALUE" to "DATE"), utc)
        assertEquals(true, allDay?.second)
        assertEquals(Instant.parse("2026-10-20T00:00:00Z"), allDay?.first)
        assertNotNull("unknown zone falls back to local", Ics.date("20261020T120000", mapOf("TZID" to "Not A Zone")))
        assertNull(Ics.date("garbage", emptyMap()))
    }

    @Test fun quotedParamWithColon() {
        val s = Ics.split("DTSTART;TZID=\"America/New_York:x\":20261020T120000")
        assertEquals("DTSTART", s?.first)
        assertEquals("20261020T120000", s?.third)
    }

    // MARK: Mapping

    @Test fun mapping() {
        val items = events().mapNotNull { Moodle.item(it, utc) }
        assertEquals("opens skipped, suffixes trimmed", listOf("Lab Report 3: Pendulum", "Weekly check 4", "Midterm Exam", "Team project demo"), items.map { it.title })
        assertEquals(listOf("PHY101", "MA201", "CS102", "CS102"), items.map { it.course })
        assertEquals("all-day means end of that day", Instant.parse("2026-10-30T23:59:00Z"), items[3].due)
    }

    @Test fun oldStyleSuffixes() {
        assertEquals("Quiz 1", Moodle.item(IcsEvent(uid = "x", summary = "Quiz 1 (Quiz closes)", start = now))?.title)
        assertNull(Moodle.item(IcsEvent(uid = "y", summary = "Quiz 1 (Quiz opens)", start = now)))
        assertNull(Moodle.item(IcsEvent(uid = "", summary = "No uid", start = now)))
    }

    // MARK: Plan (what to write to the phone's Moodle calendar)

    @Test fun planAddsFutureAndSkipsPast() {
        val p = Moodle.plan(events(), emptyMap(), now, utc)
        assertEquals((1201..1205).filter { it != 1203 }.map { "$it@moodle.example.edu" }, p.upserts.map { it.uid })
        assertTrue(p.deletes.isEmpty())
        val late = IcsEvent(uid = "old", summary = "Essay is due", start = now - Duration.ofDays(1))
        assertTrue(Moodle.plan(listOf(late), emptyMap(), now, utc).upserts.isEmpty())
    }

    @Test fun planRewritesOnlyChanged() {
        val all = events().mapNotNull { Moodle.item(it, utc) }.associateBy { it.uid }
        assertTrue("nothing changed", Moodle.plan(events(), all, now, utc).upserts.isEmpty())
        val moved = all + ("1201@moodle.example.edu" to all.getValue("1201@moodle.example.edu").copy(due = now))
        assertEquals(listOf("1201@moodle.example.edu"), Moodle.plan(events(), moved, now, utc).upserts.map { it.uid })
    }

    @Test fun planDeletesOnlyFutureItemsThatLeftTheFeed() {
        fun item(uid: String, due: Instant) = Moodle.Item(uid, uid, "", due)
        val existing = listOf(
            item("gone-1", now + Duration.ofDays(1)),
            item("gone-3", now - Duration.ofDays(1)),
            Moodle.item(events()[1], utc)!!,
        ).associateBy { it.uid }
        assertEquals(listOf("gone-1"), Moodle.plan(events(), existing, now, utc).deletes)
    }

    // MARK: Link, ago, countdown

    @Test fun linkValidation() {
        assertNotNull(Moodle.link("  https://moodle.example.edu/calendar/export_execute.php?userid=7&authtoken=abc&preset_what=all&preset_time=recentupcoming\n"))
        assertNotNull(Moodle.link("https://example.edu/feeds/me.ics"))
        assertNull("https only", Moodle.link("http://moodle.example.edu/calendar/export_execute.php?userid=7"))
        assertNull(Moodle.link("https://moodle.example.edu/my/"))
        assertNull(Moodle.link("moodle.example.edu/calendar/export_execute.php"))
        assertNull(Moodle.link(""))
    }

    @Test fun ago() {
        assertEquals("just now", Moodle.ago(now - Duration.ofSeconds(20), now))
        assertEquals("12 min ago", Moodle.ago(now - Duration.ofMinutes(12), now))
        assertEquals("3 h ago", Moodle.ago(now - Duration.ofHours(3), now))
    }

    @Test fun shortCountdown() {
        assertEquals("2d 5h", Moodle.shortCountdown(now + Duration.ofDays(2).plusHours(5), now))
        assertEquals("5h", Moodle.shortCountdown(now + Duration.ofHours(5), now))
        assertEquals("6d", Moodle.shortCountdown(now + Duration.ofDays(6), now))
        assertEquals("12m", Moodle.shortCountdown(now + Duration.ofMinutes(12), now))
        assertEquals("0m", Moodle.shortCountdown(now - Duration.ofMinutes(1), now))
    }
}
