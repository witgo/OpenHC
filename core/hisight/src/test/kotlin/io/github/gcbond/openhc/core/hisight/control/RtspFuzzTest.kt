package io.github.gcbond.openhc.core.hisight.control

import io.github.gcbond.openhc.core.common.MalformedMessageException
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * RTSP 控制的失败注入：对合法样例做逐字节截断、单字节替换和固定种子随机输入。
 * 解析结果只能是合法消息或 [MalformedMessageException]，不能越界、不能把畸形消息静默接受成错误字段。
 */
class RtspFuzzTest {

    private class Lcg(seed: Long) {
        private var state = seed
        fun nextInt(bound: Int): Int {
            state = state * 6364136223846793005L + 1442695040888963407L
            return ((state ushr 33).toInt() and Int.MAX_VALUE) % bound
        }
        fun bytes(n: Int): ByteArray = ByteArray(n) { (nextInt(256)).toByte() }
    }

    private val samples = listOf(
        "GET_PARAMETER * RTSP/1.0\r\nCSeq: 1\r\n\r\n",
        "SET_PARAMETER * RTSP/1.0\r\nCSeq: 2\r\nContent-Length: 2\r\n\r\nab",
        "RTSP/1.0 200 OK\r\nCSeq: 3\r\nContent-Length: 0\r\n\r\n",
        "OPTIONS * RTSP/1.0\r\nCSeq: 4\r\nPublic: SETUP, PLAY\r\n\r\n",
    ).map { it.toByteArray(Charsets.US_ASCII) }

    @Test
    fun truncationsAndMutationsOnlyFailWithMalformedMessageException() {
        for ((index, sample) in samples.withIndex()) {
            for (cut in 0 until sample.size) {
                try {
                    val message = RtspParser.parse(sample.copyOf(cut))
                    // 少数前缀可能是一个完整的另一种消息（例如被截短后恰好以空行结束）；只要求解析出的字段自洽。
                    assertTrue(message.firstLine.isNotEmpty(), "样例 $index 截断 $cut")
                } catch (e: MalformedMessageException) {
                    // 预期拒绝。
                } catch (t: Throwable) {
                    fail("样例 $index 截断 $cut 抛出非 MalformedMessageException：${t.javaClass.name}: ${t.message}")
                }
            }
            for (pos in sample.indices) {
                for (replacement in intArrayOf(0x00, 0x09, 0x0A, 0x0D, 0x3A, 0x20, 0x7F, 0x80, 0xFF)) {
                    if ((sample[pos].toInt() and 0xFF) == replacement) continue
                    val mutated = sample.copyOf().also { it[pos] = replacement.toByte() }
                    try {
                        val message = RtspParser.parse(mutated)
                        assertTrue(message.firstLine.isNotEmpty(), "样例 $index 位置 $pos 替换 $replacement")
                    } catch (e: MalformedMessageException) {
                        // 预期拒绝。
                    } catch (t: Throwable) {
                        fail("样例 $index 位置 $pos 替换 $replacement 抛出非 MalformedMessageException：${t.javaClass.name}")
                    }
                }
            }
        }
    }

    @Test
    fun randomAndBoundaryByteInputsAreRejectedOrParsedWithoutCrash() {
        val rnd = Lcg(0xA75BF00DL)
        repeat(500) { round ->
            val data = rnd.bytes(rnd.nextInt(96))
            try {
                val message = RtspParser.parse(data)
                assertTrue(message.firstLine.isNotEmpty(), "第 $round 轮")
                if (message.isResponse) assertTrue(message.firstLine.startsWith("RTSP/1.0 "))
            } catch (e: MalformedMessageException) {
                // 预期拒绝。
            } catch (t: Throwable) {
                fail("第 $round 轮抛出非 MalformedMessageException：${t.javaClass.name}: ${t.message}")
            }
        }

        val invalid = listOf(
            ByteArray(0),
            byteArrayOf(0x0D.toByte()),
            "GET_PARAMETER * RTSP/1.0\r\nCSeq: 0\r\n\r\n".toByteArray(Charsets.US_ASCII),
            "GET_PARAMETER * RTSP/1.0\r\nCSeq: 99999999999\r\n\r\n".toByteArray(Charsets.US_ASCII),
            "GET_PARAMETER * RTSP/1.0\r\nCSeq: 1\r\nCSeq: 2\r\n\r\n".toByteArray(Charsets.US_ASCII),
            "RTSP/1.0 200 OK\r\nCSeq: 1\r\nContent-Length: 5\r\n\r\nabc".toByteArray(Charsets.US_ASCII),
            "RTSP/1.0 200 OK\r\nCSeq: 1\r\nContent-Length: -1\r\n\r\n".toByteArray(Charsets.US_ASCII),
            "RTSP/1.0 200 OK\r\nCSeq: 1\r\nX-Bad: a\u0001b\r\n\r\n".toByteArray(Charsets.US_ASCII),
            "GET_PARAMETER * RTSP/1.0\r\nCSeq: 1\r\nX-中: 1\r\n\r\n".toByteArray(Charsets.UTF_8),
            "GET_PARAMETER * RTSP/1.0\r\nCSeq: 1\r\nX: 1\r\n\r\nEXTRA".toByteArray(Charsets.US_ASCII),
        )
        for ((i, data) in invalid.withIndex()) {
            assertFailsWith<MalformedMessageException>("非法样例 $i") { RtspParser.parse(data) }
        }
        assertFailsWith<MalformedMessageException> { RtspParser.requestMethod("GET_PARAMETER rtsp://[::1]/x RTSP/1.0") }
        assertFailsWith<MalformedMessageException> { RtspParser.requestMethod("get_parameter * RTSP/1.0") }
        assertFailsWith<MalformedMessageException> { RtspParser.requestMethod("GET_PARAMETER  * RTSP/1.0") }
    }

    @Test
    fun decimalParserRejectsOverlongAndNonDigitInputs() {
        val rnd = Lcg(0xDEC1A1L)
        val digits = "0123456789".toByteArray()
        repeat(300) { round ->
            val len = rnd.nextInt(12)
            val text = CharArray(len) { if (round % 2 == 0) digits[rnd.nextInt(digits.size)].toChar() else (0x20 + rnd.nextInt(0x60)).toChar() }.concatToString()
            val value = RtspParser.decimal(text, 6)
            if (text.length !in 1..6 || text.any { it !in '0'..'9' }) {
                assertTrue(value == -1L, "第 $round 轮非法十进制 '$text' 应返回 -1")
            } else {
                assertTrue(value >= 0L, "第 $round 轮合法十进制 '$text' 不应为 -1")
            }
        }
    }
}
