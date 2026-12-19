package com.nav.deck

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import android.content.Context
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibratorManager
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.awaitCancellation
import org.json.JSONObject
import kotlin.math.roundToInt

private val modes = listOf("Music", "Slides", "Trackpad", "Keyboard")

/** More › Remote: your Mac's music, slides, pointer and keyboard. Connects directly on the same Wi-Fi only while it shows. */
@Composable
fun RemotePage(back: () -> Unit) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var mode by rememberSaveable { mutableStateOf(modes[0]) }
    LaunchedEffect(Unit) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            DirectLink.open(ctx)
            try { awaitCancellation() } finally { DirectLink.close() }
        }
    }
    val direct = DirectLink.state == DirectLink.State.CONNECTED
    val note = when {
        mode == "Music" -> null
        direct && !DirectLink.access -> "On your Mac, allow Accessibility for Deck in Settings › Phone." to C.warn
        mode == "Slides" -> null
        DirectLink.state == DirectLink.State.AWAY -> "Trackpad and keyboard need your phone on the same Wi-Fi as your Mac." to C.text2
        !direct -> "Looking for your Mac on this Wi-Fi…" to C.text2
        else -> null
    }
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        NavBar("Remote", back)
        Segmented(modes, mode, { it }) { mode = it }
        note?.let { (text, color) -> Txt(text, F.foot, Modifier.padding(horizontal = 20.dp, vertical = 8.dp), color) }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (mode) {
                "Music" -> RemoteMusic()
                "Slides" -> RemoteSlides()
                "Trackpad" -> Trackpad(direct)
                else -> RemoteKeyboard(direct)
            }
        }
        BottomSpace()
    }
}

@Composable
private fun RemoteMusic() {
    val ctx = LocalContext.current
    val snap = remember(LinkSync.version) { LinkSync.view(ctx) }
    // The direct link's answer is fresher; the mailbox's snapshot otherwise.
    val m = if (DirectLink.heard) DirectLink.media else snap?.media
    var volume by remember(m?.volume) { mutableFloatStateOf((m?.volume ?: 0).toFloat()) }
    fun send(op: JSONObject) = DirectLink.op(ctx, op)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Section {
            ListRow(m?.title?.ifEmpty { null } ?: "Nothing playing",
                subtitle = listOfNotNull(m?.artist, m?.app).filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { null })
            Row(Modifier.fillMaxWidth()) {
                MediaKey("previous", "Previous", Modifier.weight(1f)) { send(Sync.media("previous")) }
                MediaKey(if (m?.playing == true) "pause" else "play", if (m?.playing == true) "Pause" else "Play", Modifier.weight(1f)) { send(Sync.media("toggle")) }
                MediaKey("next", "Next", Modifier.weight(1f)) { send(Sync.media("next")) }
            }
            if (m != null) SliderRow("Volume", volume, 0f..100f, { volume = it }, "${volume.roundToInt()}%", step = 1f, onDone = { send(Sync.volume(volume.roundToInt())) })
        }
    }
}

@Composable
private fun RemoteSlides() {
    val ctx = LocalContext.current
    val haptic = LocalHapticFeedback.current
    fun go(action: String) {
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        DirectLink.op(ctx, Sync.slides(action))
    }
    DisposableEffect(Unit) {
        DirectLink.volumeKeys = { up -> go(if (up) "next" else "previous") }
        onDispose { DirectLink.volumeKeys = null }
    }
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            BigKey("Previous", Modifier.weight(1f).fillMaxSize()) { go("previous") }
            BigKey("Next", Modifier.weight(1.5f).fillMaxSize()) { go("next") }
        }
        Row(Modifier.height(72.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            BigKey("Start", Modifier.weight(1f).fillMaxSize()) { go("start") }
            BigKey("End", Modifier.weight(1f).fillMaxSize()) { go("end") }
        }
    }
}

@Composable
private fun BigKey(label: String, modifier: Modifier, onClick: () -> Unit) {
    Box(modifier.clip(CardShape).background(C.card).border(1.dp, C.outline, CardShape).tap(onClick), contentAlignment = Alignment.Center) {
        Txt(label, F.title, color = C.text, maxLines = 1)
    }
}

