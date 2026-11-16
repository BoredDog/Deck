package com.nav.deck

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

class LinkTests {
    private val key = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"

    @Test fun testVectorFromDocs() {
        val sig = Sync.sign(ByteArray(32) { it.toByte() }, 1794907800, """{"ops":[]}""".toByteArray())
        assertEquals("6a0da27f44e8c682ec9a691f34d1543b8e6bed5183e6356c0e2c4c6ac88f3d11", sig)
        assertEquals("""{"ops":[]}""", Sync.body(emptyList()))
    }

    @Test fun parsesAGoodLink() {
        val l = Link.parse("  deck://link?h=100.64.0.9&p=7419&k=$key&n=Nav%27s%20MacBook%20Air ")
        assertNotNull(l)
        assertEquals("100.64.0.9", l!!.host)
        assertEquals(7419, l.port)
        assertArrayEquals(ByteArray(32) { it.toByte() }, l.key)
        assertEquals(key, l.keyText)
        assertEquals("Nav's MacBook Air", l.name)
        assertEquals("http://100.64.0.9:7419/v1/sync", l.url)
    }

    @Test fun ipv6AndHostnames() {
        assertEquals("http://[fd7a:115c:a1e0::1]:7419/v1/sync", Link.parse("deck://link?h=fd7a:115c:a1e0::1&p=7419&k=$key")!!.url)
        assertEquals("your Mac", Link.parse("deck://link?h=mac.tail1234.ts.net&p=7419&k=$key")!!.name)
        assertNull(Link.parse("deck://link?h=300.1.1.1&p=7419&k=$key"))
        assertNull(Link.parse("deck://link?h=evil.com%2Fx&p=7419&k=$key"))
    }

    @Test fun rejectsBadLinks() {
        assertNull(Link.parse("deck://link?h=100.64.0.9&p=7419&k=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHg")) // 31 bytes
        assertNull(Link.parse("deck://link?h=100.64.0.9&p=0&k=$key"))
        assertNull(Link.parse("deck://link?h=100.64.0.9&p=65536&k=$key"))
        assertNull(Link.parse("deck://link?h=100.64.0.9&p=port&k=$key"))
        assertNull(Link.parse("deck://link?p=7419&k=$key"))
        assertNull(Link.parse("deck://link?h=100.64.0.9&k=$key"))
        assertNull(Link.parse("deck://link?h=100.64.0.9&p=7419"))
        assertNull(Link.parse("deck://link"))
        assertNull(Link.parse("https://link?h=100.64.0.9&p=7419&k=$key"))
        assertNull(Link.parse("hello"))
    }

    @Test fun opShapes() {
        val add = Sync.taskAdd("Buy milk", null, false)
        assertEquals(setOf("id", "at", "type", "title", "due", "hasTime"), add.keySet())
        assertEquals("task.add", add.getString("type"))
        assertTrue(add.isNull("due"))
        assertEquals(36, add.getString("id").length)
        assertTrue(add.getLong("at") > 0)
        assertEquals(setOf("id", "at", "type"), Sync.focusStop().keySet())
        val d = Sync.deadlineAdd("Essay", "", 1794907800000)
        assertEquals(setOf("id", "at", "type", "title", "course", "due", "kind"), d.keySet())
        assertEquals(1794907800000, d.getLong("due"))
        assertEquals("inProgress", Sync.deadlineProgress("k", "inProgress").getString("progress"))
        assertEquals(25, Sync.focusStart(25).getInt("minutes"))
        assertEquals("t1", Sync.taskDone("t1").getString("taskId"))
        assertEquals("hi", Sync.note("hi").getString("text"))
        assertTrue(Sync.body(listOf(Sync.note("hi"))).startsWith("""{"ops":[{"""))
    }

