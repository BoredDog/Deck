package com.nav.deck

import android.Manifest
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.RemoteViews
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.concurrent.thread

/**
 * Home-screen widget: the next 3 events and timed reminders, and a Quick add button. Plain RemoteViews, redrawn when a
 * snapshot arrives, when Deck opens, and every 30 min (Android's own update period).
 */
class DeckWidget : AppWidgetProvider() {
    override fun onUpdate(c: Context, manager: AppWidgetManager, ids: IntArray) {
        val done = goAsync()
        thread { try { update(c) } finally { done.finish() } }
    }

    companion object {
        private val time = DateTimeFormatter.ofPattern("HH:mm")
        private val dayTime = DateTimeFormatter.ofPattern("EEE HH:mm")

        /** Blocking (reads the calendar): call off the main thread. */
        fun update(c: Context) {
            val manager = AppWidgetManager.getInstance(c)
            val ids = runCatching { manager.getAppWidgetIds(ComponentName(c, DeckWidget::class.java)) }.getOrNull()
            if (ids == null || ids.isEmpty()) return
            val zone = ZoneId.systemDefault()
            val now = Instant.now()
            val today = LocalDate.now(zone)
            val end = today.plusDays(2).atStartOfDay(zone).toInstant()
            val calendar = c.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
            val phone = if (calendar) runCatching { CalendarStore(c.contentResolver).upcoming() }.getOrDefault(emptyList()) else emptyList()
            val snap = LinkSync.view(c)
            fun label(at: Instant, allDay: Boolean): String {
                val t = at.atZone(zone)
                val day = t.toLocalDate() == today
                return when { allDay -> if (day) "All day" else "Tomorrow"; day -> time.format(t); else -> dayTime.format(t) }
            }
            val events = Agenda.merge(phone, snap?.events.orEmpty()).filter { it.end > now }
                .map { (if (it.allDay) it.begin.coerceAtLeast(now) else it.begin) to "${label(it.begin, it.allDay)}  ${it.title}" }
            val tasks = snap?.tasks.orEmpty().filter { it.hasTime && (it.due ?: 0) in now.toEpochMilli() until end.toEpochMilli() }
                .map { Instant.ofEpochMilli(it.due!!) to "${label(Instant.ofEpochMilli(it.due), false)}  ○ ${it.title}" }
            val lines = (events + tasks).sortedBy { it.first }.take(3).map { it.second }

            val v = RemoteViews(c.packageName, R.layout.widget)
            val rows = listOf(R.id.line1, R.id.line2, R.id.line3)
            rows.forEachIndexed { i, id -> v.setTextViewText(id, lines.getOrNull(i) ?: if (i == 0) "Nothing coming up." else "") }
            v.setOnClickPendingIntent(R.id.root, open(c, MainActivity.SHOW_TODAY, 4))
            v.setOnClickPendingIntent(R.id.add, open(c, MainActivity.QUICK_ADD, 5))
            manager.updateAppWidget(ids, v)
        }

        fun open(c: Context, action: String, code: Int): PendingIntent = PendingIntent.getActivity(
            c, code, Intent(c, MainActivity::class.java).setAction(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE,
        )
    }
}

/** Quick Settings tiles that open Deck at Quick add or Scan. */
abstract class OpenTile(private val action: String, private val code: Int) : TileService() {
    override fun onStartListening() {
        qsTile?.apply { state = Tile.STATE_INACTIVE; updateTile() }
    }

    override fun onClick() {
        val go = { startActivityAndCollapse(DeckWidget.open(this, action, code)) }
        if (isLocked) unlockAndRun(go) else go()
    }
}

class QuickAddTile : OpenTile(MainActivity.QUICK_ADD, 6)
class ScanTile : OpenTile(MainActivity.OPEN_SCAN, 7)

/** Send the clipboard to the Mac: Android only lets an app in front read it, so the tile opens the invisible ClipActivity. */
class ClipTile : TileService() {
    override fun onStartListening() { qsTile?.apply { state = Tile.STATE_INACTIVE; updateTile() } }

    override fun onClick() {
        val pi = PendingIntent.getActivity(this, 8, Intent(this, ClipActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
        val go = { startActivityAndCollapse(pi) }
        if (isLocked) unlockAndRun(go) else go()
    }
}
