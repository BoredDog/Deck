package com.nav.deck

import android.Manifest
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Color as AColor
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.nav.deck.tuner.AppGraph
import com.nav.deck.tuner.TunerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.concurrent.thread
import kotlin.math.roundToInt

const val TODAY = 0
const val REMINDERS = 1
const val NOTES = 2
const val SCAN = 3
const val MORE = 4

/** Opens another tab at a page ("" for its top): search results, "Link your Mac" buttons. */
val LocalGo = staticCompositionLocalOf<(Int, String) -> Unit> { { _, _ -> } }

/** Where an intent sends you. `n` makes each one new, so the same jump twice still happens. */
data class Jump(val n: Int, val tab: Int, val stack: String = "", val focusAdd: Boolean = false)

class MainActivity : ComponentActivity() {
    // Bumped on every return to the app, so lists re-read the calendar then and never poll.
    private var resumes by mutableIntStateOf(0)
    private var jump by mutableStateOf(Jump(0, TODAY))

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(SystemBarStyle.auto(AColor.TRANSPARENT, AColor.TRANSPARENT), SystemBarStyle.auto(AColor.TRANSPARENT, AColor.TRANSPARENT))
        super.onCreate(savedInstanceState)
        // Only a fresh start: after a rotation the same intent would link again and drop the snapshot.
        if (savedInstanceState == null) openLink(intent)
        setContent { App(resumes, jump) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openLink(intent)
    }

    /** While the slides remote shows, the volume keys turn slides instead of the volume. */
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val keys = DirectLink.volumeKeys
        val up = event.keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP
        if (keys == null || (!up && event.keyCode != android.view.KeyEvent.KEYCODE_VOLUME_DOWN)) return super.dispatchKeyEvent(event)
        if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) keys(up)
        return true
    }

    private fun go(tab: Int, stack: String = "", focusAdd: Boolean = false) { jump = Jump(jump.n + 1, tab, stack, focusAdd) }

    /** deck://link from the Mac's QR code, the notifications, the widget and the Quick Settings tiles land here. */
    private fun openLink(i: Intent) {
        when (i.action) {
            // Any app or web page can open a deck:// link, so it waits for the user to confirm under More › Your Mac.
            Intent.ACTION_VIEW -> i.dataString?.let {
                val p = Link.parse(it)
                LinkSync.toConfirm = p
                if (p == null) LinkSync.pasteProblem = LinkSync.BAD_LINK
                go(MORE, "mac")
            }
            SHOW_MAC -> go(MORE, "mac")
            SHOW_REMINDERS -> go(REMINDERS)
            SHOW_TODAY -> go(TODAY)
            QUICK_ADD -> go(TODAY, focusAdd = true)
            OPEN_SCAN -> go(SCAN)
        }
    }

    override fun onStart() {
        super.onStart()
        // In the foreground, so starting the equalizer's service is allowed. After a reboot this is what brings it back.
        if (AppGraph.settings(this).state.value.enabled) TunerService.start(this)
        // The same for the Mac connection's service.
        LinkSync.start(this)
        Ring.recover(this)
    }

    override fun onResume() {
        super.onResume()
        resumes++
        LinkSync.kick(this)
        val app = applicationContext
        thread { runCatching { DeckWidget.update(app) } }
    }

    // The user wants Smart polish ready instantly, so its model stays loaded while Deck runs in the background.
    // shortcut: keeps ~1 GB in memory; if Android starts killing Deck, close it again after some idle minutes.

    companion object {
        const val SHOW_MAC = "com.nav.deck.action.SHOW_MAC"
        const val SHOW_REMINDERS = "com.nav.deck.action.SHOW_REMINDERS"
        const val SHOW_TODAY = "com.nav.deck.action.SHOW_TODAY"
        const val QUICK_ADD = "com.nav.deck.action.QUICK_ADD"
        const val OPEN_SCAN = "com.nav.deck.action.SCAN"
    }
}

private val tabs = listOf(
    Tab("Today", R.drawable.ic_tab_today), Tab("Reminders", R.drawable.ic_tab_reminders), Tab("Notes", R.drawable.ic_tab_notes),
    Tab("Scan", R.drawable.ic_tab_scan), Tab("More", R.drawable.ic_tab_more),
)

