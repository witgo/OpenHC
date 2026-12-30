package io.github.gcbond.openhc.audio

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gcbond.openhc.core.common.diag.LogLimiter
import io.github.gcbond.openhc.core.dmsdp.audio.AudioEvent
import io.github.gcbond.openhc.core.dmsdp.audio.CarAudioFocus
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 声音出口的事件日志限频（[AudioOutput]）：同一类音频事件 1 秒内只记一条，放行时附上省略条数；
 * 不同事件类各自限频，互不影响。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AudioOutputTest {

    private lateinit var context: Context
    private lateinit var output: AudioOutput

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ShadowLog.clear()
        output = AudioOutput(context, 7) { }
    }

    @After
    fun tearDown() {
        output.close()
    }

    @Test
    fun sameEventTypeLogIsThrottledAndReportsSuppressedCount() {
        val event = AudioEvent.Note(null, "合成音频事件")
        output.onAudioEvent(event)
        output.onAudioEvent(event)
        val first = audioLogs("合成音频事件")
        assertEquals(1, first.size, "同类事件 1 秒内只记一条：${first.joinToString("\n") { it.msg }}")
        assertTrue("合成音频事件" in first.single().msg)
        assertFalse("省略" in first.single().msg, "首次放行没有省略说明")

        // 不同事件类各自限频：限频窗口内另一类事件照常记录。
        output.onAudioEvent(AudioEvent.CarFocusSent(CarAudioFocus.GAINED))
        assertEquals(1, audioLogs("已告诉手机").size, "不同事件类不受同类限频影响")

        expireLimiter()
        output.onAudioEvent(event)
        val logs = audioLogs("合成音频事件")
        assertEquals(2, logs.size, logs.joinToString("\n") { it.msg })
        assertTrue("合成音频事件" in logs.last().msg)
        assertTrue("（此前同类音频事件省略 1 条）" in logs.last().msg, logs.last().msg)
    }

    private fun audioLogs(marker: String) =
        ShadowLog.getLogsForTag("OpenHC-Audio").filter { marker in it.msg }

    private fun expireLimiter() {
        val limiter = AudioOutput::class.java.getDeclaredField("eventLogLimiter")
            .apply { isAccessible = true }
            .get(output) as LogLimiter
        val buckets = LogLimiter::class.java.getDeclaredField("buckets")
            .apply { isAccessible = true }
            .get(limiter) as Map<*, *>
        for (bucket in buckets.values) {
            bucket!!.javaClass.getDeclaredField("nextAt").apply { isAccessible = true }.setLong(bucket, 0L)
        }
    }
}
