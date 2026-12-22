package com.nav.deck

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.net.Uri
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import android.provider.CalendarContract.Reminders
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

data class Cal(val id: Long, val name: String, val accountType: String, val accountName: String = "", val color: Int? = null) {
    /** Outlook's Android app syncs under a Microsoft account type; Exchange covers the built-in client. */
    val isOutlook get() = accountType.lowercase().let { "outlook" in it || "microsoft" in it || "exchange" in it }
    /** "Outlook", "Outlook · Birthdays", "Google · boredcat1@gmail.com". */
    val label get() = when {
        isOutlook -> if (name == "Calendar") "Outlook" else "Outlook · $name"
        accountType == "com.google" -> "Google · $name"
        else -> name
    }
}

/**
 * An event in Today's schedule. `eventId` is the phone's calendar row; null for one from the Mac.
 * `instance` is Android's own start of this occurrence (UTC midnight when all day), which names it in an exception.
 */
data class Happening(
    val title: String, val begin: Instant, val end: Instant, val allDay: Boolean,
    val calendar: String = "", val color: Int? = null, val eventId: Long? = null,
    val editable: Boolean = false, val repeats: Boolean = false, val instance: Long = 0, val exception: Boolean = false,
)

/** An event's times as Android stores them: all-day ones as UTC midnights in the UTC zone. */
data class Times(val start: Long, val end: Long, val allDay: Boolean, val zone: String) {
    /** The length the way an exception to a repeating event takes it (Android ignores its DTEND). */
    val duration get() = if (allDay) "P${(end - start) / 86_400_000}D" else "P${(end - start) / 1000}S"

    companion object {
        /** Timed: its length. Date only: that whole day. Null without a day. */
        fun of(p: Parsed, zone: ZoneId): Times? {
            val start = p.start ?: return null
            if (!p.hasTime) {
                val day = start.toLocalDate().atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
                return Times(day, day + 86_400_000, true, "UTC")
            }
            val s = start.atZone(zone).toInstant().toEpochMilli()
            return Times(s, s + p.minutes * 60_000L, false, zone.id)
        }
    }
}

/** Android's own calendar database: Outlook events go in through it, and the phone-only Moodle calendar lives in it. */
class CalendarStore(private val cr: ContentResolver) {
    companion object {
        const val ACCOUNT = "Deck"
        const val MOODLE = "Deck deadlines"
        private const val REMIND_MINUTES = 15
        // All-day alerts count from midnight, so 6 h before is 18:00 the evening before.
        private const val ALL_DAY_REMIND = 6 * 60
        // Deck's deadline alerts: a day before and 2 hours before.
        private val DEADLINE_REMINDERS = listOf(24 * 60, 2 * 60)

        /** Outlook first, then the remembered choice wins if it's still there. */
        fun pick(cals: List<Cal>, saved: Long): Cal? = cals.firstOrNull { it.id == saved } ?: cals.firstOrNull { it.isOutlook }
    }

    /** Calendars you can add to, minus Deck's own Moodle one. */
    fun writable(): List<Cal> {
        val out = mutableListOf<Cal>()
        cr.query(
            Calendars.CONTENT_URI, arrayOf(Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME, Calendars.ACCOUNT_TYPE, Calendars.ACCOUNT_NAME, Calendars.CALENDAR_COLOR),
            "${Calendars.CALENDAR_ACCESS_LEVEL} >= ? AND ${Calendars.VISIBLE} = 1", arrayOf("${Calendars.CAL_ACCESS_CONTRIBUTOR}"), null,
        )?.use { c ->
            while (c.moveToNext()) {
                // Phone-only calendars (Deck's deadlines, the phone's "local account") never sync anywhere: a trap for quick add.
                if (c.getString(2) == CalendarContract.ACCOUNT_TYPE_LOCAL) continue
                out += Cal(c.getLong(0), c.getString(1) ?: "Calendar", c.getString(2) ?: "", c.getString(3) ?: "", if (c.isNull(4)) null else c.getInt(4))
            }
        }
        return out
    }