/** Five tabs, each with its own pushed screens (one per line in `stack`). Each screen keeps its scroll position. */
@Composable
private fun App(resumes: Int, jump: Jump) {
    var tab by rememberSaveable { mutableIntStateOf(TODAY) }
    var stack by rememberSaveable { mutableStateOf("") }
    var focusAdd by remember { mutableIntStateOf(0) }
    LaunchedEffect(jump) { if (jump.n > 0) { tab = jump.tab; stack = jump.stack; if (jump.focusAdd) focusAdd++ } }
    val push: (String) -> Unit = { stack = if (stack.isEmpty()) it else "$stack\n$it" }
    val back: () -> Unit = { stack = stack.substringBeforeLast("\n", "") }
    BackHandler(stack.isNotEmpty(), back)
    val go: (Int, String) -> Unit = { t, s -> tab = t; stack = s }
    val pager = rememberPagerState(tab) { tabs.size }
    // The bar drives the pager, and a swipe drives the bar.
    LaunchedEffect(tab) { if (pager.currentPage != tab) pager.animateScrollToPage(tab) }
    LaunchedEffect(pager.settledPage) { if (pager.settledPage != tab) { tab = pager.settledPage; stack = "" } }
    val saved = rememberSaveableStateHolder()
    val density = LocalDensity.current
    var bar by remember { mutableStateOf(0.dp) }

    CompositionLocalProvider(LocalGo provides go, LocalBarHeight provides bar) {
        Box(Modifier.fillMaxSize().background(C.bg).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
            // Off while a screen is pushed: a swipe there means back.
            HorizontalPager(pager, Modifier.fillMaxSize(), userScrollEnabled = stack.isEmpty(), key = { it }) { i ->
                val open = if (i == tab) stack else ""
                val page = open.substringAfterLast("\n").ifEmpty { null }
                saved.SaveableStateProvider("$i/$open") {
                    when (i) {
                        TODAY -> TodayTab(resumes, page, push, back, focusAdd)
                        REMINDERS -> RemindersTab(resumes, page, push, back)
                        NOTES -> NotesTab(resumes, page, push, back)
                        SCAN -> ScanTab(resumes, page, push, back)
                        else -> MoreTab(resumes, page, push, back)
                    }
                }
            }
            Column(Modifier.align(Alignment.BottomCenter)) {
                UndoBar()
                // Tapping the current tab goes back to its top, like iOS.
                TabBar(tabs, tab, { tab = it; stack = "" }, Modifier.onSizeChanged { bar = with(density) { it.height.toDp() } })
            }
        }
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

// MARK: Today tab

@Composable
private fun TodayTab(resumes: Int, page: String?, push: (String) -> Unit, back: () -> Unit, focusAdd: Int) {
    val ctx = LocalContext.current
    val version = LinkSync.version
    val linked = remember(version) { LinkSync.link(ctx) != null }
    val snap = remember(version) { if (linked) LinkSync.view(ctx) else null }
    val deadlines = snap?.deadlines.orEmpty()
    when {
        page == "moodle" -> return MoodlePage(resumes, back)
        page == "search" -> return SearchPage(back)
        page == "newDeadline" -> return NewDeadlinePage(back)
        page == "done" -> return DoneDeadlinesPage(deadlines, push, back)
        page == "event" -> return EventPage(editing, back)
        page != null && page.startsWith("deadline:") -> return DeadlinePage(deadlines.find { it.key == page.removePrefix("deadline:") }, back)
    }
    fun granted() = listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        .all { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    var allowed by remember { mutableStateOf(granted()) }
    var asked by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { allowed = granted(); asked = true }
    LaunchedEffect(resumes) { allowed = granted() }
    val store = remember { CalendarStore(ctx.contentResolver) }
    var changes by remember { mutableIntStateOf(0) }

    TabScreen("Today", DateTimeFormatter.ofPattern("EEEE d MMMM").format(LocalDate.now())) {
        Section { ListRow("Search notes, reminders, scans", titleColor = C.text2, titleLines = 1, onClick = { push("search") }) }
        if (!allowed) {
            Section(
                "Calendar",
                if (!asked) "Deck adds what you type to your Outlook calendar and shows your day. Your events go nowhere else."
                else "Android didn't give access. Turn on Calendar in Deck's settings.",
            ) {
                if (!asked) ActionRow("Allow calendar access") { ask.launch(arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)) }
                else ActionRow("Open Deck's settings") {
                    ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null)))
                }
            }
        } else QuickAdd(store, resumes, linked, focusAdd) { changes++ }
        Schedule(store.takeIf { allowed }, snap?.events.orEmpty(), resumes + changes, push)
        // While linked, the Mac fetches Moodle, so the phone's own connect is hidden.
        if (linked) DeadlinesSection(deadlines, push) else if (allowed) MoodleSection(store, resumes, push)
    }
}

