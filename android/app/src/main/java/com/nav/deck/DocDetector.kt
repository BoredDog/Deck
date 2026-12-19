package com.nav.deck

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.tflite.client.TfLiteInitializationOptions
import com.google.android.gms.tflite.gpu.support.TfLiteGpu
import com.google.android.gms.tflite.java.TfLite
import org.tensorflow.lite.InterpreterApi
import org.tensorflow.lite.InterpreterApi.Options.TfLiteRuntime
import org.tensorflow.lite.gpu.GpuDelegateFactory
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A page's 4 corners, TL TR BR BL, as x0,y0,x1,y1,… in image pixels. Plain floats so the maths runs in JVM tests. */
typealias Quad = FloatArray

/** The model's best guess: score 0–1, corners in upright-frame pixels, and each corner's "inside the frame" 0–1. */
class Detection(val score: Float, val quad: Quad, val vis: FloatArray)

enum class Filter(val label: String) { ORIGINAL("Original"), DOCUMENT("Document"), BW("B&W") }

/** Page-corner maths for Deck's scanner, as docs/docscan.md describes the model. No Android here, so it runs in JVM tests. */
object DocGeom {
    const val SIZE = 320
    const val ROWS = 10
    const val COLS = 18

    class Letterbox(val scale: Float, val padLeft: Int, val padTop: Int)

    /** Long side to 320, centred on grey. The pads round exactly as the training code does. */
    fun letterbox(w: Int, h: Int): Letterbox {
        val scale = SIZE.toFloat() / max(w, h)
        val nw = (w * scale).roundToInt()
        val nh = (h * scale).roundToInt()
        return Letterbox(scale, ((SIZE - nw) / 2f - 0.1f).roundToInt(), ((SIZE - nh) / 2f - 0.1f).roundToInt())
    }

    /** The highest-scoring of the [1, 10, 18] rows, mapped back through the letterbox and put in TL TR BR BL order. */
    fun decode(out: FloatArray, lb: Letterbox): Detection? {
        val best = (0 until out.size / COLS).maxByOrNull { out[it * COLS + 4] } ?: return null
        val o = best * COLS
        val q = FloatArray(8) { i -> (out[o + 6 + (i / 2) * 3 + i % 2] - if (i % 2 == 0) lb.padLeft else lb.padTop) / lb.scale }
        val vis = FloatArray(4) { out[o + 8 + it * 3] }
        val order = order(q)
        return Detection(out[o + 4], FloatArray(8) { q[order[it / 2] * 2 + it % 2] }, FloatArray(4) { vis[order[it]] })
    }

    /** Which input corner is TL, TR, BR, BL: clockwise on screen around the centre, starting at the smallest x + y. */
    fun order(q: Quad): IntArray {
        val cx = (q[0] + q[2] + q[4] + q[6]) / 4
        val cy = (q[1] + q[3] + q[5] + q[7]) / 4
        val cw = (0..3).sortedBy { atan2(q[it * 2 + 1] - cy, q[it * 2] - cx) }
        val s = cw.indices.minBy { q[cw[it] * 2] + q[cw[it] * 2 + 1] }
        return IntArray(4) { cw[(s + it) % 4] }
    }

    fun ordered(q: Quad): Quad = order(q).let { o -> FloatArray(8) { q[o[it / 2] * 2 + it % 2] } }

    fun area(q: Quad): Float {
        var a = 0f
        for (i in 0..3) { val j = (i + 1) % 4; a += q[i * 2] * q[j * 2 + 1] - q[j * 2] * q[i * 2 + 1] }
        return abs(a) / 2
    }

    /** A real page: convex (so not self-intersecting) and at least `minFrac` of the frame. */
    fun valid(q: Quad, w: Int, h: Int, minFrac: Float = 0.15f): Boolean {
        var sign = 0
        for (i in 0..3) {
            val a = i * 2; val b = (i + 1) % 4 * 2; val c = (i + 2) % 4 * 2
            val cross = (q[b] - q[a]) * (q[c + 1] - q[b + 1]) - (q[b + 1] - q[a + 1]) * (q[c] - q[b])
            val s = if (cross > 0) 1 else if (cross < 0) -1 else return false
            if (sign != 0 && s != sign) return false
            sign = s
        }
        return area(q) >= minFrac * w * h
    }

