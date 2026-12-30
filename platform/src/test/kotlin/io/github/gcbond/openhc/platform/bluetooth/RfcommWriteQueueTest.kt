package io.github.gcbond.openhc.platform.bluetooth

import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/** 有界 RFCOMM 写队列：容量上限、关闭标记与并发写/关的先后关系。 */
class RfcommWriteQueueTest {

    /**
     * 用例描述：容量小于 1 非法
     * Given：容量 0
     * When：构造 RfcommWriteQueue(0)
     * Then：抛 IllegalArgumentException
     */
    @Test
    fun invalidCapacityRejected() {
        assertFailsWith<IllegalArgumentException> { RfcommWriteQueue(0) }
    }

    /**
     * 用例描述：队列满时拒绝写入，已有元素顺序不被破坏
     * Given：容量 2 的队列，已入队 [1]、[2]
     * When：再 offer [3]
     * Then：返回 false；take() 依次取回 [1]、[2]，无多余元素
     */
    @Test
    fun offerKeepsOrderAndRejectsWhenFull() {
        val queue = RfcommWriteQueue(2)

        assertTrue(queue.offer(byteArrayOf(1)))
        assertTrue(queue.offer(byteArrayOf(2)))
        assertFalse(queue.offer(byteArrayOf(3)), "容量 2 已满，第三次写入必须被拒绝")

        assertContentEquals(byteArrayOf(1), takeWithin(queue) as ByteArray)
        assertContentEquals(byteArrayOf(2), takeWithin(queue) as ByteArray)
        assertTakeBlocks(queue)
    }

    /**
     * 用例描述：关闭后不再接受新字节
     * Given：容量 4 的队列，已入队 [1]，随后 close()
     * When：offer [2]
     * Then：返回 false；take() 先取回 [1] 再取回 CLOSE
     */
    @Test
    fun offerAfterCloseRejected() {
        val queue = RfcommWriteQueue(4)
        assertTrue(queue.offer(byteArrayOf(1)))
        assertTrue(queue.close())
        assertTrue(queue.isClosed)

        assertFalse(queue.offer(byteArrayOf(2)), "关闭后的写入必须被拒绝")

        assertContentEquals(byteArrayOf(1), takeWithin(queue) as ByteArray)
        assertSame(RfcommWriteQueue.CLOSE, takeWithin(queue))
    }

    /**
     * 用例描述：关闭标记排在已入队字节之后
     * Given：容量 4 的队列，已入队 [1]、[2]
     * When：调用 close()
     * Then：take() 依次返回 [1]、[2]、CLOSE，之后队列不再有元素
     */
    @Test
    fun closeMarkerAfterQueuedBytes() {
        val queue = RfcommWriteQueue(4)
        assertTrue(queue.offer(byteArrayOf(1)))
        assertTrue(queue.offer(byteArrayOf(2)))
        assertTrue(queue.close())

        assertContentEquals(byteArrayOf(1), takeWithin(queue) as ByteArray)
        assertContentEquals(byteArrayOf(2), takeWithin(queue) as ByteArray)
        assertSame(RfcommWriteQueue.CLOSE, takeWithin(queue))
        assertTakeBlocks(queue)
    }

    /**
     * 用例描述：重复关闭返回 false
     * Given：容量 2 的空队列，第一次 close() 成功
     * When：再次调用 close()
     * Then：第二次返回 false；isClosed 为 true；队列中只有一个 CLOSE
     */
    @Test
    fun duplicateCloseRejected() {
        val queue = RfcommWriteQueue(2)

        assertTrue(queue.close())
        assertFalse(queue.close(), "重复 close 必须返回 false")
        assertTrue(queue.isClosed)
        assertSame(RfcommWriteQueue.CLOSE, takeWithin(queue))
        assertTakeBlocks(queue)
    }

    /**
     * 用例描述：队列满时关闭标记入队失败但不扩容
     * Given：容量 1 的队列，已入队 [1]（满）
     * When：调用 close()
     * Then：close 返回 false；isClosed 为 true；offer 被拒绝；take 仅能取回 [1]，之后阻塞
     */
    @Test
    fun closeWhenFullReturnsFalse() {
        val queue = RfcommWriteQueue(1)
        assertTrue(queue.offer(byteArrayOf(1)))

        assertFalse(queue.close(), "满队列放不下 CLOSE 标记，close 必须返回 false")
        assertTrue(queue.isClosed)
        assertFalse(queue.offer(byteArrayOf(2)))

        assertContentEquals(byteArrayOf(1), takeWithin(queue) as ByteArray)
        assertTakeBlocks(queue)
    }