@Composable
private fun QuickAdd(store: CalendarStore, resumes: Int, linked: Boolean, focusAdd: Int, added: () -> Unit) {
    val ctx = LocalContext.current
    val prefs = remember { Phone.prefs(ctx) }
    var cals by remember { mutableStateOf(emptyList<Cal>()) }
    val saved = prefs.getLong("calendar", -1)
    var text by remember { mutableStateOf("") }
    var done by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var addedTo by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    LaunchedEffect(focusAdd) { if (focusAdd > 0) runCatching { focus.requestFocus() } }
    LaunchedEffect(resumes) { cals = withContext(Dispatchers.IO) { store.writable() } }
    LaunchedEffect(done) { if (done) { delay(4000); done = false } }
    // Smart polish's title for `first` once it arrives; the rules' reading until then (and if Add comes first).
    var polished by remember { mutableStateOf<Pair<String, String>?>(null) }
    val polishOn = remember(resumes, SmartPolish.version) { SmartPolish.ready(ctx) }
    // Again on each return: leaving Deck frees the model.
    LaunchedEffect(polishOn, resumes) { if (polishOn) SmartPolish.warm(ctx) }
    LaunchedEffect(text, polishOn) {
        val typed = text
        if (!polishOn || typed.isBlank()) return@LaunchedEffect
        delay(400)   // wait for a pause in typing
        val line = runCatching { SmartPolish.polish(ctx, typed) }.getOrNull() ?: return@LaunchedEffect
        QuickParse.polishedTitle(typed, line, LocalDateTime.now())?.let { polished = typed to it }
    }

    val cal = CalendarStore.pick(cals, saved)
    val parsed = text.takeIf { it.isNotBlank() }?.let { t ->
        QuickParse.parse(t, LocalDateTime.now()).let { p -> polished?.takeIf { it.first == t }?.let { p.copy(title = it.second) } ?: p }
    }
    // "remind me …" makes a reminder on your Mac when linked; otherwise it's an event like any other line.
    val reminder = linked && QuickParse.isReminder(text)
    fun reminderLine(p: Parsed) = "Reminder · " + (p.start?.let { dueText(it.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(), p.hasTime) } ?: "no date")
    fun add() {
        val p = parsed ?: return
        problem = when {
            reminder -> {
                LinkSync.queue(ctx, Sync.taskAdd(p.title, p.start?.atZone(ZoneId.systemDefault())?.toInstant()?.toEpochMilli(), p.hasTime))
                addedTo = reminderLine(p); text = ""; done = true; null
            }
            cal == null -> "Pick a calendar first."
            p.start == null -> "Add a day or time."
            store.add(cal, p) -> { addedTo = preview(p, cal.label); text = ""; done = true; added(); null }
            else -> "Couldn't add it. Check that Outlook's Sync calendars is on."
        }
    }

    val hint = when {
        cals.none { it.isOutlook } -> "To add to Outlook, turn on Sync calendars in Outlook › Settings › your account."
        linked -> "Start with “remind me” to make a reminder on your Mac."
        else -> null
    }
    // Say where it went: an event next week isn't in Today's list, and that shouldn't look like a failure.
    Section("Quick add", problem ?: if (done) "Added · $addedTo" else hint, when { problem != null -> C.warn; done -> C.tint; else -> C.text2 }) {
        FieldRow(
            text, { text = it; problem = null }, "Add something…", onDone = ::add,
            action = if (done) "Added" else "Add",
            actionColor = when { done -> C.tint; reminder || (parsed?.start != null && cal != null) -> C.tint; else -> null },
            focus = focus,
        )
        // The polished title leads the line, so you see what it will add.
        val shownTitle = polished?.takeIf { it.first == text }?.second
        if (parsed != null) ListRow(
            listOfNotNull(shownTitle, if (reminder) reminderLine(parsed) else preview(parsed, cal?.label)).joinToString(" · "),
            titleStyle = F.sub.num, titleColor = if (parsed.start == null && !reminder) C.warn else C.text2,
        )
    }
}

