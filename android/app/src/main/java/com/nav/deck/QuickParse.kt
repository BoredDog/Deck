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
    private val duration = rx("\\bfor\\s+(?:(?:about|around|roughly|approx(?:imately)?|like|~)\\s*)?(?:(half)\\s+(?:an\\s+)?(?:hour|hr)|(?:an?|one)\\s+(?:hour|hr)(\\s+and\\s+a\\s+half)?|(\\d+(?:\\.\\d+)?)\\s*(hours?|hrs?|h|minutes?|mins?|m))\\b")
    private val dayAfter = rx("$PRE\\b(?:the\\s+)?day\\s+after\\s+tomorrow\\b")
    private val relDay = rx("$PRE\\b(today|tonight|tomorrow|tmrw|tmr)\\b")
    private val inDays = rx("\\bin\\s+(\\d{1,3})\\s+(days?|weeks?)\\b")
    private val dayMonth = rx("$PRE\\b(\\d{1,2})(?:st|nd|rd|th)?\\s+(?:of\\s+)?$MONTH\\b")
    private val monthDay = rx("$PRE\\b$MONTH\\s+(\\d{1,2})(?:st|nd|rd|th)?\\b")
    private val numeric = rx("$PRE\\b(\\d{1,2})/(\\d{1,2})(?:/(\\d{4}|\\d{2}))?\\b")
    private val weekday = rx("$PRE\\b(next\\s+)?$WEEKDAY\\b")
    // "22nd", "on the 3rd": a day of the month without a month. Needs the suffix, so "at 22" stays a time.
    private val ordinal = rx("$PRE\\b(?:the\\s+)?(\\d{1,2})(?:st|nd|rd|th)\\b")
    private val remindMe = rx("\\bremind\\s+me(?:\\s+to)?\\b")
    private val named = rx("$PRE\\b(noon|midday|midnight)\\b")
    private val ampm = rx("$PRE\\b(1[0-2]|0?[1-9])(?::?([0-5]\\d))?\\s*(a\\.?m\\.?|p\\.?m\\.?)(?![a-z])")
    private val clock = rx("$PRE\\b([01]?\\d|2[0-3]):([0-5]\\d)\\b")
    private val atHour = rx("\\bat\\s+([1-9]|1\\d|2[0-3])\\b(?![:/])")

    // Date and time words a typo can still reach. Left out because a real word sits one letter away:
    // noon (soon), next (text), this (thus), march (match), june (jane), july (jury), and every word under 4 letters.
    private val keywords = listOf("today", "tonight", "tomorrow", "monday", "tuesday", "wednesday", "thursday", "friday",
        "saturday", "sunday", "january", "february", "april", "august", "september", "october", "november", "december",
        "midnight", "morning", "afternoon", "evening", "hour", "half", "minute", "about", "around")
    private val aliases = mapOf("tmrw" to "tomorrow", "tmr" to "tomorrow", "tmw" to "tomorrow", "2moro" to "tomorrow", "abt" to "about")
    private val notAcronyms = setOf("mr", "mrs", "ms", "dr", "st", "vs", "pls", "thx", "hmm")
    private val token = Regex("[A-Za-z0-9]+")

    /** "tomorow" → "tomorrow": the one keyword within 1 edit (2 from 7 letters), else the word as typed. */
    private fun fix(word: String): String {
        val w = word.lowercase()
        aliases[w]?.let { return it }
        if (w.length < 4 || !w.all { it in 'a'..'z' } || w in keywords || w.removeSuffix("s") in keywords) return word
        val near = keywords.map { it to edits(w, it) }.filter { it.second <= if (w.length >= 7) 2 else 1 }
        val best = near.minOfOrNull { it.second } ?: return word
        return near.filter { it.second == best }.singleOrNull()?.first ?: word
    }

    /** Inserts, deletes, changes and swaps of two neighbours that turn a into b. */
    private fun edits(a: String, b: String): Int {
        val d = Array(a.length + 1) { i -> IntArray(b.length + 1) { j -> if (i == 0) j else if (j == 0) i else 0 } }
        for (i in 1..a.length) for (j in 1..b.length) {
            d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) d[i][j] = minOf(d[i][j], d[i - 2][j - 2] + 1)
        }
        return d[a.length][b.length]
    }

    /** Capital first letter, "rrc" → "RRC" (short, all lowercase, no vowels), no stray punctuation at the ends. */
    internal fun tidy(title: String): String = title.split(' ').filter { it.isNotBlank() }
        .joinToString(" ") { w -> if (w.length in 2..4 && w.all { it in 'a'..'z' } && w.none { it in "aeiouy" } && w !in notAcronyms) w.uppercase() else w }
        .trim(' ', ',', ';', '-', '.', ':', '!', '?')
        .replaceFirstChar { it.uppercase() }

    /** "remind me (to) …" anywhere in the line: a reminder rather than an event. The phrase never reaches the title. */
    fun isReminder(input: String) = remindMe.containsMatchIn(input)

    fun parse(input: String, now: LocalDateTime): Parsed {
        val original = remindMe.replace(input, " ").trim().replace(Regex("\\s+"), " ")
        val typed = original.split(' ')
        val fixed = typed.map { w -> token.replace(w) { fix(it.value) } }
        var text = " ${fixed.joinToString(" ")} "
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
                g[2].isNotEmpty() -> 90
                g[3].isEmpty() -> 60
                g[4].lowercase().startsWith("h") -> (g[3].toDouble() * 60).toInt()
                else -> g[3].toDouble().toInt()
            }.takeIf { it > 0 }
        } ?: DEFAULT_MINUTES

        val today = now.toLocalDate()
        var fromWeekday = false
        var night = false
        val date: LocalDate? = take(dayAfter) { today.plusDays(2) }
            ?: take(relDay) { g -> night = g[1].lowercase() == "tonight"; if (g[1].lowercase() in setOf("today", "tonight")) today else today.plusDays(1) }
            ?: take(inDays) { g -> g[1].toLong().let { if (g[2].lowercase().startsWith("w")) today.plusWeeks(it) else today.plusDays(it) } }
            ?: take(dayMonth) { g -> upcoming(today, monthOf(g[2]), g[1].toInt()) }
            ?: take(monthDay) { g -> upcoming(today, monthOf(g[1]), g[2].toInt()) }
            ?: take(numeric) { g ->
                if (g[3].isEmpty()) upcoming(today, g[2].toInt(), g[1].toInt())
                else LocalDate.of(g[3].toInt().let { if (it < 100) 2000 + it else it }, g[2].toInt(), g[1].toInt())
            }
            ?: take(ordinal) { g -> dayOfMonth(today, g[1].toInt()) }
            ?: take(weekday) { g ->
                val dow = dayOfWeek(g[2])
                if (g[1].isNotEmpty()) today.with(TemporalAdjusters.next(dow))
                else today.with(TemporalAdjusters.nextOrSame(dow)).also { fromWeekday = true }
            }

        fun evening(h: Int) = if (night && h in 1..11) h + 12 else h   // "tonight 11:30" is 23:30
        val time: LocalTime? = take(named) { g -> if (g[1].lowercase() == "midnight") LocalTime.MIDNIGHT else LocalTime.NOON }
            ?: take(ampm) { g ->
                val pm = g[3].lowercase().startsWith("p")
                LocalTime.of(g[1].toInt() % 12 + if (pm) 12 else 0, g[2].ifEmpty { "0" }.toInt())
            }
            ?: take(clock) { g -> LocalTime.of(evening(g[1].toInt()), g[2].toInt()) }
            // "at 3" means 3 in the afternoon; 8 to 11 stay morning.
            ?: take(atHour) { g -> g[1].toInt().let { LocalTime.of(evening(if (it in 1..7) it + 12 else it), 0) } }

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
        // A fixed word the parse didn't use goes back as typed, so "your" never becomes "hour" in a title.
        var next = 0
        val title = tidy(words.joinToString(" ") { w ->
            val k = (next until fixed.size).firstOrNull { fixed[it] == w } ?: return@joinToString w
            next = k + 1
            typed[k]
        })
        return Parsed(title.ifEmpty { original }, start, time != null, minutes)
    }

    /**
     * The Smart polish line's title when it means the same day, time and length as the raw text, else null
     * (Planner.swift `QuickAdd.polished`). A shared word catches a model that dropped or swapped the title;
     * "apt" → "appointment" alone still passes.
     */
    fun polishedTitle(raw: String, polished: String, now: LocalDateTime): String? {
        val plain = parse(raw, now)
        val p = parse(polished, now)
        fun words(t: String) = t.lowercase().split(' ').toSet()
        val shared = (words(p.title) intersect words(plain.title)).isNotEmpty()
        return p.title.takeIf { p.start == plain.start && p.hasTime == plain.hasTime && p.minutes == plain.minutes && shared }
    }

    /** That day this year, or next year if it already passed. */
    private fun upcoming(today: LocalDate, month: Int, day: Int): LocalDate {
        val d = LocalDate.of(today.year, month, day)
        return if (d < today) d.plusYears(1) else d
    }

    /** The next `day` of a month from today: this month if it hasn't passed, else the next month that has that day. */
    private fun dayOfMonth(today: LocalDate, day: Int): LocalDate? {
        if (day !in 1..31) return null
        var m = today.withDayOfMonth(1)
        if (day < today.dayOfMonth) m = m.plusMonths(1)
        while (day > m.lengthOfMonth()) m = m.plusMonths(1)
        return m.withDayOfMonth(day)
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
