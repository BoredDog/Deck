package com.nav.deck

import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.time.Instant

/**
 * Lock the Mac, or see who is at it (docs/sync.md `mac.lock`, `mac.look`). Both go through the mailbox, so they work from
 * anywhere with internet. The photo is kept only in memory, never saved.
 */
object MacLook {
    var photo by mutableStateOf<ImageBitmap?>(null); private set
    var taken by mutableStateOf<Instant?>(null); private set
    /** Waiting for the Mac's answer, or what went wrong. */
    var said by mutableStateOf<String?>(null)
    var waiting by mutableStateOf(false)

    /** The Mac's `look` answer. */
    fun got(m: JSONObject) {
        val img = if (m.optBoolean("ok")) runCatching {
            val b = Base64.decode(m.optString("jpeg"), Base64.DEFAULT)
            BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap()
        }.getOrNull() else null
        Handler(Looper.getMainLooper()).post {
            waiting = false
            if (img != null) { photo = img; taken = Instant.now(); said = null }
            else said = m.optString("reason").ifEmpty { "The photo didn't come through." }
        }
    }
}

@Composable
fun MacLookSection(locked: Boolean) {
    val ctx = LocalContext.current
    var locking by remember { mutableStateOf(false) }
    LaunchedEffect(locking, locked) { if (locked) locking = false else if (locking) { delay(60_000); locking = false } }
    LaunchedEffect(MacLook.waiting) {
        if (MacLook.waiting) { delay(60_000); if (MacLook.waiting) { MacLook.waiting = false; MacLook.said = "No answer from your Mac. It may be asleep or offline." } }
    }
    Section("This Mac", MacLook.said ?: "Works from anywhere. The photo is only shown here, never saved.", footerColor = if (MacLook.said != null && !MacLook.waiting) C.warn else C.text2) {
        ListRow("Screen", value = if (locked) "Locked" else "Unlocked", valueColor = if (locked) C.live else C.warn)
        ActionRow(if (locking) "Locking…" else "Lock now", enabled = !locking) { LinkSync.queue(ctx, Sync.macLock(), 0); locking = true }
        ActionRow(if (MacLook.waiting) "Taking a photo…" else "Take a photo", enabled = !MacLook.waiting) {
            LinkSync.queue(ctx, Sync.macLook(), 0)
            MacLook.waiting = true; MacLook.said = null
        }
        MacLook.photo?.let { p ->
            Image(p, "Photo from your Mac's camera", Modifier.fillMaxWidth().padding(16.dp).clip(RoundedCornerShape(12.dp)), contentScale = ContentScale.FillWidth)
            MacLook.taken?.let { ListRow("Taken", value = Moodle.ago(it, Instant.now())) }
        }
    }
}