/** Smart polish: switch, model setup and removal. */
@Composable
fun SmartPolishPage(back: () -> Unit) {
    val ctx = LocalContext.current
    var on by remember { mutableStateOf(SmartPolish.isOn(ctx)) }
    val file = remember(SmartPolish.version) { SmartPolish.model(ctx).takeIf { it.isFile } }
    val choose = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { SmartPolish.install(ctx, it) } }
    val busy = SmartPolish.progress
    val status = when {
        busy != null -> "Setting up… ${(busy * 100).roundToInt()}%"
        file != null -> "Ready · ${(file.length() / 1_000_000.0).roundToInt()} MB"
        else -> "Model not set up"
    }
    PushedScreen("Smart polish", back) {
        Section(footer = "Runs on this phone. Nothing leaves it.") {
            ToggleRow("Smart polish", null, on) { on = !on; SmartPolish.setOn(ctx, on) }
        }
        Section(
            "Model",
            SmartPolish.problem ?: "Gemma 3 1B (gemma3-1b-it-int4.task). After setup you can delete the copy in Downloads.",
            if (SmartPolish.problem != null) C.warn else C.text2,
        ) {
            ListRow("Status", value = status)
            busy?.let { DotProgress(it, "Setup progress") }
            ActionRow(if (file != null) "Choose another model file" else "Choose model file", enabled = busy == null) {
                SmartPolish.problem = null
                choose.launch(arrayOf("*/*"))
            }
            if (file != null) ActionRow("Remove model", C.red, enabled = busy == null) { SmartPolish.remove(ctx) }
        }
    }
}

/** Today and tomorrow, as iOS Calendar shows them: the phone's calendars and the Mac's, each with its colour. */
@Composable
private fun Schedule(store: CalendarStore?, mac: List<Happening>, refresh: Int, push: (String) -> Unit) {
    val ctx = LocalContext.current
    var phone by remember { mutableStateOf<List<Happening>?>(null) }
    var changed by remember { mutableIntStateOf(0) }
    var all by remember { mutableStateOf(false) }
    // Read live, never kept: a change in the calendar (an Outlook sync, a delete) redraws it while it's on screen.
    DisposableEffect(store) {
        val o = object : ContentObserver(Handler(Looper.getMainLooper())) { override fun onChange(self: Boolean) { changed++ } }
        if (store != null) ctx.contentResolver.registerContentObserver(CalendarContract.CONTENT_URI, true, o)
        onDispose { if (store != null) ctx.contentResolver.unregisterContentObserver(o) }
    }
    LaunchedEffect(refresh, changed, store) {
        if (changed > 0) delay(300) // a sync writes many rows at once
        phone = if (store == null) emptyList() else withContext(Dispatchers.IO) { runCatching { store.upcoming() }.getOrDefault(emptyList()) }
    }
    val now = Instant.now()
    val list = Agenda.merge(phone ?: return, mac.filter { it.end > now })
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    val (todays, tomorrow) = list.partition { it.begin.atZone(zone).toLocalDate() <= today }
    Section("Today") {
        if (todays.isEmpty()) EmptyRow(if (tomorrow.isEmpty()) "Nothing on your calendar." else "Nothing else today.")
        todays.forEach { EventRow(it, push) }
    }
    if (tomorrow.isNotEmpty()) Section("Tomorrow") {
        (if (all) tomorrow else tomorrow.take(4)).forEach { EventRow(it, push) }
        if (tomorrow.size > 4) ActionRow(if (all) "Show less" else "Show all ${tomorrow.size}") { all = !all }
    }
}

