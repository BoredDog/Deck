package com.nav.deck.tuner


/** Band order: 31, 62, 125, 250, 500, 1k, 2k, 4k, 8k, 16k Hz. */
data class Preset(
    val id: String,
    val name: String,
    val bandsDb: List<Float>,
    val preampDb: Float,
    val builtIn: Boolean,
) {
    init {
        require(bandsDb.size == EqBands.COUNT) { "Preset $name must have ${EqBands.COUNT} bands" }
    }
}

object BuiltInPresets {
    private fun preset(id: String, name: String, preamp: Float, vararg bands: Float) =
        Preset("builtin:$id", name, bands.toList(), preamp, builtIn = true)

    val FLAT = preset("flat", "Flat", 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)
    val BASS_BOOST = preset("bass", "Bass Boost", -3f, 6f, 5f, 4f, 2f, 0f, 0f, 0f, 0f, 0f, 0f)
    val VOCAL = preset("vocal", "Vocal", -1f, -2f, -2f, -1f, 0f, 2f, 3f, 3f, 2f, 0f, -1f)
    val TREBLE = preset("treble", "Treble", -2f, 0f, 0f, 0f, 0f, 0f, 1f, 2f, 4f, 5f, 5f)
    val LOUDNESS = preset("loudness", "Loudness", -2f, 5f, 4f, 2f, 0f, -1f, -1f, 0f, 2f, 4f, 4f)

    /**
     * Beats Studio Buds are bass-heavy: pull 60–150 Hz down a few dB and lift 4–8 kHz slightly for
     * clarity. The net cut also frees headroom, so pair it with the Boost slider.
     */
    val STUDIO_BUDS = preset("studio_buds", "Beats Studio Buds", 0f, -1f, -3f, -2.5f, -1f, 0f, 0f, 0.5f, 2f, 2f, 0.5f)

    /**
     * The Spotify EQ from FineTune on the Mac (~/Library/Application Support/FineTune/settings.json,
     * appEQSettings["com.spotify.client"]). FineTune bands are 32/64/125/…/16k Hz, matching ours.
     * No preamp: FineTune applies app EQs without one, and our limiter catches the peaks.
     */
    val FINETUNE = preset("finetune_spotify", "My FineTune", 0f, 6f, 8.54f, 5f, -1f, 0f, 0f, 0f, 0f, 0f, 0f)

    val ALL = listOf(FLAT, FINETUNE, BASS_BOOST, VOCAL, TREBLE, LOUDNESS, STUDIO_BUDS)
}
