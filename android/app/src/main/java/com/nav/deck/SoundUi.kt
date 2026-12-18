package com.nav.deck

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nav.deck.tuner.AppGraph
import com.nav.deck.tuner.DebugLog
import com.nav.deck.tuner.EqBands
import com.nav.deck.tuner.OutputDevice
import com.nav.deck.tuner.OutputDeviceTracker
import com.nav.deck.tuner.SessionInfo
import com.nav.deck.tuner.TunerService
import com.nav.deck.tuner.TunerSettings
import com.nav.deck.tuner.TunerState
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/** Everything the Sound tab shows, for the output playing right now. */
private class SoundState(val s: TunerSettings, val device: OutputDevice, val running: Boolean, val sessions: List<SessionInfo>) {
    val profile = s.profileFor(device)
    val params = s.paramsFor(device)
    val preset = s.presetById(profile.presetId)
    val on = s.enabled && running
}

@Composable
private fun soundState(): SoundState {
    val ctx = LocalContext.current
    val s by remember { AppGraph.settings(ctx) }.state.collectAsState()
    val device by TunerState.outputDevice.collectAsState()
    val running by TunerState.serviceRunning.collectAsState()
    val sessions by TunerState.sessions.collectAsState()
    return SoundState(s, device, running, sessions)
}

/** Off stops the service too, so nothing runs or shows a notification. The notification's Pause only bypasses. */
private fun setOn(ctx: Context, on: Boolean) {
    AppGraph.settings(ctx).setEnabled(on)
    if (on) TunerService.start(ctx) else TunerService.stop(ctx)
}

private fun presetLine(st: SoundState): String {
    val boost = st.params.boostDb.takeIf { it > 0f }?.let { " · Boost ${formatDb(it)} dB" }.orEmpty()
    return (st.preset?.name ?: "Custom") + boost
}

/** The Sound tab: on/off for this device, the curve, presets, levels, apps and devices; setup and diagnostics one tap deeper. */
@Composable
fun SoundTab(resumes: Int, page: String?, push: (String) -> Unit, back: () -> Unit) {
    when (page) {
        "keepRunning" -> return KeepRunningPage(resumes, back)
        "diagnostics" -> return DiagnosticsPage(back)
    }
    val ctx = LocalContext.current
    val repo = remember { AppGraph.settings(ctx) }
    val st = soundState()
    // While it's off nothing follows the output, so look once to show and edit the right device.
    LaunchedEffect(resumes, st.running) { if (!st.running) TunerState.outputDevice.value = currentOutput(ctx) }
    val batteryOk = remember(resumes) { ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName) }

    val active = st.sessions.filter { it.attached && it.hasControl }
    val (status, statusColor) = when {
        !st.running -> "Off" to C.text2
        !st.s.enabled -> "Paused" to C.text2
        active.isNotEmpty() -> "Playing through " + active.joinToString(", ") { it.appLabel } to C.tint
        else -> "On · waiting for music" to C.text2
    }
    val loud = st.params.boostDb > EqBands.BOOST_WARNING_DB

    TabScreen("Sound", status, statusColor) {
        Section(footer = if (!st.on && st.s.profiles.isEmpty()) "An equalizer and volume boost for music apps." else null) {
            ToggleRow(st.device.name, presetLine(st), st.on) { setOn(ctx, !st.on) }
        }
        if (st.s.enabled) NotificationSection(resumes, firstTime = true)
        Presets(st) {
            Box(Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 12.dp)) { EqEditor(st.params.bandsDb, st.on, repo::setBand) }
        }
        Section("Levels", if (loud) "Above +6 dB. Keep the volume down and take breaks." else null, C.warn) {
            SliderRow("Preamp", st.params.preampDb, EqBands.PREAMP_MIN_DB..EqBands.PREAMP_MAX_DB, repo::setPreamp, "${formatDb(st.params.preampDb)} dB", st.on)
            SliderRow("Boost", st.params.boostDb, 0f..EqBands.BOOST_MAX_DB, repo::setBoost, "${formatDb(st.params.boostDb)} dB", st.on, warn = loud)
        }
        Apps(st)
        Devices(st)
        Section {
            ChevronRow("Keep running", if (batteryOk) null else "Check", C.warn) { push("keepRunning") }
            ChevronRow("Diagnostics") { push("diagnostics") }
        }
    }
}

