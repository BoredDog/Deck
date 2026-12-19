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
import java.util.Base64

class LinkTests {
    private val key = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"

    private val k = ByteArray(32) { it.toByte() }
    private val u = "https%3A%2F%2Fhomeserver.tail1234.ts.net%2Fdeck"
    private val good = "deck://link?u=$u&t=tok_EN-1&k=$key&n=Nav%27s%20MacBook%20Air"

    @Test fun testVectorsFromDocs() {
        assertEquals("145e0dce2c533b8b5f1d0b0fde5e860a", Mailbox.box(k))
        assertEquals("5c09a971deef14ec0094c63985492ced7ae04ba6897ac1a4ae90f64701d00ffb", Mailbox.enc(k).joinToString("") { "%02x".format(it) })
        val plain = """{"v":1,"id":"t","at":0,"from":"phone","type":"ops","ops":[]}"""
        val blob = Mailbox.seal(Mailbox.enc(k), Mailbox.box(k), "mac", plain.toByteArray(), nonce = ByteArray(12) { 7 })
        assertEquals("BwcHBwcHBwcHBwcHzHZTbqz8IFhc6MiSfG4URMGTnr141axLN9VpPgfQjQRlPgK2GvJ67BbtKq335IpWITUsnGuIUleJPqDu6fEAXN78wYdHw4YdJrT9Ug==",
            Base64.getEncoder().encodeToString(blob))
    }

    @Test fun sealsAndOpens() {
        val enc = Mailbox.enc(k); val box = Mailbox.box(k)
        val blob = Mailbox.seal(enc, box, "phone", "hello".toByteArray())
        assertEquals(12 + 5 + 16, blob.size)
        assertEquals("hello", String(Mailbox.open(enc, box, "phone", blob)!!))
        // A fresh nonce every time.
        assertFalse(blob.contentEquals(Mailbox.seal(enc, box, "phone", "hello".toByteArray())))
        val tampered = blob.copyOf().also { it[14] = (it[14].toInt() xor 1).toByte() }
        assertNull(Mailbox.open(enc, box, "phone", tampered))
        assertNull(Mailbox.open(enc, box, "mac", blob)) // replayed into the other queue
        assertNull(Mailbox.open(enc, "0".repeat(32), "phone", blob)) // or another box
        assertNull(Mailbox.open(Mailbox.enc(ByteArray(32)), box, "phone", blob)) // wrong key
        assertNull(Mailbox.open(enc, box, "phone", ByteArray(5)))
    }

    @Test fun envelope() {
        val m = Mailbox.message("ops", "ops" to org.json.JSONArray())
        assertEquals(setOf("v", "id", "at", "from", "type", "ops"), m.keySet())
        assertEquals(1, m.getInt("v"))
        assertEquals("phone", m.getString("from"))
        assertEquals(36, m.getString("id").length)
    }

    /** A `GET …/phone` reply holding these messages, sealed as the Mac would. */
    private fun reply(link: Link, vararg ms: Pair<Long, String>) = JSONObject().put("messages", org.json.JSONArray(ms.map { (id, text) ->
        JSONObject().put("id", id).put("body", Base64.getEncoder().encodeToString(Mailbox.seal(link.enc, link.box, "phone", text.toByteArray())))
    })).toString()

    @Test fun readsTheMailbox() {
        val link = Link.parse(good) as Link
        val now = 1794907800000
        fun msg(id: String, at: Long = now, type: String = "snapshot") = """{"v":1,"id":"$id","at":$at,"from":"mac","type":"$type","mac":"M"}"""
        val sealedForMac = JSONObject().put("id", 9).put("body", Base64.getEncoder().encodeToString(Mailbox.seal(link.enc, link.box, "mac", msg("x").toByteArray())))
        val text = JSONObject(reply(link, 5L to msg("a"), 6L to msg("seen"), 7L to msg("old", at = now - 15 * 24 * 3600_000L), 8L to msg("a"), 10L to "not json"))
            .also { it.getJSONArray("messages").put(sealedForMac) }.toString()
        val (out, last) = Mailbox.read(link, text, setOf("seen"), now = now)
        assertEquals(listOf("a"), out.map { it.getString("id") })
        assertEquals(10L, last)
        assertEquals(0L, Mailbox.read(link, """{"messages":[]}""", emptySet(), now).second)
        assertEquals(listOf("seen", "a"), Mailbox.remember(listOf("seen"), out))
        assertEquals(2000, Mailbox.remember(List(2000) { "$it" }, out).size)
        assertEquals("a", Mailbox.remember(List(2000) { "$it" }, out).last())
    }

