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
import java.io.OutputStream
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

/**
 * A PDF of JPEG pages, each embedded as-is (DCT), so the PDF is about the size of the JPEGs. Android's PdfDocument
 * stores pictures losslessly, which makes a phone-photo PDF many times bigger. Each page is A4 (portrait, or landscape
 * for a wide picture) with the picture fitted and centred. No Android here, so it runs in JVM tests.
 */
object JpegPdf {
    fun write(out: OutputStream, pages: List<File>, size: (File) -> Pair<Int, Int>) {
        var pos = 0L
        val offsets = mutableListOf<Long>()
        fun put(b: ByteArray) { out.write(b); pos += b.size }
        fun put(s: String) = put(s.toByteArray(Charsets.ISO_8859_1))
        fun obj(body: String) { offsets += pos; put("${offsets.size} 0 obj\n$body\nendobj\n") }
        put("%PDF-1.4\n%\u00e2\u00e3\u00cf\u00d3\n")
        obj("<< /Type /Catalog /Pages 2 0 R >>")
        obj("<< /Type /Pages /Kids [${pages.indices.joinToString(" ") { "${3 + it * 3} 0 R" }}] /Count ${pages.size} >>")
        pages.forEachIndexed { i, f ->
            val (w, h) = size(f)
            val (pw, ph) = if (w > h) 842 to 595 else 595 to 842
            val s = minOf(pw.toDouble() / w, ph.toDouble() / h)
            val draw = "q %.2f 0 0 %.2f %.2f %.2f cm /Im Do Q".format(Locale.ROOT, w * s, h * s, (pw - w * s) / 2, (ph - h * s) / 2)
            val n = 3 + i * 3
            obj("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 $pw $ph] /Resources << /XObject << /Im ${n + 2} 0 R >> >> /Contents ${n + 1} 0 R >>")
            obj("<< /Length ${draw.length} >>\nstream\n$draw\nendstream")
            val jpeg = f.readBytes()
            offsets += pos
            put("${n + 2} 0 obj\n<< /Type /XObject /Subtype /Image /Width $w /Height $h /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length ${jpeg.size} >>\nstream\n")
            put(jpeg)
            put("\nendstream\nendobj\n")
        }
        val xref = pos
        put("xref\n0 ${offsets.size + 1}\n0000000000 65535 f \n")
        offsets.forEach { put("%010d 00000 n \n".format(Locale.ROOT, it)) }
        put("trailer\n<< /Size ${offsets.size + 1} /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
    }
}

/** One saved scan: filesDir/scans/<ms>/scan.pdf, page-01.jpg…, text.txt once read, name.txt once renamed. */
class Scan(val id: String, val dir: File, val name: String, val pages: List<File>) {
    val pdf get() = File(dir, "scan.pdf")
    val text get() = File(dir, "text.txt")
}

/** Document scans: Deck's own camera (ScanCamera) or Google Play services' scanner for the pages, Play services' text recognition for the words. All on the phone. */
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
    fun add(c: Context, r: GmsDocumentScanningResult): String = commit(c) { tmp ->
        fun copy(uri: Uri, to: File) = c.contentResolver.openInputStream(uri)!!.use { i -> to.outputStream().use { i.copyTo(it) } }
        r.pages.orEmpty().forEachIndexed { i, p -> copy(p.imageUri, File(tmp, page(i))) }
        copy(r.pdf!!.uri, File(tmp, "scan.pdf"))
    }

    /** Deck's own scanner's pages (JPEGs, in order) as a new scan, with a PDF of them. Blocking. Returns the new scan's id. */
    fun addPages(c: Context, pages: List<File>): String = commit(c) { tmp ->
        pages.forEachIndexed { i, f -> f.copyTo(File(tmp, page(i))) }
        File(tmp, "scan.pdf").outputStream().buffered().use { out ->
            JpegPdf.write(out, pages) { f ->
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(f.path, o)
                o.outWidth to o.outHeight
            }
        }
    }

    private fun page(i: Int) = "page-%02d.jpg".format(Locale.ROOT, i + 1)

    /** Fills a new scan folder, which appears whole or not at all; keeps the newest 50. */
    private fun commit(c: Context, fill: (File) -> Unit): String {
        val root = root(c).apply { mkdirs() }
        root.listFiles { f -> f.name.startsWith(".new-") }?.forEach { it.deleteRecursively() } // left by a crash mid-copy
        var t = System.currentTimeMillis()
        while (File(root, "$t").exists()) t++
        val tmp = File(root, ".new-$t").apply { mkdirs() }
        try {
            fill(tmp)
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
