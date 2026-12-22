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
    private fun fwd(app: String = "com.whatsapp", flags: Int = 0, importance: Int = NotificationManager.IMPORTANCE_DEFAULT, sms: String? = null, notifyOn: Boolean = true) =
        Relay.forward(app, flags, importance, on, "com.nav.deck", sms, notifyOn)

    @Test fun notificationFilter() {
        val notify = Relay.Route.NOTIFY
        val none = Relay.Route.NONE
        assertEquals(notify, fwd())
        assertEquals(notify, fwd(importance = NotificationManager.IMPORTANCE_HIGH))
        assertEquals(none, fwd(app = "com.spotify.music")) // not turned on
        assertEquals(none, Relay.forward("com.nav.deck", 0, 3, on + "com.nav.deck", "com.nav.deck", null, true)) // never Deck itself
        assertEquals(none, fwd(flags = Notification.FLAG_ONGOING_EVENT))
        assertEquals(none, fwd(flags = Notification.FLAG_FOREGROUND_SERVICE))
        assertEquals(none, fwd(flags = Notification.FLAG_GROUP_SUMMARY))
        assertEquals(notify, fwd(flags = Notification.FLAG_AUTO_CANCEL))
        assertEquals(none, fwd(importance = NotificationManager.IMPORTANCE_LOW))
        assertEquals(none, fwd(importance = NotificationManager.IMPORTANCE_MIN))
        assertEquals(none, fwd(notifyOn = false)) // Notifications on Mac is off
        // Texts on Mac off: the SMS app is just another app you may have chosen.
        assertEquals(notify, fwd(app = "com.google.android.apps.messaging"))
    }

    @Test fun defaultSmsAppGoesAsTexts() {
        val sms = "com.google.android.apps.messaging"
        assertEquals(Relay.Route.TEXT, fwd(app = sms, sms = sms))
        // Even when it isn't a chosen app, and with Notifications on Mac off.
        assertEquals(Relay.Route.TEXT, Relay.forward(sms, 0, 3, emptySet(), "com.nav.deck", sms, false))
        // A muted chat (quiet) or a group summary is not a text.
        assertEquals(Relay.Route.NONE, fwd(app = sms, sms = sms, importance = NotificationManager.IMPORTANCE_LOW))
        assertEquals(Relay.Route.NONE, fwd(app = sms, sms = sms, flags = Notification.FLAG_GROUP_SUMMARY))
    }

    @Test fun onlyNewestUnsentTexts() {
        val last = HashMap<String, Long>()
        val m = { from: String?, text: String, at: Long -> Relay.TextMsg(from, text, at) }
        // First sight of a chat with history: only the newest message.
        val first = listOf(m("Sam", "old", 1), m("Sam", "older reply", 2), m("Sam", "hi", 3))
        assertEquals(listOf(m("Sam", "hi", 3)), Relay.newTexts(last, "k", first))
        // Messages reposts the whole chat with one more: only that one.
        assertEquals(listOf(m("Sam", "you there?", 4)), Relay.newTexts(last, "k", first + m("Sam", "you there?", 4)))
        // The same again (an update with nothing new): nothing.
        assertTrue(Relay.newTexts(last, "k", first + m("Sam", "you there?", 4)).isEmpty())
        // Two new at once: both, oldest first.
        val two = first + m("Sam", "you there?", 4) + m("Sam", "a", 5) + m("Sam", "b", 6)
        assertEquals(listOf("a", "b"), Relay.newTexts(last, "k", two).map { it.text })
        // Your own reply is never sent, but counts as seen.
        assertTrue(Relay.newTexts(last, "k", two + m(null, "yes", 7)).isEmpty())
        assertEquals(listOf("ok"), Relay.newTexts(last, "k", two + m(null, "yes", 7) + m("Sam", "ok", 8)).map { it.text })
        // Another chat is separate; an empty or blank one sends nothing.
        assertEquals(listOf("hey"), Relay.newTexts(last, "k2", listOf(m("Ana", "hey", 2))).map { it.text })
        assertTrue(Relay.newTexts(last, "k3", emptyList()).isEmpty())
        assertTrue(Relay.newTexts(last, "k4", listOf(m("Ana", " ", 9))).isEmpty())
    }

    @Test fun textTitles() {
        assertEquals("Sam", Relay.textTitle("Sam", null))
        assertEquals("Sam in Family", Relay.textTitle("Sam", "Family"))
        assertEquals("Sam", Relay.textTitle("Sam", "Sam"))
        assertEquals("Photo", Relay.attachment("image/jpeg"))
        assertEquals("Video", Relay.attachment("video/mp4"))
        assertEquals("Attachment", Relay.attachment("text/x-vcard"))
        assertEquals("", Relay.attachment(null))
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

    @Test fun calls() {
        assertTrue(Relay.ringing(1, fullScreen = false))
        assertFalse(Relay.ringing(2, fullScreen = true))
        assertTrue(Relay.ringing(0, fullScreen = true))
        assertFalse(Relay.ringing(0, fullScreen = false))
        assertEquals(1 to 0, Relay.callActions(listOf("Decline", "Answer")))
        assertEquals(0 to 1, Relay.callActions(listOf("ACCEPT", "Reject")))
        assertEquals(null to null, Relay.callActions(listOf("x", "y")))
        assertEquals(null to null, Relay.callActions(listOf("Speaker")))
        assertEquals("+919876543210", Relay.callNumber("tel:%2B919876543210"))
        assertEquals("+919876543210", Relay.callNumber("tel:+919876543210"))
        assertEquals(null, Relay.callNumber("mailto:a@b.c"))
        assertEquals(null, Relay.callNumber(null))
        assertFalse(Relay.callStale(1_000, 40_000))
        assertTrue(Relay.callStale(1_000, 50_000))
        val m = Mailbox.message("call.ring", "key" to "0|dialer|1", "name" to "Mum", "number" to org.json.JSONObject.NULL, at = 5)
        assertEquals("call.ring", m.getString("type"))
        assertEquals(5L, m.getLong("at"))
        assertEquals("Mum", m.getString("name"))
        assertTrue(m.isNull("number"))
    }
}
