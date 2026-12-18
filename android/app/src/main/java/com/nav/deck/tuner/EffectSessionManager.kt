package com.nav.deck.tuner

import android.content.Context
import android.content.pm.PackageManager
import android.media.audiofx.DynamicsProcessing
import android.provider.Settings

/**
 * Owns one DynamicsProcessing instance per audio session. Main thread only.
 * Failures are logged and surfaced on the session row; nothing here ever throws.
 */
class EffectSessionManager(private val context: Context) {

    private class Entry(var info: SessionInfo, var dp: DynamicsProcessing?)

    private val entries = LinkedHashMap<Int, Entry>()
    private var params: DspParams? = null
    private val prefs = context.getSharedPreferences("open_sessions", Context.MODE_PRIVATE)

    val size: Int get() = entries.size

    fun open(sessionId: Int, packageName: String, contentType: Int, restored: Boolean = false) {
        entries.remove(sessionId)?.let { release(it) }

        val label = if (sessionId == 0) "Global output mix (experimental)" else appLabel(packageName)
        val base = SessionInfo(
            sessionId = sessionId,
            packageName = packageName,
            appLabel = label,
            contentType = contentType,
            openedAt = System.currentTimeMillis(),
            attached = false,
            hasControl = false,
            error = null,
        )
        val entry = Entry(base, null)
        val p = params
        if (p == null) {
            entry.info = base.copy(error = "Waiting for settings")
        } else {
            attach(entry, p)
        }
        entries[sessionId] = entry

        while (entries.size > MAX_SESSIONS) {
            val oldest = entries.keys.first()
            DebugLog.w(TAG, "Too many sessions; dropping oldest #$oldest")
            entries.remove(oldest)?.let { release(it) }
        }
        val verb = if (restored) "Restored" else "Opened"
        DebugLog.i(TAG, "$verb session #$sessionId for $label ($packageName)")
        publish()
    }

    fun close(sessionId: Int) {
        val entry = entries.remove(sessionId)
        if (entry == null) {
            DebugLog.i(TAG, "Close for unknown session #$sessionId (ignored)")
            return
        }
        release(entry)
        DebugLog.i(TAG, "Closed session #$sessionId (${entry.info.appLabel})")
        publish()
    }

    fun contains(sessionId: Int) = entries.containsKey(sessionId)

    fun apply(newParams: DspParams) {
        val old = params
        params = newParams
        for (entry in entries.values) {
            val dp = entry.dp
            if (dp == null) {
                // A previous attempt failed or settings weren't ready; retry with the new params.
                if (old == null || entry.info.error == "Waiting for settings") attach(entry, newParams)
                continue
            }
            try {
                DspFactory.update(dp, old, newParams)
            } catch (t: Throwable) {
                DebugLog.e(TAG, "Updating session #${entry.info.sessionId} failed; detaching", t)
                release(entry)
                entry.info = entry.info.copy(attached = false, hasControl = false, error = describe(t))
            }
        }
        publish()
    }

    /** Re-create every instance (e.g. after another app stole control). */
    fun reattachAll() {
        val p = params ?: return
        for (entry in entries.values) {
            release(entry)
            attach(entry, p)
        }
        publish()
    }

    fun releaseAll() {
        entries.values.forEach { release(it) }
        entries.clear()
        TunerState.sessions.value = emptyList()
    }

    /** Re-open sessions that were live before the service was killed (same boot only). */
    fun restorePersisted() {
        val savedBoot = prefs.getInt(KEY_BOOT, Int.MIN_VALUE)
        val saved = prefs.getStringSet(KEY_SESSIONS, emptySet()).orEmpty()
        if (savedBoot != bootCount()) {
            if (saved.isNotEmpty()) DebugLog.i(TAG, "Device rebooted; discarding ${saved.size} stale session(s)")
            prefs.edit().clear().apply()
            return
        }
        for (line in saved) {
            val parts = line.split('|')
            val id = parts.getOrNull(0)?.toIntOrNull() ?: continue
            val pkg = parts.getOrNull(1) ?: continue
            val type = parts.getOrNull(2)?.toIntOrNull() ?: 0
            if (!entries.containsKey(id)) open(id, pkg, type, restored = true)
        }
    }

    private fun attach(entry: Entry, p: DspParams) {
        val id = entry.info.sessionId
        try {
            val dp = DspFactory.create(id, p)
            dp.setControlStatusListener { _, granted ->
                DebugLog.w(TAG, "Session #$id control ${if (granted) "regained" else "lost to another effect app"}")
                entries[id]?.let { e ->
                    e.info = e.info.copy(hasControl = granted)
                    if (granted) runCatching { DspFactory.update(dp, null, params ?: p) }
                    publish()
                }
            }
            entry.dp = dp
            val control = dp.hasControl()
            entry.info = entry.info.copy(attached = true, hasControl = control, error = null)
            if (!control) DebugLog.w(TAG, "Session #$id attached but another app has control")
        } catch (t: Throwable) {
            DebugLog.e(TAG, "DynamicsProcessing creation failed for session #$id (${entry.info.packageName})", t)
            entry.dp = null
            entry.info = entry.info.copy(attached = false, hasControl = false, error = describe(t))
        }
    }

    private fun release(entry: Entry) {
        val dp = entry.dp ?: return
        entry.dp = null
        try {
            dp.setControlStatusListener(null)
            dp.release()
        } catch (t: Throwable) {
            DebugLog.w(TAG, "Release of session #${entry.info.sessionId} threw", t)
        }
    }

    private fun publish() {
        TunerState.sessions.value = entries.values.map { it.info }.reversed()
        persist()
    }

    private fun persist() {
        val lines = entries.values
            .filter { it.info.sessionId > 0 }
            .map { "${it.info.sessionId}|${it.info.packageName}|${it.info.contentType}" }
            .toSet()
        prefs.edit().putInt(KEY_BOOT, bootCount()).putStringSet(KEY_SESSIONS, lines).apply()
    }

    private fun bootCount(): Int =
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)

    private fun appLabel(pkg: String): String = try {
        val pm = context.packageManager
        pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString()
    } catch (_: PackageManager.NameNotFoundException) {
        pkg
    } catch (_: Throwable) {
        pkg
    }

    private fun describe(t: Throwable) = "${t.javaClass.simpleName}: ${t.message ?: "no message"}"

    companion object {
        private const val TAG = "Sessions"
        private const val MAX_SESSIONS = 32
        private const val KEY_BOOT = "boot_count"
        private const val KEY_SESSIONS = "sessions"
    }
}
