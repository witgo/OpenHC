package io.github.gcbond.openhc.core.session

import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 用 java.net 阻塞 I/O 执行 [SessionLogic] 给出的动作，安卓和电脑通用（不引用安卓类）。
 *
 * 线程：
 * - 一个**协议线程**：会话的所有方法、全部写操作、事件回调都在这个线程上串行执行；
 * - 每个监听、连接、UDP socket 一个线程：监听线程 accept 到连接后就接着当这条连接的读线程，
 *   连接线程 connect 成功后同样接着读。读到的数据经队列交给协议线程。
 * - 每个监听只接受一条连接；之后监听仍开着（端口留着，不被系统分给别的监听），另起一个线程把再连进来的立刻关掉并记日志，
 *   免得对端以为连上了、却一直没人理。
 *
 * 读缓冲：每条连接固定几块缓冲轮流用，协议线程处理完一块才还回去，不为每次读另外分配或复制；
 * 协议线程跟不上时读线程会停下来等，由 TCP 自己做流控，内存有上限。
 *
 * 关闭顺序：会话结束时自己会按层由上到下输出关闭动作（见 [ReceiverSession]），执行器照做；
 * 之后协议线程再把还没关的资源按创建的反序关掉（正常情况下已经没有了），等所有线程退出，才算结束。
 * [close] 先请会话正常收尾，超时（例如某次写被对端卡住）就从调用线程直接关掉全部 socket。
 *
 * 用法：`start()` 之后，用 [stop] 请求结束（非阻塞），[awaitTermination] 等结束；或者直接 [close]。
 */
