package com.nav.deck

import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableFloatStateOf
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.unit.Velocity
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
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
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
import kotlin.math.roundToInt

// MARK: tokens

/**
 * Monochrome with one accent. `accent` (Deck lime) is only ever a fill, with black on it. `tint` is the accent as text or
 * an icon: lime on dark, but black on light, where lime would fail contrast. `live` (Deck teal) is only the small "live" dot.
 */
class Palette(dark: Boolean) {
    val bg = if (dark) Color.Black else Color(0xFFF4F4F1)
    val card = if (dark) Color(0xFF0D0D0D) else Color.White
    val outline = if (dark) Color(0xFF222222) else Color(0xFFE2E2DE)
    val text = if (dark) Color.White else Color(0xFF0A0A0A)
    val text2 = if (dark) Color(0xFF8A8A8A) else Color(0xFF6B6B6B)
    val text3 = if (dark) Color(0xFF555555) else Color(0xFFADADA8)
    val sep = if (dark) Color(0xFF1C1C1C) else Color(0xFFECECE8)
    val press = if (dark) Color(0xFF1A1A1A) else Color(0xFFEDEDEA)
    val menu = if (dark) Color(0xFF141414) else Color.White
    val tabOff = text2
    val accent = Color(0xFFC6FF3D)
    val onAccent = Color.Black
    val tint = if (dark) accent else text
    val live = Color(0xFF4FC9B8)
    // Light mode uses darker orange and red, since there they are text on white.
    val warn = if (dark) Color(0xFFFF5A36) else Color(0xFFC93400)
    val red = if (dark) Color(0xFFFF3B30) else Color(0xFFD70015)
}

private val light = Palette(false)
private val dark = Palette(true)

val C: Palette
    @Composable @ReadOnlyComposable get() = if (isSystemInDarkTheme()) dark else light

/** Doto (dot-matrix) for titles and big numbers, Space Grotesk for text, JetBrains Mono for labels and figures. */
@OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)
object F {
    private fun w(weight: Int) = FontVariation.Settings(FontVariation.weight(weight))
    private val grotesk = FontFamily(
        Font(R.font.space_grotesk, FontWeight.Normal, variationSettings = w(400)),
        Font(R.font.space_grotesk, FontWeight.Medium, variationSettings = w(500)),
    )
    // Round dots, heavy enough that the matrix reads at title size.
    private val doto = FontFamily(
        Font(R.font.doto, FontWeight.Bold, variationSettings = FontVariation.Settings(FontVariation.weight(800), FontVariation.Setting("ROND", 100f))),
    )
    val mono = FontFamily(Font(R.font.mono_regular, FontWeight.Normal))

    // Centre glyphs in their line box: Space Grotesk and Doto otherwise sit low in pills and rows.
    private val centred = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = false), lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both))
    private fun t(size: Int, line: Int, weight: FontWeight = FontWeight.Normal) =
        centred.merge(TextStyle(fontFamily = grotesk, fontSize = size.sp, lineHeight = line.sp, fontWeight = weight))
    private fun d(size: Int, line: Int) = centred.merge(TextStyle(fontFamily = doto, fontSize = size.sp, lineHeight = line.sp, fontWeight = FontWeight.Bold))

    val large = d(40, 46)
    val count = d(28, 32)
    val title = t(22, 28, FontWeight.Medium)
    val headline = t(16, 22, FontWeight.Medium)
    val body = t(16, 22)
    val sub = t(14, 19)
    val foot = t(13, 18)
    val caption = t(12, 16)
    /** Small UPPERCASE labels (pass the text uppercased). */
    val label = centred.merge(TextStyle(fontFamily = mono, fontSize = 11.sp, lineHeight = 14.sp, letterSpacing = 0.08.em))
    val tab = label.copy(fontSize = 10.sp, lineHeight = 12.sp)
    val monoSub = centred.merge(TextStyle(fontFamily = mono, fontSize = 13.sp, lineHeight = 18.sp))
}