    /** Adds a quick-add line. Timed: its length, alert 15 min before. Date only: all day, alert the evening before. */
    fun add(cal: Cal, p: Parsed, zone: ZoneId = ZoneId.systemDefault()): Boolean {
        val t = Times.of(p, zone) ?: return false
        val v = ContentValues().apply {
            put(Events.CALENDAR_ID, cal.id)
            put(Events.TITLE, p.title)
            put(Events.HAS_ALARM, 1)
            put(Events.DTSTART, t.start)
            put(Events.DTEND, t.end)
            put(Events.EVENT_TIMEZONE, t.zone)
            if (t.allDay) put(Events.ALL_DAY, 1)
        }
        val uri = cr.insert(Events.CONTENT_URI, v) ?: return false
        remind(cr, Reminders.CONTENT_URI, ContentUris.parseId(uri), if (p.hasTime) REMIND_MINUTES else ALL_DAY_REMIND)
        sync(android.accounts.Account(cal.accountName, cal.accountType))
        return true
    }

    /**
     * Renames an event and, when `times` is given, moves it. A repeating event changes only this occurrence:
     * Android's exception insert, the same as "this event" in Google Calendar, so the rest of the series stays.
     */
    fun update(h: Happening, title: String, times: Times?): Boolean {
        val id = h.eventId ?: return false
        val v = ContentValues().apply {
            put(Events.TITLE, title)
            if (times != null) {
                put(Events.DTSTART, times.start)
                put(Events.ALL_DAY, if (times.allDay) 1 else 0)
                put(Events.EVENT_TIMEZONE, times.zone)
                if (h.repeats) put(Events.DURATION, times.duration) else put(Events.DTEND, times.end)
            }
        }
        val ok = if (h.repeats) exception(h, v.apply { put(Events.STATUS, Events.STATUS_CONFIRMED) })
        else cr.update(ContentUris.withAppendedId(Events.CONTENT_URI, id), v, null, null) > 0
        if (ok) sync()
        return ok
    }

    /** Deletes an event, or for a repeating one just this occurrence (a cancelled exception). */
    fun delete(h: Happening): Boolean {
        val id = h.eventId ?: return false
        val cancel = ContentValues().apply { put(Events.STATUS, Events.STATUS_CANCELED) }
        val ok = if (h.repeats) exception(h, cancel)
        // One occurrence you changed earlier: deleting its row would bring the original occurrence back, so cancel it.
        else if (h.exception) cr.update(ContentUris.withAppendedId(Events.CONTENT_URI, id), cancel, null, null) > 0
        else cr.delete(ContentUris.withAppendedId(Events.CONTENT_URI, id), null, null) > 0
        if (ok) sync()
        return ok
    }

    private fun exception(h: Happening, v: ContentValues): Boolean {
        v.put(Events.ORIGINAL_INSTANCE_TIME, h.instance)
        return cr.insert(ContentUris.withAppendedId(Events.CONTENT_EXCEPTION_URI, h.eventId ?: return false), v) != null
    }

    /** Ask the account (Outlook, Google) to sync now rather than whenever it next gets round to it. Null: every account. */
    private fun sync(account: android.accounts.Account? = null) = runCatching {
        ContentResolver.requestSync(account, CalendarContract.AUTHORITY,
            android.os.Bundle().apply { putBoolean(ContentResolver.SYNC_EXTRAS_MANUAL, true); putBoolean(ContentResolver.SYNC_EXTRAS_EXPEDITED, true) })
    }

