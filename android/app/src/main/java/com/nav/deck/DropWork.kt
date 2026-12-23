package com.nav.deck

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.time.LocalDate
import java.util.Base64
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

/**
 * Deck Drop on the phone (docs/sync.md "Deck Drop"): files to and from the Mac, any size. On the same Wi-Fi they go over a
 * direct-link connection of their own (so the remote's input never waits behind a file); otherwise sealed here and relayed
 * by the home server. Each transfer is its own WorkManager job, with progress and Cancel in a notification.
 */
object Drop {
    private const val CHANNEL = "drop"
    private const val DONE = "drop-done"

    // MARK: starting one

    /** Share → Send to Mac with a file. Blocking: it keeps read access or copies the file, as access ends with the share screen. */
    fun share(c: Context, uri: Uri, relayOk: Boolean): String {
        val link = LinkSync.link(c) ?: return "Link your Mac in Deck first"
        val item = runCatching { Backup.keep(c, uri, LocalDate.now()) }.getOrNull() ?: return "Couldn't read that"
        enqueue(c, item.put("dir", "out").put("relay", relayOk || item.optLong("size") <= DropCrypto.ASK_ABOVE))
        return "Sending to ${link.name}"
    }

    /** One of Deck's own files (a scan), copied first so deleting it meanwhile is fine. Blocking. */
    fun sendFile(c: Context, f: File, name: String, kind: String?): String {
        if (LinkSync.link(c) == null) return "Link your Mac in Deck first"
        val id = UUID.randomUUID().toString()
        f.copyTo(File(Backup.store(c), id))
        // Always allowed through the server: a scan is sent by its own button, so there's no share sheet question to ask.
        enqueue(c, JSONObject().put("id", id).put("dir", "out").put("file", id).put("name", name).put("size", f.length())
            .put("kind", kind).put("relay", true))
        return "Sending to your Mac"
    }

    /** "1.2 GB" when a shared file is over 50 MB and the Mac isn't on this Wi-Fi, so it would go through the server; else null. Blocking, up to 3 s. */
    fun askFirst(c: Context, i: Intent): String? {
        val link = LinkSync.link(c) ?: return null
        val uri = i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) ?: return null
        val size = c.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }
        if (size == null || size <= DropCrypto.ASK_ABOVE) return null
        val near = DirectLink.wifi(c) != null && runBlocking { withTimeoutOrNull(3000) { DirectLink.find(c, Direct.serviceName(link.key)) } } != null
        return if (near) null else BackupPlan.bytes(size)
    }

    /** From the mailbox: `drop.offer` (the Mac has a file for this phone) and `share.file` (one waits on the server). */
    fun handle(c: Context, m: JSONObject) {
        val size = m.optLong("size", -1)
        if (size !in 0..DropCrypto.MAX_SIZE) return
        val item = JSONObject().put("name", BackupPlan.segment(m.optString("name"))).put("size", size).put("kind", m.optString("kind").takeIf { it == "scan" })
        when (m.optString("type")) {
            "drop.offer" -> {
                val id = m.optString("offer")
                // An old offer was relayed long ago (the Mac waits 20 s); its share.file brings the file.
                if (DropCrypto.validOffer(id) && !Relay.stale(m.optLong("at"), System.currentTimeMillis())) enqueue(c, item.put("id", id).put("dir", "pull"))
            }
            "share.file" -> m.optString("transferId").takeIf(DropCrypto::validTransfer)?.let { enqueue(c, item.put("id", it).put("dir", "in")) }
        }
    }

    private fun enqueue(c: Context, item: JSONObject) {
        val work = OneTimeWorkRequestBuilder<DropWorker>().setInputData(workDataOf("item" to item.toString()))
            .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST).build()
        WorkManager.getInstance(c).enqueueUniqueWork("drop-" + item.getString("id"), ExistingWorkPolicy.KEEP, work)
    }

    // MARK: notifications

    private fun nm(c: Context) = c.getSystemService(NotificationManager::class.java).also {
        it.createNotificationChannel(NotificationChannel(CHANNEL, "Sending files", NotificationManager.IMPORTANCE_LOW))
        it.createNotificationChannel(NotificationChannel(DONE, "Files to and from your Mac", NotificationManager.IMPORTANCE_DEFAULT))
    }

    fun progress(c: Context, title: String, name: String, done: Long, size: Long, cancel: PendingIntent): Notification {
        nm(c)
        val pct = if (size > 0) (done * 100 / size).toInt() else 0
        return Notification.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_tab_mac).setContentTitle(name)
            .setContentText("$title · $pct%").setProgress(100, pct, false).setOngoing(true).setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(Icon.createWithResource(c, R.drawable.ic_tab_mac), "Cancel", cancel).build()).build()
    }

    fun result(c: Context, id: Int, title: String, text: String, open: Intent? = null) {
        val b = Notification.Builder(c, DONE).setSmallIcon(R.drawable.ic_tab_mac).setContentTitle(title).setContentText(text).setAutoCancel(true)
        open?.let { b.setContentIntent(PendingIntent.getActivity(c, id, it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)) }
        runCatching { nm(c).notify(id, b.build()) }
    }

    fun mime(name: String) = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
}

