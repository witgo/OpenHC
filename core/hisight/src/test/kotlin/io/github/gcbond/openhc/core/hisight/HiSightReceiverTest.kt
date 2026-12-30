package io.github.gcbond.openhc.core.hisight

import io.github.gcbond.openhc.core.common.MalformedMessageException
import io.github.gcbond.openhc.core.common.toHex
import io.github.gcbond.openhc.core.hisight.control.ControlFrameDecoder
import io.github.gcbond.openhc.core.hisight.control.ControlFraming
import io.github.gcbond.openhc.core.hisight.control.RtspParser
import io.github.gcbond.openhc.core.hisight.crypto.AesCtr
import java.security.SecureRandom
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 会话状态机：PLAY 的时机、输入通道、各种结束方式。手机一侧用合成报文模拟。 */
class HiSightReceiverTest {
    private val key = ByteArray(16) { (0x30 + it).toByte() }

    /** 模拟手机：加密自己的报文，解密并解析会话发出的控制帧。 */
    private inner class Phone {
        val ctr = AesCtr(key)
        val random = SecureRandom()
        var encrypted = false

        fun frame(text: String): ByteArray {
            val plain = ascii(text)
            return ControlFraming.encode(if (encrypted) ctr.seal(plain, random) else plain)
        }

        fun request(method: String, cseq: Int, body: String) =
            frame("$method rtsp://example.invalid/s RTSP/1.0\r\nCSeq: $cseq\r\nContent-Type: text/parameters\r\nContent-Length: ${body.length}\r\n\r\n$body")

        /** 解开会话发往控制连接的帧，返回首行。 */
        fun read(outputs: List<HiSightOutput>): List<String> = outputs.filterIsInstance<HiSightOutput.Send>()
            .filter { it.channel == HiSightChannel.CONTROL }
            .map { send ->
                val decoder = ControlFrameDecoder()
                decoder.append(send.bytes, 0, send.bytes.size)
                val payload = decoder.next()!!
                val plain = if (encrypted) ctr.open(payload) else payload
                RtspParser.parse(plain).firstLine + "#" + RtspParser.parse(plain).cseq
            }
    }

    private fun session(config: HiSightConfig = HiSightConfig(640, 480, 640, 480, 30, 160), sink: AccessUnitSink = AccessUnitSink { }) =
        HiSightReceiver(key, config, SecureRandom(), sink, TimeZone.getTimeZone("UTC"))

    private fun HiSightReceiver.feed(bytes: ByteArray) = feedControl(bytes, 0, bytes.size, 0L)

    /** 推进到 SETUP 应答之后，返回这一步的输出。 */
    private fun negotiate(s: HiSightReceiver, phone: Phone, transport: String, uibc: String? = null, device: String? = null): List<HiSightOutput> {
        s.start()
        s.feed(phone.frame("RTSP/1.0 200 OK\r\nCSeq: 1\r\n\r\n") +
            phone.frame("ANNOUNCE * RTSP/1.0\r\nCSeq: 8\r\nContent-Type: text/parameters\r\nContent-Length: 55\r\n\r\nencrypt_description: encrypt_list=aes128ctr;version=1\r\n"))
        phone.encrypted = true
        assertEquals(listOf("RTSP/1.0 200 OK#9", "OPTIONS * RTSP/1.0#2"), phone.read(s.feed(phone.frame("OPTIONS * RTSP/1.0\r\nCSeq: 9\r\n\r\n"))))
        s.feed(phone.frame("RTSP/1.0 200 OK\r\nCSeq: 2\r\n\r\n"))
        var m4 = "his_video_formats: codecs 1;width 640;height 480;fps 30\r\n"
        if (uibc != null) m4 += "his_uibc_capability: $uibc\r\n"
        if (device != null) m4 += "his_device_type: $device\r\n"
        assertEquals(listOf("RTSP/1.0 200 OK#11"), phone.read(s.feed(phone.request("SET_PARAMETER", 11, m4))))
        assertEquals(listOf("RTSP/1.0 200 OK#12", "SETUP * RTSP/1.0#3"),
            phone.read(s.feed(phone.request("SET_PARAMETER", 12, "his_trigger_method: SETUP\r\n"))))
        return s.feed(phone.frame("RTSP/1.0 200 OK\r\nCSeq: 3\r\nTransport: $transport\r\n\r\n"))
    }

