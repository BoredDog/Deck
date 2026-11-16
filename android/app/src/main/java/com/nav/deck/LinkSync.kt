package com.nav.deck

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.util.Base64
import java.util.concurrent.TimeUnit

/** The phone side of the Mac link: the link itself, the op queue, the last snapshot and the sync (docs/sync.md). */
object LinkSync {
    const val UNREACHABLE = "Mac not reachable"
    const val EXPIRED = "Link expired. Link your phone again from Deck on your Mac."
    const val BAD_LINK = "That link didn't work. On your Mac, open Deck → Settings → Phone → Link a phone and try again."
    private const val WORK = "link"

    /** Bumped whenever the link, queue or snapshot changes, so the screen re-reads them. */
    var version by mutableIntStateOf(0)
        private set
    var busy by mutableStateOf(false)
        private set
    var pasteProblem by mutableStateOf<String?>(null)

    private fun prefs(c: Context) = c.getSharedPreferences("deck", Context.MODE_PRIVATE)
    private val files = Any()
    private val sending = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pending: Job? = null

    fun link(c: Context): Link? {
        val p = prefs(c)
        val key = p.getString("linkKey", null) ?: return null
        return Link(p.getString("linkHost", null) ?: return null, p.getInt("linkPort", 0), Base64.getUrlDecoder().decode(key), p.getString("linkName", null) ?: "your Mac")
    }
    fun lastSync(c: Context): Instant? = prefs(c).getLong("linkSynced", 0).takeIf { it > 0 }?.let(Instant::ofEpochMilli)
    fun problem(c: Context): String? = prefs(c).getString("linkProblem", null)