/** The curve, then the preset menu and saving. */
@Composable
private fun Presets(st: SoundState, curve: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val repo = AppGraph.settings(ctx)
    var saving by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var confirmDelete by remember(st.preset?.id) { mutableStateOf(false) }
    val taken = st.s.allPresets.any { it.name.equals(name.trim(), ignoreCase = true) }
    fun save() {
        if (name.isBlank() || taken) return
        repo.savePreset(name)
        name = ""; saving = false
    }

    Section(
        "Equalizer",
        if (saving && taken) "You already have a preset with that name." else "Drag a dot. Double-tap a band to reset it.",
        if (saving && taken) C.warn else C.text2,
    ) {
        curve()
        MenuRow("Preset", st.preset?.name ?: "Custom", st.s.allPresets, { it.name }, st.preset) { repo.selectPreset(it) }
        if (saving) {
            FieldRow(name, { name = it.take(32) }, "Name your preset", onDone = ::save, action = "Save", actionColor = if (name.isNotBlank() && !taken) C.tint else null)
            ActionRow("Cancel", C.text2) { saving = false; name = "" }
        } else {
            ActionRow("Save as preset…") { saving = true }
            val own = st.preset?.takeIf { !it.builtIn }
            // Two taps, since there's no undo. Devices using it keep their curve.
            if (own != null) ActionRow(if (confirmDelete) "Tap again to delete" else "Delete preset", C.red) {
                if (confirmDelete) repo.deletePreset(own) else confirmDelete = true
            }
        }
    }
}

@Composable
private fun Apps(st: SoundState) {
    val since by TunerState.unprocessedSince.collectAsState()
    var late by remember { mutableStateOf(false) }
    // One timer per stretch of unprocessed playback; no polling.
    LaunchedEffect(since) {
        late = false
        val s = since ?: return@LaunchedEffect
        delay(maxOf(0L, s + UNPROCESSED_WARNING_MS - System.currentTimeMillis()))
        late = true
    }
    val footer = when {
        late && st.sessions.none { it.attached } -> "Something is playing, but that app doesn't share its audio with equalizers. YouTube, Chrome, games and most video apps don't."
        st.sessions.isEmpty() -> "Already playing? Pause and play again."
        else -> null
    }
    Section("Apps", footer, if (late) C.warn else C.text2) {
        if (st.sessions.isEmpty()) GreyRow("Play music in Spotify, YouTube Music or Poweramp.")
        for (s in st.sessions) {
            val (color, note) = when {
                s.error != null -> C.warn to "Failed"
                !s.hasControl -> C.text2 to "No control"
                else -> C.green to null
            }
            ListRow(s.appLabel, value = note, valueColor = color, titleLines = 1, leading = { Dot(color) })
        }
    }
}

@Composable
private fun Devices(st: SoundState) {
    val ctx = LocalContext.current
    fun line(name: String?, boost: Float) = (name ?: "Custom") + " · Boost ${formatDb(boost)} dB"
    Section("Devices", "Each device keeps its own EQ and boost.") {
        ListRow(st.device.name, subtitle = "Connected · " + line(st.preset?.name, st.params.boostDb))
        for (p in st.s.profiles.values.sortedBy { it.deviceName.lowercase() }.filter { it.deviceKey != st.device.key }) {
            ListRow(
                p.deviceName, subtitle = line(st.s.presetById(p.presetId)?.name, p.boostDb),
                trailing = { TextButton("Forget", C.red) { AppGraph.settings(ctx).forgetProfile(p.deviceKey) } },
            )
        }
    }
}

// MARK: keep running (OxygenOS) and diagnostics, one tap deeper

@Composable
private fun KeepRunningPage(resumes: Int, back: () -> Unit) {
    val ctx = LocalContext.current
    val batteryOk = remember(resumes) { ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName) }
    PushedScreen("Keep running", back) {
        NotificationSection(resumes, firstTime = false)
        Section("Battery", if (batteryOk) null else "Battery saving is on, so OxygenOS may stop the equalizer in the background.", C.warn) {
            if (batteryOk) ListRow("Background use", value = "Allowed")
            else ActionRow("Allow background use") { requestBatteryExemption(ctx) }
        }
        Section("Background activity", "In Battery usage, turn on Allow background activity. Pick Unrestricted if offered.") {
            ActionRow("Open app info") { openAppDetails(ctx) }
        }
        Section("Lock in Recents") {
            GreyRow("Open Recents, tap ⋮ on Deck's card (or long-press it), then Lock.", C.text)
        }
        Section("After a restart") {
            GreyRow("Open Deck once. Android won't start the equalizer by itself.", C.text)
        }
        Section("Quick Settings") {
            GreyRow("Add the Deck EQ tile to turn it on and off from anywhere.", C.text)
        }
    }
}