    @Test
    fun playWaitsForBothConnectionsInEitherOrder() {
        for (videoFirst in listOf(true, false)) {
            val phone = Phone()
            val s = session()
            val setup = negotiate(s, phone, "RTP/AVP/TCP;unicast;server_port=5000;remotectl_port=5001")
            assertEquals(listOf(5000, 5001), setup.filterIsInstance<HiSightOutput.Connect>().map { it.port })
            val first = if (videoFirst) s.onVideoConnected() else s.onRemoteControlConnected()
            assertTrue(first.isEmpty())
            val second = if (videoFirst) s.onRemoteControlConnected() else s.onVideoConnected()
            assertEquals(listOf("PLAY * RTSP/1.0#4"), phone.read(second))
            val played = s.feed(phone.frame("RTSP/1.0 200 OK\r\nCSeq: 4\r\n\r\n"))
            assertEquals(listOf<HiSightOutput>(HiSightOutput.PlayAccepted), played)
            // 视频连接正常结束：发 TEARDOWN 并结束。
            val end = s.onVideoClosed()
            assertEquals(listOf("TEARDOWN  RTSP/1.0#5"), phone.read(end))
            assertEquals(HiSightEndReason.VIDEO_CLOSED, (end.last() as HiSightOutput.Ended).reason)
        }
    }

    @Test
    fun withoutRemotePortPlayFollowsVideo() {
        val phone = Phone()
        val s = session()
        val setup = negotiate(s, phone, "RTP/AVP/UDP;unicast;server_port=5000;rtcp_port=-1")
        assertEquals(listOf(HiSightChannel.VIDEO), setup.filterIsInstance<HiSightOutput.Connect>().map { it.channel })
        assertFailsWith<IllegalStateException> { s.onRemoteControlConnected() }
        assertEquals(listOf("PLAY * RTSP/1.0#4"), phone.read(s.onVideoConnected()))
        assertFailsWith<IllegalStateException> { s.onVideoConnected() }
    }

    @Test
    fun connectBeforeSetupIsAProgrammingError() {
        val s = session()
        s.start()
        assertFailsWith<IllegalStateException> { s.onVideoConnected() }
        assertFailsWith<IllegalStateException> { s.start() }
        assertFailsWith<IllegalStateException> { session().feedControl(ByteArray(1), 0, 1, 0) }
    }

    @Test
    fun inputsFlowOnlyWhenRemoteIsOpenAndAreReleasedOnShutdown() {
        val phone = Phone()
        val config = HiSightConfig(640, 480, 640, 480, 30, 160, touchInput = true, keyInput = true)
        val s = session(config)
        val events = "left_key_up, left_key_down, left_move, left_point_up, left_point_down"
        val setup = negotiate(s, phone, "RTP/AVP/TCP;unicast;server_port=5000;remotectl_port=5001",
            uibc = "input_category_list=GENERIC;generic_cap_list=$events;", device = "source_device_type 7;device_type 4;subtype 0;")
        val negotiated = setup.filterIsInstance<HiSightOutput.StreamNegotiated>().single()
        assertTrue(negotiated.touchInput && negotiated.keyInput && !negotiated.textInput)

        val down = HiSightInput.Touch(HiSightInput.Touch.Action.DOWN, listOf(HiSightInput.Point(0, 10, 10)), 640, 480)
        assertTrue(s.sendInput(down).isEmpty(), "回控未连上时输入被丢弃")
        s.onVideoConnected()
        s.onRemoteControlConnected()
        val sent = s.sendInput(down)
        assertEquals(HiSightChannel.REMOTE_CONTROL, (sent.single() as HiSightOutput.Send).channel)
        s.sendInput(HiSightInput.Key(HiSightInput.Key.Action.DOWN, 29, 0))
        assertFailsWith<IllegalStateException> { s.sendInput(down) }
        assertFailsWith<IllegalArgumentException> { s.sendInput(HiSightInput.Text("A")) }

        val end = s.shutdown()
        val remote = end.filterIsInstance<HiSightOutput.Send>().filter { it.channel == HiSightChannel.REMOTE_CONTROL }
        assertEquals(2, remote.size, "抬起触点和按键")
        assertEquals(listOf("TEARDOWN  RTSP/1.0#5"), phone.read(end))
        assertEquals(HiSightEndReason.LOCAL_SHUTDOWN, (end.last() as HiSightOutput.Ended).reason)
        assertTrue(s.sendInput(down).isEmpty())
        assertTrue(s.shutdown().isEmpty())
    }

