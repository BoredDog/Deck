package com.nav.deck

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

/**
 * "Silence during Mac focus": Do Not Disturb on while the Mac's focus runs, off when it ends, but only one Deck turned on.
 * Who owns it is kept in prefs (`quietMine`), so it survives the process being killed.
 */
object Quiet {
    private const val ALL = NotificationManager.INTERRUPTION_FILTER_ALL
    private const val PRIORITY = NotificationManager.INTERRUPTION_FILTER_PRIORITY

    /** A focus phase is running now: not paused, not a break, and not already run out while no snapshot came. */
    fun focusing(f: Focus?, now: Long) = f != null && f.running && !f.paused && f.phase != "rest" && f.left(now) > 0

    /**
     * The filter to set (null: leave it) and who owns it next. `mine` is null (nothing done), "on" (Deck turned it on) or
     * "left" (this session Deck leaves it alone: it was already on, or you changed it).
     */
    fun step(focus: Boolean, filter: Int, mine: String?): Pair<Int?, String?> = when {
        focus && mine == null -> if (filter == ALL) PRIORITY to "on" else null to "left"
        focus && mine == "on" -> null to (if (filter == PRIORITY) "on" else "left")
        focus -> null to "left"
        // Focus over: back on only if it's still exactly what Deck set.
        mine == "on" && filter == PRIORITY -> ALL to null
        else -> null to null
    }

    fun on(c: Context) = Phone.prefs(c).getBoolean("quietOn", false)

    fun access(c: Context) = c.getSystemService(NotificationManager::class.java).isNotificationPolicyAccessGranted

    fun set(c: Context, on: Boolean) {
        Phone.prefs(c).edit().putBoolean("quietOn", on).apply()
        sync(c)
    }

    /** After every snapshot, every 30 s from the link service, on a focus op from this phone, and on unlink. */
    @Synchronized fun sync(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java)
        val p = Phone.prefs(c)
        val mine = p.getString("quietMine", null)
        val access = nm.isNotificationPolicyAccessGranted
        val focus = on(c) && access && LinkSync.link(c) != null && focusing(LinkSync.view(c)?.focus, SystemClock.elapsedRealtime())
        if (!focus && mine == null) return
        val (filter, next) = step(focus, nm.currentInterruptionFilter, mine)
        // Access taken away: keep owning it, so Do Not Disturb still goes back off once access returns.
        if (filter != null && !access) return
        if (filter != null) runCatching { nm.setInterruptionFilter(filter) }
        p.edit().putString("quietMine", next).apply()
    }
}

/** The switch, and the Do Not Disturb access it needs, explained before Android's settings open. */
@Composable
fun QuietSection(resumes: Int) {
    val ctx = LocalContext.current
    var on by remember { mutableStateOf(Quiet.on(ctx)) }
    var access by remember { mutableStateOf(Quiet.access(ctx)) }
    LaunchedEffect(resumes) { access = Quiet.access(ctx); Quiet.sync(ctx) }
    Section(footer = "Do Not Disturb comes on while your Mac's focus runs and goes off when it ends. One you turned on yourself stays on.") {
        ToggleRow("Silence during Mac focus", if (on && !access) "Needs Do Not Disturb access" else null, on) {
            on = !on
            Quiet.set(ctx, on)
        }
    }
    if (on && !access) Section("Silence during Mac focus", "Android asks you to allow Do Not Disturb access for Deck first. Deck only turns Do Not Disturb on and off.") {
        ActionRow("Allow Do Not Disturb access") { ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)) }
    }
}