@Composable
private fun DiagnosticsPage(back: () -> Unit) {
    val ctx = LocalContext.current
    val st = soundState()
    val selfTest by TunerState.selfTest.collectAsState()
    val broadcasts by TunerState.broadcastsReceived.collectAsState()
    val lastBroadcast by TunerState.lastBroadcastAt.collectAsState()
    val players by TunerState.mediaPlayers.collectAsState()
    val log by DebugLog.entries.collectAsState()

    PushedScreen("Diagnostics", back) {
        Section("Self-test", "Sends a session broadcast like a music app would, then attaches to it.") {
            ActionRow("Run self-test") { TunerService.start(ctx, TunerService.ACTION_SELF_TEST) }
            selfTest?.let {
                ListRow(
                    if (it.passed) "Passed" else "Failed", subtitle = it.details, value = clock(it.time),
                    titleColor = if (it.passed) C.green else C.warn, titleLines = 1,
                )
            }
        }
        Section(footer = "A fallback for when the self-test fails. Most Android 10+ builds ignore it. Don't use it with per-app sessions.") {
            ToggleRow("Global output mix", null, st.s.globalMode) { AppGraph.settings(ctx).update { it.copy(globalMode = !it.globalMode) } }
        }
        Section("Status") {
            ListRow("Android", value = "${Build.VERSION.RELEASE} · API ${Build.VERSION.SDK_INT}")
            ListRow("Phone", value = "${Build.MANUFACTURER} ${Build.MODEL}")
            ListRow("Service", value = if (st.running) "Running" else "Stopped")
            ListRow("Output", value = st.device.name)
            ListRow("Broadcasts", value = "$broadcasts" + (lastBroadcast?.let { " · ${clock(it)}" } ?: ""))
            ListRow("Players", value = "$players")
            ListRow("Sessions", value = "${st.sessions.count { it.attached }} of ${st.sessions.size} attached")
            for (s in st.sessions) {
                ListRow(
                    "#${s.sessionId} ${s.packageName}", titleStyle = F.foot, titleLines = 1,
                    subtitle = s.error ?: if (!s.hasControl) "no control" else null, subtitleColor = if (s.error != null) C.warn else C.text2,
                )
            }
        }
        Section("Log") {
            ActionRow("Re-attach all") { TunerService.start(ctx, TunerService.ACTION_REATTACH) }
            ActionRow("Copy log") {
                val text = log.joinToString("\n") { "${clock(it.time)} ${it.level} [${it.tag}] ${it.message}" }
                ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Deck EQ log", text))
            }
            ActionRow("Clear log", C.red) { DebugLog.clear() }
        }
        Section {
            if (log.isEmpty()) GreyRow("Nothing logged yet.")
            else {
                val colors = mapOf(DebugLog.Level.INFO to C.text2, DebugLog.Level.WARN to C.text, DebugLog.Level.ERROR to C.warn)
                // One block, not a row per line: a log is read as a whole.
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    for (e in log.asReversed().take(LOG_LINES)) {
                        Txt("${clock(e.time)}  ${e.message}", TextStyle(fontFamily = F.mono, fontSize = 11.sp, lineHeight = 15.sp), color = colors.getValue(e.level))
                    }
                }
            }
        }
    }
}

/**
 * Explains notifications before Android asks. On the Sound and Mac tabs it can be put off; under Keep running it stays.
 * `why` is the first-time explainer.
 */
