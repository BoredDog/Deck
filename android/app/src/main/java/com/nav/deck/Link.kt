package com.nav.deck

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** What the Mac's QR code holds: `deck://link?u=&t=&k=&n=` (docs/sync.md "Pairing"). */
class Link(val url: String, val token: String, val key: ByteArray, val name: String) {
    /** Base64url without padding, the form it came in and is stored in. */
    val keyText: String get() = Base64.getUrlEncoder().withoutPadding().encodeToString(key)
    val host: String get() = URI(url).host
    val box = Mailbox.box(key)
    val enc = Mailbox.enc(key)
    fun queue(to: String) = "$url/v1/box/$box/$to"

    companion object {
        private const val LABEL = "[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?"
        private val hostname = Regex("(?=.{1,253}$)$LABEL(\\.$LABEL)*")
        private val token = Regex("[A-Za-z0-9_-]+")

        /** Only https on a Tailscale name (`*.ts.net`), so a link from a web page can't point the phone at someone else's server. */
        fun server(u: String): String? {
            val uri = URI(u)
            val host = uri.host?.lowercase() ?: return null
            if (uri.scheme?.lowercase() != "https" || uri.rawUserInfo != null || uri.port !in listOf(-1, 443)) return null
            if (uri.rawQuery != null || uri.rawFragment != null || !hostname.matches(host) || !host.endsWith(".ts.net")) return null
            return "https://$host${uri.rawPath.orEmpty().trimEnd('/')}"
        }

        fun parse(text: String): Link? = runCatching {
            val u = URI(text.trim())
            if (u.scheme?.lowercase() != "deck" || u.host?.lowercase() != "link") return null
            val q = (u.rawQuery ?: return null).split('&').mapNotNull { pair ->
                pair.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to URLDecoder.decode(it[1], Charsets.UTF_8) }
            }.toMap()
            val url = server(q["u"] ?: return null) ?: return null
            val t = q["t"]?.takeIf(token::matches) ?: return null
            val k = Base64.getUrlDecoder().decode(q["k"] ?: return null).takeIf { it.size == 32 } ?: return null
            Link(url, t, k, q["n"]?.trim()?.ifEmpty { null } ?: "your Mac")
        }.getOrNull()
    }
}

/** The mailbox's crypto and envelopes (docs/sync.md "Keys", "Messages"). No Android here, so it runs in JVM tests. */
object Mailbox {
    const val MAX_IDS = 2000
    const val MAX_AGE = 14 * 24 * 3600_000L
    private val random = SecureRandom()

    private fun hmac(key: ByteArray, text: String): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(text.toByteArray())

    fun box(key: ByteArray) = hmac(key, "deck/box/v1").copyOf(16).joinToString("") { "%02x".format(it) }
    fun enc(key: ByteArray) = hmac(key, "deck/enc/v1")

    private fun gcm(mode: Int, enc: ByteArray, box: String, to: String, nonce: ByteArray) =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(enc, "AES"), GCMParameterSpec(128, nonce))
            updateAAD("deck/v1/$box/$to".toByteArray())
        }

    /** nonce || ciphertext || tag. The nonce is only passed in by tests. */
    fun seal(enc: ByteArray, box: String, to: String, plain: ByteArray, nonce: ByteArray = ByteArray(12).also(random::nextBytes)): ByteArray =
        nonce + gcm(Cipher.ENCRYPT_MODE, enc, box, to, nonce).doFinal(plain)

    /** Null if it doesn't open: wrong key, tampered, or meant for another queue or box. */
    fun open(enc: ByteArray, box: String, to: String, blob: ByteArray): ByteArray? = runCatching {
        gcm(Cipher.DECRYPT_MODE, enc, box, to, blob.copyOf(12)).doFinal(blob, 12, blob.size - 12)
    }.getOrNull()

    /** A message from the phone: `{"v":1,"id","at","from","type", …fields}`. */
    fun message(type: String, vararg fields: Pair<String, Any>, at: Long = System.currentTimeMillis()) = JSONObject().apply {
        put("v", 1)
        put("id", UUID.randomUUID().toString())
        put("at", at)
        put("from", "phone")
        put("type", type)
        for ((k, v) in fields) put(k, v)
    }

    /**
     * Opens a `GET …/phone` reply: the messages that pass every check, oldest first, and the highest queue id read
     * (0 if there were none). Ones that don't open, repeat a seen id, or are over 14 days old are dropped.
     */
    fun read(link: Link, reply: String, seen: Set<String>, now: Long = System.currentTimeMillis()): Pair<List<JSONObject>, Long> {
        val list = Sync.list(JSONObject(reply).getJSONArray("messages"))
        val ids = seen.toMutableSet()
        val out = list.mapNotNull { m ->
            val plain = open(link.enc, link.box, "phone", Base64.getDecoder().decode(m.getString("body"))) ?: return@mapNotNull null
            val o = runCatching { JSONObject(String(plain, Charsets.UTF_8)) }.getOrNull() ?: return@mapNotNull null
            val id = o.optString("id")
            if (o.optInt("v") != 1 || id.isEmpty() || !ids.add(id) || now - o.optLong("at") > MAX_AGE) null else o
        }
        return out to (list.maxOfOrNull { it.getLong("id") } ?: 0)
    }

    /** The ids to remember after reading `new`: the last 2000. */
    fun remember(seen: List<String>, new: List<JSONObject>) = (seen + new.map { it.getString("id") }).takeLast(MAX_IDS)
}

