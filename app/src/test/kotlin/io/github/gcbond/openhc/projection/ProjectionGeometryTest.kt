package io.github.gcbond.openhc.projection

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 哪些投屏区域变化需要让手机重新按新画布排版：方向、分屏改变宽高比要重连；
 * 同比例只改变分辨率、取整或系统栏几像素的差别仍由本地缩放处理。
 */
class ProjectionGeometryTest {

    @Test
    fun sameAspectAtAnotherResolutionDoesNotNeedRestart() {
        assertFalse(ProjectionGeometry.aspectChanged(1920, 1080, 1920, 1080))
        assertFalse(ProjectionGeometry.aspectChanged(1920, 1080, 1280, 720))
        assertFalse(ProjectionGeometry.aspectChanged(960, 540, 1920, 1080))
    }

    @Test
    fun rotationAndSplitScreenNeedRestart() {
        assertTrue(ProjectionGeometry.aspectChanged(1080, 2400, 2400, 1080))
        assertTrue(ProjectionGeometry.aspectChanged(1920, 1080, 960, 1080))
        assertTrue(ProjectionGeometry.aspectChanged(1274, 1080, 1080, 2400))
    }

    @Test
    fun smallSystemBarOrRoundingChangeDoesNotNeedRestart() {
        assertFalse(ProjectionGeometry.aspectChanged(1920, 1030, 1920, 1080), "4.6% 的差别不值得断开重连")
        assertFalse(ProjectionGeometry.aspectChanged(1079, 2399, 1080, 2400))
    }

    @Test
    fun invalidMeasurementsAreIgnored() {
        assertFalse(ProjectionGeometry.aspectChanged(0, 1080, 1920, 1080))
        assertFalse(ProjectionGeometry.aspectChanged(1920, 0, 1920, 1080))
        assertFalse(ProjectionGeometry.aspectChanged(1920, 1080, 0, 1080))
        assertFalse(ProjectionGeometry.aspectChanged(1920, 1080, 1920, -1))
    }
}
