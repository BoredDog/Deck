package com.nav.deck

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.Lifecycle
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.nav.deck.tuner.AppGraph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.Instant
import kotlin.math.roundToInt

fun batteryOk(ctx: android.content.Context) = ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)

/** More: your Mac, Sound, backup, Smart polish, setup and about, each one tap deeper. */
@Composable
fun MoreTab(resumes: Int, page: String?, push: (String) -> Unit, back: () -> Unit) {
    when (page) {
        "mac" -> return YourMacPage(resumes, push, back)
        "linkHelp" -> return LinkHelpPage(back)
        "apps" -> return ChooseAppsPage(back)
        "liveApps" -> return ChooseAppsPage(back, live = true)
        "sound", "keepRunning", "diagnostics" -> return SoundTab(resumes, page.takeIf { it != "sound" }, push, back)
        "backup" -> return PushedScreen("Home server backup", back) { BackupSection(resumes, push) }
        "backupAlbums" -> return BackupAlbumsPage(back)
        "polish" -> return SmartPolishPage(back)
        "remote" -> return RemotePage(back)
        "setup" -> return SetupPage(resumes, push, back)
        "about" -> return AboutPage(back)
    }
    val ctx = LocalContext.current
    val linked = remember(LinkSync.version) { LinkSync.link(ctx) != null }
    val heard = remember(LinkSync.version, resumes) { LinkSync.heard(ctx) }
    val todo = remember(resumes, LinkSync.version) { setup(ctx).count { it.needed && !it.done } }
    val sound = remember(resumes) { AppGraph.settings(ctx).state.value.enabled }
    val store = remember { CalendarStore(ctx.contentResolver) }
    val prefs = remember { Phone.prefs(ctx) }
    var saved by remember { mutableStateOf(prefs.getLong("calendar", -1)) }
    var cals by remember { mutableStateOf(emptyList<Cal>()) }
    LaunchedEffect(resumes) { cals = withContext(Dispatchers.IO) { runCatching { store.writable() }.getOrDefault(emptyList()) } }
    val cal = CalendarStore.pick(cals, saved)
    TabScreen("More", null) {
        Section {
            ChevronRow("Your Mac", when {
                !linked -> "Not linked"
                LinkSync.problem != null -> "Can't reach"
                heard == null -> "Waiting"
                else -> "Linked"
            }, if (linked && LinkSync.problem != null) C.warn else C.text2) { push("mac") }
            if (linked) ChevronRow("Remote") { push("remote") }
            ChevronRow("Sound", if (sound) "On" else "Off") { push("sound") }
            ChevronRow("Home server backup", if (Backup.photosOn(ctx)) "On" else "Off") { push("backup") }
            ChevronRow("Smart polish", when { SmartPolish.ready(ctx) -> "On"; SmartPolish.isOn(ctx) -> "Not set up"; else -> "Off" }) { push("polish") }
            if (cals.size > 1 || (cal == null && cals.isNotEmpty())) {
                MenuRow("Quick add calendar", cal?.label ?: "Choose", cals, { it.label }, cal, dot = { c -> c.color?.let { androidx.compose.ui.graphics.Color(it) } }) {
                    saved = it.id
                    prefs.edit().putLong("calendar", it.id).apply()
                }
            }
        }
        Section {
            ChevronRow("Set up Deck", if (todo == 0) "Done" else "$todo to do", if (todo > 0) C.warn else C.text2) { push("setup") }
            ChevronRow("About") { push("about") }
        }
    }
}

