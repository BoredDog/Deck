package com.nav.deck

import android.content.Context
import android.graphics.Bitmap
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.max

/** Training-example rules for "Improve page detection". No Android here, so it runs in JVM tests. */
object TrainPlan {
    const val KEEP = 2000

    /**
     * One YOLO-pose label line, as ml/docscan/make_dataset.py writes them: class 0, the corners' box (centre x, y, width,
     * height), then TL TR BR BL as x y visibility. All 0–1 of the picture; visibility 2 (seen).
     */
    fun label(q: Quad, w: Int, h: Int): String {
        val xs = (0..3).map { (q[it * 2] / w).coerceIn(0f, 1f) }
        val ys = (0..3).map { (q[it * 2 + 1] / h).coerceIn(0f, 1f) }
        fun f(v: Float) = "%.6f".format(Locale.ROOT, v)
        val box = listOf((xs.min() + xs.max()) / 2, (ys.min() + ys.max()) / 2, xs.max() - xs.min(), ys.max() - ys.min())
        return "0 " + box.joinToString(" ") { f(it) } + " " + (0..3).joinToString(" ") { "${f(xs[it])} ${f(ys[it])} 2" }
    }

    /** Whether any corner moved more than 1% of the picture's diagonal from where the scanner put it. */
    fun corrected(before: Quad, after: Quad, w: Int, h: Int): Boolean {
        val limit = 0.01f * hypot(w.toFloat(), h.toFloat())
        return (0..3).any { hypot(after[it * 2] - before[it * 2], after[it * 2 + 1] - before[it * 2 + 1]) > limit }
    }

    /** Example ids (ms) to delete so only the newest `keep` stay. */
    fun prune(ids: List<Long>, keep: Int = KEEP) = ids.sortedDescending().drop(keep)
}

/** Opt-in examples for retraining the page finder: filesDir/training/<yyyy-MM-dd>/<ms>.jpg/.txt/.json. Only on this phone. */
object Training {
    private fun root(c: Context) = File(c.filesDir, "training")
    private fun prefs(c: Context) = c.getSharedPreferences("scan", Context.MODE_PRIVATE)

    fun on(c: Context) = prefs(c).getBoolean("learn", false)
    fun setOn(c: Context, on: Boolean) = prefs(c).edit().putBoolean("learn", on).apply()

    private fun examples(c: Context) = root(c).listFiles().orEmpty().flatMap { d -> d.listFiles { f -> f.name.endsWith(".json") }.orEmpty().toList() }

    /** The photo at 640 px on its long edge, the final corners' label, and whether they were corrected. Blocking. */
    fun save(c: Context, photo: Bitmap, model: Quad, final: Quad, score: Float?) {
        val t = System.currentTimeMillis()
        val dir = File(root(c), Instant.ofEpochMilli(t).atZone(ZoneId.systemDefault()).toLocalDate().toString()).apply { mkdirs() }
        val k = 640f / max(photo.width, photo.height)
        val small = if (k >= 1f) photo else Bitmap.createScaledBitmap(photo, (photo.width * k).toInt(), (photo.height * k).toInt(), true)
        try { File(dir, "$t.jpg").outputStream().use { small.compress(Bitmap.CompressFormat.JPEG, 90, it) } } finally { if (small !== photo) small.recycle() }
        File(dir, "$t.txt").writeText(TrainPlan.label(final, photo.width, photo.height) + "\n")
        File(dir, "$t.json").writeText(
            JSONObject().put("corrected", TrainPlan.corrected(model, final, photo.width, photo.height))
                .put("confidence", score?.toDouble() ?: JSONObject.NULL).toString(),
        )
        val all = examples(c)
        val gone = TrainPlan.prune(all.mapNotNull { it.nameWithoutExtension.toLongOrNull() }).toSet()
        all.filter { it.nameWithoutExtension.toLongOrNull() in gone }.forEach { j ->
            for (ext in listOf("jpg", "txt", "json")) File(j.parentFile, "${j.nameWithoutExtension}.$ext").delete()
        }
    }

    /** (examples, corrected). Blocking. */
    fun count(c: Context): Pair<Int, Int> {
        val all = examples(c)
        return all.size to all.count { runCatching { JSONObject(it.readText()).optBoolean("corrected") }.getOrDefault(false) }
    }

    /** Every example into the home server backup queue, under Training/<date>/. Blocking. */
    fun backUp(c: Context): String {
        val files = root(c).listFiles().orEmpty().flatMap { d -> d.listFiles().orEmpty().map { it to "Training/${d.name}/${it.name}" } }
        return if (files.isEmpty()) "Nothing to back up" else Backup.files(c, files)
    }

    fun deleteAll(c: Context) { root(c).deleteRecursively() }
}
