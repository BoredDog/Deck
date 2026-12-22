package com.nav.deck

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.coroutines.cancellation.CancellationException

/** Plain-file backups to the home server: things you share, and (opt-in) your photos and videos (docs/sync.md). */
object Backup {
    private const val SHARE_WORK = "backup-share"
    private const val PHOTO_WORK = "backup-photos"
    private const val NOW_WORK = "backup-photos-now"
    private const val CHANNEL = "backup"
    const val SHARE_ID = 21
    const val PHOTO_ID = 22
    private const val RESULT_ID = 23

    /** While the photo job runs: how far it has got. Null otherwise. */
    var live by mutableStateOf<Tally?>(null)
        private set
    /** Why the last photo run stopped; null when it worked. */
    var problem by mutableStateOf<String?>(null)
        private set

    private val main = Handler(Looper.getMainLooper())
    private val queueLock = Any()
    /** The periodic and the "Back up now" job never upload at once. */
    private val photosBusy = AtomicBoolean(false)

    private fun prefs(c: Context) = Phone.prefs(c)
    private fun granted(c: Context, p: String) = c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    /** Fixed the first time, so renaming the phone doesn't start a second folder on the server. */
    private fun device(c: Context): String = prefs(c).getString("backupDevice", null) ?: BackupPlan.device(
        Settings.Global.getString(c.contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL,
    ).also { prefs(c).edit().putString("backupDevice", it).apply() }

    fun uploader(c: Context): Uploader? = LinkSync.link(c)?.let { Uploader(it.url, it.token, device(c)) }

    private fun problemText(r: Reply) = when (r) {
        Reply.Full -> BackupPlan.FULL
        Reply.Relink -> BackupPlan.RELINK
        Reply.NotSetUp -> BackupPlan.NOT_SET_UP
        else -> BackupPlan.UNREACHABLE
    }

    // MARK: notifications

    private fun nm(c: Context) = c.getSystemService(NotificationManager::class.java).also {
        it.createNotificationChannel(NotificationChannel(CHANNEL, "Backups to home server", NotificationManager.IMPORTANCE_LOW))
    }

    private fun notification(c: Context, title: String, text: String?, ongoing: Boolean): Notification {
        val open = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java).setAction(MainActivity.SHOW_MAC), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_tab_mac).setContentTitle(title).setContentText(text)
            .setOngoing(ongoing).setOnlyAlertOnce(true).setAutoCancel(!ongoing).setContentIntent(open).build()
    }

    fun foreground(c: Context, id: Int, text: String): ForegroundInfo {
        nm(c) // the channel
        return ForegroundInfo(id, notification(c, "Backing up to home server", text, true), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    private fun result(c: Context, title: String, text: String?) = runCatching { nm(c).notify(RESULT_ID, notification(c, title, text, false)) }

    private fun progress(i: Int, n: Int, left: Long) = "Backing up $i of $n · ${BackupPlan.bytes(left)} left"

    // MARK: shared files

    private fun queueFile(c: Context) = File(c.filesDir, "backup-queue.json")
    // Not the cache: Android may clear that while a share still waits to go.
    internal fun store(c: Context) = File(c.filesDir, "backup-queue").apply { mkdirs() }

    private class TooBig : Exception()

    /** Waiting shares, oldest first: `{"id","path","name","size","mtime"}` plus `"uri"` (a kept permission) or `"file"` (a copy in `store`). */
    fun queue(c: Context): List<JSONObject> = synchronized(queueLock) {
        runCatching { JSONArray(queueFile(c).readText()).let { a -> List(a.length()) { a.getJSONObject(it) } } }.getOrDefault(emptyList())
    }

    private fun saveQueue(c: Context, items: List<JSONObject>) {
        val tmp = File(c.filesDir, "backup-queue.json.tmp")
        tmp.writeText(JSONArray(items).toString())
        tmp.renameTo(queueFile(c))
    }

    private fun done(c: Context, item: JSONObject) = synchronized(queueLock) {
        saveQueue(c, queue(c).filter { it.getString("id") != item.getString("id") })
        release(c, item)
    }

    /** Lets go of what `keep` held for a share: its copy, or its kept read permission. Deck Drop uses it too. */
    internal fun release(c: Context, item: JSONObject) {
        item.optString("file").ifEmpty { null }?.let { File(store(c), it).delete() }
        // Android allows only so many kept permissions per app.
        item.optString("uri").ifEmpty { null }?.let { runCatching { c.contentResolver.releasePersistableUriPermission(Uri.parse(it), Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
    }

    /** From the share sheet. Blocking (it may copy files). Returns what to tell the user. */
    fun share(c: Context, i: Intent): String {
        if (LinkSync.link(c) == null) return "Link your Mac in Deck first"
        val uris = if (i.action == Intent.ACTION_SEND_MULTIPLE) i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
                   else listOfNotNull(i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        val day = LocalDate.now()
        var tooBig = 0
        val items = uris.mapNotNull { u -> runCatching { keep(c, u, day) }.onFailure { if (it is TooBig) tooBig++ }.getOrNull() }.toMutableList()
        val text = i.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        if (uris.isEmpty() && !text.isNullOrBlank()) {
            val f = File(store(c), UUID.randomUUID().toString()).apply { writeText(text) }
            val name = "Text ${DateTimeFormatter.ofPattern("HH.mm.ss").format(LocalTime.now())}.txt"
            items += JSONObject().put("id", f.name).put("file", f.name).put("name", name).put("size", f.length())
                .put("path", BackupPlan.sharedPath(name, day)).put("mtime", System.currentTimeMillis())
        }
        if (items.isEmpty()) return if (uris.isEmpty()) "Nothing to back up" else if (tooBig > 0) BackupPlan.TOO_BIG else "Couldn't read that"
        enqueue(c, items)
        val why = if (tooBig > 0) "back up (max 20 GB each)" else "read"
        return if (items.size < uris.size) "Couldn't $why ${uris.size - items.size} of them; backing up the rest" else "Backing up to home server"
    }

    /** Deck's own files (scans), each to its server path. Copied into the queue, so deleting the original meanwhile is fine. Blocking. */
    fun files(c: Context, files: List<Pair<File, String>>): String {
        if (LinkSync.link(c) == null) return "Link your Mac in Deck first"
        val items = files.map { (f, path) ->
            val id = UUID.randomUUID().toString()
            f.copyTo(File(store(c), id))
            JSONObject().put("id", id).put("file", id).put("name", path.substringAfterLast('/')).put("size", f.length())
                .put("path", path).put("mtime", f.lastModified())
        }
        enqueue(c, items)
        return "Backing up to home server"
    }

    private fun enqueue(c: Context, items: List<JSONObject>) {
        synchronized(queueLock) { saveQueue(c, queue(c) + items) }
        WorkManager.getInstance(c).enqueueUniqueWork(
            SHARE_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, // a run in progress finishes first; the next picks these up
            OneTimeWorkRequestBuilder<ShareWorker>().setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED)).build(),
        )
    }

    /** Keeps read access to a shared file when the app that shared it allows that; otherwise copies it, as the access ends with this screen. */
    internal fun keep(c: Context, uri: Uri, day: LocalDate): JSONObject {
        val cr = c.contentResolver
        var name = uri.lastPathSegment ?: "file"
        var size = -1L
        cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst()) { name = it.getString(0) ?: name; if (!it.isNull(1)) size = it.getLong(1) }
        }
        if (size > BackupPlan.MAX_FILE) throw TooBig()
        // shortcut: the server gets the time you shared it as the file's date, not the original's.
        val j = JSONObject().put("id", UUID.randomUUID().toString()).put("name", name)
            .put("path", BackupPlan.sharedPath(name, day)).put("mtime", System.currentTimeMillis())
        if (size >= 0 && runCatching { cr.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }.isSuccess) {
            return j.put("uri", uri.toString()).put("size", size)
        }
        val f = File(store(c), j.getString("id"))
        try {
            cr.openInputStream(uri)!!.use { input ->
                f.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var n = 0L
                    while (true) {
                        val r = input.read(buf)
                        if (r < 0) break
                        n += r
                        if (n > BackupPlan.MAX_FILE) throw TooBig() // size unknown up front
                        out.write(buf, 0, r)
                    }
                }
            }
        } catch (e: Exception) { f.delete(); throw e }
        return j.put("file", f.name).put("size", f.length())
    }

    internal fun open(c: Context, item: JSONObject): InputStream {
        item.optString("uri").ifEmpty { null }?.let { return c.contentResolver.openInputStream(Uri.parse(it))!! }
        return File(store(c), item.getString("file")).inputStream()
    }

    /** Uploads the share queue, oldest first. Any network; a foreground notification shows progress. */
    class ShareWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
        override suspend fun doWork(): Result {
            val c = applicationContext
            val up = uploader(c) ?: return Result.success()
            var done = 0
            val failed = mutableListOf<String>()
            while (!isStopped) {
                val q = queue(c)
                val item = q.firstOrNull() ?: break
                var left = q.sumOf { it.optLong("size") }
                val size = item.optLong("size")
                // In the foreground when Android allows it; otherwise WorkManager's 10 min, and the next run resumes.
                runCatching { setForeground(foreground(c, SHARE_ID, progress(done + 1, done + q.size, left))) }
                val r = try {
                    withContext(Dispatchers.IO) {
                        up.upload(item.getString("path"), size, item.optLong("mtime"), { open(c, item) }, { isStopped }) { sent ->
                            runCatching { nm(c).notify(SHARE_ID, notification(c, "Backing up to home server", progress(done + 1, done + q.size, left - sent), true)) }
                        }
                    }
                } catch (e: CancellationException) { throw e } catch (e: Unreadable) { Reply.Bad } catch (e: Exception) { Reply.Retry }
                // Stopped mid-file: whatever went wrong, the share stays queued for the next run.
                if (isStopped && r != Reply.Done) return Result.retry()
                when (r) {
                    Reply.Done -> { done++; done(c, item) }
                    Reply.Bad -> { failed += item.optString("name"); done(c, item) }
                    Reply.Full, Reply.Relink, Reply.NotSetUp -> { result(c, "Backup stopped", problemText(r)); return Result.failure() }
                    else -> return Result.retry() // network: WorkManager tries again with backoff
                }
            }
            if (isStopped) return Result.retry()
            when {
                failed.isNotEmpty() -> result(c, "Couldn't back up ${failed.size} ${if (failed.size == 1) "file" else "files"}", "${failed.joinToString()}: the file couldn't be read.")
                done > 0 -> result(c, "Backed up to home server", "$done ${if (done == 1) "file" else "files"}")
            }
            return Result.success()
        }
    }

    // MARK: photos

    private val readMedia = listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
    val photoPermissions = arrayOf(
        Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO,
        Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED, Manifest.permission.ACCESS_MEDIA_LOCATION,
    )

    fun photosOn(c: Context) = prefs(c).getBoolean("photosOn", false)
    fun allPhotos(c: Context) = readMedia.all { granted(c, it) }
    /** Android 14+'s "Select photos": Deck sees only the ones you picked. */
    fun somePhotos(c: Context) = !allPhotos(c) && granted(c, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
    fun canSee(c: Context) = allPhotos(c) || somePhotos(c)

    fun setPhotos(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean("photosOn", on).apply()
        val wm = WorkManager.getInstance(c)
        if (!on) { wm.cancelUniqueWork(PHOTO_WORK); wm.cancelUniqueWork(NOW_WORK); return }
        if (!canSee(c)) return
        wm.enqueueUniquePeriodicWork(
            PHOTO_WORK, ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<PhotoWorker>(6, TimeUnit.HOURS)
                .setConstraints(Constraints(requiredNetworkType = NetworkType.UNMETERED, requiresCharging = true)).build(),
        )
    }

    /** "Back up now": any connection, mobile data included, plugged in or not (the automatic one waits for Wi-Fi and charging). False when offline. */
    fun now(c: Context): Boolean {
        WorkManager.getInstance(c).enqueueUniqueWork(
            NOW_WORK, ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<PhotoWorker>().setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED)).build(),
        )
        val cm = c.getSystemService(ConnectivityManager::class.java)
        return cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    private fun checkpoint(c: Context) = prefs(c).let { Checkpoint(it.getLong("photoAdded", -1), it.getBoolean("photoVideo", false), it.getLong("photoId", -1)) }
    private fun save(c: Context, cp: Checkpoint) =
        prefs(c).edit().putLong("photoAdded", cp.added).putBoolean("photoVideo", cp.video).putLong("photoId", cp.id).apply()

    // In "Select photos" mode a photo picked later can be older than the checkpoint, so each one backed up is remembered instead.
    private fun key(m: MediaItem) = "${if (m.video) "v" else "i"}${m.id}"
    private fun picked(c: Context): Set<String> = prefs(c).getStringSet("photoPicked", null).orEmpty()
    private fun mark(c: Context, m: MediaItem) {
        if (somePhotos(c)) prefs(c).edit().putStringSet("photoPicked", picked(c) + key(m)).apply() else save(c, Checkpoint(m.added, m.video, m.id))
    }

    /** Whether a photo is already backed up. */
    private fun isDone(c: Context): (MediaItem) -> Boolean = if (somePhotos(c)) picked(c).let { p -> { m -> key(m) in p } } else checkpoint(c)::covers

    /** Every photo and video Deck can see on the phone and SD card, oldest first, minus skipped albums. One query per collection. */
    fun scan(c: Context): List<MediaItem> = skipped(c).let { skip -> BackupPlan.order(everything(c).filter { it.album !in skip }) }

    private fun everything(c: Context): List<MediaItem> {
        val cols = arrayOf(
            MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_ADDED, MediaStore.MediaColumns.DATE_TAKEN,
            MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.BUCKET_ID, MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
        )
        fun read(uri: Uri, video: Boolean) = c.contentResolver.query(uri, cols, null, null, null)?.use { cur ->
            buildList {
                while (cur.moveToNext()) {
                    val id = cur.getLong(0)
                    add(MediaItem(id, video, cur.getLong(1), cur.getLong(2), cur.getLong(3), cur.getLong(4), cur.getString(5) ?: "$id",
                        cur.getString(6) ?: "", cur.getString(7) ?: "Other"))
                }
            }
        }.orEmpty()
        return read(media(false), false) + read(media(true), true)
    }

    // shortcut: an album un-skipped later only backs up photos newer than the checkpoint; resetting it would re-check every file on the server.
    fun skipped(c: Context): Set<String> = prefs(c).getStringSet("backupSkip", null).orEmpty()
    fun setSkipped(c: Context, album: String, skip: Boolean) =
        prefs(c).edit().putStringSet("backupSkip", if (skip) skipped(c) + album else skipped(c) - album).apply()

    /** The phone's albums, biggest first: id, name and how many photos and videos are in it. */
    fun albums(c: Context): List<Triple<String, String, Int>> =
        everything(c).groupBy { it.album }.map { (id, items) -> Triple(id, items.first().albumName, items.size) }.sortedByDescending { it.third }

    private fun media(video: Boolean) =
        if (video) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL) else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)

    /** The original bytes, location included, when Android allows it. */
    private fun open(c: Context, m: MediaItem): InputStream {
        val uri = ContentUris.withAppendedId(media(m.video), m.id)
        val original = if (granted(c, Manifest.permission.ACCESS_MEDIA_LOCATION)) MediaStore.setRequireOriginal(uri) else uri
        return c.contentResolver.openInputStream(original)!!
    }

    fun tally(c: Context) = BackupPlan.tally(scan(c), isDone(c))

    private fun show(t: Tally?, p: String? = problem) = main.post { live = t; problem = p }

    /** Blocking. Replaces the last run's problem with what the server says now (the screen calls it each time it opens). */
    fun recheck(c: Context) {
        val up = uploader(c) ?: return
        val r = try { up.check() } catch (e: Exception) { Reply.Retry }
        main.post { if (live == null) problem = if (r == Reply.Done) null else problemText(r) }
    }

    /** Uploads new photos and videos, oldest first, from the checkpoint on. Stops cleanly when Android stops it; the next run resumes. */
    class PhotoWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
        override suspend fun doWork(): Result {
            val c = applicationContext
            if (!photosOn(c) || !canSee(c)) return Result.success()
            val up = uploader(c) ?: return Result.success()
            if (!photosBusy.compareAndSet(false, true)) return Result.success()
            try {
                val all = withContext(Dispatchers.IO) { scan(c) }
                val isDone = isDone(c)
                val todo = all.filterNot(isDone)
                var t = BackupPlan.tally(all, isDone)
                if (todo.isEmpty()) { show(null, null); return Result.success() }
                val zone = ZoneId.systemDefault()
                for ((i, m) in todo.withIndex()) {
                    if (isStopped) break // dataSync time limit, or Wi-Fi/charging gone
                    show(t)
                    runCatching { setForeground(foreground(c, PHOTO_ID, progress(i + 1, todo.size, t.left))) }
                    val r = try {
                        withContext(Dispatchers.IO) { up.upload(BackupPlan.photoPath(m, zone), m.size, m.modified * 1000, { open(c, m) }, { isStopped }) }
                    } catch (e: CancellationException) { throw e } catch (e: Unreadable) { Reply.Bad } catch (e: Exception) { Reply.Retry }
                    if (isStopped && r != Reply.Done) break // the checkpoint stays before this one
                    when (r) {
                        // shortcut: a photo that can't be read (deleted meanwhile) is skipped for good rather than blocking the rest.
                        Reply.Done, Reply.Bad -> {
                            mark(c, m)
                            t = t.copy(done = t.done + 1, left = t.left - m.size)
                        }
                        Reply.Full, Reply.Relink, Reply.NotSetUp -> { show(null, problemText(r)); return Result.failure() }
                        else -> {
                            show(null, BackupPlan.UNREACHABLE)
                            return Result.retry()
                        }
                    }
                }
                show(null, null)
                return Result.success()
            } finally {
                photosBusy.set(false)
                main.post { live = null }
            }
        }
    }
}

/** "Back up to home server" in the share sheet: queues the files, says so briefly, and is gone. */
class BackupShareActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val i = intent
        // Finishes only after copying: a shared file's read access ends with this screen.
        thread {
            val said = runCatching { Backup.share(this, i) }.getOrDefault("Couldn't read that")
            runOnUiThread { Toast.makeText(applicationContext, said, Toast.LENGTH_SHORT).show(); finish() }
        }
    }
}