@Composable
fun NotificationSection(resumes: Int, firstTime: Boolean, why: String = "Optional. While the equalizer runs, a quiet notification offers Pause and Quit.") {
    val ctx = LocalContext.current
    val repo = remember { AppGraph.settings(ctx) }
    fun granted() = ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    var ok by remember { mutableStateOf(granted()) }
    var asked by remember { mutableStateOf(repo.askedNotifications) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        ok = granted(); asked = true; repo.askedNotifications = true
    }
    LaunchedEffect(resumes) { ok = granted(); asked = repo.askedNotifications }
    if (firstTime && (ok || asked)) return
    val footer = when {
        ok -> null
        !asked -> why
        else -> "Android didn't allow them. Turn them on in Deck's settings."
    }
    Section("Notifications", footer) {
        when {
            ok -> ListRow("Notifications", value = "On")
            !asked -> {
                ActionRow("Allow notifications") { ask.launch(Manifest.permission.POST_NOTIFICATIONS) }
                if (firstTime) ActionRow("Not now", C.text2) { repo.askedNotifications = true; asked = true }
            }
            else -> ActionRow("Open notification settings") { openNotificationSettings(ctx) }
        }
    }
}

// MARK: the curve (from Tuner's EqEditor)

private val GRAPH_HEIGHT = 200.dp
private val V_PAD = 12.dp

/** Full-width 10-band EQ. Drag anywhere in a band's column; double-tap to zero it. The dB readout shows while dragging. */
@Composable
private fun EqEditor(bandsDb: List<Float>, enabled: Boolean, onBandChange: (band: Int, db: Float) -> Unit) {
    val lineColor = if (enabled) C.text else C.text3
    val tint = C.tint
    val grid = C.sep
    val zero = C.text3
    val card = C.card
    val haptics = LocalHapticFeedback.current
    val currentBands by rememberUpdatedState(bandsDb)
    val onChange by rememberUpdatedState(onBandChange)
    var activeBand by remember { mutableIntStateOf(-1) }

    Column(Modifier.fillMaxWidth()) {
        // Always takes its line, so the curve doesn't jump when the readout appears.
        Txt(
            if (activeBand >= 0) "${EqBands.LABELS[activeBand]} Hz  ${formatDb(bandsDb[activeBand])} dB" else " ",
            F.foot.num, Modifier.padding(start = 4.dp), tint, maxLines = 1,
        )
        Box(
            Modifier.fillMaxWidth().height(GRAPH_HEIGHT)
                .pointerInput(Unit) {
                    val pad = V_PAD.toPx()
                    fun bandAt(x: Float) = ((x / size.width) * EqBands.COUNT).toInt().coerceIn(0, EqBands.COUNT - 1)
                    fun dbAt(y: Float): Float {
                        val frac = ((y - pad) / (size.height - 2 * pad)).coerceIn(0f, 1f)
                        val db = EqBands.MAX_DB - frac * (EqBands.MAX_DB - EqBands.MIN_DB)
                        return (db * 2).roundToInt() / 2f
                    }
                    detectDragGestures(
                        onDragStart = { offset ->
                            activeBand = bandAt(offset.x)
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onChange(activeBand, dbAt(offset.y))
                        },
                        onDragEnd = { activeBand = -1 },
                        onDragCancel = { activeBand = -1 },
                        onDrag = { change, _ ->
                            change.consume()
                            if (activeBand >= 0) {
                                val db = dbAt(change.position.y)
                                if (db != currentBands[activeBand]) {
                                    if (db == 0f) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onChange(activeBand, db)
                                }
                            }
                        },
                    )
                }
                .pointerInput(Unit) {
                    fun bandAt(x: Float) = ((x / size.width) * EqBands.COUNT).toInt().coerceIn(0, EqBands.COUNT - 1)
                    detectTapGestures(onDoubleTap = { onChange(bandAt(it.x), 0f) })
                },
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val pad = V_PAD.toPx()
                val zeroY = yFor(0f, pad)
                for (i in 0 until EqBands.COUNT) {
                    val x = columnX(i)
                    drawLine(grid, Offset(x, pad), Offset(x, size.height - pad), 0.5.dp.toPx())
                }
                drawLine(
                    zero, Offset(0f, zeroY), Offset(size.width, zeroY), 1.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 4.dp.toPx())),
                )
                val points = bandsDb.mapIndexed { i, db -> Offset(columnX(i), yFor(db, pad)) }
                drawCurve(points, zeroY, if (enabled) tint else lineColor)
                points.forEachIndexed { i, p ->
                    val active = i == activeBand
                    drawCircle(card, (if (active) 9.dp else 6.dp).toPx(), p)
                    drawCircle(if (active) tint else lineColor, (if (active) 6.dp else 3.5.dp).toPx(), p)
                }
            }
            Row(Modifier.fillMaxSize()) {
                bandsDb.forEachIndexed { i, db ->
                    Box(
                        Modifier.weight(1f).fillMaxSize().semantics {
                            contentDescription = "${EqBands.LABELS[i]} hertz"
                            stateDescription = "${formatDb(db)} decibels"
                            progressBarRangeInfo = ProgressBarRangeInfo(db, EqBands.MIN_DB..EqBands.MAX_DB, 48)
                            setProgress { target ->
                                onChange(i, EqBands.clampBand((target * 2).roundToInt() / 2f))
                                true
                            }
                        },
                    )
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
            EqBands.LABELS.forEachIndexed { i, label ->
                BasicText(
                    label, Modifier.weight(1f),
                    F.caption.num.merge(TextStyle(color = if (i == activeBand) tint else C.text2, textAlign = TextAlign.Center)),
                    maxLines = 1, softWrap = false,
                )
            }
        }
    }
}