/** The link: status, keep-running warning, focus, now playing, what this phone shares, unlink. */
@Composable
private fun YourMacPage(resumes: Int, push: (String) -> Unit, back: () -> Unit) {
    val ctx = LocalContext.current
    val version = LinkSync.version
    val link = remember(version) { LinkSync.link(ctx) }
    val snap = remember(version) { link?.let { LinkSync.view(ctx) } }
    LinkSync.toConfirm?.let { p -> return ConfirmLink(p, replacing = link != null, back) }
    if (link == null) return LinkScreen(push, back)

    val name = snap?.mac?.ifEmpty { null } ?: link.name
    val heard = LinkSync.heard(ctx)
    val problem = LinkSync.problem
    val status = problem ?: heard?.let { "Updated ${Moodle.ago(it, Instant.now())}" } ?: "Waiting for your Mac"
    val battery = remember(resumes) { batteryOk(ctx) }
    PushedScreen("Your Mac", back) {
        Section(footer = LinkSync.pasteProblem ?: "Linked through ${link.host}.", footerColor = if (LinkSync.pasteProblem != null) C.warn else C.text2) {
            ListRow(name, subtitle = status, subtitleColor = if (problem != null) C.warn else C.text2,
                leading = { Dot(if (problem == null && heard != null) C.live else C.warn, 10.dp) })
            ActionRow("Update now") { LinkSync.kick(ctx) }
            ActionRow("Link again") { scanMacCode(ctx) }
        }
        if (!battery) Section(footer = "Android is saving battery on Deck, so it may stop the connection and your Mac's changes arrive late.", footerColor = C.warn) {
            ChevronRow("Keep Deck connected", "Fix", C.warn) { push("keepRunning") }
        }
        NotificationSection(resumes, firstTime = true, why = "Optional. Reminders, texts sent from your Mac, things it shares and Find my phone show as notifications.")
        if (snap != null) {
            FocusSection(snap.focus)
            QuietSection(resumes)
            snap.media?.let { NowPlayingSection(it) }
            MacLookSection(snap.locked)
        }
        if (snap?.near == true) NearSection(resumes)
        PhoneSection(resumes, push)
        FindSection(resumes, push)
        // Android needs a notification to keep the connection open; turning its channel off hides it and the connection stays.
        Section(footer = "Deck keeps running; only the notification goes.") {
            ActionRow("Hide the status notification") {
                ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                    .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID, Status.CHANNEL))
            }
        }
        Section { ActionRow("Unlink this phone", C.red) { LinkSync.unlink(ctx) } }
    }
}

/** One line of the setup checklist. `needed` ones count as "to do" in More; the rest are optional. */
private class Step(val title: String, val done: Boolean, val needed: Boolean, val why: String, val fix: String)

private fun granted(ctx: android.content.Context, vararg p: String) = p.all { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

private fun setup(ctx: android.content.Context) = listOf(
    Step("Calendar", granted(ctx, Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR), true, "Quick add and your day", "calendar"),
    Step("Notifications", granted(ctx, Manifest.permission.POST_NOTIFICATIONS), true, "Reminders and what your Mac sends", "notifications"),
    Step("Background use", batteryOk(ctx), true, "Keeps the link to your Mac running", "battery"),
    Step("Link your Mac", LinkSync.link(ctx) != null, true, "Reminders, notes and deadlines", "mac"),
    Step("Texts on Mac", Phone.textsOn(ctx), false, "Optional", "mac"),
    Step("Photo backup", Backup.photosOn(ctx), false, "Optional", "backup"),
    Step("Smart polish model", SmartPolish.ready(ctx), false, "Optional", "polish"),
)

/** Set up Deck: what's done (ticked) and a Fix button for the rest. */
@Composable
private fun SetupPage(resumes: Int, push: (String) -> Unit, back: () -> Unit) {
    val ctx = LocalContext.current
    var version by remember { mutableStateOf(0) }
    var tried by remember { mutableStateOf(emptySet<String>()) }
    val steps = remember(resumes, version, LinkSync.version) { setup(ctx) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { version++ }
    fun settings() = ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null)))
    fun fix(s: Step) {
        val perms = when (s.fix) {
            "calendar" -> arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
            "notifications" -> arrayOf(Manifest.permission.POST_NOTIFICATIONS)
            else -> null
        }
        when {
            perms != null && s.fix in tried -> if (s.fix == "notifications") openNotificationSettings(ctx) else settings()
            perms != null -> { tried = tried + s.fix; ask.launch(perms) }
            s.fix == "battery" -> requestBatteryExemption(ctx)
            else -> push(s.fix)
        }
    }
    PushedScreen("Set up Deck", back) {
        Section(footer = "Everything stays on this phone, your Mac and your home server.") {
            for (s in steps) ListRow(
                s.title, subtitle = s.why,
                leading = { Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) { Dot(if (s.done) C.live else C.text3, if (s.done) 8.dp else 6.dp) } },
                trailing = { if (!s.done) TextButton(if (s.needed) "Fix" else "Set up") { fix(s) } },
            )
        }
    }
}

