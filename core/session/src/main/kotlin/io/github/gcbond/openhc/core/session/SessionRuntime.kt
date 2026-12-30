package io.github.gcbond.openhc.core.session

import java.io.Closeable

/**
 * 会话运行时对外控制接口。协议逻辑通过 [SessionLogic] 输入输出动作/事件，
 * 运行时负责调度、I/O 资源和失败收尾；[SocketRunner] 是当前实现。
 */
interface SessionHost : Closeable {
    val isTerminated: Boolean
    val failure: Throwable?

    fun start()

    fun stop()

    fun submit(task: (Long) -> List<SessionOutput>)

    fun awaitTermination(timeoutMillis: Long): Boolean
}

/**
 * 单条连接的异步写通道：协议线程只把字节投进有界队列，实际写入由通道所有者完成，
 * 写队列满或写入失败通过标准 I/O 错误事件回报，不阻塞协议线程。
 */
interface ChannelIo : Closeable {
    val isClosed: Boolean

    fun write(bytes: ByteArray)

    override fun close()
}

/** 可登记资源的统一生命周期句柄。 */
interface SessionResource : Closeable {
    val id: Int
    val isClosed: Boolean

    /** 正常收尾：允许先排空/发送完待发数据再关闭；默认等同 [close]。 */
    fun gracefulClose() = close()
}

/** 会话资源注册表：登记、查找、关闭并移除资源。 */
interface SessionResourceScope {
    val activeCount: Int

    fun <T : SessionResource> register(resource: T): T?

    fun find(id: Int): SessionResource?

    fun close(id: Int, graceful: Boolean = false)

    fun closeAll(graceful: Boolean = false)
}