/** Tabular figures, so times and dB values don't jiggle as they change. */
val TextStyle.num get() = copy(fontFeatureSettings = "tnum")

val TabBarHeight = 58.dp

val CardShape = RoundedCornerShape(20.dp)

/** The tab bar's measured height: it grows with the font size and the navigation bar, so screens end above it. */
val LocalBarHeight = compositionLocalOf { 0.dp }

/** Room at the end of a screen, so its last row clears the tab bar. */
@Composable
fun BottomSpace() {
    val nav = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    Spacer(Modifier.height(maxOf(LocalBarHeight.current, TabBarHeight + nav) + 24.dp))
}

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
    // Modifier.alpha / Modifier.background, not this.alpha: on `this` they'd copy the whole chain so far, doubling every padding before .tap().
    val look = if (dim) Modifier.alpha(if (pressed) 0.35f else 1f) else Modifier.background(if (pressed) C.press else Color.Transparent)
    return then(look).clickable(source, null, role = role, onClickLabel = label, onClick = onClick)
}

// MARK: screens

/**
 * A tab: iOS large title, a grey line under it, then sections. Leaves room for the tab bar. Pulling down from the top
 * asks the Mac for a fresh snapshot; "Updating…" shows until it arrives (or 6 s).
 */
@Composable
fun TabScreen(title: String, subtitle: String?, subtitleColor: Color = C.text2, content: @Composable ColumnScope.() -> Unit) {
    val ctx = LocalContext.current
    var pull by remember { mutableFloatStateOf(0f) }
    var refreshing by remember { mutableStateOf(false) }
    LaunchedEffect(LinkSync.arrivals) { refreshing = false }
    LaunchedEffect(refreshing) { if (refreshing) { kotlinx.coroutines.delay(6000); refreshing = false } }
    val limit = with(LocalDensity.current) { 48.dp.toPx() }
    val refresh by rememberUpdatedState({ if (LinkSync.link(ctx) != null) { refreshing = true; LinkSync.kick(ctx) } })
    val pulling = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (available.y >= 0 || pull <= 0f) return Offset.Zero
                val used = maxOf(available.y, -pull)
                pull += used
                return Offset(0f, used)
            }
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (available.y <= 0 || source != NestedScrollSource.UserInput) return Offset.Zero
                pull = minOf(pull + available.y / 2, limit * 1.5f)
                return Offset(0f, available.y)
            }
            override suspend fun onPreFling(available: Velocity): Velocity {
                val was = pull
                pull = 0f
                if (was >= limit) refresh()
                return if (was > 0f) available else Velocity.Zero
            }
        }
    }
    Column(Modifier.fillMaxSize().statusBarsPadding().imePadding().nestedScroll(pulling).verticalScroll(rememberScrollState())) {
        if (pull > 0f || refreshing) Box(Modifier.fillMaxWidth().height(if (refreshing) 36.dp else with(LocalDensity.current) { pull.toDp() }), contentAlignment = Alignment.BottomCenter) {
            Txt(if (refreshing) "Updating…" else if (pull >= limit) "Release to update" else "Pull to update", F.foot, color = C.text2, maxLines = 1)
        }
        val dots = C.text.copy(alpha = 0.09f)
        Column(Modifier.fillMaxWidth().drawBehind { dotGrid(dots) }.padding(start = 20.dp, end = 20.dp, top = 28.dp, bottom = 12.dp)) {
            Txt(title, F.large, maxLines = 2)
            subtitle?.let { Txt(it, F.sub, Modifier.padding(top = 4.dp), subtitleColor) }
        }
        content()
        BottomSpace()
    }
}

