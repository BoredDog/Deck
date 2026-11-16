package com.nav.deck

import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.temporal.TemporalAdjusters

/** What a quick-add line means. `start` is midnight of the day when `hasTime` is false; null when no day or time was found. */
data class Parsed(val title: String, val start: LocalDateTime?, val hasTime: Boolean, val minutes: Int)

/**
 * Reads "meeting with prof tomorrow at 3 for an hour" the way Deck's Mac quick add does (Planner.swift `QuickAdd.parse`):
 * one day phrase, one time, filler words trimmed from the ends, a time that already passed today moves to tomorrow.
 * Adds what the Mac version lacks: "for an hour" / "for 30 min". Day-first numeric dates (17/11).
 */
object QuickParse {
    const val DEFAULT_MINUTES = 60
    private val fillers = setOf("at", "on", "by", "due", "for", "from", "this", "next")

    // A filler right before a day or time phrase goes with it, so "Lunch at 1pm with Sam" keeps no stray "at".
    private const val PRE = "(?:\\b(?:at|on|by|from|this|due)\\s+)?"
    private const val MONTH = "(january|jan|february|feb|march|mar|april|apr|may|june|jun|july|jul|august|aug|" +
        "september|sept|sep|october|oct|november|nov|december|dec)"
    private const val WEEKDAY = "(monday|mon|tuesday|tues|tue|wednesday|wed|thursday|thurs|thur|thu|friday|fri|" +
        "saturday|sat|sunday|sun)"

    private fun rx(p: String) = Regex(p, RegexOption.IGNORE_CASE)
    private val duration = rx("\\bfor\\s+(?:(?:an?|one)\\s+(?:hour|hr)|(half)\\s+an\\s+hour|(\\d+(?:\\.\\d+)?)\\s*(hours?|hrs?|h|minutes?|mins?|m))\\b")
    private val dayAfter = rx("$PRE\\b(?:the\\s+)?day\\s+after\\s+tomorrow\\b")
    private val relDay = rx("$PRE\\b(today|tonight|tomorrow|tmrw|tmr)\\b")
    private val inDays = rx("\\bin\\s+(\\d{1,3})\\s+(days?|weeks?)\\b")
    private val dayMonth = rx("$PRE\\b(\\d{1,2})(?:st|nd|rd|th)?\\s+(?:of\\s+)?$MONTH\\b")
    private val monthDay = rx("$PRE\\b$MONTH\\s+(\\d{1,2})(?:st|nd|rd|th)?\\b")
    private val numeric = rx("$PRE\\b(\\d{1,2})/(\\d{1,2})(?:/(\\d{4}|\\d{2}))?\\b")
    private val weekday = rx("$PRE\\b(next\\s+)?$WEEKDAY\\b")
    private val named = rx("$PRE\\b(noon|midday|midnight)\\b")
    private val ampm = rx("$PRE\\b(1[0-2]|0?[1-9])(?::([0-5]\\d))?\\s*(a\\.?m\\.?|p\\.?m\\.?)(?![a-z])")
    private val clock = rx("$PRE\\b([01]?\\d|2[0-3]):([0-5]\\d)\\b")
    private val atHour = rx("\\bat\\s+([1-9]|1\\d|2[0-3])\\b(?![:/])")