@Composable
private fun AboutPage(back: () -> Unit) {
    val ctx = LocalContext.current
    val version = remember { runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "" }
    PushedScreen("About", back) {
        Section {
            ListRow("Deck", value = version)
        }
        Section("Shortcuts") {
            GreyRow("Home screen: touch and hold an empty spot › Widgets › Deck, for what's next and Quick add.", C.text)
            GreyRow("Quick Settings: swipe down twice › edit (pencil) › drag in Quick add and Scan.", C.text)
        }
    }
}

@Composable
private fun FocusSection(f: Focus) {
    val ctx = LocalContext.current
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    if (f.running && !f.paused) {
        val owner = LocalLifecycleOwner.current
        // A local tick while the screen is showing; nothing goes over the network.
        LaunchedEffect(f) { owner.repeatOnLifecycle(Lifecycle.State.STARTED) { while (true) { now = SystemClock.elapsedRealtime(); delay(1000) } } }
    }
    val left = f.left(now)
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
        Row(Modifier.fillMaxWidth()) {
            MediaKey("previous", "Previous", Modifier.weight(1f)) { send(Sync.media("previous")) }
            MediaKey(if (m.playing) "pause" else "play", if (m.playing) "Pause" else "Play", Modifier.weight(1f)) { send(Sync.media("toggle")) }
            MediaKey("next", "Next", Modifier.weight(1f)) { send(Sync.media("next")) }
        }
        SliderRow("Volume", volume, 0f..100f, { volume = it }, "${volume.roundToInt()}%", step = 1f, onDone = { send(Sync.volume(volume.roundToInt())) })
    }
}

/** A centred media glyph (previous, play, pause, next) drawn as a vector, 48dp tall. */
@Composable
fun MediaKey(kind: String, label: String, modifier: Modifier, onClick: () -> Unit) {
    val tint = C.tint
    Box(modifier.tap(onClick, dim = true).height(48.dp).semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(20.dp)) {
            val w = size.width; val h = size.height; val bar = w * 0.16f
            fun tri(from: Float, to: Float) = drawPath(Path().apply { moveTo(from, 0f); lineTo(to, h / 2); lineTo(from, h); close() }, tint)
            when (kind) {
                "play" -> tri(w * 0.15f, w * 0.95f)
                "pause" -> { drawRect(tint, Offset(w * 0.2f, 0f), Size(w * 0.2f, h)); drawRect(tint, Offset(w * 0.6f, 0f), Size(w * 0.2f, h)) }
                "previous" -> { drawRect(tint, Offset(0f, 0f), Size(bar, h)); tri(w, bar) }
                else -> { tri(0f, w - bar); drawRect(tint, Offset(w - bar, 0f), Size(bar, h)) }
            }
        }
    }
}

