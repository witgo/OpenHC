package io.github.gcbond.openhc.platform.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.math.pow

class SpeedGainCurveTest {
    private val curve = SpeedGainCurve(startKmh = 30.0, fullKmh = 100.0, maxGainDb = 10.0)

    @Test
    fun belowTheStartNothingIsAdded() {
        assertEquals(0.0, curve.gainDb(0.0), 1e-9)
        assertEquals(0.0, curve.gainDb(29.9), 1e-9)
        assertEquals(0.0, curve.gainDb(30.0), 1e-9)
    }

    @Test
    fun middleIsLinearAndTopIsCapped() {
        assertEquals(5.0, curve.gainDb(65.0), 1e-9)
        assertEquals(10.0, curve.gainDb(100.0), 1e-9)
        assertEquals(10.0, curve.gainDb(180.0), 1e-9)
        assertEquals(curve.linear(65.0), 10.0.pow(0.25), 1e-9)
    }

    @Test
    fun invalidSpeedsCountAsStopped() {
        assertEquals(0.0, curve.gainDb(Double.NaN), 1e-9)
        assertEquals(0.0, curve.gainDb(-5.0), 1e-9)
        assertEquals(0.0, curve.gainDb(Double.POSITIVE_INFINITY), 1e-9)
    }

    @Test
    fun theSmootherSnapsOnceThenMovesAtMostAtTheConfiguredRate() {
        val smoother = SpeedGainSmoother(maxDbPerSecond = 1.5)
        assertEquals(10.0, smoother.next(10.0, 1_000), 1e-9)
        assertEquals(10.0, smoother.next(10.0, 1_000), 1e-9)
        assertEquals(8.5, smoother.next(0.0, 1_000), 1e-9)
        assertEquals(7.0, smoother.next(0.0, 1_000), 1e-9)
        smoother.reset()
        assertEquals(0.0, smoother.next(0.0, 1_000), 1e-9)
    }

    @Test
    fun invalidGainTargetsAreTreatedAsZero() {
        val smoother = SpeedGainSmoother()
        assertEquals(0.0, smoother.next(Double.NaN, 1_000), 1e-9)
        assertEquals(0.0, smoother.next(Double.POSITIVE_INFINITY, 1_000), 1e-9)
    }
}

class SpeedEstimatorTest {
    private val estimator = SpeedEstimator(
        staleAfterMillis = 8_000,
        holdAfterStaleMillis = 45_000,
        decayKmhPerSecond = 4.0,
    )

    @Test
    fun withoutAFixSpeedIsZero() {
        assertEquals(0.0, estimator.speedKmh(100_000), 1e-9)
    }

    @Test
    fun aFreshFixIsUsedAsIs() {
        estimator.onFix(80.0, 0)
        assertEquals(80.0, estimator.speedKmh(5_000), 1e-9)
        assertTrue(estimator.isFresh(5_000))
    }

    @Test
    fun aTunnelHoldsThenDecays() {
        estimator.onFix(80.0, 0)
        assertEquals(80.0, estimator.speedKmh(53_000), 1e-9)
        assertTrue(estimator.isHeld(20_000))
        assertEquals(40.0, estimator.speedKmh(63_000), 1e-9)
        assertEquals(0.0, estimator.speedKmh(200_000), 1e-9)
        assertFalse(estimator.isFresh(100_000))
        assertFalse(estimator.isHeld(100_000))
    }

    @Test
    fun aNullFixDoesNotResetTheEstimate() {
        estimator.onFix(90.0, 0)
        estimator.onFix(null, 1_000)
        assertEquals(90.0, estimator.speedKmh(2_000), 1e-9)
    }

    @Test
    fun outOfRangeFixesAreClamped() {
        estimator.onFix(400.0, 0)
        assertEquals(300.0, estimator.speedKmh(100), 1e-9)
        estimator.reset()
        estimator.onFix(-1.0, 0)
        assertEquals(0.0, estimator.speedKmh(100), 1e-9)
    }

    @Test
    fun aNewSessionForgetsThePreviousDrive() {
        estimator.onFix(120.0, 0)
        estimator.reset()
        assertEquals(0.0, estimator.speedKmh(1_000), 1e-9)
    }
}
