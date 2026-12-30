package io.github.gcbond.openhc.core.session

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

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

    private companion object {
        val COUNTER = AtomicInteger()
    }
}
