package com.nav.deck

import android.app.Activity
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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

/** Scan tab: the scanner button and recent scans; "scan:<id>" pushes a scan's page. */
@Composable
fun ScanTab(resumes: Int, page: String?, push: (String) -> Unit, back: () -> Unit) {
    if (page != null && page.startsWith("scan:")) return ScanPage(page.removePrefix("scan:"), back)
    val ctx = LocalContext.current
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
        FilledButton(if (saving) "Saving…" else "Scan document", enabled = !saving, onClick = ::start)
        problem?.let { Txt(it, F.foot, Modifier.padding(start = 32.dp, end = 32.dp, top = 7.dp), C.warn) }
        Section("Recent", "Scans stay on this phone. Deck keeps the last ${ScanPlan.KEEP}.") {
            if (scans.isEmpty()) GreyRow("No scans yet.")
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