    /**
     * Today's and tomorrow's events that haven't ended, read live from Android's calendar every time (Deck keeps no copy).
     * Only visible calendars that sync somewhere: phone-only ones (Deck's deadlines, the phone's "local account") are
     * left out, as an event there never reaches Outlook and deleting it in Outlook can't remove it. Cancelled events
     * (how Exchange often deletes a meeting) are left out too.
     */
    fun upcoming(now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): List<Happening> {
        val from = LocalDate.now(zone).atStartOfDay(zone).toInstant()
        val to = LocalDate.now(zone).plusDays(2).atStartOfDay(zone).toInstant()
        val uri = Instances.CONTENT_URI.buildUpon().also {
            ContentUris.appendId(it, from.toEpochMilli()); ContentUris.appendId(it, to.toEpochMilli())
        }.build()
        val cals = mutableMapOf<Long, Cal>()
        val writable = mutableSetOf<Long>()
        cr.query(Calendars.CONTENT_URI, arrayOf(Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME, Calendars.ACCOUNT_TYPE, Calendars.ACCOUNT_NAME, Calendars.CALENDAR_ACCESS_LEVEL),
            "${Calendars.VISIBLE} = 1 AND ${Calendars.ACCOUNT_TYPE} != ?", arrayOf(CalendarContract.ACCOUNT_TYPE_LOCAL), null)?.use { c ->
            while (c.moveToNext()) {
                cals[c.getLong(0)] = Cal(c.getLong(0), c.getString(1) ?: "Calendar", c.getString(2) ?: "", c.getString(3) ?: "")
                if (c.getInt(4) >= Calendars.CAL_ACCESS_CONTRIBUTOR) writable += c.getLong(0)
            }
        }
        val out = mutableListOf<Happening>()
        cr.query(
            uri, arrayOf(Instances.TITLE, Instances.BEGIN, Instances.END, Instances.ALL_DAY, Instances.CALENDAR_ID, Instances.DISPLAY_COLOR, Instances.EVENT_ID, Instances.STATUS,
                Instances.RRULE, Instances.RDATE, Instances.IS_ORGANIZER, Instances.ORIGINAL_ID),
            null, null, "${Instances.BEGIN} ASC",
        )?.use { c ->
            while (c.moveToNext()) {
                val cal = cals[c.getLong(4)] ?: continue
                if (!c.isNull(7) && c.getInt(7) == Events.STATUS_CANCELED) continue
                val allDay = c.getInt(3) == 1
                var begin = Instant.ofEpochMilli(c.getLong(1))
                var end = Instant.ofEpochMilli(c.getLong(2))
                if (allDay) { // UTC midnights → this phone's midnights
                    begin = begin.atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay(zone).toInstant()
                    end = end.atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay(zone).toInstant()
                }
                if (end > now && begin < to) out += Happening(
                    c.getString(0)?.ifBlank { null } ?: "(No title)", begin, end, allDay,
                    cal.label, if (c.isNull(5)) null else c.getInt(5), c.getLong(6),
                    // Only events you organised: changing someone else's meeting would decline or change it for everyone.
                    editable = cal.id in writable && (c.isNull(10) || c.getInt(10) != 0), repeats = !c.getString(8).isNullOrEmpty() || !c.getString(9).isNullOrEmpty(), instance = c.getLong(1), exception = !c.isNull(11),
                )
            }
        }
        return out
    }

    // MARK: the phone-only Moodle calendar

    private fun asSync(u: Uri) = u.buildUpon().appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
        .appendQueryParameter(Calendars.ACCOUNT_NAME, ACCOUNT).appendQueryParameter(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL).build()

    fun moodleCalendar(): Long? = cr.query(
        Calendars.CONTENT_URI, arrayOf(Calendars._ID),
        "${Calendars.ACCOUNT_NAME} = ? AND ${Calendars.ACCOUNT_TYPE} = ?", arrayOf(ACCOUNT, CalendarContract.ACCOUNT_TYPE_LOCAL), null,
    )?.use { if (it.moveToFirst()) it.getLong(0) else null }

