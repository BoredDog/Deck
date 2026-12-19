package com.nav.deck

import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/** One photo or video from MediaStore. `added` and `modified` are Unix seconds, `taken` is ms (0 when unknown). */
data class MediaItem(
    val id: Long, val video: Boolean, val added: Long, val taken: Long, val modified: Long, val size: Long, val name: String,
    val album: String = "", val albumName: String = "",
)

/**
 * The last photo fully backed up. Photos go oldest first by DATE_ADDED, then images before videos (their _IDs are separate
 * sequences), then _ID, so everything up to here is done.
 */
data class Checkpoint(val added: Long = -1, val video: Boolean = false, val id: Long = -1) {
    fun covers(m: MediaItem) = m.added < added || (m.added == added && (m.video < video || (m.video == video && m.id <= id)))
}

/** How far the photo backup has got: items done of total, and bytes still to go. */
data class Tally(val done: Int, val total: Int, val left: Long)

/** What a backup reply means for the uploader. */
sealed interface Reply {
    /** Send from this offset. */
    data class At(val size: Long) : Reply
    data object Done : Reply
    /** A different file already has this name: try " (2)". */
    data object Exists : Reply
    /** 507: stop everything. */
    data object Full : Reply
    /** 401: the server token is wrong. */
    data object Relink : Reply
    /** 503: the server has no backup folder (set up before backups existed). */
    data object NotSetUp : Reply
    /** 400 or the file can't be read: skip this one. */
    data object Bad : Reply
    /** Anything else: try again later. */
    data object Retry : Reply
}

/** A file that couldn't be read (gone, or shorter than it said), as opposed to a network error. */
class Unreadable(cause: Throwable? = null) : Exception(cause)

/** Backups to the home server (docs/sync.md "Backups to the home server"): names and replies. No Android here, so it runs in JVM tests. */
object BackupPlan {
    const val CHUNK = 4L shl 20 // half the server's 8 MiB body cap, like the Mac
    const val FULL = "Home server is almost full"
    const val RELINK = "Your home server rejected this phone. Link again from Deck on your Mac."
    const val UNREACHABLE = "Can't reach your home server"
    const val NOT_SET_UP = "Backups aren't turned on on your home server"
    /** The server's limit for one file. */
    const val MAX_FILE = 20L shl 30
    const val TOO_BIG = "Too big to back up (max 20 GB)"

    private val illegal = Regex("[/\\\\\\u0000-\\u001f\\u007f]")

    /**
     * A safe file name, for the server (one path segment) and for files saved on the phone: no / \ or control characters,
     * no leading dot, at most 200 characters and 250 UTF-8 bytes (the filesystem's limit with ".part"), extension kept,
     * and not ending in ".part" (the server's temp files).
     */
    fun segment(name: String): String {
        val s = name.replace(illegal, "_").trim().trimStart('.').trim().ifEmpty { "file" }
        return fit(if (s.endsWith(".part")) s.dropLast(5) + "_part" else s)
    }

    /** `<device>`: 1–40 ASCII letters, digits, space, _ - or ., not starting with a dot. "Zoë's Nord 4" → "Zoes Nord 4". */
    fun device(name: String): String = Normalizer.normalize(name, Normalizer.Form.NFD).replace(Regex("[^A-Za-z0-9 _.-]"), "")
        .trim().trimStart('.', ' ').take(40).trim().ifEmpty { "Phone" }

    private fun ext(name: String): String {
        val e = name.substringAfterLast('.', "")
        return if (e.isNotEmpty() && e.length <= 10 && e.length < name.length - 1) ".$e" else ""
    }

    // Cuts the stem, never the extension, and never half a surrogate pair.
    private fun fit(name: String, suffix: String = ""): String {
        val e = suffix + ext(name)
        var stem = name.dropLast(e.length - suffix.length)
        while (stem.length + e.length > 200 || (stem + e).toByteArray().size > 250) stem = stem.dropLast(1).trimEnd { it.isHighSurrogate() }
        return stem + e
    }

    /** The n-th name to try for `path`: "a/IMG.jpg", then "a/IMG (2).jpg", "a/IMG (3).jpg"… */
    fun numbered(path: String, n: Int): String {
        if (n <= 1) return path
        val dir = path.substringBeforeLast('/', "")
        val name = fit(path.substringAfterLast('/'), " ($n)")
        return if (dir.isEmpty()) name else "$dir/$name"
    }

    fun photoPath(m: MediaItem, zone: ZoneId): String {
        val t = Instant.ofEpochMilli(if (m.taken > 0) m.taken else m.added * 1000).atZone(zone)
        return "Photos/%04d/%02d/%s".format(Locale.ROOT, t.year, t.monthValue, segment(m.name))
    }

    fun sharedPath(name: String, day: LocalDate) = "Shared/$day/${segment(name)}"

    /** Oldest first by DATE_ADDED, then images before videos, then _ID: the order the checkpoint assumes. */
    fun order(items: List<MediaItem>) = items.sortedWith(compareBy({ it.added }, { it.video }, { it.id }))

    fun tally(items: List<MediaItem>, done: (MediaItem) -> Boolean): Tally {
        val (done, todo) = items.partition(done)
        return Tally(done.size, items.size, todo.sumOf { it.size })
    }

