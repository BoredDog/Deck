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
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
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
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    // Bumped on every return to the app, so lists re-read the calendar then and never poll.
    private var resumes by mutableIntStateOf(0)
    // Bumped when a deck://link arrives or the connection notification is tapped, so the Mac tab comes to the front.
    private var showMac by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(SystemBarStyle.auto(AColor.TRANSPARENT, AColor.TRANSPARENT), SystemBarStyle.auto(AColor.TRANSPARENT, AColor.TRANSPARENT))
        super.onCreate(savedInstanceState)
        // Only a fresh start: after a rotation the same intent would link again and drop the snapshot.
        if (savedInstanceState == null) openLink(intent)
        setContent { App(resumes, showMac) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openLink(intent)
    }

    /** The camera opens `deck://link?…` from the Mac's QR code here. */
    private fun openLink(i: Intent) {
        // Any app or web page can open a deck:// link, so it waits for the user to confirm on the Mac tab.
        if (i.action == Intent.ACTION_VIEW) i.dataString?.let {
            val p = Link.parse(it)
            LinkSync.toConfirm = p
            if (p == null) LinkSync.pasteProblem = LinkSync.BAD_LINK
            showMac++
        }
        if (i.action == SHOW_MAC) showMac++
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
    }

    override fun onStop() {
        super.onStop()
        // Smart polish's model (about 1 GB) is only for typing in Deck. onTrimMemory can't do this: the foreground
        // services keep the process from ever counting as in the background.
        if (!isChangingConfigurations) SmartPolish.close()
    }

    companion object {
        const val SHOW_MAC = "com.nav.deck.action.SHOW_MAC"
    }
}

private val tabs = listOf(Tab("Today", R.drawable.ic_tab_today), Tab("Mac", R.drawable.ic_tab_mac), Tab("Sound", R.drawable.ic_tab_sound), Tab("Scan", R.drawable.ic_tab_scan))

