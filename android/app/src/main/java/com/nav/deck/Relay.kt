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

    enum class Route { NONE, NOTIFY, TEXT }

    /**
     * Where a notification goes: nothing ongoing, no group summaries, nothing quiet (a muted chat too), never Deck itself.
     * `sms` is the default SMS app while Texts on Mac is on, else null: its notifications go as texts even if it isn't one
     * of your apps. Other apps go as notifications only while that switch (`notifyOn`) is on and you turned the app on.
     */
    fun forward(app: String, flags: Int, importance: Int, allowed: Set<String>, self: String, sms: String?, notifyOn: Boolean): Route = when {
        app == self || flags and SKIP != 0 || importance <= NotificationManager.IMPORTANCE_LOW -> Route.NONE
        app == sms -> Route.TEXT
        notifyOn && app in allowed -> Route.NOTIFY
        else -> Route.NONE
    }

    /** One message of a text notification's MessagingStyle. `from` is null for your own (a reply). */
    data class TextMsg(val from: String?, val text: String, val at: Long)

    /**
     * The messages of a text notification not sent to the Mac yet. Messages reposts the whole chat on each update, so
     * `last` remembers the newest time sent per key and only newer ones go. A key seen for the first time sends only
     * its newest message, so a chat with history doesn't arrive all at once. Your own messages are never sent.
     */
    fun newTexts(last: MutableMap<String, Long>, key: String, msgs: List<TextMsg>): List<TextMsg> {
        val newest = msgs.maxOfOrNull { it.at } ?: return emptyList()
        val before = last[key]
        val out = if (before == null) listOf(msgs.last { it.at == newest }) else msgs.filter { it.at > before }
        // shortcut: forgets everything past 500 chats, so one may resend its newest message once.
        if (before == null && last.size >= 500) last.clear()
        last[key] = maxOf(before ?: newest, newest)
        return out.filter { it.from != null && it.text.isNotBlank() }
    }

    /** "Sam", or "Sam in Family" for a group chat. */
    fun textTitle(from: String, group: String?) = if (group.isNullOrBlank() || group == from) from else "$from in $group"

    /** What an attachment without text shows as. */
    fun attachment(mime: String?) = when {
        mime == null -> ""
        mime.startsWith("image/") -> "Photo"
        mime.startsWith("video/") -> "Video"
        mime.startsWith("audio/") -> "Audio"
        else -> "Attachment"
    }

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

    /**
     * Whether a call notification is still ringing. `callType` is CallStyle's EXTRA_CALL_TYPE (1 incoming, 2 ongoing,
     * 3 screening; 0 when the dialer doesn't use CallStyle): without it, an incoming call is the one with a full-screen intent.
     */
    fun ringing(callType: Int, fullScreen: Boolean): Boolean = if (callType != 0) callType == 1 else fullScreen

    /**
     * Which of a call notification's actions answer and decline it, as indexes into `titles` (null when missing).
     * By title (English dialers). Unknown titles give nulls, never a guess: a guessed order could decline when you answer.
     * CallStyle dialers don't need this: they name both intents in the extras.
     */
    fun callActions(titles: List<String>): Pair<Int?, Int?> {
        val t = titles.map { it.lowercase() }
        val answer = t.indexOfFirst { "answer" in it || "accept" in it }.takeIf { it >= 0 }
        val decline = t.indexOfFirst { "decline" in it || "reject" in it || "dismiss" in it || "hang up" in it }.takeIf { it >= 0 }
        return answer to decline
    }

    /** The caller's number from a Person's uri ("tel:+91…"), else null. */
    fun callNumber(uri: String?): String? = uri?.takeIf { it.startsWith("tel:") }?.removePrefix("tel:")?.let { runCatching { java.net.URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }.getOrDefault(it) }?.takeIf { it.isNotBlank() }

    /** A `call.answer` / `call.decline` that waited over 45 s is for a call that has stopped ringing. */
    fun callStale(at: Long, now: Long) = now - at > 45_000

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
     * Mac is away (text alerts, `notify.text`, too). The texts list, shares and the clipboard always stay.
     */
    fun prune(outbox: List<JSONObject>, keep: Int = 50): List<JSONObject> {
        val drop = outbox.withIndex().map { (i, it) -> i to it.getJSONObject("m").optString("type") }
            .filter { it.second.startsWith("notify.") || it.second.startsWith("live.") }.groupBy({ it.second }, { it.first }).values.flatMap { it.dropLast(keep) }.toSet()
        return outbox.filterIndexed { i, _ -> i !in drop }
    }
}
