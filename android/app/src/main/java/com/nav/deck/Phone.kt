package com.nav.deck

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.telephony.SmsManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** This phone as a companion to the Mac: its status, notifications, texts, shares, clipboard and ring (docs/sync.md "Companion messages"). */
object Phone {
    private const val CHANNEL = "mac"
    private const val QUIET = "clipboard"
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val ids = AtomicInteger((System.currentTimeMillis() / 1000 % 1_000_000_000).toInt())

    fun prefs(c: Context) = c.getSharedPreferences("deck", Context.MODE_PRIVATE)
    private fun granted(c: Context, p: String) = c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    private fun macName(c: Context) = LinkSync.link(c)?.name ?: "your Mac"

    /** `phone` on every ops/hello message. */
    fun status(c: Context): JSONObject {
        val b = c.getSystemService(BatteryManager::class.java)
        return JSONObject().put("name", Settings.Global.getString(c.contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL)
            .put("battery", b.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(0, 100)).put("charging", b.isCharging)
            // Texts reach the Mac as notifications (notify.text), so it stops alerting from sms.threads.
            .put("textAlerts", textsOn(c) && notifyAccess(c))
            .put("quiet", c.getSystemService(NotificationManager::class.java).currentInterruptionFilter.let { it != NotificationManager.INTERRUPTION_FILTER_ALL && it != NotificationManager.INTERRUPTION_FILTER_UNKNOWN })
            .put("quietAccess", Quiet.access(c))
    }

    // MARK: notifications

    fun notifyOn(c: Context) = prefs(c).getBoolean("notifyOn", false)
    fun liveApps(c: Context): Set<String> = prefs(c).getStringSet("liveApps", null) ?: Relay.liveDefault
    fun setLiveApps(c: Context, apps: Set<String>) = prefs(c).edit().putStringSet("liveApps", apps).apply()
    fun apps(c: Context): Set<String> = prefs(c).getStringSet("notifyApps", null).orEmpty()
    fun setApps(c: Context, apps: Set<String>) = prefs(c).edit().putStringSet("notifyApps", apps).apply()
    fun notifyAccess(c: Context) = c.getSystemService(NotificationManager::class.java)
        .isNotificationListenerAccessGranted(ComponentName(c, NotifyListener::class.java))
    fun notifySettings(c: Context) = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
        .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, ComponentName(c, NotifyListener::class.java).flattenToString())

