package com.nav.deck

import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlin.math.exp
import kotlin.math.roundToInt

// MARK: tokens

/** iOS system colours for light and dark. The one tint is Deck's teal, darker in light mode so it keeps 4.5:1 on white. */
class Palette(dark: Boolean) {
    val bg = if (dark) Color.Black else Color(0xFFF2F2F7)
    val card = if (dark) Color(0xFF1C1C1E) else Color.White
    val text = if (dark) Color.White else Color.Black
    val text2 = if (dark) Color(0x99EBEBF5) else Color(0x993C3C43)
    val text3 = if (dark) Color(0x4DEBEBF5) else Color(0x4D3C3C43)
    val sep = if (dark) Color(0xFF38383A) else Color(0xFFC6C6C8)
    val press = if (dark) Color(0xFF3A3A3C) else Color(0xFFD1D1D6)
    val fill = if (dark) Color(0xFF39393D) else Color(0xFFE9E9EB)
    val segment = if (dark) Color(0xFF636366) else Color.White
    val menu = if (dark) Color(0xFF2C2C2E) else Color.White
    val bar = if (dark) Color(0xF0161616) else Color(0xF0F9F9F9)
    val tabOff = Color(0xFF8E8E93)
    val tint = if (dark) Color(0xFF4FC9B8) else Color(0xFF0A7D70)
    val onTint = if (dark) Color.Black else Color.White
    // Light mode uses iOS's higher-contrast orange and red, since here they are text.
    val warn = if (dark) Color(0xFFFF9F0A) else Color(0xFFC93400)
    val red = if (dark) Color(0xFFFF453A) else Color(0xFFD70015)
    val green = Color(0xFF34C759)
}

private val light = Palette(false)
private val dark = Palette(true)

val C: Palette
    @Composable @ReadOnlyComposable get() = if (isSystemInDarkTheme()) dark else light

/** iOS text sizes in Inter. Tracking follows Inter's own size curve, so large text is tighter. */
object F {
    private val inter = FontFamily(Font(R.font.inter_regular, FontWeight.Normal), Font(R.font.inter_medium, FontWeight.Medium))
    val mono = FontFamily(Font(R.font.mono_regular, FontWeight.Normal))

    private fun t(size: Int, line: Int, weight: FontWeight = FontWeight.Normal) = TextStyle(
        fontFamily = inter, fontSize = size.sp, lineHeight = line.sp, fontWeight = weight,
        letterSpacing = (-0.0223 + 0.185 * exp(-0.1745 * size)).em,
    )

    val large = t(34, 41, FontWeight.Bold)
    val headline = t(17, 22, FontWeight.Medium)
    val body = t(17, 22)
    val sub = t(15, 20)
    val foot = t(13, 18)
    val caption = t(12, 16)
    val tab = t(10, 12, FontWeight.Medium)
}

/** Tabular figures, so times and dB values don't jiggle as they change. */
val TextStyle.num get() = copy(fontFeatureSettings = "tnum")

val TabBarHeight = 49.dp

@Composable
fun Txt(
    text: String, style: TextStyle = F.body, modifier: Modifier = Modifier, color: Color = C.text,
    maxLines: Int = Int.MAX_VALUE, align: TextAlign = TextAlign.Unspecified,
) = BasicText(text, modifier, style.merge(TextStyle(color = color, textAlign = align)), overflow = TextOverflow.Ellipsis, maxLines = maxLines)

/** Clickable with iOS feedback: a grey highlight for rows, or dimming for text buttons. */
@Composable
fun Modifier.tap(onClick: (() -> Unit)?, role: Role = Role.Button, dim: Boolean = false, label: String? = null): Modifier {
    if (onClick == null) return this
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val look = if (dim) alpha(if (pressed) 0.35f else 1f) else background(if (pressed) C.press else Color.Transparent)
    return then(look).clickable(source, null, role = role, onClickLabel = label, onClick = onClick)
}

// MARK: screens

