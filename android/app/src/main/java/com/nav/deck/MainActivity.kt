package com.nav.deck

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AColor
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class MainActivity : ComponentActivity() {
    // Bumped on every return to the app, so lists re-read the calendar then and never poll.
    private var resumes by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(SystemBarStyle.dark(AColor.TRANSPARENT), SystemBarStyle.dark(AColor.TRANSPARENT))
        super.onCreate(savedInstanceState)
        // Only a fresh start: after a rotation the same intent would link again and drop the snapshot.
        if (savedInstanceState == null) openLink(intent)
        setContent { Home(resumes) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openLink(intent)
    }

    /** The camera opens `deck://link?…` from the Mac's QR code here. */
    private fun openLink(i: Intent) {
        if (i.action == Intent.ACTION_VIEW) i.dataString?.let { LinkSync.open(this, it) }
    }

    override fun onResume() {
        super.onResume()
        resumes++
        if (LinkSync.link(this) != null) LinkSync.soon(this, 0)
    }
}

private val dayFmt = DateTimeFormatter.ofPattern("EEE d MMM")
private val timeFmt = DateTimeFormatter.ofPattern("HH:mm")

/** How a quick-add line was read: "Fri 21 Nov · 13:00–14:00 · Outlook". */
fun preview(p: Parsed, where: String?): String {
    val start = p.start ?: return "Add a day or time"
    val time = if (p.hasTime) "${timeFmt.format(start)}–${timeFmt.format(start.plusMinutes(p.minutes.toLong()))}" else "All day"
    return listOfNotNull(dayFmt.format(start), time, where).joinToString(" · ")
}

@Composable
private fun Home(resumes: Int) {
    val ctx = LocalContext.current
    fun granted() = listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        .all { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    var allowed by remember { mutableStateOf(granted()) }
    var asked by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { allowed = granted(); asked = true }
    LaunchedEffect(resumes) { allowed = granted() }
    val version = LinkSync.version
    val link = remember(version) { LinkSync.link(ctx) }
    val snap = remember(version) { link?.let { LinkSync.view(ctx) } }

    Column(
        Modifier.fillMaxSize().background(C.bg).windowInsetsPadding(WindowInsets.safeDrawing)
            .verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.padding(horizontal = 4.dp, vertical = 8.dp)) {
            Txt("Deck", F.ui(24, medium = true))
            Txt(DateTimeFormatter.ofPattern("EEEE d MMMM").format(LocalDate.now()), F.label)
            if (link != null) LinkStatus(snap?.mac?.ifEmpty { null } ?: link.name, resumes)
        }
        if (!allowed) {
            Tile("Calendar") {
                Txt("Deck adds what you type to your Outlook calendar on this phone and shows your day. Your events stay in your calendar; Deck sends them nowhere else.")
                if (!asked) PrimaryButton("Allow calendar access") { ask.launch(arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)) }
                else {
                    Txt("Android didn't give access. Turn on Calendar in Deck's permissions.", F.label)
                    Pill("Open Deck's settings") {
                        ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null)))
                    }
                }
            }
        } else {
            val store = remember { CalendarStore(ctx.contentResolver) }
            var changes by remember { mutableIntStateOf(0) }
            QuickAddTile(store, resumes) { changes++ }
            TodayTile(store, resumes + changes)
            if (link == null) DeadlinesTile(store, resumes)
        }
        if (snap != null) {
            FocusTile(snap.focus)
            TasksTile(snap.tasks)
            MacDeadlinesTile(snap.deadlines)
            NoteTile(snap.inbox)
        }
        MacTile(link?.let { snap?.mac?.ifEmpty { null } ?: it.name })
    }
}