    /** Apps you can open, as package to name, sorted by name. */
    fun launchable(c: Context): List<Pair<String, String>> {
        val pm = c.packageManager
        return pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), PackageManager.ResolveInfoFlags.of(0))
            .map { it.activityInfo.applicationInfo }.distinctBy { it.packageName }.filter { it.packageName != c.packageName }
            .map { it.packageName to pm.getApplicationLabel(it).toString() }.sortedBy { it.second.lowercase() }
    }

    // MARK: calls

    fun callsOn(c: Context) = prefs(c).getBoolean("callsOn", false)

    /**
     * `call.ring` / `call.end`: straight to the Mac when the direct link is up, else through the mailbox. Slot `call`, so a
     * `call.end` replaces a `call.ring` the Mac hasn't fetched yet.
     */
    fun sendCall(c: Context, type: String, vararg fields: Pair<String, Any>) {
        if (!DirectLink.send(Mailbox.message(type, *fields))) LinkSync.post(c, type, *fields, slot = "call")
    }

    // MARK: texts

    val smsPermissions = arrayOf(Manifest.permission.READ_SMS, Manifest.permission.SEND_SMS, Manifest.permission.READ_CONTACTS)
    fun smsAllowed(c: Context) = granted(c, Manifest.permission.READ_SMS) && granted(c, Manifest.permission.SEND_SMS)
    /** The switch is on and Android allows it. */
    fun textsOn(c: Context) = prefs(c).getBoolean("textsOn", false) && smsAllowed(c)

    fun setTexts(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean("textsOn", on).apply()
        if (on) { watchTexts(c); textsChanged(c) }
        else {
            // The Mac drops its copy; turning it on again posts them afresh.
            prefs(c).edit().remove("smsHash").apply()
            LinkSync.post(c, "sms.threads", "threads" to JSONArray(), slot = "sms")
        }
        LinkSync.kick(c) // a hello, so the Mac learns where text alerts now come from (`textAlerts`)
    }

    @Volatile private var observer: ContentObserver? = null
    @Volatile private var app: Context? = null
    private val repost = Runnable { io.execute { app?.let { runCatching { syncTexts(it) } } } }

    /** Reposts the threads about 2 s after the last change, so a burst of changes is one message. */
    fun textsChanged(c: Context) {
        app = c.applicationContext
        main.removeCallbacks(repost)
        main.postDelayed(repost, 2000)
    }

    /** While LinkService runs (and when you turn texts on). Android needs READ_SMS for this. */
    @Synchronized fun watchTexts(c: Context) {
        if (observer != null || !textsOn(c)) return
        val a = c.applicationContext
        val o = object : ContentObserver(main) { override fun onChange(self: Boolean) { textsChanged(a) } }
        runCatching { a.contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, o); observer = o }
    }

    @Synchronized fun unwatchTexts(c: Context) {
        observer?.let { runCatching { c.applicationContext.contentResolver.unregisterContentObserver(it) } }
        observer = null
    }

    /** Queues `sms.threads` if they changed since the last post. On each hello too, which catches changes made while the service was stopped. */
    fun syncTexts(c: Context) {
        if (!textsOn(c) || LinkSync.link(c) == null) return
        val threads = readThreads(c)
        val hash = threads.toString().hashCode()
        if (prefs(c).getInt("smsHash", 0) == hash && prefs(c).contains("smsHash")) return
        prefs(c).edit().putInt("smsHash", hash).apply()
        LinkSync.post(c, "sms.threads", "threads" to threads, slot = "sms")
    }

    private fun readThreads(c: Context): JSONArray {
        val rows = mutableListOf<SmsRow>()
        val cols = arrayOf(Telephony.Sms._ID, Telephony.Sms.THREAD_ID, Telephony.Sms.ADDRESS, Telephony.Sms.DATE, Telephony.Sms.BODY, Telephony.Sms.TYPE)
        c.contentResolver.query(Telephony.Sms.CONTENT_URI, cols, null, null, "${Telephony.Sms.DATE} DESC")?.use { cur ->
            // shortcut: the newest 3000 texts only; a busy phone's 30 newest threads all fit in that.
            while (rows.size < 3000 && cur.moveToNext()) {
                rows += SmsRow(cur.getLong(0), cur.getLong(1), cur.getString(2).orEmpty(), cur.getLong(3), cur.getString(4).orEmpty(), cur.getInt(5))
            }
        }
        val contacts = granted(c, Manifest.permission.READ_CONTACTS)
        val names = HashMap<String, String?>()
        return Relay.threads(rows) { a -> if (!contacts || a.isEmpty()) null else names.getOrPut(a) { contactName(c, a) } }
    }

    private fun contactName(c: Context, address: String): String? = runCatching {
        val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(address))
        c.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()

    private fun sendText(c: Context, m: JSONObject) {
        val to = m.optString("to")
        val body = m.optString("body")
        // A text that waited in the mailbox while the phone was offline would arrive out of the blue.
        if (Relay.stale(m.optLong("at"), System.currentTimeMillis())) { notSent(c, to, "Sent from the Mac too long ago"); return }
        val ok = textsOn(c) && to.isNotBlank() && body.isNotEmpty() && runCatching {
            val sms = c.getSystemService(SmsManager::class.java)
            val parts = sms.divideMessage(body)
            // Its own request code, so a second text in flight can't overwrite this one's recipient.
            val sent = PendingIntent.getBroadcast(c, ids.incrementAndGet(), Intent(c, PhoneReceiver::class.java).setAction(PhoneReceiver.SENT).putExtra("to", to),
                PendingIntent.FLAG_IMMUTABLE)
            // Deck isn't the default SMS app, so the system writes the sent message to the provider itself; the observer then reposts.
            sms.sendMultipartTextMessage(to, null, parts, ArrayList(parts.map { sent }), null)
        }.isSuccess
        if (!ok) notSent(c, to)
        textsChanged(c)
    }

    /** One per recipient (the Mac replaces a notification with the same key), so a long text failing in every part alerts once. */
    fun notSent(c: Context, to: String, why: String? = null) = LinkSync.post(
        c, "notify.post", "key" to "deck-sms-$to", "app" to c.packageName, "appName" to "Deck",
        "title" to "Text not sent", "text" to if (why == null) "Your text to $to didn't go through." else "Your text to $to wasn't sent. $why.",
        "at" to System.currentTimeMillis(),
    )

    // MARK: from the Mac

    /** A message from the Mac other than the snapshot. Called once per message (seen ids drop repeats). */
    fun handle(c: Context, m: JSONObject) {
        val mac = macName(c)
        when (m.optString("type")) {
            "sms.send" -> sendText(c, m)
            "clipboard" -> m.optString("text").takeIf { it.isNotEmpty() }?.let { copy(c, it); show(c, "Clipboard from $mac", it, null, clip = true) }
            "share" -> share(c, m, mac)
            "locate" -> if (!Relay.stale(m.optLong("at"), System.currentTimeMillis())) Find.locate(c)
            "ring" -> if (!Relay.stale(m.optLong("at"), System.currentTimeMillis())) Ring.start(c)
            // Then a hello, so the Mac's Quiet button shows what really happened.
            "quiet" -> if (!Relay.stale(m.optLong("at"), System.currentTimeMillis())) { Quiet.remote(c, m.optBoolean("on")); LinkSync.kick(c, 500) }
            // Dismissed on the Mac (a banner closed, or its list cleared): clear it here too.
            "notify.dismiss" -> NotifyListener.dismiss((m.optJSONArray("keys")?.let { a -> List(a.length()) { a.optString(it) } } ?: emptyList()) + m.optString("key"))
            "notify.reply" -> replyText(c, m)
            "call.answer", "call.decline" -> if (!Relay.callStale(m.optLong("at"), System.currentTimeMillis())) {
                NotifyListener.callAction(m.optString("key"), m.optString("type") == "call.answer")
            }
            "drop.offer", "share.file" -> Drop.handle(c, m)
            "look" -> MacLook.got(m)
        }
    }

    /** A reply typed on the Mac, through the text notification's own Reply, so an RCS chat stays RCS. Never falls back to SMS. */
    private fun replyText(c: Context, m: JSONObject) {
        val to = m.optString("to").ifBlank { "this chat" }
        val text = m.optString("text").trim()
        if (text.isEmpty()) return
        if (Relay.stale(m.optLong("at"), System.currentTimeMillis())) { notSent(c, to, "Sent from the Mac too long ago"); return }
        NotifyListener.reply(c, m.optString("key"), text) { ok -> if (!ok) notSent(c, to, "Its notification is gone from your phone") }
    }

    // Sensitive: Android then hides it in its copy preview and keyboards' clipboard suggestions.
    private fun copy(c: Context, text: String) = c.getSystemService(ClipboardManager::class.java).setPrimaryClip(
        ClipData.newPlainText("From your Mac", text).apply { description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) } },
    )

    private fun share(c: Context, m: JSONObject, mac: String) {
        val text = m.optString("text").trim()
        when (m.optString("kind")) {
            "url", "text" -> when {
                text.isEmpty() -> Unit
                Relay.kind(text) == "url" -> show(c, "Link from $mac", text, Intent(Intent.ACTION_VIEW, Uri.parse(text)))
                else -> { copy(c, text); show(c, "Copied from $mac", text, null) }
            }
            "file" -> {
                val name = BackupPlan.segment(m.optString("name"))
                val mime = m.optString("mime").takeIf { Regex("[\\w.+-]+/[\\w.+-]+").matches(it) } ?: "application/octet-stream"
                val uri = runCatching { val bytes = Base64.getDecoder().decode(m.optString("data")); save(c, name, mime) { it.write(bytes) } }.getOrNull()
                if (uri == null) show(c, "Couldn't save $name", "From $mac", null)
                else show(c, name, "From $mac · in Downloads", Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            }
        }
    }

    /** Into Downloads through MediaStore: no storage permission needed, and it picks a free name. */
    fun save(c: Context, name: String, mime: String, write: (java.io.OutputStream) -> Unit): Uri {
        val cr = c.contentResolver
        val uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }) ?: error("no uri")
        try {
            cr.openOutputStream(uri)!!.use(write)
            cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) { cr.delete(uri, null, null); throw e }
        return uri
    }

    /** `clip`: the clipboard, on the quiet channel, and its text hidden on the lock screen. */
    private fun show(c: Context, title: String, text: String, open: Intent?, clip: Boolean = false) {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "From your Mac", NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(NotificationChannel(QUIET, "Clipboard from your Mac", NotificationManager.IMPORTANCE_LOW))
        val id = ids.incrementAndGet()
        val b = Notification.Builder(c, if (clip) QUIET else CHANNEL).setSmallIcon(R.drawable.ic_tab_mac).setContentTitle(title).setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text)).setAutoCancel(true)
        if (clip) b.setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(Notification.Builder(c, QUIET).setSmallIcon(R.drawable.ic_tab_mac).setContentTitle("Clipboard from your Mac").build())
        open?.let { b.setContentIntent(PendingIntent.getActivity(c, id, it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)) }
        runCatching { nm.notify(id, b.build()) }
    }

    // MARK: to the Mac

    /** Reads the clipboard (only works while Deck is in front) and sends it. Returns what to tell the user. */
    fun sendClipboard(c: Context): String {
        if (LinkSync.link(c) == null) return "Link your Mac in Deck first"
        val text = c.getSystemService(ClipboardManager::class.java).primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(c)?.toString()
        if (text.isNullOrEmpty()) return "The clipboard is empty"
        LinkSync.post(c, "clipboard", "text" to text)
        return "Clipboard sent to ${macName(c)}"
    }

    /** From the share sheet. Blocking (keeps or copies the file). `relayOk`: the user agreed to send a big file through the server. Returns what to tell the user. */
    fun share(c: Context, i: Intent, relayOk: Boolean = false): String {
        if (LinkSync.link(c) == null) return "Link your Mac in Deck first"
        val stream = i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        val text = i.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim()
        when {
            stream != null -> return Drop.share(c, stream, relayOk)
            !text.isNullOrEmpty() -> LinkSync.post(c, "share", "kind" to Relay.kind(text), "text" to text)
            else -> return "Nothing to send"
        }
        return "Sending to ${macName(c)}"
    }
}