@Composable
private fun Trackpad(on: Boolean) {
    val density = LocalDensity.current.density
    val slop = with(LocalDensity.current) { 10.dp.toPx() }
    val prefs = Phone.prefs(LocalContext.current)
    var speed by remember { mutableFloatStateOf(prefs.getFloat("padSpeed", 1.5f)) }
    val view = LocalView.current
    val pad = remember(density) {
        Pad(slop, density) {
            if (it.optString("type") == "click") Haptic.click(view.context)
            DirectLink.send(it)
        }
    }
    pad.speed = speed
    Column(Modifier.fillMaxSize()) {
    Section {
        SliderRow("Speed", speed, 0.5f..4f, { speed = it }, "${"%.1f".format(speed)}×", step = 0.1f,
            onDone = { prefs.edit().putFloat("padSpeed", speed).apply() })
    }
    Box(
        // Edge swipes on the pad move the pointer, not Android's back gesture.
        Modifier.weight(1f).fillMaxWidth().padding(16.dp).systemGestureExclusion().alpha(if (on) 1f else 0.4f).clip(CardShape).background(C.card).border(1.dp, C.outline, CardShape)
            .pointerInput(on) {
                if (!on) return@pointerInput
                awaitEachGesture {
                    val first = awaitFirstDown(requireUnconsumed = false)
                    pad.down(first.uptimeMillis)
                    var last = first.uptimeMillis
                    do {
                        val e = awaitPointerEvent()
                        val moving = e.changes.filter { it.pressed && it.previousPressed }
                        if (moving.isNotEmpty()) {
                            val dx = moving.map { it.position.x - it.previousPosition.x }.average().toFloat()
                            val dy = moving.map { it.position.y - it.previousPosition.y }.average().toFloat()
                            pad.move(e.changes.count { it.pressed }, dx, dy)
                        }
                        e.changes.forEach { last = maxOf(last, it.uptimeMillis); it.consume() }
                    } while (e.changes.any { it.pressed })
                    pad.up(last)
                }
            },
    )
    }
}

@Composable
private fun RemoteKeyboard(on: Boolean) {
    var text by remember { mutableStateOf("") }
    // ⌘ ⌃ ⌥ stay lit until the next key, which they go with (⌘ then c is ⌘C).
    var mods by remember { mutableStateOf(emptySet<String>()) }
    fun key(name: String) {
        if (!on) return
        DirectLink.send(JSONObject().put("type", "key").put("key", name).put("mods", org.json.JSONArray(mods.toList())))
        mods = emptySet()
    }
    fun change(new: String) {
        if (!on) return
        val (back, insert) = typeDiff(text, new)
        // With a modifier held, the letter is a shortcut, not text: the field keeps what the Mac has.
        if (mods.isNotEmpty()) { if (insert.isNotEmpty()) key(insert.takeLast(1)); return }
        repeat(back) { key("backspace") }
        if (insert.isNotEmpty()) DirectLink.send(JSONObject().put("type", "text").put("text", insert))
        text = new
    }
    fun backspace() {
        // Inside the field first, so it stays what the Mac has; past its start (or with a modifier), straight to the Mac.
        if (text.isNotEmpty() && mods.isEmpty()) change(text.substring(0, text.offsetByCodePoints(text.length, -1))) else key("backspace")
    }
    fun enter() { key("return"); text = "" }
    fun mod(m: String) { mods = if (m in mods) mods - m else mods + m }
    Column(Modifier.fillMaxSize().imePadding().alpha(if (on) 1f else 0.4f)) {
        Section(footer = "Letters go to your Mac as you type.") {
            FieldRow(text, ::change, "Type on your Mac", onDone = ::enter)
        }
        val rows = listOf(
            listOf("Esc" to { key("escape") }, "Tab" to { key("tab") }, "⌘" to { mod("cmd") }, "⌃" to { mod("ctrl") }, "⌥" to { mod("alt") }, "⌫" to ::backspace),
            listOf("←" to { key("left") }, "↑" to { key("up") }, "↓" to { key("down") }, "→" to { key("right") }, "↩" to ::enter),
        )
        val lit = mapOf("⌘" to "cmd", "⌃" to "ctrl", "⌥" to "alt")
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (row in rows) Row(Modifier.fillMaxWidth().height(44.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((label, act) in row) KeyCap(label, lit[label] in mods, Modifier.weight(1f).fillMaxSize(), act)
            }
        }
    }
}

@Composable
private fun KeyCap(label: String, lit: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val view = LocalView.current
    Box(modifier.clip(CardShape).background(C.card).border(1.dp, if (lit) C.tint else C.outline, CardShape)
        .tap({ Haptic.tick(view.context); onClick() }), contentAlignment = Alignment.Center) {
        Txt(label, F.body, color = if (lit) C.tint else C.text, maxLines = 1)
    }
}

/** Clicks you feel like a MacBook trackpad's: the motor's own short, sharp primitives at full strength, no buzz. */
private object Haptic {
    private val feel = VibrationAttributes.createForUsage(VibrationAttributes.USAGE_HARDWARE_FEEDBACK)

    /** Ticks at these strengths, `gap` ms apart. */
    private fun play(c: Context, vararg scales: Float, gap: Int = 0, fallback: Int) {
        val v = c.getSystemService(VibratorManager::class.java)?.defaultVibrator ?: return
        val tick = VibrationEffect.Composition.PRIMITIVE_TICK
        val e = if (v.areAllPrimitivesSupported(tick)) VibrationEffect.startComposition().apply {
            scales.forEachIndexed { i, s -> addPrimitive(tick, s, if (i == 0) 0 else gap) }
        }.compose() else VibrationEffect.createPredefined(fallback)
        v.vibrate(e, feel)
    }

    /** Press then release, like the Mac's click: a firm tick and a lighter one 35 ms later. */
    fun click(c: Context) = play(c, 1f, 0.6f, gap = 35, fallback = VibrationEffect.EFFECT_HEAVY_CLICK)
    fun tick(c: Context) = play(c, 0.5f, fallback = VibrationEffect.EFFECT_TICK)
}