/** Four tabs, each with its own pushed screens (one per line in `stack`). Each screen keeps its scroll position. */
@Composable
private fun App(resumes: Int, showMac: Int) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var stack by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(showMac) { if (showMac > 0) { tab = 1; stack = "" } }
    BackHandler(stack.isNotEmpty()) { stack = stack.substringBeforeLast("\n", "") }
    val push: (String) -> Unit = { stack = if (stack.isEmpty()) it else "$stack\n$it" }
    val back: () -> Unit = { stack = stack.substringBeforeLast("\n", "") }
    val page = stack.substringAfterLast("\n").ifEmpty { null }
    val saved = rememberSaveableStateHolder()

    Box(Modifier.fillMaxSize().background(C.bg).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
        saved.SaveableStateProvider("$tab/$stack") {
            when (tab) {
                0 -> TodayTab(resumes, page, push, back)
                1 -> MacTab(resumes, page, push, back)
                2 -> SoundTab(resumes, page, push, back)
                else -> ScanTab(resumes, page, push, back)
            }
        }
        // Tapping the current tab goes back to its top, like iOS.
        TabBar(tabs, tab, { tab = it; stack = "" }, Modifier.align(Alignment.BottomCenter))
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
private fun TodayTab(resumes: Int, page: String?, push: (String) -> Unit, back: () -> Unit) {
    if (page == "moodle") { MoodlePage(resumes, back); return }
    if (page == "polish") { SmartPolishPage(back); return }
    val ctx = LocalContext.current
    fun granted() = listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        .all { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    var allowed by remember { mutableStateOf(granted()) }
    var asked by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { allowed = granted(); asked = true }
    LaunchedEffect(resumes) { allowed = granted() }
    val linked = remember(LinkSync.version) { LinkSync.link(ctx) != null }

    TabScreen("Today", DateTimeFormatter.ofPattern("EEEE d MMMM").format(LocalDate.now())) {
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
        } else {
            val store = remember { CalendarStore(ctx.contentResolver) }
            var changes by remember { mutableIntStateOf(0) }
            QuickAdd(store, resumes, push) { changes++ }
            Schedule(store, resumes + changes)
            // While linked, the Mac fetches Moodle, so the phone's own connect is hidden.
            if (!linked) MoodleSection(store, resumes, push)
        }
    }
}

@Composable
private fun QuickAdd(store: CalendarStore, resumes: Int, push: (String) -> Unit, added: () -> Unit) {
    val ctx = LocalContext.current
    val prefs = remember { ctx.getSharedPreferences("deck", 0) }
    var cals by remember { mutableStateOf(emptyList<Cal>()) }
    var saved by remember { mutableStateOf(prefs.getLong("calendar", -1)) }
    var text by remember { mutableStateOf("") }
    var done by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var addedTo by remember { mutableStateOf("") }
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
    fun add() {
        val p = parsed ?: return
        problem = when {
            cal == null -> "Pick a calendar first."
            p.start == null -> "Add a day or time."
            store.add(cal, p) -> { addedTo = preview(p, cal.label); text = ""; done = true; added(); null }
            else -> "Couldn't add it. Check that Outlook's Sync calendars is on."
        }
    }

    val hint = if (cals.none { it.isOutlook }) "To add to Outlook, turn on Sync calendars in Outlook › Settings › your account." else null
    // Say where it went: an event next week isn't in Today's list, and that shouldn't look like a failure.
    Section("Quick add", problem ?: if (done) "Added · $addedTo" else hint, when { problem != null -> C.warn; done -> C.green; else -> C.text2 }) {
        FieldRow(
            text, { text = it; problem = null }, "Lunch with Sam Friday 1pm", onDone = ::add,
            action = if (done) "Added" else "Add",
            actionColor = when { done -> C.green; parsed?.start != null && cal != null -> C.tint; else -> null },
        )
        // The polished title leads the line, so you see what it will add.
        val shownTitle = polished?.takeIf { it.first == text }?.second
        if (parsed != null) ListRow(listOfNotNull(shownTitle, preview(parsed, cal?.label)).joinToString(" · "), titleStyle = F.sub.num, titleColor = if (parsed.start == null) C.warn else C.text2)
        if (cals.size > 1 || (cal == null && cals.isNotEmpty())) {
            MenuRow("Calendar", cal?.label ?: "Choose", cals, { it.label }, cal) {
                saved = it.id
                prefs.edit().putLong("calendar", it.id).apply()
            }
        }
        ChevronRow("Smart polish", when { polishOn -> "On"; SmartPolish.isOn(ctx) -> "Not set up"; else -> "Off" }) { push("polish") }
    }
}

/** Smart polish: switch, model setup and removal. */
@Composable
private fun SmartPolishPage(back: () -> Unit) {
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
        Section(footer = "Tidies what you type with an AI model that runs on this phone. Nothing leaves the phone.") {
            ToggleRow("Smart polish", null, on) { on = !on; SmartPolish.setOn(ctx, on) }
        }
        Section(
            "Model",
            SmartPolish.problem ?: "Gemma 3 1B (gemma3-1b-it-int4.task). After setup you can delete the copy in Downloads.",
            if (SmartPolish.problem != null) C.warn else C.text2,
        ) {
            ListRow("Status", value = status)
            ActionRow(if (file != null) "Choose another model file" else "Choose model file", enabled = busy == null) {
                SmartPolish.problem = null
                choose.launch(arrayOf("*/*"))
            }
            if (file != null) ActionRow("Remove model", C.red, enabled = busy == null) { SmartPolish.remove(ctx) }
        }
    }
}