/** Forwards the notifications of the apps you chose to the Mac. Android binds it once you allow notification access. */
class NotifyListener : NotificationListenerService() {
    private val sent = HashMap<String, String>()
    private val liveLast = HashMap<String, Pair<Long, String>>()
    private val textLast = HashMap<String, Long>()
    /** Each text notification's Reply action, for `notify.reply`. */
    private val replies = HashMap<String, Notification.Action>()
    /** Ringing calls by notification key: Answer, Decline and this ring's wire key. Dialers reuse one key for every call,
     *  so the Mac gets `<key>#<ring>` and a late tap meant for an earlier call matches nothing. */
    private class Ring(val answer: PendingIntent?, val decline: PendingIntent?, val wire: String)
    private val calls = HashMap<String, Ring>()

    override fun onListenerConnected() { live = this }
    override fun onListenerDisconnected() { if (live === this) live = null }

    override fun onNotificationPosted(sbn: StatusBarNotification, map: RankingMap) {
        if (call(sbn) || live(sbn)) return
        if (LinkSync.link(this) == null) return
        val r = Ranking().also { map.getRanking(sbn.key, it) }
        val sms = if (Phone.textsOn(this)) Telephony.Sms.getDefaultSmsPackage(this) else null
        val n = sbn.notification
        when (Relay.forward(sbn.packageName, n.flags, r.importance, Phone.apps(this), packageName, sms, Phone.notifyOn(this))) {
            Relay.Route.NONE -> return
            Relay.Route.TEXT -> { text(sbn); return }
            Relay.Route.NOTIFY -> Unit
        }
        val x = n.extras
        val title = x.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = (x.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: x.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty().take(500)
        if (!Relay.fresh(sent, sbn.key, title, text)) return
        val label = runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(sbn.packageName, 0)).toString() }.getOrDefault(sbn.packageName)
        LinkSync.post(this, "notify.post", "key" to sbn.key, "app" to sbn.packageName, "appName" to label, "title" to title, "text" to text, "at" to sbn.postTime)
    }

    /** A text (SMS or RCS) from the default SMS app: its new messages as `notify.text`, and its Reply kept for `notify.reply`. */
    private fun text(sbn: StatusBarNotification) {
        val n = sbn.notification
        val x = n.extras
        n.actions?.filter { !it.remoteInputs.isNullOrEmpty() }
            ?.let { a -> a.firstOrNull { it.semanticAction == Notification.Action.SEMANTIC_ACTION_REPLY } ?: a.firstOrNull() }
            ?.let { replies[sbn.key] = it }
        val group = if (x.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION)) x.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString() else null
        val user = x.getParcelable(Notification.EXTRA_MESSAGING_PERSON, android.app.Person::class.java)
        val style = Notification.MessagingStyle.Message.getMessagesFromBundleArray(x.getParcelableArray(Notification.EXTRA_MESSAGES, android.os.Parcelable::class.java))
        val msgs = style.map { m ->
            val p = m.senderPerson
            val mine = p == null && m.sender == null || p != null && user != null && (p.key != null && p.key == user.key || p.name == user.name)
            val body = m.text?.toString()?.takeIf { it.isNotBlank() } ?: Relay.attachment(m.dataMimeType)
            Relay.TextMsg(if (mine) null else (p?.name ?: m.sender)?.toString().orEmpty().ifBlank { "Someone" }, body.take(500), m.timestamp)
        }.ifEmpty {
            // No MessagingStyle: the plain title and text, as one message.
            val t = x.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            val b = (x.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: x.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty().take(500)
            listOf(Relay.TextMsg(t.ifBlank { "Someone" }, b, if (n.`when` > 0) n.`when` else sbn.postTime))
        }
        for (m in Relay.newTexts(textLast, sbn.key, msgs)) {
            LinkSync.post(this, "notify.text", "key" to sbn.key, "title" to Relay.textTitle(m.from!!, group), "text" to m.text, "at" to m.at)
        }
    }

    /**
     * An incoming call (CATEGORY_CALL) goes as `call.ring` once, while Calls on Mac is on; `call.end` when it stops
     * ringing (answered, declined, missed). True if it was a call.
     */
    private fun call(sbn: StatusBarNotification): Boolean {
        val n = sbn.notification
        if (n.category != Notification.CATEGORY_CALL || !Phone.callsOn(this) || LinkSync.link(this) == null) return false
        val x = n.extras
        if (!Relay.ringing(x.getInt(Notification.EXTRA_CALL_TYPE), n.fullScreenIntent != null)) {
            calls.remove(sbn.key)?.let { Phone.sendCall(this, "call.end", "key" to it.wire) }
            return true
        }
        val acts = n.actions.orEmpty()
        val (a, d) = Relay.callActions(acts.map { it.title?.toString().orEmpty() })
        val answer = x.getParcelable(Notification.EXTRA_ANSWER_INTENT, PendingIntent::class.java) ?: a?.let { acts[it].actionIntent }
        val decline = x.getParcelable(Notification.EXTRA_DECLINE_INTENT, PendingIntent::class.java) ?: d?.let { acts[it].actionIntent }
        val old = calls[sbn.key]
        val wire = old?.wire ?: "${sbn.key}#${sbn.postTime}"
        calls[sbn.key] = Ring(answer, decline, wire)
        if (old == null) {
            val p = x.getParcelable(Notification.EXTRA_CALL_PERSON, android.app.Person::class.java)
            val name = p?.name?.toString()?.takeIf { it.isNotBlank() } ?: x.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            val number = Relay.callNumber(p?.uri)
            Phone.sendCall(this, "call.ring", "key" to wire, "name" to name.take(200), "number" to (number ?: org.json.JSONObject.NULL))
        }
        return true
    }

    /** Ongoing notifications of the chosen apps become live activities on the Mac. True if this one was one. */
    private fun live(sbn: StatusBarNotification): Boolean {
        val n = sbn.notification
        if (n.flags and Notification.FLAG_ONGOING_EVENT == 0 || sbn.packageName !in Phone.liveApps(this) || LinkSync.link(this) == null) return false
        val x = n.extras
        val title = x.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().take(200)
        if (!Relay.liveDue(liveLast, sbn.key, title, System.currentTimeMillis())) return true
        val text = (x.getCharSequence(Notification.EXTRA_TEXT) ?: x.getCharSequence(Notification.EXTRA_SUB_TEXT))?.toString().orEmpty().take(200)
        val progress = Relay.liveProgress(x.getInt(Notification.EXTRA_PROGRESS), x.getInt(Notification.EXTRA_PROGRESS_MAX), x.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
        val label = runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(sbn.packageName, 0)).toString() }.getOrDefault(sbn.packageName)
        LinkSync.post(this, "live.update", "key" to sbn.key, "app" to label, "title" to title, "text" to text, "progress" to (progress ?: org.json.JSONObject.NULL), slot = "live-${sbn.key}")
        return true
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        // textLast is kept: a chat's next notification may repost messages already sent.
        replies.remove(sbn.key)
        calls.remove(sbn.key)?.let { Phone.sendCall(this, "call.end", "key" to it.wire) }
        if (liveLast.remove(sbn.key) != null) LinkSync.post(this, "live.end", "key" to sbn.key, slot = "live-${sbn.key}")
        if (sent.remove(sbn.key) != null) LinkSync.post(this, "notify.remove", "key" to sbn.key)
    }

    companion object {
        @Volatile private var live: NotifyListener? = null

        /** Clears these notifications on the phone. Forgotten first, so the Mac isn't told about a removal it asked for. */
        fun dismiss(keys: List<String>) {
            val l = live ?: return
            // On the main thread, where the listener's callbacks use `sent` too.
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                for (k in keys.filter { it.isNotEmpty() }) { l.sent.remove(k); runCatching { l.cancelNotification(k) } }
            }
        }

        /** Presses a ringing call's own Answer or Decline, as asked from the Mac. Nothing if it has stopped ringing. */
        fun callAction(key: String, answer: Boolean) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                val r = live?.calls?.get(key.substringBeforeLast('#'))?.takeIf { it.wire == key }
                val pi = if (answer) r?.answer else r?.decline
                runCatching { pi?.send() }
            }
        }

        /** Sends `text` through that text notification's Reply. `done(false)` when the notification or its Reply is gone. */
        fun reply(c: Context, key: String, text: String, done: (Boolean) -> Unit) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                val l = live
                val a = l?.replies?.get(key)?.takeIf { runCatching { l.activeNotifications }.getOrNull().orEmpty().any { it.key == key } }
                done(a != null && runCatching {
                    val i = Intent()
                    android.app.RemoteInput.addResultsToIntent(a.remoteInputs, i, Bundle().apply { a.remoteInputs.forEach { putCharSequence(it.resultKey, text) } })
                    android.app.RemoteInput.setResultsSource(i, android.app.RemoteInput.SOURCE_FREE_FORM_INPUT)
                    a.actionIntent.send(c, 0, i)
                }.isSuccess)
            }
        }
    }
}

