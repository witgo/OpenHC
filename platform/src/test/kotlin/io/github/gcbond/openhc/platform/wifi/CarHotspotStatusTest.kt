package io.github.gcbond.openhc.platform.wifi

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CarHotspotStatusTest {
    @Test
    fun stateCodesAreReadTheWayAndroidReportsThem() {
        assertEquals(true, CarHotspotStatus.stateEnabled(13))
        for (code in listOf(10, 11, 12, 14)) {
            assertEquals(false, CarHotspotStatus.stateEnabled(code), "state $code")
        }
        assertNull(CarHotspotStatus.stateEnabled(9))
        assertNull(CarHotspotStatus.stateEnabled(15))
        assertNull(CarHotspotStatus.stateEnabled(null))
    }

    @Test
    fun hiddenStateWinsThenBooleanThenSticky() {
        assertEquals(
            true,
            CarHotspotStatus.read(
                state = { 13 },
                enabled = { false },
                stickyMode = null,
                stickyState = 11,
            ),
        )
        assertEquals(
            true,
            CarHotspotStatus.read(
                state = { throw RuntimeException("hidden") },
                enabled = { true },
                stickyMode = null,
                stickyState = 11,
            ),
        )
        assertEquals(
            true,
            CarHotspotStatus.read(
                state = { null },
                enabled = { null },
                stickyMode = 1,
                stickyState = 13,
            ),
        )
        assertEquals(
            false,
            CarHotspotStatus.read(
                state = { null },
                enabled = { null },
                stickyMode = null,
                stickyState = 11,
            ),
        )
    }

    @Test
    fun unknownIsNeverMistakenForOffOrOn() {
        assertNull(
            CarHotspotStatus.read(
                state = { null },
                enabled = { null },
                stickyMode = null,
                stickyState = null,
            ),
        )
        // 隐藏接口给了不认识的值只算“没答”，仍按顺序退到 sticky 广播。
        assertEquals(
            true,
            CarHotspotStatus.read(
                state = { 99 },
                enabled = { null },
                stickyMode = null,
                stickyState = 13,
            ),
        )
        assertNull(
            CarHotspotStatus.read(
                state = { 99 },
                enabled = { null },
                stickyMode = null,
                stickyState = 99,
            ),
        )
        // sticky 广播明确说不是普通 AP 模式时，它的状态不能代表车机热点。
        assertNull(
            CarHotspotStatus.read(
                state = { null },
                enabled = { null },
                stickyMode = 2,
                stickyState = 13,
            ),
        )
    }
}