/** What this phone shares with the Mac. Each switch explains itself first when Android still has to allow it. */
@Composable
private fun PhoneSection(resumes: Int, push: (String) -> Unit) {
    val ctx = LocalContext.current
    val prefs = remember { Phone.prefs(ctx) }
    var notifyOn by remember { mutableStateOf(Phone.notifyOn(ctx)) }
    var textsOn by remember { mutableStateOf(prefs.getBoolean("textsOn", false)) }
    var callsOn by remember { mutableStateOf(Phone.callsOn(ctx)) }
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
        ToggleRow("Calls on Mac", if (callsOn && !access) "Needs notification access" else null, callsOn) {
            callsOn = !callsOn
            prefs.edit().putBoolean("callsOn", callsOn).apply()
        }
        ActionRow("Send clipboard to Mac") { said = Phone.sendClipboard(ctx) }
    }
    if ((notifyOn || callsOn) && !access) Section(
        if (notifyOn) "Notifications on Mac" else "Calls on Mac",
        if (notifyOn) "Deck sends notifications from the apps you choose to your Mac. Android asks you to allow notification access for Deck first."
        else "Deck shows who is calling on your Mac, and answers or declines from there. Android asks you to allow notification access for Deck first.",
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
private fun BackupSection(resumes: Int, push: (String) -> Unit) {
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
        if (on && running == null) withContext(Dispatchers.IO) { Backup.recheck(ctx) }
        if (on && running == null && (all || some)) counted = withContext(Dispatchers.IO) { runCatching { Backup.tally(ctx) }.getOrNull() }
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        all = Backup.allPhotos(ctx)
        some = Backup.somePhotos(ctx)
        tried = true
        if (all || some) Backup.setPhotos(ctx, true)
    }
    val see = all || some
    Section("Home server backup", said ?: "Automatic backups run on Wi-Fi while charging. Saved as normal files in ~/Backups/Deck on your home server.") {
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
            if (problem == null && t != null && t.total > 0 && t.done < t.total) DotProgress(t.done.toFloat() / t.total, "Backup progress")
            val skipped = Backup.skipped(ctx).size
            ChevronRow("Albums", if (skipped == 0) "All" else "$skipped skipped") { push("backupAlbums") }
            if (some) ActionRow("Deck can only see some photos — Allow all") { ask.launch(Backup.photoPermissions) }
            ActionRow("Back up now", enabled = running == null) { said = if (Backup.now(ctx)) "Backing up" else "Waiting for a connection" }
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
private fun ChooseAppsPage(back: () -> Unit, live: Boolean = false) {
    val ctx = LocalContext.current
    var apps by remember { mutableStateOf<List<Pair<String, String>>?>(null) }
    var on by remember { mutableStateOf(if (live) Phone.liveApps(ctx) else Phone.apps(ctx)) }
    var query by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { apps = withContext(Dispatchers.IO) { Phone.launchable(ctx) } }
    fun flip(p: String) { on = if (p in on) on - p else on + p; if (live) Phone.setLiveApps(ctx, on) else Phone.setApps(ctx, on) }
    PushedScreen(if (live) "Live apps" else "Choose apps", back) {
        Section(footer = if (live) "Ongoing notifications of these apps (a delivery, a ride, a timer) show on your Mac's Island while they last."
                         else "Notifications from the apps you turn on also show on your Mac.") { FieldRow(query, { query = it }, "Search") }
        val list = apps ?: return@PushedScreen
        val shown = list.filter { query.isBlank() || it.second.contains(query.trim(), ignoreCase = true) }
        val (suggested, rest) = shown.partition { it.first in (if (live) Relay.liveSuggested else Relay.messengers) }
        if (suggested.isNotEmpty()) Section("Suggested") { suggested.forEach { (p, name) -> ToggleRow(name, null, p in on) { flip(p) } } }
        Section("All apps") {
            if (rest.isEmpty()) GreyRow("No apps match.")
            rest.forEach { (p, name) -> ToggleRow(name, null, p in on) { flip(p) } }
        }
    }
}

/** A scanned or tapped link, shown before it's used. */
@Composable
private fun ConfirmLink(p: Link, replacing: Boolean, back: () -> Unit) {
    val ctx = LocalContext.current
    PushedScreen("Link this phone?", back) {
        Section(footer = if (replacing) "This replaces the Mac it's linked to now. Only link a code you just scanned from Deck on your Mac."
                         else "Only link a code you just scanned from Deck on your Mac.") {
            ListRow(p.name, subtitle = "Mailbox: ${p.host}")
            ActionRow("Link") {
                LinkSync.toConfirm = null
                LinkSync.open(ctx, p)
                // The link only works while Deck may run in the background: Android asks once.
                if (!batteryOk(ctx)) requestBatteryExemption(ctx)
            }
            ActionRow("Cancel", C.red) { LinkSync.toConfirm = null }
        }
    }
}

/** Play services' QR scanner; the code goes through the same confirm screen as a tapped deck://link. */
private fun scanMacCode(ctx: android.content.Context) {
    val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
    GmsBarcodeScanning.getClient(ctx, options).startScan()
        .addOnSuccessListener { code ->
            val p = code.rawValue?.let(Link::parse)
            LinkSync.toConfirm = p
            LinkSync.pasteProblem = if (p == null) LinkSync.BAD_LINK else null
        }
        .addOnFailureListener { LinkSync.pasteProblem = "Couldn't open the scanner. Paste the link instead." }
}

/** Not linked yet: paste or scan the link, and how to get it. */
@Composable
private fun LinkScreen(push: (String) -> Unit, back: () -> Unit) {
    val ctx = LocalContext.current
    var text by remember { mutableStateOf("") }
    fun link() { if (text.isNotBlank() && LinkSync.open(ctx, text)) text = "" }
    PushedScreen("Your Mac", back) {
        Section {
            ChevronRow("How to link") { push("linkHelp") }
        }
        Section(
            "Link",
            LinkSync.pasteProblem ?: "Scan the code on your Mac with the camera, or paste its link.",
            if (LinkSync.pasteProblem != null) C.warn else C.text2,
        ) {
            ActionRow("Scan Mac's code") { scanMacCode(ctx) }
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
        StepRow(4, "Scan the code with this phone's camera, or paste the link under More › Your Mac.")
    }
}

/** Live activities and Find my phone: each permission is asked on its own, step by step, with its state shown. */
@Composable
private fun FindSection(resumes: Int, push: (String) -> Unit) {
    val ctx = LocalContext.current
    var fine by remember { mutableStateOf(Find.fine(ctx)) }
    var bg by remember { mutableStateOf(Find.background(ctx)) }
    LaunchedEffect(resumes) { fine = Find.fine(ctx); bg = Find.background(ctx) }
    val askFine = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { fine = it[Manifest.permission.ACCESS_FINE_LOCATION] == true }
    // Android sends this one to Settings ("Allow all the time"); it only works after the precise location is allowed.
    val askBg = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { bg = it }
    Section("Find my phone", "Your Mac can ask where this phone is. Deck answers only your Mac, encrypted, and nothing is kept.") {
        ListRow("Location", value = if (fine) "Allowed" else "Not allowed", valueColor = if (fine) C.live else C.warn)
        if (!fine) ActionRow("Allow location") { askFine.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)) } // Android 12+ ignores a fine-only ask
        else {
            ListRow("In the background", value = if (bg) "Allowed" else "Not allowed", valueColor = if (bg) C.live else C.warn)
            if (!bg) ActionRow("Allow all the time") { askBg.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION) }
        }
    }
    Section("Live on Mac", "Deliveries, rides and timers show on your Mac's Island while they run. Needs notification access (Notifications on Mac).") {
        ChevronRow("Live apps", "${Phone.liveApps(ctx).size}") { push("liveApps") }
    }
}

/** Albums to back up; a switched-off album never leaves the phone. */
@Composable
private fun BackupAlbumsPage(back: () -> Unit) {
    val ctx = LocalContext.current
    var albums by remember { mutableStateOf<List<Triple<String, String, Int>>?>(null) }
    var skip by remember { mutableStateOf(Backup.skipped(ctx)) }
    LaunchedEffect(Unit) { albums = withContext(Dispatchers.IO) { runCatching { Backup.albums(ctx) }.getOrDefault(emptyList()) } }
    PushedScreen("Albums", back) {
        Section(footer = "Photos already on the server stay there.") {
            val list = albums
            when {
                list == null -> GreyRow("Counting…")
                list.isEmpty() -> EmptyRow("No albums.")
                else -> list.forEach { (id, name, count) ->
                    ToggleRow(name, "%,d".format(count), id !in skip) {
                        Backup.setSkipped(ctx, id, id !in skip)
                        skip = Backup.skipped(ctx)
                    }
                }
            }
        }
    }
}