    @Test fun dropsOnlyTheOpsThatWereSent() {
        val a = Sync.note("a"); val b = Sync.note("b"); val c = Sync.note("c")
        // a and b went out; c was queued while the request was in flight.
        val left = Sync.remaining(listOf(a, b, c), listOf(a, b))
        assertEquals(listOf(c.getString("id")), left.map { it.getString("id") })
        assertEquals(3, Sync.remaining(listOf(a, b, c), emptyList()).size)
    }

    private val sample = """
        {"at":1794907800000,"mac":"Nav's MacBook Air",
         "tasks":[{"id":"r1","title":"Call mum","due":1794907800000,"hasTime":true},{"id":"r2","title":"Read ch. 4","due":null,"hasTime":false}],
         "deadlines":[{"key":"1201@moodle","title":"Lab report","course":"M26CS9.429","courseName":"Data Systems","due":1795000000000,"kind":"assignment","progress":"inProgress"},
                      {"key":"Essay|1794000000","title":"Essay","course":"","courseName":null,"due":1794000000000,"kind":"assignment","progress":"done"}],
         "inbox":["- 16 Nov 2026 at 15:20  call mum"],
         "focus":{"running":false,"paused":false,"phase":"focus","endsAt":null,"remaining":1500,"todayMinutes":50,"streak":4}}
    """.trimIndent()

    @Test fun parsesSnapshotWithNulls() {
        val s = Snapshot.parse(sample)
        assertEquals("Nav's MacBook Air", s.mac)
        assertEquals(listOf(1794907800000, null), s.tasks.map { it.due })
        assertEquals("", s.deadlines[1].courseName)
        assertTrue(s.deadlines[1].done)
        assertFalse(s.deadlines[0].done)
        assertNull(s.focus.endsAt)
        assertEquals(4, s.focus.streak)
        assertEquals(50, s.focus.todayMinutes)
        assertEquals(1, s.inbox.size)
        val bare = Snapshot.parse("""{"at":1,"mac":"M","tasks":[],"deadlines":[],"inbox":[],"focus":null}""")
        assertFalse(bare.focus.running)
    }

    @Test fun deadlineToCalendarItem() {
        val s = Snapshot.parse(sample)
        assertEquals(Moodle.Item("1201@moodle", "Lab report", "Data Systems", Instant.ofEpochMilli(1795000000000)), s.deadlines[0].item())
        assertEquals("", s.deadlines[1].item().course)
        // Done deadlines don't get alerts; an old event for one still ahead is removed.
        val stale = Moodle.Item("gone", "Old", "", Instant.ofEpochMilli(1796000000000))
        val plan = s.plan(mapOf("gone" to stale), Instant.ofEpochMilli(1794900000000))
        assertEquals(listOf("1201@moodle"), plan.upserts.map { it.uid })
        assertEquals(listOf("gone"), plan.deletes)
    }

    @Test fun unsentOpsShowStraightAway() {
        val s = Snapshot.parse(sample)
        val start = Sync.op("focus.start", "minutes" to 25, at = 1794907800000)
        val v = s.with(listOf(
            Sync.taskDone("r1"), Sync.taskAdd("New", null, false), Sync.deadlineProgress("1201@moodle", "done"),
            start, Sync.op("note", "text" to "hi", at = 1794907800000),
        ))
        assertEquals(listOf("New", "Read ch. 4"), v.tasks.map { it.title })
        assertTrue(v.deadlines[0].done)
        assertEquals(1794907800000 + 25 * 60_000, v.focus.endsAt)
        assertTrue(v.focus.running)
        assertEquals("- 17 Nov 2026 at 09:30  hi", Snapshot.inboxLine("hi", 1794907800000, ZoneOffset.UTC))
        assertEquals(2, v.inbox.size)
        assertFalse(v.with(listOf(Sync.focusStop())).focus.running)
        val added = Snapshot.EMPTY.with(listOf(Sync.deadlineAdd("Essay", "Physics", 1794907800000)))
        assertEquals("Essay|1794907800", added.deadlines.single().key)
        assertEquals(JSONObject.NULL, Sync.taskAdd("x", null, false).get("due"))
    }
}
