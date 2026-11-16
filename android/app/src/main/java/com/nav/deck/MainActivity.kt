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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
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

class MainActivity : ComponentActivity() {
    // Bumped on every return to the app, so lists re-read the calendar then and never poll.
    private var resumes by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(SystemBarStyle.dark(AColor.TRANSPARENT), SystemBarStyle.dark(AColor.TRANSPARENT))
        super.onCreate(savedInstanceState)
        setContent { Home(resumes) }
    }

    override fun onResume() {
        super.onResume()
        resumes++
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

    Column(
        Modifier.fillMaxSize().background(C.bg).windowInsetsPadding(WindowInsets.safeDrawing)
            .verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.padding(horizontal = 4.dp, vertical = 8.dp)) {
            Txt("Deck", F.ui(24, medium = true))
            Txt(DateTimeFormatter.ofPattern("EEEE d MMMM").format(LocalDate.now()), F.label)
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
            DeadlinesTile(store, resumes)
        }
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
