package com.nav.deck

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.MlKitException
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.documentscanner.GmsDocumentScanner
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import kotlin.math.roundToInt

/** Scan names, folders and limits. No Android here, so it runs in JVM tests. */
object ScanPlan {
    const val KEEP = 50
    const val TOO_BIG = "Too big to send to the Mac — back it up to the home server instead"
    private val nameFmt = DateTimeFormatter.ofPattern("d MMM HH:mm", Locale.ENGLISH)

    /** "Scan 18 Dec 18:42". */
    fun defaultName(t: LocalDateTime) = "Scan ${nameFmt.format(t)}"

    /** Each scan's folder is named by when it was made, in ms. Newest first; anything else in the folder is skipped. */
    fun order(names: List<String>) = names.filter { it.toLongOrNull() != null }.sortedByDescending { it.toLong() }

    /** The folders to delete so only the newest `keep` stay. */
    fun prune(names: List<String>, keep: Int = KEEP) = order(names).drop(keep)

    fun sendProblem(size: Long) = if (Relay.tooBig(size)) TOO_BIG else null

    /** `Scans/2026-12-18/Scan 18 Dec 18:42.pdf` on the home server. */
    fun backupPath(name: String, day: LocalDate, ext: String) = "Scans/$day/${BackupPlan.segment(name + ext)}"

    /** Pages' text, a blank line between pages. */
    fun join(pages: List<String>) = pages.map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n\n")

    fun pages(n: Int) = if (n == 1) "1 page" else "$n pages"
}

/** One saved scan: filesDir/scans/<ms>/scan.pdf, page-01.jpg…, text.txt once read, name.txt once renamed. */
class Scan(val id: String, val dir: File, val name: String, val pages: List<File>) {
    val pdf get() = File(dir, "scan.pdf")
    val text get() = File(dir, "text.txt")
}

/** Document scans: Google Play services' scanner for the pages and PDF, its text recognition for the words. All on the phone. */
object Scans {
    const val NOT_READY = "Google Play services is getting the scanner ready — try again in a moment"
    private const val TEXT_NOT_READY = "Google Play services is getting text reading ready — try again in a moment"