/** Ops and the snapshot. */
object Sync {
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
    /** `toggle`, `next` or `previous`. */
    fun media(action: String) = op("media.$action")
    fun volume(value: Int) = op("media.volume", "value" to value)
    /** `next`, `previous`, `start` or `end`: the slides remote. */
    fun slides(action: String) = op("slides.$action")
    /** From anywhere: lock the Mac, or ask for one camera photo (answered with `look`). */
    fun macLock() = op("mac.lock")
    fun macLook() = op("mac.look")
    /** `id` null with a `local` id for a note made on the phone; `base` is the note's `modified` when you started editing. */
    fun noteSave(id: String?, local: String?, folder: String, title: String, body: String, base: Long) =
        op("note.save", "noteId" to id, "local" to local, "folder" to folder, "title" to title, "body" to body, "base" to base)
    fun noteDelete(id: String?, local: String?, base: Long) = op("note.delete", "noteId" to id, "local" to local, "base" to base)

    /** Adds `op` to the queue. An unsent save of the same note is replaced, so autosave doesn't pile up versions. */
    fun enqueue(queue: List<JSONObject>, op: JSONObject): List<JSONObject> {
        fun JSONObject.k(f: String) = if (isNull(f)) "" else optString(f)
        fun same(o: JSONObject) = op.optString("type") == "note.save" && o.optString("type") == "note.save" && !o.has("sent") &&
            o.k("noteId") == op.k("noteId") && o.k("local") == op.k("local")
        return queue.filterNot(::same) + op
    }

    /** Not yet taken by the Mac, and not held back (`after`, so Undo has time to take it back first). */
    fun unsent(queue: List<JSONObject>, now: Long = System.currentTimeMillis()) = queue.filter { !it.has("sent") && it.optLong("after") <= now && !stale(it, now) }

    /** A focus, music, slides, lock or photo command that couldn't go out for 10 minutes: too late to be what you want now. */
    fun stale(o: JSONObject, now: Long = System.currentTimeMillis()) =
        o.optString("type").let { it.startsWith("focus.") || it.startsWith("media.") || it.startsWith("slides.") || it.startsWith("mac.") } && now - o.optLong("at", now) > 600_000

    /** After the Mac took `sent`: those ops are stamped with when they went out, and stay on screen until [shown] drops them. */
    fun sent(queue: List<JSONObject>, sent: List<JSONObject>, at: Long): List<JSONObject> {
        val ids = sent.map { it.getString("id") }.toSet()
        return queue.onEach { if (it.getString("id") in ids) it.put("sent", at) }
    }

    /**
     * Drops the ops the Mac says it applied (`applied`, from a snapshot, or from a `notes` message with `notes` = true: note ops
     * travel in their own message). An op sent over a day ago and never acknowledged is dropped too, so none stays drawn forever.
     */
    fun acked(queue: List<JSONObject>, applied: Set<String>, notes: Boolean = false, now: Long = System.currentTimeMillis()) =
        queue.filterNot { o ->
            o.optString("type").startsWith("note.") == notes &&
                (o.getString("id") in applied || (o.has("sent") && now - o.getLong("sent") > 86_400_000) || (!o.has("sent") && stale(o, now)))
        }