    private fun makeMoodleCalendar(): Long? = moodleCalendar()?.also { id ->
        // Older installs called it "Moodle"; it now holds the Mac's deadlines too.
        cr.update(ContentUris.withAppendedId(asSync(Calendars.CONTENT_URI), id), ContentValues().apply { put(Calendars.CALENDAR_DISPLAY_NAME, MOODLE) }, null, null)
    } ?: cr.insert(asSync(Calendars.CONTENT_URI), ContentValues().apply {
        put(Calendars.ACCOUNT_NAME, ACCOUNT)
        put(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
        put(Calendars.NAME, MOODLE)
        put(Calendars.CALENDAR_DISPLAY_NAME, MOODLE)
        put(Calendars.CALENDAR_COLOR, 0xFFC6FF3D.toInt())
        put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_OWNER)
        put(Calendars.OWNER_ACCOUNT, ACCOUNT)
        put(Calendars.VISIBLE, 1)
        put(Calendars.SYNC_EVENTS, 1)
        put(Calendars.CALENDAR_TIME_ZONE, ZoneId.systemDefault().id)
    })?.let(ContentUris::parseId)

    /** Deadlines already on the phone, by Moodle UID (kept in the event's sync id). */
    fun deadlines(): Map<String, Moodle.Item> {
        val cal = moodleCalendar() ?: return emptyMap()
        val out = mutableMapOf<String, Moodle.Item>()
        cr.query(
            Events.CONTENT_URI, arrayOf(Events._SYNC_ID, Events.TITLE, Events.DESCRIPTION, Events.DTSTART),
            "${Events.CALENDAR_ID} = ? AND ${Events.DELETED} = 0", arrayOf("$cal"), null,
        )?.use { c ->
            while (c.moveToNext()) {
                val uid = c.getString(0) ?: continue
                out[uid] = Moodle.Item(uid, c.getString(1) ?: "", c.getString(2) ?: "", Instant.ofEpochMilli(c.getLong(3)))
            }
        }
        return out
    }

    /** Writes the result of `Moodle.plan`. Each deadline is a 0-length event with Deck's two alerts. */
    fun apply(plan: Moodle.Plan): Boolean {
        val cal = makeMoodleCalendar() ?: return false
        val events = asSync(Events.CONTENT_URI)
        for (uid in plan.deletes) cr.delete(events, "${Events._SYNC_ID} = ? AND ${Events.CALENDAR_ID} = ?", arrayOf(uid, "$cal"))
        for (it in plan.upserts) {
            val v = ContentValues().apply {
                put(Events.CALENDAR_ID, cal)
                put(Events._SYNC_ID, it.uid)
                put(Events.TITLE, it.title)
                put(Events.DESCRIPTION, it.course)
                put(Events.DTSTART, it.due.toEpochMilli())
                put(Events.DTEND, it.due.toEpochMilli())
                put(Events.EVENT_TIMEZONE, ZoneId.systemDefault().id)
                put(Events.HAS_ALARM, 1)
            }
            val changed = cr.update(events, v, "${Events._SYNC_ID} = ? AND ${Events.CALENDAR_ID} = ?", arrayOf(it.uid, "$cal"))
            if (changed == 0) {
                val id = cr.insert(events, v)?.let(ContentUris::parseId) ?: continue
                DEADLINE_REMINDERS.forEach { m -> remind(cr, asSync(Reminders.CONTENT_URI), id, m) }
            }
        }
        return true
    }

    /** Removes the Moodle calendar and every deadline in it. */
    fun removeMoodle() {
        val cal = moodleCalendar() ?: return
        cr.delete(ContentUris.withAppendedId(asSync(Calendars.CONTENT_URI), cal), null, null)
    }

    private fun remind(cr: ContentResolver, uri: Uri, event: Long, minutes: Int) {
        cr.insert(uri, ContentValues().apply {
            put(Reminders.EVENT_ID, event)
            put(Reminders.MINUTES, minutes)
            put(Reminders.METHOD, Reminders.METHOD_ALERT)
        })
    }
}