@Composable
private fun Schedule(store: CalendarStore, refresh: Int) {
    var items by remember { mutableStateOf<List<Happening>?>(null) }
    var all by remember { mutableStateOf(false) }
    LaunchedEffect(refresh) { items = withContext(Dispatchers.IO) { store.upcoming() } }
    val list = items ?: return
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    val (now, later) = list.partition { it.begin.atZone(zone).toLocalDate() <= today }
    val shownNow = if (all) now else now.take(3)
    val shownLater = if (all) later else later.take(3 - shownNow.size)

    @Composable
    fun Event(h: Happening) = ListRow(
        h.title,
        leading = { Txt(if (h.allDay) "All day" else timeFmt.format(h.begin.atZone(zone)), F.sub.num, color = C.text2, maxLines = 1) },
    )

    @Composable
    fun More() { if (list.size > 3) ActionRow(if (all) "Show less" else "Show all ${list.size}") { all = !all } }

    Section("Schedule") {
        if (now.isEmpty()) GreyRow("All clear for today.")
        shownNow.forEach { Event(it) }
        if (shownLater.isEmpty()) More()
    }
    if (shownLater.isNotEmpty()) Section("Tomorrow") {
        shownLater.forEach { Event(it) }
        More()
    }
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
        if (items.isEmpty()) GreyRow("No deadlines coming up.")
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

// MARK: Mac tab

/** `resumes` makes it re-read the "updated 2 min ago" line on every return to the app. */
@Composable
private fun MacTab(resumes: Int, page: String?, push: (String) -> Unit, back: () -> Unit) {
    val ctx = LocalContext.current
    val version = LinkSync.version
    val link = remember(version) { LinkSync.link(ctx) }
    val snap = remember(version) { link?.let { LinkSync.view(ctx) } }
    val deadlines = snap?.deadlines.orEmpty()
    when {
        page == "linkHelp" -> return LinkHelpPage(back)
        page == "apps" -> return ChooseAppsPage(back)
        page == "newDeadline" -> return NewDeadlinePage(back)
        page == "done" -> return DoneDeadlinesPage(deadlines, push, back)
        page != null && page.startsWith("deadline:") -> return DeadlinePage(deadlines.find { it.key == page.removePrefix("deadline:") }, back)
    }
    LinkSync.toConfirm?.let { p -> return ConfirmLink(p, replacing = link != null) }
    if (link == null) return LinkScreen(push)

    val name = snap?.mac?.ifEmpty { null } ?: link.name
    val now = Instant.now()
    val heard = LinkSync.heard(ctx)
    val problem = LinkSync.problem
    val status = problem ?: heard?.let { "$name · updated ${Moodle.ago(it, now)}" } ?: "Waiting for your Mac"
    TabScreen("Mac", status, if (problem == null) C.text2 else C.warn) {
        NotificationSection(resumes, firstTime = true, why = "Optional. Texts sent from your Mac, things it shares and Find my phone show as notifications.")
        if (snap != null) {
            FocusSection(snap.focus)
            snap.media?.let { NowPlayingSection(it) }
            TasksSection(snap.tasks)
            DeadlinesSection(deadlines, push)
            NoteSection(snap.inbox)
        }
        PhoneSection(resumes, push)
        BackupSection(resumes)
        Section(footer = LinkSync.pasteProblem ?: "Linked to $name through ${link.host}.", footerColor = if (LinkSync.pasteProblem != null) C.warn else C.text2) {
            ActionRow("Update now") { LinkSync.kick(ctx) }
            ActionRow("Unlink this phone", C.red) { LinkSync.unlink(ctx) }
        }
    }
}

@Composable
private fun FocusSection(f: Focus) {
    val ctx = LocalContext.current
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val ends = f.endsAt
    if (f.running && !f.paused && ends != null) {
        val owner = LocalLifecycleOwner.current
        // A local tick while the screen is showing; nothing goes over the network.
        LaunchedEffect(ends) { owner.repeatOnLifecycle(Lifecycle.State.STARTED) { while (true) { now = System.currentTimeMillis(); delay(1000) } } }
    }
    val left = if (ends != null && !f.paused) maxOf(0, (ends - now) / 1000) else f.remaining.toLong()
    Section("Focus") {
        // A timer that ran out here counts as stopped until the next sync says otherwise.
        if (f.running && left > 0) {
            ListRow(
                "%d:%02d".format(left / 60, left % 60), titleStyle = F.large.num, titleLines = 1,
                subtitle = if (f.paused) "Paused" else if (f.phase == "rest") "Break" else "Focus",
                trailing = { TextButton("Stop", C.red) { LinkSync.queue(ctx, Sync.focusStop(), 0) } },
            )
        } else {
            val m = f.todayMinutes
            ActionRow("Start 25 min focus") { LinkSync.queue(ctx, Sync.focusStart(25), 0) }
            ListRow("Today", value = "${m / 60}h ${m % 60}m")
            ListRow("Streak", value = "${f.streak} ${if (f.streak == 1) "day" else "days"}")
        }
    }
}

@Composable
private fun NowPlayingSection(m: Media) {
    val ctx = LocalContext.current
    var volume by remember(m.volume) { mutableFloatStateOf(m.volume.toFloat()) }
    fun send(op: org.json.JSONObject) = LinkSync.queue(ctx, op, 0)
    Section("Now playing") {
        ListRow(m.title.ifEmpty { "Nothing playing" }, subtitle = listOf(m.artist, m.app).filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { null })
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            TextButton("Previous") { send(Sync.media("previous")) }
            TextButton(if (m.playing) "Pause" else "Play") { send(Sync.media("toggle")) }
            TextButton("Next") { send(Sync.media("next")) }
        }
        SliderRow("Volume", volume, 0f..100f, { volume = it }, "${volume.roundToInt()}%", step = 1f, onDone = { send(Sync.volume(volume.roundToInt())) })
    }
}