    fun parse(input: String, now: LocalDateTime): Parsed {
        val original = input.trim().replace(Regex("\\s+"), " ")
        var text = " $original "
        // Removes the match only when it made sense (so "31/02" stays in the title instead of vanishing).
        fun <T : Any> take(r: Regex, read: (List<String>) -> T?): T? {
            val m = r.find(text) ?: return null
            val v = runCatching { read(m.groupValues) }.getOrNull() ?: return null
            text = text.replaceRange(m.range, " ")
            return v
        }

        val minutes = take(duration) { g ->
            when {
                g[1].isNotEmpty() -> 30
                g[2].isEmpty() -> 60
                g[3].lowercase().startsWith("h") -> (g[2].toDouble() * 60).toInt()
                else -> g[2].toDouble().toInt()
            }.takeIf { it > 0 }
        } ?: DEFAULT_MINUTES

        val today = now.toLocalDate()
        var fromWeekday = false
        val date: LocalDate? = take(dayAfter) { today.plusDays(2) }
            ?: take(relDay) { g -> if (g[1].lowercase() in setOf("today", "tonight")) today else today.plusDays(1) }
            ?: take(inDays) { g -> g[1].toLong().let { if (g[2].lowercase().startsWith("w")) today.plusWeeks(it) else today.plusDays(it) } }
            ?: take(dayMonth) { g -> upcoming(today, monthOf(g[2]), g[1].toInt()) }
            ?: take(monthDay) { g -> upcoming(today, monthOf(g[1]), g[2].toInt()) }
            ?: take(numeric) { g ->
                if (g[3].isEmpty()) upcoming(today, g[2].toInt(), g[1].toInt())
                else LocalDate.of(g[3].toInt().let { if (it < 100) 2000 + it else it }, g[2].toInt(), g[1].toInt())
            }
            ?: take(weekday) { g ->
                val dow = dayOfWeek(g[2])
                if (g[1].isNotEmpty()) today.with(TemporalAdjusters.next(dow))
                else today.with(TemporalAdjusters.nextOrSame(dow)).also { fromWeekday = true }
            }

        val time: LocalTime? = take(named) { g -> if (g[1].lowercase() == "midnight") LocalTime.MIDNIGHT else LocalTime.NOON }
            ?: take(ampm) { g ->
                val pm = g[3].lowercase().startsWith("p")
                LocalTime.of(g[1].toInt() % 12 + if (pm) 12 else 0, g[2].ifEmpty { "0" }.toInt())
            }
            ?: take(clock) { g -> LocalTime.of(g[1].toInt(), g[2].toInt()) }
            // "at 3" means 3 in the afternoon; 8 to 11 stay morning.
            ?: take(atHour) { g -> g[1].toInt().let { LocalTime.of(if (it in 1..7) it + 12 else it, 0) } }

        val start = when {
            time != null -> {
                var s = (date ?: today).atTime(time)
                if (s < now) {
                    if (date == null && Duration.between(s, now) < Duration.ofDays(1)) s = s.plusDays(1)
                    else if (fromWeekday) s = s.plusWeeks(1)
                }
                s
            }
            date != null -> date.atStartOfDay()
            else -> null
        }

        val words = text.split(' ').filter { it.isNotBlank() }.toMutableList()
        fun bare(w: String) = w.lowercase().trim(',', '.', ';', '-')
        while (words.isNotEmpty() && bare(words.last()) in fillers) words.removeAt(words.lastIndex)
        while (words.isNotEmpty() && bare(words.first()) in fillers) words.removeAt(0)
        val title = words.joinToString(" ").trim(' ', ',', ';', '-')
        return Parsed(title.ifEmpty { original }, start, time != null, minutes)
    }

    /** That day this year, or next year if it already passed. */
    private fun upcoming(today: LocalDate, month: Int, day: Int): LocalDate {
        val d = LocalDate.of(today.year, month, day)
        return if (d < today) d.plusYears(1) else d
    }

    private fun monthOf(s: String) = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")
        .indexOf(s.lowercase().take(3)) + 1

    private fun dayOfWeek(s: String) = when (s.lowercase().take(3)) {
        "mon" -> java.time.DayOfWeek.MONDAY
        "tue" -> java.time.DayOfWeek.TUESDAY
        "wed" -> java.time.DayOfWeek.WEDNESDAY
        "thu" -> java.time.DayOfWeek.THURSDAY
        "fri" -> java.time.DayOfWeek.FRIDAY
        "sat" -> java.time.DayOfWeek.SATURDAY
        else -> java.time.DayOfWeek.SUNDAY
    }
}