    fun ids(o: JSONObject): Set<String> = o.optJSONArray("applied")?.let { a -> List(a.length()) { a.optString(it) }.toSet() } ?: emptySet()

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

/** `remaining` is as of the snapshot; `gotAt` is when it arrived on `SystemClock.elapsedRealtime()` (-1 if unknown). */
data class Focus(
    val running: Boolean, val paused: Boolean, val phase: String,
    val remaining: Int, val todayMinutes: Int, val streak: Int, val gotAt: Long = -1,
) {
    /** Seconds left at `now` (elapsedRealtime): counts down from arrival, frozen when paused. */
    fun left(now: Long): Long =
        if (!running || paused || gotAt < 0 || now < gotAt) remaining.toLong() else maxOf(0, remaining - (now - gotAt) / 1000)
}

/** What the Mac is playing. `volume` is the Mac's output volume, 0–100. */
data class Media(val title: String, val artist: String, val app: String, val playing: Boolean, val volume: Int)

/** The Mac's state as of the last snapshot (docs/sync.md "Snapshot"). */
data class Snapshot(
    val at: Long, val mac: String, val tasks: List<Task>, val deadlines: List<Deadline>, val inbox: List<String>, val focus: Focus,
    val media: Media? = null, val events: List<Happening> = emptyList(), val applied: Set<String> = emptySet(),
    /** The Mac's "Lock when my phone leaves" is on: send the Bluetooth code (Near). */
    val near: Boolean = false,
    /** The Mac's lock screen is up. */
    val locked: Boolean = false,
) {
    companion object {
        val EMPTY = Snapshot(0, "", emptyList(), emptyList(), emptyList(), Focus(false, false, "focus", 0, 0, 0))

        // Android's org.json turns a JSON null into "null" for optString, so nulls are checked first.
        private fun JSONObject.str(k: String) = if (isNull(k)) "" else optString(k)
        private fun JSONObject.long(k: String) = if (isNull(k)) null else getLong(k)

        /** `gotE` is when the phone received it (elapsedRealtime, added on arrival): the countdown runs from then, so the clocks needn't agree. */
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
                    Focus(it.optBoolean("running"), it.optBoolean("paused"), it.str("phase"),
                        it.optInt("remaining"), it.optInt("todayMinutes"), it.optInt("streak"), o.optLong("gotE", -1))
                } ?: EMPTY.focus,
                media = o.optJSONObject("media")?.let { Media(it.str("title"), it.str("artist"), it.str("app"), it.optBoolean("playing"), it.optInt("volume")) },
                events = Sync.list(o.optJSONArray("events")).map {
                    Happening(it.str("title").ifBlank { "(No title)" }, Instant.ofEpochMilli(it.getLong("start")), Instant.ofEpochMilli(it.getLong("end")),
                        it.optBoolean("allDay"), it.str("calendar"), color(it.str("color")))
                },
                applied = Sync.ids(o),
                near = o.optBoolean("near"),
                locked = o.optBoolean("locked"),
            )
        }

        /** "#RRGGBB" → an opaque ARGB colour; null if it isn't one. */
        fun color(hex: String): Int? = Regex("#([0-9a-fA-F]{6})").matchEntire(hex)?.let { (0xFF000000 or it.groupValues[1].toLong(16)).toInt() }

        private val stamp = DateTimeFormatter.ofPattern("d MMM yyyy 'at' HH:mm")

        /** The Mac's Inbox line format, "- 16 Nov 2026 at 15:20  call mum". */
        fun inboxLine(text: String, at: Long, zone: ZoneId = ZoneId.systemDefault()) =
            "- ${stamp.format(Instant.ofEpochMilli(at).atZone(zone))}  $text"
    }

    /** The snapshot with your ops on top (unsent, or sent but not acknowledged yet), so the screen shows your changes straight away. */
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
        // Until the Mac confirms: the full time shown, frozen (gotAt -1); its snapshot then takes over the countdown.
        "focus.start" -> copy(focus = focus.copy(running = true, paused = false, phase = "focus", remaining = o.getInt("minutes") * 60, gotAt = -1))
        "focus.stop" -> copy(focus = focus.copy(running = false, paused = false))
        "media.toggle" -> copy(media = media?.copy(playing = !media.playing))
        "media.volume" -> copy(media = media?.copy(volume = o.getInt("value")))
        else -> this
    }

    /** What to write to the phone's deadlines calendar: everything not done. */
    fun plan(existing: Map<String, Moodle.Item>, now: Instant) = Moodle.diff(deadlines.filter { !it.done }.map { it.item() }, existing, now)
}
