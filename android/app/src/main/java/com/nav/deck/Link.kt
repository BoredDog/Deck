package com.nav.deck

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** What the Mac's QR code holds: `deck://link?h=&p=&k=&n=` (docs/sync.md). */
class Link(val host: String, val port: Int, val key: ByteArray, val name: String) {
    /** Base64url without padding, the form it came in and is stored in. */
    val keyText: String get() = Base64.getUrlEncoder().withoutPadding().encodeToString(key)
    val url: String get() = "http://${if (':' in host) "[$host]" else host}:$port/v1/sync"

    companion object {
        private const val OCTET = "(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)"
        private val ipv4 = Regex("$OCTET(\\.$OCTET){3}")
        private val ipv6 = Regex("[0-9a-fA-F:.]+")
        private const val LABEL = "[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?"
        private val hostname = Regex("(?=.{1,253}$)$LABEL(\\.$LABEL)*")

        /** An IP literal or a hostname, so nothing else can end up in the URL. */
        fun isHost(h: String) = when {
            ':' in h -> ipv6.matches(h) && h.count { it == ':' } in 2..7
            h.all { it.isDigit() || it == '.' } -> ipv4.matches(h)
            else -> hostname.matches(h)
        }

        fun parse(text: String): Link? = runCatching {
            val u = URI(text.trim())
            if (u.scheme?.lowercase() != "deck" || u.host?.lowercase() != "link") return null
            val q = (u.rawQuery ?: return null).split('&').mapNotNull { pair ->
                pair.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to URLDecoder.decode(it[1], Charsets.UTF_8) }
            }.toMap()
            val h = q["h"]?.removeSurrounding("[", "]")?.takeIf(::isHost) ?: return null
            val p = q["p"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            val k = Base64.getUrlDecoder().decode(q["k"] ?: return null).takeIf { it.size == 32 } ?: return null
            Link(h, p, k, q["n"]?.trim()?.ifEmpty { null } ?: "your Mac")
        }.getOrNull()
    }
}

/** The wire format: signing, ops and the snapshot. No Android here, so it runs in JVM tests. */
object Sync {
    /** Lowercase hex of HMAC-SHA256(key, "<time>\n<body>"). */
    fun sign(key: ByteArray, time: Long, body: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
        mac.update("$time\n".toByteArray())
        return mac.doFinal(body).joinToString("") { "%02x".format(it) }
    }

    fun body(ops: List<JSONObject>): String = JSONObject().put("ops", JSONArray(ops)).toString()

    /** Every op carries a fresh id (the Mac skips ids it has seen) and when it was made. */
    fun op(type: String, vararg fields: Pair<String, Any?>, at: Long = System.currentTimeMillis()) = JSONObject().apply {
        put("id", UUID.randomUUID().toString())
        put("at", at)
        put("type", type)
        for ((k, v) in fields) put(k, v ?: JSONObject.NULL)
    }

    fun note(text: String) = op("note", "text" to text)
    fun taskAdd(title: String, due: Long?, hasTime: Boolean) = op("task.add", "title" to title, "due" to due, "hasTime" to hasTime)
    fun taskDone(taskId: String) = op("task.done", "taskId" to taskId)
    fun deadlineAdd(title: String, course: String, due: Long) = op("deadline.add", "title" to title, "course" to course, "due" to due, "kind" to "assignment")
    fun deadlineProgress(key: String, progress: String) = op("deadline.progress", "key" to key, "progress" to progress)
    fun focusStart(minutes: Int) = op("focus.start", "minutes" to minutes)
    fun focusStop() = op("focus.stop")

    /** What's left in the queue after the Mac took `sent`: only ops queued while the request was out. */
    fun remaining(queue: List<JSONObject>, sent: List<JSONObject>): List<JSONObject> {
        val ids = sent.map { it.getString("id") }.toSet()
        return queue.filter { it.getString("id") !in ids }
    }

    fun list(a: JSONArray?): List<JSONObject> = if (a == null) emptyList() else List(a.length()) { a.getJSONObject(it) }
}

data class Task(val id: String, val title: String, val due: Long?, val hasTime: Boolean)