    @Test fun parsesAGoodLink() {
        val l = Link.parse("  $good ") as Link
        assertEquals("https://homeserver.tail1234.ts.net/deck", l.url)
        assertEquals("homeserver.tail1234.ts.net", l.host)
        assertEquals("tok_EN-1", l.token)
        assertArrayEquals(k, l.key)
        assertEquals(key, l.keyText)
        assertEquals("Nav's MacBook Air", l.name)
        assertEquals("https://homeserver.tail1234.ts.net/deck/v1/box/145e0dce2c533b8b5f1d0b0fde5e860a/mac", l.queue("mac"))
        assertEquals("your Mac", (Link.parse("deck://link?u=$u&t=x&k=$key") as Link).name)
        assertEquals("https://h.tail1.ts.net", (Link.parse("deck://link?u=https://H.tail1.ts.net:443/&t=x&k=$key") as Link).url)
    }

    @Test fun oldV1LinkIsRejected() {
        assertNull(Link.parse("deck://link?h=100.64.0.9&p=7419&k=$key&n=Mac"))
    }

    @Test fun rejectsBadLinks() {
        fun bad(u: String) = assertNull(u, Link.parse("deck://link?u=$u&t=x&k=$key"))
        bad("http://homeserver.tail1234.ts.net/deck") // https only
        bad("https://evil.example.com/deck") // Tailscale names only
        bad("https://homeserver.tail1234.ts.net.evil.com/deck")
        bad("https://user@homeserver.tail1234.ts.net/deck")
        bad("https://homeserver.tail1234.ts.net:8443/deck")
        bad("https://homeserver.tail1234.ts.net/deck?x=1")
        bad("https://evil.com%2Fx.ts.net/deck")
        bad("https://100.64.0.9/deck")
        bad("homeserver.tail1234.ts.net")
        assertNull(Link.parse("deck://link?u=$u&t=&k=$key"))
        assertNull(Link.parse("deck://link?u=$u&t=a%0D%0Ab&k=$key")) // it goes in a header
        assertNull(Link.parse("deck://link?u=$u&k=$key"))
        assertNull(Link.parse("deck://link?u=$u&t=x&k=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHg")) // 31 bytes
        assertNull(Link.parse("deck://link?u=$u&t=x"))
        assertNull(Link.parse("deck://link?t=x&k=$key"))
        assertNull(Link.parse("deck://link"))
        assertNull(Link.parse("https://link?u=$u&t=x&k=$key"))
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
    }

    @Test fun opsStayUntilTheMacSaysItAppliedThem() {
        val a = Sync.note("a"); val b = Sync.note("b"); val c = Sync.note("c")
        // a and b went out at 1000; c was queued while the request was in flight.
        val q = Sync.sent(listOf(a, b, c), listOf(a, b), 1000)
        assertEquals(listOf(c), Sync.unsent(q))
        assertEquals(3, Sync.acked(q, emptySet(), now = 2000).size)
        assertEquals(listOf(b, c).map { it.getString("id") }, Sync.acked(q, setOf(a.getString("id")), now = 2000).map { it.getString("id") })
        // Acknowledged even if the reply to the send was lost, so it was never marked sent.
        assertTrue(Sync.acked(listOf(c), setOf(c.getString("id"))).isEmpty())
        // A note op is only cleared by the notes message, and a task op only by a snapshot.
        val n = Sync.noteSave("P.md", null, "", "P", "x", 0)
        assertEquals(1, Sync.acked(listOf(n), setOf(n.getString("id"))).size)
        assertTrue(Sync.acked(listOf(n), setOf(n.getString("id")), notes = true).isEmpty())
        // Never acknowledged for a day: dropped.
        assertTrue(Sync.acked(Sync.sent(listOf(a), listOf(a), 1000), emptySet(), now = 1000 + 86_400_001).isEmpty())
        // A music command stuck for over 10 minutes never goes; a note does.
        val play = Sync.media("toggle").put("at", 0L)
        assertTrue(Sync.unsent(listOf(play), now = 600_001).isEmpty())
        assertEquals(1, Sync.unsent(listOf(Sync.note("x").put("at", 0L)), now = 600_001).size)
        // Held back (Undo window) until its time.
        val held = Sync.taskDone("t").put("after", 5000L)
        assertTrue(Sync.unsent(listOf(held), now = 4999).isEmpty())
        assertEquals(1, Sync.unsent(listOf(held), now = 5000).size)
        assertEquals(setOf("x"), Sync.ids(org.json.JSONObject("""{"applied":["x"]}""")))
    }