/** What this phone shares with the Mac. Each switch explains itself first when Android still has to allow it. */
@Composable
private fun PhoneSection(resumes: Int, push: (String) -> Unit) {
    val ctx = LocalContext.current
    val prefs = remember { Phone.prefs(ctx) }
    var notifyOn by remember { mutableStateOf(Phone.notifyOn(ctx)) }
    var textsOn by remember { mutableStateOf(prefs.getBoolean("textsOn", false)) }
    var access by remember { mutableStateOf(Phone.notifyAccess(ctx)) }
    var smsOk by remember { mutableStateOf(Phone.smsAllowed(ctx)) }
    // Asked Android and it said no: maybe "restricted settings", which sideloaded apps get.
    var notifyTried by remember { mutableStateOf(false) }
    var smsTried by remember { mutableStateOf(false) }
    var said by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(said) { if (said != null) { delay(2500); said = null } }
    LaunchedEffect(resumes) {
        access = Phone.notifyAccess(ctx)
        smsOk = Phone.smsAllowed(ctx)
        // Allowed in Settings since: start watching, and post if they changed.
        if (textsOn && smsOk) { Phone.watchTexts(ctx); Phone.textsChanged(ctx) }
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        smsOk = Phone.smsAllowed(ctx)
        smsTried = true
        if (smsOk) Phone.setTexts(ctx, true)
    }
    val apps = remember(resumes, notifyOn) { Phone.apps(ctx).size }

    Section("This phone", said ?: "Your Mac also shows this phone's battery. Everything goes only to your Mac, encrypted.") {
        ToggleRow("Notifications on Mac", if (notifyOn && !access) "Needs notification access" else null, notifyOn) {
            notifyOn = !notifyOn
            prefs.edit().putBoolean("notifyOn", notifyOn).apply()
        }
        if (notifyOn) ChevronRow("Choose apps", if (apps == 0) "None" else "$apps") { push("apps") }
        ToggleRow("Texts on Mac", if (textsOn && !smsOk) "Needs permission" else null, textsOn) {
            textsOn = !textsOn
            if (!textsOn || smsOk) Phone.setTexts(ctx, textsOn) else prefs.edit().putBoolean("textsOn", true).apply()
        }
        ActionRow("Send clipboard to Mac") { said = Phone.sendClipboard(ctx) }
    }
    if (notifyOn && !access) Section(
        "Notifications on Mac",
        "Deck sends notifications from the apps you choose to your Mac. Android asks you to allow notification access for Deck first.",
    ) {
        ActionRow("Allow notification access") { notifyTried = true; ctx.startActivity(Phone.notifySettings(ctx)) }
        if (notifyTried) RestrictedHint()
    }
    if (textsOn && !smsOk) Section(
        "Texts on Mac",
        "Read and answer your texts on your Mac. Deck reads your texts and contact names on this phone and sends texts you write on the Mac. They go only to your Mac.",
    ) {
        ActionRow("Allow texts and contacts") { ask.launch(Phone.smsPermissions) }
        if (smsTried) RestrictedHint()
    }
}

