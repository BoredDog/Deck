package com.nav.deck.tuner

import kotlin.math.sqrt

/** The fixed 10-band layout used by the graphic EQ and by DynamicsProcessing's pre-EQ stage. */
object EqBands {
    const val COUNT = 10
    const val MIN_DB = -12f
    const val MAX_DB = 12f
    const val PREAMP_MIN_DB = -12f
    const val PREAMP_MAX_DB = 6f
    const val BOOST_MAX_DB = 10f
    const val BOOST_WARNING_DB = 6f

    val CENTERS = floatArrayOf(31f, 62f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f)
    val LABELS = listOf("32", "64", "125", "250", "500", "1k", "2k", "4k", "8k", "16k")

    /**
     * DynamicsProcessing EQ bands are defined by their *upper* cutoff frequency: band i covers
     * (cutoff[i-1], cutoff[i]]. Put each edge at the geometric midpoint between neighbouring
     * centres so every slider owns the octave around its label; the top band runs to 20 kHz.
     */
    val CUTOFFS = FloatArray(COUNT) { i ->
        if (i == COUNT - 1) 20_000f else sqrt(CENTERS[i] * CENTERS[i + 1])
    }

    val FLAT: List<Float> = List(COUNT) { 0f }

    fun clampBand(db: Float) = db.coerceIn(MIN_DB, MAX_DB)
    fun clampPreamp(db: Float) = db.coerceIn(PREAMP_MIN_DB, PREAMP_MAX_DB)
    fun clampBoost(db: Float) = db.coerceIn(0f, BOOST_MAX_DB)
}
