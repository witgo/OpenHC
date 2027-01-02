package io.github.gcbond.openhc.vehicle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BydSpeedReplyTest {
    @Test
    fun parsesFloatBitsAfterAZeroExceptionCode() {
        // 42.5 的 IEEE-754 位模式是 0x422A0000。
        assertEquals(42.5, BydSpeedReply.kmh("Result: Parcel(00000000 422a0000 'B*...')") ?: 0.0, 1e-6)
        assertEquals(0.0, BydSpeedReply.kmh("Result: Parcel(00000000 00000000 '........')") ?: -1.0, 1e-9)
        assertEquals(111.1, BydSpeedReply.kmh("Result: Parcel(00000000 42de3333 '...')") ?: 0.0, 1e-3)
    }

    @Test
    fun rejectsNonZeroExceptionInvalidBitsAndBadOutput() {
        assertNull(BydSpeedReply.kmh("Result: Parcel(00000001 422a0000 '...')"))
        assertNull(BydSpeedReply.kmh("Result: Parcel(00000000 7fc00000 '...')"), "NaN")
        assertNull(BydSpeedReply.kmh("Result: Parcel(00000000 43c80000 '...')"), "400 km/h")
        assertNull(BydSpeedReply.kmh("Result: Parcel(00000000 c2fa0000 '...')"), "负数")
        assertNull(BydSpeedReply.kmh("nothing"))
        assertNull(BydSpeedReply.kmh(null))
    }
}
