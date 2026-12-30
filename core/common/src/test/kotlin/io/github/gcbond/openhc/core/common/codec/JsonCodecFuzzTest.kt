package io.github.gcbond.openhc.core.common.codec

import io.github.gcbond.openhc.core.common.MalformedMessageException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * JsonCodec 的失败注入：任意截断、随机字节、超深嵌套和超长输入都只能以 [MalformedMessageException] 拒绝，
 * 不挂解析库原文、不触发栈溢出或越界。
 */
class JsonCodecFuzzTest {

    private class Lcg(seed: Long) {
        private var state = seed
        fun nextInt(bound: Int): Int {
            state = state * 6364136223846793005L + 1442695040888963407L
            return ((state ushr 33).toInt() and Int.MAX_VALUE) % bound
        }
        fun nextByte(): Int = nextInt(256)
        fun bytes(n: Int): ByteArray = ByteArray(n) { nextByte().toByte() }
    }

    private fun CharArray.asString(): String = String(this)

    @Test
    fun everyTruncationOfValidJsonIsRejectedWithMalformedMessageException() {
        val valid = "{\"a\":[1,2,{\"b\":\"中文 \\\"x\\\"\"}],\"c\":true}"
        for (cut in 0 until valid.length) {
            val prefix = valid.substring(0, cut)
            try {
                JsonCodec.parse(prefix, "测试消息")
            } catch (e: MalformedMessageException) {
                assertNull(e.cause, "不挂解析库异常：截断 $cut")
                assertTrue("测试消息" in e.message.orEmpty(), e.message)
                continue
            } catch (t: Throwable) {
                fail("截断 $cut 抛出了非 MalformedMessageException：${t.javaClass.name}")
            }
            // 少数前缀本身是合法 JSON（例如空串之外的前缀为空？空串应拒绝）；合法时必须是完整值。
            if (prefix.isNotEmpty()) fail("不完整 JSON 前缀被接受：${prefix.take(40)}")
        }
    }

    @Test
    fun deterministicRandomTextNeverEscapesAsNonMalformed() {
        val rnd = Lcg(0x4A50L)
        val alphabet = "{}[],:\"\\ 0123abceteunl-+\n\r\t中".toCharArray()
        repeat(800) { round ->
            val data = when (round % 3) {
                0 -> CharArray(rnd.nextInt(64)) { (rnd.nextByte() and 0xFF).toChar() }.asString()
                1 -> CharArray(rnd.nextInt(80)) { alphabet[rnd.nextInt(alphabet.size)] }.asString()
                else -> "{\"secret\":\"" + "x".repeat(rnd.nextInt(128)) + "}"
            }
            try {
                JsonCodec.parse(data, "测试消息")
                // 能接受的输入也必须是封闭的值：不能是截断后凑巧识别出的半截对象。
                if (data.trimStart().startsWith("{") && !data.trimEnd().endsWith("}")) {
                    fail("截断对象被接受：${data.take(60)}")
                }
            } catch (e: MalformedMessageException) {
                assertNull(e.cause)
                assertTrue(e.message == "测试消息 不是合法 JSON" || e.message == "测试消息 嵌套层级过深", e.message)
            } catch (t: Throwable) {
                fail("第 $round 轮抛出了非 MalformedMessageException：${t.javaClass.name}: ${t.message}")
            }
        }
    }

    @Test
    fun extremeNestingIsRejectedWithoutStackOverflow() {
        val depth = 10_000
        val text = "[".repeat(depth) + "]".repeat(depth)
        val e = assertFailsWith<MalformedMessageException> { JsonCodec.parse(text, "测试消息") }
        assertEquals("测试消息 嵌套层级过深", e.message)
        assertNull(e.cause)

        // 对象形式同样在扫描阶段拒绝，不调用解析库。
        val objectText = "{\"a\":" + "[".repeat(JsonCodec.MAX_NESTING_DEPTH) + "]".repeat(JsonCodec.MAX_NESTING_DEPTH) + "}"
        assertFailsWith<MalformedMessageException> { JsonCodec.parse(objectText, "对象") }
    }

    @Test
    fun parseObjectRejectsEveryNonObjectElement() {
        val samples = listOf("1", "\"s\"", "true", "false", "null", "[]", "[{}]", "", "   ")
        for (s in samples) {
            val e = assertFailsWith<MalformedMessageException>(s) { JsonCodec.parseObject(s, "测试消息") }
            assertTrue(e.message == "测试消息 不是合法 JSON" || e.message == "测试消息 不是 JSON 对象", e.message)
        }
    }
}
