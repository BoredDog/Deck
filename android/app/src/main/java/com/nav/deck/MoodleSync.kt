package com.nav.deck

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.net.URI
import java.time.Instant
import java.util.concurrent.TimeUnit

/** Fetches your Moodle calendar link and mirrors it into the phone-only Moodle calendar. Every 3 hours, like Deck. */
object MoodleSync {
    private const val WORK = "moodle"
    private fun prefs(c: Context) = c.getSharedPreferences("deck", Context.MODE_PRIVATE)

    fun link(c: Context): URI? = prefs(c).getString("moodleLink", null)?.let(Moodle::link)
    fun lastSync(c: Context): Instant? = prefs(c).getLong("moodleSynced", 0).takeIf { it > 0 }?.let(Instant::ofEpochMilli)
    fun problem(c: Context): String? = prefs(c).getString("moodleProblem", null)

    /** Checks the link by syncing once; saves it only if Moodle answered with a calendar. Returns the problem, if any. */
    fun connect(c: Context, text: String): String? {
        val url = Moodle.link(text) ?: return Moodle.NOT_A_LINK
        val problem = sync(c, url)
        if (problem == null) {
            prefs(c).edit().putString("moodleLink", url.toString()).apply()
            WorkManager.getInstance(c).enqueueUniquePeriodicWork(
                WORK, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<Worker>(3, TimeUnit.HOURS)
                    .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED)).build(),
            )
        }
        return problem
    }

    /** Forgets the link and stops fetching; the calendar stays (the Mac's deadlines take it over when linked). */
    fun stop(c: Context) {
        WorkManager.getInstance(c).cancelUniqueWork(WORK)
        prefs(c).edit().remove("moodleLink").remove("moodleSynced").remove("moodleProblem").apply()
    }

    fun disconnect(c: Context) {
        stop(c)
        CalendarStore(c.contentResolver).removeMoodle()
    }

    /** One fetch and write. Call off the main thread. */
    fun sync(c: Context, url: URI? = link(c)): String? {
        url ?: return null
        val problem = when (val r = Moodle.fetch(url)) {
            Moodle.Outcome.Unreachable -> Moodle.UNREACHABLE
            Moodle.Outcome.BadLink -> Moodle.BAD_LINK
            is Moodle.Outcome.Events -> {
                val store = CalendarStore(c.contentResolver)
                if (store.apply(Moodle.plan(r.events, store.deadlines(), Instant.now()))) null
                else "Deck couldn't make its Moodle calendar on this phone."
            }
        }
        prefs(c).edit().apply {
            if (problem == null) putLong("moodleSynced", System.currentTimeMillis())
            putString("moodleProblem", problem)
        }.apply()
        return problem
    }

    class Worker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
        override suspend fun doWork(): Result {
            // Without calendar access there's nowhere to write; the app asks again when opened.
            if (applicationContext.checkSelfPermission(android.Manifest.permission.WRITE_CALENDAR) != android.content.pm.PackageManager.PERMISSION_GRANTED) return Result.success()
            return if (sync(applicationContext) == Moodle.UNREACHABLE) Result.retry() else Result.success()
        }
    }
}
