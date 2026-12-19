package com.nav.deck

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

class ListsTests {
    private val zone = ZoneOffset.UTC
    private fun ms(d: Int, h: Int = 0, m: Int = 0) = LocalDateTime.of(2026, 11, d, h, m).toInstant(zone).toEpochMilli()
    private val now = Instant.ofEpochMilli(ms(16, 10))

    // MARK: reminders

    @Test fun groupsReminders() {
        val tasks = listOf(
            Task("late", "Late", ms(16, 9), true),       // today, time passed
            Task("yday", "Yesterday", ms(15), false),     // dated yesterday
            Task("later", "Later today", ms(16, 15), true),
            Task("todayDate", "Today, no time", ms(16), false), // today's date without a time isn't overdue yet
            Task("fri", "Friday", ms(20, 9), true),
            Task("none", "Someday", null, false),
        )
        val g = ReminderList.group(tasks, now, zone)
        assertEquals(listOf("Overdue", "Today", "Upcoming", "No date"), g.map { it.first.title })
        assertEquals(listOf("yday", "late"), g[0].second.map { it.id })
        assertEquals(listOf("todayDate", "later"), g[1].second.map { it.id })
        assertEquals(listOf("fri"), g[2].second.map { it.id })
        assertEquals(listOf("none"), g[3].second.map { it.id })
        assertTrue(ReminderList.group(emptyList(), now, zone).isEmpty())
    }

    @Test fun alarmsOnlyForTimedFutureReminders() {
        val tasks = listOf(Task("a", "A", ms(16, 9), true), Task("b", "B", ms(16, 11), true), Task("c", "C", ms(17), false), Task("d", "D", null, false))
        assertEquals(listOf("b"), ReminderList.alarms(tasks, now.toEpochMilli()).map { it.id })
    }

    // MARK: notes

    private val notesJson = """{"type":"notes","at":5,"notes":[
        {"id":"Inbox.md","folder":"","title":"Inbox","body":"- jot","modified":1},
        {"id":"Plan.md","folder":"","title":"Plan","body":"old","modified":3},
        {"id":"Big.md","folder":"","title":"Big","body":"cut","modified":2,"truncated":true}]}"""

    @Test fun parsesNotesInboxFirst() {
        val n = Notes.sorted(Notes.parse(notesJson))
        assertEquals(listOf("Inbox.md", "Plan.md", "Big.md"), n.map { it.id })
        assertTrue(n[0].isInbox)
        assertTrue(n[2].truncated)
        assertFalse(n[1].truncated)
    }

    @Test fun pendingEditsShowOnTop() {
        val notes = Notes.parse(notesJson)
        val edit = Sync.noteSave("Plan.md", null, "", "Plan", "new text", 3)
        val made = Sync.noteSave(null, "L1", "", "Fresh", "hello", 0)
        val gone = Sync.noteDelete("Big.md", null, 2)
        val v = Notes.view(notes, listOf(edit, made, gone))
        assertEquals("new text", v.first { it.id == "Plan.md" }.body)
        assertEquals("the Mac's time stays the base of the next save", 3L, v.first { it.id == "Plan.md" }.modified)
        assertEquals("local:L1", v.last().id)
        assertEquals("L1", v.last().local)
        assertNull(v.find { it.id == "Big.md" })
        // A later save of the phone's new note finds it by its local id.
        val again = Notes.view(notes, listOf(made, Sync.noteSave(null, "L1", "", "Fresh", "hello again", 0)))
        assertEquals(1, again.count { it.local == "L1" })
        assertEquals("hello again", again.first { it.local == "L1" }.body)
    }

    @Test fun autosaveReplacesTheUnsentSave() {
        val a = Sync.noteSave("Plan.md", null, "", "Plan", "v1", 3)
        val other = Sync.noteSave("Other.md", null, "", "Other", "x", 3)
        val b = Sync.noteSave("Plan.md", null, "", "Plan", "v2", 3)
        val q = Sync.enqueue(Sync.enqueue(Sync.enqueue(emptyList(), a), other), b)
        assertEquals(listOf(other, b).map { it.getString("id") }, q.map { it.getString("id") })
        // A save already sent stays (it is drawn until the Mac's notes have it).
        val sent = Sync.noteSave("Plan.md", null, "", "Plan", "v1", 3).put("sent", 9L)
        assertEquals(2, Sync.enqueue(listOf(sent), b).size)
    }

    @Test fun noteOpsWaitForTheNotesMessage() {
        val note = Sync.noteSave("Plan.md", null, "", "Plan", "v1", 3).put("sent", 100L)
        val task = Sync.taskDone("t").put("sent", 100L)
        val ids = setOf(note.getString("id"), task.getString("id"))
        val afterSnapshot = Sync.acked(listOf(note, task), ids, now = 200)
        assertEquals(listOf(note), afterSnapshot)
        assertTrue(Sync.acked(afterSnapshot, ids, notes = true, now = 200).isEmpty())
        assertEquals("a notes message without its id keeps it", 1, Sync.acked(listOf(note), emptySet(), notes = true, now = 200).size)
    }

    // MARK: schedule

    private fun h(title: String, d: Int, hr: Int, m: Int = 0, mac: Boolean = false) =
        Happening(title, Instant.ofEpochMilli(ms(d, hr, m)), Instant.ofEpochMilli(ms(d, hr + 1, m)), false, if (mac) "Mac" else "Outlook", null, if (mac) null else 1L)

    @Test fun mergesMacEventsWithoutDoubles() {
        val phone = listOf(h("Standup", 16, 9), h("Lunch", 16, 12))
        val mac = listOf(h(" standup ", 16, 9, 1, mac = true), h("Lunch", 16, 13, mac = true), h("Gym", 16, 7, mac = true))
        val all = Agenda.merge(phone, mac)
        assertEquals(listOf("Gym", "Standup", "Lunch", "Lunch"), all.map { it.title })
        assertEquals("the phone's own copy wins", 1L, all[1].eventId)
    }

    @Test fun snapshotCarriesMacEvents() {
        val s = Snapshot.parse("""{"at":1,"events":[{"title":"Talk","start":${ms(16, 14)},"end":${ms(16, 15)},"allDay":false,"calendar":"Work","color":"#FF8800"}]}""")
        assertEquals("Talk", s.events.single().title)
        assertEquals("Work", s.events.single().calendar)
        assertEquals(0xFFFF8800.toInt(), s.events.single().color)
        assertNull(s.events.single().eventId)
        assertNull(Snapshot.color("orange"))
        assertTrue(Snapshot.parse("""{"at":1}""").events.isEmpty())
    }

    // MARK: search

    @Test fun searchMatchesEveryWordAnyCase() {
        assertTrue(Search.matches("Call Mum about the trip", "mum TRIP"))
        assertFalse(Search.matches("Call Mum", "mum dad"))
        assertFalse(Search.matches("anything", "   "))
    }

    @Test fun snippetShowsTheMatchingLine() {
        assertEquals("tickets for Rome", Search.snippet("Trip\n\ntickets for Rome\nhotel", "rome"))
        val long = "a".repeat(100) + " needle " + "b".repeat(100)
        val s = Search.snippet(long, "needle", 40)
        assertTrue(s.contains("needle"))
        assertTrue(s.startsWith("…") && s.endsWith("…"))
    }
}