/** "Send to Mac" in the share sheet: queues it, says so briefly, and is gone. A file over 50 MB that would go through the home server is asked about first. */
class ShareActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val i = intent
        thread {
            val big = runCatching { Drop.askFirst(this, i) }.getOrNull()
            runOnUiThread {
                if (big == null) send(i, false)
                else android.app.AlertDialog.Builder(this, if (resources.configuration.isNightModeActive) android.R.style.Theme_DeviceDefault_Dialog_Alert else android.R.style.Theme_DeviceDefault_Light_Dialog_Alert)
                    .setTitle("Send $big through your home server?")
                    .setMessage("Your Mac isn't on this Wi-Fi. It goes encrypted.")
                    .setPositiveButton("Send") { _, _ -> send(i, true) }
                    .setNegativeButton("Cancel") { _, _ -> finish() }
                    .setOnCancelListener { finish() }
                    .show()
            }
        }
    }

    // Finishes only after keeping the file: a shared file's read access ends with this screen.
    private fun send(i: Intent, relayOk: Boolean) = thread {
        val said = runCatching { Phone.share(this, i, relayOk) }.getOrDefault("Couldn't read that")
        runOnUiThread { Toast.makeText(applicationContext, said, Toast.LENGTH_SHORT).show(); finish() }
    }
}

