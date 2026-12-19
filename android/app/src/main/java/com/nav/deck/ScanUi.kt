package com.nav.deck

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Scan tab: the scanner button and recent scans; "scan:<id>" pushes a scan's page, "training" Improve page detection. */
@Composable
fun ScanTab(resumes: Int, page: String?, push: (String) -> Unit, back: () -> Unit) {
    if (page != null && page.startsWith("scan:")) return ScanPage(page.removePrefix("scan:"), back)
    if (page == "training") return TrainingPage(back)
    val ctx = LocalContext.current
    fun camOk() = ctx.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    var camera by rememberSaveable { mutableStateOf(false) }
    // Explain first: the camera section shows before Android asks.
    var explain by remember { mutableStateOf(false) }
    var asked by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        asked = true
        if (ok) { explain = false; ScanPages.clear(ctx); camera = true }
    }
    LaunchedEffect(resumes) { if (explain && camOk()) explain = false }
    fun scan() {
        if (camOk()) { ScanPages.clear(ctx); camera = true } else explain = true
    }
    if (camera) ScanCamera({ camera = false }) { id -> camera = false; push("scan:$id") }
    val scope = rememberCoroutineScope()
    var problem by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scans by produceState(emptyList<Scan>(), Scans.version, resumes) { value = withContext(Dispatchers.IO) { Scans.list(ctx) } }
    val scanner = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        val result = if (r.resultCode == Activity.RESULT_OK) GmsDocumentScanningResult.fromActivityResultIntent(r.data) else null
        if (result != null) {
            saving = true
            scope.launch {
                val id = withContext(Dispatchers.IO) { runCatching { Scans.add(ctx, result) }.getOrNull() }
                saving = false
                if (id == null) problem = "Couldn't save the scan. Try again." else { Scans.read(ctx, id); push("scan:$id") }
            }
        }
    }
    fun start() {
        problem = null
        // shortcut: every failure gets the "getting ready" line; on a phone with Play services that is nearly always the first-run download.
        Scans.client.getStartScanIntent(ctx as Activity)
            .addOnSuccessListener { scanner.launch(IntentSenderRequest.Builder(it).build()) }
            .addOnFailureListener { problem = Scans.NOT_READY }
    }

    TabScreen("Scan", "Documents to PDF, with their text") {
        FilledButton(if (saving) "Saving…" else "Scan document", enabled = !saving, onClick = ::scan)
        if (explain) Section(
            "Camera",
            if (!asked) "Deck's scanner uses the camera to find the page's edges, on this phone. Your photos go nowhere else."
            else "Android didn't give access. Turn on Camera in Deck's settings.",
        ) {
            if (!asked) ActionRow("Allow camera") { ask.launch(Manifest.permission.CAMERA) }
            else ActionRow("Open Deck's settings") {
                ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null)))
            }
        }
        Section {
            ActionRow("Use Google's scanner", enabled = !saving, onClick = ::start)
            ChevronRow("Improve page detection", if (Training.on(ctx)) "On" else "Off") { push("training") }
        }
        problem?.let { Txt(it, F.foot, Modifier.padding(start = 32.dp, end = 32.dp, top = 7.dp), C.warn) }
        Section("Recent", "Scans stay on this phone. Deck keeps the last ${ScanPlan.KEEP}.") {
            if (scans.isEmpty()) EmptyRow("No scans yet.")
            for (s in scans) ListRow(
                s.name, subtitle = ScanPlan.pages(s.pages.size), value = BackupPlan.bytes(s.pdf.length()),
                chevron = true, onClick = { push("scan:${s.id}") },
            )
        }
    }
}

