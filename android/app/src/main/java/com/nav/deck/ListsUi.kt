package com.nav.deck

import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

/** "Fri 21 · 14:00", "Today 14:00", "Tomorrow". */
fun dueText(ms: Long, hasTime: Boolean): String {
    val t = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
    val today = LocalDate.now()
    val day = when (t.toLocalDate()) {
        today -> "Today"
        today.plusDays(1) -> "Tomorrow"
        today.minusDays(1) -> "Yesterday"
        else -> DateTimeFormatter.ofPattern("EEE d MMM").format(t)
    }
    return if (hasTime) "$day ${DateTimeFormatter.ofPattern("HH:mm").format(t)}" else day
}

/** A tab that needs the Mac: what it will show, and the one button that links. */
@Composable
private fun NotLinked(title: String, why: String) {
    val go = LocalGo.current
    TabScreen(title, "Needs your Mac") {
        Section(footer = why) { GreyRow("Link Deck on your Mac to use this.", C.text) }
        FilledButton("Link your Mac") { go(MORE, "mac") }
    }
}

// MARK: Reminders

@Composable
fun RemindersTab(resumes: Int, page: String?, push: (String) -> Unit, back: () -> Unit) {
    val ctx = LocalContext.current
    val view = LocalView.current
    val version = LinkSync.version
    val link = remember(version) { LinkSync.link(ctx) }
    if (link == null) return NotLinked("Reminders", "Your Mac's reminders, here: tick them off, add new ones, and get an alert on this phone when one with a time is due.")
    val snap = remember(version) { LinkSync.view(ctx) }
    val scope = rememberCoroutineScope()
    // Rows you just ticked stay for the fade-out, though the snapshot (with your op on top) already lacks them.
    var leaving by remember { mutableStateOf(mapOf<String, Task>()) }
    var text by rememberSaveable { mutableStateOf("") }
    val parsed = text.takeIf { it.isNotBlank() }?.let { QuickParse.parse(it, LocalDateTime.now()) }
    val zone = ZoneId.systemDefault()

    fun add() {
        val p = parsed ?: return
        LinkSync.queue(ctx, Sync.taskAdd(p.title, p.start?.atZone(zone)?.toInstant()?.toEpochMilli(), p.hasTime))
        view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        text = ""
    }
    fun done(t: Task) {
        view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        val op = Sync.taskDone(t.id)
        // Held back past the 5 s Undo bar, so Undo always finds it unsent.
        LinkSync.queue(ctx, op, 6000)
        leaving = leaving + (t.id to t)
        scope.launch { delay(300); leaving = leaving - t.id }
        Undo.show("Done: ${t.title}") { LinkSync.unqueue(ctx, op.getString("id")); leaving = leaving - t.id }
    }

    val tasks = snap?.tasks.orEmpty()
    val groups = ReminderList.group(tasks + leaving.values.filter { l -> tasks.none { it.id == l.id } }, Instant.now())
    TabScreen("Reminders", if (snap == null) "Waiting for your Mac" else if (tasks.isEmpty()) "All done" else "${tasks.size} to do") {
        Section(footer = parsed?.let { p -> p.start?.let { "${p.title} · ${dueText(it.atZone(zone).toInstant().toEpochMilli(), p.hasTime)}" } ?: p.title }
            ?: "Type it like you'd say it: “call mum tomorrow 5pm”.") {
            FieldRow(text, { text = it }, "New reminder", onDone = ::add, action = "Add", actionColor = if (parsed != null) C.tint else null)
        }
        when {
            snap == null -> Section { GreyRow("Your reminders arrive from your Mac in a moment.") }
            groups.isEmpty() -> Section(footer = "Pull down to check with your Mac.") { EmptyRow("Nothing left to do. Enjoy it.") }
            else -> for ((g, list) in groups) Section(g.title) {
                for (t in list) AnimatedVisibility(t.id !in leaving, exit = fadeOut(tween(250)) + shrinkVertically(tween(250))) { Swipe("Done", C.accent, { done(t) }, C.onAccent) {
                    ListRow(
                        t.title, subtitle = t.due?.let { dueText(it, t.hasTime) }, start = 4.dp,
                        subtitleColor = if (g == ReminderList.Group.OVERDUE) C.red else C.text2,
                        leading = {
                            Box(Modifier.size(48.dp).tap({ done(t) }, Role.Checkbox, dim = true, label = "Done"), contentAlignment = Alignment.Center) {
                                Box(Modifier.size(22.dp).border(1.5.dp, C.text3, CircleShape))
                            }
                        },
                    )
                } }
            }
        }
    }
}

// MARK: Notes