    @Test
    fun inputsRequireRemotePortWhenAdvertised() {
        val phone = Phone()
        val config = HiSightConfig(640, 480, 640, 480, 30, 160, touchInput = true)
        val s = session(config)
        // 声明了触摸、手机没给回控端口：不断开，这次不能触控，写一条说明。
        val out = negotiate(s, phone, "RTP/AVP/TCP;unicast;server_port=5000",
            uibc = "input_category_list=GENERIC;generic_cap_list=left_point_down, left_point_up, left_move;")
        assertTrue(out.filterIsInstance<HiSightOutput.Note>().any { "回控端口" in it.text })
        assertEquals(false, out.filterIsInstance<HiSightOutput.StreamNegotiated>().single().touchInput)
        assertTrue(out.none { it is HiSightOutput.Connect && it.channel == HiSightChannel.REMOTE_CONTROL })
        assertFailsWith<IllegalStateException> { session().sendInput(HiSightInput.Text("A")) }
    }

    @Test
    fun remoteClosedEndsSessionWithTeardown() {
        val phone = Phone()
        val config = HiSightConfig(640, 480, 640, 480, 30, 160, touchInput = true)
        val s = session(config)
        negotiate(s, phone, "RTP/AVP/TCP;unicast;server_port=5000;remotectl_port=5001",
            uibc = "input_category_list=GENERIC;generic_cap_list=left_point_down, left_point_up, left_move;")
        s.onVideoConnected()
        s.onRemoteControlConnected()
        s.sendInput(HiSightInput.Touch(HiSightInput.Touch.Action.DOWN, listOf(HiSightInput.Point(0, 1, 1)), 640, 480))
        assertFailsWith<MalformedMessageException> { s.feedRemoteControl(ByteArray(3), 0, 3) }
        val end = s.onRemoteControlClosed()
        assertTrue(end.filterIsInstance<HiSightOutput.Send>().none { it.channel == HiSightChannel.REMOTE_CONTROL })
        assertEquals(listOf("TEARDOWN  RTSP/1.0#5"), phone.read(end))
        assertEquals(HiSightEndReason.REMOTE_CONTROL_CLOSED, (end.last() as HiSightOutput.Ended).reason)
    }

    @Test
    fun controlClosedEndsWithoutTeardownUnlessHalfFrame() {
        val phone = Phone()
        val s = session()
        negotiate(s, phone, "RTP/AVP/TCP;unicast;server_port=5000")
        val end = s.onControlClosed()
        assertTrue(phone.read(end).isEmpty())
        assertEquals(HiSightEndReason.CONTROL_CLOSED, (end.last() as HiSightOutput.Ended).reason)

        val phone2 = Phone()
        val s2 = session()
        negotiate(s2, phone2, "RTP/AVP/TCP;unicast;server_port=5000")
        s2.feed(byteArrayOf(0, 0))
        assertFailsWith<MalformedMessageException> { s2.onControlClosed() }
        assertEquals(listOf("TEARDOWN  RTSP/1.0#4"), phone2.read(s2.shutdown()))
    }

