package io.github.gcbond.openhc.platform.media

import io.github.gcbond.openhc.core.common.hexToBytes
import io.github.gcbond.openhc.core.common.toHex
import java.util.Random
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AnnexBTest {

    private fun hex(s: String) = s.replace(" ", "").hexToBytes()

    @Test
    fun splitsThreeAndFourByteStartCodes() {
        // 四字节起始码 + SPS，三字节起始码 + PPS，四字节起始码 + IDR 条带。
        val au = hex("00000001 6742c01f 000001 68ce3c80 00000001 65888400ff")
        assertEquals(
            listOf(AnnexB.NalUnit(4, 8, 7), AnnexB.NalUnit(11, 15, 8), AnnexB.NalUnit(19, 24, 5)),
            AnnexB.split(au),
        )
    }

    @Test
    fun ignoresBytesBeforeFirstStartCodeAndTrailingZeros() {
        // 开头的垃圾不算；NAL 末尾的 0（trailing_zero_8bits、下一个四字节起始码的头一个字节）去掉。
        val au = hex("abcd 000001 0911 0000 00000001 4101 000000")
        assertEquals(listOf(AnnexB.NalUnit(5, 7, 9), AnnexB.NalUnit(13, 15, 1)), AnnexB.split(au))
    }

    @Test
    fun skipsEmptyNalsAndDataWithoutStartCode() {
        assertEquals(emptyList(), AnnexB.split(hex("0102030405")), "没有起始码")
        assertEquals(emptyList(), AnnexB.split(ByteArray(0)))
        assertEquals(emptyList(), AnnexB.split(hex("00000001")), "起始码后面没有数据")
        assertEquals(emptyList(), AnnexB.split(hex("000001 0000")), "去掉末尾的 0 之后是空的")
        assertEquals(listOf(AnnexB.NalUnit(6, 8, 1)), AnnexB.split(hex("000001 000001 4101")), "两个起始码挨着")
    }

    @Test
    fun respectsOffsetAndLength() {
        // ff | 00 00 01 65 01 | 00 00 01 41 02 | ff
        val data = hex("ff 000001 6501 000001 4102 ff")
        assertEquals(listOf(AnnexB.NalUnit(4, 6, 5)), AnnexB.split(data, 1, 7), "第二个起始码被截在范围外")
        assertEquals(listOf(AnnexB.NalUnit(4, 6, 5), AnnexB.NalUnit(9, 11, 1)), AnnexB.split(data, 1, 10))
    }

    @Test
    fun startCodeSearchMatchesNaiveSearch() {
        val random = Random(1234)
        repeat(5000) {
            // 0 和 1 多一些，起始码和「差一点的起始码」才会频繁出现。
            val data = ByteArray(random.nextInt(40)) {
                when (random.nextInt(4)) {
                    0, 1 -> 0
                    2 -> 1
                    else -> random.nextInt(256)
                }.toByte()
            }
            val from = if (data.isEmpty()) 0 else random.nextInt(data.size)
            assertEquals(naiveFind(data, from), AnnexB.findStartCode(data, from, data.size), data.toHex())
        }
    }

    @Test
    fun escapeInsertsEmulationPreventionBytes() {
        assertContentEquals(hex("00000301"), AnnexB.escape(hex("000001")))
        assertContentEquals(hex("00000302"), AnnexB.escape(hex("000002")))
        assertContentEquals(hex("00000303"), AnnexB.escape(hex("000003")), "00 00 03 本身也要转义")
        assertContentEquals(hex("000004"), AnnexB.escape(hex("000004")), "00 00 04 不用转义")
        assertContentEquals(hex("00000300000301"), AnnexB.escape(hex("0000000001")), "转义后零的计数从头算")
        // escape 不再在末尾补 03：否则单 00 结尾会变成 00 03，与 unescape 不再互逆，
        // 而且普通 00 03 字节对也会变成歧义输入；以 00 结尾时原样保留。
        assertContentEquals(hex("0000"), AnnexB.escape(hex("0000")), "以 00 结尾不再补 03")
        assertContentEquals(hex("00000300"), AnnexB.escape(hex("000000")), "只在第三个 00 前插入 03，末尾不补")
    }

    @Test
    fun escapeLeavesTrailingZeroBytesWithoutExtra03() {
        assertContentEquals(hex("00"), AnnexB.escape(hex("00")), "单个 00 原样保留")
        assertContentEquals(hex("0100"), AnnexB.escape(hex("0100")), "以单个 00 结尾原样保留")
        assertContentEquals(hex("0003"), AnnexB.escape(hex("0003")), "普通 00 03 前面只有一个 00，原样保留")
        // 旧做法把 00 和 00 03 都转义成 00 03，无法区分；现在两者转义结果不同且各自可逆。
        assertFalse(AnnexB.escape(hex("00")).contentEquals(AnnexB.escape(hex("0003"))))
        assertContentEquals(hex("00"), AnnexB.unescape(AnnexB.escape(hex("00"))))
        assertContentEquals(hex("0003"), AnnexB.unescape(AnnexB.escape(hex("0003"))))
    }

    @Test
    fun escapeAndUnescapeAreReversibleForArbitraryBytes() {
        val inputs = ArrayList<ByteArray>()
        val alphabet = intArrayOf(0, 1, 2, 3, 4)
        for (len in 0..3) {
            var total = 1
            repeat(len) { total *= alphabet.size }
            for (code in 0 until total) {
                val bytes = ByteArray(len)
                var n = code
                for (i in 0 until len) {
                    bytes[i] = alphabet[n % alphabet.size].toByte()
                    n /= alphabet.size
                }
                inputs += bytes
            }
        }
        val random = Random(2026)
        repeat(2000) {
            val size = random.nextInt(40)
            inputs += ByteArray(size) {
                when (random.nextInt(4)) {
                    0, 1, 2 -> random.nextInt(4)
                    else -> random.nextInt(256)
                }.toByte()
            }
        }
        for (rbsp in inputs) {
            val escaped = AnnexB.escape(rbsp)
            assertFalse(containsStartCodeEmulation(escaped), "转义后不能出现 00 00 00/01/02：${rbsp.toHex()} -> ${escaped.toHex()}")
            assertEmulationPreventionWellFormed(escaped, rbsp)
            assertContentEquals(rbsp, AnnexB.unescape(escaped), "必须可逆：${rbsp.toHex()}")
        }
    }

    @Test
    fun unescapeRemovesOnlyEmulationPreventionAfterTwoZeros() {
        assertContentEquals(hex("00000180"), AnnexB.unescape(hex("0000030180")))
        assertContentEquals(hex("0000"), AnnexB.unescape(hex("0000")), "00 00 结尾不吞字节")
        assertContentEquals(hex("0003"), AnnexB.unescape(hex("0003")), "00 03 前只有一个 00，不当作防竞争字节")
        assertContentEquals(hex("0403"), AnnexB.unescape(hex("0403")), "03 前没有 00 00，原样保留")
        assertContentEquals(hex("000003"), AnnexB.unescape(hex("00000303")), "只去掉一个 03，剩下的 03 保留")
    }

    @Test
    fun escapeAndUnescapeRespectOffsetAndLength() {
        // 切片外字节不参与：零计数和尾部零判断都只从切片内算起。
        assertContentEquals(hex("0000"), AnnexB.escape(hex("ff0000ee"), 1, 2), "切片 [1,3) 为 00 00，末尾不补 03")
        assertContentEquals(hex("00000301"), AnnexB.escape(hex("ee000001ee"), 1, 3), "切片 [1,4) 为 00 00 01")
        assertContentEquals(ByteArray(0), AnnexB.escape(hex("000001"), 2, 0), "长度为 0")
        assertContentEquals(ByteArray(0), AnnexB.escape(ByteArray(0)), "空输入")
        assertContentEquals(hex("000001"), AnnexB.unescape(hex("ee00000301ee"), 1, 4), "切片 [1,5) 为 00 00 03 01")
        assertContentEquals(
            hex("0301"),
            AnnexB.unescape(hex("00000301"), 2, 2),
            "切片外的前两个 00 不参与防竞争字节判断",
        )
        assertContentEquals(ByteArray(0), AnnexB.unescape(hex("000003"), 0, 0), "长度为 0")
    }

    @Test
    fun escapeAndUnescapeRejectInvalidRanges() {
        assertFailsWith<IllegalArgumentException> { AnnexB.escape(hex("0001"), -1, 1) }
        assertFailsWith<IllegalArgumentException> { AnnexB.escape(hex("0001"), 0, -1) }
        assertFailsWith<IllegalArgumentException> { AnnexB.escape(hex("0001"), 0, 3) }
        assertFailsWith<IllegalArgumentException> { AnnexB.escape(hex("0001"), 3, 2) }
        assertFailsWith<IllegalArgumentException> { AnnexB.unescape(hex("0001"), -1, 1) }
        assertFailsWith<IllegalArgumentException> { AnnexB.unescape(hex("0001"), 0, -1) }
        assertFailsWith<IllegalArgumentException> { AnnexB.unescape(hex("0001"), 0, 3) }
        assertFailsWith<IllegalArgumentException> { AnnexB.unescape(hex("0001"), 3, 2) }
    }

    @Test
    fun escapeAndUnescapeRoundTrip() {
        val random = Random(99)
        repeat(1000) {
            val size = random.nextInt(64)
            val rbsp = ByteArray(size) { (if (random.nextInt(3) == 0) random.nextInt(4) else 0).toByte() }
            // 真实的 RBSP 以停止位结尾，最后一个字节不是 0。
            if (size > 0) rbsp[size - 1] = 0x80.toByte()
            val escaped = AnnexB.escape(rbsp)
            assertFalse(containsStartCodeEmulation(escaped), "转义后不能出现 00 00 00、00 00 01、00 00 02：${escaped.toHex()}")
            assertContentEquals(rbsp, AnnexB.unescape(escaped))
        }
    }

    @Test
    fun readerRemovesEmulationPreventionOnTheFly() {
        // RBSP 00 00 01 80 在 NAL 里是 00 00 03 01 80。
        val reader = RbspReader(hex("0000030180"), 0, 5)
        assertEquals(0L, reader.bits(16))
        assertEquals(1L, reader.bits(8))
        assertEquals(1, reader.bit())
    }

    @Test
    fun readerDecodesExpGolomb() {
        // ue：1 → 0，010 → 1，011 → 2，00100 → 3；se：010 → +1，011 → -1，00100 → +2。
        // 最后一个值有 31 个前导 0，读的是 NAL 载荷，所以要先加防竞争字节。
        val bits = AnnexB.escape(TestBits().ue(0).ue(1).ue(2).ue(3).se(1).se(-1).se(2).ue(4_000_000_000L).rbsp())
        val reader = RbspReader(bits, 0, bits.size)
        assertEquals(0, reader.ue())
        assertEquals(1, reader.ue())
        assertEquals(2, reader.ue())
        assertEquals(3, reader.ue())
        assertEquals(1, reader.se())
        assertEquals(-1, reader.se())
        assertEquals(2, reader.se())
        assertEquals(4_000_000_000L, reader.ueLong())
    }

    private fun naiveFind(data: ByteArray, from: Int): Int {
        for (i in from until data.size - 2) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) return i
        }
        return -1
    }

    private fun containsStartCodeEmulation(data: ByteArray): Boolean {
        for (i in 0 until data.size - 2) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() in 0..2) return true
        }
        return false
    }

    /** 转义结果里每个 `00 00 03` 都必须是插入的防竞争字节：后面紧跟原来的 00～03。 */
    private fun assertEmulationPreventionWellFormed(escaped: ByteArray, source: ByteArray) {
        for (i in 0..escaped.size - 3) {
            if (escaped[i].toInt() == 0 && escaped[i + 1].toInt() == 0 && (escaped[i + 2].toInt() and 0xFF) == 3) {
                assertTrue(
                    i + 3 < escaped.size && (escaped[i + 3].toInt() and 0xFF) in 0..3,
                    "00 00 03 后面必须紧跟 00～03：${source.toHex()} -> ${escaped.toHex()}",
                )
            }
        }
    }
}
