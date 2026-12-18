package com.nav.deck.tuner

import android.media.audiofx.DynamicsProcessing

/**
 * Builds the chain: input gain (preamp + boost) -> 10-band pre-EQ -> limiter.
 * MBC and post-EQ are declared but unused.
 */
object DspFactory {
    /** Highest priority so we win control of the session over other effect apps. */
    const val PRIORITY = Int.MAX_VALUE
    private const val CHANNELS = 2
    private const val FRAME_MS = 10f

    // Brick-wall-ish limiter just under 0 dBFS so boosted audio never clips.
    private const val LIMITER_ATTACK_MS = 1f
    private const val LIMITER_RELEASE_MS = 60f
    private const val LIMITER_RATIO = 10f
    private const val LIMITER_THRESHOLD_DB = -1f

    fun config(p: DspParams): DynamicsProcessing.Config =
        DynamicsProcessing.Config.Builder(
            DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
            CHANNELS,
            /* preEqInUse = */ true, EqBands.COUNT,
            /* mbcInUse = */ false, 1,
            /* postEqInUse = */ false, 1,
            /* limiterInUse = */ true,
        )
            .setPreferredFrameDuration(FRAME_MS)
            .setPreEqAllChannelsTo(eq(p.bandsDb))
            .setLimiterAllChannelsTo(limiter())
            .setInputGainAllChannelsTo(p.inputGainDb)
            .build()

    fun eq(bandsDb: List<Float>): DynamicsProcessing.Eq {
        val eq = DynamicsProcessing.Eq(true, true, EqBands.COUNT)
        for (i in 0 until EqBands.COUNT) {
            val gain = EqBands.clampBand(bandsDb.getOrElse(i) { 0f })
            eq.setBand(i, DynamicsProcessing.EqBand(true, EqBands.CUTOFFS[i], gain))
        }
        return eq
    }

    fun limiter() = DynamicsProcessing.Limiter(
        /* inUse = */ true,
        /* enabled = */ true,
        /* linkGroup = */ 0,
        LIMITER_ATTACK_MS,
        LIMITER_RELEASE_MS,
        LIMITER_RATIO,
        LIMITER_THRESHOLD_DB,
        /* postGain = */ 0f,
    )

    fun create(sessionId: Int, p: DspParams): DynamicsProcessing {
        val dp = DynamicsProcessing(PRIORITY, sessionId, config(p))
        try {
            dp.setEnabled(p.enabled)
        } catch (t: Throwable) {
            dp.release()
            throw t
        }
        return dp
    }

    /** Push new parameters to a live instance; only touches the stages that changed. */
    fun update(dp: DynamicsProcessing, old: DspParams?, new: DspParams) {
        if (old == null || old.bandsDb != new.bandsDb) dp.setPreEqAllChannelsTo(eq(new.bandsDb))
        if (old == null || old.inputGainDb != new.inputGainDb) dp.setInputGainAllChannelsTo(new.inputGainDb)
        if (old == null || old.enabled != new.enabled) dp.setEnabled(new.enabled)
    }
}