/** A tab: iOS large title, a grey line under it, then sections. Leaves room for the tab bar. */
@Composable
fun TabScreen(title: String, subtitle: String?, subtitleColor: Color = C.text2, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().statusBarsPadding().imePadding().verticalScroll(rememberScrollState())) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp)) {
            Txt(title, F.large)
            subtitle?.let { Txt(it, F.sub, Modifier.padding(top = 2.dp), subtitleColor) }
        }
        content()
        Spacer(Modifier.navigationBarsPadding().height(TabBarHeight + 32.dp))
    }
}

/** One tap deeper: a nav bar with a centred title and ‹ Back, then sections. */
@Composable
fun PushedScreen(title: String, back: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        NavBar(title, back)
        Column(Modifier.weight(1f).imePadding().verticalScroll(rememberScrollState())) {
            content()
            Spacer(Modifier.navigationBarsPadding().height(TabBarHeight + 32.dp))
        }
    }
}

@Composable
fun NavBar(title: String, back: () -> Unit) {
    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Row(
            Modifier.align(Alignment.CenterStart).tap(back, dim = true, label = "Back").heightIn(min = 48.dp).padding(start = 8.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Chevron(C.tint, left = true, width = 11.dp, height = 19.dp, stroke = 2.6.dp)
            Txt("Back", F.body, color = C.tint, maxLines = 1)
        }
        Txt(title, F.headline, Modifier.align(Alignment.Center).padding(horizontal = 96.dp), maxLines = 1, align = TextAlign.Center)
    }
}

class Tab(val label: String, @DrawableRes val icon: Int)

@Composable
fun TabBar(tabs: List<Tab>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    val sep = C.sep
    Row(
        modifier.fillMaxWidth().background(C.bar)
            .drawBehind { drawLine(sep, Offset(0f, 0f), Offset(size.width, 0f), 0.5.dp.toPx()) }
            .navigationBarsPadding(),
    ) {
        tabs.forEachIndexed { i, t ->
            val color = if (i == selected) C.tint else C.tabOff
            Column(
                Modifier.weight(1f).heightIn(min = TabBarHeight)
                    .selectable(i == selected, remember { MutableInteractionSource() }, null, role = Role.Tab) { onSelect(i) }
                    .padding(top = 6.dp, bottom = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Image(painterResource(t.icon), null, Modifier.size(25.dp), colorFilter = ColorFilter.tint(color))
                Txt(t.label, F.tab, Modifier.padding(top = 2.dp), color, maxLines = 1)
            }
        }
    }
}

// MARK: sections and rows

/** iOS inset-grouped section: an optional grey header, rows on a rounded card with hairlines between, an optional footer. */
@Composable
fun Section(header: String? = null, footer: String? = null, footerColor: Color = C.text2, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = if (header != null) 22.dp else 32.dp)) {
        header?.let { Txt(it.uppercase(), F.foot.copy(letterSpacing = 0.02.em), Modifier.padding(start = 32.dp, end = 32.dp, bottom = 7.dp), C.text2) }
        Rows(Modifier.padding(horizontal = 16.dp).clip(RoundedCornerShape(10.dp)).background(C.card), content)
        footer?.let { Txt(it, F.foot, Modifier.padding(start = 32.dp, end = 32.dp, top = 7.dp), footerColor) }
    }
}

/** Stacks rows and draws a 0.5dp hairline between them, inset 16dp. */
@Composable
private fun Rows(modifier: Modifier, content: @Composable () -> Unit) {
    val sep = C.sep
    var cuts by remember { mutableStateOf(emptyList<Int>()) }
    Layout(content, modifier.drawWithContent {
        drawContent()
        val h = 0.5.dp.toPx()
        for (y in cuts) drawLine(sep, Offset(16.dp.toPx(), y - h / 2), Offset(size.width, y - h / 2), h)
    }) { measurables, c ->
        val placeables = measurables.map { it.measure(c.copy(minHeight = 0, maxHeight = Constraints.Infinity)) }
        var y = 0
        val tops = placeables.map { p -> y.also { y += p.height } }
        // A line above every row except the first one that shows.
        cuts = placeables.indices.filter { placeables[it].height > 0 }.drop(1).map { tops[it] }
        layout(c.maxWidth, y) { placeables.forEachIndexed { i, p -> p.place(0, tops[i]) } }
    }
}