@Composable
private fun ScanPage(id: String, back: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val version = Scans.version
    val s = remember(version) { Scans.get(ctx, id) }
    val text by produceState<String?>(null, version) { value = withContext(Dispatchers.IO) { s?.text?.takeIf { it.isFile }?.readText() } }
    val thumbs by produceState(emptyList<ImageBitmap>(), id) {
        value = withContext(Dispatchers.IO) { s?.pages.orEmpty().mapNotNull { Scans.bitmap(it, 480)?.asImageBitmap() } }
    }
    val linked = remember(LinkSync.version) { LinkSync.link(ctx) != null }
    var name by remember(s?.name) { mutableStateOf(s?.name.orEmpty()) }
    var said by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf(false) }
    LaunchedEffect(said) { if (said != null) { delay(2500); said = null } }
    LaunchedEffect(deleting) { if (deleting) { delay(3000); deleting = false } }

    PushedScreen(s?.name ?: "Scan", back) {
        if (s == null) { Section { GreyRow("This scan isn't here any more.") }; return@PushedScreen }
        fun act(work: () -> String) { scope.launch { said = withContext(Dispatchers.IO) { runCatching(work).getOrElse { "Couldn't do that. Try again." } } } }
        fun rename() { if (name.isNotBlank() && name.trim() != s.name) Scans.rename(s, name) }

        Row(Modifier.horizontalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            thumbs.forEachIndexed { i, b -> Image(b, "Page ${i + 1}", Modifier.height(160.dp).clip(RoundedCornerShape(6.dp))) }
        }
        Section("Name", "${ScanPlan.pages(s.pages.size)} · ${BackupPlan.bytes(s.pdf.length())}") {
            FieldRow(name, { name = it }, "Name", onDone = ::rename, action = "Rename",
                actionColor = if (name.isNotBlank() && name.trim() != s.name) C.tint else null)
        }
        val problem = Scans.readProblem[id]
        Section("Text", problem, C.warn) {
            val t = text
            when {
                id in Scans.reading -> GreyRow("Reading text…")
                t == null -> ActionRow(if (problem != null) "Read text again" else "Read text") { Scans.read(ctx, id) }
                t.isEmpty() -> GreyRow("No text found.")
                // A long scan's text is shown in part; Copy text takes all of it.
                else -> ListRow(if (t.length > 5000) t.take(5000) + "…" else t, titleStyle = F.sub, titleLines = Int.MAX_VALUE)
            }
        }
        Section(footer = said) {
            ActionRow("Copy text", enabled = !text.isNullOrEmpty()) { text?.let { Scans.copyText(ctx, s, it) } }
            ActionRow("Share PDF") { ctx.startActivity(Scans.share(ctx, s)) }
            ActionRow("Save to Downloads") { act { Scans.saveToDownloads(ctx, s) } }
            if (linked) ActionRow("Send to Mac") { act { Scans.sendToMac(ctx, s) } }
            ActionRow("Back up to home server") { act { Scans.backUp(ctx, s) } }
        }
        Section {
            ActionRow(if (deleting) "Tap again to delete" else "Delete", C.red) {
                if (!deleting) deleting = true else { Scans.delete(s); back() }
            }
        }
    }
}

/** "Improve page detection": opt-in examples for retraining Deck's page finder, kept on this phone. */
@Composable
private fun TrainingPage(back: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var on by remember { mutableStateOf(Training.on(ctx)) }
    var changes by remember { mutableIntStateOf(0) }
    val count by produceState(0 to 0, changes) { value = withContext(Dispatchers.IO) { Training.count(ctx) } }
    var said by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf(false) }
    LaunchedEffect(said) { if (said != null) { delay(2500); said = null } }
    LaunchedEffect(deleting) { if (deleting) { delay(3000); deleting = false } }

    PushedScreen("Improve page detection", back) {
        Section(footer = "Saves your scan photos and the corners you set, on this phone only, to retrain Deck's page finder.") {
            ToggleRow("Learn from my corrections", null, on) { on = !on; Training.setOn(ctx, on) }
        }
        val (n, fixed) = count
        Section("Examples", said ?: "Deck keeps the newest ${TrainPlan.KEEP}.") {
            ListRow("$n examples · $fixed corrected")
            ActionRow("Back up to home server", enabled = n > 0) {
                scope.launch { said = withContext(Dispatchers.IO) { runCatching { Training.backUp(ctx) }.getOrElse { "Couldn't do that. Try again." } } }
            }
            ActionRow(if (deleting) "Tap again to delete all" else "Delete all", C.red, enabled = n > 0) {
                if (!deleting) deleting = true
                else scope.launch { withContext(Dispatchers.IO) { Training.deleteAll(ctx) }; deleting = false; changes++ }
            }
        }
    }
}
