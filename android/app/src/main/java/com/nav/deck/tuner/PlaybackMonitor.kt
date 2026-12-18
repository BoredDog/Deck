package com.nav.deck.tuner

import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.Looper

/**
 * Counts media players registered system-wide. Used only as a diagnostic: if media players exist
 * but no app has broadcast an audio session, the playing app probably doesn't support effects
 * (or session broadcasts aren't reaching us).
 */
class PlaybackMonitor(
    private val audioManager: AudioManager,
    private val onChanged: (mediaPlayers: Int) -> Unit,
) {
    private val callback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) = update(configs)
    }

    fun start() {
        try {
            audioManager.registerAudioPlaybackCallback(callback, Handler(Looper.getMainLooper()))
            update(audioManager.activePlaybackConfigurations)
        } catch (t: Throwable) {
            DebugLog.w(TAG, "Playback monitoring unavailable", t)
        }
    }

    fun stop() = runCatching { audioManager.unregisterAudioPlaybackCallback(callback) }

    private fun update(configs: List<AudioPlaybackConfiguration>) {
        val count = configs.count {
            when (it.audioAttributes.usage) {
                AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME, AudioAttributes.USAGE_UNKNOWN -> true
                else -> false
            }
        }
        onChanged(count)
    }

    private companion object {
        const val TAG = "Playback"
    }
}
