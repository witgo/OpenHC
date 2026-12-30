package io.github.gcbond.openhc.core.common

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CodecTest {

    @Test
    fun hexRoundTrip() {
        val data = byteArrayOf(0x00, 0x0F, 0x7F, 0x80.toByte(), 0xFF.toByte())
        assertEquals("000f7f80ff", data.toHex())
        assertEquals("000F7F80FF", data.toHex(upperCase = true))
        assertContentEquals(data, "000F7f80ff".hexToBytes())
        assertFailsWith<IllegalArgumentException> { "abc".hexToBytes() }
        assertFailsWith<IllegalArgumentException> { "zz".hexToBytes() }
    }

    /** RFC 4648 第 10 节的测试向量。 */
    @Test
    fun base64Rfc4648Vectors() {
        val vectors = listOf(
            "" to "", "f" to "Zg==", "fo" to "Zm8=", "foo" to "Zm9v",
            "foob" to "Zm9vYg==", "fooba" to "Zm9vYmE=", "foobar" to "Zm9vYmFy",
        )
        for ((plain, encoded) in vectors) {
            assertEquals(encoded, Base64.encode(plain.toByteArray()))
            assertContentEquals(plain.toByteArray(), Base64.decode(encoded))
        }
    }

    @Test
    fun base64RejectsMalformed() {
        assertFailsWith<IllegalArgumentException> { Base64.decode("Zg=") }
        assertFailsWith<IllegalArgumentException> { Base64.decode("Z=g=") }
        assertFailsWith<IllegalArgumentException> { Base64.decode("====") }
        assertFailsWith<IllegalArgumentException> { Base64.decode("Zm9*") }
    }

    @Test
    fun base64AllByteValues() {
        val data = ByteArray(256) { it.toByte() }
        assertContentEquals(data, Base64.decode(Base64.encode(data)))
    }

    @Test
    fun readerWriterRoundTrip() {
        val bytes = ByteWriter(4)
            .u8(0xAB).u16Be(0x1234).u16Le(0x1234).u32Be(0xDEADBEEFL).u32Le(0xDEADBEEFL)
            .bytes(byteArrayOf(1, 2, 3))
            .toByteArray()
        assertEquals("ab12343412deadbeefefbeadde010203", bytes.toHex())

        val r = ByteReader(bytes)
        assertEquals(0xAB, r.u8())
        assertEquals(0x1234, r.u16Be())
        assertEquals(0x1234, r.u16Le())
        assertEquals(0xDEADBEEFL, r.u32Be())
        assertEquals(0xDEADBEEFL, r.u32Le())
        assertContentEquals(byteArrayOf(1, 2, 3), r.rest())
        assertEquals(0, r.remaining)
    }

    @Test
    fun readerThrowsOnShortData() {
        val r = ByteReader(byteArrayOf(1, 2, 3), offset = 1)
        assertEquals(2, r.remaining)
        assertFailsWith<MalformedMessageException> { r.u32Be() }
        assertEquals(1, r.position, "越界时不应移动读位置")
        assertFailsWith<MalformedMessageException> { r.bytes(3) }
    }

    @Test
    fun writerRejectsOutOfRange() {
        assertFailsWith<IllegalArgumentException> { ByteWriter().u8(256) }
        assertFailsWith<IllegalArgumentException> { ByteWriter().u16Be(-1) }
        assertFailsWith<IllegalArgumentException> { ByteWriter().u32Le(0x1_0000_0000L) }
    }

    /** u32 大端/小端在全边界值上的字节顺序；越界值时不动已写内容。 */
    @Test
    fun writerU32EndiannessBoundaries() {
        assertEquals("0000000000000000", ByteWriter().u32Be(0).u32Le(0).toByteArray().toHex())
        assertEquals("ffffffffffffffff", ByteWriter().u32Be(0xFFFF_FFFFL).u32Le(0xFFFF_FFFFL).toByteArray().toHex())
        assertEquals(
            "0102030404030201",
            ByteWriter().u32Be(0x0102_0304L).u32Le(0x0102_0304L).toByteArray().toHex(),
        )
        assertEquals(
            "8000000101000080",
            ByteWriter().u32Be(0x8000_0001L).u32Le(0x8000_0001L).toByteArray().toHex(),
        )
        assertFailsWith<IllegalArgumentException> { ByteWriter().u32Be(0x1_0000_0000L) }
        assertFailsWith<IllegalArgumentException> { ByteWriter().u32Be(-1) }
        assertFailsWith<IllegalArgumentException> { ByteWriter().u32Le(-1) }

        val writer = ByteWriter().u32Be(1)
        assertFailsWith<IllegalArgumentException> { writer.u32Be(0x1_0000_0000L) }
        assertFailsWith<IllegalArgumentException> { writer.u32Le(-1) }
        assertEquals("00000001", writer.toByteArray().toHex(), "越界失败不能改变已写内容")
    }

    @Test
    fun writerBytesRangeChecksAvoidIntegerOverflowAndKeepContent() {
        val data = ByteArray(8) { it.toByte() }
        val writer = ByteWriter().bytes(byteArrayOf(1, 2, 3, 4))
        val before = writer.toByteArray()
        val badRanges = listOf(
            Triple(10, Int.MAX_VALUE, "offset + length 溢出"),
            Triple(Int.MAX_VALUE, 0, "offset 极大"),
            Triple(Int.MIN_VALUE, 0, "offset 为负"),
            Triple(-1, 1, "offset 为负且 length 为正"),
            Triple(0, -1, "length 为负"),
            Triple(5, 4, "offset + length 超过数据长度"),
            Triple(9, 0, "offset 超过数据长度"),
        )
        for ((offset, length, label) in badRanges) {
            val error = assertFailsWith<IllegalArgumentException>(label) { writer.bytes(data, offset, length) }
            assertEquals("范围非法", error.message, label)
            assertEquals(4, writer.size, "$label 不能改变已写长度")
            assertContentEquals(before, writer.toByteArray(), "$label 不能破坏已写内容")
        }
        // 正好到边界的空片段与尾字节是合法的。
        writer.bytes(data, 8, 0)
        assertEquals(4, writer.size)
        writer.bytes(data, 7, 1)
        assertEquals(5, writer.size)
        assertContentEquals(byteArrayOf(1, 2, 3, 4, 7), writer.toByteArray())
        writer.bytes(data, 0, 8)
        assertEquals(13, writer.size)
        assertContentEquals(byteArrayOf(1, 2, 3, 4, 7, 0, 1, 2, 3, 4, 5, 6, 7), writer.toByteArray())
    }
}
