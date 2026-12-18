package com.nav.deck.tuner

import android.app.PendingIntent
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.nav.deck.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** Quick Settings tile that toggles the effect on/off (and starts the service if needed). */
class TunerTileService : TileService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var listening: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        listening?.cancel()
        listening = scope.launch {
            combine(AppGraph.settings(this@TunerTileService).state, TunerState.serviceRunning) { s, running -> s.enabled && running }
                .collect { active -> render(active) }
        }
    }

    override fun onStopListening() {
        listening?.cancel()
        listening = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val settings = AppGraph.settings(this)
        val running = TunerState.serviceRunning.value
        val enabled = settings.state.value.enabled
        if (running && enabled) {
            settings.update { it.copy(enabled = false) }
            return
        }
        settings.update { it.copy(enabled = true) }
        if (!running && !TunerService.start(this)) {
            // Background FGS start refused: open the app, which starts the service from the foreground.
            DebugLog.w(TAG, "Tile could not start the service directly; opening the app")
            openApp()
        }
    }

    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
    }

    private fun render(active: Boolean) {
        val tile = qsTile ?: return
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = if (active) "On" else "Off"
        tile.updateTile()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "Tile"
    }
}
