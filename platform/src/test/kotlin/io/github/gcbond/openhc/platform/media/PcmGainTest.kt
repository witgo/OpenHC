package io.github.gcbond.openhc.platform.media

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 增益：分贝换算、按 16 位小端采样放大、超过拐点软限幅，以及它只作用于导航那一路。 */
class PcmGainTest {

    private fun pcm(vararg samples: Int): ByteArray {
        val out = ByteArray(samples.size * 2)
        for ((i, sample) in samples.withIndex()) {
            out[i * 2] = (sample and 0xFF).toByte()
            out[i * 2 + 1] = ((sample shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun sampleAt(bytes: ByteArray, index: Int): Int =
        ((bytes[index * 2 + 1].toInt() shl 8) or (bytes[index * 2].toInt() and 0xFF)).toShort().toInt()

    @Test
    fun decibelsBecomeLinearFactors() {
        assertEquals(1f, PcmGain.linear(0))
        assertEquals(1.9953f, PcmGain.linear(6), 0.001f, "6dB 约 2 倍")
        assertEquals(3.9811f, PcmGain.linear(12), 0.001f, "12dB 约 4 倍")
        assertEquals(10f, PcmGain.linear(20), 0.001f)
        assertEquals(1f, PcmGain.linear(Double.NaN), "无效分贝按原样")
    }

    @Test
    fun gainScalesEverySample() {
        val src = pcm(1000, -2000, 0, 7)
        val dst = ByteArray(src.size)
        PcmGain.apply(src, 0, src.size, 2f, dst)
        assertEquals(2000, sampleAt(dst, 0))
        assertEquals(-4000, sampleAt(dst, 1))
        assertEquals(0, sampleAt(dst, 2))
        assertEquals(14, sampleAt(dst, 3))
    }

    @Test
    fun loudSamplesAreSoftLimitedInsteadOfHardClipped() {
        val src = pcm(30_000, -30_000)
        val dst = ByteArray(src.size)
        PcmGain.apply(src, 0, src.size, 2f, dst)
        val positive = sampleAt(dst, 0)
        val negative = sampleAt(dst, 1)
        assertTrue(positive > 26_213, "限幅后仍要放大：$positive")
        assertTrue(positive < PcmGain.MAX, "峰值不能越过 16 位上限：$positive")
        assertEquals(-positive, negative, "正负对称")
    }

    @Test
    fun softLimiterStaysMonotonicWithoutFlatTop() {
        // 都在拐点之上，输入越大输出仍越大；硬夹住时这三个会全部等于 32767。
        val inputs = intArrayOf(14_000, 17_000, 24_000, 32_000)
        val out = inputs.map { input ->
            val src = pcm(input)
            val dst = ByteArray(src.size)
            PcmGain.apply(src, 0, src.size, 3f, dst)
            sampleAt(dst, 0)
        }
        assertTrue(out.zipWithNext().all { (a, b) -> b > a }, out.toString())
        assertTrue(out.all { it in PcmGain.MIN..PcmGain.MAX })
    }

    @Test
    fun samplesBelowTheKneeAreOnlyScaled() {
        val src = pcm(1_000, -2_000)
        val dst = ByteArray(src.size)
        PcmGain.apply(src, 0, src.size, 2f, dst)
        assertEquals(2_000, sampleAt(dst, 0))
        assertEquals(-4_000, sampleAt(dst, 1))
    }

    @Test
    fun unityGainCopiesTheBlock() {
        val src = pcm(123, -456, 789)
        val dst = ByteArray(src.size)
        PcmGain.apply(src, 0, src.size, 1f, dst)
        assertContentEquals(src, dst)
    }

    @Test
    fun offsetAndTrailingOddByteAreHandled() {
        // 前面两个字节不属于这次要处理的范围；长度 5 的尾巴不足一个采样，原样复制。
        val src = byteArrayOf(9, 9) + pcm(1000, 2000) + byteArrayOf(0x7F)
        val dst = ByteArray(5)
        PcmGain.apply(src, 2, 5, 2f, dst)
        assertEquals(2000, sampleAt(dst, 0))
        assertEquals(4000, sampleAt(dst, 1))
        assertEquals(0x7F, dst[4].toInt() and 0xFF)
    }

    @Test
    fun invalidRangesAreRejected() {
        assertFailsWith<IllegalArgumentException> { PcmGain.apply(ByteArray(4), 3, 4, 2f, ByteArray(4)) }
        assertFailsWith<IllegalArgumentException> { PcmGain.apply(ByteArray(4), 0, 4, 2f, ByteArray(2)) }
    }

    @Test
    fun onlyNavigationGetsTheGain() {
        val tuning = AudioTuning(navigationGainDb = 12)
        assertTrue(tuning.gainFor(AudioUsage.NAVIGATION) > 3.9f)
        assertEquals(1f, tuning.gainFor(AudioUsage.MEDIA), "音乐不加")
        assertEquals(1f, tuning.gainFor(AudioUsage.ASSISTANT), "提示与语音不加")
        assertEquals(1f, tuning.gainFor(AudioUsage.CALL))
        assertEquals(1f, tuning.gainFor(AudioUsage.RINGTONE))
        assertTrue("导航增益 +12dB" in tuning.toString())
    }

    @Test
    fun gainSurvivesWirelessCushionAndIsBounded() {
        val tuning = AudioTuning(navigationGainDb = 18, callQuieterDb = 3)
        val wireless = tuning.withCushion(300, keepLate = true)
        assertTrue(wireless.keepLateData)
        assertEquals(18, wireless.navigationGainDb)
        assertEquals(3, wireless.callQuieterDb)
        assertEquals(18, tuning.withCushion(300).navigationGainDb, "无线垫底不能把增益丢掉")
        assertFailsWith<IllegalArgumentException> { AudioTuning(navigationGainDb = -1) }
        assertFailsWith<IllegalArgumentException> { AudioTuning(navigationGainDb = AudioTuning.MAX_NAVIGATION_GAIN_DB + 1) }
    }
}