    /** Bumped when scans change, so screens re-read them. */
    var version by mutableIntStateOf(0)
        private set
    /** Scans whose text is being read now. */
    var reading by mutableStateOf(emptySet<String>())
        private set
    /** Why reading a scan's text failed. */
    var readProblem by mutableStateOf(emptyMap<String, String>())
        private set

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val client: GmsDocumentScanner by lazy {
        GmsDocumentScanning.getClient(
            GmsDocumentScannerOptions.Builder()
                .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
                .setGalleryImportAllowed(true)
                .setPageLimit(30)
                .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG, GmsDocumentScannerOptions.RESULT_FORMAT_PDF)
                .build(),
        )
    }

    private fun root(c: Context) = File(c.filesDir, "scans")

    fun list(c: Context): List<Scan> = ScanPlan.order(root(c).list().orEmpty().toList()).mapNotNull { get(c, it) }

    fun get(c: Context, id: String): Scan? {
        val dir = File(root(c), id)
        if (id.toLongOrNull() == null || !File(dir, "scan.pdf").isFile) return null
        val name = File(dir, "name.txt").takeIf { it.isFile }?.readText()?.ifBlank { null }
            ?: ScanPlan.defaultName(LocalDateTime.ofInstant(Instant.ofEpochMilli(id.toLong()), ZoneId.systemDefault()))
        val pages = dir.listFiles { f -> f.name.startsWith("page-") }.orEmpty().sortedBy { it.name }
        return Scan(id, dir, name, pages)
    }

    private fun changed() = main.post { version++ }

    /** Copies the scanner's result in now (its files are temporary), keeps the newest 50. Blocking. Returns the new scan's id. */
    fun add(c: Context, r: GmsDocumentScanningResult): String {
        val root = root(c).apply { mkdirs() }
        root.listFiles { f -> f.name.startsWith(".new-") }?.forEach { it.deleteRecursively() } // left by a crash mid-copy
        var t = System.currentTimeMillis()
        while (File(root, "$t").exists()) t++
        val tmp = File(root, ".new-$t").apply { mkdirs() }
        try {
            fun copy(uri: Uri, to: File) = c.contentResolver.openInputStream(uri)!!.use { i -> to.outputStream().use { i.copyTo(it) } }
            r.pages.orEmpty().forEachIndexed { i, p -> copy(p.imageUri, File(tmp, "page-%02d.jpg".format(Locale.ROOT, i + 1))) }
            copy(r.pdf!!.uri, File(tmp, "scan.pdf"))
            check(tmp.renameTo(File(root, "$t")))
        } catch (e: Exception) { tmp.deleteRecursively(); throw e }
        ScanPlan.prune(root.list().orEmpty().toList()).forEach { File(root, it).deleteRecursively() }
        changed()
        return "$t"
    }

    /** Reads the text of each page, one at a time and downscaled, so it stays quick and cool. Saves text.txt. Call on the main thread. */
    fun read(c: Context, id: String) {
        val s = get(c, id) ?: return
        if (id in reading) return
        reading = reading + id
        readProblem = readProblem - id
        scope.launch {
            val rec = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            val problem = try {
                val texts = s.pages.map { f ->
                    val b = bitmap(f, 2000) ?: return@map ""
                    try { Tasks.await(rec.process(InputImage.fromBitmap(b, 0))).text } finally { b.recycle() }
                }
                s.text.writeText(ScanPlan.join(texts))
                null
            } catch (e: Exception) {
                if ((e.cause as? MlKitException ?: e as? MlKitException)?.errorCode == MlKitException.UNAVAILABLE) TEXT_NOT_READY
                else "Couldn't read the text. Try again."
            } finally { rec.close() }
            main.post {
                reading = reading - id
                if (problem != null) readProblem = readProblem + (id to problem)
                version++
            }
        }
    }

    /** A JPEG decoded with its long edge at most `max` px: a cheap power-of-two step, then one exact scale. */
    fun bitmap(f: File, max: Int): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        val long = maxOf(o.outWidth, o.outHeight)
        if (long <= 0) return null
        var sample = 1
        while (long / (sample * 2) >= max) sample *= 2
        val b = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val scale = max.toFloat() / maxOf(b.width, b.height)
        if (scale >= 1f) return b
        return Bitmap.createScaledBitmap(b, (b.width * scale).roundToInt(), (b.height * scale).roundToInt(), true).also { if (it !== b) b.recycle() }
    }

    fun rename(s: Scan, name: String) {
        File(s.dir, "name.txt").writeText(name.trim().take(100))
        changed()
    }

    fun delete(s: Scan) {
        s.dir.deleteRecursively()
        changed()
    }

    fun copyText(c: Context, s: Scan, text: String): Unit =
        c.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(s.name, text))

    fun share(c: Context, s: Scan): Intent {
        // The display name is what the other app saves it as, rather than "scan.pdf".
        val uri = FileProvider.getUriForFile(c, "${c.packageName}.files", s.pdf, BackupPlan.segment("${s.name}.pdf"))
        val send = Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_TITLE, s.name).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return Intent.createChooser(send, s.name)
    }

    /** The PDF, and the text when there is some, into Downloads. Blocking. */
    fun saveToDownloads(c: Context, s: Scan): String {
        Phone.save(c, BackupPlan.segment("${s.name}.pdf"), "application/pdf") { out -> s.pdf.inputStream().use { it.copyTo(out) } }
        if (s.text.isFile && s.text.length() > 0) Phone.save(c, BackupPlan.segment("${s.name}.txt"), "text/plain") { out -> s.text.inputStream().use { it.copyTo(out) } }
        return "Saved to Downloads"
    }

    /** Through the Mac connection's outbox, like the share sheet's Send to Mac. Blocking. */
    fun sendToMac(c: Context, s: Scan): String {
        ScanPlan.sendProblem(s.pdf.length())?.let { return it }
        val data = Base64.getEncoder().encodeToString(s.pdf.readBytes())
        LinkSync.post(c, "share", "kind" to "file", "name" to BackupPlan.segment("${s.name}.pdf"), "mime" to "application/pdf", "data" to data)
        return "Sending to your Mac"
    }

    /** Into the home server backup queue, under Scans/<day it was scanned>/. Blocking. */
    fun backUp(c: Context, s: Scan): String {
        val day = Instant.ofEpochMilli(s.id.toLong()).atZone(ZoneId.systemDefault()).toLocalDate()
        val files = listOf(s.pdf to ScanPlan.backupPath(s.name, day, ".pdf")) +
            listOfNotNull(s.text.takeIf { it.isFile && it.length() > 0 }?.let { it to ScanPlan.backupPath(s.name, day, ".txt") })
        return Backup.files(c, files)
    }
}
