package com.nav.deck

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import com.nav.deck.tuner.TunerService

/**
 * The one quiet notification both foreground services (Mac link, equalizer) show: same id, same channel, so Android
 * keeps a single entry. Each service says what it is doing; the text is built here.
 */
object Status {
    const val CHANNEL = "link"
    const val ID = 8

    /** null = that service isn't running. `link`: connected or not; `eq`: on or paused. */
    @Volatile var link: Boolean? = null
    @Volatile var eq: Boolean? = null

    /** "Linked · EQ on"; empty when neither has anything to say. */
    fun text(link: Boolean?, eq: Boolean?): String = listOfNotNull(
        link?.let { if (it) "Linked" else "Reconnecting…" }, eq?.let { if (it) "EQ on" else "EQ paused" },
    ).joinToString(" · ")

    fun channel(c: Context) = c.getSystemService(NotificationManager::class.java).apply {
        createNotificationChannel(
            NotificationChannel(CHANNEL, "Deck status", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Keeps Deck connected to your Mac and the equalizer running"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            },
        )
        deleteNotificationChannel("eq_status") // the equalizer's own channel before they were merged
    }

    fun build(c: Context): Notification {
        val link = link
        val eq = eq
        fun service(action: String, code: Int) = PendingIntent.getService(c, code, Intent(c, TunerService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val open = Intent(c, MainActivity::class.java).apply { if (link != null) action = MainActivity.SHOW_MAC }
        return Notification.Builder(c, CHANNEL)
            .setSmallIcon(R.drawable.ic_tab_mac)
            .setContentTitle("Deck")
            .apply { text(link, eq).takeIf { it.isNotEmpty() }?.let(::setContentText) }
            .setContentIntent(PendingIntent.getActivity(c, 0, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .apply {
                // Android lets only an app in front read the clipboard, so this opens an invisible screen that does.
                if (link != null) addAction(Notification.Action.Builder(Icon.createWithResource(c, R.drawable.ic_tab_mac), "Send clipboard",
                    PendingIntent.getActivity(c, 1, Intent(c, ClipActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build())
                if (eq != null) {
                    addAction(Notification.Action.Builder(null, if (eq) "Pause" else "Resume", service(TunerService.ACTION_TOGGLE, 1)).build())
                    addAction(Notification.Action.Builder(null, "Quit", service(TunerService.ACTION_STOP, 2)).build())
                }
            }
            .build()
    }

    /** Re-posts it after a service's state changed (only while one of them runs). */
    fun refresh(c: Context) {
        if (link == null && eq == null) return
        runCatching { c.getSystemService(NotificationManager::class.java).notify(ID, build(c)) }
    }
}
