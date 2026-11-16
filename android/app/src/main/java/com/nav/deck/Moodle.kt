package com.nav.deck

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

data class IcsEvent(
    var uid: String = "",
    var summary: String = "",
    var description: String = "",
    val categories: MutableList<String> = mutableListOf(),
    var start: Instant? = null,
    var end: Instant? = null,
    var allDay: Boolean = false,
)

/** A small reader for the .ics files Moodle exports. Port of Deck's `ICS` (Study/Moodle.swift). */
object Ics {
    fun parse(text: String, zone: ZoneId = ZoneId.systemDefault()): List<IcsEvent> {
        val events = mutableListOf<IcsEvent>()
        var cur: IcsEvent? = null
        for (line in unfold(text)) {
            val (name, params, value) = split(line) ?: continue
            when {
                name == "BEGIN" && value.uppercase() == "VEVENT" -> cur = IcsEvent()
                name == "END" && value.uppercase() == "VEVENT" -> { cur?.let(events::add); cur = null }
                name == "UID" -> cur?.uid = value
                name == "SUMMARY" -> cur?.summary = unescape(value).first()
                name == "DESCRIPTION" -> cur?.description = unescape(value).first()
                name == "CATEGORIES" -> cur?.categories?.addAll(unescape(value, list = true).filter { it.isNotEmpty() })
                name == "DTSTART" -> date(value, params, zone)?.let { (d, allDay) -> cur?.start = d; cur?.allDay = allDay }
                name == "DTEND" -> cur?.end = date(value, params, zone)?.first
            }
        }
        return events
    }

    /** A line break followed by a space or tab continues the previous line. */
    fun unfold(text: String): List<String> = text.replace("\r\n", "\n").replace("\r", "\n")
        .replace("\n ", "").replace("\n\t", "").split("\n").filter { it.isNotEmpty() }

    /** `NAME;KEY=VAL;KEY="a:b":value` → (NAME, {KEY: VAL}, value). Colons inside quotes don't end the name. */
    fun split(line: String): Triple<String, Map<String, String>, String>? {
        var quoted = false
        var colon = -1
        for ((i, c) in line.withIndex()) {
            if (c == '"') quoted = !quoted
            if (c == ':' && !quoted) { colon = i; break }
        }
        if (colon < 0) return null
        val head = line.substring(0, colon).split(";")
        val name = head.first().uppercase().ifEmpty { return null }
        val params = head.drop(1).mapNotNull { p ->
            p.split("=", limit = 2).takeIf { it.size == 2 }?.let { it[0].uppercase() to it[1].trim('"') }
        }.toMap()
        return Triple(name, params, line.substring(colon + 1))
    }

    /** Undoes `\n` `\,` `\;` `\\`. With `list`, unescaped commas split the value. */
    fun unescape(raw: String, list: Boolean = false): List<String> {
        val parts = mutableListOf<String>()
        val cur = StringBuilder()
        var escaped = false
        for (c in raw) {
            when {
                escaped -> { cur.append(if (c == 'n' || c == 'N') '\n' else c); escaped = false }
                c == '\\' -> escaped = true
                c == ',' && list -> { parts.add(cur.toString().trim()); cur.clear() }
                else -> cur.append(c)
            }
        }
        parts.add(if (list) cur.toString().trim() else cur.toString())
        return parts
    }

    private val stamp = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")
    private val day = DateTimeFormatter.ofPattern("yyyyMMdd")

    /** `…Z` is UTC, otherwise TZID (unknown zones fall back to the phone's), 8 digits or VALUE=DATE is all day. */
    fun date(value: String, params: Map<String, String>, zone: ZoneId = ZoneId.systemDefault()): Pair<Instant, Boolean>? = runCatching {
        val v = value.trim()
        if (params["VALUE"]?.uppercase() == "DATE" || v.length == 8) {
            return@runCatching LocalDate.parse(v.take(8), day).atStartOfDay(zone).toInstant() to true
        }
        val local = LocalDateTime.parse(v.removeSuffix("Z"), stamp)
        val z = if (v.endsWith("Z")) ZoneOffset.UTC else params["TZID"]?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: zone
        local.atZone(z).toInstant() to false
    }.getOrNull()
}

/** Moodle feed → deadlines. Port of Deck's `Moodle`, minus kinds and "done" (the phone only shows and alerts). */
object Moodle {
    data class Item(val uid: String, val title: String, val course: String, val due: Instant)

    /** What to write to the phone's Moodle calendar: new or changed items, and UIDs to delete. */
    data class Plan(val upserts: List<Item>, val deletes: List<String>)

    const val UNREACHABLE = "Couldn't reach Moodle. Deck will try again later."
    const val BAD_LINK = "That link didn't work. Make a new one in Moodle and paste it again."
    const val NOT_A_LINK = "Paste the link from Moodle's Get calendar URL button. It starts with https://"