/** The event the event page shows; set by the row that opens it. */
private var editing by mutableStateOf<Happening?>(null)

/**
 * A coloured bar for its calendar, the title, the time and calendar. Tinted with "Now" while it's on.
 * Tap: an event the phone can change opens Deck's event page; another phone event opens in the calendar app.
 */
@Composable
private fun EventRow(h: Happening, push: (String) -> Unit) {
    val ctx = LocalContext.current
    val now = Instant.now()
    val on = !h.allDay && h.begin <= now && h.end > now
    val zone = ZoneId.systemDefault()
    val time = if (h.allDay) "All day" else "${timeFmt.format(h.begin.atZone(zone))}–${timeFmt.format(h.end.atZone(zone))}"
    ListRow(
        h.title,
        subtitle = listOf(time, h.calendar).filter { it.isNotEmpty() }.joinToString(" · "), subtitleStyle = F.monoSub,
        start = 12.dp,
        leading = { Box(Modifier.width(3.dp).height(36.dp).background(h.color?.let { Color(it) } ?: C.text2, RoundedCornerShape(2.dp))) },
        trailing = if (on) { { Row(verticalAlignment = Alignment.CenterVertically) { Dot(C.live); Txt("NOW", F.label, Modifier.padding(start = 6.dp), maxLines = 1) } } } else null,
        onClick = if (h.editable) { { editing = h; push("event") } } else h.eventId?.let { id ->
            {
                val i = Intent(Intent.ACTION_VIEW, ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id))
                if (!h.allDay) i.putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, h.begin.toEpochMilli()).putExtra(CalendarContract.EXTRA_EVENT_END_TIME, h.end.toEpochMilli())
                runCatching { ctx.startActivity(i) }
                Unit
            }
        },
    )
}

/** Change an event's title, day and time, or delete it. Typing the day and time reads it like quick add. */
@Composable
private fun EventPage(h: Happening?, back: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    PushedScreen("Event", back) {
        if (h == null) {
            Section { GreyRow("This event isn't on your calendar any more.") }
            return@PushedScreen
        }
        val zone = ZoneId.systemDefault()
        val was = remember(h) { whenText(h, zone) }
        var title by remember(h) { mutableStateOf(h.title) }
        var whenText by remember(h) { mutableStateOf(was) }
        var confirm by remember(h) { mutableStateOf(false) }
        var problem by remember(h) { mutableStateOf<String?>(null) }
        val moved = whenText.trim() != was
        val p = if (moved) QuickParse.parse(whenText, LocalDateTime.now()) else null
        val times = p?.let { Times.of(it, zone) }
        val ready = title.isNotBlank() && (title.trim() != h.title || moved) && (!moved || times != null)
        fun run(work: (CalendarStore) -> Boolean) = scope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { work(CalendarStore(ctx.contentResolver)) }.getOrDefault(false) }
            if (ok) back() else problem = "Couldn't change it."
        }
        fun save() { if (ready) run { it.update(h, title.trim(), times) } }

        val reading = when {
            !moved -> null
            p?.start == null -> "Add a day or time."
            else -> preview(p, null)
        }
        Section(
            footer = problem ?: listOfNotNull(reading, "Only this one changes.".takeIf { h.repeats }).joinToString(" ").ifEmpty { null },
            footerColor = if (problem != null || (moved && times == null)) C.warn else C.text2,
        ) {
            FieldRow(title, { title = it; problem = null }, "Title")
            FieldRow(whenText, { whenText = it; problem = null }, "When, like Friday 3-4pm", onDone = ::save)
        }
        FilledButton("Save", enabled = ready, onClick = ::save)
        Section {
            if (!confirm) ActionRow("Delete event", C.red) { confirm = true }
            else {
                ListRow(if (h.repeats) "Delete this one?" else "Delete “${h.title}”?", titleLines = Int.MAX_VALUE)
                ActionRow("Delete", C.red) { run { it.delete(h) } }
                ActionRow("Cancel") { confirm = false }
            }
        }
    }
}

