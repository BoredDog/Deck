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
 * Day-first numeric dates (17/11). Ranges ("3-5pm") set the length. Shorthand ("tomm") and typos go through `aliases` and `fix`.
 * QuickParseTests.kt's table is the list of what it understands.
 */
object QuickParse {
    const val DEFAULT_MINUTES = 60
    private val fillers = setOf("at", "on", "by", "due", "for", "from", "this", "next")

    // A filler right before a day or time phrase goes with it, so "Lunch at 1pm with Sam" keeps no stray "at".
    private const val PRE = "(?:\\b(?:at|on|by|from|this|due)\\s+|@\\s*)?"
    private const val MONTH = "(january|jan|february|feb|march|mar|april|apr|may|june|jun|july|jul|august|aug|" +
        "september|sept|sep|october|oct|november|nov|december|dec)"
    private const val WEEKDAY = "(monday|mon|tuesday|tues|tue|wednesday|weds|wed|thursday|thurs|thur|thu|friday|fri|" +
        "saturday|sat|sunday|sun)"
    // "tomorrow morning", "fri evening": the part of the day right after a day word.
    private const val PART = "(?:\\s+(morning|afternoon|evening|night))?"
    // "pm", "p.m.", " pm", "p"; a bare "a" isn't one ("flat 3a").
    private const val AP = "\\s*(?=[ap]\\.?m|p(?![a-z]))([ap])\\.?m?\\.?(?![a-z])"

    private fun rx(p: String) = Regex(p, RegexOption.IGNORE_CASE)
    private val duration = rx("\\bfor\\s+(?:(?:about|around|roughly|approx(?:imately)?|like|~)\\s*)?(?:(half)\\s+(?:an\\s+)?(?:hour|hr)|(?:an?|one)\\s+(?:hour|hr)(\\s+and\\s+a\\s+half)?|(\\d+)\\s*h(?:ours?|rs?)?\\s*(?:and\\s+)?(\\d{1,2})(?:\\s*m(?:in(?:ute)?s?)?)?|(\\d+(?:\\.\\d+)?)\\s*(hours?|hrs?|h|minutes?|mins?|m))\\b")
    private val dayAfter = rx("$PRE\\b(?:the\\s+)?day\\s+after\\s+tomorrow\\b$PART")
    private val relDay = rx("$PRE\\b(today|tonight|tomorrow)\\b$PART")
    private val inDays = rx("\\bin\\s+(\\d{1,3}|an?|one)\\s+(days?|weeks?)\\b")
    private val nextWeek = rx("$PRE\\bnext\\s+week\\b")
    private val dayMonth = rx("$PRE\\b(\\d{1,2})(?:st|nd|rd|th)?\\s+(?:of\\s+)?$MONTH\\b")
    private val monthDay = rx("$PRE\\b$MONTH\\s+(\\d{1,2})(?:st|nd|rd|th)?\\b")
    private val numeric = rx("$PRE\\b(\\d{1,2})/(\\d{1,2})(?:/(\\d{4}|\\d{2}))?\\b")
    private val weekday = rx("$PRE\\b(next\\s+)?$WEEKDAY\\b$PART")
    // "22nd", "on the 3rd": a day of the month without a month. Needs the suffix, so "at 22" stays a time.
    private val ordinal = rx("$PRE\\b(?:the\\s+)?(\\d{1,2})(?:st|nd|rd|th)\\b")
    private val remindMe = rx("\\bremind\\s+me(?:\\s+to)?\\b")
    // "3-5pm", "from 3 to 5", "10:30–11:45", "between 2 and 4pm".
    private val range = rx("(?:\\b(from|at|between)\\s+|@\\s*|\\b(?:on|this|by|due)\\s+)?\\b(\\d{1,2})(?:[:.]([0-5]\\d))?(?:$AP)?\\s*(?:-|–|—|\\bto\\b|\\btill?\\b|\\buntil\\b|\\band\\b)\\s*(\\d{1,2})(?:[:.]([0-5]\\d))?(?:$AP)?(?![\\d/:.])")
    private val partOfDay = rx("\\b(this|in\\s+the)\\s+(morning|afternoon|evening|night)\\b")
    private val named = rx("$PRE\\b(noon|midday|midnight)\\b")
    private val ampm = rx("$PRE\\b(1[0-2]|0?[1-9])(?:[:.]?([0-5]\\d))?$AP")
    private val clock = rx("$PRE\\b([01]?\\d|2[0-3]):([0-5]\\d)\\b")
    // "at 3", "at 3.30", "at 1500", "@ 9", "3 o'clock".
    private val atHour = rx("(?:\\bat\\s+|@\\s*)(\\d{1,2})(?:[.:]?([0-5]\\d))?\\b(?![:/.]\\d)")
    private val oclock = rx("$PRE\\b(\\d{1,2})\\s*o['’]?\\s*clock\\b")