    @Test
    fun videoFramesReachSinkAndVideoErrorsSurface() {
        val phone = Phone()
        val frames = ArrayList<ByteArray>()
        val gaps = ArrayList<VideoGap?>()
        val s = session(sink = AccessUnitSink { frames += it.copyBytes(); gaps += it.gapBefore })
        negotiate(s, phone, "RTP/AVP/TCP;unicast;server_port=5000")
        val es = byteArrayOf(0, 0, 0, 1, 0x65, 1, 2, 3)
        val sealed = AesCtr(key).seal(es, SecureRandom())
        val pes = byteArrayOf(0, 0, 1, 0xE0.toByte(), 0, 0, 0x84.toByte(), 0x80.toByte(), 5, 0x21, 0, 1, 0, 1) + sealed
        val rtp = byteArrayOf(0x80.toByte(), 0xE0.toByte(), 0, 1, 0, 0, 0, 0, 0, 0, 0, 1) + pes
        val packet = byteArrayOf(0, 0, 0, rtp.size.toByte()) + rtp
        s.feedVideo(packet, 0, packet.size)
        assertEquals(1, frames.size)
        assertTrue(es.contentEquals(frames[0]))
        // 同一序号再来一次 = 重复包：只算断档（手机拥塞时会整批丢帧，序号会跳），这一包是完整的一帧，照交并带上断档情况。
        s.feedVideo(packet, 0, packet.size)
        assertEquals(2, frames.size)
        assertEquals(null, gaps[0])
        assertEquals(1, gaps[1]!!.receivedSequence)
        // SSRC 变了才是真错：视频流失败，错误报出来。
        val other = rtp.copyOf().also { it[3] = 2; it[11] = 2 }
        val bad = byteArrayOf(0, 0, 0, other.size.toByte()) + other
        assertFailsWith<MalformedMessageException> { s.feedVideo(bad, 0, bad.size) }
        assertFailsWith<MalformedMessageException> { s.onVideoClosed() }
        assertEquals(listOf("TEARDOWN  RTSP/1.0#4"), phone.read(s.shutdown()))
    }

    /** 送一条正文为 [body] 的 ANNOUNCE（在手机应答车机开头那条之后），返回这一步的输出。 */
    private fun announce(s: HiSightReceiver, phone: Phone, body: String): List<HiSightOutput> {
        s.start()
        return s.feed(phone.frame("RTSP/1.0 200 OK\r\nCSeq: 1\r\n\r\n") +
            phone.frame("ANNOUNCE * RTSP/1.0\r\nCSeq: 8\r\nContent-Type: text/parameters\r\nContent-Length: ${body.length}\r\n\r\n$body"))
    }

    /** 鸿蒙 4.x 的手机按「正好一行」的旧规则被拒；这些写法都接受，并交出诊断说明，之后照常切到加密。 */
    @Test
    fun announceVariantsAreAcceptedWithANote() {
        val variants = listOf(
            "encrypt_description: encrypt_list=aes128ctr;version=1",
            "encrypt_description: encrypt_list=aes128ctr;version=1\n",
            "encrypt_description: encrypt_list=aes128ctr;version=1\r\n\r\n",
            "encrypt_description: encrypt_list=aes128ctr;version=1\r\nencrypt_option: 2\r\n",
            "encrypt_description: encrypt_list=aes128ctr,sm4ctr;version=1\r\n",
            "encrypt_description: encrypt_list=AES128CTR;version=1;mode=2\r\n",
            "encrypt_description: encrypt_list=aes128ctr\r\n",
            "\r\nencrypt_description:encrypt_list = aes128ctr ; version = 1\r\n",
        )
        for (body in variants) {
            val phone = Phone()
            val s = session()
            val out = announce(s, phone, body)
            assertEquals(listOf("RTSP/1.0 200 OK#8"), phone.read(out), body)
            val note = out.filterIsInstance<HiSightOutput.Note>().single()
            assertTrue("encrypt_description" in note.text && "\r" !in note.text && "\n" !in note.text, note.text)
            phone.encrypted = true
            assertEquals(listOf("RTSP/1.0 200 OK#9", "OPTIONS * RTSP/1.0#2"), phone.read(s.feed(phone.frame("OPTIONS * RTSP/1.0\r\nCSeq: 9\r\n\r\n"))), body)
        }
    }

    /** 不认识的写法里万一带着密钥一类的长串，诊断说明里只写长度。 */
    @Test
    fun longTokensInAnAnnounceAreNotShown() {
        val token = "0123456789abcdef0123456789ABCDEF"
        val phone = Phone()
        val out = announce(session(), phone, "encrypt_description: encrypt_list=aes128ctr;version=1;key=$token\r\nencrypt_option: 2\r\n")
        val note = out.filterIsInstance<HiSightOutput.Note>().single()
        assertTrue(token !in note.text && "<隐去 32 字符>" in note.text && "encrypt_list=aes128ctr" in note.text, note.text)
    }

