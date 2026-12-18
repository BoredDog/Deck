package com.nav.deck.tuner

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

/** Process-wide singletons shared by the activity, foreground service and tile. Deck has no Application class, so it starts on first use. */
object AppGraph {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile private var repo: SettingsRepository? = null

    fun settings(context: Context): SettingsRepository =
        repo ?: synchronized(this) { repo ?: SettingsRepository(context.applicationContext, scope).also { repo = it } }
}

/**
 * In-memory settings shared by the UI, service and tile, saved to private SharedPreferences with a
 * short debounce so dragging a slider doesn't write on every frame.
 */
class SettingsRepository(context: Context, scope: CoroutineScope) {
    private val prefs = context.getSharedPreferences("sound", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(load())
    val state: StateFlow<TunerSettings> = _state

    init {
        @OptIn(FlowPreview::class)
        scope.launch { _state.drop(1).debounce(PERSIST_DEBOUNCE_MS).collect { save(it) } }
    }

    fun update(transform: (TunerSettings) -> TunerSettings) = _state.update(transform)

    // Deck asks once, in context, before the first notification permission prompt.
    var askedNotifications: Boolean
        get() = prefs.getBoolean(KEY_ASKED_NOTIFY, false)
        set(v) { prefs.edit().putBoolean(KEY_ASKED_NOTIFY, v).apply() }

    private fun load(): TunerSettings = try {
        TunerSettings(
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            userPresets = SettingsCodec.decodePresets(prefs.getString(KEY_PRESETS, null)),
            profiles = SettingsCodec.decodeProfiles(prefs.getString(KEY_PROFILES, null)),
            globalMode = prefs.getBoolean(KEY_GLOBAL, false),
        )
    } catch (t: Throwable) {
        DebugLog.e(TAG, "Settings could not be read; using defaults", t)
        TunerSettings()
    }

    private fun save(s: TunerSettings) {
        try {
            prefs.edit()
                .putBoolean(KEY_ENABLED, s.enabled)
                .putBoolean(KEY_GLOBAL, s.globalMode)
                .putString(KEY_PRESETS, SettingsCodec.encodePresets(s.userPresets))
                .putString(KEY_PROFILES, SettingsCodec.encodeProfiles(s.profiles))
                .apply()
        } catch (t: Throwable) {
            DebugLog.e(TAG, "Saving settings failed", t)
        }
    }

    // What the screen can change; from Tuner's MainViewModel. Edits go to the current output's profile.

    fun setEnabled(enabled: Boolean) = update { it.copy(enabled = enabled) }

    fun setBand(band: Int, db: Float) = updateProfile {
        it.copy(presetId = null, bandsDb = it.bandsDb.toMutableList().also { l -> l[band] = EqBands.clampBand(db) })
    }

    fun setPreamp(db: Float) = updateProfile { it.copy(presetId = null, preampDb = EqBands.clampPreamp(db)) }

    fun setBoost(db: Float) = updateProfile { it.copy(boostDb = EqBands.clampBoost(db)) }

    fun selectPreset(preset: Preset) = updateProfile { it.withPreset(preset) }

    fun savePreset(name: String) {
        val device = TunerState.outputDevice.value
        update { s ->
            val current = s.profileFor(device)
            val preset = Preset("user:${UUID.randomUUID()}", name.trim(), current.bandsDb, current.preampDb, builtIn = false)
            s.copy(userPresets = s.userPresets + preset).withProfile(device, current.copy(presetId = preset.id))
        }
    }

    fun deletePreset(preset: Preset) {
        if (preset.builtIn) return
        update { s ->
            s.copy(
                userPresets = s.userPresets.filterNot { it.id == preset.id },
                // Devices using it keep their curve; they just become "Custom".
                profiles = s.profiles.mapValues { (_, p) -> if (p.presetId == preset.id) p.copy(presetId = null) else p },
            )
        }
    }

    fun forgetProfile(key: String) = update { it.copy(profiles = it.profiles - key) }

    private fun updateProfile(transform: (DeviceProfile) -> DeviceProfile) {
        val device = TunerState.outputDevice.value
        update { s -> s.withProfile(device, transform(s.profileFor(device))) }
    }

    private companion object {
        const val TAG = "Settings"
        const val PERSIST_DEBOUNCE_MS = 300L
        const val KEY_ENABLED = "enabled"
        const val KEY_GLOBAL = "global_mode"
        const val KEY_PRESETS = "user_presets"
        const val KEY_PROFILES = "device_profiles"
        const val KEY_ASKED_NOTIFY = "asked_notifications"
    }
}