/** The one row: title with an optional subtitle, an optional grey value, leading/trailing bits, a chevron. */
@Composable
fun ListRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    value: String? = null,
    titleStyle: TextStyle = F.body,
    titleColor: Color = C.text,
    subtitleColor: Color = C.text2,
    valueColor: Color = C.text2,
    titleLines: Int = 2,
    chevron: Boolean = false,
    start: Dp = 16.dp,
    onClick: (() -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier.fillMaxWidth().tap(onClick).heightIn(min = 48.dp).padding(start = start, end = 16.dp, top = 11.dp, bottom = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        leading?.invoke()
        Column(Modifier.weight(1f)) {
            Txt(title, titleStyle, color = titleColor, maxLines = titleLines)
            subtitle?.let { Txt(it, F.sub, Modifier.padding(top = 1.dp), subtitleColor, maxLines = 2) }
        }
        value?.let { Txt(it, F.body.num, Modifier.widthIn(max = 200.dp), valueColor, maxLines = 1) }
        trailing?.invoke()
        if (chevron) Chevron()
    }
}

/** A tint-coloured action, like iOS "Add" or "Sign Out" rows. Grey when it can't be used yet. */
@Composable
fun ActionRow(text: String, color: Color = C.tint, enabled: Boolean = true, onClick: () -> Unit) =
    ListRow(text, titleColor = if (enabled) color else C.text3, onClick = if (enabled) onClick else null)

@Composable
fun ChevronRow(title: String, value: String? = null, valueColor: Color = C.text2, onClick: () -> Unit) =
    ListRow(title, value = value, valueColor = valueColor, chevron = true, onClick = onClick)

/** One grey line, for an empty list or a note. */
@Composable
fun GreyRow(text: String, color: Color = C.text2) = ListRow(text, titleColor = color, titleLines = Int.MAX_VALUE)

/** A numbered instruction. */
@Composable
fun StepRow(n: Int, text: String) = ListRow(text, titleLines = Int.MAX_VALUE, leading = { Txt("$n", F.body.num, Modifier.widthIn(min = 14.dp), C.text2) })

/** A whole-row switch: tapping anywhere on the row flips it. */
@Composable
fun ToggleRow(title: String, subtitle: String?, on: Boolean, onToggle: () -> Unit) = ListRow(
    title,
    Modifier.toggleable(on, remember { MutableInteractionSource() }, null, role = Role.Switch) { onToggle() },
    subtitle = subtitle,
    trailing = { Switch(on) },
)

/** A text field with no box around it, filling the row. An optional action ("Add") sits at the end; null colour means not yet. */
@Composable
fun FieldRow(
    value: String, onChange: (String) -> Unit, placeholder: String,
    keyboard: KeyboardType = KeyboardType.Text, onDone: () -> Unit = {},
    action: String? = null, actionColor: Color? = null,
) {
    val style = F.body.merge(TextStyle(color = C.text))
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        BasicTextField(
            value, onChange,
            Modifier.weight(1f).padding(vertical = 13.dp),
            textStyle = style,
            singleLine = true,
            cursorBrush = SolidColor(C.tint),
            keyboardOptions = KeyboardOptions(keyboardType = keyboard, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { onDone() }),
            decorationBox = { inner ->
                Box {
                    if (value.isEmpty()) Txt(placeholder, F.body, color = C.text3, maxLines = 1)
                    inner()
                }
            },
        )
        if (action != null) TextButton(action, actionColor ?: C.text3, if (actionColor != null) onDone else null)
        else Spacer(Modifier.width(16.dp))
    }
}

/** Plain tint text you tap, 48dp tall. */
@Composable
fun TextButton(text: String, color: Color = C.tint, onClick: (() -> Unit)?) = Box(
    Modifier.tap(onClick, dim = true).heightIn(min = 48.dp).widthIn(min = 48.dp).padding(horizontal = 16.dp),
    contentAlignment = Alignment.Center,
) { Txt(text, F.body, color = color, maxLines = 1) }