@Composable
private fun QuickAddTile(store: CalendarStore, resumes: Int, added: () -> Unit) {
    val ctx = LocalContext.current
    val prefs = remember { ctx.getSharedPreferences("deck", 0) }
    var cals by remember { mutableStateOf(emptyList<Cal>()) }
    var saved by remember { mutableStateOf(prefs.getLong("calendar", -1)) }
    var text by remember { mutableStateOf("") }
    var done by remember { mutableStateOf<String?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(resumes) { cals = withContext(Dispatchers.IO) { store.writable() } }
    LaunchedEffect(done) { if (done != null) { delay(2000); done = null } }

    val cal = CalendarStore.pick(cals, saved)
    val parsed = text.takeIf { it.isNotBlank() }?.let { QuickParse.parse(it, LocalDateTime.now()) }
    fun add() {
        val p = parsed ?: return
        problem = when {
            cal == null -> "Pick a calendar first."
            p.start == null -> "Add a day or time"
            store.add(cal, p) -> { text = ""; done = "Added"; added(); null }
            else -> "Couldn't add it. Check that Outlook's Sync calendars is on."
        }
    }

    Tile("Quick add") {
        Txt("Type it like you'd say it", F.body)
        Field(text, { text = it; problem = null }, "Lunch with Sam Friday 1pm", onDone = ::add)
        if (parsed != null) Txt(preview(parsed, cal?.label), F.mono(13, if (parsed.start == null) C.warn else C.soft))
        problem?.let { Txt(it, F.ui(13, color = C.warn)) }
        PrimaryButton("Add", done = done, enabled = parsed?.start != null && cal != null, onClick = ::add)
        if (cals.none { it.isOutlook }) {
            Txt("To add to Outlook, open the Outlook app → Settings → your account → turn on Sync calendars. Then come back here.", F.label)
        }
        if (cals.size > 1 || (cal == null && cals.isNotEmpty())) {
            Dropdown("Add to: ${cal?.label ?: "pick a calendar"}", cals, { "${it.label} · ${it.name}" }) {
                saved = it.id
                prefs.edit().putLong("calendar", it.id).apply()
            }
        }
    }
}

@Composable
private fun TodayTile(store: CalendarStore, refresh: Int) {
    var items by remember { mutableStateOf<List<Happening>?>(null) }
    var all by remember { mutableStateOf(false) }
    LaunchedEffect(refresh) { items = withContext(Dispatchers.IO) { store.upcoming() } }
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)

    Tile("Today") {
        val list = items ?: return@Tile
        val clear = list.none { it.begin.atZone(zone).toLocalDate() <= today }
        if (clear) Txt("All clear for today.", F.ui(15, color = C.text2))
        val shown = if (all) list else list.take(3)
        var lastDay: LocalDate? = today
        for (h in shown) {
            val day = maxOf(h.begin.atZone(zone).toLocalDate(), today)
            if (day != lastDay) { Txt("Tomorrow", F.label, Modifier.padding(top = 4.dp)); lastDay = day }
            ListRow(if (h.allDay) "All day" else timeFmt.format(h.begin.atZone(zone)), h.title)
        }
        if (list.size > 3) Pill(if (all) "Show less" else "Show all ${list.size}") { all = !all }
    }
}

@Composable
private fun DeadlinesTile(store: CalendarStore, resumes: Int) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var connected by remember { mutableStateOf(MoodleSync.link(ctx) != null) }
    var items by remember { mutableStateOf(emptyList<Moodle.Item>()) }
    var synced by remember { mutableStateOf(MoodleSync.lastSync(ctx)) }
    var problem by remember { mutableStateOf(MoodleSync.problem(ctx)) }
    var busy by remember { mutableStateOf(false) }
    var form by remember { mutableStateOf(false) }
    var link by remember { mutableStateOf("") }
    var version by remember { mutableIntStateOf(0) }

    LaunchedEffect(resumes, version) {
        connected = MoodleSync.link(ctx) != null
        synced = MoodleSync.lastSync(ctx)
        // A failed connect isn't saved anywhere, so only a connected link's last problem comes from storage.
        if (connected) problem = MoodleSync.problem(ctx)
        val now = Instant.now()
        items = withContext(Dispatchers.IO) { store.deadlines().values.filter { it.due > now }.sortedBy { it.due } }
    }
    fun run(work: () -> String?) {
        busy = true
        scope.launch {
            problem = withContext(Dispatchers.IO) { work() }
            busy = false
            version++
        }
    }

    Tile("Deadlines") {
        if (!connected) {
            if (!form) {
                Txt("See Moodle deadlines here, with alerts a day and 2 hours before.")
                Pill("Connect Moodle") { form = true }
            } else {
                Txt("In Moodle, open Calendar → Import or export calendars → Export calendar. Pick All courses and Recent and next 60 days, tap Get calendar URL, then copy the link and paste it here.", F.label)
                Field(link, { link = it; problem = null }, "https://…/export_execute.php?…", KeyboardType.Uri)
                problem?.let { Txt(it, F.ui(13, color = C.warn)) }
                PrimaryButton(if (busy) "Connecting…" else "Connect", enabled = !busy && link.isNotBlank()) {
                    run { MoodleSync.connect(ctx, link) }
                }
                Pill("Cancel") { form = false; problem = null }
            }
            return@Tile
        }
        val now = Instant.now()
        Txt("● Moodle · " + (synced?.let { "updated ${Moodle.ago(it, now)}" } ?: "not updated yet"), F.mono(12, C.soft))
        problem?.let { Txt(it, F.ui(13, color = C.warn)) }
        if (items.isEmpty()) Txt("No deadlines coming up.", F.ui(15, color = C.text2))
        val zone = ZoneId.systemDefault()
        for (d in items.take(3)) {
            ListRow(DateTimeFormatter.ofPattern("EEE d").format(d.due.atZone(zone)), d.title, Moodle.shortCountdown(d.due, now), C.lime)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill(if (busy) "Updating…" else "Update now") { if (!busy) run { MoodleSync.sync(ctx) } }
            Pill("Disconnect") { run { MoodleSync.disconnect(ctx); null }; form = false }
        }
    }
}

