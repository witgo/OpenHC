package io.github.gcbond.openhc.platform.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 播放器失败后的重建决策：第一次立即重建，之后按 base 起步的指数退避，达到上限后放弃；安稳出声超过静默期才清零。 */
class AudioLaneSupervisorTest {

    @Test
    fun `默认参数下重建退避为 0 500 1000 后放弃`() {
        val supervisor = AudioLaneSupervisor()

        assertEquals(0L, supervisor.onFatal(1_000L), "第一次立即重建")
        assertEquals(1, supervisor.attempts)
        assertEquals(500L, supervisor.onFatal(2_000L), "第二次等一个 base 间隔")
        assertEquals(2, supervisor.attempts)
        assertEquals(1_000L, supervisor.onFatal(3_000L), "第三次翻倍")
        assertEquals(3, supervisor.attempts, "达到 MAX_REBUILDS")
        assertNull(supervisor.onFatal(4_000L), "第四次再用重试次数就放弃")
        assertEquals(3, supervisor.attempts, "放弃时次数不再增加")
        assertNull(supervisor.onFatal(5_000L), "之后仍然放弃")
    }

    @Test
    fun `出声稳定超过静默期才清零重试次数`() {
        val supervisor = AudioLaneSupervisor()
        assertEquals(0L, supervisor.onFatal(10_000L))
        supervisor.onFatal(11_000L)
        assertEquals(2, supervisor.attempts)

        // 距离上次 fatal 29_999ms：未到静默期，不清零。
        supervisor.onSound(11_000L + 29_999L)
        assertEquals(2, supervisor.attempts, "未满 30_000ms 不清零")

        // 距离上次 fatal 正好 30_000ms：边界刚满，清零。
        supervisor.onSound(11_000L + 30_000L)
        assertEquals(0, supervisor.attempts, "刚满 30_000ms 就清零")

        // 清零后重新从立即重建开始。
        assertEquals(0L, supervisor.onFatal(100_000L))
        assertEquals(1, supervisor.attempts)
    }

    @Test
    fun `从未失败时出声不改变状态`() {
        val supervisor = AudioLaneSupervisor()
        supervisor.onSound(10_000L)
        assertEquals(0, supervisor.attempts)
        assertEquals(0L, supervisor.onFatal(20_000L), "清零无效状态后第一次仍立即重建")
    }

    @Test
    fun `可配置的重试次数与退避上限按参数生效`() {
        val supervisor = AudioLaneSupervisor(
            maxRebuilds = 5,
            baseDelayMillis = 300L,
            maxDelayMillis = 700L,
            resetAfterMillis = 1_000L,
        )

        val delays = (0 until 5).map { supervisor.onFatal(1_000L + it * 100L) }
        assertEquals(5, delays.size, "配置为可重建 5 次")
        assertEquals(0L, delays.first(), "第一次立即重建")
        assertTrue(delays.filterNotNull().all { it <= 700L }, "退避不超过 maxDelay：$delays")
        assertEquals(700L, delays.last(), "足够多次之后在 maxDelay 封顶")
        assertEquals(5, supervisor.attempts)
        assertNull(supervisor.onFatal(2_000L), "配置的重试次数用完返回 null")

        // 配置的静默期是 1_000ms：上次 fatal 在 1_400，999ms 不清零，满 1_000ms 清零。
        supervisor.onSound(1_400L + 999L)
        assertEquals(5, supervisor.attempts)
        supervisor.onSound(1_400L + 1_000L)
        assertEquals(0, supervisor.attempts)
        assertEquals(0L, supervisor.onFatal(3_000L))
    }

    @Test
    fun `大量重试时退避始终不超过上限`() {
        val supervisor = AudioLaneSupervisor(maxRebuilds = 30, baseDelayMillis = 500L, maxDelayMillis = 8_000L)
        val delays = (0 until 30).mapNotNull { supervisor.onFatal(it.toLong()) }
        assertEquals(30, delays.size)
        assertEquals(0L, delays.first())
        assertTrue(delays.all { it in 0..8_000L }, "所有退避都在 0..maxDelay 之内：$delays")
        assertEquals(8_000L, delays.last(), "足够多次之后停在 maxDelay")
        assertNull(supervisor.onFatal(100_000L))
    }
}
