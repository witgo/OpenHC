package io.github.gcbond.openhc.core.auth

import io.github.gcbond.openhc.core.common.MalformedMessageException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** 认证流分帧：嵌套深度上限与字符串内括号的处理。 */
class AuthJsonFramerTest {

    /** 最深嵌套为 [depth] 层的对象：外层 `{` 算一层，其余是数组。 */
    private fun nested(depth: Int): String =
        "{\"a\":" + "[".repeat(depth - 1) + "]".repeat(depth - 1) + "}"

    @Test
    fun acceptsNestingUpToMaxDepth() {
        val text = nested(AuthJsonFramer.MAX_NESTING_DEPTH)
        val bytes = text.toByteArray()
        assertEquals(listOf(text), AuthJsonFramer().feed(bytes, 0, bytes.size))
    }

    @Test
    fun rejectsNestingOneLevelOverMaxDepth() {
        val text = nested(AuthJsonFramer.MAX_NESTING_DEPTH + 1)
        val bytes = text.toByteArray()
        val e = assertFailsWith<MalformedMessageException> { AuthJsonFramer().feed(bytes, 0, bytes.size) }
        assertEquals("认证消息嵌套层级超过 ${AuthJsonFramer.MAX_NESTING_DEPTH}", e.message)

        // 对象花括号同样计入层数。
        val braces = "{".repeat(AuthJsonFramer.MAX_NESTING_DEPTH + 1) + "}".repeat(AuthJsonFramer.MAX_NESTING_DEPTH + 1)
        val braceBytes = braces.toByteArray()
        assertFailsWith<MalformedMessageException> { AuthJsonFramer().feed(braceBytes, 0, braceBytes.size) }
    }

    @Test
    fun veryDeepNestingFailsWithMalformedNotStackOverflow() {
        val text = "{\"a\":" + "[".repeat(5000) + "]".repeat(5000) + "}"
        val bytes = text.toByteArray()
        val e = assertFailsWith<MalformedMessageException> { AuthJsonFramer().feed(bytes, 0, bytes.size) }
        assertEquals("认证消息嵌套层级超过 ${AuthJsonFramer.MAX_NESTING_DEPTH}", e.message)
    }

    @Test
    fun bracketsInsideStringsDoNotCountAsNesting() {
        val brackets = "[{".repeat(200)
        val quoted = "{\"a\":\"$brackets\"}"
        val escapedQuote = "{\"b\":\"\\\"$brackets\"}"
        val next = "{\"c\":[1]}"
        val input = (quoted + escapedQuote + next).toByteArray()
        assertEquals(listOf(quoted, escapedQuote, next), AuthJsonFramer().feed(input, 0, input.size))
    }

    @Test
    fun customMaxDepthIsEnforced() {
        val ok = nested(2)
        val okBytes = ok.toByteArray()
        assertEquals(listOf(ok), AuthJsonFramer(maxNestingDepth = 2).feed(okBytes, 0, okBytes.size))

        val bad = nested(3)
        val badBytes = bad.toByteArray()
        val e = assertFailsWith<MalformedMessageException> {
            AuthJsonFramer(maxNestingDepth = 2).feed(badBytes, 0, badBytes.size)
        }
        assertEquals("认证消息嵌套层级超过 2", e.message)
    }
}