    @Test
    fun standardAnnounceHasNoNote() {
        val out = announce(session(), Phone(), "encrypt_description: encrypt_list=aes128ctr;version=1\r\n")
        assertTrue(out.none { it is HiSightOutput.Note })
    }

    /** 加密选择之后不发 OPTIONS、直接查能力和设能力：照常应答，只记一条说明；之后能照常走到 SETUP。 */
    @Test
    fun capabilityRequestsWithoutOptionsAreAnsweredWithOneNote() {
        val phone = Phone()
        val s = session()
        announce(s, phone, "encrypt_description: encrypt_list=aes128ctr;version=1\r\n")
        phone.encrypted = true
        val query = s.feed(phone.request("GET_PARAMETER", 9, "his_version\r\nhis_video_formats\r\n"))
        assertEquals(listOf("RTSP/1.0 200 OK#9"), phone.read(query))
        val note = query.filterIsInstance<HiSightOutput.Note>().single()
        assertTrue("OPTIONS" in note.text && "GET_PARAMETER" in note.text, note.text)

        val m4 = s.feed(phone.request("SET_PARAMETER", 10, "his_video_formats: codecs 1;width 640;height 480;fps 30\r\n"))
        assertEquals(listOf("RTSP/1.0 200 OK#10"), phone.read(m4))
        val m4Notes = m4.filterIsInstance<HiSightOutput.Note>().map { it.text }
        assertTrue(m4Notes.none { "OPTIONS" in it }, "没发 OPTIONS 的说明只记一次")
        val selection = m4Notes.single { it.startsWith("手机的能力选择：") }
        assertTrue("his_video_formats: codecs 1;width 640" in selection && "\\r\\n" in selection, selection)
        assertEquals(listOf("RTSP/1.0 200 OK#11", "SETUP * RTSP/1.0#2"),
            phone.read(s.feed(phone.request("SET_PARAMETER", 11, "his_trigger_method: SETUP\r\n"))))
    }

    /** 投屏期间手机发的事件通知、暂停等触发命令和再来的能力选择：都回 200、写说明，不断开。值都是编的。 */
    @Test
    fun otherTriggersAndLateSelectionsAreAnsweredWithoutEnding() {
        val phone = Phone()
        val s = session()
        negotiate(s, phone, "RTP/AVP/TCP;unicast;server_port=5000;remotectl_port=5001")
        val event = s.feed(phone.request("SET_PARAMETER", 20, "his_trigger_method: SEND_EVENT_CHANGE\r\nmodule_id: 3\r\nevent: 7\r\nparam: abc\r\n"))
        assertEquals(listOf("RTSP/1.0 200 OK#20"), phone.read(event))
        val notes = event.filterIsInstance<HiSightOutput.Note>().map { it.text }
        assertTrue(notes.any { "module_id: 3" in it && "param: abc" in it }, notes.toString())
        assertTrue(notes.any { "SEND_EVENT_CHANGE" in it }, notes.toString())
        assertTrue(event.none { it is HiSightOutput.Ended })

        val pause = s.feed(phone.request("SET_PARAMETER", 21, "his_trigger_method: PAUSE\r\n"))
        assertEquals(listOf("RTSP/1.0 200 OK#21"), phone.read(pause))
        assertTrue(pause.filterIsInstance<HiSightOutput.Note>().any { "PAUSE" in it.text })

        val late = s.feed(phone.request("SET_PARAMETER", 22, "his_video_formats: codecs 1;width 320;height 240;fps 25\r\n"))
        assertEquals(listOf("RTSP/1.0 200 OK#22"), phone.read(late))
        assertTrue(late.filterIsInstance<HiSightOutput.Note>().any { "不重新协商" in it.text })
        assertTrue(late.none { it is HiSightOutput.Ended })
    }