    /** `q` turned by whichever of its 4 cyclic shifts lies closest to `prev`, so a TL/TR swap near 45° doesn't spin the outline. */
    fun match(prev: Quad, q: Quad): Quad = (0..3).map { s -> FloatArray(8) { q[((it / 2 + s) % 4) * 2 + it % 2] } }
        .minBy { c -> (0..3).sumOf { hypot(c[it * 2] - prev[it * 2], c[it * 2 + 1] - prev[it * 2 + 1]).toDouble() } }

    /** The flat page's size: the longer of each pair of opposite edges, long edge capped at `cap`. */
    fun targetSize(q: Quad, cap: Int = 3000): Pair<Int, Int> {
        fun d(a: Int, b: Int) = hypot(q[a * 2] - q[b * 2], q[a * 2 + 1] - q[b * 2 + 1])
        val w = max(d(0, 1), d(3, 2))
        val h = max(d(0, 3), d(1, 2))
        val s = min(1f, cap / max(w, h))
        return max(1, (w * s).roundToInt()) to max(1, (h * s).roundToInt())
    }

    /** A rectangle 8% in from each edge, for when no page was found. */
    fun inset(w: Int, h: Int) = floatArrayOf(0.08f * w, 0.08f * h, 0.92f * w, 0.08f * h, 0.92f * w, 0.92f * h, 0.08f * w, 0.92f * h)
}

enum class Seen { NONE, CUT_OFF, MOVING, STEADY }

/**
 * Smooths the corners across frames and decides when the page is steady enough to capture by itself.
 * Steady = no corner moved more than `stillFrac` of the frame diagonal for `stillMs`. Up to `dropFrames` frames
 * without the page change nothing; after `lostMs` without it the page is gone. A corner within `edgeFrac` of the frame's
 * edge means cut off (the model's own visibility outputs aren't trusted for that).
 */
class CornerTracker(
    private val show: Float = DocDetector.MIN_SCORE, private val hide: Float = DocDetector.MIN_SCORE - 0.1f, private val alpha: Float = 0.35f,
    private val snapFrac: Float = 0.04f, private val stillFrac: Float = 0.015f, private val stillMs: Long = 500, private val lostMs: Long = 500,
    private val dropFrames: Int = 2, private val rearmFrac: Float = 0.15f, private val edgeFrac: Float = 0.02f,
) {
    var quad: Quad? = null
        private set
    var state = Seen.NONE
        private set
    /** 0–1: how far through the steady wait the page is, for the shutter's ring. */
    var progress = 0f
        private set
    /** True until a capture; then again once the page has moved well away or left view, so one page isn't captured twice. */
    var armed = true
        private set
    private var last = 0L
    private var misses = 0
    private var missSince = -1L
    private var anchor: Quad? = null
    private var steadySince = 0L
    private var taken: Quad? = null

    private fun far(a: Quad, b: Quad) = (0..3).maxOf { hypot(a[it * 2] - b[it * 2], a[it * 2 + 1] - b[it * 2 + 1]) }

    fun update(d: Detection?, w: Int, h: Int, now: Long): Seen {
        if (d == null || d.score < (if (quad != null) hide else show) || !DocGeom.valid(d.quad, w, h)) {
            if (missSince < 0) missSince = now
            if (++misses <= dropFrames) return state
            // Past the allowed gap the wait starts over, but the outline stays until it has been gone for lostMs.
            anchor = null; progress = 0f
            if (now - missSince >= lostMs) { quad = null; state = Seen.NONE; armed = true; taken = null }
            else if (state != Seen.NONE) state = Seen.MOVING
            return state
        }
        misses = 0; missSince = -1
        val diag = hypot(w.toFloat(), h.toFloat())
        val prev = quad
        val q: Quad
        if (prev == null || now - last > lostMs) { q = d.quad.copyOf(); quad = q; anchor = null }
        else {
            q = prev
            val m = DocGeom.match(prev, d.quad)
            // A big jump is a new position, not noise: follow it at once.
            val k = if (far(prev, m) > snapFrac * diag) 1f else alpha
            for (i in 0..7) q[i] += k * (m[i] - q[i])
        }
        last = now
        taken?.let { if (far(q, it) > rearmFrac * diag) { armed = true; taken = null } }
        val a = anchor
        if (a == null || far(q, a) > stillFrac * diag) { anchor = q.copyOf(); steadySince = now }
        val cut = (0..3).any { q[it * 2] < edgeFrac * w || q[it * 2] > (1 - edgeFrac) * w || q[it * 2 + 1] < edgeFrac * h || q[it * 2 + 1] > (1 - edgeFrac) * h }
        val held = now - steadySince
        progress = if (cut) 0f else (held.toFloat() / stillMs).coerceIn(0f, 1f)
        state = when {
            cut -> Seen.CUT_OFF
            held >= stillMs -> Seen.STEADY
            else -> Seen.MOVING
        }
        return state
    }

    fun captured() { armed = false; taken = quad?.copyOf() }
}

