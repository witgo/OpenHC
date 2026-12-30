package io.github.gcbond.openhc.core.dmsdp.audio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * PCM 字节序判断器：逐包累计两种字节序的平均绝对差，攒够样本（4096 个差）后下结论。
 * 双声道下每 4096 字节一包有 2048 个采样、2046 个差，三包才过阈值。
 */
class ByteOrderDetectorTest {

    private fun sinePacket(frames: Int = 1024, bigEndian: Boolean = false): ByteArray =
        AudioSynthetic.pcm(0, frames = frames, bigEndian = bigEndian)

    @Test
    fun `全零静音攒够样本阈值后判为小端并停止判断`() {
        val detector = ByteOrderDetector(channels = 2)
        val silence = ByteArray(4096)

        assertFalse(detector.offer(silence, 0, silence.size), "第一包累计 2046 个差，还不够")
        assertEquals(PcmByteOrder.UNDECIDED, detector.order)
        assertFalse(detector.offer(silence, 0, silence.size), "第二包累计 4092 个差，还差 4 个")
        assertEquals(PcmByteOrder.UNDECIDED, detector.order)

        assertTrue(detector.offer(silence, 0, silence.size), "第三包后达到阈值，直接判为小端")
        assertEquals(PcmByteOrder.LITTLE_ENDIAN, detector.order)
        assertFalse(detector.offer(silence, 0, silence.size), "下过结论后不再判断")
        assertEquals(PcmByteOrder.LITTLE_ENDIAN, detector.order)
    }

    @Test
    fun `恒定非零样本凑够阈值同样判为小端`() {
        // 每个采样都是 0x1234（小端字节 34 12），两种字节序下样本都恒定，差值为 0。
        val constant = ByteArray(8196) { if (it % 2 == 0) 0x34.toByte() else 0x12.toByte() }
        val detector = ByteOrderDetector(channels = 2)

        assertTrue(detector.offer(constant, 0, constant.size), "这一包有 4096 个差，刚够阈值")
        assertEquals(PcmByteOrder.LITTLE_ENDIAN, detector.order)
        assertFalse(detector.offer(constant, 0, constant.size), "下结论后再次 offer 返回 false")
        assertEquals(PcmByteOrder.LITTLE_ENDIAN, detector.order)
    }

    @Test
    fun `样本不足时不下结论`() {
        val detector = ByteOrderDetector(channels = 2)

        // 太短：连 PcmProbe 的最小差数都不够，不计入累计。
        assertFalse(detector.offer(ByteArray(100), 0, 100))
        assertEquals(PcmByteOrder.UNDECIDED, detector.order)

        val packet = sinePacket()
        assertFalse(detector.offer(packet, 0, packet.size), "2046 个差")
        assertFalse(detector.offer(packet, 0, packet.size), "累计 4092 个差，仍不足 4096")
        assertEquals(PcmByteOrder.UNDECIDED, detector.order)

        assertTrue(detector.offer(packet, 0, packet.size), "第三包累计 6138 个差，下结论")
        assertEquals(PcmByteOrder.LITTLE_ENDIAN, detector.order)
    }

    @Test
    fun `正常小端和大端 PCM 判定回归`() {
        for (bigEndian in listOf(false, true)) {
            // 2050 帧 = 8200 字节，4098 个差，一包就够阈值。
            val packet = sinePacket(frames = 2050, bigEndian = bigEndian)
            val detector = ByteOrderDetector(channels = 2)
            val expected = if (bigEndian) PcmByteOrder.BIG_ENDIAN else PcmByteOrder.LITTLE_ENDIAN

            assertTrue(detector.offer(packet, 0, packet.size), "bigEndian=$bigEndian 应一次下结论")
            assertEquals(expected, detector.order, "bigEndian=$bigEndian")
            assertFalse(detector.offer(packet, 0, packet.size), "下结论后 offer 返回 false")
            assertEquals(expected, detector.order, "结论不再改变")
        }
    }

    @Test
    fun `按偏移读取时只统计给定区间`() {
        val detector = ByteOrderDetector(channels = 2)
        val prefix = byteArrayOf(0x7F, 0x7F, 0x01, 0x02)
        val big = sinePacket(frames = 2050, bigEndian = true)
        val data = prefix + big

        assertTrue(detector.offer(data, prefix.size, big.size))
        assertEquals(PcmByteOrder.BIG_ENDIAN, detector.order)
    }
}
