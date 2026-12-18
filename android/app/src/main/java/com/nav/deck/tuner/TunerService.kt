package com.nav.deck.tuner

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.audiofx.AudioEffect
import android.os.Build
import android.os.IBinder
import com.nav.deck.MainActivity
import com.nav.deck.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Foreground service that listens for audio-session broadcasts and keeps a DynamicsProcessing
 * instance attached to each announced session.
 *
 * The receiver is registered at runtime (not in the manifest) on purpose: these broadcasts are
 * implicit, which manifest receivers haven't received since Android 8, and Android 14+ defers
 * runtime-registered broadcasts to cached processes. The foreground service keeps us uncached.
 */
class TunerService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var sessions: EffectSessionManager
    private lateinit var devices: OutputDeviceTracker
    private lateinit var playback: PlaybackMonitor
    private var receiverRegistered = false
    private var lastParams: DspParams? = null

    private val sessionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val session = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, AudioManager.ERROR)
            val pkg = intent.getStringExtra(AudioEffect.EXTRA_PACKAGE_NAME) ?: "unknown"
            val type = intent.getIntExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC)
            TunerState.broadcastsReceived.value += 1
            TunerState.lastBroadcastAt.value = System.currentTimeMillis()
            DebugLog.i(TAG, "Broadcast ${intent.action?.substringAfterLast('.')} session=$session pkg=$pkg")
            if (session <= 0) {
                DebugLog.w(TAG, "Ignoring broadcast with invalid session id $session from $pkg")
                return
            }
            when (intent.action) {
                AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION -> sessions.open(session, pkg, type)
                AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION -> sessions.close(session)
            }
            refreshDiagnostics()
            updateNotification()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        if (!enterForeground()) return

        TunerState.serviceRunning.value = true
        DebugLog.i(TAG, "Service started (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")

        sessions = EffectSessionManager(this)
        val audioManager = getSystemService(AudioManager::class.java)

        devices = OutputDeviceTracker(audioManager) { TunerState.outputDevice.value = it }
        devices.start()

        playback = PlaybackMonitor(audioManager) {
            TunerState.mediaPlayers.value = it
            refreshDiagnostics()
        }
        playback.start()

        registerSessionReceiver()

        val settings = AppGraph.settings(this)
        scope.launch {
            combine(settings.state, TunerState.outputDevice) { s, device -> s.paramsFor(device) }
                .distinctUntilChanged()
                .conflate()
                .collect { params ->
                    sessions.apply(params)
                    lastParams = params
                    updateNotification()
                    delay(APPLY_THROTTLE_MS) // coalesce rapid slider drags
                }
        }
        scope.launch {
            // Per-device profiles: log which profile is active whenever the route changes.
            combine(settings.state, TunerState.outputDevice) { s, device -> device to s.profileFor(device) }
                .distinctUntilChanged { a, b -> a.first == b.first }
                .collect { (device, profile) ->
                    val preset = settings.state.value.presetById(profile.presetId)?.name ?: "Custom"
                    DebugLog.i(TAG, "Profile for ${device.name}: $preset, boost +${profile.boostDb} dB")
                }
        }
        scope.launch {
            settings.state.map { it.globalMode }.distinctUntilChanged().collect { global ->
                if (global) {
                    DebugLog.w(TAG, "Experimental global mode: attaching to session 0 (output mix)")
                    sessions.open(GLOBAL_SESSION, GLOBAL_PACKAGE, AudioEffect.CONTENT_TYPE_MUSIC)
                } else if (sessions.contains(GLOBAL_SESSION)) {
                    sessions.close(GLOBAL_SESSION)
                }
            }
        }
        scope.launch {
            combine(TunerState.outputDevice, TunerState.sessions) { _, _ -> }.collect { updateNotification() }
        }

        sessions.restorePersisted()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!TunerState.serviceRunning.value) return START_NOT_STICKY
        when (intent?.action) {
            ACTION_TOGGLE -> AppGraph.settings(this).update { it.copy(enabled = !it.enabled) }
            ACTION_STOP -> {
                DebugLog.i(TAG, "Stop requested from notification")
                // Turn it off too, or opening Deck would start it again.
                AppGraph.settings(this).update { it.copy(enabled = false) }
                stopSelf()
            }
            ACTION_SELF_TEST -> runSelfTest()
            ACTION_REATTACH -> sessions.reattachAll()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        if (receiverRegistered) runCatching { unregisterReceiver(sessionReceiver) }
        if (::devices.isInitialized) runCatching { devices.stop() }
        if (::playback.isInitialized) playback.stop()
        if (::sessions.isInitialized) sessions.releaseAll()
        TunerState.serviceRunning.value = false
        TunerState.unprocessedSince.value = null
        DebugLog.i(TAG, "Service stopped")
        super.onDestroy()
    }

    private fun enterForeground(): Boolean = try {
        startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        true
    } catch (t: Throwable) {
        // e.g. ForegroundServiceStartNotAllowedException when started from the background.
        DebugLog.e(TAG, "Could not enter foreground; open Deck to start the equalizer", t)
        stopSelf()
        false
    }

    private fun registerSessionReceiver() {
        val filter = IntentFilter().apply {
            addAction(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)
            addAction(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
        }
        try {
            // Must be EXPORTED: the broadcasts come from other apps (Spotify, YouTube Music, ...).
            registerReceiver(sessionReceiver, filter, RECEIVER_EXPORTED)
            receiverRegistered = true
            DebugLog.i(TAG, "Session broadcast receiver registered")
        } catch (t: Throwable) {
            DebugLog.e(TAG, "Failed to register the session broadcast receiver", t)
        }
    }

    /**
     * Verifies that an implicit OPEN broadcast reaches our runtime receiver on this OS build and that
     * DynamicsProcessing can be created, then closes the test session again.
     */
    private fun runSelfTest() {
        val audioManager = getSystemService(AudioManager::class.java)
        val testSession = audioManager.generateAudioSessionId()
        if (testSession <= 0) {
            report(false, "Could not allocate a test audio session")
            return
        }
        DebugLog.i(TAG, "Self-test: broadcasting OPEN for test session #$testSession")
        val received = TunerState.broadcastsReceived.value
        sendBroadcast(sessionIntent(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION, testSession))
        scope.launch {
            delay(SELF_TEST_WAIT_MS)
            val gotBroadcast = TunerState.broadcastsReceived.value > received && sessions.contains(testSession)
            val info = TunerState.sessions.value.firstOrNull { it.sessionId == testSession }
            sendBroadcast(sessionIntent(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION, testSession))
            when {
                !gotBroadcast -> report(
                    false,
                    "The OPEN broadcast never reached the receiver. Session broadcasts are not being " +
                        "delivered on this build; try the global output mix below, or see Deck's Android README.",
                )
                info?.attached != true -> report(
                    false,
                    "Broadcast received, but DynamicsProcessing could not be created: ${info?.error}",
                )
                else -> report(
                    true,
                    "Broadcast received and DynamicsProcessing attached " +
                        "(control: ${if (info.hasControl) "yes" else "no — another effect app holds it"}).",
                )
            }
        }
    }

    private fun sessionIntent(action: String, session: Int) = Intent(action)
        .putExtra(AudioEffect.EXTRA_AUDIO_SESSION, session)
        .putExtra(AudioEffect.EXTRA_PACKAGE_NAME, packageName)
        .putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC)

    private fun report(passed: Boolean, details: String) {
        TunerState.selfTest.value = SelfTestResult(System.currentTimeMillis(), passed, details)
        if (passed) DebugLog.i(TAG, "Self-test PASSED: $details") else DebugLog.e(TAG, "Self-test FAILED: $details")
    }

    private fun refreshDiagnostics() {
        val unprocessed = TunerState.mediaPlayers.value > 0 &&
            TunerState.sessions.value.none { it.sessionId != GLOBAL_SESSION }
        val since = TunerState.unprocessedSince.value
        TunerState.unprocessedSince.value = when {
            !unprocessed -> null
            since == null -> System.currentTimeMillis()
            else -> since
        }
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL_ID, "Equalizer", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Shows that Deck's equalizer is running, with Pause and Quit"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun updateNotification() {
        if (!TunerState.serviceRunning.value) return
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
        }
    }

    private fun buildNotification(): Notification {
        val params = lastParams
        val enabled = params?.enabled ?: true
        val sessionCount = TunerState.sessions.value.count { it.attached }
        val device = TunerState.outputDevice.value.name
        val title = if (enabled) "Deck EQ is on" else "Deck EQ is paused"
        val boost = params?.boostDb?.takeIf { it > 0f }?.let { " · Boost +%.1f dB".format(it) }.orEmpty()
        val text = "$device · $sessionCount app${if (sessionCount == 1) "" else "s"}$boost"

        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_eq)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(Notification.Action.Builder(null, if (enabled) "Pause" else "Resume", servicePendingIntent(ACTION_TOGGLE, 1)).build())
            .addAction(Notification.Action.Builder(null, "Quit", servicePendingIntent(ACTION_STOP, 2)).build())
            .build()
    }

    private fun servicePendingIntent(action: String, requestCode: Int) = PendingIntent.getService(
        this, requestCode, Intent(this, TunerService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    companion object {
        private const val TAG = "Service"
        private const val CHANNEL_ID = "eq_status"
        private const val NOTIFICATION_ID = 7
        private const val APPLY_THROTTLE_MS = 40L
        private const val SELF_TEST_WAIT_MS = 1500L

        const val GLOBAL_SESSION = 0
        const val GLOBAL_PACKAGE = "global-output-mix"

        const val ACTION_TOGGLE = "com.nav.deck.action.EQ_TOGGLE"
        const val ACTION_STOP = "com.nav.deck.action.EQ_STOP"
        const val ACTION_SELF_TEST = "com.nav.deck.action.EQ_SELF_TEST"
        const val ACTION_REATTACH = "com.nav.deck.action.EQ_REATTACH"

        /** Safe to call from an Activity or other foreground context. Returns false if the OS refused. */
        fun start(context: Context, action: String? = null): Boolean = try {
            val intent = Intent(context, TunerService::class.java).setAction(action)
            context.startForegroundService(intent)
            true
        } catch (t: Throwable) {
            DebugLog.e(TAG, "startForegroundService refused", t)
            false
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, TunerService::class.java))
        }
    }
}