@Composable
fun NotesTab(resumes: Int, page: String?, push: (String) -> Unit, back: () -> Unit) {
    if (page != null && page.startsWith("note:")) return NoteEditor(page.removePrefix("note:"), back)
    val ctx = LocalContext.current
    val version = LinkSync.version
    val link = remember(version) { LinkSync.link(ctx) }
    if (link == null) return NotLinked("Notes", "All your Deck notes from your Mac, to read and edit here. Private notes stay on the Mac.")
    val notes = remember(version) { LinkSync.notes(ctx) }
    var query by rememberSaveable { mutableStateOf("") }

    fun delete(n: Note) {
        val op = Sync.noteDelete(n.id.takeIf { n.local == null }, n.local, n.modified)
        LinkSync.queue(ctx, op, 5000)
        Undo.show("Deleted “${n.title}”") {
            // Already gone to the Mac (it's in the Mac's Trash): make it again, unless it was too long to have here whole.
            if (!LinkSync.unqueue(ctx, op.getString("id")) && !n.truncated)
                LinkSync.queue(ctx, Sync.noteSave(null, UUID.randomUUID().toString(), n.folder, n.title, n.body, 0))
        }
    }

    TabScreen("Notes", notes?.let { if (it.size == 1) "1 note" else "${it.size} notes" } ?: "Waiting for your Mac") {
        FilledButton("New note") { push("note:new:${UUID.randomUUID()}") }
        Section { FieldRow(query, { query = it }, "Search notes") }
        if (notes == null) { Section { GreyRow("Your notes arrive from your Mac in a moment.") }; return@TabScreen }
        val shown = notes.filter { query.isBlank() || Search.matches(it.title + "\n" + it.body, query) }
        if (shown.isEmpty()) Section { EmptyRow(if (query.isBlank()) "No notes yet. Tap New note to write one." else "No notes match.") }
        for ((folder, list) in shown.groupBy { if (it.isInbox) "Pinned" else it.folder.ifEmpty { "Notes" } }) Section(folder) {
            for (n in list) {
                val line = if (query.isBlank()) n.body.lines().firstOrNull { it.isNotBlank() }?.trim() else Search.snippet(n.body, query)
                @Composable fun Row() = ListRow(n.title.ifEmpty { "Untitled note" }, subtitle = line?.ifEmpty { null }, chevron = true, onClick = { push("note:${n.id}") })
                if (n.isInbox) Row() else Swipe("Delete", C.red, { delete(n) }) { Row() }
            }
        }
    }
}

/** A note, saved as you type (about a second after you stop). `key` is a note id, or "new:<uuid>" for a new one. */
@Composable
private fun NoteEditor(key: String, back: () -> Unit) {
    val ctx = LocalContext.current
    val new = key.startsWith("new:")
    val start = remember { if (new) null else LinkSync.notes(ctx)?.find { it.id == key } }
    if (!new && start == null) return PushedScreen("Note", back) { Section { GreyRow("This note isn't on your Mac any more.") } }
    var title by rememberSaveable { mutableStateOf(start?.title ?: "") }
    var body by rememberSaveable { mutableStateOf(start?.body ?: "") }
    var dirty by rememberSaveable { mutableStateOf(false) }
    val local = if (new) key.removePrefix("new:") else start?.local
    val id = start?.id?.takeIf { start.local == null }
    val readOnly = start?.truncated == true

    fun save() {
        if (!dirty || readOnly || (title.isBlank() && body.isBlank())) return
        LinkSync.queue(ctx, Sync.noteSave(id, local, start?.folder ?: "", title.trim(), body, start?.modified ?: 0))
        dirty = false
    }
    LaunchedEffect(title, body) { if (dirty) { delay(1000); save() } }
    val saveNow by rememberUpdatedState(::save)
    DisposableEffect(Unit) { onDispose { saveNow() } }

    PushedScreen(if (new) "New note" else "Note", back) {
        Section(footer = when {
            readOnly -> "Too long to edit on the phone. Edit it on your Mac."
            start?.isInbox == true -> "Your Mac's Inbox note. Saves as you type."
            else -> "Saves as you type."
        }) {
            if (readOnly || start?.isInbox == true) ListRow(title, titleStyle = F.headline)
            else FieldRow(title, { title = it; dirty = true }, "Title")
            TextArea(body, { body = it; dirty = true }, "Write something", readOnly)
        }
    }
}

// MARK: Search

/** From Today: notes, reminders and scans' text, all on this phone. */
@Composable
fun SearchPage(back: () -> Unit) {
    val ctx = LocalContext.current
    val go = LocalGo.current
    var q by rememberSaveable { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val notes = remember(LinkSync.version) { LinkSync.notes(ctx).orEmpty() }
    val tasks = remember(LinkSync.version) { LinkSync.view(ctx)?.tasks.orEmpty() }
    val scans by produceState(emptyList<Pair<Scan, String>>(), Scans.version) {
        value = withContext(Dispatchers.IO) { Scans.list(ctx).map { s -> s to (runCatching { s.text.takeIf { it.isFile }?.readText() }.getOrNull() ?: "") } }
    }
    PushedScreen("Search", back) {
        Section { FieldRow(q, { q = it }, "Notes, reminders, scans", focus = focus) }
        if (q.isBlank()) return@PushedScreen
        val n = notes.filter { Search.matches(it.title + "\n" + it.body, q) }
        val t = tasks.filter { Search.matches(it.title, q) }
        val s = scans.filter { Search.matches(it.first.name + "\n" + it.second, q) }
        if (n.isEmpty() && t.isEmpty() && s.isEmpty()) Section { GreyRow("Nothing matches “${q.trim()}”.") }
        if (n.isNotEmpty()) Section("Notes") {
            for (it in n.take(20)) ListRow(it.title, subtitle = Search.snippet(it.body, q).ifEmpty { null }, chevron = true, onClick = { go(NOTES, "note:${it.id}") })
        }
        if (t.isNotEmpty()) Section("Reminders") {
            for (it in t.take(20)) ListRow(it.title, value = it.due?.let { d -> dueText(d, it.hasTime) }, chevron = true, onClick = { go(REMINDERS, "") })
        }
        if (s.isNotEmpty()) Section("Scans") {
            for ((scan, text) in s.take(20)) ListRow(scan.name, subtitle = Search.snippet(text, q).ifEmpty { null }, chevron = true, onClick = { go(SCAN, "scan:${scan.id}") })
        }
    }
}
