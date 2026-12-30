package io.github.gcbond.openhc.audio

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gcbond.openhc.core.common.diag.LogLimiter
import io.github.gcbond.openhc.core.dmsdp.audio.MicEvent
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 车机麦克风入口（[MicInput]）的线程与事件日志：worker 线程是守护线程；
 * 同一类麦克风事件 1 秒内只记一条，放行时附上省略条数。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MicInputTest {

    private lateinit var context: Context
    private lateinit var mic: MicInput

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ShadowLog.clear()
        mic = MicInput(context, 11)
    }

    @After
    fun tearDown() {
        mic.close()
    }

    @Test
    fun workerThreadIsDaemon() {
        val worker = MicInput::class.java.getDeclaredField("worker")
            .apply { isAccessible = true }
            .get(mic) as ExecutorService
        val daemon = worker.submit(Callable { Thread.currentThread().isDaemon }).get(2, TimeUnit.SECONDS)
        assertTrue(daemon, "麦克风后台线程必须是守护线程")
    }

    @Test
    fun sameMicEventLogIsThrottledAndReportsSuppressedCount() {
        val event = MicEvent.Note(null, "合成麦克风事件")
        mic.onMicEvent(event)
        mic.onMicEvent(event)
        val first = micLogs()
        assertEquals(1, first.size, "同类事件 1 秒内只记一条：${first.joinToString("\n") { it.msg }}")
        assertTrue("合成麦克风事件" in first.single().msg)
        assertFalse("省略" in first.single().msg, "首次放行没有省略说明")

        expireLimiter()
        mic.onMicEvent(event)
        val logs = micLogs()
        assertEquals(2, logs.size, logs.joinToString("\n") { it.msg })
        assertTrue("合成麦克风事件" in logs.last().msg)
        assertTrue("（此前同类麦克风事件省略 1 条）" in logs.last().msg, logs.last().msg)
    }

    private fun micLogs() =
        ShadowLog.getLogsForTag("OpenHC-Mic").filter { "合成麦克风事件" in it.msg }

    private fun expireLimiter() {
        val limiter = MicInput::class.java.getDeclaredField("eventLogLimiter")
            .apply { isAccessible = true }
            .get(mic) as LogLimiter
        val buckets = LogLimiter::class.java.getDeclaredField("buckets")
            .apply { isAccessible = true }
            .get(limiter) as Map<*, *>
        for (bucket in buckets.values) {
            bucket!!.javaClass.getDeclaredField("nextAt").apply { isAccessible = true }.setLong(bucket, 0L)
        }
    }
}
