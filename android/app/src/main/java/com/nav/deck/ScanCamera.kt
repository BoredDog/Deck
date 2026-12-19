package com.nav.deck

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.awaitCancellation
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import android.view.HapticFeedbackConstants
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Pages taken but not yet saved as a scan: cacheDir/scan-pages/page-NN.jpg. They survive a rotation; a new scan clears them. */
object ScanPages {
    fun dir(c: Context) = File(c.cacheDir, "scan-pages")
    fun list(c: Context) = dir(c).listFiles { f -> f.name.endsWith(".jpg") }.orEmpty().sortedBy { it.name }
    fun clear(c: Context) { dir(c).deleteRecursively() }
}

/** A photo waiting for its corners to be checked. `quad` is in photo pixels; `display` is a smaller copy to draw; `score` is the model's, if it found the page. */
private class Shot(val photo: Bitmap, val quad: Quad, val display: ImageBitmap, val score: Float?)

/** The scanner's picture work. Everything here is slow: call it on Dispatchers.Default. */
private object ScanImage {
    /** Photos are kept at most this long on their long edge; pages come out at most 3000. */
    const val MAX = 4000

    /** Turned upright and scaled to fit MAX, in one step. Recycles `b` when it makes a new one. */
    fun upright(b: Bitmap, rotation: Int): Bitmap {
        val s = min(1f, MAX.toFloat() / max(b.width, b.height))
        if (rotation == 0 && s == 1f) return b
        val m = Matrix().apply { postRotate(rotation.toFloat()); postScale(s, s) }
        return Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true).also { if (it !== b) b.recycle() }
    }

    /** A picked photo, turned upright by its EXIF, at most MAX on its long edge (a power-of-two step down). */
    fun decode(c: Context, uri: Uri): Bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(c.contentResolver, uri)) { d, info, _ ->
        d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        var s = 1
        while (max(info.size.width, info.size.height) / s > MAX) s *= 2
        d.setTargetSampleSize(s)
    }

    /** The model run once more on the full photo; else the live outline scaled up; else a rectangle inset from the edges. */
    fun shot(det: DocDetector?, photo: Bitmap, live: Quad?): Shot {
        val w = photo.width; val h = photo.height
        val found = det?.detect(photo, 0)?.takeIf { it.score >= DocDetector.MIN_SCORE && DocGeom.valid(it.quad, w, h) }
        val long = max(w, h)
        val display = if (long <= 2000) photo else Bitmap.createScaledBitmap(photo, w * 2000 / long, h * 2000 / long, true)
        return Shot(photo, found?.quad ?: live ?: DocGeom.inset(w, h), display.asImageBitmap(), found?.score)
    }

    /** Cuts the page out flat, applies the filter, saves it as JPEG 85. Frees the photo. */
    fun page(s: Shot, q: Quad, f: Filter, to: File) {
        val (w, h) = DocGeom.targetSize(q)
        val flat = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            val m = Matrix().apply { setPolyToPoly(q, 0, floatArrayOf(0f, 0f, w.toFloat(), 0f, w.toFloat(), h.toFloat(), 0f, h.toFloat()), 0, 4) }
            Canvas(flat).drawBitmap(s.photo, m, Paint(Paint.FILTER_BITMAP_FLAG))
            s.photo.recycle()
            filter(flat, f)
            to.parentFile?.mkdirs()
            to.outputStream().use { flat.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        } finally { flat.recycle(); s.photo.recycle() }
    }

    private fun filter(b: Bitmap, f: Filter) {
        if (f == Filter.ORIGINAL) return
        // Halving with filtering averages 2×2 each time, so the small copy is a clean blur, not a sample.
        var small = b
        while (max(small.width, small.height) > 192) {
            val next = Bitmap.createScaledBitmap(small, max(1, small.width / 2), max(1, small.height / 2), true)
            if (small !== b) small.recycle()
            small = next
        }
        val sw = small.width; val sh = small.height
        val sp = IntArray(sw * sh).also { small.getPixels(it, 0, sw, 0, 0, sw, sh) }
        if (small !== b) small.recycle()
        val bg = DocFilter.background(sp, sw, sh)
        val px = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
        DocFilter.apply(px, b.width, b.height, bg, sw, sh, f == Filter.BW)
        b.setPixels(px, 0, b.width, 0, 0, b.width, b.height)
    }
}