/** Photos and videos to the home server, as plain files. Explains itself before Android asks for the photos. */
@Composable
private fun BackupSection(resumes: Int) {
    val ctx = LocalContext.current
    var on by remember { mutableStateOf(Backup.photosOn(ctx)) }
    var all by remember { mutableStateOf(Backup.allPhotos(ctx)) }
    var some by remember { mutableStateOf(Backup.somePhotos(ctx)) }
    var tried by remember { mutableStateOf(false) }
    var said by remember { mutableStateOf<String?>(null) }
    var counted by remember { mutableStateOf<Tally?>(null) }
    LaunchedEffect(said) { if (said != null) { delay(2500); said = null } }
    val running = Backup.live
    // Counts again on every return to the app and when a run ends; while one runs, it reports its own progress.
    LaunchedEffect(resumes, on, all, some, running == null) {
        all = Backup.allPhotos(ctx)
        some = Backup.somePhotos(ctx)
        if (on && running == null && (all || some)) counted = withContext(Dispatchers.IO) { runCatching { Backup.tally(ctx) }.getOrNull() }
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        all = Backup.allPhotos(ctx)
        some = Backup.somePhotos(ctx)
        tried = true
        if (all || some) Backup.setPhotos(ctx, true)
    }
    val see = all || some
    Section("Home server backup", said ?: "On Wi-Fi while charging. Saved as normal files in ~/Backups/Deck on your home server.") {
        ToggleRow("Back up photos automatically", if (on && !see) "Needs permission" else null, on) {
            on = !on
            Backup.setPhotos(ctx, on)
        }
        if (on && see) {
            val t = running ?: counted
            val problem = Backup.problem
            val line = when {
                problem != null -> problem
                t == null -> "Counting…"
                t.done >= t.total -> "Up to date"
                else -> "Backed up ${"%,d".format(t.done)} of ${"%,d".format(t.total)} · ${BackupPlan.bytes(t.left)} to go"
            }
            val waiting = running == null && problem == null && t != null && t.done < t.total
            ListRow(line, subtitle = if (waiting) "Waiting for Wi-Fi and charging" else null, titleColor = if (problem != null) C.warn else C.text)
            if (some) ActionRow("Deck can only see some photos — Allow all") { ask.launch(Backup.photoPermissions) }
            ActionRow("Back up now", enabled = running == null) { said = if (Backup.now(ctx)) "Backing up" else "Waiting for Wi-Fi" }
        }
    }
    if (on && !see) Section(
        "Photo backup",
        "Deck copies your photos and videos to your home server, with their location, oldest first. They go only to your server.",
    ) {
        ActionRow("Allow photos and videos") { ask.launch(Backup.photoPermissions) }
        if (tried) ActionRow("Open Deck's settings") {
            ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null)))
        }
    }
}

/** Android blocks notification access and SMS for apps installed outside an app store until you allow it. */
@Composable
private fun RestrictedHint() {
    val ctx = LocalContext.current
    GreyRow("If Android says it's a restricted setting: App info › ⋮ › Allow restricted settings, then try again.")
    ActionRow("Open App info") { ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null))) }
}

/** Which apps' notifications go to the Mac. None until you pick; common messengers first. */
@Composable
private fun ChooseAppsPage(back: () -> Unit) {
    val ctx = LocalContext.current
    var apps by remember { mutableStateOf<List<Pair<String, String>>?>(null) }
    var on by remember { mutableStateOf(Phone.apps(ctx)) }
    var query by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { apps = withContext(Dispatchers.IO) { Phone.launchable(ctx) } }
    fun flip(p: String) { on = if (p in on) on - p else on + p; Phone.setApps(ctx, on) }
    PushedScreen("Choose apps", back) {
        Section(footer = "Notifications from the apps you turn on also show on your Mac.") { FieldRow(query, { query = it }, "Search") }
        val list = apps ?: return@PushedScreen
        val shown = list.filter { query.isBlank() || it.second.contains(query.trim(), ignoreCase = true) }
        val (suggested, rest) = shown.partition { it.first in Relay.messengers }
        if (suggested.isNotEmpty()) Section("Suggested") { suggested.forEach { (p, name) -> ToggleRow(name, null, p in on) { flip(p) } } }
        Section("All apps") {
            if (rest.isEmpty()) GreyRow("No apps match.")
            rest.forEach { (p, name) -> ToggleRow(name, null, p in on) { flip(p) } }
        }
    }
}

private fun due(ms: Long, hasTime: Boolean): String {
    val t = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
    val day = DateTimeFormatter.ofPattern("EEE d").format(t)
    return if (hasTime) "$day ${timeFmt.format(t)}" else day
}