    /** The pasted link if it's https and looks like a Moodle calendar export. */
    fun link(text: String): URI? {
        val u = runCatching { URI(text.trim()) }.getOrNull() ?: return null
        if (u.scheme?.lowercase() != "https" || u.host.isNullOrEmpty()) return null
        val path = (u.path ?: "").lowercase()
        return u.takeIf { path.endsWith("export_execute.php") || path.endsWith(".ics") }
    }

    private val suffixes = listOf(
        Regex("\\s+(is due|closes|should be completed)$", RegexOption.IGNORE_CASE),
        Regex("\\s*\\([^()]*(closes|is due)\\)$", RegexOption.IGNORE_CASE),
    )

    /** One feed event as a deadline, or null for "… opens" events and events without a UID or date. */
    fun item(e: IcsEvent, zone: ZoneId = ZoneId.systemDefault()): Item? {
        val start = e.start ?: return null
        if (e.uid.isEmpty()) return null
        val summary = e.summary.trim()
        val lower = summary.lowercase()
        if (lower.endsWith(" opens") || lower.endsWith("opens)")) return null
        val title = suffixes.fold(summary) { t, r -> r.replace(t, "") }.ifEmpty { summary }
        // All-day means the end of that day, like Deck.
        val due = if (e.allDay) start.atZone(zone).toLocalDate().atTime(LocalTime.of(23, 59)).atZone(zone).toInstant() else start
        return Item(e.uid, title, e.categories.firstOrNull() ?: "", due)
    }

    /**
     * Compares the feed with what's already on the phone (UID → item).
     * New items already past are skipped; changed ones are rewritten; ones that left the feed are deleted if still ahead.
     */
    fun plan(events: List<IcsEvent>, existing: Map<String, Item>, now: Instant, zone: ZoneId = ZoneId.systemDefault()): Plan =
        diff(events.mapNotNull { item(it, zone) }, existing, now)

    /** `plan` for items already read, such as the deadlines the Mac sends. */
    fun diff(items: List<Item>, existing: Map<String, Item>, now: Instant): Plan {
        val seen = mutableSetOf<String>()
        val upserts = mutableListOf<Item>()
        for (it in items) {
            if (!seen.add(it.uid)) continue
            val old = existing[it.uid]
            if (old == null) { if (it.due > now) upserts.add(it) } else if (old != it) upserts.add(it)
        }
        val deletes = existing.values.filter { it.uid !in seen && it.due > now }.map { it.uid }
        return Plan(upserts, deletes)
    }

    /** "just now", "12 min ago", "3 h ago", "Oct 14". */
    fun ago(d: Instant, now: Instant, zone: ZoneId = ZoneId.systemDefault()): String {
        val mins = Duration.between(d, now).toMinutes()
        return when {
            mins < 1 -> "just now"
            mins < 60 -> "$mins min ago"
            mins < 24 * 60 -> "${mins / 60} h ago"
            else -> DateTimeFormatter.ofPattern("MMM d").format(d.atZone(zone))
        }
    }

    /** "2d 5h", "5h", "6d", "12m", "0m" — Deck's `Deadlines.shortCountdown`. */
    fun shortCountdown(due: Instant, now: Instant): String {
        val mins = maxOf(0, Duration.between(now, due).toMinutes())
        val (d, h, m) = Triple(mins / 1440, mins % 1440 / 60, mins % 60)
        val parts = if (d > 0) listOf(d to "d", h to "h") else listOf(h to "h", m to "m")
        val shown = parts.filter { it.first > 0 }.ifEmpty { parts.takeLast(1) }
        return shown.joinToString(" ") { "${it.first}${it.second}" }
    }

    sealed interface Outcome {
        data class Events(val events: List<IcsEvent>) : Outcome
        data object Unreachable : Outcome
        data object BadLink : Outcome
    }

    /** No cache, no cookies; a bad or expired token gets an error page instead of a calendar. Call off the main thread. */
    fun fetch(url: URI): Outcome = try {
        val c = url.toURL().openConnection() as HttpURLConnection
        c.useCaches = false
        c.connectTimeout = 30_000
        c.readTimeout = 30_000
        try {
            val code = c.responseCode
            when {
                code >= 500 -> Outcome.Unreachable
                code >= 400 -> Outcome.BadLink
                else -> c.inputStream.bufferedReader().readText().let {
                    if ("BEGIN:VCALENDAR" in it) Outcome.Events(Ics.parse(it)) else Outcome.BadLink
                }
            }
        } finally { c.disconnect() }
    } catch (e: IOException) {
        Outcome.Unreachable
    }
}
