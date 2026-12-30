package io.github.gcbond.openhc.core.common.diag

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** 诊断日志限频器：放行返回值、抑制计数、窗口边界、key 独立、有界淘汰与参数校验。 */
class LogLimiterTest {

    @Test
    fun allowReturnsZeroThenThrottlesAndReportsSuppressedCount() {
        var now = 0L
        val limiter = LogLimiter(intervalMillis = 100, clock = { now })

        assertEquals(0, limiter.allow("k"), "首次放行返回 0")
        assertNull(limiter.allow("k"))
        assertNull(limiter.allow("k"))
        assertNull(limiter.allow("k"))

        now = 99
        assertNull(limiter.allow("k"), "窗口边界之前仍抑制")

        now = 100
        assertEquals(4, limiter.allow("k"), "到达窗口边界放行，并返回此前抑制的 4 条")
        assertNull(limiter.allow("k"), "新窗口内重新抑制")
        now = 200
        assertEquals(1, limiter.allow("k"), "上一次放行后抑制计数已清零，只返回新窗口内的 1 条")
    }

    @Test
    fun zeroIntervalAllowsEveryCall() {
        var now = 0L
        val limiter = LogLimiter(intervalMillis = 0, clock = { now })

        assertEquals(0, limiter.allow("k"))
        assertEquals(0, limiter.allow("k"))
        now = 50
        assertEquals(0, limiter.allow("k"))
    }

    @Test
    fun keysAreIndependentAndClearResetsState() {
        var now = 0L
        val limiter = LogLimiter(intervalMillis = 1_000, clock = { now })

        assertEquals(0, limiter.allow("a"))
        assertEquals(0, limiter.allow("b"))
        assertNull(limiter.allow("a"))

        now = 1_000
        assertEquals(1, limiter.allow("a"))
        assertEquals(0, limiter.allow("b"), "b 没有抑制记录，不受 a 影响")
        assertNull(limiter.allow("b"))

        limiter.clear()
        assertEquals(0, limiter.allow("b"), "clear 后状态清空，同一窗口内重新放行")
    }

    @Test
    fun maxKeysEvictsOldestKey() {
        var now = 0L
        val limiter = LogLimiter(intervalMillis = 1_000, maxKeys = 2, clock = { now })

        assertEquals(0, limiter.allow("a"))
        assertEquals(0, limiter.allow("b"))
        assertEquals(0, limiter.allow("c"), "超过 maxKeys 时加入 c 并淘汰最旧的 a")
        assertNull(limiter.allow("b"))
        assertNull(limiter.allow("c"))
        assertEquals(0, limiter.allow("a"), "a 已被淘汰，重新作为新 key 放行")
    }

    @Test
    fun rejectsInvalidParameters() {
        assertFailsWith<IllegalArgumentException> { LogLimiter(intervalMillis = -1) }
        assertFailsWith<IllegalArgumentException> { LogLimiter(intervalMillis = 1_000, maxKeys = 0) }
        assertFailsWith<IllegalArgumentException> { LogLimiter(intervalMillis = 1_000, maxKeys = -1) }
        assertEquals(0, LogLimiter(intervalMillis = 0, maxKeys = 1).allow("k"))
    }
}