    // Date and time words a typo can still reach. Left out because a real word sits one letter away:
    // noon (soon), next (text), this (thus), march (match), june (jane), july (jury), and every word under 4 letters.
    private val keywords = listOf("today", "tonight", "tomorrow", "monday", "tuesday", "wednesday", "thursday", "friday",
        "saturday", "sunday", "january", "february", "april", "august", "september", "october", "november", "december",
        "midnight", "morning", "afternoon", "evening", "hour", "half", "minute", "about", "around")
    // Shorthand too far from its word for the typo rule. The same map as the Mac (Planner.swift `QuickAdd.aliases`).
    private val aliases = mapOf(
        "tmrw" to "tomorrow", "tmr" to "tomorrow", "tmw" to "tomorrow", "tmrow" to "tomorrow", "tmrrw" to "tomorrow", "tmrrow" to "tomorrow",
        "tmro" to "tomorrow", "tmoro" to "tomorrow", "tmorow" to "tomorrow", "tomm" to "tomorrow", "tomo" to "tomorrow", "tomoz" to "tomorrow",
        "tomoro" to "tomorrow", "tomrw" to "tomorrow", "2moro" to "tomorrow", "2morro" to "tomorrow", "2morrow" to "tomorrow",
        "2mrw" to "tomorrow", "2mro" to "tomorrow", "tdy" to "today", "tday" to "today", "2day" to "today",
        "tonite" to "tonight", "tonit" to "tonight", "tnite" to "tonight", "tonyt" to "tonight", "2nite" to "tonight", "2night" to "tonight",
        "overmorrow" to "day after tomorrow", "weds" to "wednesday", "thrus" to "thursday", "nxt" to "next", "wk" to "week", "wks" to "weeks", "abt" to "about",
    )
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
        var at = 0   // where the last phrase was taken out
        // Removes the match only when it made sense (so "31/02" stays in the title instead of vanishing).
        fun <T : Any> takeAt(r: Regex, read: (List<String>, IntRange) -> T?): T? {
            val m = r.find(text) ?: return null
            val v = runCatching { read(m.groupValues, m.range) }.getOrNull() ?: return null
            text = text.replaceRange(m.range, " ")
            at = m.range.first
            return v
        }
        fun <T : Any> take(r: Regex, read: (List<String>) -> T?): T? = takeAt(r) { g, _ -> read(g) }

        var minutes = take(duration) { g ->
            when {
                g[1].isNotEmpty() -> 30
                g[2].isNotEmpty() -> 90
                g[3].isNotEmpty() -> g[3].toInt() * 60 + g[4].toInt()
                g[5].isEmpty() -> 60
                g[6].lowercase().startsWith("h") -> (g[5].toDouble() * 60).toInt()
                else -> g[5].toDouble().toInt()
            }.takeIf { it > 0 }
        } ?: DEFAULT_MINUTES

        val today = now.toLocalDate()
        var fromWeekday = false
        var exact = false     // a written date, which a weekday beside it ("Mon 22 Dec") only repeats
        var part: String? = null   // morning, afternoon, evening, night, tonight: which half of the day a bare hour is in
        fun setPart(s: String) { if (s.isNotEmpty()) part = s.lowercase() }
        var date: LocalDate? = take(dayAfter) { g -> setPart(g[1]); today.plusDays(2) }
            ?: take(relDay) { g ->
                val w = g[1].lowercase()
                setPart(if (w == "tonight") "tonight" else g[2])
                if (w == "tomorrow") today.plusDays(1) else today
            }
            ?: take(inDays) { g ->
                val n = g[1].toLongOrNull() ?: 1
                if (g[2].lowercase().startsWith("w")) today.plusWeeks(n) else today.plusDays(n)
            }
            ?: take(nextWeek) { today.plusWeeks(1) }
            ?: take(dayMonth) { g -> upcoming(today, monthOf(g[2]), g[1].toInt()).also { exact = true } }
            ?: take(monthDay) { g -> upcoming(today, monthOf(g[1]), g[2].toInt()).also { exact = true } }
            ?: take(numeric) { g ->
                var (d, m) = g[1].toInt() to g[2].toInt()
                if (m > 12 && d <= 12) d = m.also { m = d }   // "12/22" can only be month first
                (if (g[3].isEmpty()) upcoming(today, m, d) else LocalDate.of(g[3].toInt().let { if (it < 100) 2000 + it else it }, m, d))
                    .also { exact = true }
            }
            ?: take(ordinal) { g -> dayOfMonth(today, g[1].toInt())?.also { exact = true } }
            ?: take(weekday) { g ->
                val dow = dayOfWeek(g[2])
                setPart(g[3])
                if (g[1].isNotEmpty()) today.with(TemporalAdjusters.next(dow))
                else today.with(TemporalAdjusters.nextOrSame(dow)).also { fromWeekday = true }
            }
        val dateAt = if (date != null) at else -1