/** The screen's one main action, as a filled tint button. */
@Composable
fun FilledButton(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Box(
        Modifier.padding(start = 16.dp, end = 16.dp, top = 24.dp).fillMaxWidth().clip(shape)
            .background(if (enabled) C.tint else C.fill).tap(if (enabled) onClick else null)
            .heightIn(min = 50.dp).padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) { Txt(text, F.headline, color = if (enabled) C.onTint else C.text3, maxLines = 1) }
}

/** A row showing the current choice; tapping opens an iOS-style menu with a tick on the current one. */
@Composable
fun <T> MenuRow(title: String, value: String, options: List<T>, name: (T) -> String, current: T?, onPick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var height by remember { mutableIntStateOf(0) }
    Box(Modifier.onSizeChanged { height = it.height }) {
        ListRow(title, value = value, onClick = { open = true }, trailing = { UpDown() })
        if (open) {
            val shape = RoundedCornerShape(13.dp)
            Popup(Alignment.TopEnd, IntOffset(0, height), { open = false }, PopupProperties(focusable = true)) {
                Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp).widthIn(min = 220.dp, max = 300.dp).shadow(24.dp, shape).background(C.menu, shape).clip(shape)) {
                    Rows(Modifier) {
                        options.forEach { o ->
                            ListRow(
                                name(o), start = 12.dp, titleLines = 1,
                                leading = { Box(Modifier.width(16.dp)) { if (o == current) Tick() } },
                                onClick = { onPick(o); open = false },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** iOS segmented control. Each segment is a 48dp-tall target; the pill drawn inside is 32dp. */
@Composable
fun <T> Segmented(options: List<T>, selected: T, name: (T) -> String, onPick: (T) -> Unit) {
    val shape = RoundedCornerShape(8.dp)
    Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
        Box(Modifier.matchParentSize().padding(vertical = 6.dp).background(C.fill, RoundedCornerShape(9.dp)))
        Row(Modifier.fillMaxWidth().padding(horizontal = 2.dp)) {
            options.forEach { o ->
                val on = o == selected
                Box(
                    Modifier.weight(1f).heightIn(min = 48.dp)
                        .selectable(on, remember { MutableInteractionSource() }, null, role = Role.RadioButton) { onPick(o) }
                        .padding(vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (on) Box(Modifier.matchParentSize().shadow(2.dp, shape).background(C.segment, shape))
                    Txt(name(o), F.foot.copy(fontWeight = if (on) FontWeight.Medium else FontWeight.Normal), Modifier.padding(horizontal = 4.dp, vertical = 6.dp), maxLines = 2, align = TextAlign.Center)
                }
            }
        }
    }
}

// MARK: controls

/** iOS switch, 51x31: green when on, white thumb with a soft shadow. Visual only; the row handles the tap. */
@Composable
fun Switch(on: Boolean) {
    val x by animateDpAsState(if (on) 22.dp else 2.dp, label = "thumb")
    val track by animateColorAsState(if (on) C.green else C.fill, label = "track")
    Box(Modifier.size(51.dp, 31.dp).background(track, CircleShape)) {
        Box(Modifier.offset(x, 2.dp).size(27.dp).shadow(2.dp, CircleShape).background(Color.White, CircleShape))
    }
}

/** Label and value above a thin 4dp track with a 28dp thumb. Snaps to `step`; fills from 0 when the range spans it. */
@Composable
fun SliderRow(
    label: String, value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit,
    valueText: String, active: Boolean = true, warn: Boolean = false, step: Float = 0.5f,
    onDone: () -> Unit = {},
) {
    val onChangeState by rememberUpdatedState(onChange)
    // When a tap or drag ends: for values that are sent somewhere, once rather than on every tick.
    val onDoneState by rememberUpdatedState(onDone)
    val fillColor = if (!active) C.text3 else if (warn) C.warn else C.tint
    val trackColor = C.fill
    val tickColor = C.text3
    fun snap(v: Float) = ((v / step).roundToInt() * step).coerceIn(range.start, range.endInclusive)
    val span = range.endInclusive - range.start

    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 11.dp, bottom = 2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Txt(label, F.body, Modifier.weight(1f), maxLines = 1)
            Txt(valueText, F.body.num, color = if (warn) C.warn else C.text2, maxLines = 1)
        }
        Box(
            Modifier.fillMaxWidth().height(44.dp)
                .semantics {
                    contentDescription = label
                    stateDescription = valueText
                    progressBarRangeInfo = ProgressBarRangeInfo(value, range)
                    setProgress { onChangeState(snap(it)); onDoneState(); true }
                }
                .pointerInput(range) {
                    val r = 14.dp.toPx()
                    fun at(x: Float) = snap(range.start + ((x - r) / (size.width - 2 * r)).coerceIn(0f, 1f) * span)
                    detectTapGestures(onTap = { onChangeState(at(it.x)); onDoneState() })
                }
                .pointerInput(range) {
                    val r = 14.dp.toPx()
                    fun at(x: Float) = snap(range.start + ((x - r) / (size.width - 2 * r)).coerceIn(0f, 1f) * span)
                    // Horizontal only, so a page scroll that starts on the slider still scrolls.
                    detectHorizontalDragGestures(onDragEnd = { onDoneState() }, onDragCancel = { onDoneState() }) { change, _ ->
                        change.consume()
                        onChangeState(at(change.position.x))
                    }
                },
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val r = 14.dp.toPx()
                val y = size.height / 2
                val w = size.width - 2 * r
                val x = r + (value - range.start) / span * w
                val origin = r + (if (range.start < 0f) -range.start / span else 0f) * w
                val track = 4.dp.toPx()
                drawLine(trackColor, Offset(r, y), Offset(r + w, y), track, StrokeCap.Round)
                drawLine(fillColor, Offset(origin, y), Offset(x, y), track, StrokeCap.Round)
                if (range.start < 0f) drawLine(tickColor, Offset(origin, y - 7.dp.toPx()), Offset(origin, y + 7.dp.toPx()), 1.dp.toPx())
                drawCircle(Color.Black.copy(alpha = 0.06f), r + 1.dp.toPx(), Offset(x, y + 1.dp.toPx()))
                drawCircle(Color.Black.copy(alpha = 0.10f), r, Offset(x, y + 2.dp.toPx()))
                drawCircle(Color.White, r, Offset(x, y))
            }
        }
    }
}

// MARK: small drawn icons

@Composable
fun Chevron(color: Color = C.text3, left: Boolean = false, width: Dp = 8.dp, height: Dp = 13.dp, stroke: Dp = 2.dp) =
    Canvas(Modifier.size(width, height)) {
        val s = stroke.toPx() / 2
        val (a, b) = if (left) size.width - s to s else s to size.width - s
        val p = Path().apply { moveTo(a, s); lineTo(b, size.height / 2); lineTo(a, size.height - s) }
        drawPath(p, color, style = Stroke(stroke.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }

/** iOS "chevron.up.chevron.down", for rows that open a menu. */
@Composable
private fun UpDown(color: Color = C.text2) = Canvas(Modifier.size(9.dp, 15.dp)) {
    val s = 1.6.dp.toPx()
    val w = size.width
    val h = size.height
    val up = Path().apply { moveTo(s, h * 0.38f); lineTo(w / 2, s); lineTo(w - s, h * 0.38f) }
    val down = Path().apply { moveTo(s, h * 0.62f); lineTo(w / 2, h - s); lineTo(w - s, h * 0.62f) }
    for (p in listOf(up, down)) drawPath(p, color, style = Stroke(s, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

@Composable
private fun Tick(color: Color = C.text) = Canvas(Modifier.size(14.dp, 12.dp)) {
    val p = Path().apply { moveTo(1.dp.toPx(), size.height * 0.55f); lineTo(size.width * 0.38f, size.height - 1.dp.toPx()); lineTo(size.width - 1.dp.toPx(), 1.dp.toPx()) }
    drawPath(p, color, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
}

/** A coloured dot, for status. */
@Composable
fun Dot(color: Color) = Box(Modifier.size(8.dp).background(color, CircleShape))