/** An event's day and time as the event page's field shows it, in words quick add reads back the same: "22 Dec 15:00-16:00", "22 Dec". */
fun whenText(h: Happening, zone: ZoneId): String {
    val b = h.begin.atZone(zone)
    val day = DateTimeFormatter.ofPattern("d MMM", java.util.Locale.ENGLISH).format(b)
    return if (h.allDay) day else "$day ${timeFmt.format(b)}-${timeFmt.format(h.end.atZone(zone))}"
}

@Composable
private fun MoodleSection(store: CalendarStore, resumes: Int, push: (String) -> Unit) {
    val ctx = LocalContext.current
    var connected by remember { mutableStateOf(MoodleSync.link(ctx) != null) }
    var items by remember { mutableStateOf(emptyList<Moodle.Item>()) }
    LaunchedEffect(resumes) {
        connected = MoodleSync.link(ctx) != null
        val now = Instant.now()
        items = withContext(Dispatchers.IO) { store.deadlines().values.filter { it.due > now }.sortedBy { it.due } }
    }
    if (!connected) {
        Section("Deadlines", "See Moodle deadlines here, with alerts a day and 2 hours before.") {
            ActionRow("Connect Moodle") { push("moodle") }
        }
        return
    }
    val now = Instant.now()
    val synced = MoodleSync.lastSync(ctx)
    val problem = MoodleSync.problem(ctx)
    Section("Deadlines", problem, C.warn) {
        if (items.isEmpty()) EmptyRow("No deadlines coming up.")
        for (d in items.take(3)) ListRow(d.title, subtitle = dayFmt.format(d.due.atZone(ZoneId.systemDefault())), value = Moodle.shortCountdown(d.due, now))
        ChevronRow("Moodle", synced?.let { "Updated ${Moodle.ago(it, now)}" } ?: "Not updated yet") { push("moodle") }
    }
}

/** Connect, update or disconnect Moodle. */
@Composable
private fun MoodlePage(resumes: Int, back: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var connected by remember { mutableStateOf(MoodleSync.link(ctx) != null) }
    var synced by remember { mutableStateOf(MoodleSync.lastSync(ctx)) }
    var problem by remember { mutableStateOf(MoodleSync.problem(ctx)) }
    var busy by remember { mutableStateOf(false) }
    var link by remember { mutableStateOf("") }
    var version by remember { mutableIntStateOf(0) }

    LaunchedEffect(resumes, version) {
        connected = MoodleSync.link(ctx) != null
        synced = MoodleSync.lastSync(ctx)
        // A failed connect isn't saved anywhere, so only a connected link's last problem comes from storage.
        if (connected) problem = MoodleSync.problem(ctx)
    }
    // `then` runs only if it worked, after the work is done (leaving the screen would cancel it).
    fun run(then: () -> Unit = {}, work: () -> String?) {
        busy = true
        scope.launch {
            problem = withContext(Dispatchers.IO) { work() }
            busy = false
            version++
            if (problem == null) then()
        }
    }
    fun connect() { if (!busy && link.isNotBlank()) run(back) { MoodleSync.connect(ctx, link) } }

    PushedScreen("Moodle", back) {
        if (!connected) {
            Section("Get your calendar link") {
                StepRow(1, "In Moodle, open Calendar › Import or export calendars › Export calendar.")
                StepRow(2, "Pick All courses and Recent and next 60 days.")
                StepRow(3, "Tap Get calendar URL, then copy the link.")
            }
            Section("Calendar link", problem, C.warn) {
                FieldRow(link, { link = it; problem = null }, "https://…/export_execute.php?…", KeyboardType.Uri, onDone = ::connect)
            }
            FilledButton(if (busy) "Connecting…" else "Connect", enabled = !busy && link.isNotBlank(), onClick = ::connect)
        } else {
            val now = Instant.now()
            Section(footer = problem ?: "Alerts come a day and 2 hours before each deadline.", footerColor = if (problem != null) C.warn else C.text2) {
                ListRow("Last updated", value = synced?.let { Moodle.ago(it, now) } ?: "Not yet")
                ActionRow(if (busy) "Updating…" else "Update now", enabled = !busy) { run { MoodleSync.sync(ctx) } }
            }
            Section {
                ActionRow("Disconnect Moodle", C.red, enabled = !busy) { run(back) { MoodleSync.disconnect(ctx); null } }
            }
        }
    }
}