private val main = Handler(Looper.getMainLooper())

/**
 * Deck's own scanner, full screen over the app: the camera finds the page's corners as you aim, captures by itself once
 * the page holds still (or on the shutter), lets you fix the corners, then flattens and cleans each page. Done saves the
 * pages as one scan and gives its id.
 */
@Composable
fun ScanCamera(close: () -> Unit, done: (String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var detector by remember { mutableStateOf<DocDetector?>(null) }
    // null while LiteRT loads; false if it can't (then you place the corners yourself).
    var ready by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(Unit) {
        val d = withContext(Dispatchers.Default) { runCatching { DocDetector.open(ctx) }.getOrNull() }
        detector = d
        ready = d != null
        try { awaitCancellation() } finally { d?.close() }
    }
    val tracker = remember { CornerTracker() }
    var pages by remember { mutableStateOf(ScanPages.list(ctx)) }
    var shot by remember { mutableStateOf<Shot?>(null) }
    var filter by rememberSaveable { mutableStateOf(Filter.DOCUMENT) }
    var auto by rememberSaveable { mutableStateOf(true) }
    var flash by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf<String?>(null) }
    var said by remember { mutableStateOf<String?>(null) }
    var leaving by remember { mutableStateOf(false) }

    fun took(r: Result<Shot>) {
        busy = null
        r.onSuccess { shot = it; leaving = false }.onFailure { said = "Couldn't take the photo. Try again." }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            busy = "Opening…"
            scope.launch { took(withContext(Dispatchers.Default) { runCatching { ScanImage.shot(detector, ScanImage.decode(ctx, uri), null) } }) }
        }
    }
    fun retake() { shot?.photo?.recycle(); shot = null }
    fun back() = when {
        busy != null -> Unit
        shot != null -> retake()
        pages.isNotEmpty() && !leaving -> leaving = true
        else -> { ScanPages.clear(ctx); close() }
    }
    fun keep(s: Shot, q: Quad) {
        busy = "Saving page…"
        val to = File(ScanPages.dir(ctx), "page-%02d.jpg".format(Locale.ROOT, pages.size + 1))
        val f = filter
        scope.launch {
            val ok = withContext(Dispatchers.Default) {
                val final = DocGeom.ordered(q)
                // "Improve page detection": before the photo is freed. A failed example never costs the page.
                if (Training.on(ctx)) runCatching { Training.save(ctx, s.photo, s.quad, final, s.score) }
                runCatching { ScanImage.page(s, final, f, to) }.isSuccess
            }
            busy = null
            shot = null
            if (ok) pages = ScanPages.list(ctx) else { to.delete(); said = "Couldn't save that page. Try again." }
        }
    }
    fun finish() {
        busy = "Saving scan…"
        scope.launch {
            val id = withContext(Dispatchers.IO) { runCatching { Scans.addPages(ctx, pages) }.getOrNull() }
            busy = null
            if (id == null) said = "Couldn't save the scan. Try again."
            else { ScanPages.clear(ctx); Scans.read(ctx, id); done(id) }
        }
    }

    // A dialog window can report no navigation-bar inset (OxygenOS, 3-button nav), so take the activity's.
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    Dialog(::back, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false, dismissOnClickOutside = false)) {
      androidx.compose.runtime.CompositionLocalProvider(LocalNavBottom provides navBottom) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            val s = shot
            if (s == null) Camera(
                detector, ready, tracker, auto, flash, pages.size, busy,
                said ?: if (leaving) "Press back again to throw away ${ScanPlan.pages(pages.size).lowercase()}" else null,
                onAuto = { auto = !auto }, onFlash = { flash = !flash }, onClose = ::back, onPick = {
                    said = null
                    picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                },
                onBusy = { busy = it; said = null }, onShot = ::took, onDone = ::finish,
            )
            else Adjust(s, filter, { filter = it }, busy, ::retake) { keep(s, it) }
        }
      }
    }
}

/** The activity's navigation-bar height, for content inside the camera dialog. */
private val LocalNavBottom = androidx.compose.runtime.staticCompositionLocalOf { 0.dp }