/** "Document" and "B&W": divide out a heavily blurred copy of the page (shadows, uneven light), then levels. No Android here. */
object DocFilter {
    /** The paper's colour from a small copy of the page: brightest nearby (drops the ink), then smoothed. */
    fun background(px: IntArray, w: Int, h: Int): IntArray {
        var a = px
        repeat(2) { a = pass(a, w, h, max = true) }
        repeat(2) { a = pass(a, w, h, max = false) }
        return a
    }

    /** One 3×3 pass per channel: the maximum, or the mean. */
    private fun pass(src: IntArray, w: Int, h: Int, max: Boolean): IntArray = IntArray(w * h) { i ->
        val x = i % w; val y = i / w
        var r = 0; var g = 0; var b = 0; var n = 0
        for (dy in -1..1) for (dx in -1..1) {
            val xx = x + dx; val yy = y + dy
            if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue
            val p = src[yy * w + xx]
            val pr = p shr 16 and 255; val pg = p shr 8 and 255; val pb = p and 255
            if (max) { r = max(r, pr); g = max(g, pg); b = max(b, pb) } else { r += pr; g += pg; b += pb }
            n++
        }
        if (max) rgb(r, g, b) else rgb(r / n, g / n, b / n)
    }

    /** In place: each pixel divided by the background (sampled smoothly from the small `bg`), then levels or a threshold. */
    fun apply(px: IntArray, w: Int, h: Int, bg: IntArray, bw: Int, bh: Int, blackWhite: Boolean) {
        val x0 = IntArray(w); val x1 = IntArray(w); val fx = FloatArray(w)
        for (x in 0 until w) {
            val f = ((x + 0.5f) * bw / w - 0.5f).coerceIn(0f, bw - 1f)
            x0[x] = f.toInt(); x1[x] = min(x0[x] + 1, bw - 1); fx[x] = f - x0[x]
        }
        for (y in 0 until h) {
            val f = ((y + 0.5f) * bh / h - 0.5f).coerceIn(0f, bh - 1f)
            val r0 = f.toInt() * bw; val r1 = min(f.toInt() + 1, bh - 1) * bw; val fy = f - f.toInt()
            for (x in 0 until w) {
                val a = bg[r0 + x0[x]]; val b = bg[r0 + x1[x]]; val c = bg[r1 + x0[x]]; val d = bg[r1 + x1[x]]
                fun ch(s: Int): Float {
                    val top = (a shr s and 255) + fx[x] * ((b shr s and 255) - (a shr s and 255))
                    val bot = (c shr s and 255) + fx[x] * ((d shr s and 255) - (c shr s and 255))
                    return max(1f, top + fy * (bot - top))
                }
                val p = px[y * w + x]
                val r = (p shr 16 and 255) / ch(16); val g = (p shr 8 and 255) / ch(8); val bl = (p and 255) / ch(0)
                px[y * w + x] = if (blackWhite) { if (0.299f * r + 0.587f * g + 0.114f * bl < 0.8f) rgb(0, 0, 0) else rgb(255, 255, 255) }
                else rgb(level(r), level(g), level(bl))
            }
        }
    }

