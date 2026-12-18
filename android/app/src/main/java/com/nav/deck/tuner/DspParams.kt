package com.nav.deck.tuner

/** Everything the DSP chain needs. Input gain = preamp + boost; the limiter is always last. */
data class DspParams(
    val enabled: Boolean,
    val bandsDb: List<Float>,
    val preampDb: Float,
    val boostDb: Float,
) {
    val inputGainDb: Float get() = preampDb + boostDb

    companion object {
        val FLAT = DspParams(enabled = true, bandsDb = EqBands.FLAT, preampDb = 0f, boostDb = 0f)
    }
}