private val statuses = listOf("notStarted" to "Not started", "inProgress" to "In progress", "submitted" to "Submitted", "done" to "Done")
private fun statusName(progress: String) = statuses.firstOrNull { it.first == progress }?.second ?: "Not started"

@Composable
private fun DeadlinesSection(deadlines: List<Deadline>, push: (String) -> Unit) {
    var all by remember { mutableStateOf(false) }
    val now = Instant.now()
    val up = deadlines.filter { !it.done && it.due > now.toEpochMilli() }.sortedBy { it.due }
    val done = deadlines.count { it.done }
    Section("Deadlines") {
        if (up.isEmpty()) EmptyRow("No deadlines coming up.")
        for (d in if (all) up else up.take(5)) DeadlineRow(d, Moodle.shortCountdown(Instant.ofEpochMilli(d.due), now), push)
        if (up.size > 5) ActionRow(if (all) "Show less" else "Show all ${up.size}") { all = !all }
        if (done > 0) ChevronRow("Completed", "$done") { push("done") }
        ActionRow("New deadline") { push("newDeadline") }
    }
}

@Composable
private fun DeadlineRow(d: Deadline, countdown: String?, push: (String) -> Unit) {
    val course = d.courseName.ifEmpty { d.course }
    val status = statusName(d.progress).takeIf { d.progress != "notStarted" && !d.done }
    ListRow(
        d.title,
        subtitle = listOf(course, status.orEmpty()).filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { null },
        value = countdown, chevron = true, onClick = { push("deadline:${d.key}") },
    )
}

@Composable
private fun DeadlinePage(d: Deadline?, back: () -> Unit) {
    val ctx = LocalContext.current
    PushedScreen("Deadline", back) {
        if (d == null) {
            Section { GreyRow("This deadline isn't on your Mac any more.") }
            return@PushedScreen
        }
        val now = Instant.now()
        val due = Instant.ofEpochMilli(d.due)
        Section {
            ListRow(d.title, subtitle = d.courseName.ifEmpty { d.course }.ifEmpty { null }, titleStyle = F.headline, titleLines = Int.MAX_VALUE)
            ListRow("Due", value = DateTimeFormatter.ofPattern("EEE d MMM, HH:mm").format(due.atZone(ZoneId.systemDefault())))
            if (!d.done && due > now) ListRow("Time left", value = Moodle.shortCountdown(due, now))
        }
        Section("Status") {
            Segmented(statuses, statuses.firstOrNull { it.first == d.progress } ?: statuses[0], { it.second }) {
                LinkSync.queue(ctx, Sync.deadlineProgress(d.key, it.first))
            }
        }
    }
}

@Composable
private fun DoneDeadlinesPage(deadlines: List<Deadline>, push: (String) -> Unit, back: () -> Unit) {
    val done = deadlines.filter { it.done }.sortedByDescending { it.due }
    PushedScreen("Completed", back) {
        Section {
            if (done.isEmpty()) EmptyRow("Nothing completed yet.")
            for (d in done) DeadlineRow(d, null, push)
        }
    }
}

@Composable
private fun NewDeadlinePage(back: () -> Unit) {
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
        back()
    }
    PushedScreen("New deadline", back) {
        Section(
            footer = if (p == null) "Type the day like you'd say it." else due?.let { "${dayFmt.format(it)} · ${timeFmt.format(it)}" } ?: "Add a day or time.",
            footerColor = if (p != null && due == null) C.warn else C.text2,
        ) {
            FieldRow(title, { title = it }, "Title")
            FieldRow(course, { course = it }, "Course (optional)")
            FieldRow(whenText, { whenText = it }, "When, like Friday 5pm", onDone = ::add)
        }
        FilledButton("Add deadline", enabled = title.isNotBlank() && due != null, onClick = ::add)
    }
}