@Composable
private fun TasksSection(tasks: List<Task>) {
    val ctx = LocalContext.current
    var all by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    fun add() {
        if (text.isBlank()) return
        val p = QuickParse.parse(text, LocalDateTime.now())
        LinkSync.queue(ctx, Sync.taskAdd(p.title, p.start?.atZone(ZoneId.systemDefault())?.toInstant()?.toEpochMilli(), p.hasTime))
        text = ""
    }
    Section("Tasks") {
        if (tasks.isEmpty()) GreyRow("No tasks left.")
        for (t in if (all) tasks else tasks.take(5)) {
            val ring = C.text3
            ListRow(
                t.title, value = t.due?.let { due(it, t.hasTime) }, start = 4.dp,
                leading = {
                    Box(Modifier.size(48.dp).tap({ LinkSync.queue(ctx, Sync.taskDone(t.id)) }, Role.Checkbox, dim = true, label = "Done"), contentAlignment = Alignment.Center) {
                        Box(Modifier.size(22.dp).border(1.5.dp, ring, CircleShape))
                    }
                },
            )
        }
        if (tasks.size > 5) ActionRow(if (all) "Show less" else "Show all ${tasks.size}") { all = !all }
        FieldRow(text, { text = it }, "Add a task", onDone = ::add, action = "Add", actionColor = if (text.isNotBlank()) C.tint else null)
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
        if (up.isEmpty()) GreyRow("No deadlines coming up.")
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
            if (done.isEmpty()) GreyRow("Nothing completed yet.")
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

// "- 16 Nov 2026 at 15:20  call mum" → the time stamp and the words.
private val inboxLine = Regex("^-\\s*(.+?\\bat\\s+\\d{1,2}:\\d{2})\\s+(.*)$")

@Composable
private fun NoteSection(inbox: List<String>) {
    val ctx = LocalContext.current
    var text by remember { mutableStateOf("") }
    fun save() { if (text.isNotBlank()) { LinkSync.queue(ctx, Sync.note(text.trim())); text = "" } }
    Section("Note") {
        FieldRow(text, { text = it }, "Jot a note", onDone = ::save, action = "Add", actionColor = if (text.isNotBlank()) C.tint else null)
        for (line in inbox.takeLast(3)) {
            val m = inboxLine.find(line)
            ListRow(m?.groupValues?.get(2) ?: line.removePrefix("- "), subtitle = m?.groupValues?.get(1), titleLines = 3)
        }
    }
}

/** A scanned or tapped link, shown before it's used. */
@Composable
private fun ConfirmLink(p: Link, replacing: Boolean) {
    val ctx = LocalContext.current
    TabScreen("Mac", "Link this phone?") {
        Section(footer = if (replacing) "This replaces the Mac it's linked to now. Only link a code you just scanned from Deck on your Mac."
                         else "Only link a code you just scanned from Deck on your Mac.") {
            ListRow(p.name, subtitle = "Mailbox: ${p.host}")
            ActionRow("Link") { LinkSync.toConfirm = null; LinkSync.open(ctx, p) }
            ActionRow("Cancel", C.red) { LinkSync.toConfirm = null }
        }
    }
}

/** Not linked yet: paste or scan the link, and how to get it. */
@Composable
private fun LinkScreen(push: (String) -> Unit) {
    val ctx = LocalContext.current
    var text by remember { mutableStateOf("") }
    fun link() { if (text.isNotBlank() && LinkSync.open(ctx, text)) text = "" }
    TabScreen("Mac", "Not linked") {
        Section(footer = "See your Mac's focus timer, tasks, deadlines and notes here.") {
            ChevronRow("How to link") { push("linkHelp") }
        }
        Section(
            "Link",
            LinkSync.pasteProblem ?: "Scan the code on your Mac with the camera, or paste its link.",
            if (LinkSync.pasteProblem != null) C.warn else C.text2,
        ) {
            FieldRow(text, { text = it; LinkSync.pasteProblem = null }, "deck://link?…", KeyboardType.Uri, onDone = ::link)
            ActionRow("Link your Mac", enabled = text.isNotBlank(), onClick = ::link)
        }
    }
}

@Composable
private fun LinkHelpPage(back: () -> Unit) = PushedScreen("Link your Mac", back) {
    Section("On your Mac", "Your phone and Mac talk through a mailbox on your home server.") {
        StepRow(1, "Open Deck › Settings › Phone.")
        StepRow(2, "Set up the mailbox, once: paste the server link from your home server.")
        StepRow(3, "Click Link a phone.")
        StepRow(4, "Scan the code with this phone's camera, or paste the link on the Mac tab.")
    }
}
