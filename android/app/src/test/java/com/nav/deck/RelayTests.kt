package com.nav.deck

import android.app.Notification
import android.app.NotificationManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject

class RelayTests {
    private val on = setOf("com.whatsapp", "com.google.android.apps.messaging")
    private fun fwd(app: String = "com.whatsapp", flags: Int = 0, importance: Int = NotificationManager.IMPORTANCE_DEFAULT, sms: String? = null) =
        Relay.forward(app, flags, importance, on, "com.nav.deck", sms)

    @Test fun notificationFilter() {
        assertTrue(fwd())
        assertTrue(fwd(importance = NotificationManager.IMPORTANCE_HIGH))
        assertFalse(fwd(app = "com.spotify.music")) // not turned on
        assertFalse(Relay.forward("com.nav.deck", 0, 3, on + "com.nav.deck", "com.nav.deck", null)) // never Deck itself
        assertFalse(fwd(flags = Notification.FLAG_ONGOING_EVENT))
        assertFalse(fwd(flags = Notification.FLAG_FOREGROUND_SERVICE))
        assertFalse(fwd(flags = Notification.FLAG_GROUP_SUMMARY))
        assertTrue(fwd(flags = Notification.FLAG_AUTO_CANCEL))
        assertFalse(fwd(importance = NotificationManager.IMPORTANCE_LOW))
        assertFalse(fwd(importance = NotificationManager.IMPORTANCE_MIN))
        // The default SMS app is skipped only while Texts on Mac is on (it sends its own alerts).
        assertTrue(fwd(app = "com.google.android.apps.messaging"))
        assertFalse(fwd(app = "com.google.android.apps.messaging", sms = "com.google.android.apps.messaging"))
    }

    @Test fun sameUpdateIsNotResent() {
        val sent = HashMap<String, String>()
        assertTrue(Relay.fresh(sent, "k", "Sam", "hi"))
        assertFalse(Relay.fresh(sent, "k", "Sam", "hi"))
        assertTrue(Relay.fresh(sent, "k", "Sam", "hi again"))
        assertTrue(Relay.fresh(sent, "k2", "Sam", "hi"))
        assertFalse(Relay.fresh(sent, "k3", "", "")) // nothing to show
    }

    @Test fun smsThreadsShape() {
        val rows = buildList {
            // Thread 1: 40 messages, alternating in and out; thread 2: one newer message; a draft that is left out.
            for (i in 1..40) add(SmsRow(i.toLong(), 1, "+61400000001", 1000L * i, "m$i", if (i % 2 == 0) 2 else 1))
            add(SmsRow(100, 2, "+61400000002", 99_000, "newest", 1))
            add(SmsRow(101, 3, "", 200_000, "draft", 3))
        }
        val t = Relay.threads(rows.shuffled()) { if (it == "+61400000001") "Sam" else null }
        assertEquals(2, t.length())
        val first = t.getJSONObject(0)
        assertEquals(setOf("id", "address", "name", "messages"), first.keySet())
        assertEquals("2", first.getString("id"))
        assertTrue(first.isNull("name"))
        val sam = t.getJSONObject(1)
        assertEquals("Sam", sam.getString("name"))
        val ms = sam.getJSONArray("messages")
        assertEquals(30, ms.length())
        val oldest = ms.getJSONObject(0)
        assertEquals(setOf("id", "at", "body", "out"), oldest.keySet())
        assertEquals("11", oldest.getString("id")) // the newest 30, oldest first
        assertEquals("m40", ms.getJSONObject(29).getString("body"))
        assertFalse(oldest.getBoolean("out")) // 11 is odd: received
        assertTrue(ms.getJSONObject(29).getBoolean("out"))
    }

    @Test fun atMost30Threads() {
        val rows = (1..45).map { SmsRow(it.toLong(), it.toLong(), "+$it", it * 1000L, "x", 1) }
        val t = Relay.threads(rows) { null }
        assertEquals(30, t.length())
        assertEquals("45", t.getJSONObject(0).getString("id"))
        assertEquals("16", t.getJSONObject(29).getString("id"))
    }

    @Test fun shareKind() {
        assertEquals("url", Relay.kind("https://example.com/a?b=c"))
        assertEquals("url", Relay.kind("  HTTP://example.com \n"))
        assertEquals("text", Relay.kind("Look at this https://example.com"))
        assertEquals("text", Relay.kind("example.com"))
        assertEquals("text", Relay.kind("javascript:alert(1)"))
        assertEquals("text", Relay.kind("file:///sdcard/x"))
    }