    @Test
    fun rangeCheckRejectsOffsetPlusLengthOverflow() {
        val s = session()
        val data = ByteArray(4)
        val cases: List<Pair<String, () -> Unit>> = listOf(
            "feedControl" to { s.feedControl(data, 1, Int.MAX_VALUE, 0L) },
            "feedVideo" to { s.feedVideo(data, 1, Int.MAX_VALUE) },
            "feedRemoteControl" to { s.feedRemoteControl(data, 1, Int.MAX_VALUE) },
        )
        for ((label, action) in cases) {
            val error = assertFailsWith<IllegalArgumentException>(label) { action() }
            assertEquals("范围非法", error.message, label)
        }
    }

    @Test
    fun lateSelectionNoteTruncatesAt300Chars() {
        val phone = Phone()
        val s = session()
        negotiate(s, phone, "RTP/AVP/TCP;unicast;server_port=5000")

        val fieldPrefix = "his_extended_field: "
        assertEquals(20, fieldPrefix.length)
        val exactBody = fieldPrefix + "k=1;".repeat(69) + "\r\n"
        val exactVisible = fieldPrefix + "k=1;".repeat(69) + "\\r\\n"
        assertEquals(300, exactVisible.length)
        val exactOut = s.feed(phone.request("SET_PARAMETER", 22, exactBody))
        val exactNote = exactOut.filterIsInstance<HiSightOutput.Note>()
            .map { it.text }.single { it.startsWith("投屏开始后手机又发来能力选择") }
        assertEquals("投屏开始后手机又发来能力选择，不重新协商、照常回 200：$exactVisible", exactNote)

        val longerBody = fieldPrefix + "k=1;".repeat(70) + "\r\n"
        val longerVisible = fieldPrefix + "k=1;".repeat(70) + "\\r\\n"
        assertEquals(304, longerVisible.length)
        val longerOut = s.feed(phone.request("SET_PARAMETER", 23, longerBody))
        val longerNote = longerOut.filterIsInstance<HiSightOutput.Note>()
            .map { it.text }.single { it.startsWith("投屏开始后手机又发来能力选择") }
        assertEquals(
            "投屏开始后手机又发来能力选择，不重新协商、照常回 200：" +
                longerVisible.take(300) + "…（共 ${longerBody.length} 字符）",
            longerNote,
        )
    }

    @Test
    fun capabilityRequestBeforeEncryptionIsRejected() {
        val phone = Phone()
        val s = session()
        s.start()
        s.feed(phone.frame("RTSP/1.0 200 OK\r\nCSeq: 1\r\n\r\n"))
        assertFailsWith<MalformedMessageException> { s.feed(phone.request("GET_PARAMETER", 9, "his_version\r\n")) }
    }

    @Test
    fun unsupportedCryptoIsStillRejected() {
        for (body in listOf(
            "encrypt_description: encrypt_list=aes128ctr;version=2\r\n",
            "encrypt_description: encrypt_list=sm4ctr;version=1\r\n",
            "encrypt_description: version=1\r\n",
            "encrypt_option: encrypt_list=aes128ctr;version=1\r\n",
        )) {
            assertFailsWith<MalformedMessageException>(body) { announce(session(), Phone(), body) }
        }
    }

    @Test
    fun outputsBeforeAnErrorAreKeptForShutdown() {
        val phone = Phone()
        val s = session()
        s.start()
        val announce = phone.frame("ANNOUNCE * RTSP/1.0\r\nCSeq: 8\r\nContent-Type: text/parameters\r\nContent-Length: 55\r\n\r\nencrypt_description: encrypt_list=aes128ctr;version=1\r\n")
        assertFailsWith<MalformedMessageException> { s.feed(announce + ControlFraming.encode(ByteArray(10))) }
        assertTrue(s.feed(phone.frame("x")).isEmpty(), "失败后不再处理")
        val end = s.shutdown()
        val control = end.filterIsInstance<HiSightOutput.Send>()
        assertEquals(2, control.size)
        assertEquals(listOf("RTSP/1.0 200 OK#8"), phone.read(listOf(control[0])))
        phone.encrypted = true
        assertEquals(listOf("TEARDOWN  RTSP/1.0#2"), phone.read(listOf(control[1])))
    }

