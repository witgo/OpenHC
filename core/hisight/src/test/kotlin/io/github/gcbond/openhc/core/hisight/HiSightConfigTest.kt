package io.github.gcbond.openhc.core.hisight

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class HiSightConfigTest {

    private fun config(
        videoMaxPacketBytes: Long = 10L * 1024 * 1024,
        videoMaxPesBytes: Long = videoMaxPacketBytes,
    ) = HiSightConfig(
        640, 480, 640, 480, 30, 160,
        videoMaxPacketBytes = videoMaxPacketBytes,
        videoMaxPesBytes = videoMaxPesBytes,
    )

    @Test
    fun videoLimitsDefaultTo10MiBAndPesDefaultsToPacketLimit() {
        val defaults = config()
        assertEquals(10L * 1024 * 1024, defaults.videoMaxPacketBytes)
        assertEquals(10L * 1024 * 1024, defaults.videoMaxPesBytes)

        val custom = config(videoMaxPacketBytes = 1024, videoMaxPesBytes = 4096)
        assertEquals(1024L, custom.videoMaxPacketBytes)
        assertEquals(4096L, custom.videoMaxPesBytes)

        val pesFollowsPacket = HiSightConfig(
            640, 480, 640, 480, 30, 160,
            videoMaxPacketBytes = 2048,
        )
        assertEquals(2048L, pesFollowsPacket.videoMaxPesBytes)
    }

    @Test
    fun videoLimitsAcceptInclusiveRangeBoundaries() {
        val minimum = config(videoMaxPacketBytes = 12, videoMaxPesBytes = 12)
        assertEquals(12L, minimum.videoMaxPacketBytes)
        assertEquals(12L, minimum.videoMaxPesBytes)
        val maximum = config(videoMaxPacketBytes = Int.MAX_VALUE.toLong(), videoMaxPesBytes = Int.MAX_VALUE.toLong())
        assertEquals(Int.MAX_VALUE.toLong(), maximum.videoMaxPacketBytes)
        assertEquals(Int.MAX_VALUE.toLong(), maximum.videoMaxPesBytes)
    }

    @Test
    fun videoLimitsRejectOutOfRangeAndPesBelowPacket() {
        for (packet in listOf(11L, 0L, -1L, Int.MAX_VALUE.toLong() + 1)) {
            assertFailsWith<IllegalArgumentException>("packet=$packet") {
                config(videoMaxPacketBytes = packet)
            }
        }
        assertFailsWith<IllegalArgumentException> {
            config(videoMaxPacketBytes = 1024, videoMaxPesBytes = 1023)
        }
        assertFailsWith<IllegalArgumentException> {
            config(videoMaxPacketBytes = 1024, videoMaxPesBytes = Int.MAX_VALUE.toLong() + 1)
        }
    }
}