    @Test fun sizeLimitAndNames() {
        assertFalse(Relay.tooBig(6_000_000))
        assertTrue(Relay.tooBig(6_000_001))
        assertFalse(Relay.tooBig(-1)) // size unknown: checked again after reading
        // 6 MB as base64 plus the envelope still fits the mailbox's 8 MiB per message.
        assertTrue(Relay.MAX_FILE / 3 * 4 + 64 * 1024 < 8 * 1024 * 1024)
        // A file from the Mac is named by the same rule as backups: no folders can sneak in.
        assertEquals("_.._etc_report.pdf", BackupPlan.segment("../../etc/report.pdf"))
        assertEquals("C:_x_a.txt", BackupPlan.segment("C:\\x\\a.txt"))
        assertEquals("bashrc", BackupPlan.segment(".bashrc"))
        assertEquals("file", BackupPlan.segment("  "))
    }

    @Test fun staleMessages() {
        val now = 1_000_000_000L
        assertFalse(Relay.stale(now - 60_000, now))
        assertFalse(Relay.stale(now - 5 * 60_000, now))
        assertTrue(Relay.stale(now - 5 * 60_000 - 1, now))
        assertTrue(Relay.stale(0, now)) // no time at all: refused
    }

    @Test fun outboxPruning() {
        fun msg(type: String, n: Int) = JSONObject().put("m", JSONObject().put("type", type).put("id", "$type-$n"))
        val sms = msg("sms.threads", 0)
        val share = msg("share", 0)
        val box = listOf(sms) + List(60) { msg("notify.post", it) } + share + List(3) { msg("notify.remove", it) } + msg("clipboard", 0)
        val kept = Relay.prune(box)
        val ids = kept.map { it.getJSONObject("m").getString("id") }
        // The 10 oldest notifications go; everything else stays, in order.
        assertEquals(box.size - 10, kept.size)
        assertEquals((10 until 60).map { "notify.post-$it" }, ids.filter { it.startsWith("notify.post") })
        assertTrue(ids.containsAll(listOf("sms.threads-0", "share-0", "clipboard-0", "notify.remove-0")))
        assertEquals("sms.threads-0", ids.first())
        assertEquals("clipboard-0", ids.last())
        assertEquals(box, Relay.prune(box.take(51)) + box.drop(51)) // under the limit: untouched
    }

    @Test fun mediaInSnapshotAndOptimisticOps() {
        val s = Snapshot.parse("""{"at":1,"mac":"M","media":{"title":"Song","artist":"A","app":"Music","playing":true,"volume":40}}""")
        assertEquals(Media("Song", "A", "Music", true, 40), s.media)
        val v = s.with(listOf(Sync.media("toggle"), Sync.volume(70)))
        assertFalse(v.media!!.playing)
        assertEquals(70, v.media!!.volume)
        assertEquals(null, Snapshot.parse("""{"at":1,"media":null}""").media)
        assertEquals(setOf("id", "at", "type", "value"), Sync.volume(5).keySet())
        assertEquals("media.next", Sync.media("next").getString("type"))
    }

    @Test fun liveThrottle() {
        val last = HashMap<String, Pair<Long, String>>()
        assertTrue(Relay.liveDue(last, "k", "Arriving 12 min", 0)) // the first always goes
        assertFalse(Relay.liveDue(last, "k", "Arriving 12 min", 4_999))
        assertTrue(Relay.liveDue(last, "k", "Arriving 11 min", 5_000)) // a new title goes at once, and 5 s later anything does
        assertTrue(Relay.liveDue(last, "k", "Arriving 9 min", 5_100)) // changed title, inside the 5 s
        assertTrue(Relay.liveDue(last, "other", "Timer", 5_200)) // keys are separate
        assertTrue(Relay.liveDue(last, "k", "Arriving 9 min", 10_100))
    }

    @Test fun liveProgressAndDefaults() {
        assertEquals(0.5, Relay.liveProgress(50, 100, false)!!, 0.0)
        assertEquals(1.0, Relay.liveProgress(120, 100, false)!!, 0.0)
        assertEquals(null, Relay.liveProgress(5, 10, true))
        assertEquals(null, Relay.liveProgress(0, 0, false))
        assertTrue("com.application.zomato" in Relay.liveDefault && "com.google.android.deskclock" in Relay.liveDefault)
    }

    @Test fun locationMessages() {
        val f = Relay.location(51.5, -0.12, 12.5f, 1_000L, true).toMap()
        assertEquals(setOf("ok", "lat", "lon", "accuracy", "fixed", "lastKnown"), f.keys)
        assertEquals(12.5, f["accuracy"])
        assertEquals(mapOf<String, Any>("ok" to false, "reason" to "no"), Relay.noLocation("no").toMap())
    }
}