    // Paper (ratio near 1) goes white, ink (well under half the paper) black.
    private fun level(r: Float) = (((r - 0.3f) / 0.6f).coerceIn(0f, 1f) * 255).roundToInt()
    private fun rgb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}

/**
 * The page-corner model (assets/doc_corners.tflite) on LiteRT from Google Play services: the GPU delegate when the
 * phone has one, else 4 CPU threads with XNNPACK. Not thread-safe on its own, so `detect` is synchronized.
 */
class DocDetector private constructor(private val interp: InterpreterApi, val gpu: Boolean) : AutoCloseable {
    private val n = DocGeom.SIZE * DocGeom.SIZE
    private val input = ByteBuffer.allocateDirect(n * 3 * 4).order(ByteOrder.nativeOrder())
    private val output = ByteBuffer.allocateDirect(DocGeom.ROWS * DocGeom.COLS * 4).order(ByteOrder.nativeOrder())
    private val out = FloatArray(DocGeom.ROWS * DocGeom.COLS)
    private val box = Bitmap.createBitmap(DocGeom.SIZE, DocGeom.SIZE, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(box)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val px = IntArray(n)
    private val m = Matrix()

    /** `b` turned upright by `rotation` degrees, then the model. Corners come back in upright `b` pixels. */
    @Synchronized
    fun detect(b: Bitmap, rotation: Int): Detection? {
        if (closed) return null
        val w = if (rotation % 180 == 0) b.width else b.height
        val h = if (rotation % 180 == 0) b.height else b.width
        val lb = DocGeom.letterbox(w, h)
        m.setTranslate(-b.width / 2f, -b.height / 2f)
        m.postRotate(rotation.toFloat())
        m.postTranslate(w / 2f, h / 2f)
        m.postScale(lb.scale, lb.scale)
        m.postTranslate(lb.padLeft.toFloat(), lb.padTop.toFloat())
        canvas.drawColor(android.graphics.Color.rgb(114, 114, 114))
        canvas.drawBitmap(b, m, paint)
        box.getPixels(px, 0, DocGeom.SIZE, 0, 0, DocGeom.SIZE, DocGeom.SIZE)
        // NCHW: all red, then all green, then all blue, 0–1.
        val f = input.asFloatBuffer()
        for (i in 0 until n) {
            val p = px[i]
            f.put(i, (p shr 16 and 255) / 255f); f.put(n + i, (p shr 8 and 255) / 255f); f.put(2 * n + i, (p and 255) / 255f)
        }
        output.rewind()
        interp.run(input, output)
        output.rewind()
        output.asFloatBuffer().get(out)
        return DocGeom.decode(out, lb)
    }

    private var closed = false

    /** Waits for a detection in flight, so the interpreter is never closed under it. */
    @Synchronized
    override fun close() { if (!closed) { closed = true; interp.close(); box.recycle() } }

    companion object {
        /** The model file. A new model is a drop-in replacement as long as its input and output match docs/docscan.md. */
        const val MODEL = "doc_corners.tflite"
        // The v2 model's recommended confidence threshold; smoothing and the steadiness rule stop the flicker.
        const val MIN_SCORE = 0.4f

        /** Blocking: call off the main thread. Throws when Play services' LiteRT isn't ready yet. */
        fun open(c: Context): DocDetector {
            val gpu = runCatching { Tasks.await(TfLiteGpu.isGpuDelegateAvailable(c)) }.getOrDefault(false)
            Tasks.await(TfLite.initialize(c, TfLiteInitializationOptions.builder().setEnableGpuDelegateSupport(gpu).build()))
            val model = c.assets.openFd(MODEL).use { fd ->
                FileInputStream(fd.fileDescriptor).use { it.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength) }
            }
            if (gpu) runCatching {
                val o = InterpreterApi.Options().setRuntime(TfLiteRuntime.FROM_SYSTEM_ONLY).addDelegateFactory(GpuDelegateFactory())
                return DocDetector(InterpreterApi.create(model, o), true)
            }
            val o = InterpreterApi.Options().setRuntime(TfLiteRuntime.FROM_SYSTEM_ONLY).setNumThreads(4).setUseXNNPACK(true)
            return DocDetector(InterpreterApi.create(model, o), false)
        }
    }
}
