package io.github.gcbond.openhc.core.session

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Assume

/** 执行器在本机回环上的收发、监听、连接、UDP、关闭与线程回收。 */
class SocketRunnerTest {

    /** 按脚本回应的会话；记下每次调用和调用所在的线程。 */
    private class ScriptedSession : SessionLogic {
        val calls: MutableList<String> = Collections.synchronizedList(ArrayList())
        val threads: MutableSet<String> = Collections.synchronizedSet(HashSet())
        @Volatile var ended = false
        @Volatile var tickAt: Long? = null
        var onTickOutput: (Long) -> List<SessionOutput> = { emptyList() }
        var onStart: () -> List<SessionOutput> = { emptyList() }
        var onListen: (Int, Int) -> List<SessionOutput> = { _, _ -> emptyList() }
        var onAccept: (Int, String) -> List<SessionOutput> = { _, _ -> emptyList() }
        var onConnect: (Int) -> List<SessionOutput> = { emptyList() }
        var onBytes: (Int, ByteArray) -> List<SessionOutput> = { _, _ -> emptyList() }
        var onPacket: (Int, ByteArray) -> List<SessionOutput> = { _, _ -> emptyList() }
        var onEof: (Int) -> List<SessionOutput> = { emptyList() }
        var onError: (Int, String) -> List<SessionOutput> = { _, _ -> end() }
        var onStop: () -> List<SessionOutput> = { end() }

        fun end(vararg before: SessionOutput): List<SessionOutput> =
            before.toList() + SessionEvent.Ended(EndReason.LocalStop)

        private fun <T : List<SessionOutput>> record(call: String, outputs: () -> T): List<SessionOutput> {
            if (ended) return emptyList()
            calls += call
            threads += Thread.currentThread().name
            val out = outputs()
            if (out.any { it is SessionEvent.Ended }) ended = true
            return out
        }

        override val nextTickAtMillis: Long? get() = tickAt
        override val isEnded: Boolean get() = ended
        override fun start(nowMillis: Long) = record("start") { onStart() }
        override fun onListening(id: Int, port: Int, nowMillis: Long) = record("listening $id") { onListen(id, port) }
        override fun onAccepted(id: Int, remoteHost: String, nowMillis: Long) = record("accepted $id $remoteHost") { onAccept(id, remoteHost) }
        override fun onConnected(id: Int, nowMillis: Long) = record("connected $id") { onConnect(id) }
        override fun onData(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long) =
            record("data $id") { onBytes(id, data.copyOfRange(offset, offset + length)) }
        override fun onDatagram(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long) =
            record("datagram $id ${data.text(offset, length)}") { onPacket(id, data.copyOfRange(offset, offset + length)) }
        override fun onClosed(id: Int, nowMillis: Long) = record("closed $id") { onEof(id) }
        override fun onIoError(id: Int, message: String, nowMillis: Long) = record("error $id") { onError(id, message) }
        override fun onTick(nowMillis: Long) = record("tick") { onTickOutput(nowMillis) }
        override fun stop(nowMillis: Long) = record("stop") { onStop() }
    }

    private val prefix = "runner-test-${COUNTER.incrementAndGet()}"
    private val runners = ArrayList<SocketRunner>()
    private val events: MutableList<SessionEvent> = Collections.synchronizedList(ArrayList())

    private fun runner(session: SessionLogic, options: SocketRunner.Options = SocketRunner.Options(threadName = prefix)) =
        SocketRunner(session, { events += it }, options).also {
            runners += it
            it.start()
        }

    @AfterTest
    fun cleanUp() {
        for (r in runners) r.close()
        assertTrue(runners.all { it.isTerminated })
        assertNoThreadsLeft()
    }