/** A direct-link connection for one file (hello with `role: drop`). */
private class DropConn(private val s: Socket, private val input: DataInputStream, private val session: DirectSession) : Closeable {
    fun send(o: JSONObject) = s.getOutputStream().run { write(session.send(o)); flush() }
    fun receive(): JSONObject = session.receive(DirectLink.read(input, Direct.MAX_FRAME)) ?: throw IOException("bad frame")
    /** A frame from the Mac is waiting (only `cancel` comes while this phone sends). */
    fun pending() = input.available() > 0
    override fun close() { runCatching { s.close() } }
}

/** The relay's answer was final: the file is gone from the server, or it didn't open. Not worth retrying. */
private class Final(why: String) : Exception(why)

/** One transfer: `dir` out (to the Mac), pull (an offer, over the direct link) or in (from the server). */
class DropWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    private val c get() = applicationContext
    private val item = JSONObject(inputData.getString("item") ?: "{}")
    private val name = item.optString("name")
    private val size = item.optLong("size")
    /** The progress notification; the result goes out as `note + 1`, as WorkManager clears `note` when the job ends. */
    private val note = item.optString("id").hashCode()
    private var shownAt = 0L
    private var title = ""

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val link = LinkSync.link(c) ?: return@withContext Result.success()
        val dir = item.optString("dir")
        title = if (dir == "out") "To ${link.name}" else "From ${link.name}"
        runCatching { setForeground(ForegroundInfo(note, notice(0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)) }
        try {
            when (dir) {
                "out" -> out(link)
                "pull" -> pull(link)
                "in" -> download(link)
                else -> Result.success()
            }
        } catch (e: CancellationException) {
            if (stopReason == WorkInfo.STOP_REASON_CANCELLED_BY_APP) cancelled(link) // Cancel in the notification; any other stop resumes later
            throw e
        } catch (e: Final) {
            done(); Drop.result(c, note + 1, "Couldn't get $name", e.message.orEmpty()); Result.success()
        } catch (e: Exception) {
            // Network trouble: WorkManager tries again with backoff, a few times.
            if (runAttemptCount < 5) Result.retry() else { done(); Drop.result(c, note + 1, "Couldn't move $name", "Check your connection and try again"); Result.success() }
        } finally {
            // Shown by hand when Android didn't allow the foreground: it mustn't stay behind.
            runCatching { c.getSystemService(NotificationManager::class.java).cancel(note) }
        }
    }

    private fun notice(done: Long) = Drop.progress(c, title, name, done, size, WorkManager.getInstance(c).createCancelPendingIntent(id))

    /** At most once a second. */
    private fun shown(done: Long) {
        val now = System.currentTimeMillis()
        if (now - shownAt < 1000 && done < size) return
        shownAt = now
        runCatching { c.getSystemService(NotificationManager::class.java).notify(note, notice(done)) }
    }

    private fun check() { if (isStopped) throw CancellationException("stopped") }

    private fun done() {
        if (item.optString("dir") == "out") Backup.release(c, item)
        Phone.prefs(c).edit().remove("drop-tid-" + item.optString("id")).apply()
    }

    private fun cancelled(link: Link) {
        done()
        Phone.prefs(c).getString("drop-tid-" + item.optString("id"), null)?.let { runCatching { http(link, "DELETE", "/v1/transfer/$it") } }
        if (item.optString("dir") == "in") runCatching { http(link, "DELETE", "/v1/transfer/${item.optString("id")}") }
    }

    // MARK: to the Mac

    private suspend fun out(link: Link): Result {
        connect(link, 4000)?.use { conn ->
            val r = try { push(conn) } catch (e: CancellationException) { runCatching { conn.send(JSONObject().put("type", "cancel")) }; throw e } catch (e: Exception) { null }
            if (r == "got") { done(); Drop.result(c, note + 1, "Sent to ${link.name}", name); return Result.success() }
            // The Mac said no (cancelled there, or no space): not worth sending through the server instead.
            if (r != null) { done(); Drop.result(c, note + 1, "Couldn't send $name", r); return Result.success() }
        }
        if (!item.optBoolean("relay") || !DropCrypto.relayable(size)) {
            done()
            Drop.result(c, note + 1, "Couldn't send $name", if (item.optBoolean("relay")) "Over 16 GB, so it goes only on the same Wi-Fi as your Mac." else "Your Mac isn't on this Wi-Fi.")
            return Result.success()
        }
        val tid = upload(link)
        LinkSync.post(c, "share.file", "transferId" to tid, "name" to name, "size" to size, *listOfNotNull(item.optString("kind").takeIf { it == "scan" }?.let { "kind" to it }).toTypedArray())
        done()
        Drop.result(c, note + 1, "Sent to ${link.name}", name)
        return Result.success()
    }

    /** The file over the direct link, chunk by chunk: "got" once the Mac has all of it, else why the Mac stopped it; null if it broke off. */
    private fun push(conn: DropConn): String? {
        conn.send(JSONObject().put("type", "file").put("name", name).put("size", size).apply { item.optString("kind").takeIf { it == "scan" }?.let { put("kind", it) } })
        Backup.open(c, item).use { input ->
            val buf = ByteArray(DropCrypto.CHUNK)
            var sent = 0L
            while (sent < size) {
                check()
                val n = input.readNBytes(buf, 0, minOf(DropCrypto.CHUNK.toLong(), size - sent).toInt())
                if (n <= 0) return null // shorter than it said
                // The Mac's Cancel arrives while this sends; it ignores the chunks still on their way until this stops.
                if (conn.pending()) conn.receive().let { if (it.optString("type") == "cancel") return stopped(it) }
                conn.send(JSONObject().put("type", "chunk").put("data", Base64.getEncoder().encodeToString(buf.copyOf(n))))
                sent += n
                shown(sent)
            }
        }
        while (true) conn.receive().let { when (it.optString("type")) { "got" -> return "got"; "cancel" -> return stopped(it) } }
    }

    private fun stopped(m: JSONObject) = m.optString("reason").ifEmpty { "Your Mac stopped it" }

    /** Sealed piece by piece to the home server, carrying on from where it is after a retry. Returns the transfer id. */
    private fun upload(link: Link): String {
        val key = DropCrypto.key(link.key)
        val total = DropCrypto.sealedSize(size)
        val saved = "drop-tid-" + item.optString("id")
        var tid = Phone.prefs(c).getString(saved, null)
        var i = 0L
        if (tid != null) {
            // Where the server is: 409 says how much it has; 404 means it expired, so start over.
            val (code, body) = http(link, "GET", "/v1/transfer/$tid?offset=$total")
            when (code) {
                409 -> i = JSONObject(body).optLong("size") / (DropCrypto.PIECE + DropCrypto.OVERHEAD)
                200 -> i = DropCrypto.pieces(size)
                else -> tid = null
            }
        }
        if (tid == null) {
            val (code, body) = http(link, "POST", "/v1/transfer?size=$total")
            if (code == 507) throw Final("Your home server is full")
            tid = runCatching { JSONObject(body).getString("id") }.getOrNull()?.takeIf { code == 200 && DropCrypto.validTransfer(it) } ?: throw IOException("create $code")
            Phone.prefs(c).edit().putString(saved, tid).apply()
        }
        Backup.open(c, item).use { input ->
            input.skipNBytes(i * DropCrypto.PIECE)
            val buf = ByteArray(DropCrypto.PIECE)
            while (i < DropCrypto.pieces(size)) {
                check()
                val n = DropCrypto.plainLength(i, size)
                if (input.readNBytes(buf, 0, n) != n) throw Final("The file changed while it was sending")
                val (code, _) = http(link, "PUT", "/v1/transfer/$tid?offset=${DropCrypto.sealedOffset(i)}", DropCrypto.seal(buf, i, tid, key, n))
                if (code == 507) throw Final("Your home server is full")
                if (code != 200) throw IOException("put $code") // 409 too: the next try asks where the server is
                i++
                shown(minOf(i * DropCrypto.PIECE, size))
            }
        }
        return tid
    }

    // MARK: from the Mac

    /** An offer: fetch it over the direct link, or ask the Mac to send it through the server. */
    private suspend fun pull(link: Link): Result {
        val offer = item.optString("id")
        val conn = connect(link, 6000) ?: return relayInstead(offer)
        conn.use {
            try {
                it.send(JSONObject().put("type", "get").put("offer", offer))
                val head = it.receive()
                if (head.optString("type") == "gone") return Result.success() // already on its way through the server
                val total = head.optLong("size", -1)
                if (head.optString("type") != "file" || total !in 0..DropCrypto.MAX_SIZE) throw IOException("bad start")
                val uri = Phone.save(c, name, Drop.mime(name)) { out ->
                    var got = 0L
                    while (got < total) {
                        check()
                        val m = it.receive()
                        if (m.optString("type") == "cancel") throw Final(stopped(m))
                        if (m.optString("type") != "chunk") throw IOException("stopped")
                        val d = Base64.getDecoder().decode(m.optString("data"))
                        if (d.isEmpty() || d.size > DropCrypto.CHUNK || got + d.size > total) throw IOException("bad chunk")
                        out.write(d)
                        got += d.size
                        shown(got)
                    }
                }
                it.send(JSONObject().put("type", "got"))
                received(link, uri)
                return Result.success()
            } catch (e: CancellationException) {
                runCatching { it.send(JSONObject().put("type", "cancel")) }
                throw e
            } catch (e: Final) {
                throw e // cancelled on the Mac: not through the server either
            } catch (e: Exception) {
                return relayInstead(offer)
            }
        }
    }

    private fun relayInstead(offer: String): Result {
        LinkSync.post(c, "drop.relay", "offer" to offer)
        return Result.success()
    }

    /** `share.file`: fetched and opened piece by piece into Downloads, then deleted from the server. */
    private fun download(link: Link): Result {
        val tid = item.optString("id")
        val key = DropCrypto.key(link.key)
        val count = DropCrypto.pieces(size)
        val uri = Phone.save(c, name, Drop.mime(name)) { out ->
            var i = 0L
            while (i < count) {
                check()
                val conn = request(link, "GET", "/v1/transfer/$tid?offset=${DropCrypto.sealedOffset(i)}")
                try {
                    when (val code = conn.responseCode) {
                        200 -> Unit
                        404 -> throw Final("It expired on your home server")
                        else -> throw IOException("get $code")
                    }
                    val input = DataInputStream(conn.inputStream)
                    val before = i
                    // The server sends at most 64 MiB per request: take the whole pieces, then ask again from the next.
                    while (i < count) {
                        val blob = ByteArray(DropCrypto.plainLength(i, size) + DropCrypto.OVERHEAD)
                        try { input.readFully(blob) } catch (e: EOFException) { break }
                        out.write(DropCrypto.open(blob, i, tid, key) ?: throw Final("It didn't arrive whole"))
                        i++
                        shown(minOf(i * DropCrypto.PIECE, size))
                    }
                    if (i == before) throw IOException("no progress")
                } finally { conn.disconnect() }
            }
        }
        runCatching { http(link, "DELETE", "/v1/transfer/$tid") }
        received(link, uri)
        return Result.success()
    }

    private fun received(link: Link, uri: Uri) {
        done()
        Drop.result(c, note + 1, name, "From ${link.name} · in Downloads",
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, Drop.mime(name)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    // MARK: connections

    /** This phone's Mac on this Wi-Fi, within `wait` ms; null when it isn't there. */
    private suspend fun connect(link: Link, wait: Long): DropConn? {
        val wifi = DirectLink.wifi(c) ?: return null
        val found = withTimeoutOrNull(wait) { DirectLink.find(c, Direct.serviceName(link.key)) } ?: return null
        for (a in found.first.sortedBy { it !is Inet4Address }) {
            // A VPN such as Tailscale can forbid tying a socket to Wi-Fi; then Android routes it (as the remote does).
            val s = runCatching { wifi.socketFactory.createSocket() }.getOrElse { Socket() }
            try {
                s.connect(InetSocketAddress(a, found.second), 3000)
                val (input, session) = DirectLink.handshake(s, link.key, JSONObject().put("type", "hello").put("role", "drop"))
                s.soTimeout = 30_000
                return DropConn(s, input, session)
            } catch (e: Exception) { runCatching { s.close() } }
        }
        return null
    }

    private fun request(link: Link, method: String, path: String): HttpURLConnection =
        (URL(link.url + path).openConnection() as HttpURLConnection).apply { // https only: Link.parse allows nothing else
            connectTimeout = 30_000
            readTimeout = 60_000
            useCaches = false
            instanceFollowRedirects = false // the token goes to the server and nowhere else
            requestMethod = method
            setRequestProperty("Authorization", "Bearer ${link.token}")
        }

    private fun http(link: Link, method: String, path: String, body: ByteArray? = null): Pair<Int, String> {
        val conn = request(link, method, path)
        try {
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/octet-stream")
                conn.setFixedLengthStreamingMode(body.size)
                conn.outputStream.use { it.write(body) }
            }
            val code = conn.responseCode
            return code to (if (code in 200..299) conn.inputStream else conn.errorStream)?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
        } finally { conn.disconnect() }
    }
}
