package io.github.gcbond.openhc.diagnostics

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gcbond.openhc.platform.log.Log
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Robolectric 下验证诊断记录器的文件/队列基础行为：启动后自己的日志经队列由后台线程写入私有目录文件，
 * flush 能把队列排空并落盘；错误级日志走独立配额不丢。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LogRecorderRobolectricTest {

    @Test
    fun startAndFlushPersistQueuedOwnLogs() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val marker = "diagnostic-marker-${System.nanoTime()}"
        LogRecorder.start(context)
        // 目录和文件由后台线程首次使用时创建；flush 会同步打开并写出队列。
        Log.i("OpenHC-Test", marker)
        Log.w("OpenHC-Test", "$marker-warn")
        Log.e("OpenHC-Test", "$marker-error")
        LogRecorder.flush()

        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            val files = LogRecorder.logFiles()
            val current = files.firstOrNull { it.name == LogRecorder.CURRENT }
            if (current != null && current.isFile && marker in current.readText()) break
            Thread.sleep(10)
        }
        val files = LogRecorder.logFiles()
        assertTrue(files.isNotEmpty(), "启动并写入后应有诊断日志文件")
        val text = files.joinToString("\n") { it.readText() }
        assertTrue(marker in text, "普通日志应写入文件")
        assertTrue("$marker-warn" in text, "警告日志应写入文件")
        assertTrue("$marker-error" in text, "错误日志应写入独立配额并写入文件")
        assertTrue(text.contains("OpenHC 诊断记录"), "启动标记应一并写入")
        assertEquals(0L, LogRecorder.writeFailures(), "正常写入不应记录写盘失败")
    }
}