class SocketRunner(
    private val session: SessionLogic,
    /** 会话事件，在协议线程上回调；回调里不要阻塞太久，抛出的异常只记日志。 */
    private val events: (SessionEvent) -> Unit,
    private val options: Options = Options(),
) : SessionHost {

    class Options(
        /** 主动连接的超时（毫秒）。 */
        val connectTimeoutMillis: Int = 3_000,
        /** 每块读缓冲的大小。 */
        val readBufferBytes: Int = 64 * 1024,
        /** 每条连接轮流使用的读缓冲块数。 */
        val buffersPerConnection: Int = 2,
        val listenBacklog: Int = 4,
        /** 协议线程消息队列容量；满了以后生产者等待（有界反压）。 */
        val inputQueueCapacity: Int = 8_192,
        /** 每条连接写队列容量（块）；满了按写失败处理，不阻塞协议线程。 */
        val writeQueueCapacity: Int = 256,
        /** [close] 等会话正常收尾的时间，以及收尾后等各线程退出的时间（毫秒）。 */
        val stopGraceMillis: Long = 3_000,
        /** 线程名前缀。 */
        val threadName: String = "openhc-session",
        /** 执行器自己的诊断日志（不含收发的内容）。 */
        val log: (String) -> Unit = {},
        /**
         * 每个线程开始时在该线程上调一次：协议线程传 null，各连接的读线程传它的通道。调用方可以在这里按通道调线程优先级
         * （本模块不引用安卓类）。抛出的异常忽略。
         */
        val onThreadStart: (SessionChannel?) -> Unit = {},
    ) {
        init {
            require(connectTimeoutMillis > 0) { "connectTimeoutMillis 必须为正" }
            require(readBufferBytes >= 1024) { "readBufferBytes 至少 1024" }
            require(buffersPerConnection >= 1) { "buffersPerConnection 至少 1" }
            require(listenBacklog >= 1) { "listenBacklog 至少 1" }
            require(inputQueueCapacity >= 1) { "inputQueueCapacity 至少 1" }
            require(writeQueueCapacity >= 1) { "writeQueueCapacity 至少 1" }
            require(stopGraceMillis > 0) { "stopGraceMillis 必须为正" }
        }
    }

    private sealed class Input {
        class Accepted(val id: Int, val remoteHost: String) : Input()
        class Connected(val id: Int) : Input()
        class Data(val id: Int, val buffer: ByteArray, val length: Int, val pool: BufferPool) : Input()
        class Datagram(val id: Int, val buffer: ByteArray, val length: Int, val pool: BufferPool) : Input()
        class Closed(val id: Int) : Input()
        class Failed(val id: Int, val message: String) : Input()
        class Task(val block: (Long) -> List<SessionOutput>) : Input()
        object Stop : Input()
    }

    /** 一条连接写队列里的元素：普通字节块或正常关闭标记。 */
    private sealed class Outbound {
        class Bytes(val bytes: ByteArray) : Outbound()
        object Close : Outbound()
    }

    /** 一条连接的读缓冲：固定几块轮流用。 */
    private class BufferPool(count: Int, size: Int) {
        private val free = ArrayBlockingQueue<ByteArray>(count)

        init {
            repeat(count) { free.add(ByteArray(size)) }
        }

        /** 等一块空闲缓冲；资源已关闭时返回 null。 */
        fun take(closed: AtomicBoolean): ByteArray? {
            while (!closed.get()) {
                val buffer = try {
                    free.poll(POOL_WAIT_MILLIS, TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    return null
                }
                if (buffer != null) return buffer
            }
            return null
        }

        fun give(buffer: ByteArray) {
            free.offer(buffer)
        }
    }

    private abstract class Resource(override val id: Int) : SessionResource {
        /** 先置位再关 socket：读线程据此知道异常是本机关闭造成的，不再上报。 */
        val closed = AtomicBoolean(false)

        override val isClosed: Boolean get() = closed.get()

        override fun close() {
            if (closed.compareAndSet(false, true)) closeSocket()
        }

        override fun gracefulClose() = close()

        protected abstract fun closeSocket()
    }

    private class ListenerResource(id: Int, val server: ServerSocket) : Resource(id) {
        override fun closeSocket() = closeQuietly(server)
    }

    private class ConnectionResource(
        id: Int,
        val channel: SessionChannel,
        val socket: Socket,
        buffers: Int,
        size: Int,
        writeQueueCapacity: Int,
    ) : Resource(id) {
        val pool = BufferPool(buffers, size)
        val writeQueue = ArrayBlockingQueue<Outbound>(writeQueueCapacity)

        @Volatile
        var writerStarted = false
        @Volatile
        var graceful = false

        override fun closeSocket() {
            writeQueue.offer(Outbound.Close)
            closeQuietly(socket)
        }

        override fun gracefulClose() {
            if (closed.get()) return
            graceful = true
            if (!writeQueue.offer(Outbound.Close)) close()
        }
    }

    private class UdpResource(id: Int, val socket: DatagramSocket, buffers: Int, size: Int) : Resource(id) {
        val pool = BufferPool(buffers, size)

        /** 经 connect 的 socket 发送时复用的数据报（只在协议线程上用）。 */
        val sendPacket = DatagramPacket(ByteArray(0), 0)

        /** 不 connect、逐包指定目标时复用的数据报和上次解析出的目标地址（只在协议线程上用）。 */
        val sendToPacket = DatagramPacket(ByteArray(0), 0)
        var targetHost: String? = null
        var targetPort = -1
        var targetAddress: InetSocketAddress? = null

        override fun closeSocket() = closeQuietly(socket)
    }

    /** 运行态快照（诊断/监控用）：资源与线程数、输入/写队列深度、丢弃与回调失败计数。 */
    class Snapshot(
        val activeResources: Int,
        val closingConnections: Int,
        val aliveThreads: Int,
        val inputQueueDepth: Int,
        val inputQueueCapacity: Int,
        val pendingWrites: Int,
        val writeQueueCapacity: Int,
        val droppedInputs: Long,
        val writeQueueDrops: Long,
        val callbackFailures: Long,
        val extraConnectionsRejected: Long,
    ) {
        override fun toString(): String =
            "执行器[资源=$activeResources，收尾中=${closingConnections}，线程=$aliveThreads，" +
                "输入队列=$inputQueueDepth/$inputQueueCapacity，待写=$pendingWrites/$writeQueueCapacity，" +
                "输入丢弃=$droppedInputs，写队列丢弃=$writeQueueDrops，回调失败=$callbackFailures，" +
                "拒绝多余连接=$extraConnectionsRejected]"
    }

    private val queue = ArrayBlockingQueue<Input>(options.inputQueueCapacity)
    private val droppedInputs = AtomicLong()
    private val writeQueueDrops = AtomicLong()
    private val callbackFailures = AtomicLong()
    private val extraConnectionsRejected = AtomicLong()

    /** 协议线程还在接收外部输入；收尾后置 false，避免生产者无限等待有界队列。 */
    @Volatile
    private var acceptingInputs = true

    /** 收到停止请求；即使有界队列满未能投进 Input.Stop，协议线程也会看到。 */
    private val stopRequested = AtomicBoolean(false)
    private var stopHandled = false

    /** 同步动作的结果（监听开好、写失败等），在当前这批动作执行完后、处理下一个外部输入之前交给会话。只在协议线程上用。 */
    private val immediate = java.util.ArrayDeque<() -> List<SessionOutput>>()

    private val lock = Any()
    private val resources = LinkedHashMap<Int, Resource>()
    private val closingConnections = ArrayList<ConnectionResource>()
    private val threads = ArrayList<Thread>()
    private var closingAll = false
    private var started = false

    @Volatile
    private var loopThread: Thread? = null

    /** [close] 等不到正常收尾时置位：协议线程不再等会话结束，直接退出。 */
    @Volatile
    private var abandoned = false
    private val terminated = CountDownLatch(1)

    /** 协议线程因意外异常结束时的异常（会话自己的错误不算，那些以 [SessionEvent.Ended] 结束）。 */
    @Volatile
    override var failure: Throwable? = null
        private set

    /** 当前运行态快照；任意线程可调用，只读计数和队列深度，不阻塞协议线程。 */
    fun snapshot(): Snapshot {
        val active: Int
        val closing: Int
        val alive: Int
        val pending: Int
        val writeCapacity: Int
        synchronized(lock) {
            active = resources.size
            closing = closingConnections.size
            val connections = resources.values.filterIsInstance<ConnectionResource>() + closingConnections
            pending = connections.sumOf { it.writeQueue.size }
            writeCapacity = connections.size * options.writeQueueCapacity
            alive = threads.count { it.isAlive } + if (loopThread?.isAlive == true) 1 else 0
        }
        return Snapshot(
            activeResources = active,
            closingConnections = closing,
            aliveThreads = alive,
            inputQueueDepth = queue.size,
            inputQueueCapacity = options.inputQueueCapacity,
            pendingWrites = pending,
            writeQueueCapacity = writeCapacity,
            droppedInputs = droppedInputs.get(),
            writeQueueDrops = writeQueueDrops.get(),
            callbackFailures = callbackFailures.get(),
            extraConnectionsRejected = extraConnectionsRejected.get(),
        )
    }

    override val isTerminated: Boolean get() = terminated.count == 0L && loopThread?.isAlive != true

    /** 启动协议线程；会话的 [SessionLogic.start] 在协议线程上调用。只能调用一次。 */
    override fun start() {
        synchronized(lock) {
            check(!started) { "start 只能调用一次" }
            started = true
        }
        val thread = Thread({
            threadStarted(null)
            runLoop()
        }, options.threadName)
        thread.isDaemon = true
        loopThread = thread
        thread.start()
    }

    /** 请求本机结束会话（会话按协议收尾）。不阻塞，可以从任何线程调用、重复调用。 */
    override fun stop() {
        stopRequested.set(true)
        queue.offer(Input.Stop)
    }

    /** 在协议线程上执行 [task]（例如 `session.sendInput(…)`），执行它返回的动作。参数是当前单调时钟毫秒。 */
    override fun submit(task: (Long) -> List<SessionOutput>) {
        post(Input.Task(task))
    }

    /** 等协议线程结束（全部资源已关闭、全部线程已退出）。 */
    override fun awaitTermination(timeoutMillis: Long): Boolean {
        if (timeoutMillis <= 0) return isTerminated
        val start = System.nanoTime()
        if (!terminated.await(timeoutMillis, TimeUnit.MILLISECONDS)) return false
        // finally 发出信号后，协议线程还要退出 run()。只用剩余预算等它，避免 join(0) 无限等待。
        val thread = loopThread ?: return true
        val remaining = TimeUnit.MILLISECONDS.toNanos(timeoutMillis) - (System.nanoTime() - start)
        if (remaining > 0 && thread.isAlive) TimeUnit.NANOSECONDS.timedJoin(thread, remaining)
        return !thread.isAlive
    }

    /**
     * 结束并等待：先 [stop] 请会话正常收尾；[Options.stopGraceMillis] 内没结束，就从当前线程直接关掉全部 socket
     * （卡住的写随之失败），再等一次。在协议线程上（例如事件回调里）调用时只请求结束、不等待。
     */
    override fun close() {
        synchronized(lock) {
            if (!started) {
                started = true
                terminated.countDown()
                return
            }
        }
        stop()
        if (Thread.currentThread() === loopThread) return
        if (awaitTermination(options.stopGraceMillis)) return
        options.log("会话没有按时结束，强制关闭全部连接")
        abandoned = true
        acceptingInputs = false
        forceCloseAll()
        queue.offer(Input.Stop)
        if (!awaitTermination(options.stopGraceMillis)) options.log("强制关闭后协议线程仍未结束")
    }

    // ---------------- 协议线程 ----------------

    private fun runLoop() {
        try {
            execute(session.start(now()))
            drainImmediate()
            while (!session.isEnded && !abandoned) {
                if (stopRequested.get() && !stopHandled) {
                    stopHandled = true
                    execute(session.stop(now()))
                    drainImmediate()
                    continue
                }
                val input = queue.poll(waitMillis(), TimeUnit.MILLISECONDS)
                if (abandoned) break
                if (input != null) {
                    if (input === Input.Stop) {
                        if (stopHandled) continue
                        stopHandled = true
                    }
                    dispatch(input)
                }
                drainImmediate()
                val due = session.nextTickAtMillis
                if (!session.isEnded && due != null) {
                    val now = now()
                    if (now >= due) {
                        execute(session.onTick(now))
                        drainImmediate()
                    }
                }
            }
        } catch (t: Throwable) {
            failure = t
            options.log("协议线程意外结束：${describe(t)}")
            finishAfterFailure(t)
        } finally {
            acceptingInputs = false
            drainQueuedInputs()
            closeOpenResources()
            joinThreads()
            forceCloseAll()
            joinThreads(SHUTDOWN_JOIN_MILLIS)
            terminated.countDown()
        }
    }

    /** 协议线程遇到未预期异常时，尽量让会话走正常收尾并保证消费者收到 Ended。 */
    private fun finishAfterFailure(t: Throwable) {
        if (!session.isEnded) {
            try {
                execute(session.stop(now()))
                drainImmediate()
            } catch (e: Throwable) {
                options.log("失败收尾时又出错：${describe(e)}")
            }
        }
        if (!session.isEnded) {
            deliver(SessionEvent.Diagnostic(SessionLayer.SESSION, "协议线程内部错误：${describe(t)}"))
            deliver(SessionEvent.Ended(EndReason.InternalError(describe(t))))
        }
    }

    private fun waitMillis(): Long {
        val due = session.nextTickAtMillis ?: return IDLE_WAIT_MILLIS
        return (due - now()).coerceIn(0, IDLE_WAIT_MILLIS)
    }

    private fun dispatch(input: Input) {
        when (input) {
            is Input.Accepted -> execute(session.onAccepted(input.id, input.remoteHost, now()))
            is Input.Connected -> execute(session.onConnected(input.id, now()))
            is Input.Data -> {
                val outputs = try {
                    session.onData(input.id, input.buffer, 0, input.length, now())
                } finally {
                    input.pool.give(input.buffer)
                }
                execute(outputs)
            }
            is Input.Datagram -> {
                val outputs = try {
                    session.onDatagram(input.id, input.buffer, 0, input.length, now())
                } finally {
                    input.pool.give(input.buffer)
                }
                execute(outputs)
            }
            is Input.Closed -> execute(session.onClosed(input.id, now()))
            is Input.Failed -> execute(session.onIoError(input.id, input.message, now()))
            is Input.Task -> execute(runTask(input.block))
            Input.Stop -> execute(session.stop(now()))
        }
    }

    /**
     * 外部线程投进来的任务（触摸、媒体键、音频焦点、麦克风等）在协议线程上执行。
     * 单个任务抛异常只记录并发出诊断，不能把整条协议线程拖垮（否则投屏、声音、网络会一起断）。
     */
    private fun runTask(block: (Long) -> List<SessionOutput>): List<SessionOutput> = try {
        block(now())
    } catch (e: Exception) {
        val message = "协议线程任务执行出错：${describe(e)}"
        options.log(message)
        deliver(SessionEvent.Diagnostic(SessionLayer.SESSION, message))
        emptyList()
    }

    private fun drainImmediate() {
        while (immediate.isNotEmpty() && !session.isEnded && !abandoned) {
            execute(immediate.removeFirst().invoke())
        }
        immediate.clear()
    }

    private fun execute(outputs: List<SessionOutput>) {
        for (output in outputs) {
            when (output) {
                is SessionAction.Listen -> listen(output)
                is SessionAction.Connect -> connect(output)
                is SessionAction.BindTcp -> bindTcp(output)
                is SessionAction.ConnectBound -> connectBound(output)
                is SessionAction.Write -> write(output)
                is SessionAction.Close -> closeResource(output.id)
                is SessionAction.OpenUdp -> openUdp(output)
                is SessionAction.BindUdp -> bindUdp(output)
                is SessionAction.SendDatagram -> sendDatagram(output)
                is SessionAction.SendDatagramTo -> sendDatagramTo(output)
                is SessionEvent -> deliver(output)
            }
        }
    }

    private fun deliver(event: SessionEvent) {
        try {
            events(event)
        } catch (e: Exception) {
            callbackFailures.incrementAndGet()
            options.log("事件回调抛出异常（${describe(e)}），已忽略")
        }
    }

    private fun listen(action: SessionAction.Listen) {
        val server = ServerSocket()
        try {
            server.reuseAddress = true
            server.bind(InetSocketAddress(InetAddress.getByName(action.host), action.port), options.listenBacklog)
        } catch (e: IOException) {
            closeQuietly(server)
            val message = "在 ${action.host}:${action.port} 开监听失败：${describe(e)}"
            immediate.add { session.onIoError(action.id, message, now()) }
            return
        }
        val listener = ListenerResource(action.id, server)
        val thread = newThread(action.channel, action.id) { acceptLoop(listener, action) }
        if (!register(listener, thread)) {
            closeQuietly(server)
            return
        }
        thread.start()
        val port = server.localPort
        immediate.add { session.onListening(action.id, port, now()) }
    }

    private fun connect(action: SessionAction.Connect) {
        val socket = Socket()
        val connection = ConnectionResource(
            action.id,
            action.channel,
            socket,
            options.buffersPerConnection,
            options.readBufferBytes,
            options.writeQueueCapacity,
        )
        val thread = newThread(action.channel, action.id) {
            try {
                socket.connect(InetSocketAddress(InetAddress.getByName(action.host), action.port), options.connectTimeoutMillis)
            } catch (e: IOException) {
                if (!connection.closed.get()) {
                    post(Input.Failed(action.id, "连接 ${action.host}:${action.port} 失败：${describe(e)}"))
                }
                return@newThread
            }
            noDelay(socket)
            ensureWriter(connection)
            post(Input.Connected(action.id))
            readLoop(connection)
        }
        if (!register(connection, thread)) {
            closeQuietly(socket)
            return
        }
        thread.start()
    }

    /**
     * 关掉 Nagle：车机往手机发的多是小包（触摸、按键、控制应答），等上一包被确认再攒着发会白白慢一个来回。
     * 设不上也照常用。
     */
    private fun noDelay(socket: Socket) {
        try {
            socket.tcpNoDelay = true
        } catch (e: IOException) {
            // 照常用。
        }
    }

    private fun bindTcp(action: SessionAction.BindTcp) {
        val socket = Socket()
        try {
            socket.bind(InetSocketAddress(InetAddress.getByName(action.localHost), 0))
        } catch (e: IOException) {
            closeQuietly(socket)
            val message = "在 ${action.localHost} 上绑 TCP 端口失败：${describe(e)}"
            immediate.add { session.onIoError(action.id, message, now()) }
            return
        }
        val connection = ConnectionResource(
            action.id,
            action.channel,
            socket,
            options.buffersPerConnection,
            options.readBufferBytes,
            options.writeQueueCapacity,
        )
        if (!register(connection, null)) {
            closeQuietly(socket)
            return
        }
        val port = socket.localPort
        immediate.add { session.onListening(action.id, port, now()) }
    }

    private fun connectBound(action: SessionAction.ConnectBound) {
        val connection = lookup(action.id) as? ConnectionResource ?: return
        if (connection.closed.get()) return
        val thread = newThread(action.channel, action.id) {
            try {
                connection.socket.connect(InetSocketAddress(InetAddress.getByName(action.host), action.port), options.connectTimeoutMillis)
            } catch (e: IOException) {
                if (!connection.closed.get()) {
                    post(Input.Failed(action.id, "连接 ${action.host}:${action.port} 失败：${describe(e)}"))
                }
                return@newThread
            }
            ensureWriter(connection)
            post(Input.Connected(action.id))
            readLoop(connection)
        }
        if (!register(connection, thread)) {
            closeQuietly(connection.socket)
            return
        }
        thread.start()
    }

    private fun write(action: SessionAction.Write) {
        val connection = lookup(action.id) as? ConnectionResource ?: return
        if (connection.closed.get()) return
        ensureWriter(connection)
        if (!connection.writeQueue.offer(Outbound.Bytes(action.bytes))) {
            writeQueueDrops.incrementAndGet()
            val message = "写队列已满，丢弃 ${action.bytes.size} 字节并关闭连接"
            options.log(message)
            connection.close()
            post(Input.Failed(action.id, message))
        }
    }

    /** 为连接启动唯一的写线程；写线程从有界队列取字节，协议线程不再直接写 socket。 */
    private fun ensureWriter(connection: ConnectionResource) {
        val thread = synchronized(lock) {
            if (closingAll || connection.closed.get() || connection.writerStarted) return
            connection.writerStarted = true
            newThread(connection.channel, connection.id) { writerLoop(connection) }.also { threads += it }
        }
        thread.start()
    }

    private fun writerLoop(connection: ConnectionResource) {
        try {
            val output = connection.socket.getOutputStream()
            while (!connection.closed.get()) {
                val item = connection.writeQueue.poll(WRITER_POLL_MILLIS, TimeUnit.MILLISECONDS) ?: continue
                when (item) {
                    is Outbound.Bytes -> {
                        if (connection.closed.get()) break
                        output.write(item.bytes)
                    }
                    Outbound.Close -> break
                }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Throwable) {
            // 写线程的任何异常都要让会话知道（未关闭、非优雅关闭时上报），不能静默退出。
            if (!connection.closed.get() && !connection.graceful) {
                post(Input.Failed(connection.id, "写失败：${describe(e)}"))
            }
        } finally {
            connection.close()
        }
    }

    private fun openUdp(action: SessionAction.OpenUdp) {
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket(InetSocketAddress(InetAddress.getByName(action.localHost), 0))
            socket.connect(InetSocketAddress(InetAddress.getByName(action.remoteHost), action.remotePort))
        } catch (e: IOException) {
            socket?.let { closeQuietly(it) }
            val message = "开 UDP（${action.localHost} → ${action.remoteHost}:${action.remotePort}）失败：${describe(e)}"
            immediate.add { session.onIoError(action.id, message, now()) }
            return
        }
        val udp = UdpResource(action.id, socket, options.buffersPerConnection, options.readBufferBytes)
        val thread = newThread(action.channel, action.id) { udpLoop(udp) }
        if (!register(udp, thread)) {
            closeQuietly(socket)
            return
        }
        thread.start()
    }

    private fun bindUdp(action: SessionAction.BindUdp) {
        val socket: DatagramSocket
        try {
            socket = DatagramSocket(InetSocketAddress(InetAddress.getByName(action.localHost), action.localPort))
        } catch (e: IOException) {
            val message = "绑 UDP（${action.localHost}:${action.localPort}）失败：${describe(e)}"
            immediate.add { session.onIoError(action.id, message, now()) }
            return
        }
        val udp = UdpResource(action.id, socket, options.buffersPerConnection, options.readBufferBytes)
        val thread = newThread(action.channel, action.id) { udpLoop(udp) }
        if (!register(udp, thread)) {
            closeQuietly(socket)
            return
        }
        thread.start()
        val port = socket.localPort
        immediate.add { session.onListening(action.id, port, now()) }
    }

    private fun sendDatagramTo(action: SessionAction.SendDatagramTo) {
        val udp = lookup(action.id) as? UdpResource ?: return
        try {
            val address = targetAddress(udp, action.host, action.port)
            val packet = udp.sendToPacket
            packet.setData(action.bytes, 0, action.bytes.size)
            packet.address = address.address
            packet.port = address.port
            udp.socket.send(packet)
        } catch (e: IOException) {
            if (!udp.closed.get()) {
                val message = "发 UDP 数据报（${action.host}:${action.port}）失败：${describe(e)}"
                immediate.add { session.onIoError(action.id, message, now()) }
            }
        } catch (e: IllegalArgumentException) {
            // 端口越界等地址非法：同样按 UDP 发送失败上报，不能让异常逃到协议线程。
            if (!udp.closed.get()) {
                val message = "发 UDP 数据报（${action.host}:${action.port}）失败：${describe(e)}"
                immediate.add { session.onIoError(action.id, message, now()) }
            }
        }
    }

    /** 同一个目标地址复用解析结果（虚拟 Modem 通话上行每 20ms 一包，不必每包做地址解析和对象分配）。 */
    private fun targetAddress(udp: UdpResource, host: String, port: Int): InetSocketAddress {
        val cached = udp.targetAddress
        if (cached != null && udp.targetHost == host && udp.targetPort == port) return cached
        val resolved = InetSocketAddress(InetAddress.getByName(host), port)
        udp.targetHost = host
        udp.targetPort = port
        udp.targetAddress = resolved
        return resolved
    }

    private fun sendDatagram(action: SessionAction.SendDatagram) {
        val udp = lookup(action.id) as? UdpResource ?: return
        try {
            val packet = udp.sendPacket
            packet.setData(action.bytes, 0, action.bytes.size)
            udp.socket.send(packet)
        } catch (e: IOException) {
            if (!udp.closed.get()) {
                val message = "发 UDP 数据报失败：${describe(e)}"
                immediate.add { session.onIoError(action.id, message, now()) }
            }
        }
    }

    private fun closeResource(id: Int) {
        val resource = synchronized(lock) { resources.remove(id) } ?: return
        if (resource is ConnectionResource) {
            synchronized(lock) { closingConnections += resource }
        }
        resource.gracefulClose()
    }

    /** 协议线程退出前：把还没关的活跃资源按创建的反序关掉，并拒绝再登记新资源。 */
    private fun closeOpenResources() {
        val remaining = synchronized(lock) {
            closingAll = true
            resources.values.toList().also { resources.clear() }
        }
        for (resource in remaining.asReversed()) resource.close()
    }

    /** 强制关闭剩余资源以及正在优雅排空写队列的连接（超时兜底时使用）。 */
    private fun forceCloseAll() {
        val all = synchronized(lock) {
            val list = ArrayList<Resource>(resources.values)
            resources.clear()
            list += closingConnections
            closingConnections.clear()
            list
        }
        for (resource in all.asReversed()) resource.close()
    }

    private fun joinThreads(timeoutMillis: Long = options.stopGraceMillis) {
        val all = synchronized(lock) { threads.toList() }
        val deadline = now() + timeoutMillis
        for (thread in all) {
            val left = deadline - now()
            if (left > 0) {
                try {
                    thread.join(left)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
            if (thread.isAlive) options.log("线程 ${thread.name} 没能按时退出")
        }
    }

    // ---------------- 读线程 ----------------

    private fun acceptLoop(listener: ListenerResource, action: SessionAction.Listen) {
        val socket: Socket
        try {
            while (true) {
                val candidate = listener.server.accept()
                val local = candidate.localAddress?.hostAddress
                if (action.requireLocalHost == null || local == action.requireLocalHost) {
                    socket = candidate
                    break
                }
                options.log("${action.channel.label}：本端地址不是 ${action.requireLocalHost} 的连接（经 $local），已关闭")
                closeQuietly(candidate)
            }
        } catch (e: IOException) {
            if (!listener.closed.get()) post(Input.Failed(action.id, "${action.channel.label}监听出错：${describe(e)}"))
            return
        }
        noDelay(socket)
        val connection = ConnectionResource(
            action.acceptId,
            action.channel,
            socket,
            options.buffersPerConnection,
            options.readBufferBytes,
            options.writeQueueCapacity,
        )
        if (!register(connection, null)) {
            closeQuietly(socket)
            return
        }
        ensureWriter(connection)
        rejectExtraConnections(listener, action)
        val address = socket.inetAddress
        val remote = (address as? Inet4Address)?.hostAddress ?: address?.hostAddress ?: ""
        post(Input.Accepted(action.acceptId, remote))
        readLoop(connection)
    }

    /** 这个监听已经接受过一条连接：另起线程，之后再连进来的接受后立刻关掉（前 [MAX_REJECT_LOGS] 条记日志），直到监听关闭。 */
    private fun rejectExtraConnections(listener: ListenerResource, action: SessionAction.Listen) {
        val thread = newThread(action.channel, action.id) {
            var rejected = 0
            while (true) {
                val extra = try {
                    listener.server.accept()
                } catch (e: IOException) {
                    if (!listener.closed.get()) options.log("${action.channel.label}：等多余连接时出错（${describe(e)}），不再理会")
                    return@newThread
                }
                closeQuietly(extra)
                extraConnectionsRejected.incrementAndGet()
                rejected++
                if (rejected <= MAX_REJECT_LOGS) {
                    options.log(
                        "${action.channel.label}：这个监听已经接受过一条连接，又连进来一条（来自 ${extra.inetAddress?.hostAddress}），" +
                            "已关闭" + if (rejected == MAX_REJECT_LOGS) "；之后的不再记" else "",
                    )
                }
            }
        }
        val keep = synchronized(lock) {
            if (!closingAll) threads += thread
            !closingAll
        }
        if (keep) thread.start()
    }

    private fun readLoop(connection: ConnectionResource) {
        val input = try {
            connection.socket.getInputStream()
        } catch (e: IOException) {
            if (!connection.closed.get()) post(Input.Failed(connection.id, "取输入流失败：${describe(e)}"))
            return
        }
        while (true) {
            val buffer = connection.pool.take(connection.closed) ?: return
            val n = try {
                input.read(buffer)
            } catch (e: IOException) {
                connection.pool.give(buffer)
                if (!connection.closed.get()) post(Input.Failed(connection.id, "读失败：${describe(e)}"))
                return
            }
            if (n < 0) {
                connection.pool.give(buffer)
                if (!connection.closed.get()) post(Input.Closed(connection.id))
                return
            }
            if (n == 0) {
                connection.pool.give(buffer)
                continue
            }
            post(Input.Data(connection.id, buffer, n, connection.pool))
        }
    }

    private fun udpLoop(udp: UdpResource) {
        while (true) {
            val buffer = udp.pool.take(udp.closed) ?: return
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                udp.socket.receive(packet)
            } catch (e: IOException) {
                udp.pool.give(buffer)
                if (!udp.closed.get()) post(Input.Failed(udp.id, "收 UDP 失败：${describe(e)}"))
                return
            }
            post(Input.Datagram(udp.id, buffer, packet.length, udp.pool))
        }
    }

    // ---------------- 工具 ----------------

    private fun post(input: Input) {
        while (acceptingInputs && !abandoned) {
            try {
                if (queue.offer(input, 100, TimeUnit.MILLISECONDS)) return
            } catch (e: InterruptedException) {
                droppedInputs.incrementAndGet()
                Thread.currentThread().interrupt()
                releaseInput(input)
                return
            }
        }
        droppedInputs.incrementAndGet()
        releaseInput(input)
    }

    /** 输入没能交进协议线程时，归还它持有的读缓冲，避免资源等待。 */
    private fun releaseInput(input: Input) {
        when (input) {
            is Input.Data -> input.pool.give(input.buffer)
            is Input.Datagram -> input.pool.give(input.buffer)
            else -> Unit
        }
    }

    /** 协议线程退出前把队列里还没处理的输入取出并归还读缓冲（异常路径也不丢缓冲计数）。 */
    private fun drainQueuedInputs() {
        while (true) {
            val input = queue.poll() ?: break
            releaseInput(input)
        }
    }

    private fun lookup(id: Int): Resource? = synchronized(lock) { resources[id] }

    /** 登记资源和它的线程；协议线程已经在退出时返回 false，调用方自己关掉 socket。 */
    private fun register(resource: Resource, thread: Thread?): Boolean = synchronized(lock) {
        if (closingAll) return false
        resources[resource.id] = resource
        if (thread != null) threads += thread
        true
    }

    private fun newThread(channel: SessionChannel, id: Int, body: () -> Unit): Thread {
        val thread = Thread({
            threadStarted(channel)
            body()
        }, "${options.threadName}-${channel.name.lowercase()}-$id")
        thread.isDaemon = true
        return thread
    }

    private fun threadStarted(channel: SessionChannel?) {
        try {
            options.onThreadStart(channel)
        } catch (e: Exception) {
            // 调不了优先级也照常跑。
        }
    }

    private companion object {
        /** 没有定时任务时协议线程最长等多久再看一眼。 */
        const val IDLE_WAIT_MILLIS = 1_000L

        /** 读线程等空闲缓冲时，每隔多久检查一次资源是否已关闭。 */
        const val POOL_WAIT_MILLIS = 200L

        /** 写线程等写队列时，每隔多久检查一次连接是否已关闭。 */
        const val WRITER_POLL_MILLIS = 100L

        /** 强制关闭后给线程收尾的等待时间（毫秒）。 */
        const val SHUTDOWN_JOIN_MILLIS = 500L

        /** 一个监听上被关掉的多余连接，最多记几条日志。 */
        const val MAX_REJECT_LOGS = 3

        fun now(): Long = System.nanoTime() / 1_000_000L

        fun describe(e: Throwable): String = e.javaClass.simpleName + (e.message?.let { "：$it" } ?: "")

        fun closeQuietly(closeable: Closeable) {
            try {
                closeable.close()
            } catch (e: IOException) {
                // 关闭时的错误没有意义。
            }
        }

        fun closeQuietly(socket: DatagramSocket) {
            socket.close()
        }
    }
}