        // A bare hour: 1 to 7 is the afternoon unless the morning was said; after "evening" or "tonight" every hour is.
        // "07:30" and 13 to 23 are as written.
        fun hour(digits: String): Int {
            val h = digits.toInt()
            if (h > 12 || (digits.length == 2 && digits[0] == '0')) return h
            return when (part) {
                "morning" -> h % 12
                "afternoon", "evening", "night", "tonight" -> if (h < 12) h + 12 else h
                else -> if (h in 1..7) h + 12 else h
            }
        }
        fun ap(h: Int, ap: String) = h % 12 + if (ap.lowercase() == "p") 12 else 0

        val span: Pair<LocalTime, Int>? = takeAt(range) { g, r ->
            val lead = g[1]; val h1 = g[2]; val m1 = g[3]; val a1 = g[4]; val h2 = g[5]; val m2 = g[6]; val a2 = g[7]
            // Bare "3-5" needs a sign it's a time: "from", "at", a colon, am/pm, or a day right before it ("tomorrow 3-5").
            // Without one it's left alone, so "chapters 3-5" stays in the title.
            val sure = lead.isNotEmpty() || m1.isNotEmpty() || m2.isNotEmpty() || a1.isNotEmpty() || a2.isNotEmpty() ||
                (dateAt in 0..r.first && text.substring(dateAt, r.first).isBlank())
            if (!sure || (g[0].contains("and", true) && lead.lowercase() != "between")) return@takeAt null
            fun mins(m: String) = m.ifEmpty { "0" }.toInt()
            val endAp = a2.ifEmpty { a1 }
            val start = when {
                a1.isNotEmpty() -> ap(h1.toInt(), a1)
                // "11-1pm" is 11am: the end's am/pm, unless that puts the start after the end.
                a2.isNotEmpty() -> ap(h1.toInt(), a2).takeIf { it * 60 + mins(m1) <= ap(h2.toInt(), a2) * 60 + mins(m2) } ?: (h1.toInt() % 12)
                else -> hour(h1)
            }
            val s = start * 60 + mins(m1)
            val e0 = (if (endAp.isNotEmpty()) ap(h2.toInt(), endAp) else h2.toInt()) * 60 + mins(m2)
            val e = listOf(e0, e0 + 12 * 60, e0 + 24 * 60).first { it > s }
            if (start > 23 || h2.toInt() > 24 || e - s > 16 * 60) null else LocalTime.of(start, s % 60) to e - s
        }
        span?.let { minutes = it.second }

        // "Mon 22 Dec": the weekday only repeats the date, so it leaves the title too.
        if (exact) weekday.find(text)?.let { m -> if (m.groupValues[1].isEmpty() && dayOfWeek(m.groupValues[2]) == date?.dayOfWeek) { setPart(m.groupValues[3]); text = text.replaceRange(m.range, " ") } }
        take(partOfDay) { g -> setPart(g[2]); if (g[1].lowercase() == "this" && date == null) date = today; true }

        val time: LocalTime? = span?.first
            ?: take(named) { g -> if (g[1].lowercase() == "midnight") LocalTime.MIDNIGHT else LocalTime.NOON }
            ?: take(ampm) { g -> LocalTime.of(ap(g[1].toInt(), g[3]), g[2].ifEmpty { "0" }.toInt()) }
            ?: take(clock) { g -> LocalTime.of(hour(g[1]), g[2].toInt()) }
            ?: take(oclock) { g -> LocalTime.of(hour(g[1]), 0) }
            ?: take(atHour) { g -> LocalTime.of(hour(g[1]), g[2].ifEmpty { "0" }.toInt()) }
            ?: when (part) { "morning" -> LocalTime.of(9, 0); "afternoon" -> LocalTime.of(14, 0); "evening" -> LocalTime.of(18, 0); "night" -> LocalTime.of(20, 0); else -> null }

        val start = when {
            time != null -> {
                var s = (date ?: today).atTime(time)
                if (s < now) {
                    if (date == null && Duration.between(s, now) < Duration.ofDays(1)) s = s.plusDays(1)
                    else if (fromWeekday) s = s.plusWeeks(1)
                }
                s
            }
            date != null -> date!!.atStartOfDay()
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