// MARK: linked to the Mac

/** "● Nav's MacBook Air · synced 2 min ago", or what went wrong. Re-reads on every change and every return to the app. */
@Composable
private fun LinkStatus(name: String, resumes: Int) {
    val ctx = LocalContext.current
    LinkSync.version
    val now = Instant.now()
    val synced = LinkSync.lastSync(ctx)
    val problem = LinkSync.problem(ctx)
    Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            when (problem) {
                null -> Txt("● $name · " + (synced?.let { "synced ${Moodle.ago(it, now)}" } ?: "not synced yet"), F.mono(12, C.soft))
                LinkSync.UNREACHABLE -> Txt(problem + (synced?.let { " · last synced ${Moodle.ago(it, now)}" } ?: ""), F.mono(12, C.warn))
                else -> Txt(problem, F.ui(13, color = C.warn))
            }
        }
        Pill(if (LinkSync.busy) "Updating…" else "Update now") { if (!LinkSync.busy) LinkSync.soon(ctx, 0) }
    }
}

@Composable
private fun FocusTile(f: Focus) {
    val ctx = LocalContext.current
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val ends = f.endsAt
    if (f.running && !f.paused && ends != null) {
        val owner = LocalLifecycleOwner.current
        // A local tick while the screen is showing; nothing goes over the network.
        LaunchedEffect(ends) { owner.repeatOnLifecycle(Lifecycle.State.STARTED) { while (true) { now = System.currentTimeMillis(); delay(1000) } } }
    }
    val left = if (ends != null && !f.paused) maxOf(0, (ends - now) / 1000) else f.remaining.toLong()
    Tile("Focus") {
        // A timer that ran out here counts as stopped until the next sync says otherwise.
        if (f.running && left > 0) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Txt("%d:%02d".format(left / 60, left % 60), F.mono(40, C.text), maxLines = 1)
                Txt(if (f.paused) "Paused" else if (f.phase == "rest") "Break" else "Focus", F.label, Modifier.weight(1f), maxLines = 1)
                Pill("Stop") { LinkSync.queue(ctx, Sync.focusStop(), 0) }
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Pill("Start 25 min") { LinkSync.queue(ctx, Sync.focusStart(25), 0) }
                val m = f.todayMinutes
                Txt("Streak ${f.streak} ${if (f.streak == 1) "day" else "days"} · ${m / 60}h ${m % 60}m today", F.mono(12), Modifier.weight(1f))
            }
        }
    }
}

private fun due(ms: Long, hasTime: Boolean): String {
    val t = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
    val day = DateTimeFormatter.ofPattern("EEE d").format(t)
    return if (hasTime) "$day ${timeFmt.format(t)}" else day
}

@Composable
private fun TasksTile(tasks: List<Task>) {
    val ctx = LocalContext.current
    var all by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    fun add() {
        if (text.isBlank()) return
        val p = QuickParse.parse(text, LocalDateTime.now())
        LinkSync.queue(ctx, Sync.taskAdd(p.title, p.start?.atZone(ZoneId.systemDefault())?.toInstant()?.toEpochMilli(), p.hasTime))
        text = ""
    }
    Tile("Tasks") {
        if (tasks.isEmpty()) Txt("No tasks left.", F.ui(15, color = C.text2))
        for (t in if (all) tasks else tasks.take(5)) {
            CheckRow(t.title, t.due?.let { due(it, t.hasTime) }) { LinkSync.queue(ctx, Sync.taskDone(t.id)) }
        }
        if (tasks.size > 5) Pill(if (all) "Show less" else "Show all ${tasks.size}") { all = !all }
        Field(text, { text = it }, "Add a task", onDone = ::add)
    }
}

private val statuses = listOf("notStarted" to "Not started", "inProgress" to "In progress", "submitted" to "Submitted", "done" to "Done")