/** The faint dot grid behind a large title. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.dotGrid(color: Color) {
    val step = 12.dp.toPx()
    val r = 1.dp.toPx()
    var y = step / 2
    while (y < size.height) {
        var x = step / 2
        while (x < size.width) { drawCircle(color, r, Offset(x, y)); x += step }
        y += step
    }
}

/** One tap deeper: a nav bar with a centred title and ‹ Back, then sections. */
@Composable
fun PushedScreen(title: String, back: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        NavBar(title, back)
        Column(Modifier.weight(1f).imePadding().verticalScroll(rememberScrollState())) {
            content()
            BottomSpace()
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
        Txt(title.uppercase(), F.label.copy(fontSize = 13.sp, lineHeight = 18.sp), Modifier.align(Alignment.Center).padding(horizontal = 96.dp), maxLines = 1, align = TextAlign.Center)
    }
}

class Tab(val label: String, @DrawableRes val icon: Int)

@Composable
fun TabBar(tabs: List<Tab>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    val sep = C.sep
    Row(
        modifier.fillMaxWidth().background(C.bg)
            .drawBehind { drawLine(sep, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx()) }
            .navigationBarsPadding(),
    ) {
        tabs.forEachIndexed { i, t ->
            val on = i == selected
            val color = if (on) C.text else C.tabOff
            Column(
                Modifier.weight(1f).heightIn(min = TabBarHeight)
                    .selectable(on, remember { MutableInteractionSource() }, null, role = Role.Tab) { onSelect(i) }
                    .padding(top = 8.dp, bottom = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Image(painterResource(t.icon), null, Modifier.size(24.dp), colorFilter = ColorFilter.tint(color))
                Box(Modifier.padding(top = 4.dp).size(4.dp).background(if (on) C.tint else Color.Transparent, CircleShape))
                Txt(t.label.uppercase(), F.tab, Modifier.padding(top = 3.dp), color, maxLines = 1)
            }
        }
    }
}

// MARK: sections and rows

/** iOS inset-grouped section: an optional grey header, rows on a rounded card with hairlines between, an optional footer. */
@Composable
fun Section(header: String? = null, footer: String? = null, footerColor: Color = C.text2, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = if (header != null) 24.dp else 28.dp)) {
        header?.let { Txt(it.uppercase(), F.label, Modifier.padding(start = 20.dp, end = 20.dp, bottom = 8.dp), C.text2) }
        Rows(Modifier.padding(horizontal = 16.dp).clip(CardShape).background(C.card).border(1.dp, C.outline, CardShape), content)
        footer?.let { Txt(it, F.foot, Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp), footerColor) }
    }
}

