package com.nav.deck

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The Mac's reminders that have a time ring on this phone too. Planned again from every snapshot: alarms for reminders
 * that are gone, done or moved are cancelled, the rest (re)set. Nothing goes over the network when one fires.
 */
object Alarms {
    private const val CHANNEL = "reminders"
    private const val KEY = "alarms"
    const val FIRE = "com.nav.deck.action.REMINDER"
    const val DONE = "com.nav.deck.action.REMINDER_DONE"

    private fun uri(id: String) = Uri.parse("deck://task?id=${Uri.encode(id)}")

    private fun pending(c: Context, action: String, id: String, title: String? = null, flags: Int = PendingIntent.FLAG_UPDATE_CURRENT) =
        PendingIntent.getBroadcast(c, 0, Intent(c, ReminderReceiver::class.java).setAction(action).setData(uri(id)).putExtra("title", title),
            flags or PendingIntent.FLAG_IMMUTABLE)

    fun plan(c: Context, tasks: List<Task>) {
        val am = c.getSystemService(AlarmManager::class.java)
        val prefs = c.getSharedPreferences("deck", Context.MODE_PRIVATE)
        val want = ReminderList.alarms(tasks, System.currentTimeMillis())
        val had = prefs.getStringSet(KEY, null).orEmpty()
        for (id in had - want.map { it.id }.toSet()) am.cancel(pending(c, FIRE, id))
        for (t in want) {
            val pi = pending(c, FIRE, t.id, t.title)
            val due = t.due ?: continue
            // USE_EXACT_ALARM (a reminders app) allows exact; the window is the fallback if Android ever says no.
            if (am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, due, pi)
            else am.setWindow(AlarmManager.RTC_WAKEUP, due, 60_000, pi)
        }
        prefs.edit().putStringSet(KEY, want.map { it.id }.toSet()).apply()
    }

    fun show(c: Context, id: String, title: String) {
        // Done on the Mac or here since it was set: say nothing.
        val task = LinkSync.view(c)?.tasks?.find { it.id == id } ?: return
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Reminders", NotificationManager.IMPORTANCE_HIGH))
        val time = task.due?.let { DateTimeFormatter.ofPattern("HH:mm").format(Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault())) }
        val open = PendingIntent.getActivity(c, 2, Intent(c, MainActivity::class.java).setAction(MainActivity.SHOW_REMINDERS), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(c, CHANNEL)
            .setSmallIcon(R.drawable.ic_tab_reminders)
            .setContentTitle(task.title.ifEmpty { title })
            .setContentText(time?.let { "Due $it" })
            .setCategory(Notification.CATEGORY_REMINDER)
            .setContentIntent(open)
            .setAutoCancel(true)
            .addAction(Notification.Action.Builder(Icon.createWithResource(c, R.drawable.ic_tab_reminders), "Done", pending(c, DONE, id)).build())
            .build()
        runCatching { nm.notify("task:$id", 0, n) }
    }
}

/** A reminder's time came, or its notification's Done was tapped. */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val id = i.data?.getQueryParameter("id") ?: return
        when (i.action) {
            Alarms.FIRE -> Alarms.show(c, id, i.getStringExtra("title").orEmpty())
            Alarms.DONE -> {
                LinkSync.queue(c, Sync.taskDone(id), 0)
                c.getSystemService(NotificationManager::class.java).cancel("task:$id", 0)
            }
        }
    }
}
