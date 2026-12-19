package com.nav.deck

import android.app.Notification
import android.app.NotificationManager
import android.provider.Telephony
import org.json.JSONArray
import org.json.JSONObject

/** One row of the phone's SMS store. `type` is Telephony's MESSAGE_TYPE_*. */
data class SmsRow(val id: Long, val thread: Long, val address: String, val at: Long, val body: String, val type: Int)

/** The companion messages' rules (docs/sync.md "Companion messages"). No Android calls here, so it runs in JVM tests. */
object Relay {
    /** 6 MB, not MiB: base64 makes it 8 MB, which still fits the mailbox's 8 MiB per message with the envelope. */
    const val MAX_FILE = 6_000_000
    const val TOO_BIG = "Too big to send (max 6 MB)"

    /** Offered at the top of "Choose apps" when installed. */
    val messengers = setOf(
        "com.whatsapp", "com.whatsapp.w4b", "org.telegram.messenger", "org.thoughtcrime.securesms", "com.facebook.orca",
        "com.instagram.android", "com.discord", "com.Slack", "com.microsoft.teams", "com.microsoft.office.outlook",
        "com.google.android.gm", "com.snapchat.android", "com.viber.voip", "jp.naver.line.android", "com.tencent.mm",
    )

    private const val SKIP = Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE or Notification.FLAG_GROUP_SUMMARY

    /**
     * Whether a notification goes to the Mac: only apps you turned on, never Deck itself, nothing ongoing, no group
     * summaries, nothing quiet. `sms` is the default SMS app while Texts on Mac is on (the Mac alerts for texts itself), else null.
     */
    fun forward(app: String, flags: Int, importance: Int, allowed: Set<String>, self: String, sms: String?): Boolean =
        app in allowed && app != self && app != sms && flags and SKIP == 0 && importance > NotificationManager.IMPORTANCE_LOW

    /** False for an empty one, or an update with the same title and text as last time (`sent` remembers per key). */
    fun fresh(sent: MutableMap<String, String>, key: String, title: String, text: String): Boolean {
        if (title.isEmpty() && text.isEmpty()) return false
        val v = "$title\n$text"
        if (sent[key] == v) return false
        // shortcut: forgets everything past 500 live keys, so a few updates may be resent; fine for a phone's shade.
        if (sent.size >= 500) sent.clear()
        sent[key] = v
        return true
    }

    /** `sms.threads`: the 30 newest conversations, each with its 30 newest messages, oldest first. Drafts are left out. */
    fun threads(rows: List<SmsRow>, name: (String) -> String?): JSONArray = JSONArray(
        rows.filter { it.type != Telephony.Sms.MESSAGE_TYPE_DRAFT }.sortedByDescending { it.at }
            .groupBy { it.thread }.entries.take(30).map { (thread, ms) ->
                val address = ms.firstOrNull { it.address.isNotEmpty() }?.address.orEmpty()
                JSONObject().put("id", "$thread").put("address", address).put("name", name(address) ?: JSONObject.NULL)
                    .put("messages", JSONArray(ms.take(30).reversed().map {
                        JSONObject().put("id", "${it.id}").put("at", it.at).put("body", it.body).put("out", it.type != Telephony.Sms.MESSAGE_TYPE_INBOX)
                    }))
            },
    )

    /** Apps whose ongoing notifications show on the Mac's Island until you change the list. */
    val liveDefault = setOf(
        "com.application.zomato", "in.swiggy.android", "com.ubercab", "com.olacabs.customer", "com.rapido.passenger",
        "com.grofers.customerapp", "com.zeptoconsumerapp", "com.google.android.deskclock", "com.oneplus.deskclock",
    )

    /** Offered at the top of the live apps list. */
    val liveSuggested = liveDefault

    /**
     * Whether a live update goes out: the first one for a key, a new title, or 5 s since the last one sent.
     * `last` remembers (time, title) per key.
     * shortcut: a change in the last 5 s of a notification's life can be missed, fine for an ETA on a pill.
     */
    fun liveDue(last: MutableMap<String, Pair<Long, String>>, key: String, title: String, now: Long): Boolean {
        val l = last[key]
        if (l != null && l.second == title && now - l.first < 5_000) return false
        last[key] = now to title
        return true
    }

    /** 0..1 from a notification's progress extras, or null for none / indeterminate. */
    fun liveProgress(progress: Int, max: Int, indeterminate: Boolean): Double? =
        if (indeterminate || max <= 0) null else (progress.toDouble() / max).coerceIn(0.0, 1.0)

    /** `location`: a fix (or the last known one) as the Mac reads it, or the reason there is none. */
    fun location(lat: Double, lon: Double, accuracy: Float, fixAt: Long, lastKnown: Boolean): Array<Pair<String, Any>> =
        arrayOf("ok" to true, "lat" to lat, "lon" to lon, "accuracy" to accuracy.toDouble(), "fixed" to fixAt, "lastKnown" to lastKnown)

    fun noLocation(reason: String): Array<Pair<String, Any>> = arrayOf("ok" to false, "reason" to reason)

    private val url = Regex("https?://\\S+", RegexOption.IGNORE_CASE)

    /** Shared text that is just a web link is a `url`; anything else is `text`. Also what the phone agrees to open. */
    fun kind(text: String) = if (url.matches(text.trim())) "url" else "text"

    fun tooBig(size: Long) = size > MAX_FILE

    /** A message from the Mac that waited in the mailbox over 5 minutes (the phone was offline) is too old to act on. */
    fun stale(at: Long, now: Long) = now - at > 5 * 60_000

    /**
     * The outbox without the oldest `notify.*` messages past `keep` of each type, so a chatty app can't flood it while the
     * Mac is away. Texts, shares and the clipboard always stay.
     */
    fun prune(outbox: List<JSONObject>, keep: Int = 50): List<JSONObject> {
        val drop = outbox.withIndex().map { (i, it) -> i to it.getJSONObject("m").optString("type") }
            .filter { it.second.startsWith("notify.") || it.second.startsWith("live.") }.groupBy({ it.second }, { it.first }).values.flatMap { it.dropLast(keep) }.toSet()
        return outbox.filterIndexed { i, _ -> i !in drop }
    }
}
