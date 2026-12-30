package io.github.gcbond.openhc.platform.bluetooth

import java.util.concurrent.ArrayBlockingQueue

/**
 * RFCOMM 写队列：有界、拒绝关闭后的写入，关闭标记只入队一次。
 * 写线程顺序取队首，遇到 [CLOSE] 结束；容量满时写入被丢弃，由调用方报告。
 */
internal class RfcommWriteQueue(private val capacity: Int) {
    init {
        require(capacity >= 1) { "capacity 至少 1" }
    }

    private val lock = Any()
    private val queue = ArrayBlockingQueue<Any>(capacity)
    private var closed = false

    /** 入队一块要写的字节；已关闭返回 false（由调用方按关闭静默忽略），队列满返回 false（由调用方报告丢弃）。 */
    fun offer(bytes: ByteArray): Boolean = synchronized(lock) {
        if (closed) return false
        queue.offer(bytes)
    }

    /** 标记关闭并把关闭标记排到队尾；重复调用返回 false。队列满时关闭标记入不了队，由调用方兜底关闭连接。 */
    fun close(): Boolean = synchronized(lock) {
        if (closed) return false
        closed = true
        queue.offer(CLOSE)
    }

    val isClosed: Boolean get() = synchronized(lock) { closed }

    /** 阻塞取下一项；返回 ByteArray 或 [CLOSE]。 */
    fun take(): Any = queue.take()

    companion object {
        val CLOSE: Any = Any()
    }
}
