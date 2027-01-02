package io.github.gcbond.openhc.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SpeedVolumeSettingsTest {
    @Test
    fun defaultsAreOffAndSafeForCalls() {
        val defaults = SpeedVolumeSettings()
        assertFalse(defaults.enabled)
        assertEquals(SpeedVolumeSource.AUTO, defaults.source)
        assertEquals(30, defaults.startKmh)
        assertEquals(100, defaults.fullKmh)
        assertEquals(10, defaults.maxGainDb)
        assertTrue(defaults.navigationGain)
        assertFalse(defaults.callGain, "通话默认不跟随，确认没有啸叫再开")
    }

    @Test
    fun curveUsesTheConfiguredBounds() {
        val curve = SpeedVolumeSettings().curve()
        assertEquals(0.0, curve.gainDb(30.0), 1e-9)
        assertEquals(5.0, curve.gainDb(65.0), 1e-9)
        assertEquals(10.0, curve.gainDb(100.0), 1e-9)
    }

    @Test
    fun fullSpeedIsAlwaysAboveStartSpeed() {
        val curve = SpeedVolumeSettings(startKmh = 90, fullKmh = 50, maxGainDb = 50).curve()
        assertEquals(90.0, curve.startKmh, 1e-9)
        assertEquals(91.0, curve.fullKmh, 1e-9)
        assertEquals(18.0, curve.maxGainDb, 1e-9)
    }
}
