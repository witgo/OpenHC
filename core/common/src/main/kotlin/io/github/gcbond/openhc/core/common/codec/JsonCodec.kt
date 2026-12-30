package io.github.gcbond.openhc.core.common.codec

import io.github.gcbond.openhc.core.common.MalformedMessageException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * 对端 JSON 的解析和本机 JSON 的输出。
 *
 * 解析失败统一抛 [MalformedMessageException]，异常信息只含调用方给的说明 `what`：不带原文，
 * 也不挂解析库的异常——它的消息里带着 JSON 原文，可能有设备标识、名称、文件名。
 *
 * 用 kotlinx.serialization 的默认 [Json] 实例，线程安全。
 */
object JsonCodec {
    /** JSON 对象/数组的最大嵌套层数，防止超深嵌套触发解析栈溢出。 */
    const val MAX_NESTING_DEPTH = 64

    /**
     * 解析一段 JSON 文本（对象、数组、标量都可以）。
     *
     * @throws MalformedMessageException 不是合法 JSON，信息为「`what` 不是合法 JSON」；
     *   嵌套层级超过 [MAX_NESTING_DEPTH] 时为「`what` 嵌套层级过深」。
     */
    fun parse(text: String, what: String): JsonElement {
        try {
            checkNestingDepth(text, what)
            return Json.parseToJsonElement(text)
        } catch (e: MalformedMessageException) {
            throw e
        } catch (e: StackOverflowError) {
            throw MalformedMessageException("$what 嵌套层级过深")
        } catch (e: Exception) {
            throw MalformedMessageException("$what 不是合法 JSON")
        }
    }

    /**
     * 解析一个 JSON 对象。
     *
     * @throws MalformedMessageException 不是合法 JSON（「`what` 不是合法 JSON」），
     *   嵌套过深（「`what` 嵌套层级过深」），或顶层不是对象（「`what` 不是 JSON 对象」）。
     */
    fun parseObject(text: String, what: String): JsonObject =
        parse(text, what) as? JsonObject ?: throw MalformedMessageException("$what 不是 JSON 对象")

    /** 按默认 [Json] 的紧凑格式输出，再编码成 UTF-8 字节。 */
    fun encodeToUtf8(element: JsonElement): ByteArray =
        Json.encodeToString(JsonElement.serializer(), element).toByteArray(Charsets.UTF_8)

    /** 扫描字符串之外的括号嵌套；字符串里的引号按转义规则跳过。 */
    private fun checkNestingDepth(text: String, what: String) {
        var depth = 0
        var inString = false
        var escaped = false
        for (c in text) {
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '{', '[' -> {
                    depth++
                    if (depth > MAX_NESTING_DEPTH) throw MalformedMessageException("$what 嵌套层级过深")
                }
                '}', ']' -> if (depth > 0) depth--
            }
        }
    }
}