    private fun assertNoThreadsLeft() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (true) {
            val alive = Thread.getAllStackTraces().keys.filter { it.name.startsWith(prefix) && it.isAlive }
            if (alive.isEmpty()) return
            if (System.nanoTime() > deadline) throw AssertionError("线程没有退出: ${alive.map { it.name }}")
            Thread.sleep(20)
        }
    }

    private class Box<T> {
        private val latch = CountDownLatch(1)
        @Volatile private var value: T? = null
        fun set(v: T) {
            value = v
            latch.countDown()
        }
        fun get(): T {
            assertTrue(latch.await(5, TimeUnit.SECONDS), "等待超时")
            return value!!
        }
    }

    private fun InputStream.readExactly(n: Int): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(n)
        while (out.size() < n) {
            val r = read(buf, 0, n - out.size())
            if (r < 0) break
            out.write(buf, 0, r)
        }
        return out.toByteArray().text()
    }

    @Test
    fun listensAcceptsEchoesAndEndsOnPeerClose() {
        val session = ScriptedSession()
        val port = Box<Int>()
        session.onStart = { listOf(SessionAction.Listen(1, SessionChannel.CONTROL, "127.0.0.1", 0, 2)) }
        session.onListen = { _, p ->
            port.set(p)
            listOf(SessionEvent.ControlListening(p))
        }
        session.onAccept = { id, _ -> listOf(SessionAction.Write(id, "hello".bytes())) }
        session.onBytes = { id, data -> listOf(SessionAction.Write(id, data)) }
        session.onEof = { id -> session.end(SessionAction.Close(id), SessionAction.Close(1)) }
        val runner = runner(session)

        Socket("127.0.0.1", port.get()).use { client ->
            val input = client.getInputStream()
            assertEquals("hello", input.readExactly(5))
            client.getOutputStream().write("ping".bytes())
            assertEquals("ping", input.readExactly(4))
            // 在协议线程上执行的任务：动作照样执行。
            runner.submit { listOf(SessionAction.Write(2, "task".bytes())) }
            assertEquals("task", input.readExactly(4))
        }
        assertTrue(runner.awaitTermination(5_000))
        assertNull(runner.failure)
        assertEquals(listOf("start", "listening 1", "accepted 2 127.0.0.1", "data 2", "closed 2"), session.calls)
        assertEquals(setOf(prefix), session.threads, "会话的方法都在协议线程上调用")
        assertTrue(events.first() is SessionEvent.ControlListening)
        assertTrue(events.last() is SessionEvent.Ended)
    }

    @Test
    fun connectsWritesAndClosesOnLocalStop() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { phone ->
            val session = ScriptedSession()
            session.onStart = { listOf(SessionAction.Connect(1, SessionChannel.VIDEO, "127.0.0.1", phone.localPort)) }
            session.onConnect = { id -> listOf(SessionAction.Write(id, "hi".bytes())) }
            session.onStop = { session.end(SessionAction.Write(1, "bye".bytes()), SessionAction.Close(1)) }
            val runner = runner(session)
            phone.accept().use { peer ->
                val input = peer.getInputStream()
                assertEquals("hi", input.readExactly(2))
                runner.close()
                assertEquals("bye", input.readExactly(3))
                assertEquals(-1, input.read(), "本机收尾后关闭连接")
            }
            assertTrue(runner.isTerminated)
            assertEquals(listOf("start", "connected 1", "stop"), session.calls)
        }
    }

    @Test
    fun everyThreadReportsItsChannelWhenItStarts() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { phone ->
            val started: MutableList<SessionChannel?> = Collections.synchronizedList(ArrayList())
            val session = ScriptedSession()
            session.onStart = { listOf(SessionAction.Connect(1, SessionChannel.VIDEO, "127.0.0.1", phone.localPort)) }
            session.onEof = { id -> session.end(SessionAction.Close(id)) }
            val runner = runner(session, SocketRunner.Options(threadName = prefix, onThreadStart = { started += it; error("钩子出错也不影响") }))
            phone.accept().use { }
            assertTrue(runner.awaitTermination(5_000))
            val reported = started.toList()
            assertNull(reported.first(), "协议线程报告 null")
            assertEquals(1, reported.count { it == null }, "协议线程只报告一次：$reported")
            assertEquals(2, reported.count { it == SessionChannel.VIDEO }, "连接的读线程和写线程各报告一次：$reported")
            assertEquals(3, reported.size, "每条连接的读写线程都报告：$reported")
            assertNull(runner.failure)
        }
    }

    @Test
    fun bindsFirstThenConnectsFromThatPort() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { phone ->
            val session = ScriptedSession()
            val bound = Box<Int>()
            session.onStart = { listOf(SessionAction.BindTcp(1, SessionChannel.PHONE_DATA, "127.0.0.1")) }
            session.onListen = { id, p ->
                bound.set(p)
                listOf(SessionAction.ConnectBound(id, SessionChannel.PHONE_DATA, "127.0.0.1", phone.localPort))
            }
            session.onBytes = { id, data -> listOf(SessionAction.Write(id, data)) }
            val runner = runner(session)
            phone.accept().use { peer ->
                // 手机看到的来源端口就是先告诉它的那个。
                assertEquals(bound.get(), peer.port)
                peer.getOutputStream().write("ping".bytes())
                assertEquals("ping", peer.getInputStream().readExactly(4))
            }
            runner.close()
            assertTrue(runner.isTerminated)
            assertEquals(listOf("start", "listening 1", "connected 1", "data 1"), session.calls.take(4))
        }
        assertNoThreadsLeft()
    }

    @Test
    fun aBoundSocketThatCannotConnectIsReported() {
        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val session = ScriptedSession()
        session.onStart = { listOf(SessionAction.BindTcp(1, SessionChannel.PHONE_DATA, "127.0.0.1")) }
        session.onListen = { id, _ -> listOf(SessionAction.ConnectBound(id, SessionChannel.PHONE_DATA, "127.0.0.1", closedPort)) }
        val runner = runner(session)
        assertTrue(runner.awaitTermination(5_000))
        assertEquals(listOf("start", "listening 1", "error 1"), session.calls)
        assertNoThreadsLeft()
    }

    @Test
    fun udpSendsAndReceivesDatagrams() {
        DatagramSocket(InetSocketAddress("127.0.0.1", 0)).use { phone ->
            phone.soTimeout = 5_000
            val session = ScriptedSession()
            session.onStart = {
                listOf(
                    SessionAction.OpenUdp(1, SessionChannel.KEEPALIVE, "127.0.0.1", "127.0.0.1", phone.localPort),
                    SessionAction.SendDatagram(1, "ka".bytes()),
                )
            }
            session.onPacket = { id, _ -> session.end(SessionAction.Close(id)) }
            val runner = runner(session)
            val packet = DatagramPacket(ByteArray(64), 64)
            phone.receive(packet)
            assertEquals("ka", packet.data.text(0, packet.length))
            phone.send(DatagramPacket("pong".bytes(), 4, packet.socketAddress))
            assertTrue(runner.awaitTermination(5_000))
            assertEquals(listOf("start", "datagram 1 pong"), session.calls)
        }
    }

    @Test
    fun listenerOnlyAcceptsConnectionsToTheRequiredLocalAddress() {
        val session = ScriptedSession()
        val port = Box<Int>()
        session.onStart = { listOf(SessionAction.Listen(1, SessionChannel.CONTROL, "127.0.0.1", 0, 2, requireLocalHost = "192.0.2.1")) }
        session.onListen = { _, p ->
            port.set(p)
            emptyList()
        }
        val logs: MutableList<String> = Collections.synchronizedList(ArrayList())
        runner(session, SocketRunner.Options(threadName = prefix, log = { logs += it }))
        Socket("127.0.0.1", port.get()).use { client ->
            client.soTimeout = 5_000
            val first = try {
                client.getInputStream().read()
            } catch (e: java.net.SocketException) {
                -1
            }
            assertEquals(-1, first, "从别的地址连进来的连接被直接关掉")
        }
        Thread.sleep(100)
        assertTrue(session.calls.none { it.startsWith("accepted") }, session.calls.toString())
        assertTrue(logs.any { "已关闭" in it }, logs.toString())
    }

    /**
     * 每个监听只接受一条连接：再连进来的被立刻关掉（对端马上读到结束，不会挂着没人理）、记日志，第一条照常收发；
     * 监听本身留到会话关它为止。
     */
    @Test
    fun extraConnectionsToAnAcceptedListenerAreClosedAtOnce() {
        val session = ScriptedSession()
        val port = Box<Int>()
        session.onStart = { listOf(SessionAction.Listen(1, SessionChannel.CONTROL, "127.0.0.1", 0, 2)) }
        session.onListen = { _, p ->
            port.set(p)
            emptyList()
        }
        session.onAccept = { id, _ -> listOf(SessionAction.Write(id, "ok".bytes())) }
        session.onBytes = { id, data -> listOf(SessionAction.Write(id, data)) }
        session.onEof = { id -> session.end(SessionAction.Close(id), SessionAction.Close(1)) }
        val logs: MutableList<String> = Collections.synchronizedList(ArrayList())
        val runner = runner(session, SocketRunner.Options(threadName = prefix, log = { logs += it }))
        Socket("127.0.0.1", port.get()).use { first ->
            first.soTimeout = 5_000
            val input = first.getInputStream()
            assertEquals("ok", input.readExactly(2))
            repeat(4) {
                Socket("127.0.0.1", port.get()).use { extra ->
                    extra.soTimeout = 5_000
                    val read = try {
                        extra.getInputStream().read()
                    } catch (e: java.net.SocketException) {
                        -1
                    }
                    assertEquals(-1, read, "第 ${it + 2} 条连接被关掉")
                }
            }
            first.getOutputStream().write("ping".bytes())
            assertEquals("ping", input.readExactly(4), "第一条连接不受影响")
        }
        assertTrue(runner.awaitTermination(5_000))
        assertNull(runner.failure)
        assertEquals(listOf("start", "listening 1", "accepted 2 127.0.0.1", "data 2", "closed 2"), session.calls)
        val rejected = logs.filter { "又连进来一条" in it }
        assertEquals(3, rejected.size, logs.toString())
        assertTrue("之后的不再记" in rejected.last(), rejected.toString())
        val snapshot = runner.snapshot()
        assertEquals(4L, snapshot.extraConnectionsRejected, "4 条多余连接都应计入拒绝计数")
        assertEquals(0, snapshot.activeResources)
        assertEquals(0, snapshot.aliveThreads)
    }

    /** 真机默认的走法：通配地址监听，本端地址对得上的连接照常接受。 */
    @Test
    fun wildcardListenerAcceptsConnectionsToTheRequiredLocalAddress() {
        val session = ScriptedSession()
        val port = Box<Int>()
        session.onStart = { listOf(SessionAction.Listen(1, SessionChannel.CONTROL, "0.0.0.0", 0, 2, requireLocalHost = "127.0.0.1")) }
        session.onListen = { _, p ->
            port.set(p)
            emptyList()
        }
        session.onAccept = { id, _ -> listOf(SessionAction.Write(id, "ok".bytes())) }
        session.onEof = { id -> session.end(SessionAction.Close(id), SessionAction.Close(1)) }
        val runner = runner(session)
        Socket("127.0.0.1", port.get()).use { client ->
            client.soTimeout = 5_000
            assertEquals("ok", client.getInputStream().readExactly(2))
        }
        assertTrue(runner.awaitTermination(5_000))
        assertEquals(listOf("start", "listening 1", "accepted 2 127.0.0.1", "closed 2"), session.calls)
    }

    @Test
    fun connectFailureIsReportedToTheSession() {
        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val session = ScriptedSession()
        val error = Box<String>()
        session.onStart = { listOf(SessionAction.Connect(1, SessionChannel.HISIGHT_CONTROL, "127.0.0.1", closedPort)) }
        session.onError = { _, message ->
            error.set(message)
            session.end()
        }
        val runner = runner(session)
        assertTrue(error.get().startsWith("连接 127.0.0.1:$closedPort 失败"), error.get())
        assertTrue(runner.awaitTermination(5_000))
        assertEquals(listOf("start", "error 1"), session.calls)
    }

    @Test
    fun listenFailureIsReportedToTheSession() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { taken ->
            val session = ScriptedSession()
            session.onStart = { listOf(SessionAction.Listen(1, SessionChannel.CONTROL, "127.0.0.1", taken.localPort, 2)) }
            val runner = runner(session)
            assertTrue(runner.awaitTermination(5_000))
            assertEquals(listOf("start", "error 1"), session.calls)
        }
    }

    @Test
    fun largeTransferArrivesInOrderWithReusedBuffers() {
        val total = 4 * 1024 * 1024
        val session = ScriptedSession()
        val port = Box<Int>()
        var received = 0
        var mismatch = -1
        session.onStart = { listOf(SessionAction.Listen(1, SessionChannel.VIDEO, "127.0.0.1", 0, 2)) }
        session.onListen = { _, p ->
            port.set(p)
            emptyList()
        }
        session.onBytes = { _, data ->
            for (b in data) {
                if (mismatch < 0 && b != (received % 251).toByte()) mismatch = received
                received++
            }
            emptyList()
        }
        session.onEof = { session.end() }
        val runner = runner(session, SocketRunner.Options(threadName = prefix, readBufferBytes = 4096, buffersPerConnection = 2))
        Socket("127.0.0.1", port.get()).use { client ->
            val chunk = ByteArray(10_000)
            var sent = 0
            val out = client.getOutputStream()
            while (sent < total) {
                val n = minOf(chunk.size, total - sent)
                for (i in 0 until n) chunk[i] = ((sent + i) % 251).toByte()
                out.write(chunk, 0, n)
                sent += n
            }
        }
        assertTrue(runner.awaitTermination(10_000))
        assertEquals(total, received)
        assertEquals(-1, mismatch, "第 $mismatch 字节内容不对")
    }

    @Test
    fun closeForcesShutdownWhenTheSessionDoesNotEnd() {
        val session = ScriptedSession()
        val port = Box<Int>()
        session.onStart = { listOf(SessionAction.Listen(1, SessionChannel.CONTROL, "127.0.0.1", 0, 2)) }
        session.onListen = { _, p ->
            port.set(p)
            emptyList()
        }
        // 会话不肯结束：stop 什么都不返回。
        session.onStop = { emptyList() }
        val runner = runner(session, SocketRunner.Options(threadName = prefix, stopGraceMillis = 300))
        Socket("127.0.0.1", port.get()).use { client ->
            val began = System.nanoTime()
            runner.close()
            assertTrue(runner.isTerminated)
            assertTrue(System.nanoTime() - began < TimeUnit.SECONDS.toNanos(3))
            client.soTimeout = 5_000
            val read = try {
                client.getInputStream().read()
            } catch (e: java.net.SocketException) {
                -1
            }
            assertEquals(-1, read, "强制关闭后连接也关了")
        }
    }

    @Test
    fun unexpectedSessionExceptionStopsTheRunnerAndClosesSockets() {
        val session = ScriptedSession()
        val port = Box<Int>()
        session.onStart = { listOf(SessionAction.Listen(1, SessionChannel.CONTROL, "127.0.0.1", 0, 2)) }
        session.onListen = { _, p ->
            port.set(p)
            emptyList()
        }
        session.onAccept = { _, _ -> throw IllegalStateException("缺陷") }
        val runner = runner(session)
        Socket("127.0.0.1", port.get()).use { client ->
            client.soTimeout = 5_000
            assertTrue(runner.awaitTermination(5_000))
            val read = try {
                client.getInputStream().read()
            } catch (e: java.net.SocketException) {
                -1
            }
            assertEquals(-1, read)
        }
        assertNotNull(runner.failure)
    }

    @Test
    fun throwingEventCallbackIsIgnored() {
        val session = ScriptedSession()
        session.onStart = { listOf(SessionEvent.Diagnostic(SessionLayer.SESSION, "x")) }
        val runner = SocketRunner(session, { throw IllegalStateException("回调出错") }, SocketRunner.Options(threadName = prefix))
        runners += runner
        runner.start()
        runner.close()
        assertTrue(runner.isTerminated)
        assertNull(runner.failure)
        assertEquals(listOf("start", "stop"), session.calls)
    }

    /**
     * 用例描述：事件回调抛异常时 snapshot().callbackFailures 精确记录失败次数，且只统计真正抛出异常的调用
     * 预制条件：会话 start 发一条 Diagnostic，stop 输出 Ended(LocalStop)，回调第一次调用抛异常、第二次正常返回
     * 输入参数：事件回调依次收到 Diagnostic 与 Ended 两条事件
     * 预期结果：callbackFailures 精确为 1，callback 收到 2 次调用，runner.failure 为 null
     */
    @Test
    fun snapshotCountsEventCallbackFailures() {
        val session = ScriptedSession()
        session.onStart = { listOf(SessionEvent.Diagnostic(SessionLayer.SESSION, "x")) }
        var deliveries = 0
        val runner = SocketRunner(
            session,
            {
                if (++deliveries == 1) throw IllegalStateException("回调出错")
            },
            SocketRunner.Options(threadName = prefix),
        )
        runners += runner
        runner.start()
        runner.close()
        assertTrue(runner.isTerminated)
        assertNull(runner.failure)
        assertEquals(listOf("start", "stop"), session.calls)
        assertEquals(2, deliveries, "事件回调应收到 Diagnostic 与 Ended 两条事件")
        val snapshot = runner.snapshot()
        assertEquals(1L, snapshot.callbackFailures, "只有第一次抛异常的回调计入 callbackFailures")
        assertEquals(0L, snapshot.droppedInputs)
        assertEquals(0L, snapshot.writeQueueDrops)
        assertEquals(0L, snapshot.extraConnectionsRejected)
    }

    @Test
    fun closeWaitsForProtocolThreadExit() {
        repeat(100) {
            lateinit var protocol: Thread
            val session = ScriptedSession()
            session.onStart = {
                protocol = Thread.currentThread()
                emptyList()
            }
            val runner = runner(session)
            runner.close()
            assertTrue(!protocol.isAlive, "close 返回时协议线程仍在运行")
            assertTrue(runner.awaitTermination(0))
        }
    }

    @Test
    fun closeBeforeStartIsHarmless() {
        val runner = SocketRunner(ScriptedSession(), { }, SocketRunner.Options(threadName = prefix))
        runner.close()
        assertTrue(runner.isTerminated)
    }

    /**
     * 用例描述：snapshot() 在启动前后都返回正确的空运行态（资源、收尾中连接、线程、队列均为 0）与配置容量
     * 预制条件：会话 start 无输出，close 时 stop 输出 Ended(LocalStop)
     * 输入参数：Options 指定 inputQueueCapacity=16、writeQueueCapacity=8
     * 预期结果：启动前与结束后的 activeResources/closingConnections/aliveThreads/inputQueueDepth/pendingWrites/
     *          writeQueueCapacity 及四类累计计数全为 0；容量字段等于配置值；toString 带出各项标签
     */
    @Test
    fun snapshotIsEmptyBeforeStartAndAfterTermination() {
        val session = ScriptedSession()
        val runner = SocketRunner(
            session,
            { events += it },
            SocketRunner.Options(threadName = prefix, inputQueueCapacity = 16, writeQueueCapacity = 8),
        )
        runners += runner
        val before = runner.snapshot()
        assertEquals(0, before.activeResources)
        assertEquals(0, before.closingConnections)
        assertEquals(0, before.aliveThreads)
        assertEquals(0, before.inputQueueDepth)
        assertEquals(16, before.inputQueueCapacity)
        assertEquals(0, before.pendingWrites)
        assertEquals(0, before.writeQueueCapacity)
        assertEquals(0L, before.droppedInputs)
        assertEquals(0L, before.writeQueueDrops)
        assertEquals(0L, before.callbackFailures)
        assertEquals(0L, before.extraConnectionsRejected)
        val text = before.toString()
        for (label in listOf(
            "资源=0", "收尾中=0", "线程=0", "输入队列=0/16", "待写=0/0",
            "输入丢弃=0", "写队列丢弃=0", "回调失败=0", "拒绝多余连接=0",
        )) {
            assertTrue(label in text, "快照文本缺少「$label」：$text")
        }

        runner.start()
        runner.close()
        assertTrue(runner.isTerminated)
        val after = runner.snapshot()
        assertEquals(0, after.activeResources, "结束后资源应全部关闭")
        assertEquals(0, after.closingConnections, "结束后收尾中的连接应为 0")
        assertEquals(0, after.aliveThreads, "结束后线程数应为 0")
        assertEquals(0, after.inputQueueDepth, "结束后输入队列应为 0")
        assertEquals(0, after.pendingWrites, "结束后待写应为 0")
        assertEquals(0, after.writeQueueCapacity, "没有连接时写队列容量为 0")
        assertEquals(0L, after.droppedInputs)
        assertEquals(0L, after.writeQueueDrops)
        assertEquals(0L, after.callbackFailures)
        assertEquals(0L, after.extraConnectionsRejected)
        assertEquals(16, after.inputQueueCapacity)
    }

    /**
     * 用例描述：协议线程结束后再 submit 的任务无法入队，计入 droppedInputs 且不留在队列里
     * 预制条件：会话正常停止，执行器已终止（acceptingInputs 已置 false）
     * 输入参数：终止后调用 runner.submit { emptyList() }
     * 预期结果：droppedInputs 精确为 1，inputQueueDepth 为 0，runner.failure 为 null
     */
    @Test
    fun snapshotCountsDroppedInputsAfterTermination() {
        val session = ScriptedSession()
        val runner = runner(session)
        runner.close()
        assertTrue(runner.isTerminated)
        runner.submit { emptyList() }
        val snapshot = runner.snapshot()
        assertEquals(1L, snapshot.droppedInputs, "终止后提交的输入被丢弃并计数")
        assertEquals(0, snapshot.inputQueueDepth, "被丢弃的输入不留在队列里")
        assertNull(runner.failure)
    }

    /**
     * 对端不读时协议线程不会被写阻塞：把写队列和发送缓冲塞满，协议线程仍能执行 submit、onTick，
     * stop 后也能在超时内结束，写队列满通过 onIoError 报告。
     */
    @Test
    fun protocolThreadKeepsHandlingInputWhenPeerStopsReading() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { phone ->
            val session = ScriptedSession()
            val connected = CountDownLatch(1)
            val ticked = CountDownLatch(1)
            val errors: MutableList<String> = Collections.synchronizedList(ArrayList())
            session.onStart = { listOf(SessionAction.Connect(1, SessionChannel.VIDEO, "127.0.0.1", phone.localPort)) }
            session.onConnect = { connected.countDown(); emptyList() }
            session.onError = { _, message -> errors += message; emptyList() }
            session.onTickOutput = {
                session.tickAt = null
                ticked.countDown()
                emptyList()
            }
            val runner = runner(
                session,
                SocketRunner.Options(threadName = prefix, writeQueueCapacity = 4, stopGraceMillis = 1_000),
            )
            phone.accept().use { _ ->
                assertTrue(connected.await(5, TimeUnit.SECONDS), "连接未建立")
                // 对端只接受不读；连续写 64MB（复用一个 1MB 数组），足以塞满写队列和发送缓冲，不依赖具体缓冲区大小。
                val chunk = ByteArray(1024 * 1024)
                runner.submit { List(64) { SessionAction.Write(1, chunk) } }
                val submitted = CountDownLatch(1)
                runner.submit { submitted.countDown(); emptyList() }
                assertTrue(submitted.await(5, TimeUnit.SECONDS), "写被阻塞时协议线程没有处理后续 submit")
                runner.submit { session.tickAt = 0; emptyList() }
                assertTrue(ticked.await(5, TimeUnit.SECONDS), "写被阻塞时协议线程没有执行 onTick")
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (errors.none { it.startsWith("写队列已满") } && System.nanoTime() < deadline) Thread.sleep(10)
                assertTrue(errors.any { it.startsWith("写队列已满") }, "写队列满应通过 onIoError 报告：$errors")
                val began = System.nanoTime()
                runner.stop()
                assertTrue(runner.awaitTermination(2_000), "stop 后执行器没有按时结束")
                assertTrue(runner.isTerminated)
                assertTrue(System.nanoTime() - began < TimeUnit.SECONDS.toNanos(5))
                assertNull(runner.failure)
                val snapshot = runner.snapshot()
                assertTrue(snapshot.writeQueueDrops >= 1L, "写队列满丢弃应计入 writeQueueDrops：$snapshot")
                assertEquals(0, snapshot.activeResources)
                assertEquals(0, snapshot.aliveThreads)
                assertEquals(0, snapshot.inputQueueDepth)
            }
        }
    }

    /**
     * 协议线程回调抛异常：runner.failure 记下异常，尽量执行 session.stop 的清理动作，
     * 会话未 ended 时补发 SESSION 诊断和唯一一次 Ended(InternalError)，并关闭资源、退出线程。
     */
    @Test
    fun protocolCallbackFailureReportsInternalErrorAndClosesResources() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { phone ->
            val session = ScriptedSession()
            session.onStart = { listOf(SessionAction.Connect(1, SessionChannel.VIDEO, "127.0.0.1", phone.localPort)) }
            session.onConnect = { throw IllegalStateException("缺陷") }
            // stop 只输出关闭动作、不输出 Ended，用来验证清理路径被调用以及内部错误收尾
            session.onStop = { listOf(SessionAction.Close(1)) }
            val runner = runner(session)
            phone.accept().use { peer ->
                peer.soTimeout = 5_000
                assertTrue(runner.awaitTermination(5_000))
                val read = try {
                    peer.getInputStream().read()
                } catch (e: java.net.SocketException) {
                    -1
                }
                assertEquals(-1, read, "失败收尾时连接被关闭")
            }
            assertNotNull(runner.failure)
            assertTrue(runner.isTerminated)
            assertEquals(listOf("start", "connected 1", "stop"), session.calls)
            val diagnostics = events.filterIsInstance<SessionEvent.Diagnostic>()
            assertEquals(1, diagnostics.size, events.toString())
            assertEquals(SessionLayer.SESSION, diagnostics.single().layer)
            assertTrue(diagnostics.single().message.contains("IllegalStateException"), diagnostics.single().message)
            val ended = events.filterIsInstance<SessionEvent.Ended>()
            assertEquals(1, ended.size, events.toString())
            assertIs<EndReason.InternalError>(ended.single().reason)
        }
    }

    /**
     * 正常关闭先排空写队列再关 socket：Write 后紧跟 Close，对端能读到之前排队的全部字节，然后读到结束。
     */
    @Test
    fun gracefulCloseDrainsQueuedWritesBeforeClosingSocket() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { phone ->
            val session = ScriptedSession()
            val connected = CountDownLatch(1)
            val chunk = ByteArray(4 * 1024) { (it % 251).toByte() }
            val chunkCount = 64
            session.onStart = { listOf(SessionAction.Connect(1, SessionChannel.VIDEO, "127.0.0.1", phone.localPort)) }
            session.onConnect = { connected.countDown(); emptyList() }
            session.onStop = {
                val outputs = ArrayList<SessionOutput>()
                repeat(chunkCount) { outputs += SessionAction.Write(1, chunk) }
                outputs += SessionAction.Close(1)
                outputs += SessionEvent.Ended(EndReason.LocalStop)
                outputs
            }
            val runner = runner(
                session,
                SocketRunner.Options(
                    threadName = prefix,
                    writeQueueCapacity = chunkCount + 8,
                    stopGraceMillis = 3_000,
                ),
            )
            phone.accept().use { peer ->
                assertTrue(connected.await(5, TimeUnit.SECONDS), "连接未建立")
                val received = ByteArrayOutputStream()
                val reader = Thread {
                    try {
                        val input = peer.getInputStream()
                        val buffer = ByteArray(8 * 1024)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            received.write(buffer, 0, n)
                        }
                    } catch (e: java.io.IOException) {
                        // 连接被强制关闭时按已读到的内容断言
                    }
                }
                reader.isDaemon = true
                reader.start()
                runner.close()
                reader.join(5_000)
                assertFalse(reader.isAlive, "对端应读到连接结束")
                val bytes = received.toByteArray()
                assertEquals(chunkCount * chunk.size, bytes.size, "排队写入应在关闭前全部发出")
                var mismatch = -1
                for (i in bytes.indices) {
                    if (mismatch < 0 && bytes[i] != chunk[i % chunk.size]) mismatch = i
                }
                assertEquals(-1, mismatch, "第 $mismatch 字节内容不对")
            }
            assertTrue(runner.isTerminated)
            assertNull(runner.failure)
            assertEquals(listOf("start", "connected 1", "stop"), session.calls)
        }
    }

    private fun receiveDatagram(socket: DatagramSocket): ByteArray {
        val packet = DatagramPacket(ByteArray(4096), 4096)
        socket.receive(packet)
        return packet.data.copyOf(packet.length)
    }

    /**
     * 用例描述：绑定的 UDP socket 向同一目标连续发送多个不同长度/内容的数据报，复用的发送数据报长度与内容都正确
     * 预制条件：本机回环上有接收端 socket；会话绑定一个本地端口为 0 的 UDP socket
     * 输入参数：3 个长度依次为 1、37、1400 字节且内容各不相同的数据报，目标相同（同 host、同 port）
     * 预期结果：接收端按顺序收到全部 3 个数据报，长度与字节内容逐一精确匹配，会话无 onIoError
     *
     * Given：
     *  1. 接收端 DatagramSocket 绑在 127.0.0.1 的临时端口上
     *  2. 会话启动时执行 BindUdp，绑好后在 onListening 回调里连续发出 3 个 SendDatagramTo
     * When：
     *  执行：SocketRunner 协议线程执行 3 个 SendDatagramTo
     * Then：
     *  1. 接收端收到 3 个数据报，每个 length 与期望长度一致
     *  2. 每个数据报内容与期望字节逐一相等（验证复用的 DatagramPacket.setData 更新了数据与长度）
     *  3. 会话调用序列只有 start、listening 1、stop，没有 error
     */
    @Test
    fun `同一目标连续发送多个不同长度的数据报内容精确匹配`() {
        DatagramSocket(InetSocketAddress("127.0.0.1", 0)).use { phone ->
            phone.soTimeout = 5_000
            val payloads = listOf(
                ByteArray(1) { 0x5A },
                ByteArray(37) { (it * 7).toByte() },
                ByteArray(1400) { (it % 251).toByte() },
            )
            val session = ScriptedSession()
            session.onStart = { listOf(SessionAction.BindUdp(1, SessionChannel.KEEPALIVE, "127.0.0.1", 0)) }
            session.onListen = { _, _ ->
                payloads.map { SessionAction.SendDatagramTo(1, "127.0.0.1", phone.localPort, it) }
            }
            val runner = runner(session)

            for ((index, expected) in payloads.withIndex()) {
                val packet = DatagramPacket(ByteArray(4096), 4096)
                phone.receive(packet)
                assertEquals(expected.size, packet.length, "第 ${index + 1} 个数据报长度")
                assertContentEquals(expected, packet.data.copyOf(packet.length), "第 ${index + 1} 个数据报内容")
            }
            runner.close()
            assertTrue(runner.isTerminated)
            assertEquals(listOf("start", "listening 1", "stop"), session.calls)
        }
    }

    /**
     * 用例描述：同一 UDP socket 依次向目标 A、目标 B、再回到目标 A 发送，验证缓存目标地址随端口切换更新且不串包不丢包
     * 预制条件：本机回环上有 A、B 两个不同端口的接收端 socket；会话绑定一个本地端口为 0 的 UDP socket
     * 输入参数：A1（2 字节）、B1（5 字节）、A2（64 字节，内容与 A1 不同）
     * 预期结果：A 按顺序收到 A1、A2 且没有额外数据报；B 只收到 B1 且没有额外数据报；会话无 onIoError
     *
     * Given：
     *  1. 接收端 A、B 分别绑在 127.0.0.1 的两个不同临时端口上
     *  2. 会话启动时执行 BindUdp，绑好后在 onListening 回调里依次发 A1 → B1 → A2
     * When：
     *  执行：SocketRunner 协议线程执行 3 个 SendDatagramTo（目标端口在 A/B 间切换）
     * Then：
     *  1. A 收到的第一包内容等于 A1、第二包等于 A2，长度分别精确为 2 和 64
     *  2. B 收到的包内容等于 B1，长度精确为 5
     *  3. 两个接收端在短超时内都收不到多余的包（不串包、不重复）
     *  4. 会话调用序列为 start、listening 1、stop，没有 error
     */
    @Test
    fun `目标切换后缓存地址更新且来回发送都正确`() {
        DatagramSocket(InetSocketAddress("127.0.0.1", 0)).use { receiverA ->
            DatagramSocket(InetSocketAddress("127.0.0.1", 0)).use { receiverB ->
                receiverA.soTimeout = 5_000
                receiverB.soTimeout = 5_000
                val toA1 = "A1".bytes()
                val toB1 = "B-one".bytes()
                val toA2 = ByteArray(64) { (it + 1).toByte() }
                val session = ScriptedSession()
                session.onStart = { listOf(SessionAction.BindUdp(1, SessionChannel.KEEPALIVE, "127.0.0.1", 0)) }
                session.onListen = { _, _ ->
                    listOf(
                        SessionAction.SendDatagramTo(1, "127.0.0.1", receiverA.localPort, toA1),
                        SessionAction.SendDatagramTo(1, "127.0.0.1", receiverB.localPort, toB1),
                        SessionAction.SendDatagramTo(1, "127.0.0.1", receiverA.localPort, toA2),
                    )
                }
                val runner = runner(session)

                assertContentEquals(toA1, receiveDatagram(receiverA), "A 的第一个数据报")
                assertContentEquals(toB1, receiveDatagram(receiverB), "B 的唯一数据报")
                assertContentEquals(toA2, receiveDatagram(receiverA), "A 的第二个数据报")
                receiverA.soTimeout = 200
                receiverB.soTimeout = 200
                assertFailsWith<SocketTimeoutException>("A 不应收到多余数据报") {
                    receiveDatagram(receiverA)
                }
                assertFailsWith<SocketTimeoutException>("B 不应收到多余数据报") {
                    receiveDatagram(receiverB)
                }
                runner.close()
                assertTrue(runner.isTerminated)
                assertEquals(listOf("start", "listening 1", "stop"), session.calls)
            }
        }
    }

    /**
     * 用例描述：同一 UDP socket 在同一端口上切换目标主机地址（127.0.0.1 ↔ 127.0.0.2），验证主机变化时重新解析并准确送达对应地址
     * 预制条件：同一端口上分别在 127.0.0.1、127.0.0.2 绑两个接收端 socket（Linux 回环 127.0.0.0/8 均为本机）；
     *          会话绑定一个 UDP socket
     * 输入参数：目标 host=127.0.0.1 与 host=127.0.0.2，port 相同
     * 预期结果：127.0.0.1 的接收端只收到第一个数据报，127.0.0.2 的接收端只收到第二个数据报，内容与长度精确匹配
     *
     * Given：
     *  1. 接收端 A 绑在 127.0.0.1:port、接收端 B 绑在 127.0.0.2:port（同一端口）
     *  2. 会话启动时执行 BindUdp，绑好后依次发往 127.0.0.1:port 和 127.0.0.2:port
     * When：
     *  执行：SocketRunner 协议线程执行 2 个 SendDatagramTo（仅 host 不同、port 相同）
     * Then：
     *  1. A 收到的包长度精确为 11 且内容等于第一个数据报
     *  2. B 收到的包长度精确为 29 且内容等于第二个数据报（主机切换后缓存的地址确实更新为 127.0.0.2）
     *  3. 两个接收端在短超时内都收不到多余的包
     *  4. 会话调用序列为 start、listening 1、stop，没有 error
     */
    @Test
    fun `同一端口主机地址变化后重新解析并送达`() {
        // 这段用例依赖 Linux 的 127.0.0.0/8 回环别名；macOS 默认只有 127.0.0.1。
        val loopbackAlias = try {
            DatagramSocket(null).use {
                it.bind(InetSocketAddress("127.0.0.2", 0))
            }
            true
        } catch (e: IOException) {
            false
        }
        Assume.assumeTrue("当前系统没有 127.0.0.2 回环别名，跳过 Linux 专用用例", loopbackAlias)

        val first = ByteArray(11) { (it + 3).toByte() }
        val second = ByteArray(29) { (it * 5).toByte() }
        val receiverA = DatagramSocket(null).also {
            it.reuseAddress = true
            it.bind(InetSocketAddress("127.0.0.1", 0))
            it.soTimeout = 5_000
        }
        val port = receiverA.localPort
        val receiverB = DatagramSocket(null).also {
            it.reuseAddress = true
            it.bind(InetSocketAddress("127.0.0.2", port))
            it.soTimeout = 5_000
        }
        receiverA.use {
            receiverB.use {
                val session = ScriptedSession()
                session.onStart = { listOf(SessionAction.BindUdp(1, SessionChannel.KEEPALIVE, "127.0.0.1", 0)) }
                session.onListen = { _, _ ->
                    listOf(
                        SessionAction.SendDatagramTo(1, "127.0.0.1", port, first),
                        SessionAction.SendDatagramTo(1, "127.0.0.2", port, second),
                    )
                }
                val runner = runner(session)

                val packetA = DatagramPacket(ByteArray(4096), 4096)
                receiverA.receive(packetA)
                assertEquals(first.size, packetA.length, "发往 127.0.0.1 的数据报长度")
                assertContentEquals(first, packetA.data.copyOf(packetA.length), "发往 127.0.0.1 的数据报内容")
                val packetB = DatagramPacket(ByteArray(4096), 4096)
                receiverB.receive(packetB)
                assertEquals(second.size, packetB.length, "发往 127.0.0.2 的数据报长度")
                assertContentEquals(second, packetB.data.copyOf(packetB.length), "发往 127.0.0.2 的数据报内容")
                receiverA.soTimeout = 200
                receiverB.soTimeout = 200
                assertFailsWith<SocketTimeoutException>("127.0.0.1 不应收到多余数据报") {
                    receiveDatagram(receiverA)
                }
                assertFailsWith<SocketTimeoutException>("127.0.0.2 不应收到多余数据报") {
                    receiveDatagram(receiverB)
                }
                runner.close()
                assertTrue(runner.isTerminated)
                assertEquals(listOf("start", "listening 1", "stop"), session.calls)
            }
        }
    }

    /**
     * 用例描述：经 connect 的 UDP socket 连续发送多个不同长度数据报，验证复用的 sendPacket 长度更新正确
     * 预制条件：本机回环上有接收端 socket；会话 OpenUdp 连接该接收端
     * 输入参数：3 个长度依次为 1、23、1200 字节且内容各不相同的数据报
     * 预期结果：接收端按顺序收到全部 3 个数据报，长度与内容精确匹配
     *
     * Given：
     *  1. 接收端 DatagramSocket 绑在 127.0.0.1 的临时端口上
     *  2. 会话启动时 OpenUdp 到接收端，随后连续发出 3 个 SendDatagram
     * When：
     *  执行：SocketRunner 协议线程执行 3 个 SendDatagram（复用同一个 DatagramPacket）
     * Then：
     *  1. 接收端收到 3 个数据报，每个 length 与期望长度一致
     *  2. 每个数据报的字节内容与期望精确相等
     *  3. 会话调用序列只有 start、stop，没有 error
     */
    @Test
    fun `连接型UDP连续发送多个不同长度数据报长度更新正确`() {
        DatagramSocket(InetSocketAddress("127.0.0.1", 0)).use { phone ->
            phone.soTimeout = 5_000
            val payloads = listOf(
                ByteArray(1) { 0x33 },
                ByteArray(23) { (it * 3).toByte() },
                ByteArray(1200) { (it % 251).toByte() },
            )
            val session = ScriptedSession()
            session.onStart = {
                listOf(SessionAction.OpenUdp(1, SessionChannel.KEEPALIVE, "127.0.0.1", "127.0.0.1", phone.localPort)) +
                    payloads.map { SessionAction.SendDatagram(1, it) }
            }
            val runner = runner(session)

            for ((index, expected) in payloads.withIndex()) {
                val packet = DatagramPacket(ByteArray(4096), 4096)
                phone.receive(packet)
                assertEquals(expected.size, packet.length, "第 ${index + 1} 个数据报长度")
                assertContentEquals(expected, packet.data.copyOf(packet.length), "第 ${index + 1} 个数据报内容")
            }
            runner.close()
            assertTrue(runner.isTerminated)
            assertEquals(listOf("start", "stop"), session.calls)
        }
    }

    /**
     * 用例描述：不 connect 的 UDP socket 发送超限数据报被系统拒绝时，通过 onIoError 报告错误，之后仍能正常发送
     * 预制条件：本机回环有接收端；会话绑定 UDP socket，先发一个超过 UDP 最大载荷（65507 字节）的数据报
     * 输入参数：第一个数据报 70000 字节（触发 IOException），onError 回调里返回一个 17 字节的正常数据报
     * 预期结果：onIoError 收到以"发 UDP 数据报（127.0.0.1:端口）失败"开头的错误信息；随后正常数据报被接收端精确收到
     *
     * Given：
     *  1. 接收端 DatagramSocket 绑在 127.0.0.1 的临时端口上
     *  2. 会话 BindUdp 后在 onListening 回调里先发 70000 字节数据报
     * When：
     *  执行：SocketRunner 协议线程执行超长 SendDatagramTo，失败后在 onError 回调里再发一个正常 SendDatagramTo
     * Then：
     *  1. 错误消息以"发 UDP 数据报（127.0.0.1:端口）失败"开头
     *  2. 接收端收到 17 字节正常数据报，内容精确匹配
     *  3. 会话调用序列为 start、listening 1、error 1、stop
     */
    @Test
    fun `超长数据报发送失败时报告错误且后续仍可发送`() {
        DatagramSocket(InetSocketAddress("127.0.0.1", 0)).use { phone ->
            phone.soTimeout = 5_000
            val normal = ByteArray(17) { (it + 1).toByte() }
            val errors: MutableList<String> = Collections.synchronizedList(ArrayList())
            val session = ScriptedSession()
            session.onStart = { listOf(SessionAction.BindUdp(1, SessionChannel.KEEPALIVE, "127.0.0.1", 0)) }
            session.onListen = { _, _ ->
                listOf(SessionAction.SendDatagramTo(1, "127.0.0.1", phone.localPort, ByteArray(70_000)))
            }
            session.onError = { _, message ->
                errors += message
                listOf(SessionAction.SendDatagramTo(1, "127.0.0.1", phone.localPort, normal))
            }
            val runner = runner(session)

            assertContentEquals(normal, receiveDatagram(phone), "失败后发送的正常数据报")
            runner.close()
            assertTrue(runner.isTerminated)
            assertTrue(
                errors.single().startsWith("发 UDP 数据报（127.0.0.1:${phone.localPort}）失败"),
                errors.toString(),
            )
            assertEquals(listOf("start", "listening 1", "error 1", "stop"), session.calls)
        }
    }

    /**
     * 用例描述：经 connect 的 UDP socket 发送超限数据报失败时，通过 onIoError 报告错误，之后仍能正常发送
     * 预制条件：本机回环有接收端；会话 OpenUdp 连接接收端，先发一个 70000 字节数据报
     * 输入参数：第一个数据报 70000 字节（触发 IOException），onError 回调里返回一个 13 字节的正常数据报
     * 预期结果：onIoError 收到"发 UDP 数据报失败"开头的错误信息；随后正常数据报被接收端精确收到
     *
     * Given：
     *  1. 接收端 DatagramSocket 绑在 127.0.0.1 的临时端口上
     *  2. 会话 OpenUdp 连接接收端，并在启动动作里先发 70000 字节数据报
     * When：
     *  执行：SocketRunner 协议线程执行超长 SendDatagram，失败后在 onError 回调里再发一个正常 SendDatagram
     * Then：
     *  1. 错误消息以"发 UDP 数据报失败"开头
     *  2. 接收端收到 13 字节正常数据报，内容精确匹配
     *  3. 会话调用序列为 start、error 1、stop
     */
    @Test
    fun `连接型UDP发送超长数据报失败时报告错误`() {
        DatagramSocket(InetSocketAddress("127.0.0.1", 0)).use { phone ->
            phone.soTimeout = 5_000
            val normal = ByteArray(13) { (it + 2).toByte() }
            val errors: MutableList<String> = Collections.synchronizedList(ArrayList())
            val session = ScriptedSession()
            session.onStart = {
                listOf(
                    SessionAction.OpenUdp(1, SessionChannel.KEEPALIVE, "127.0.0.1", "127.0.0.1", phone.localPort),
                    SessionAction.SendDatagram(1, ByteArray(70_000)),
                )
            }
            session.onError = { _, message ->
                errors += message
                listOf(SessionAction.SendDatagram(1, normal))
            }
            val runner = runner(session)

            assertContentEquals(normal, receiveDatagram(phone), "失败后发送的正常数据报")
            runner.close()
            assertTrue(runner.isTerminated)
            assertTrue(errors.single().startsWith("发 UDP 数据报失败"), errors.toString())
            assertEquals(listOf("start", "error 1", "stop"), session.calls)
        }
    }

    /**
     * 用例描述：绑定 UDP socket 时端口已被占用，通过 onIoError 报告绑定失败信息
     * 预制条件：本机回环上有一个已绑定且不允许复用的 UDP socket 占住端口
     * 输入参数：BindUdp 请求绑定 127.0.0.1:已被占用的端口
     * 预期结果：onIoError 收到以"绑 UDP（127.0.0.1:端口）失败"开头的错误信息，会话按 error 回调结束
     *
     * Given：
     *  1. 占位 DatagramSocket 关闭地址复用后绑在 127.0.0.1 的临时端口上
     *  2. 会话启动时执行 BindUdp 请求同一地址和端口
     * When：
     *  执行：SocketRunner 协议线程执行 BindUdp
     * Then：
     *  1. 错误消息以"绑 UDP（127.0.0.1:端口）失败"开头
     *  2. 会话调用序列为 start、error 1
     */
    @Test
    fun `UDP绑定失败时通过onIoError报告`() {
        DatagramSocket(InetSocketAddress("127.0.0.1", 0)).use { taken ->
            taken.reuseAddress = false
            val errors: MutableList<String> = Collections.synchronizedList(ArrayList())
            val session = ScriptedSession()
            session.onStart = { listOf(SessionAction.BindUdp(1, SessionChannel.KEEPALIVE, "127.0.0.1", taken.localPort)) }
            session.onError = { _, message ->
                errors += message
                session.end()
            }
            val runner = runner(session)

            assertTrue(runner.awaitTermination(5_000))
            assertTrue(errors.single().startsWith("绑 UDP（127.0.0.1:${taken.localPort}）失败"), errors.toString())
            assertEquals(listOf("start", "error 1"), session.calls)
        }
    }

    /**
     * 用例描述：不 connect 的 UDP socket 发送端口越界数据报时，通过 onIoError 精确上报而不是让异常逃到协议线程，之后合法目标仍能正常收发
     * 预制条件：本机回环有接收端 socket；会话绑定一个 UDP socket
     * 输入参数：先发 port=70000，再发 port=-1，最后发合法端口
     * 预期结果：前两次分别通过 onIoError 精确报告"发 UDP 数据报（127.0.0.1:端口）失败：IllegalArgumentException：port out of range:端口"，
     *          协议线程不崩溃，最后一次发送的数据报被接收端精确收到
     *
     * Given：
     *  1. 接收端 DatagramSocket 绑在 127.0.0.1 的临时端口上
     *  2. 会话 BindUdp 后在 onListening 回调里发 port=70000；onError 回调里发 port=-1；再次 onError 回调里发合法目标
     * When：
     *  执行：SocketRunner 协议线程执行 3 个 SendDatagramTo（前两个端口越界，最后一个合法）
     * Then：
     *  1. 两次 onIoError 消息与精确期望逐字相等
     *  2. 协议线程未因为异常失败（runner.failure 为 null）
     *  3. 接收端收到合法端口发来的 19 字节数据报，内容精确匹配
     *  4. 会话调用序列为 start、listening 1、error 1、error 1、stop
     */
    @Test
    fun `目标端口越界时上报错误且后续合法发送仍正常`() {
        DatagramSocket(InetSocketAddress("127.0.0.1", 0)).use { phone ->
            phone.soTimeout = 5_000
            val normal = ByteArray(19) { (it + 4).toByte() }
            val errors: MutableList<String> = Collections.synchronizedList(ArrayList())
            val session = ScriptedSession()
            session.onStart = { listOf(SessionAction.BindUdp(1, SessionChannel.KEEPALIVE, "127.0.0.1", 0)) }
            session.onListen = { _, _ ->
                listOf(SessionAction.SendDatagramTo(1, "127.0.0.1", 70_000, "bad-high".bytes()))
            }
            session.onError = { _, message ->
                errors += message
                if (errors.size == 1) {
                    listOf(SessionAction.SendDatagramTo(1, "127.0.0.1", -1, "bad-low".bytes()))
                } else {
                    listOf(SessionAction.SendDatagramTo(1, "127.0.0.1", phone.localPort, normal))
                }
            }
            val runner = runner(session)

            assertContentEquals(normal, receiveDatagram(phone), "端口越界失败后发往合法目标的数据报")
            runner.close()
            assertTrue(runner.isTerminated)
            assertEquals(
                listOf(
                    "发 UDP 数据报（127.0.0.1:70000）失败：IllegalArgumentException：port out of range:70000",
                    "发 UDP 数据报（127.0.0.1:-1）失败：IllegalArgumentException：port out of range:-1",
                ),
                errors.toList(),
            )
            assertNull(runner.failure, "协议线程不应因端口越界异常崩溃")
            assertEquals(listOf("start", "listening 1", "error 1", "error 1", "stop"), session.calls)
        }
    }

    /**
     * 用例描述：外部线程 submit 的任务抛 RuntimeException 时只记录日志并发诊断，协议线程继续处理后续任务并能正常停止
     * 预制条件：SocketRunner 已启动，会话按脚本记录调用
     * 输入参数：第一个任务抛 IllegalStateException("任务炸了")，第二个任务把执行结果写入 Box
     * 预期结果：发出唯一一条 SESSION 诊断且消息精确匹配；日志记录同一条消息；failure 保持 null；后续任务执行；
     *          stop 后正常结束、调用序列为 start、stop、最后事件为 Ended(LocalStop)
     *
     * Given：
     *  1. 启动 SocketRunner 并收集事件与日志
     *  2. 提交一个抛异常的任务并用 CountDownLatch 等待它执行
     * When：
     *  执行：提交后续任务 → 断言诊断与状态 → 调用 runner.stop()
     * Then：
     *  1. 断言诊断消息与日志内容精确匹配
     *  2. 断言 failure 为 null 且后续任务的结果被写回
     *  3. 断言正常停止且事件以 Ended(LocalStop) 结束
     */
    @Test
    fun submitTaskExceptionIsReportedAndProtocolThreadSurvives() {
        val session = ScriptedSession()
        val logs: MutableList<String> = Collections.synchronizedList(ArrayList())
        val runner = runner(session, SocketRunner.Options(threadName = prefix, log = { logs += it }))
        val thrown = CountDownLatch(1)
        runner.submit {
            thrown.countDown()
            throw IllegalStateException("任务炸了")
        }
        assertTrue(thrown.await(5, TimeUnit.SECONDS), "任务没有执行")
        val after = Box<String>()
        runner.submit { now ->
            after.set("后续任务到达：$now")
            emptyList()
        }
        assertTrue(after.get().startsWith("后续任务到达："), after.get())
        assertNull(runner.failure, "单个任务异常不能让协议线程失败")
        assertFalse(runner.isTerminated)
        assertTrue(events.none { it is SessionEvent.Ended }, "异常任务不应结束会话：$events")
        val diagnostics = events.filterIsInstance<SessionEvent.Diagnostic>()
        assertEquals(1, diagnostics.size, events.toString())
        assertEquals(SessionLayer.SESSION, diagnostics.single().layer)
        assertEquals("协议线程任务执行出错：IllegalStateException：任务炸了", diagnostics.single().message)
        assertTrue(
            logs.any { it == "协议线程任务执行出错：IllegalStateException：任务炸了" },
            logs.toString(),
        )
        runner.stop()
        assertTrue(runner.awaitTermination(5_000))
        assertNull(runner.failure)
        assertEquals(listOf("start", "stop"), session.calls)
        assertEquals(EndReason.LocalStop, (events.last() as SessionEvent.Ended).reason)
    }

    /**
     * 用例描述：任务里抛出 Error（不是 Exception）仍走原失败路径，runner.failure 记下该错误并收尾结束
     * 预制条件：SocketRunner 已启动，会话 stop 返回 Ended(LocalStop)
     * 输入参数：任务抛 AssertionError("严重错误")
     * 预期结果：runner.failure 为该 AssertionError 且消息精确匹配；会话调用序列为 start、stop；正常终止
     *
     * Given：
     *  1. 启动 SocketRunner
     *  2. 提交一个抛 AssertionError 的任务并等待执行
     * When：
     *  执行：等待 runner 结束
     * Then：
     *  1. 断言 failure 类型与消息精确匹配
     *  2. 断言会话调用序列为 start、stop
     *  3. 断言 runner 已终止且只收到一次 Ended
     */
    @Test
    fun submitTaskErrorStillFailsTheRunner() {
        val session = ScriptedSession()
        val runner = runner(session)
        val thrown = CountDownLatch(1)
        runner.submit {
            thrown.countDown()
            throw AssertionError("严重错误")
        }
        assertTrue(thrown.await(5, TimeUnit.SECONDS), "任务没有执行")
        assertTrue(runner.awaitTermination(5_000))
        val failure = assertIs<AssertionError>(runner.failure)
        assertEquals("严重错误", failure.message)
        assertEquals(listOf("start", "stop"), session.calls)
        val ended = events.filterIsInstance<SessionEvent.Ended>()
        assertEquals(1, ended.size, events.toString())
        assertEquals(EndReason.LocalStop, ended.single().reason)
    }

    /**
     * 协议线程因未预期 Error 退出时，队列里尚未处理的 Input.Data / Input.Datagram 的读缓冲也要归还 BufferPool，
     * 不能因为异常路径把池里的缓冲永久占住。
     */
    @Test
    fun fatalProtocolExitReturnsQueuedInputBuffersToPool() {
        val session = ScriptedSession()
        val runner = runner(session)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        runner.submit {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            throw AssertionError("协议线程失败")
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        val bufferPoolClass = SocketRunner::class.java.declaredClasses.single { it.simpleName == "BufferPool" }
        val pool = bufferPoolClass.declaredConstructors.single().let {
            it.isAccessible = true
            it.newInstance(2, 16)
        }
        val free = bufferPoolClass.getDeclaredField("free").let {
            it.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            it.get(pool) as ArrayBlockingQueue<ByteArray>
        }
        val dataBuffer = free.poll()!!
        val datagramBuffer = free.poll()!!
        assertTrue(free.isEmpty())

        val inputClass = SocketRunner::class.java.declaredClasses.single { it.simpleName == "Input" }
        fun newInput(name: String, id: Int, buffer: ByteArray, length: Int): Any {
            val type = inputClass.declaredClasses.single { it.simpleName == name }
            val ctor = type.declaredConstructors.single().apply { isAccessible = true }
            return ctor.newInstance(id, buffer, length, pool)
        }
        val queue = SocketRunner::class.java.getDeclaredField("queue").let {
            it.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            it.get(runner) as ArrayBlockingQueue<Any>
        }
        assertTrue(queue.offer(newInput("Data", 1, dataBuffer, 4)))
        assertTrue(queue.offer(newInput("Datagram", 2, datagramBuffer, 6)))

        release.countDown()
        assertTrue(runner.awaitTermination(5_000))
        val failure = assertIs<AssertionError>(runner.failure)
        assertEquals("协议线程失败", failure.message)
        assertEquals(2, free.size, "未处理的 Data/Datagram 缓冲应归还 BufferPool")
        assertTrue(free.contains(dataBuffer))
        assertTrue(free.contains(datagramBuffer))
        assertTrue(queue.isEmpty(), "退出时队列应排空")
        assertTrue(session.calls.none { it.startsWith("data") || it.startsWith("datagram") }, session.calls.toString())
    }

    /** 取输出流时抛运行时异常的 socket，用来触发写线程的 Throwable 兜底分支。 */
    private class FailingOutputSocket(private val real: Socket) : Socket() {
        override fun getOutputStream(): OutputStream = throw IllegalStateException("写流坏了")
        override fun getInputStream(): InputStream = real.getInputStream()
        override fun close() = real.close()
        override fun isClosed(): Boolean = real.isClosed
    }

    private fun replaceConnectionSocket(runner: SocketRunner, id: Int) {
        val lockField = SocketRunner::class.java.getDeclaredField("lock").apply { isAccessible = true }
        val resourcesField = SocketRunner::class.java.getDeclaredField("resources").apply { isAccessible = true }
        synchronized(lockField.get(runner)) {
            val resources = resourcesField.get(runner) as Map<*, *>
            val connection = resources[id]!!
            val socketField = connection.javaClass.getDeclaredField("socket").apply { isAccessible = true }
            val real = socketField.get(connection) as Socket
            socketField.set(connection, FailingOutputSocket(real))
        }
    }

    /**
     * 用例描述：写线程遇到运行时异常（不是 IOException）时向会话报告写失败并关闭连接，线程不静默退出
     * 预制条件：SocketRunner 连接本机回环的临时服务端；写线程启动时把连接的 socket 换成取输出流会抛 IllegalStateException 的桩
     * 输入参数：连接建立后写线程立即取输出流失败
     * 预期结果：会话收到 onIoError("写失败：IllegalStateException：写流坏了")并结束；对端读到连接关闭；无线程残留
     *
     * Given：
     *  1. 回环上临时服务端等待连接
     *  2. 会话启动时主动连接，onThreadStart 在写线程启动前替换 socket
     * When：
     *  执行：等待写线程失败并结束会话
     * Then：
     *  1. 错误消息精确匹配"写失败：IllegalStateException：写流坏了"
     *  2. 会话调用序列为 start、connected 1、error 1，事件以 Ended(LocalStop) 结束
     *  3. 对端读到连接结束，runner 终止且无线程残留
     */
    @Test
    fun writerRuntimeExceptionIsReportedAndClosesConnection() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { phone ->
            val session = ScriptedSession()
            val error = Box<String>()
            val connected = CountDownLatch(1)
            session.onStart = { listOf(SessionAction.Connect(1, SessionChannel.VIDEO, "127.0.0.1", phone.localPort)) }
            session.onConnect = { connected.countDown(); emptyList() }
            session.onError = { _, message ->
                error.set(message)
                session.end()
            }
            val videoStarts = AtomicInteger()
            val runnerRef = AtomicReference<SocketRunner>()
            val runner = SocketRunner(
                session,
                { events += it },
                SocketRunner.Options(
                    threadName = prefix,
                    onThreadStart = { channel ->
                        if (channel == SessionChannel.VIDEO && videoStarts.incrementAndGet() == 2) {
                            replaceConnectionSocket(runnerRef.get(), 1)
                            // 等协议线程先处理 Connected，保证调用顺序确定。
                            connected.await(5, TimeUnit.SECONDS)
                        }
                    },
                ),
            )
            runnerRef.set(runner)
            runners += runner
            runner.start()
            phone.accept().use { peer ->
                peer.soTimeout = 5_000
                assertTrue(runner.awaitTermination(5_000))
                val read = try {
                    peer.getInputStream().read()
                } catch (e: java.net.SocketException) {
                    -1
                }
                assertEquals(-1, read, "写线程失败后连接被关闭")
            }
            assertEquals("写失败：IllegalStateException：写流坏了", error.get())
            assertEquals(listOf("start", "connected 1", "error 1"), session.calls)
            assertNull(runner.failure)
            assertEquals(EndReason.LocalStop, (events.last() as SessionEvent.Ended).reason)
            assertNoThreadsLeft()
        }
    }

    private companion object {
        val COUNTER = AtomicInteger()
    }
}