    /**
     * 用例描述：多线程并发 close 仅一个成功
     * Given：容量 8 的空队列，8 个线程同时等待后调用 close()
     * When：同时放行全部线程
     * Then：恰好一个 close 返回 true，其余返回 false；队列中只有一个 CLOSE
     */
    @Test
    fun concurrentCloseOnlyOneSucceeds() {
        val queue = RfcommWriteQueue(8)
        val threadCount = 8
        val gate = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(threadCount)
        try {
            val futures: List<Future<Boolean>> = (1..threadCount).map {
                executor.submit<Boolean> {
                    gate.await(5, TimeUnit.SECONDS)
                    queue.close()
                }
            }
            gate.countDown()

            val results = futures.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, results.count { it }, "并发 close 只能有一个成功: $results")
            assertTrue(queue.isClosed)

            assertSame(RfcommWriteQueue.CLOSE, takeWithin(queue))
            assertTakeBlocks(queue)
        } finally {
            executor.shutdownNow()
        }
    }

    /**
     * 用例描述：多线程写入与关闭并发时，关闭后的字节不出现在 CLOSE 之前
     * Given：容量 256 的队列，4 个写线程各自先写 25 块数据（值 0..99）
     * When：等全部预写完成后主线程 close()，再放行写线程尝试写入关闭后数据（值 127）
     * Then：close 返回 true；关闭后所有 offer 返回 false；take 先按各线程顺序取回 100 块预写数据，
     *       再取回 CLOSE；取回序列中没有 127，CLOSE 之后无剩余元素
     */
    @Test
    fun concurrentWritersNoByteAfterClose() {
        val writerCount = 4
        val perWriter = 25
        val postCloseAttempts = 10
        val preTotal = writerCount * perWriter
        val capacity = 256
        val queue = RfcommWriteQueue(capacity)

        val startGate = CountDownLatch(1)
        val preDone = CountDownLatch(writerCount)
        val closeGate = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(writerCount)
        try {
            val futures: List<Future<WriterResult>> = (0 until writerCount).map { id ->
                executor.submit<WriterResult> {
                    val accepted = mutableListOf<Int>()
                    check(startGate.await(5, TimeUnit.SECONDS))
                    for (i in 0 until perWriter) {
                        val value = id * perWriter + i
                        if (queue.offer(byteArrayOf(value.toByte()))) {
                            accepted.add(value)
                        }
                    }
                    preDone.countDown()
                    check(closeGate.await(5, TimeUnit.SECONDS))
                    val postResults = (0 until postCloseAttempts).map {
                        queue.offer(byteArrayOf(127))
                    }
                    WriterResult(id, accepted, postResults)
                }
            }
            startGate.countDown()
            assertTrue(preDone.await(5, TimeUnit.SECONDS), "预写阶段未在限时内完成")

            assertTrue(queue.close(), "队列未满，第一次 close 必须成功")
            closeGate.countDown()

            val results = futures.map { it.get(5, TimeUnit.SECONDS) }
            for (result in results) {
                val expected = (result.id * perWriter until (result.id + 1) * perWriter).toList()
                assertEquals(expected, result.accepted, "写线程 ${result.id} 的预写应全部成功且顺序保持")
                assertTrue(
                    result.postResults.all { !it },
                    "关闭后写线程 ${result.id} 的所有 offer 必须返回 false",
                )
            }

            val nextIndexByWriter = IntArray(writerCount)
            var takenPre = 0
            while (takenPre < preTotal) {
                val item = takeWithin(queue)
                assertTrue(item is ByteArray, "CLOSE 之前只能出现字节块，实际第 $takenPre 项为 $item")
                val value = item[0].toInt() and 0xFF
                assertTrue(value != 127, "关闭后写入的字节不得出现在 CLOSE 之前")
                val writerId = value / perWriter
                val index = value % perWriter
                assertTrue(writerId in 0 until writerCount, "取到非法字节值 $value")
                assertEquals(nextIndexByWriter[writerId], index, "写线程 $writerId 的字节顺序被打乱")
                nextIndexByWriter[writerId] = index + 1
                takenPre++
            }
            assertTrue(nextIndexByWriter.all { it == perWriter }, "每个写线程的预写字节都应被取回")

            assertSame(RfcommWriteQueue.CLOSE, takeWithin(queue))
            assertTakeBlocks(queue)
        } finally {
            executor.shutdownNow()
        }
    }

    private data class WriterResult(
        val id: Int,
        val accepted: List<Int>,
        val postResults: List<Boolean>,
    )

    /** 带超时地取下一项，避免被测实现缺漏时测试无限阻塞。 */
    private fun takeWithin(queue: RfcommWriteQueue, timeoutMs: Long = 5_000): Any {
        val executor: ExecutorService = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<Any> { queue.take() }
            return try {
                future.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                future.cancel(true)
                fail("take() 在 ${timeoutMs}ms 内没有返回")
            }
        } finally {
            executor.shutdownNow()
        }
    }

    /** 断言队列当前没有可取元素：take() 在限定时间内阻塞不返回。 */
    private fun assertTakeBlocks(queue: RfcommWriteQueue, timeoutMs: Long = 200) {
        val executor: ExecutorService = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<Any> { queue.take() }
            assertFailsWith<TimeoutException> { future.get(timeoutMs, TimeUnit.MILLISECONDS) }
            future.cancel(true)
        } finally {
            executor.shutdownNow()
        }
    }
}