data class Deadline(
    val key: String, val title: String, val course: String, val courseName: String,
    val due: Long, val kind: String, val progress: String,
) {
    val done get() = progress == "done"

    /** As an event in the phone's deadlines calendar. */
    fun item() = Moodle.Item(key, title, courseName.ifEmpty { course }, Instant.ofEpochMilli(due))
}

data class Focus(
    val running: Boolean, val paused: Boolean, val phase: String, val endsAt: Long?,
    val remaining: Int, val todayMinutes: Int, val streak: Int,
)

/** The Mac's state as of the last sync (docs/sync.md "Response"). */
data class Snapshot(
    val at: Long, val mac: String, val tasks: List<Task>, val deadlines: List<Deadline>, val inbox: List<String>, val focus: Focus,
) {
    companion object {
        val EMPTY = Snapshot(0, "", emptyList(), emptyList(), emptyList(), Focus(false, false, "focus", null, 0, 0, 0))

        // Android's org.json turns a JSON null into "null" for optString, so nulls are checked first.
        private fun JSONObject.str(k: String) = if (isNull(k)) "" else optString(k)
        private fun JSONObject.long(k: String) = if (isNull(k)) null else getLong(k)

        fun parse(text: String): Snapshot {
            val o = JSONObject(text)
            val f = o.optJSONObject("focus")
            return Snapshot(
                at = o.optLong("at"),
                mac = o.str("mac"),
                tasks = Sync.list(o.optJSONArray("tasks")).map { Task(it.getString("id"), it.str("title"), it.long("due"), it.optBoolean("hasTime")) },
                deadlines = Sync.list(o.optJSONArray("deadlines")).map {
                    Deadline(it.getString("key"), it.str("title"), it.str("course"), it.str("courseName"), it.getLong("due"), it.str("kind"),
                        if (it.optBoolean("done")) "done" else it.str("progress").ifEmpty { "notStarted" })
                },
                inbox = o.optJSONArray("inbox")?.let { a -> List(a.length()) { a.optString(it) } } ?: emptyList(),
                focus = f?.let {
                    Focus(it.optBoolean("running"), it.optBoolean("paused"), it.str("phase"), it.long("endsAt"),
                        it.optInt("remaining"), it.optInt("todayMinutes"), it.optInt("streak"))
                } ?: EMPTY.focus,
            )
        }

        private val stamp = DateTimeFormatter.ofPattern("d MMM yyyy 'at' HH:mm")

        /** The Mac's Inbox line format, "- 16 Nov 2026 at 15:20  call mum". */
        fun inboxLine(text: String, at: Long, zone: ZoneId = ZoneId.systemDefault()) =
            "- ${stamp.format(Instant.ofEpochMilli(at).atZone(zone))}  $text"
    }

    /** The snapshot with the ops still waiting to go out, so the screen shows your changes straight away. */
    fun with(ops: List<JSONObject>): Snapshot = ops.fold(this) { s, o -> s.applying(o) }

    private fun applying(o: JSONObject): Snapshot = when (o.optString("type")) {
        "note" -> copy(inbox = inbox + inboxLine(o.getString("text"), o.getLong("at")))
        "task.add" -> copy(tasks = listOf(Task(o.getString("id"), o.getString("title"), o.long("due"), o.optBoolean("hasTime"))) + tasks)
        "task.done" -> copy(tasks = tasks.filter { it.id != o.getString("taskId") })
        "deadline.add" -> {
            val due = o.getLong("due")
            val course = o.str("course")
            copy(deadlines = deadlines + Deadline("${o.getString("title")}|${due / 1000}", o.getString("title"), course, course, due, o.str("kind"), "notStarted"))
        }
        "deadline.progress" -> copy(deadlines = deadlines.map { if (it.key == o.getString("key")) it.copy(progress = o.getString("progress")) else it })
        "focus.start" -> o.getInt("minutes").let { m ->
            copy(focus = focus.copy(running = true, paused = false, phase = "focus", endsAt = o.getLong("at") + m * 60_000L, remaining = m * 60))
        }
        "focus.stop" -> copy(focus = focus.copy(running = false, paused = false, endsAt = null))
        else -> this
    }

    /** What to write to the phone's deadlines calendar: everything not done. */
    fun plan(existing: Map<String, Moodle.Item>, now: Instant) = Moodle.diff(deadlines.filter { !it.done }.map { it.item() }, existing, now)
}
