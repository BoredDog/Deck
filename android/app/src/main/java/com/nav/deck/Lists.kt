package com.nav.deck

import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs

/** One of the Mac's notes (docs/sync.md "Notes"). `id` is its file name on the Mac, or "local:<id>" for one made here and not back yet. */
data class Note(
    val id: String, val folder: String, val title: String, val body: String, val modified: Long,
    val truncated: Boolean = false, val local: String? = null,
) {
    val isInbox get() = id == Notes.INBOX
}

/** The phone's copy of the Mac's notes, with your edits drawn on top until the Mac's next `notes` message has them. */
object Notes {
    const val INBOX = "Inbox.md"

    fun parse(text: String): List<Note> = Sync.list(JSONObject(text).optJSONArray("notes")).map {
        Note(it.getString("id"), it.optString("folder"), it.optString("title"), it.optString("body"), it.optLong("modified"), it.optBoolean("truncated"))
    }

    /** Applies queued note.save / note.delete ops, oldest first. */
    fun view(notes: List<Note>, ops: List<JSONObject>): List<Note> = ops.fold(notes) { list, o ->
        val id = if (o.isNull("noteId")) null else o.optString("noteId").ifEmpty { null }
        val local = if (o.isNull("local")) null else o.optString("local").ifEmpty { null }
        fun Note.match() = (id != null && this.id == id) || (local != null && this.local == local)
        when (o.optString("type")) {
            "note.save" -> {
                val at = o.optLong("at")
                // `modified` stays the Mac's: it is the `base` of the next save.
                if (list.any { it.match() }) list.map { if (it.match()) it.copy(title = o.optString("title"), body = o.optString("body")) else it }
                else list + Note(id ?: "local:$local", o.optString("folder"), o.optString("title"), o.optString("body"), at, local = local)
            }
            "note.delete" -> list.filterNot { it.match() }
            else -> list
        }
    }

    /** Inbox first, then newest first. */
    fun sorted(notes: List<Note>) = notes.sortedWith(compareByDescending<Note> { it.isInbox }.thenByDescending { it.modified })
}

/** Reminders as the Reminders tab groups them. */
object ReminderList {
    enum class Group(val title: String) { OVERDUE("Overdue"), TODAY("Today"), UPCOMING("Upcoming"), NONE("No date") }

    /** A timed reminder is overdue once its time passes; a dated one once its day has. Empty groups are left out. */
    fun group(tasks: List<Task>, now: Instant, zone: ZoneId = ZoneId.systemDefault()): List<Pair<Group, List<Task>>> {
        val today = now.atZone(zone).toLocalDate()
        fun of(t: Task): Group {
            val due = t.due ?: return Group.NONE
            val day = Instant.ofEpochMilli(due).atZone(zone).toLocalDate()
            return when {
                if (t.hasTime) due < now.toEpochMilli() else day < today -> Group.OVERDUE
                day == today -> Group.TODAY
                else -> Group.UPCOMING
            }
        }
        val by = tasks.groupBy(::of)
        return Group.entries.mapNotNull { g -> by[g]?.let { list -> g to if (g == Group.NONE) list else list.sortedBy { it.due } } }
    }

    /** The reminders that get a notification on this phone: a time, still to come. */
    fun alarms(tasks: List<Task>, now: Long): List<Task> = tasks.filter { it.hasTime && (it.due ?: 0) > now }
}

/** Today's schedule: the phone's own calendars plus the Mac's events. */
object Agenda {
    /** A Mac event is dropped when the phone has one with the same title starting within 2 minutes (the same event, synced). */
    fun merge(phone: List<Happening>, mac: List<Happening>): List<Happening> = (phone + mac.filter { m ->
        phone.none { it.title.trim().equals(m.title.trim(), ignoreCase = true) && abs(Duration.between(it.begin, m.begin).toMinutes()) <= 2 }
    }).sortedWith(compareByDescending<Happening> { it.allDay }.thenBy { it.begin })
}

/** Search from Today: every word of the query, anywhere, any case. */
object Search {
    private fun words(q: String) = q.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }

    fun matches(text: String, query: String) = words(query).let { w -> w.isNotEmpty() && w.all { text.contains(it, ignoreCase = true) } }

    /** The line around the first match, cut to about `max` characters, for a result's second line. */
    fun snippet(text: String, query: String, max: Int = 90): String {
        val w = words(query).firstOrNull() ?: return ""
        val line = text.lines().firstOrNull { it.contains(w, ignoreCase = true) }?.trim() ?: return text.trim().take(max)
        if (line.length <= max) return line
        val at = line.indexOf(w, ignoreCase = true)
        val from = (at - max / 3).coerceIn(0, line.length - max)
        return (if (from > 0) "…" else "") + line.substring(from, from + max).trim() + "…"
    }
}