private val dark = Palette(true)

@Composable
private fun Camera(
    detector: DocDetector?, ready: Boolean?, tracker: CornerTracker, auto: Boolean, flash: Boolean, pages: Int,
    busy: String?, said: String?, onAuto: () -> Unit, onFlash: () -> Unit, onClose: () -> Unit, onPick: () -> Unit,
    onBusy: (String?) -> Unit, onShot: (Result<Shot>) -> Unit, onDone: () -> Unit,
) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var quad by remember { mutableStateOf<Quad?>(null) }
    var frame by remember { mutableStateOf(IntSize(3, 4)) }
    var seen by remember { mutableStateOf(Seen.NONE) }
    var progress by remember { mutableFloatStateOf(0f) }
    val view = LocalView.current
    val controller = remember {
        LifecycleCameraController(ctx).apply {
            setEnabledUseCases(CameraController.IMAGE_CAPTURE or CameraController.IMAGE_ANALYSIS)
            // All 4:3, so the preview, the analysis frames and the photo see the same picture.
            val r43 = AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
            previewResolutionSelector = ResolutionSelector.Builder().setAspectRatioStrategy(r43).build()
            imageCaptureResolutionSelector = ResolutionSelector.Builder().setAspectRatioStrategy(r43).build()
            imageAnalysisResolutionSelector = ResolutionSelector.Builder().setAspectRatioStrategy(r43)
                .setResolutionStrategy(ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)).build()
            imageAnalysisBackpressureStrategy = ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST
            imageAnalysisOutputImageFormat = ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888
        }
    }
    controller.imageCaptureFlashMode = if (flash) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF
    val det by rememberUpdatedState(detector)
    val autoNow by rememberUpdatedState(auto)
    val busyNow by rememberUpdatedState(busy)

    fun capture() {
        if (busyNow != null) return
        view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        onBusy("Capturing…")
        tracker.captured()
        val live = quad?.copyOf()
        val f = frame
        controller.takePicture(Dispatchers.Default.asExecutor(), object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val r = runCatching {
                    val photo = image.use { ScanImage.upright(it.toBitmap(), it.imageInfo.rotationDegrees) }
                    val sx = photo.width.toFloat() / f.width; val sy = photo.height.toFloat() / f.height
                    ScanImage.shot(det, photo, live?.let { q -> FloatArray(8) { q[it] * if (it % 2 == 0) sx else sy } })
                }
                main.post { onShot(r) }
            }
            override fun onError(e: ImageCaptureException) { main.post { onShot(Result.failure(e)) } }
        })
    }

    // Only while this screen shows: the camera and the model stop when it closes, on the adjust screen and when Deck leaves
    // the screen (the controller follows the lifecycle).
    DisposableEffect(owner) {
        val exec = Executors.newSingleThreadExecutor()
        controller.setImageAnalysisAnalyzer(exec) { img ->
            val t0 = SystemClock.uptimeMillis()
            val r = img.imageInfo.rotationDegrees
            val w = if (r % 180 == 0) img.width else img.height
            val h = if (r % 180 == 0) img.height else img.width
            val d = img.use { i -> det?.let { m -> i.toBitmap().let { b -> m.detect(b, r).also { b.recycle() } } } }
            val s = tracker.update(d, w, h, t0)
            val q = tracker.quad?.copyOf()
            val fire = s == Seen.STEADY && tracker.armed
            val p = if (tracker.armed) tracker.progress else 0f
            main.post {
                quad = q; frame = IntSize(w, h); seen = s; progress = p
                if (fire && autoNow) capture()
            }
            // At most ~9 looks a second; the camera drops the frames in between, so the phone stays cool.
            SystemClock.sleep(max(0L, 110 - (SystemClock.uptimeMillis() - t0)))
        }
        controller.bindToLifecycle(owner)
        onDispose { controller.clearImageAnalysisAnalyzer(); controller.unbind(); exec.shutdown() }
    }

    val tint = dark.tint
    val status = busy ?: said ?: when {
        ready == null -> "Getting ready…"
        ready == false -> "Tap the shutter, then place the corners"
        seen == Seen.NONE -> "Looking for a page…"
        seen == Seen.CUT_OFF -> "Move back, the page is cut off"
        seen == Seen.MOVING -> "Hold still"
        !auto -> "Ready, tap the shutter"
        !tracker.armed -> "Show the next page"
        else -> "Capturing…"
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().statusBarsPadding(), verticalAlignment = Alignment.CenterVertically) {
            TextButton("Cancel", Color.White, onClose)
            Spacer(Modifier.weight(1f))
            TextButton(if (flash) "Flash on" else "Flash off", if (flash) tint else Color.White, onFlash)
            TextButton("Auto", if (auto) tint else dark.tabOff, onAuto)
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            AndroidView({ PreviewView(it).apply { scaleType = PreviewView.ScaleType.FIT_CENTER; this.controller = controller } }, Modifier.fillMaxSize())
            Canvas(Modifier.fillMaxSize()) {
                val q = quad ?: return@Canvas
                val s = min(size.width / frame.width, size.height / frame.height)
                val ox = (size.width - frame.width * s) / 2; val oy = (size.height - frame.height * s) / 2
                val p = Path().apply {
                    moveTo(ox + q[0] * s, oy + q[1] * s)
                    for (i in 1..3) lineTo(ox + q[i * 2] * s, oy + q[i * 2 + 1] * s)
                    close()
                }
                drawPath(p, tint.copy(alpha = 0.12f))
                drawPath(p, tint, style = Stroke(2.dp.toPx(), join = StrokeJoin.Round))
                for (i in 0..3) drawCircle(tint, 5.dp.toPx(), Offset(ox + q[i * 2] * s, oy + q[i * 2 + 1] * s))
            }
            Row(
                Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp)
                    .background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(16.dp)).padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // The live dot: auto-capture is watching for a page.
                if (busy == null && auto && ready == true && tracker.armed) Dot(dark.live, 6.dp)
                Txt(status.uppercase(), F.label.copy(fontSize = 12.sp, lineHeight = 16.sp), Modifier.padding(start = 8.dp), Color.White, maxLines = 2)
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(bottom = LocalNavBottom.current).height(120.dp).padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) { TextButton("Photos", Color.White, onPick.takeIf { busy == null }) }
            Box(Modifier.size(88.dp), contentAlignment = Alignment.Center) {
                // Fills as the page holds still; auto-capture fires when it is full.
                if (auto && progress > 0f) Canvas(Modifier.fillMaxSize()) {
                    drawArc(tint, -90f, 360f * progress, false, style = Stroke(4.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round))
                }
                Box(
                    Modifier.size(76.dp).border(4.dp, Color.White, CircleShape).padding(8.dp)
                        .background(if (busy == null) Color.White else dark.tabOff, CircleShape)
                        .tap(if (busy == null) ::capture else null, Role.Button, dim = true, label = "Take photo"),
                )
            }
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                TextButton(if (pages == 0) "Done" else "Done ($pages)", if (pages > 0) tint else dark.tabOff, onDone.takeIf { pages > 0 && busy == null })
            }
        }
    }
}