private fun DrawScope.columnX(i: Int) = size.width * (i + 0.5f) / EqBands.COUNT

private fun DrawScope.yFor(db: Float, pad: Float): Float {
    val frac = (EqBands.MAX_DB - db) / (EqBands.MAX_DB - EqBands.MIN_DB)
    return pad + frac * (size.height - 2 * pad)
}

/** Catmull-Rom spline through the points, extended flat to both edges, with a faint fill to 0 dB. */
private fun DrawScope.drawCurve(points: List<Offset>, zeroY: Float, color: Color) {
    val width = size.width
    val pts = buildList {
        add(Offset(0f, points.first().y))
        addAll(points)
        add(Offset(width, points.last().y))
    }
    val curve = Path().apply {
        moveTo(pts[0].x, pts[0].y)
        for (i in 0 until pts.size - 1) {
            val p0 = pts[maxOf(i - 1, 0)]
            val p1 = pts[i]
            val p2 = pts[i + 1]
            val p3 = pts[minOf(i + 2, pts.size - 1)]
            cubicTo(
                p1.x + (p2.x - p0.x) / 6f, p1.y + (p2.y - p0.y) / 6f,
                p2.x - (p3.x - p1.x) / 6f, p2.y - (p3.y - p1.y) / 6f,
                p2.x, p2.y,
            )
        }
    }
    val fill = Path().apply {
        addPath(curve)
        lineTo(width, zeroY)
        lineTo(0f, zeroY)
        close()
    }
    drawPath(fill, Brush.verticalGradient(listOf(color.copy(alpha = 0.14f), Color.Transparent, color.copy(alpha = 0.14f))))
    drawPath(curve, color, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round))
}

fun formatDb(db: Float): String = when {
    db > 0f -> "+" + String.format(Locale.US, "%.1f", db).removeSuffix(".0")
    db < 0f -> String.format(Locale.US, "%.1f", db).removeSuffix(".0")
    else -> "0"
}

private const val UNPROCESSED_WARNING_MS = 20_000L
private const val LOG_LINES = 150
private val clockFmt = DateTimeFormatter.ofPattern("HH:mm:ss")
private fun clock(ms: Long) = clockFmt.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))

// MARK: system screens (from Tuner's SystemStatus)

private fun currentOutput(ctx: Context): OutputDevice = runCatching {
    OutputDeviceTracker.pick(ctx.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS))
}.getOrDefault(OutputDevice.SPEAKER)

@SuppressLint("BatteryLife") // The equalizer's whole job is to keep running; the user taps this.
private fun requestBatteryExemption(ctx: Context) {
    val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
    if (!launch(ctx, direct)) launch(ctx, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
}

private fun openAppDetails(ctx: Context) {
    launch(ctx, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")))
}

private fun openNotificationSettings(ctx: Context) {
    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
    if (!launch(ctx, intent)) openAppDetails(ctx)
}

private fun launch(ctx: Context, intent: Intent): Boolean = try {
    ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    true
} catch (e: ActivityNotFoundException) {
    DebugLog.w("Setup", "No activity for ${intent.action}", e)
    false
} catch (e: SecurityException) {
    DebugLog.w("Setup", "Not allowed to open ${intent.action}", e)
    false
}
