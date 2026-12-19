package com.nav.deck.tuner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TunerLogicTest {
    @Test fun cutoffsAscendAndBracketCentres() {
        for (i in 0 until EqBands.COUNT) {
            assertTrue(EqBands.CUTOFFS[i] > EqBands.CENTERS[i])
            if (i > 0) assertTrue(EqBands.CUTOFFS[i - 1] < EqBands.CENTERS[i])
        }
        assertEquals(20_000f, EqBands.CUTOFFS.last())
    }

    @Test fun presetsAreInRange() {
        BuiltInPresets.ALL.forEach { p -> p.bandsDb.forEach { assertTrue(it in EqBands.MIN_DB..EqBands.MAX_DB) } }
    }

    @Test fun studioBudsPresetCutsBassAndLiftsTreble() {
        val b = BuiltInPresets.STUDIO_BUDS.bandsDb
        assertTrue(b[1] < 0 && b[2] < 0) // 62, 125 Hz
        assertTrue(b[7] > 0 && b[8] > 0) // 4k, 8k
    }

    @Test fun speakerDefaultsToFlatWithNoBoost() {
        val p = TunerSettings().paramsFor(OutputDevice.SPEAKER)
        assertEquals(EqBands.FLAT, p.bandsDb)
        assertEquals(0f, p.inputGainDb)
    }

    @Test fun profilesAreRememberedPerDevice() {
        val buds = OutputDevice("bt:Beats Studio Buds|XX:AB", "Beats Studio Buds", OutputDevice.Kind.BLUETOOTH)
        var s = TunerSettings()
        assertEquals(BuiltInPresets.FINETUNE.id, s.profileFor(buds).presetId)
        assertEquals(listOf(6f, 8.54f, 5f, -1f, 0f, 0f, 0f, 0f, 0f, 0f), s.paramsFor(buds).bandsDb)
        s = s.withProfile(buds, s.profileFor(buds).copy(boostDb = 5f))
        assertEquals(5f, s.paramsFor(buds).boostDb)
        assertEquals(0f, s.paramsFor(OutputDevice.SPEAKER).boostDb)
    }

    @Test fun settingsSurviveSavingAndLoading() {
        val buds = OutputDevice("bt:Beats Studio Buds|XX:AB", "Beats Studio Buds", OutputDevice.Kind.BLUETOOTH)
        val s = TunerSettings().let { it.withProfile(buds, it.profileFor(buds).copy(boostDb = 4f)) }
        assertEquals(s.profiles, SettingsCodec.decodeProfiles(SettingsCodec.encodeProfiles(s.profiles)))
        val mine = Preset("user:1", "Mine", List(EqBands.COUNT) { 1f }, -2f, builtIn = false)
        assertEquals(listOf(mine), SettingsCodec.decodePresets(SettingsCodec.encodePresets(listOf(mine))))
        assertEquals(emptyMap<String, DeviceProfile>(), SettingsCodec.decodeProfiles("not json"))
        assertEquals(false, TunerSettings().enabled) // Deck never starts the equalizer until you turn it on
    }

    @Test fun handEditedFlatCurveReadsFlat() {
        val s = TunerSettings()
        val edited = s.profileFor(OutputDevice.SPEAKER).copy(presetId = null, bandsDb = List(EqBands.COUNT) { -0f }, preampDb = 0f)
        assertEquals("Flat", s.presetFor(edited)?.name)
        assertEquals(null, s.presetFor(edited.copy(preampDb = 2f)))
    }
}
