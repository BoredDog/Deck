package com.nav.deck.tuner


/** Per-output-device EQ + boost. [presetId] is null once the user has hand-edited the curve. */
data class DeviceProfile(
    val deviceKey: String,
    val deviceName: String,
    val presetId: String?,
    val bandsDb: List<Float>,
    val preampDb: Float,
    val boostDb: Float,
) {
    fun withPreset(preset: Preset) = copy(presetId = preset.id, bandsDb = preset.bandsDb, preampDb = preset.preampDb)

    companion object {
        /** Speaker and unknown devices start Flat with no boost; Studio Buds get the FineTune curve. */
        fun defaultFor(device: OutputDevice): DeviceProfile {
            val preset = if (device.kind == OutputDevice.Kind.BLUETOOTH && device.name.contains("Studio Buds", ignoreCase = true)) {
                BuiltInPresets.FINETUNE
            } else {
                BuiltInPresets.FLAT
            }
            return DeviceProfile(device.key, device.name, null, EqBands.FLAT, 0f, 0f).withPreset(preset)
        }
    }
}

data class TunerSettings(
    // Off until you turn it on in Deck, so opening Deck never starts the equalizer by surprise.
    val enabled: Boolean = false,
    val userPresets: List<Preset> = emptyList(),
    val profiles: Map<String, DeviceProfile> = emptyMap(),
    /** Experimental fallback: attach to session 0 (the global output mix). Rarely works on Android 10+. */
    val globalMode: Boolean = false,
) {
    val allPresets: List<Preset> get() = BuiltInPresets.ALL + userPresets

    fun presetById(id: String?): Preset? = id?.let { wanted -> allPresets.firstOrNull { it.id == wanted } }

    /** The profile's preset, or the one its hand-edited curve now equals (all zeros reads "Flat", not "Custom"). */
    fun presetFor(p: DeviceProfile): Preset? = presetById(p.presetId) ?: allPresets.firstOrNull { pr ->
        kotlin.math.abs(pr.preampDb - p.preampDb) < 0.05f && pr.bandsDb.zip(p.bandsDb).all { (a, b) -> kotlin.math.abs(a - b) < 0.05f }
    }

    fun profileFor(device: OutputDevice): DeviceProfile =
        profiles[device.key]?.copy(deviceName = device.name) ?: DeviceProfile.defaultFor(device)

    fun withProfile(device: OutputDevice, profile: DeviceProfile) =
        copy(profiles = profiles + (device.key to profile.copy(deviceKey = device.key, deviceName = device.name)))

    fun paramsFor(device: OutputDevice): DspParams {
        val p = profileFor(device)
        return DspParams(enabled = enabled, bandsDb = p.bandsDb, preampDb = p.preampDb, boostDb = p.boostDb)
    }
}
