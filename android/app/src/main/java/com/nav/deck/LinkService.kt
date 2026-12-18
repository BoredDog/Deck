package com.nav.deck

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.Network
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Stays connected to the mailbox while linked: long-polls `…/phone`, so the Mac's snapshots arrive within seconds
 * (docs/sync.md "Phone behaviour"). Type remoteMessaging: it carries messages between your own devices, and unlike
 * dataSync it has no daily time limit on Android 15.
 */
class LinkService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loop: Job? = null
    private var network: Network? = null
    private var connected: Boolean? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) {
            // The first call is the network we already have; a new one cuts the old poll short and retries at once.
            val had = network
            network = n
            if (had != null && had != n) LinkSync.interrupt()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Into the foreground first, even when about to stop: Android requires it after startForegroundService.
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Mac connection", NotificationManager.IMPORTANCE_MIN).apply {
                    description = "Keeps Deck connected to your Mac"
                    setShowBadge(false)
                    setSound(null, null)
                    enableVibration(false)
                },
            )
            startForeground(ID, notification(true), ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING)
        } catch (e: Exception) {
            // ForegroundServiceStartNotAllowedException, e.g. when Android restarts it in the background. Deck syncs when opened instead.
            Log.w(TAG, "Couldn't stay connected", e)
            stopSelf()
            return START_NOT_STICKY
        }
        if (LinkSync.link(this) == null) { stopSelf(); return START_NOT_STICKY }
        Ring.recover(this)
        if (loop == null) {
            runCatching { getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(callback) }
            loop = scope.launch { poll() }
            Phone.watchTexts(this)
        }
        return START_STICKY
    }

    private suspend fun poll() {
        var backoff = 5_000L
        while (scope.isActive) {
            if (LinkSync.link(this) == null) break
            // Ops waiting, or a hello every 5 min so the Mac answers with a fresh snapshot (and knows the phone is there).
            // Fetch even when the send failed: the Mac's snapshot shouldn't wait on the phone's ops.
            if (LinkSync.waiting(this) || System.currentTimeMillis() - LinkSync.sentAt > 300_000) LinkSync.send(this)
            val problem = LinkSync.fetch(this, 50)
            show(problem == null)
            // A short pause, so a mailbox that answers at once can't spin the battery.
            if (problem == null) { backoff = 5_000; delay(1_000); continue }
            // A rejected token won't fix itself; the Mac tab says to link again.
            if (problem == LinkSync.REJECTED) break
            // Waits 5 s, doubling up to 5 min, or until LinkSync.interrupt (new network, new link, failed send).
            if (withTimeoutOrNull(backoff) { LinkSync.wake.receive() } != null) backoff = 5_000 else backoff = minOf(backoff * 2, 300_000)
        }
        stopSelf()
    }

    private fun show(ok: Boolean) {
        if (connected == ok) return
        connected = ok
        runCatching { getSystemService(NotificationManager::class.java).notify(ID, notification(ok)) }
    }

    private fun notification(ok: Boolean): Notification = Notification.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_tab_mac)
        .setContentTitle(if (ok) "Connected to your Mac" else "Reconnecting…")
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).setAction(MainActivity.SHOW_MAC),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setCategory(Notification.CATEGORY_SERVICE)
        // Android lets only an app in front read the clipboard, so this opens an invisible screen that does.
        .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_tab_mac), "Send clipboard",
            PendingIntent.getActivity(this, 1, Intent(this, ClipActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build())
        .build()

    override fun onDestroy() {
        runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(callback) }
        Phone.unwatchTexts(this)
        scope.cancel()
        LinkSync.interrupt()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "LinkService"
        private const val CHANNEL = "link"
        private const val ID = 8

        /** Only from the foreground (an open activity): Android refuses a start from the background, and then Deck syncs when opened. */
        fun start(c: Context) {
            try {
                c.startForegroundService(Intent(c, LinkService::class.java))
            } catch (e: Exception) { // ForegroundServiceStartNotAllowedException
                Log.w(TAG, "Not allowed to start", e)
            }
        }

        fun stop(c: Context) {
            c.stopService(Intent(c, LinkService::class.java))
        }
    }
}