/** Stacks rows and draws a 0.5dp hairline between them, inset 16dp. */
@Composable
private fun Rows(modifier: Modifier, content: @Composable () -> Unit) {
    val sep = C.sep
    var cuts by remember { mutableStateOf(emptyList<Int>()) }
    Layout(content, modifier.drawWithContent {
        drawContent()
        val h = 1.dp.toPx()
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
    subtitleStyle: TextStyle = F.sub,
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
            subtitle?.let { Txt(it, subtitleStyle, Modifier.padding(top = 1.dp), subtitleColor, maxLines = 2) }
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
fun StepRow(n: Int, text: String) = ListRow(text, titleLines = Int.MAX_VALUE, leading = { Txt("%02d".format(n), F.monoSub, Modifier.widthIn(min = 20.dp), C.text2) })

/** An empty list: just the grey line. */
@Composable
fun EmptyRow(text: String) = GreyRow(text)

/** Progress as a row of dots filling with the accent. */
@Composable
fun DotProgress(fraction: Float, label: String) {
    val on = C.tint
    val off = C.text3
    Canvas(
        Modifier.fillMaxWidth().height(28.dp).padding(horizontal = 16.dp)
            .semantics { contentDescription = label; progressBarRangeInfo = ProgressBarRangeInfo(fraction.coerceIn(0f, 1f), 0f..1f) },
    ) {
        val n = 24
        val step = size.width / n
        for (i in 0 until n) drawCircle(if ((i + 1f) / n <= fraction + 0.001f) on else off, 3.dp.toPx(), Offset(step * (i + 0.5f), size.height / 2))
    }
}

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
    action: String? = null, actionColor: Color? = null, focus: FocusRequester? = null,
) {
    val style = F.body.merge(TextStyle(color = C.text))
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        BasicTextField(
            value, onChange,
            Modifier.weight(1f).padding(vertical = 13.dp).then(if (focus != null) Modifier.focusRequester(focus) else Modifier),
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
    Box(
        Modifier.padding(start = 16.dp, end = 16.dp, top = 24.dp).fillMaxWidth().clip(CircleShape)
            .then(if (enabled) Modifier.background(C.accent) else Modifier.border(1.dp, C.outline, CircleShape))
            .tap(if (enabled) onClick else null, dim = true)
            .heightIn(min = 52.dp).padding(horizontal = 20.dp),
        contentAlignment = Alignment.Center,
    ) { Txt(text, F.headline, color = if (enabled) C.onAccent else C.text3, maxLines = 1) }
}

/** A row showing the current choice; tapping opens an iOS-style menu with a tick on the current one. */
@Composable
fun <T> MenuRow(title: String, value: String, options: List<T>, name: (T) -> String, current: T?, dot: (T) -> Color? = { null }, onPick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var height by remember { mutableIntStateOf(0) }
    Box(Modifier.onSizeChanged { height = it.height }) {
        ListRow(title, value = value, onClick = { open = true }, trailing = { UpDown() })
        if (open) {
            val shape = RoundedCornerShape(16.dp)
            Popup(Alignment.TopEnd, IntOffset(0, height), { open = false }, PopupProperties(focusable = true)) {
                Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp).widthIn(min = 220.dp, max = 300.dp).background(C.menu, shape).border(1.dp, C.text3, shape).clip(shape)) {
                    Rows(Modifier) {
                        options.forEach { o ->
                            ListRow(
                                name(o), start = 12.dp, titleLines = 1,
                                leading = {
                                    Box(Modifier.width(16.dp)) { if (o == current) Tick() }
                                    dot(o)?.let { Dot(it, 10.dp) }
                                },
                                onClick = { onPick(o); open = false },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Outlined pill segments; the chosen one is filled with the accent. Each is a 48dp-tall target. */
@Composable
fun <T> Segmented(options: List<T>, selected: T, name: (T) -> String, onPick: (T) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEach { o ->
            val on = o == selected
            Box(
                Modifier.weight(1f).heightIn(min = 48.dp)
                    .selectable(on, remember { MutableInteractionSource() }, null, role = Role.RadioButton) { onPick(o) }
                    .padding(vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.matchParentSize().then(if (on) Modifier.background(C.accent, CircleShape) else Modifier.border(1.dp, C.outline, CircleShape)))
                Txt(name(o), F.foot.copy(fontWeight = if (on) FontWeight.Medium else FontWeight.Normal), Modifier.padding(horizontal = 8.dp, vertical = 7.dp), if (on) C.onAccent else C.text, maxLines = 2, align = TextAlign.Center)
            }
        }
    }
}

// MARK: controls

/** Pill switch, 52x32: an outline when off, filled with the accent when on. Visual only; the row handles the tap. */
@Composable
fun Switch(on: Boolean) {
    val x by animateDpAsState(if (on) 24.dp else 4.dp, label = "knob")
    val track by animateColorAsState(if (on) C.accent else Color.Transparent, label = "track")
    Box(Modifier.size(52.dp, 32.dp).background(track, CircleShape).border(1.dp, if (on) C.accent else C.text2, CircleShape)) {
        Box(Modifier.offset(x, 4.dp).size(24.dp).background(if (on) C.onAccent else C.text2, CircleShape))
    }
}

/** Label and value above a thin track (dotted where unfilled) with a round knob. Snaps to `step`; fills from 0 when the range spans it. */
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
    val trackColor = C.text3
    val tickColor = C.text3
    fun snap(v: Float) = ((v / step).roundToInt() * step).coerceIn(range.start, range.endInclusive)
    val span = range.endInclusive - range.start

    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 11.dp, bottom = 2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Txt(label, F.body, Modifier.weight(1f), maxLines = 1)
            Txt(valueText, F.monoSub, color = if (warn) C.warn else C.text2, maxLines = 1)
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
                val step = 6.dp.toPx()
                var d = r
                while (d <= r + w) { drawCircle(trackColor, 1.2.dp.toPx(), Offset(d, y)); d += step }
                drawLine(fillColor, Offset(origin, y), Offset(x, y), 2.dp.toPx(), StrokeCap.Round)
                if (range.start < 0f) drawLine(tickColor, Offset(origin, y - 7.dp.toPx()), Offset(origin, y + 7.dp.toPx()), 1.dp.toPx())
                drawCircle(fillColor, 10.dp.toPx(), Offset(x, y))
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

/** A coloured dot, for status or a calendar. */
@Composable
fun Dot(color: Color, size: Dp = 8.dp) = Box(Modifier.size(size).background(color, CircleShape))

// MARK: gestures and feedback

/**
 * Swipe the row left past a third of its width to run `action` (named for TalkBack, which offers it as an action).
 * The row slides back after; the caller's list change (and Undo) is the feedback.
 */
@Composable
fun Swipe(action: String, color: Color, onSwipe: () -> Unit, textColor: Color = Color.White, content: @Composable () -> Unit) {
    var dx by remember { mutableFloatStateOf(0f) }
    var width by remember { mutableIntStateOf(1) }
    val go by rememberUpdatedState(onSwipe)
    val card = C.card
    Box(
        Modifier.fillMaxWidth().onSizeChanged { width = it.width }
            .semantics { customActions = listOf(CustomAccessibilityAction(action) { go(); true }) }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragEnd = { if (-dx > width / 3f) go(); dx = 0f },
                    onDragCancel = { dx = 0f },
                ) { change, d -> change.consume(); dx = (dx + d).coerceIn(-width.toFloat(), 0f) }
            },
    ) {
        if (dx < 0f) Box(Modifier.matchParentSize().background(color)) {
            Txt(action, F.body, Modifier.align(Alignment.CenterEnd).padding(end = 20.dp), textColor, maxLines = 1)
        }
        Box(Modifier.fillMaxWidth().offset { IntOffset(dx.roundToInt(), 0) }.background(card)) { content() }
    }
}

/** A multi-line text field with no box, for a note's body. */
@Composable
fun TextArea(value: String, onChange: (String) -> Unit, placeholder: String, readOnly: Boolean = false, modifier: Modifier = Modifier) {
    BasicTextField(
        value, onChange, modifier.fillMaxWidth().heightIn(min = 240.dp).padding(horizontal = 16.dp, vertical = 12.dp),
        readOnly = readOnly,
        textStyle = F.body.merge(TextStyle(color = C.text)),
        cursorBrush = SolidColor(C.tint),
        decorationBox = { inner -> Box { if (value.isEmpty()) Txt(placeholder, F.body, color = C.text3); inner() } },
    )
}

/** "Done · Undo" for a few seconds after a change you might not have meant. App draws it above the tab bar. */
object Undo {
    var offer by mutableStateOf<Pair<String, () -> Unit>?>(null)
        private set
    private var n by mutableIntStateOf(0)
    val shown get() = n

    fun show(text: String, undo: () -> Unit) { offer = text to undo; n++ }
    fun clear() { offer = null }
}

@Composable
fun UndoBar(modifier: Modifier = Modifier) {
    val (text, undo) = Undo.offer ?: return
    val shape = CardShape
    androidx.compose.runtime.LaunchedEffect(Undo.shown) { kotlinx.coroutines.delay(5000); Undo.clear() }
    Row(
        modifier.padding(horizontal = 12.dp, vertical = 8.dp).fillMaxWidth().background(C.menu, shape).border(1.dp, C.text3, shape).padding(start = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Txt(text, F.body, Modifier.weight(1f), maxLines = 2)
        TextButton("Undo") { undo(); Undo.clear() }
    }
}