    /** From the QR code or the paste field. A new link starts from a clean snapshot; queued ops stay. */
    fun open(c: Context, text: String): Boolean {
        val l = Link.parse(text) ?: run { pasteProblem = BAD_LINK; return false }
        pasteProblem = null
        prefs(c).edit().putString("linkHost", l.host).putInt("linkPort", l.port).putString("linkKey", l.keyText).putString("linkName", l.name)
            .remove("linkSynced").remove("linkProblem").apply()
        File(c.filesDir, "snapshot.json").delete()
        // The Mac already fetches Moodle, so the phone's own fetch stops and its calendar takes the Mac's deadlines.
        MoodleSync.stop(c)
        WorkManager.getInstance(c).enqueueUniquePeriodicWork(
            WORK, ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<Worker>(30, TimeUnit.MINUTES)
                .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED)).build(),
        )
        version++
        soon(c, 0)
        return true
    }

    /** Deletes the key and the Mac's deadlines from the phone. Unsent ops stay, so nothing you typed is lost. */
    fun unlink(c: Context) {
        WorkManager.getInstance(c).cancelUniqueWork(WORK)
        prefs(c).edit().remove("linkHost").remove("linkPort").remove("linkKey").remove("linkName").remove("linkSynced").remove("linkProblem").apply()
        File(c.filesDir, "snapshot.json").delete()
        if (calendarAllowed(c)) scope.launch { CalendarStore(c.contentResolver).removeMoodle() }
        version++
    }

    // MARK: queue and snapshot files

    private fun read(c: Context, name: String) = File(c.filesDir, name).takeIf { it.exists() }?.readText()

    // Write then rename, so a crash mid-write never leaves a half file.
    private fun write(c: Context, name: String, text: String) {
        val tmp = File(c.filesDir, "$name.tmp")
        tmp.writeText(text)
        tmp.renameTo(File(c.filesDir, name))
    }

    fun ops(c: Context): List<JSONObject> = synchronized(files) {
        runCatching { Sync.list(JSONArray(read(c, "ops.json") ?: "[]")) }.getOrDefault(emptyList())
    }

    fun snapshot(c: Context): Snapshot? = synchronized(files) { runCatching { read(c, "snapshot.json")?.let(Snapshot::parse) }.getOrNull() }

    /** The snapshot with your unsent changes on top. Null until the Mac has answered once: empty tiles would look like "nothing to do". */
    fun view(c: Context): Snapshot? = snapshot(c)?.with(ops(c))

    /** Queues a change and sends it after `wait` ms; another change in that time pushes the send back. */
    fun queue(c: Context, op: JSONObject, wait: Long = 1000) {
        synchronized(files) { write(c, "ops.json", JSONArray(ops(c) + op).toString()) }
        version++
        soon(c, wait)
    }

    fun soon(c: Context, wait: Long) {
        val app = c.applicationContext
        pending?.cancel()
        pending = scope.launch { delay(wait); sync(app) }
    }

    // MARK: sending

    private fun calendarAllowed(c: Context) = c.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED

    /** One round trip. Blocking; call off the main thread. Returns the problem, if any. */
    fun sync(c: Context): String? = synchronized(sending) {
        val link = link(c) ?: return null
        busy = true
        val sent = ops(c)
        val body = Sync.body(sent).toByteArray()
        val time = System.currentTimeMillis() / 1000
        var text: String? = null
        val problem = try {
            val conn = URL(link.url).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 10_000
                conn.readTimeout = 10_000
                conn.useCaches = false
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("X-Deck-Time", "$time")
                conn.setRequestProperty("X-Deck-Sig", Sync.sign(link.key, time, body))
                conn.outputStream.use { it.write(body) }
                when (conn.responseCode) {
                    200 -> { text = conn.inputStream.bufferedReader().readText().also(Snapshot::parse); null }
                    401 -> EXPIRED
                    else -> UNREACHABLE
                }
            } finally { conn.disconnect() }
        } catch (e: Exception) { // no route, timeout, refused, or a reply that isn't a snapshot
            text = null
            UNREACHABLE
        }
        // Unlinked while the request was out: nothing to keep.
        if (link(c) != null) {
            text?.let { t ->
                synchronized(files) {
                    write(c, "ops.json", JSONArray(Sync.remaining(ops(c), sent)).toString())
                    write(c, "snapshot.json", t)
                }
                if (calendarAllowed(c)) runCatching {
                    val store = CalendarStore(c.contentResolver)
                    store.apply(Snapshot.parse(t).plan(store.deadlines(), Instant.now()))
                }
            }
            prefs(c).edit().apply {
                if (problem == null) putLong("linkSynced", System.currentTimeMillis())
                putString("linkProblem", problem)
            }.apply()
        }
        busy = false
        version++
        problem
    }

    // MARK: background

    /** Every 30 min. If no VPN is up, asks Tailscale to connect for the sync and disconnects it after. */
    class Worker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
        override suspend fun doWork(): Result {
            val c = applicationContext
            if (link(c) == null) return Result.success()
            val nudged = Tailscale.connect(c)
            var problem = sync(c)
            val end = System.currentTimeMillis() + 20_000
            while (nudged && problem == UNREACHABLE && System.currentTimeMillis() < end) {
                delay(2_000)
                problem = sync(c)
            }
            if (nudged) Tailscale.send(c, "DISCONNECT_VPN")
            // The Mac being asleep isn't worth a retry; the next run is 30 min away.
            return Result.success()
        }
    }

    /** Tailscale's broadcast intents for other apps (docs/sync.md). */
    object Tailscale {
        private const val PKG = "com.tailscale.ipn"

        fun send(c: Context, action: String) =
            c.sendBroadcast(Intent("$PKG.$action").setComponent(ComponentName(PKG, "$PKG.IPNReceiver")))

        /** True if it asked Tailscale to connect: no VPN was up and Tailscale is installed. */
        fun connect(c: Context): Boolean {
            val cm = c.getSystemService(ConnectivityManager::class.java)
            if (cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) return false
            if (runCatching { c.packageManager.getPackageInfo(PKG, 0) }.isFailure) return false
            send(c, "CONNECT_VPN")
            return true
        }
    }
}