    @Test
    fun concurrentGroupsDoNotDeadlock() {
        val phone = Phone()
        val config = HiSightConfig(640, 480, 640, 480, 30, 160, touchInput = true)
        val s = session(config)
        negotiate(s, phone, "RTP/AVP/TCP;unicast;server_port=5000;remotectl_port=5001",
            uibc = "input_category_list=GENERIC;generic_cap_list=left_point_down, left_point_up, left_move;")
        s.onVideoConnected()
        s.onRemoteControlConnected()
        val input = Thread {
            repeat(2000) {
                val p = listOf(HiSightInput.Point(0, it % 600, it % 400))
                s.sendInput(HiSightInput.Touch(HiSightInput.Touch.Action.DOWN, p, 640, 480))
                s.sendInput(HiSightInput.Touch(HiSightInput.Touch.Action.UP, p, 640, 480))
            }
        }
        val control = Thread {
            repeat(200) { s.feed(phone.request("GET_PARAMETER", 100 + it, "")) }
        }
        input.start(); control.start()
        input.join(10_000); control.join(10_000)
        assertTrue(!input.isAlive && !control.isAlive)
        s.shutdown()
    }

    @Test
    fun mediaKeysWorkWithoutSource7() {
        val phone = Phone()
        val config = HiSightConfig(640, 480, 640, 480, 30, 160, touchInput = true, mediaKeyInput = true)
        val s = session(config)
        val events = "left_point_down, left_point_up, left_move, left_key_down, left_key_up"
        val setup = negotiate(s, phone, "RTP/AVP/TCP;unicast;server_port=5000;remotectl_port=5001",
            uibc = "input_category_list=GENERIC;generic_cap_list=$events;", device = "device_type 4;subtype 0;")
        val negotiated = setup.filterIsInstance<HiSightOutput.StreamNegotiated>().single()
        assertTrue(negotiated.touchInput && negotiated.keyInput)
        s.onVideoConnected()
        s.onRemoteControlConnected()

        fun plainOf(input: HiSightInput): String {
            val send = s.sendInput(input).single() as HiSightOutput.Send
            assertEquals(HiSightChannel.REMOTE_CONTROL, send.channel)
            return AesCtr(key).open(send.bytes, 4, send.bytes.size - 4).toHex()
        }
        assertEquals("ffffffffffff030009000057000000000000", plainOf(HiSightInput.Key(HiSightInput.Key.Action.DOWN, 87, 0)))
        assertEquals("ffffffffffff040009000057000000000000", plainOf(HiSightInput.Key(HiSightInput.Key.Action.UP, 87, 0)))
        // 手机没选 7：只能发基础键。
        assertFailsWith<IllegalArgumentException> { s.sendInput(HiSightInput.Key(HiSightInput.Key.Action.DOWN, 29, 0)) }
        s.shutdown()
    }

    @Test
    fun mediaKeysNotChosenDoNotStopProjection() {
        val phone = Phone()
        val config = HiSightConfig(640, 480, 640, 480, 30, 160, touchInput = true, mediaKeyInput = true)
        val s = session(config)
        val setup = negotiate(s, phone, "RTP/AVP/TCP;unicast;server_port=5000;remotectl_port=5001",
            uibc = "input_category_list=GENERIC;generic_cap_list=left_point_down, left_point_up, left_move;")
        val negotiated = setup.filterIsInstance<HiSightOutput.StreamNegotiated>().single()
        assertTrue(negotiated.touchInput && !negotiated.keyInput)
        s.onVideoConnected()
        assertEquals(listOf("PLAY * RTSP/1.0#4"), phone.read(s.onRemoteControlConnected()))
        assertFailsWith<IllegalArgumentException> { s.sendInput(HiSightInput.Key(HiSightInput.Key.Action.DOWN, 87, 0)) }
        s.shutdown()
    }

    /** 合成一帧完整的视频包（PES + 加密的访问单元），序号由参数给。 */
    private fun videoPacket(sequence: Int): ByteArray {
        val es = byteArrayOf(0, 0, 0, 1, 0x65, 1, 2, 3)
        val sealed = AesCtr(key).seal(es, SecureRandom())
        val pes = byteArrayOf(0, 0, 1, 0xE0.toByte(), 0, 0, 0x84.toByte(), 0x80.toByte(), 5, 0x21, 0, 1, 0, 1) + sealed
        val rtp = byteArrayOf(0x80.toByte(), 0xE0.toByte(), 0, sequence.toByte(), 0, 0, 0, 0, 0, 0, 0, 1) + pes
        return byteArrayOf(0, 0, 0, rtp.size.toByte()) + rtp
    }