/** Drag the 4 corners (a zoomed loupe shows what's under your finger), pick a filter, then keep or retake. */
@Composable
private fun Adjust(s: Shot, filter: Filter, onFilter: (Filter) -> Unit, busy: String?, retake: () -> Unit, keep: (Quad) -> Unit) {
    val q = remember(s) { mutableStateListOf(*s.quad.toTypedArray()) }
    var drag by remember { mutableIntStateOf(-1) }
    val tint = dark.tint
    val pw = s.photo.width.toFloat()
    val ph = s.photo.height.toFloat()

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().statusBarsPadding(), verticalAlignment = Alignment.CenterVertically) {
            TextButton("Retake", Color.White, retake.takeIf { busy == null })
            Txt((busy ?: "Drag the corners").uppercase(), F.label.copy(fontSize = 12.sp, lineHeight = 16.sp), Modifier.weight(1f), Color.White, maxLines = 1, align = androidx.compose.ui.text.style.TextAlign.Center)
            TextButton("Keep", tint, { keep(q.toFloatArray()) }.takeIf { busy == null })
        }
        Canvas(
            Modifier.weight(1f).fillMaxWidth().padding(24.dp).pointerInput(s) {
                fun scale() = min(size.width / pw, size.height / ph)
                detectDragGestures(
                    onDragStart = { at ->
                        val k = scale(); val ox = (size.width - pw * k) / 2; val oy = (size.height - ph * k) / 2
                        val near = (0..3).minBy { hypot(ox + q[it * 2] * k - at.x, oy + q[it * 2 + 1] * k - at.y) }
                        drag = if (hypot(ox + q[near * 2] * k - at.x, oy + q[near * 2 + 1] * k - at.y) < 48.dp.toPx()) near else -1
                    },
                    onDragEnd = { drag = -1 }, onDragCancel = { drag = -1 },
                ) { change, delta ->
                    if (drag < 0) return@detectDragGestures
                    change.consume()
                    val k = scale()
                    q[drag * 2] = (q[drag * 2] + delta.x / k).coerceIn(0f, pw)
                    q[drag * 2 + 1] = (q[drag * 2 + 1] + delta.y / k).coerceIn(0f, ph)
                }
            },
        ) {
            val k = min(size.width / pw, size.height / ph)
            val ox = (size.width - pw * k) / 2; val oy = (size.height - ph * k) / 2
            fun at(i: Int) = Offset(ox + q[i * 2] * k, oy + q[i * 2 + 1] * k)
            drawImage(s.display, dstOffset = IntOffset(ox.roundToInt(), oy.roundToInt()), dstSize = IntSize((pw * k).roundToInt(), (ph * k).roundToInt()))
            val p = Path().apply { moveTo(at(0).x, at(0).y); for (i in 1..3) lineTo(at(i).x, at(i).y); close() }
            drawPath(p, tint.copy(alpha = 0.12f))
            drawPath(p, tint, style = Stroke(2.dp.toPx(), join = StrokeJoin.Round))
            for (i in 0..3) {
                drawCircle(Color.Black, 11.dp.toPx(), at(i))
                drawCircle(tint, 8.dp.toPx(), at(i))
            }
            if (drag >= 0) {
                // Loupe: 3× the screen's view of the photo, above the finger (below it near the top), with a cross on the corner.
                val r = 56.dp.toPx()
                val c = at(drag).let { Offset(it.x.coerceIn(r, size.width - r), if (it.y - 2.2f * r >= r) it.y - 2.2f * r else it.y + 2.2f * r) }
                val d = s.display.width / pw
                val half = (r / (k * 3) * d).roundToInt().coerceAtMost(min(s.display.width, s.display.height) / 2)
                val cx = q[drag * 2] * d; val cy = q[drag * 2 + 1] * d
                val sx = (cx.roundToInt() - half).coerceIn(0, s.display.width - 2 * half)
                val sy = (cy.roundToInt() - half).coerceIn(0, s.display.height - 2 * half)
                val circle = Path().apply { addOval(androidx.compose.ui.geometry.Rect(c, r)) }
                clipPath(circle) {
                    drawRect(Color.Black, c - Offset(r, r), androidx.compose.ui.geometry.Size(2 * r, 2 * r))
                    drawImage(s.display, IntOffset(sx, sy), IntSize(2 * half, 2 * half), IntOffset((c.x - r).roundToInt(), (c.y - r).roundToInt()), IntSize((2 * r).roundToInt(), (2 * r).roundToInt()))
                }
                // Where the corner falls inside the loupe (off-centre near the photo's edge).
                val z = r / half
                val mark = Offset(c.x - r + (cx - sx) * z, c.y - r + (cy - sy) * z)
                drawLine(tint, mark - Offset(10.dp.toPx(), 0f), mark + Offset(10.dp.toPx(), 0f), 2.dp.toPx())
                drawLine(tint, mark - Offset(0f, 10.dp.toPx()), mark + Offset(0f, 10.dp.toPx()), 2.dp.toPx())
                drawCircle(Color.White, r, c, style = Stroke(2.dp.toPx()))
            }
        }
        Box(Modifier.padding(bottom = LocalNavBottom.current).padding(bottom = 16.dp)) { Segmented(Filter.entries, filter, { it.label }, onFilter) }
    }
}
