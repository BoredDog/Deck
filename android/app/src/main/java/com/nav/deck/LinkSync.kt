package com.nav.deck

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import kotlinx.coroutines.channels.Channel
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
import java.util.concurrent.atomic.AtomicInteger

/** The phone side of the Mac link: the link itself, the op queue, the last snapshot and the mailbox (docs/sync.md). */
object LinkSync {
    const val UNREACHABLE = "Can't reach your mailbox"
    const val REJECTED = "Your Mac's mailbox rejected this phone. Link again from Deck on your Mac."
    const val BAD_LINK = "That link didn't work. On your Mac, open Deck → Settings → Phone → Link a phone and try again."
    private const val WORK = "link"

    /** Bumped (on the main thread) whenever the link, queue, snapshot or status changes, so the screen re-reads them. */
    var version by mutableIntStateOf(0)
        private set
    /** Why the last mailbox request failed; null when it worked. Kept in memory only: the next request sets it again. */
    @Volatile var problem: String? = null
        private set
    var pasteProblem by mutableStateOf<String?>(null)
    /** A link that arrived from outside (camera, browser), waiting for the user to confirm it. */
    var toConfirm by mutableStateOf<Link?>(null)
    /** Wakes the service from its backoff wait. */
    val wake = Channel<Unit>(Channel.CONFLATED)
    /** When the last `ops` message (or hello) reached the mailbox, so the service knows when the next hello is due. */
    @Volatile var sentAt = 0L
        private set
    /** Bumped (on the main thread) when a snapshot arrives; pull-to-refresh waits for it. */
    var arrivals by mutableIntStateOf(0)
        private set

    private fun prefs(c: Context) = Phone.prefs(c)
    private val main = Handler(Looper.getMainLooper())
    private val files = Any()
    private val sending = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pendingSend: Job? = null
    /** The long poll in flight, so it can be cut short; `cuts` tells the poll it was cut on purpose. */
    @Volatile private var polling: HttpURLConnection? = null
    private val cuts = AtomicInteger()

    private fun changed() { main.post { version++ } }

    fun link(c: Context): Link? {
        val p = prefs(c)
        val key = p.getString("linkKey", null) ?: return null
        return Link(p.getString("linkUrl", null) ?: return null, p.getString("linkToken", null) ?: return null,
            Base64.getUrlDecoder().decode(key), p.getString("linkName", null) ?: "your Mac")
    }

    /** When a message from the Mac last arrived: the only real sign that the Mac is there. */
    fun heard(c: Context): Instant? = prefs(c).getLong("linkHeard", 0).takeIf { it > 0 }?.let(Instant::ofEpochMilli)

    /** From the paste field. A new link starts from a clean snapshot; queued ops stay. */
    fun open(c: Context, text: String): Boolean {
        open(c, Link.parse(text) ?: run { pasteProblem = BAD_LINK; return false })
        return true
    }

    fun open(c: Context, l: Link) {
        pasteProblem = null
        problem = null
        prefs(c).edit().putString("linkUrl", l.url).putString("linkToken", l.token).putString("linkKey", l.keyText).putString("linkName", l.name)
            .remove("linkHeard").remove("smsHash").apply()
        synchronized(files) { for (f in dropped) File(c.filesDir, f).delete() }
        // The Mac already fetches Moodle, so the phone's own fetch stops and its calendar takes the Mac's deadlines.
        MoodleSync.stop(c)
        changed()
        start(c)
        interrupt() // a poll on the old link (or a backoff wait) starts over on the new one
        kick(c)
    }