/** From the connection notification's "Send clipboard": Android only lets an app in front read the clipboard, so this invisible screen does. */
class ClipActivity : Activity() {
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || isFinishing) return
        Toast.makeText(applicationContext, Phone.sendClipboard(this), Toast.LENGTH_SHORT).show()
        finish()
    }
}

/** The ring's full-screen page, over the lock screen. */
class RingActivity : ComponentActivity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        setContent {
            Column(Modifier.fillMaxSize().background(C.bg).padding(vertical = 24.dp), verticalArrangement = Arrangement.Center) {
                Row(Modifier.padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                    Dot(C.live)
                    Txt("FIND MY PHONE", F.label, Modifier.padding(start = 8.dp), C.text2, maxLines = 1)
                }
                Txt("Your Mac is looking for this phone", F.large, Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp))
                FilledButton("Stop") { Ring.stop(this@RingActivity); finish() }
            }
        }
    }
}

/** A sent text's result, and the ring's Stop button. */
class PhoneReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        when (i.action) {
            SENT -> { if (resultCode != Activity.RESULT_OK) Phone.notSent(c, i.getStringExtra("to").orEmpty()); Phone.textsChanged(c) }
            STOP_RING -> Ring.stop(c)
        }
    }

    companion object {
        const val SENT = "com.nav.deck.action.SMS_SENT"
        const val STOP_RING = "com.nav.deck.action.STOP_RING"
    }
}

