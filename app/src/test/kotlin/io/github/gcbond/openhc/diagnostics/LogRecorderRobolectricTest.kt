package io.github.gcbond.openhc.diagnostics

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gcbond.openhc.platform.log.Log
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.BufferedWriter
import java.io.IOException
import java.io.Writer
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.test.assertEquals
import kotlin.test.assertNull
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

    /**
     * 三条队列各自独立的配额：自己的普通日志 2000 行、错误级 200 行、系统 logcat 1000 行。
     * 超出配额的整批直接丢弃并计数（不截断消息），一条队列满了不影响另外两条的接收。
     */
    @Test
    fun ownSystemAndCriticalQueuesKeepSeparateQuotas() {
        val droppedBaseline = LogRecorder.droppedLines()
        val queueLock = privateField("queueLock").get(LogRecorder) as ReentrantLock
        queueLock.withLock {
            resetQueues()
            try {
                // 普通日志：正好 2000 行保留，第 2001 行起丢并计数。
                repeat(1_999) { enqueueOwn(listOf("own-$it")) }
                assertEquals(1_999, queued("queuedOwn").size)
                assertEquals(0, dropped("droppedOwn"))
                enqueueOwn(listOf("own-1999"))
                assertEquals(2_000, queued("queuedOwn").size)
                assertEquals(0, dropped("droppedOwn"))
                // 超出配额的多行消息整批丢弃，不截断半边。
                enqueueOwn(listOf("own-over-1", "own-over-2"))
                assertEquals(2_000, queued("queuedOwn").size)
                assertEquals(2, dropped("droppedOwn"))
                assertEquals(droppedBaseline + 2, LogRecorder.droppedLines(), "自己的日志丢弃 2 行要累计进 droppedLines")

                // 错误级日志走独立配额：普通队列已满时仍能保留 200 行。
                repeat(200) { enqueueOwn(listOf("critical-$it"), critical = true) }
                assertEquals(200, queued("queuedCritical").size)
                assertEquals(0, dropped("droppedCritical"))
                enqueueOwn(listOf("critical-over"), critical = true)
                assertEquals(200, queued("queuedCritical").size)
                assertEquals(1, dropped("droppedCritical"))
                assertEquals(2, dropped("droppedOwn"), "关键错误队列满了不影响普通队列的记账")
                assertEquals(droppedBaseline + 3, LogRecorder.droppedLines(), "关键错误丢弃 1 行也要累计")

                // 系统 logcat 日志独立配额 1000 行。
                repeat(1_000) { enqueueRaw("system-$it") }
                assertEquals(1_000, queued("queuedSystem").size)
                assertEquals(0, dropped("droppedSystem"))
                enqueueRaw("system-over")
                assertEquals(1_000, queued("queuedSystem").size)
                assertEquals(1, dropped("droppedSystem"))
                assertEquals(droppedBaseline + 4, LogRecorder.droppedLines(), "系统日志丢弃 1 行也要累计")
                assertEquals(200, queued("queuedCritical").size, "系统日志刷屏不挤掉关键错误")
                assertEquals(2_000, queued("queuedOwn").size, "系统日志刷屏不挤掉自己的日志")
            } finally {
                resetQueues()
            }
        }
    }

    /** 队列满丢弃的计数写进诊断日志，配额内的日志照常写出；写出后计数清零不重复报告。 */
    @Test
    fun droppedLinesAreReportedInTheWrittenLog() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        LogRecorder.start(context)
        val queueLock = privateField("queueLock").get(LogRecorder) as ReentrantLock
        val marker = "drop-summary-${System.nanoTime()}"
        val droppedBaseline = LogRecorder.droppedLines()
        queueLock.withLock {
            resetQueues()
            repeat(2_000) { enqueueOwn(listOf("$marker-$it")) }
            enqueueOwn(listOf("$marker-over"))
            assertEquals(1, dropped("droppedOwn"))
            assertEquals(droppedBaseline + 1, LogRecorder.droppedLines(), "丢弃行数累计值增加 1")
        }
        LogRecorder.flush()
        val text = LogRecorder.logFiles().joinToString("\n") { it.readText() }
        assertTrue(
            "丢了自己的 1 行、系统日志 0 行，其中关键错误 0 行" in text,
            "丢弃行数要汇总写进诊断日志",
        )
        assertTrue(marker in text, "配额内的日志仍要写出")
        queueLock.withLock { assertEquals(0, dropped("droppedOwn"), "写完一批后计数清零") }
    }

    /** 写盘/刷盘失败可观测（[LogRecorder.writeFailures]）：刷盘抛 IOException 加一，写行抛 IOException 加一并丢弃坏 writer。 */
    @Test
    fun writeFailuresAreCountedForFlushAndWriteErrors() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        LogRecorder.start(context)
        val writerField = privateField("writer")
        val failures = privateField("writeFailures").get(LogRecorder) as AtomicLong
        val queueLock = privateField("queueLock").get(LogRecorder) as ReentrantLock
        val fileLock = privateField("fileLock").get(LogRecorder)
        val baseline = failures.get()
        try {
            synchronized(fileLock) {
                // 刷盘失败：flush() 时底层 writer 抛 IOException，失败计数加一。
                queueLock.withLock { resetQueues() }
                val flushFailing = object : Writer() {
                    override fun write(cbuf: CharArray, off: Int, len: Int) = Unit
                    override fun flush() {
                        throw IOException("合成：刷盘失败")
                    }
                    override fun close() = Unit
                }
                writerField.set(LogRecorder, BufferedWriter(flushFailing))
                LogRecorder.flush()
                assertEquals(baseline + 1, LogRecorder.writeFailures(), "刷盘失败要记一次")

                // 写行失败：BufferedWriter 缓冲为 1，写一行立即触发底层 IOException；计数加一且丢掉坏 writer。
                val writeFailing = object : Writer() {
                    override fun write(cbuf: CharArray, off: Int, len: Int) {
                        throw IOException("合成：写入失败")
                    }
                    override fun flush() = Unit
                    override fun close() = Unit
                }
                writerField.set(LogRecorder, BufferedWriter(writeFailing, 1))
                queueLock.withLock { enqueueOwn(listOf("合成：要写失败的一行")) }
                LogRecorder.flush()
                assertEquals(baseline + 2, LogRecorder.writeFailures(), "写行失败要再记一次")
                assertNull(writerField.get(LogRecorder), "写入失败后丢掉坏的 writer，下一批重新打开")
            }
        } finally {
            synchronized(fileLock) {
                writerField.set(LogRecorder, null)
                queueLock.withLock { resetQueues() }
                failures.set(baseline)
            }
        }
    }

    private fun privateField(name: String) =
        LogRecorder::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun enqueueOwn(lines: List<String>, critical: Boolean = false) {
        val method = LogRecorder::class.java.getDeclaredMethod(
            "enqueueOwn", List::class.java, java.lang.Boolean.TYPE,
        ).apply { isAccessible = true }
        method.invoke(LogRecorder, lines, critical)
    }

    private fun enqueueRaw(line: String) {
        val method = LogRecorder::class.java.getDeclaredMethod("enqueueRaw", String::class.java)
            .apply { isAccessible = true }
        method.invoke(LogRecorder, line)
    }

    private fun queued(name: String): List<*> = privateField(name).get(LogRecorder) as List<*>

    private fun dropped(name: String): Int = privateField(name).getInt(LogRecorder)

    private fun resetQueues() {
        privateField("queuedOwn").set(LogRecorder, ArrayList<String>())
        privateField("queuedSystem").set(LogRecorder, ArrayList<String>())
        privateField("queuedCritical").set(LogRecorder, ArrayList<String>())
        privateField("droppedOwn").setInt(LogRecorder, 0)
        privateField("droppedSystem").setInt(LogRecorder, 0)
        privateField("droppedCritical").setInt(LogRecorder, 0)
    }
}