    /** While linked: the background job, and the long poll. Call from the foreground, as Android only lets the service start there. */
    fun start(c: Context) {
        if (link(c) == null) return
        WorkManager.getInstance(c).enqueueUniquePeriodicWork(
            WORK, ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<Worker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED)).build(),
        )
        LinkService.start(c)
    }

    /** Deletes the key and the Mac's deadlines from the phone. Unsent ops stay, so nothing you typed is lost. */
    fun unlink(c: Context) {
        WorkManager.getInstance(c).cancelUniqueWork(WORK)
        LinkService.stop(c)
        prefs(c).edit().apply { for (k in listOf("Url", "Token", "Key", "Name", "Heard")) remove("link$k") }.remove("smsHash").apply()
        synchronized(files) { for (f in dropped) File(c.filesDir, f).delete() }
        if (calendarAllowed(c)) scope.launch { CalendarStore(c.contentResolver).removeMoodle() }
        Alarms.plan(c, emptyList())
        Near.stop(c)
        Quiet.sync(c)
        problem = null
        changed()
        val app = c.applicationContext
        scope.launch { DeckWidget.update(app) }
    }

    // MARK: queue and snapshot files

    // The outbox may hold notifications and texts meant for the old Mac, so it goes with the link.
    private val dropped = listOf("snapshot.json", "seen.json", "outbox.json", "notes.json")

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

    /** The snapshot with your ops on top (see `Sync.acked`). Null until the Mac has answered once: empty tiles would look like "nothing to do". */
    fun view(c: Context): Snapshot? = snapshot(c)?.with(ops(c))

    /** The Mac's notes with your unconfirmed edits on top. Null until the Mac has sent them once. */
    fun notes(c: Context): List<Note>? = synchronized(files) {
        runCatching { read(c, "notes.json")?.let(Notes::parse) }.getOrNull()
    }?.let { Notes.sorted(Notes.view(it, ops(c))) }

    /** Companion messages (notifications, texts, shares) waiting to go, oldest first: `{"slot", "m": message}`. */
    fun outbox(c: Context): List<JSONObject> = synchronized(files) {
        runCatching { Sync.list(JSONArray(read(c, "outbox.json") ?: "[]")) }.getOrDefault(emptyList())
    }

    /** Ops or companion messages not yet taken by the Mac. */
    fun waiting(c: Context) = Sync.unsent(ops(c)).isNotEmpty() || outbox(c).isNotEmpty()

    /**
     * Queues a companion message to the Mac and sends it now. One with a slot replaces a queued one with the same slot
     * (the mailbox does the same). Unsent ones go with the next send, like ops.
     */
    fun post(c: Context, type: String, vararg fields: Pair<String, Any>, slot: String? = null) {
        val item = JSONObject().put("m", Mailbox.message(type, *fields)).put("slot", slot)
        synchronized(files) {
            val kept = outbox(c).filter { slot == null || it.optString("slot") != slot }
            write(c, "outbox.json", JSONArray(Relay.prune(kept + item)).toString())
        }
        val app = c.applicationContext
        scope.launch {
            val problem = synchronized(sending) { link(app)?.let { l -> flush(app, l).also { record(app, l, it) } } }
            if (problem != null) interrupt() // the service retries with backoff
        }
    }

    /** Posts the outbox, oldest first, each as its own message. Blocking, inside `sending`. Returns the problem, if any. */
    private fun flush(c: Context, link: Link): String? {
        for (item in outbox(c)) {
            val m = item.getJSONObject("m")
            val code = try {
                call(link, "POST", link.queue("mac"), Mailbox.seal(link.enc, link.box, "mac", m.toString().toByteArray()), slot = item.optString("slot").ifEmpty { null }).first
            } catch (e: Exception) { return UNREACHABLE }
            // 413: too big for the mailbox, so it never will go. Dropped rather than blocking the rest.
            if (code != 200 && code != 413) return problemFor(code)
            synchronized(files) {
                write(c, "outbox.json", JSONArray(outbox(c).filter { it.getJSONObject("m").getString("id") != m.getString("id") }).toString())
            }
        }
        return null
    }

    /** Queues a change and sends it after `wait` ms. The op is held back that long, whatever else sends in between, so Undo can still take it back. */
    fun queue(c: Context, op: JSONObject, wait: Long = 1000) {
        if (wait > 0) op.put("after", System.currentTimeMillis() + wait)
        synchronized(files) { write(c, "ops.json", JSONArray(Sync.enqueue(ops(c), op)).toString()) }
        changed()
        if (op.optString("type").startsWith("focus.")) runCatching { Quiet.sync(c) }
        kick(c, wait)
    }

    /** Takes back an op the Mac hasn't been sent yet (Undo). False if it already went. */
    fun unqueue(c: Context, id: String): Boolean {
        val gone = synchronized(files) {
            val q = ops(c)
            val kept = q.filterNot { it.getString("id") == id && !it.has("sent") }
            if (kept.size != q.size) write(c, "ops.json", JSONArray(kept).toString())
            kept.size != q.size
        }
        if (gone) changed()
        return gone
    }

    /**
     * Sends the queued ops after `wait` ms, or an empty `ops` hello when there are none. The Mac answers either with a
     * snapshot, which the service's long poll picks up. On opening Deck, Update now, linking and every change.
     */
    fun kick(c: Context, wait: Long = 0) {
        if (link(c) == null) return
        val app = c.applicationContext
        pendingSend?.cancel()
        // A failed send cuts the poll short, so the service retries the send (with backoff) straight away.
        pendingSend = scope.launch { delay(wait); if (send(app) != null) interrupt() }
    }

    // MARK: the mailbox

    private fun calendarAllowed(c: Context) = c.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED

    /** One request to the mailbox. Returns the status and body; throws on network errors. */
    private fun call(link: Link, method: String, url: String, body: ByteArray? = null, timeout: Int = 15_000, poll: Boolean = false, slot: String? = null): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection // https only: Link.parse allows nothing else
        if (poll) polling = conn
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = timeout
            conn.useCaches = false
            conn.instanceFollowRedirects = false // the token goes to the mailbox and nowhere else
            conn.requestMethod = method
            conn.setRequestProperty("Authorization", "Bearer ${link.token}")
            slot?.let { conn.setRequestProperty("X-Deck-Slot", it) }
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/octet-stream")
                conn.setFixedLengthStreamingMode(body.size)
                conn.outputStream.use { it.write(body) }
            }
            val code = conn.responseCode
            return code to (if (code in 200..299) conn.inputStream else conn.errorStream)?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
        } finally {
            if (poll) polling = null
            conn.disconnect()
        }
    }

    private fun problemFor(code: Int) = if (code == 401) REJECTED else UNREACHABLE

    /** Shows how the last request went, unless the phone was unlinked (or relinked) while it was out. */
    private fun record(c: Context, link: Link, problem: String?) {
        if (link(c)?.keyText != link.keyText) return
        this.problem = problem
        changed()
    }

    /**
     * Posts the outbox, then every unsent op as one `ops` message to the Mac; with none, an empty one says hello. Each
     * carries the phone's name and battery. Blocking. Returns the problem, if any.
     */
    fun send(c: Context): String? = synchronized(sending) {
        val link = link(c) ?: return null
        runCatching { Phone.syncTexts(c) } // texts changed while nothing was watching
        val sent = Sync.unsent(ops(c))
        val at = System.currentTimeMillis()
        val plain = Mailbox.message("ops", "ops" to JSONArray(sent), "phone" to Phone.status(c), at = at).toString().toByteArray()
        // The ops go even when the outbox didn't (one message too many for the mailbox, say): your changes come first.
        val stuck = flush(c, link)
        val problem = try {
            call(link, "POST", link.queue("mac"), Mailbox.seal(link.enc, link.box, "mac", plain)).first.let { if (it == 200) null else problemFor(it) }
        } catch (e: Exception) { UNREACHABLE }
        if (problem == null) {
            sentAt = at
            // Only the ops the Mac got: ones queued while the request was out stay unsent.
            if (sent.isNotEmpty()) synchronized(files) { write(c, "ops.json", JSONArray(Sync.sent(ops(c), sent, at)).toString()) }
        }
        // A held op (see `queue`) goes out when its time comes, even if another send cancelled the timer meanwhile.
        ops(c).filter { !it.has("sent") && it.optLong("after") > at }.minOfOrNull { it.getLong("after") }?.let { kick(c, it - at) }
        record(c, link, problem ?: stuck)
        problem ?: stuck
    }

    /**
     * Reads `phone`, waiting up to `wait` s for a message, applies the newest snapshot and deletes what it read. Blocking.
     * Always from after=0: the mailbox deletes what we read, and seen.json drops any repeat.
     */
    fun fetch(c: Context, wait: Int): String? {
        val link = link(c) ?: return null
        val cut = cuts.get()
        val problem = try {
            val (code, text) = call(link, "GET", "${link.queue("phone")}?after=0&wait=$wait", timeout = (wait + 15) * 1000, poll = wait > 0)
            val last = if (code == 200) receive(c, link, text) else 0
            when {
                code != 200 -> problemFor(code)
                // A failed delete is an error, so the caller backs off instead of reading the same messages every second.
                last > 0 -> call(link, "DELETE", "${link.queue("phone")}?upto=$last").first.let { if (it in 200..299) null else problemFor(it) }
                else -> null
            }
        } catch (e: Exception) {
            // Cut short on purpose (new network, new link): not a problem, the next poll starts at once.
            if (cuts.get() != cut) return null
            UNREACHABLE // no route, timeout, or a reply that isn't JSON
        }
        record(c, link, problem)
        return problem
    }

    /** Applies a reply and returns the highest queue id in it, for the delete (0 if none, or if the link changed meanwhile). */
    private fun receive(c: Context, link: Link, reply: String): Long {
        val (last, snap, messages) = synchronized(files) {
            if (link(c)?.keyText != link.keyText) return 0
            val seen = runCatching { JSONArray(read(c, "seen.json") ?: "[]").let { a -> List(a.length()) { a.getString(it) } } }.getOrDefault(emptyList())
            val (messages, last) = Mailbox.read(link, reply, seen.toSet())
            val now = System.currentTimeMillis()
            if (messages.isNotEmpty()) prefs(c).edit().putLong("linkHeard", now).apply()
            // Oldest first, so the last snapshot is the newest.
            val text = messages.lastOrNull { it.optString("type") == "snapshot" }?.put("gotE", SystemClock.elapsedRealtime())?.toString()
            val snap = text?.let { runCatching { Snapshot.parse(it) }.getOrNull() }
            if (snap != null) {
                write(c, "snapshot.json", text)
                write(c, "ops.json", JSONArray(Sync.acked(ops(c), snap.applied)).toString())
            }
            messages.lastOrNull { it.optString("type") == "notes" }?.takeIf { runCatching { Notes.parse(it.toString()) }.isSuccess }?.let {
                write(c, "notes.json", it.toString())
                write(c, "ops.json", JSONArray(Sync.acked(ops(c), Sync.ids(it), notes = true)).toString())
            }
            write(c, "seen.json", JSONArray(Mailbox.remember(seen, messages)).toString())
            Triple(last, snap, messages)
        }
        for (m in messages) if (m.optString("type") !in setOf("snapshot", "notes")) runCatching { Phone.handle(c, m) }
        if (snap != null) {
            main.post { arrivals++ }
            runCatching { Alarms.plan(c, snap.with(ops(c)).tasks) }
            runCatching { Near.sync(c); Quiet.sync(c) }
            DeckWidget.update(c)
        }
        if (snap != null && calendarAllowed(c)) runCatching {
            val store = CalendarStore(c.contentResolver)
            store.apply(snap.plan(store.deadlines(), Instant.now()))
        }
        return last
    }

    /** Ends the long poll in flight and any backoff wait, so the service polls again at once. */
    fun interrupt() {
        cuts.incrementAndGet()
        runCatching { polling?.disconnect() }
        wake.trySend(Unit)
    }

    // MARK: background

    /** Every 15 min, in case Android stopped the service: sends, then reads once without waiting. */
    class Worker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
        override suspend fun doWork(): Result {
            LinkSync.send(applicationContext)
            LinkSync.fetch(applicationContext, 0)
            // A mailbox that can't be reached isn't worth a retry; the next run is 15 min away.
            return Result.success()
        }
    }
}