/** "Find my phone": the alarm sound at full alarm volume until Stop or 60 s, then the volume goes back. */
object Ring {
    private const val CHANNEL = "ring"
    private const val ID = 9
    // The alarm volume from before the ring, saved so it goes back even if Deck is killed mid-ring.
    private const val VOLUME = "ringVolume"
    private val main = Handler(Looper.getMainLooper())
    private var tone: Ringtone? = null
    private var app: Context? = null
    private val timeout = Runnable { app?.let(::stop) }

    fun start(c: Context) { main.post { play(c) } }

    private fun play(c: Context) {
        val a = c.applicationContext
        app = a
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, 60_000)
        if (tone?.isPlaying == true) return
        val am = a.getSystemService(AudioManager::class.java)
        val p = Phone.prefs(a)
        if (!p.contains(VOLUME)) p.edit().putInt(VOLUME, am.getStreamVolume(AudioManager.STREAM_ALARM)).commit() // saved before it's raised
        runCatching { am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0) }
        val uri = listOf(RingtoneManager.TYPE_ALARM, RingtoneManager.TYPE_RINGTONE).firstNotNullOfOrNull { RingtoneManager.getActualDefaultRingtoneUri(a, it) }
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
        tone = RingtoneManager.getRingtone(a, uri)?.apply {
            audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
            isLooping = true
            play()
        }
        val nm = a.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Find this phone", NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) })
        val page = PendingIntent.getActivity(a, ID, Intent(a, RingActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getBroadcast(a, ID, Intent(a, PhoneReceiver::class.java).setAction(PhoneReceiver.STOP_RING), PendingIntent.FLAG_IMMUTABLE)
        val b = Notification.Builder(a, CHANNEL).setSmallIcon(R.drawable.ic_tab_mac).setContentTitle("Your Mac is looking for this phone")
            .setCategory(Notification.CATEGORY_ALARM).setOngoing(true).setContentIntent(page)
            .addAction(Notification.Action.Builder(Icon.createWithResource(a, R.drawable.ic_tab_mac), "Stop", stop).build())
        // Without the full-screen permission it is still a heads-up notification with Stop.
        if (nm.canUseFullScreenIntent()) b.setFullScreenIntent(page, true)
        runCatching { nm.notify(ID, b.build()) }
    }

    fun stop(c: Context) { main.post { quiet(c) } }

    /** On app and service start: puts back a volume left raised by a ring that never finished (Deck was killed). */
    fun recover(c: Context) { main.post { if (tone == null && Phone.prefs(c).contains(VOLUME)) quiet(c) } }

    private fun quiet(c: Context) {
        main.removeCallbacks(timeout)
        tone?.stop()
        tone = null
        val am = c.applicationContext.getSystemService(AudioManager::class.java)
        val p = Phone.prefs(c)
        p.getInt(VOLUME, -1).takeIf { it >= 0 }?.let { v -> runCatching { am.setStreamVolume(AudioManager.STREAM_ALARM, v, 0) } }
        p.edit().remove(VOLUME).apply()
        c.applicationContext.getSystemService(NotificationManager::class.java).cancel(ID)
    }
}