    /** shutdown 之后：feedVideo 不再交付 AccessUnit，sendInput/releaseInputs 返回空，回控入站不再抛异常。 */
    @Test
    fun endedSessionDeliversNoMoreVideoAndIgnoresInputs() {
        val phone = Phone()
        val frames = ArrayList<ByteArray>()
        val config = HiSightConfig(640, 480, 640, 480, 30, 160, touchInput = true)
        val s = session(config, AccessUnitSink { frames += it.copyBytes() })
        negotiate(s, phone, "RTP/AVP/TCP;unicast;server_port=5000;remotectl_port=5001",
            uibc = "input_category_list=GENERIC;generic_cap_list=left_point_down, left_point_up, left_move;")
        s.onVideoConnected()
        s.onRemoteControlConnected()
        val packet = videoPacket(1)
        s.feedVideo(packet, 0, packet.size)
        assertEquals(1, frames.size)
        val touch = HiSightInput.Touch(HiSightInput.Touch.Action.DOWN, listOf(HiSightInput.Point(0, 10, 10)), 640, 480)
        assertEquals(HiSightChannel.REMOTE_CONTROL, (s.sendInput(touch).single() as HiSightOutput.Send).channel)

        val end = s.shutdown()
        assertEquals(HiSightEndReason.LOCAL_SHUTDOWN, (end.last() as HiSightOutput.Ended).reason)
        s.feedVideo(videoPacket(2), 0, packet.size)
        assertEquals(1, frames.size, "Ended 之后 feedVideo 不能再交付 AccessUnit")
        assertFalse(s.hasPartialVideoFrame)
        assertTrue(s.sendInput(touch).isEmpty(), "结束后输入返回空")
        assertTrue(s.releaseInputs().isEmpty(), "结束后释放输入返回空")
        s.feedRemoteControl(ByteArray(3), 0, 3)
    }

    /** terminate 先等正在处理的视频回调退出，再产生 CloseAll/Ended；不会在回调进行中先发 Ended。 */
    @Test
    fun terminateWaitsForInFlightVideoCallbackBeforeEnded() {
        val phone = Phone()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val frames = ArrayList<ByteArray>()
        val s = session(sink = AccessUnitSink {
            frames += it.copyBytes()
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
        })
        negotiate(s, phone, "RTP/AVP/TCP;unicast;server_port=5000")
        val packet = videoPacket(1)
        val videoThread = Thread { s.feedVideo(packet, 0, packet.size) }
        videoThread.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS), "视频回调应已开始")

        val ended = AtomicReference<List<HiSightOutput>>()
        val shutdownFinished = AtomicBoolean(false)
        val shutdownThread = Thread {
            ended.set(s.shutdown())
            shutdownFinished.set(true)
        }
        shutdownThread.start()
        // 不用 sleep：等 shutdown 线程阻塞在 videoLock 上。
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!shutdownFinished.get() && shutdownThread.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
            Thread.yield()
        }
        assertFalse(shutdownFinished.get(), "视频回调未结束前 shutdown 不能返回（Ended 不能先发）")
        assertEquals(Thread.State.BLOCKED, shutdownThread.state, "shutdown 应等视频处理退出 videoLock")
        assertTrue(ended.get() == null)

        release.countDown()
        videoThread.join(5_000)
        shutdownThread.join(5_000)
        assertFalse(videoThread.isAlive || shutdownThread.isAlive)
        val out = ended.get()!!
        assertTrue(HiSightOutput.CloseAll in out)
        assertEquals(HiSightEndReason.LOCAL_SHUTDOWN, (out.last() as HiSightOutput.Ended).reason)
        assertEquals(1, frames.size)
        // Ended 之后即使再喂视频也不会交付。
        s.feedVideo(videoPacket(2), 0, packet.size)
        assertEquals(1, frames.size)
    }
}