@Composable
private fun MacDeadlinesTile(deadlines: List<Deadline>) {
    var all by remember { mutableStateOf(false) }
    var showDone by remember { mutableStateOf(false) }
    var form by remember { mutableStateOf(false) }
    val now = Instant.now()
    val up = deadlines.filter { !it.done && it.due > now.toEpochMilli() }.sortedBy { it.due }
    val done = deadlines.filter { it.done }.sortedByDescending { it.due }

    Tile("Deadlines") {
        if (up.isEmpty()) Txt("No deadlines coming up.", F.ui(15, color = C.text2))
        for (d in if (all) up else up.take(5)) DeadlineRow(d, Moodle.shortCountdown(Instant.ofEpochMilli(d.due), now))
        if (up.size > 5) Pill(if (all) "Show less" else "Show all ${up.size}") { all = !all }
        if (form) NewDeadline { form = false }
        else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill("+ New") { form = true }
            if (done.isNotEmpty()) Pill(if (showDone) "Hide done" else "Done · ${done.size}") { showDone = !showDone }
        }
        if (showDone) for (d in done) DeadlineRow(d, null)
    }
}

@Composable
private fun DeadlineRow(d: Deadline, countdown: String?) {
    val ctx = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                d.courseName.ifEmpty { d.course }.takeIf { it.isNotEmpty() }?.let { Txt(it, F.label, maxLines = 1) }
                Txt(d.title, F.body, maxLines = 2)
            }
            if (countdown != null) Txt(countdown, F.mono(13, C.lime), maxLines = 1)
        }
        Dropdown(statuses.firstOrNull { it.first == d.progress }?.second ?: "Not started", statuses, { it.second }) {
            LinkSync.queue(ctx, Sync.deadlineProgress(d.key, it.first))
        }
    }
}

@Composable
private fun NewDeadline(close: () -> Unit) {
    val ctx = LocalContext.current
    var title by remember { mutableStateOf("") }
    var course by remember { mutableStateOf("") }
    var whenText by remember { mutableStateOf("") }
    val p = whenText.takeIf { it.isNotBlank() }?.let { QuickParse.parse(it, LocalDateTime.now()) }
    // A day without a time means the end of that day, like Deck on the Mac.
    val due = p?.start?.let { if (p.hasTime) it else it.withHour(23).withMinute(59) }
    fun add() {
        val d = due?.takeIf { title.isNotBlank() } ?: return
        LinkSync.queue(ctx, Sync.deadlineAdd(title.trim(), course.trim(), d.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()))
        close()
    }
    Field(title, { title = it }, "Title")
    Field(course, { course = it }, "Course (optional)")
    Field(whenText, { whenText = it }, "When, like Friday 5pm", onDone = ::add)
    if (p != null) Txt(due?.let { "${dayFmt.format(it)} · ${timeFmt.format(it)}" } ?: "Add a day or time", F.mono(13, if (due == null) C.warn else C.soft))
    PrimaryButton("Add", enabled = title.isNotBlank() && due != null, onClick = ::add)
    Pill("Cancel", close)
}

// "- 16 Nov 2026 at 15:20  call mum" → the time stamp and the words.
private val inboxLine = Regex("^-\\s*(.+?\\bat\\s+\\d{1,2}:\\d{2})\\s+(.*)$")

@Composable
private fun NoteTile(inbox: List<String>) {
    val ctx = LocalContext.current
    var text by remember { mutableStateOf("") }
    Tile("Note") {
        Field(text, { text = it }, "Jot a note", onDone = {
            if (text.isNotBlank()) { LinkSync.queue(ctx, Sync.note(text.trim())); text = "" }
        })
        for (line in inbox.takeLast(3)) {
            val m = inboxLine.find(line)
            Column {
                if (m != null) Txt(m.groupValues[1], F.mono(12, C.muted), maxLines = 1)
                Txt(m?.groupValues?.get(2) ?: line.removePrefix("- "), F.ui(14, color = C.text2), maxLines = 3)
            }
        }
    }
}

/** Not linked: how to link. Linked: the way to unlink, kept at the bottom. */
@Composable
private fun MacTile(name: String?) {
    val ctx = LocalContext.current
    var text by remember { mutableStateOf("") }
    fun link() { if (text.isNotBlank() && LinkSync.open(ctx, text)) text = "" }
    Tile("Your Mac") {
        if (name != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Txt("Linked to $name.", F.body, Modifier.weight(1f))
                Pill("Unlink") { LinkSync.unlink(ctx) }
            }
        } else {
            Txt("Use your Mac's tasks, notes, focus and deadlines here. On your Mac, open Deck → Settings → Phone → Link a phone, then scan the code with your camera.")
            Field(text, { text = it; LinkSync.pasteProblem = null }, "Or paste the link: deck://link?…", KeyboardType.Uri, onDone = ::link)
        }
        LinkSync.pasteProblem?.let { Txt(it, F.ui(13, color = C.warn)) }
        if (name == null) PrimaryButton("Link", enabled = text.isNotBlank(), onClick = ::link)
    }
}