    /** "340 MB", "12.3 GB" (decimal units, like Android's Files app). */
    fun bytes(n: Long): String = when {
        n >= 1_000_000_000 -> String.format(Locale.ROOT, "%.1f GB", n / 1e9)
        n >= 1_000_000 -> "${n / 1_000_000} MB"
        else -> "${maxOf(1, (n + 999) / 1000)} KB"
    }

    /** A `GET …/status` reply, for a file of `total` bytes. */
    fun status(code: Int, body: String, total: Long): Reply {
        if (code != 200) return reply(code, body)
        val j = runCatching { JSONObject(body) }.getOrNull() ?: return Reply.Retry
        val size = j.optLong("size", 0)
        return when (j.optString("state")) {
            // Same size may still be another file: send the first chunk and let the server compare size and mtime.
            "done" -> if (size == total) Reply.At(0) else Reply.Exists
            // shortcut: a partial upload of the same name is assumed to be ours unless it's already bigger; the server keeps no checksum.
            "partial" -> if (size < total) Reply.At(size) else Reply.Exists
            else -> Reply.At(0)
        }
    }

    /** A `PUT …/file` reply. */
    fun reply(code: Int, body: String): Reply {
        val j = runCatching { JSONObject(body) }.getOrNull()
        val size = j?.optLong("size", -1) ?: -1
        return when (code) {
            200 -> if (j?.optString("state") == "done") Reply.Done else if (size >= 0) Reply.At(size) else Reply.Retry
            409 -> if (j?.optBoolean("exists") == true) Reply.Exists else if (size >= 0) Reply.At(size) else Reply.Retry
            507 -> Reply.Full
            401 -> Reply.Relink
            503 -> Reply.NotSetUp
            400, 413 -> Reply.Bad
            else -> Reply.Retry
        }
    }
}

/** Chunked, resumable upload of one file. Blocking; java.net only, so it runs in JVM tests. `base` is the link's https URL. */
class Uploader(private val base: String, private val token: String, private val device: String) {
    /**
     * Uploads `size` bytes from `open()` to `path`, or to the first free " (n)" name. Returns Done or what stopped it.
     * Throws IOException on network errors and Unreadable when the file can't be read.
     */
    fun upload(path: String, size: Long, mtime: Long, open: () -> InputStream, stopped: () -> Boolean = { false }, sent: (Long) -> Unit = {}): Reply {
        // shortcut: the server takes no empty bodies, so empty files count as backed up without being sent.
        if (size <= 0) return Reply.Done
        for (n in 1..99) {
            val p = BackupPlan.numbered(path, n)
            val (code, body) = request("GET", "status", p, "")
            var r = BackupPlan.status(code, body, size)
            var input: InputStream? = null
            var pos = 0L
            try {
                while (r is Reply.At) {
                    if (stopped()) return Reply.Retry
                    val at = r.size
                    if (at >= size) { r = Reply.Exists; break } // someone else's bigger upload
                    if (input == null || at < pos) {
                        input?.close()
                        input = try { open() } catch (e: Exception) { throw Unreadable(e) }
                        pos = 0
                    }
                    skip(input, at - pos)
                    val len = minOf(BackupPlan.CHUNK, size - at)
                    val (c, b) = request("PUT", "file", p, "&offset=$at&total=$size&mtime=${maxOf(0, mtime)}", input, len)
                    pos = at + len
                    r = BackupPlan.reply(c, b)
                    if (r is Reply.At || r == Reply.Done) sent(if (r is Reply.At) r.size else size)
                }
            } finally { runCatching { input?.close() } }
            if (r != Reply.Exists) return r
        }
        return Reply.Bad
    }

    private fun skip(input: InputStream, n: Long) {
        var left = n
        while (left > 0) {
            val s = try { input.skip(left) } catch (e: IOException) { throw Unreadable(e) }
            if (s > 0) left -= s
            else if (read(input, ByteArray(1), 1) < 0) throw Unreadable() else left--
        }
    }

    private fun read(input: InputStream, buf: ByteArray, n: Int) = try { input.read(buf, 0, n) } catch (e: IOException) { throw Unreadable(e) }

    private fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8).replace("+", "%20")

    /** Asks about a name that's never uploaded, so nothing is stored: Done when backups work, else what's wrong. Throws when unreachable. */
    fun check(): Reply = request("GET", "status", "check", "").let { (code, body) -> if (code == 200) Reply.Done else BackupPlan.reply(code, body) }

    private fun request(method: String, what: String, path: String, query: String, body: InputStream? = null, len: Long = 0): Pair<Int, String> {
        val conn = URL("$base/v1/backup/$what?device=${enc(device)}&path=${enc(path)}$query").openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 60_000
            conn.readTimeout = 60_000
            conn.useCaches = false
            conn.instanceFollowRedirects = false // the token goes to the server and nowhere else
            conn.requestMethod = method
            conn.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/octet-stream")
                conn.setFixedLengthStreamingMode(len) // streams the chunk; nothing is buffered in memory
                conn.outputStream.use { out ->
                    val buf = ByteArray(64 * 1024)
                    var left = len
                    while (left > 0) {
                        val r = read(body, buf, minOf(buf.size.toLong(), left).toInt())
                        if (r < 0) throw Unreadable() // the file got shorter than it said
                        out.write(buf, 0, r)
                        left -= r
                    }
                }
            }
            val code = conn.responseCode
            return code to (if (code in 200..299) conn.inputStream else conn.errorStream)?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
        } finally { conn.disconnect() }
    }
}
