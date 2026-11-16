package com.nav.deck

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Deck's palette (Design/Theme.swift) with the default "Deep teal" accent. Lime only for wins and countdowns. */
object C {
    val bg = Color(0xFF000000)
    val tile = Color(0xFF0C0C0C)
    val border = Color(0xFF262626)
    val line = Color(0xFF1F1F1F)
    val text = Color(0xFFEDEDED)
    val text2 = Color(0xFF888888)
    val muted = Color(0xFF5E5E5E)
    val lime = Color(0xFFC6FF3D)
    val onLime = Color(0xFF1A2400)
    val warn = Color(0xFFF5A623)
    val surface = Color(0xFF071A1A)
    val accentBorder = Color(0xFF12302F)
    val soft = Color(0xFF7FB3AB)
    val accent = Color(0xFF4FC9B8)
    val fill = Color(0xFF0C2524)
}

/** Inter for words, JetBrains Mono only for times and metadata. Weights 400 and 500. */
object F {
    private val inter = FontFamily(Font(R.font.inter_regular, FontWeight.Normal), Font(R.font.inter_medium, FontWeight.Medium))
    private val monoFamily = FontFamily(Font(R.font.mono_regular, FontWeight.Normal))

    fun ui(size: Int, medium: Boolean = false, color: Color = C.text) =
        TextStyle(fontFamily = inter, fontSize = size.sp, fontWeight = if (medium) FontWeight.Medium else FontWeight.Normal, color = color)

    fun mono(size: Int, color: Color = C.text2) = TextStyle(fontFamily = monoFamily, fontSize = size.sp, color = color)

    val body = ui(15)
    val label = ui(13, color = C.text2)
}

@Composable
fun Txt(text: String, style: TextStyle = F.body, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) =
    BasicText(text, modifier, style, overflow = TextOverflow.Ellipsis, maxLines = maxLines)

/** The one tile style: near-black, 1dp border, radius 12, padding 16. */
@Composable
fun Tile(label: String, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Column(
        Modifier.fillMaxWidth().clip(shape).background(C.tile).border(1.dp, C.border, shape).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Txt(label, F.label)
        content()
    }
}

/** Small secondary button in the accent colours. */
@Composable
fun Pill(text: String, onClick: () -> Unit) {
    val shape = RoundedCornerShape(50)
    Box(
        Modifier.clip(shape).background(C.fill).border(1.dp, C.accentBorder, shape)
            .clickable(role = Role.Button, onClick = onClick).heightIn(min = 36.dp).padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) { Txt(text, F.ui(13, color = C.soft), maxLines = 1) }
}

/** The main action. Turns lime with the `done` text for a moment after it worked. */
@Composable
fun PrimaryButton(text: String, done: String? = null, enabled: Boolean = true, onClick: () -> Unit) {
    val shape = RoundedCornerShape(8.dp)
    val bg = when { done != null -> C.lime; enabled -> C.accent; else -> C.border }
    val fg = when { done != null -> C.onLime; enabled -> C.bg; else -> C.muted }
    Box(
        Modifier.fillMaxWidth().clip(shape).background(bg).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp).padding(12.dp),
        contentAlignment = Alignment.Center,
    ) { Txt(done ?: text, F.ui(15, medium = true, color = fg), maxLines = 1) }
}

/** Single-line text box with a placeholder. The keyboard's Done key runs `onDone`. */
@Composable
fun Field(value: String, onChange: (String) -> Unit, placeholder: String, keyboard: KeyboardType = KeyboardType.Text, onDone: () -> Unit = {}) {
    val shape = RoundedCornerShape(8.dp)
    BasicTextField(
        value, onChange,
        Modifier.fillMaxWidth(),
        textStyle = F.body,
        singleLine = true,
        cursorBrush = SolidColor(C.accent),
        keyboardOptions = KeyboardOptions(keyboardType = keyboard, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        decorationBox = { inner ->
            Box(Modifier.fillMaxWidth().clip(shape).background(C.bg).border(1.dp, C.border, shape).heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 13.dp)) {
                if (value.isEmpty()) Txt(placeholder, F.ui(15, color = C.muted), maxLines = 1)
                inner()
            }
        },
    )
}

/** A pill showing the choice; tapping it lists the options underneath. No animation. */
@Composable
fun <T> Dropdown(label: String, options: List<T>, name: (T) -> String, onPick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Pill("$label  ▾") { open = !open }
        if (open) {
            val shape = RoundedCornerShape(8.dp)
            Column(Modifier.fillMaxWidth().clip(shape).background(C.bg).border(1.dp, C.border, shape)) {
                options.forEach { o ->
                    Txt(name(o), F.body, Modifier.fillMaxWidth().clickable(role = Role.Button) { onPick(o); open = false }.padding(12.dp), maxLines = 1)
                }
            }
        }
    }
}

/** One line of a list: mono metadata on the left, the words after it, an optional trailing note. */
@Composable
fun ListRow(meta: String, text: String, trailing: String? = null, trailingColor: Color = C.text2) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Txt(meta, F.mono(13), Modifier.widthIn(min = 64.dp), maxLines = 1)
        Txt(text, F.body, Modifier.weight(1f), maxLines = 2)
        if (trailing != null) Txt(trailing, F.mono(13, trailingColor), maxLines = 1)
    }
}

/** A list line with a tick circle in front; tapping the circle runs `onTick`. */
@Composable
fun CheckRow(text: String, meta: String?, onTick: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(32.dp, 44.dp).clickable(role = Role.Checkbox, onClickLabel = "Done", onClick = onTick), contentAlignment = Alignment.CenterStart) {
            Box(Modifier.size(20.dp).border(1.5.dp, C.soft, CircleShape))
        }
        Txt(text, F.body, Modifier.weight(1f), maxLines = 2)
        if (meta != null) Txt(meta, F.mono(13), maxLines = 1)
    }
}