    @Test fun statusNotificationText() {
        assertEquals("", Status.text(null, null))
        assertEquals("Linked", Status.text(true, null))
        assertEquals("Reconnecting…", Status.text(false, null))
        assertEquals("Linked · EQ on", Status.text(true, true))
        assertEquals("EQ paused", Status.text(null, false))
    }

    private val sample = """
        {"at":1794907800000,"mac":"Nav's MacBook Air",
         "tasks":[{"id":"r1","title":"Call mum","due":1794907800000,"hasTime":true},{"id":"r2","title":"Read ch. 4","due":null,"hasTime":false}],
         "deadlines":[{"key":"1201@moodle","title":"Lab report","course":"M26CS9.429","courseName":"Data Systems","due":1795000000000,"kind":"assignment","progress":"inProgress"},
                      {"key":"Essay|1794000000","title":"Essay","course":"","courseName":null,"due":1794000000000,"kind":"assignment","progress":"done"}],
         "inbox":["- 16 Nov 2026 at 15:20  call mum"],
         "focus":{"running":false,"paused":false,"phase":"focus","endsAt":null,"remaining":1500,"todayMinutes":50,"streak":4},
         "applied":["op1","op2"]}
    """.trimIndent()

    @Test fun parsesSnapshotWithNulls() {
        val s = Snapshot.parse(sample)
        assertEquals("Nav's MacBook Air", s.mac)
        assertEquals(listOf(1794907800000, null), s.tasks.map { it.due })
        assertEquals("", s.deadlines[1].courseName)
        assertTrue(s.deadlines[1].done)
        assertFalse(s.deadlines[0].done)
        assertEquals(setOf("op1", "op2"), s.applied)
        assertEquals(4, s.focus.streak)
        assertEquals(50, s.focus.todayMinutes)
        assertEquals(1, s.inbox.size)
        val bare = Snapshot.parse("""{"at":1,"mac":"M","tasks":[],"deadlines":[],"inbox":[],"focus":null}""")
        assertFalse(bare.focus.running)
    }

    @Test fun countdownRunsFromWhenTheSnapshotArrived() {
        fun focus(f: String) = Snapshot.parse("""{"at":5000,"gotE":9000,"mac":"M","tasks":[],"deadlines":[],"inbox":[],"focus":$f}""").focus
        val running = focus("""{"running":true,"paused":false,"phase":"focus","remaining":1500}""")
        assertEquals(1500L, running.left(9000))
        assertEquals(1440L, running.left(69_000))
        assertEquals(0L, running.left(9000 + 2_000_000))
        assertEquals("paused stays frozen", 60L, focus("""{"running":true,"paused":true,"phase":"focus","remaining":60}""").left(99_000))
        assertEquals("unknown arrival time", 60L, Snapshot.parse("""{"at":5000,"focus":{"running":true,"remaining":60}}""").focus.left(99_000))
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
        val v = s.with(listOf(
            Sync.taskDone("r1"), Sync.taskAdd("New", null, false), Sync.deadlineProgress("1201@moodle", "done"),
            Sync.op("note", "text" to "hi", at = 1794907800000),
        ))
        assertEquals(listOf("New", "Read ch. 4"), v.tasks.map { it.title })
        assertTrue(v.deadlines[0].done)
        assertEquals("- 17 Nov 2026 at 09:30  hi", Snapshot.inboxLine("hi", 1794907800000, ZoneOffset.UTC))
        assertEquals(2, v.inbox.size)
        val added = Snapshot.EMPTY.with(listOf(Sync.deadlineAdd("Essay", "Physics", 1794907800000)))
        assertEquals("Essay|1794907800", added.deadlines.single().key)
        assertEquals(JSONObject.NULL, Sync.taskAdd("x", null, false).get("due"))
    }
}
