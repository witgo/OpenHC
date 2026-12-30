package io.github.gcbond.openhc.core.auth

import io.github.gcbond.openhc.core.common.MalformedMessageException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * 认证分帧/解析的失败注入与模糊测试：截断、超深嵌套、超长消息、随机字节和任意切分。
 * 失败必须只以 [MalformedMessageException] 拒绝，不能抛越界/栈溢出，也不能静默产出半条消息。
 */
class AuthFramingFuzzTest {

    /** 固定种子的线性同余随机源，保证每次运行用例完全一致。 */
    private class Lcg(seed: Long) {
        private var state = seed
        fun nextInt(bound: Int): Int {
            state = state * 6364136223846793005L + 1442695040888963407L
            return ((state ushr 33).toInt() and Int.MAX_VALUE) % bound
        }
        fun nextByte(): Int = nextInt(256)
        fun bytes(n: Int): ByteArray = ByteArray(n) { nextByte().toByte() }
    }

    private fun bytes(text: String) = text.toByteArray(Charsets.UTF_8)

    @Test
    fun everyTruncationOfValidNestedMessagesIsBufferedOrRejectedNotCrash() {
        val message = "{\"a\":\"}{\\\"]\",\"b\":[{\"c\":[1,2,{\"d\":\"中文\"}]}],\"e\":\"tail\"}"
        val data = bytes(message)
        for (cut in 0 until data.size) {
            val framer = AuthJsonFramer()
            val out = try {
                framer.feed(data, 0, cut)
            } catch (e: MalformedMessageException) {
                fail("合法消息的前 $cut 字节不应报格式错误：${e.message}")
            }
            assertEquals(emptyList(), out, "截断 $cut 不应产出完整消息")
            if (cut > 0) assertTrue(framer.hasPendingData, "截断 $cut 后应仍留有未完成消息")
        }
        val full = AuthJsonFramer().feed(data, 0, data.size)
        assertEquals(listOf(message), full)
    }

    @Test
    fun nestingDepthBoundaryAndExtremeDepthAreRejectedCleanly() {
        val ok64 = "{\"a\":" + "[".repeat(63) + "]".repeat(63) + "}"
        assertEquals(listOf(ok64), AuthJsonFramer().feed(bytes(ok64), 0, bytes(ok64).size))

        val bad65 = "{\"a\":" + "[".repeat(64) + "]".repeat(64) + "}"
        assertFailsWith<MalformedMessageException> { AuthJsonFramer().feed(bytes(bad65), 0, bytes(bad65).size) }

        // 极深输入在到达帧解析上限时就要拒绝，不能触发栈溢出。
        val extreme = bytes("{\"a\":" + "[".repeat(200_000) + "]".repeat(200_000) + "}")
        assertEquals(emptyList(), AuthJsonFramer().feed(extreme, 0, 0))
        assertFailsWith<MalformedMessageException> { AuthJsonFramer().feed(extreme, 0, extreme.size) }
    }

    @Test
    fun messageSizeBoundaryIsAcceptedAtLimitAndRejectedOver() {
        // {"a":"xxx..."} 共 8 + n 字节。
        val n = AuthJsonFramer.MAX_MESSAGE_BYTES - 8
        val exactly = bytes("{\"a\":\"" + "x".repeat(n) + "\"}")
        assertEquals(AuthJsonFramer.MAX_MESSAGE_BYTES, exactly.size)
        assertEquals(listOf(String(exactly, Charsets.UTF_8)), AuthJsonFramer().feed(exactly, 0, exactly.size))

        val oneOver = bytes("{\"a\":\"" + "x".repeat(n + 1) + "\"}")
        assertFailsWith<MalformedMessageException> { AuthJsonFramer().feed(oneOver, 0, oneOver.size) }
    }

    @Test
    fun arbitraryChunkingAcrossEscapesAndMultibyteCharactersGivesSameMessages() {
        val one = "{\"a\":\"}{\\\\\\\"中\",\"b\":[[1]],\"c\":\"\\u4e2d\"}"
        val two = " \r\n\t{\"x\":[{\"y\":false}]} "
        val all = bytes(one + two)
        val expected = listOf(one, "{\"x\":[{\"y\":false}]}")
        assertEquals(expected, AuthJsonFramer().feed(all, 0, all.size), "整段喂入")
        val rnd = Lcg(0x51A7L)
        repeat(40) { round ->
            val framer = AuthJsonFramer()
            val got = ArrayList<String>()
            var pos = 0
            while (pos < all.size) {
                val n = minOf(1 + rnd.nextInt(7), all.size - pos)
                got += framer.feed(all, pos, n)
                pos += n
            }
            assertEquals(expected, got, "第 $round 轮随机切分")
        }
    }

    @Test
    fun deterministicRandomInputOnlyFailsWithMalformedMessageException() {
        val rnd = Lcg(0xC0FFEEL)
        val alphabet = "{}[],:\"\\ abcdef0123\n\r\t\u4e2d".toByteArray(Charsets.UTF_8)
        repeat(600) { round ->
            val len = rnd.nextInt(96)
            val data = if (round % 3 == 0) rnd.bytes(len) else ByteArray(len) { alphabet[rnd.nextInt(alphabet.size)] }
            val framer = AuthJsonFramer()
            val messages = try {
                framer.feed(data, 0, data.size)
            } catch (e: MalformedMessageException) {
                emptyList()
            } catch (t: Throwable) {
                fail("第 $round 轮抛出了非 MalformedMessageException：${t.javaClass.name}: ${t.message}")
            }
            for (m in messages) {
                assertTrue(m.startsWith("{") && m.endsWith("}"), "分帧结果必须是完整的对象边界：$m")
            }
        }
    }
}
