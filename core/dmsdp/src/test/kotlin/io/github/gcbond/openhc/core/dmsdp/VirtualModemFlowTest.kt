package io.github.gcbond.openhc.core.dmsdp

import io.github.gcbond.openhc.core.dmsdp.audio.AudioEvent
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamListener
import io.github.gcbond.openhc.core.dmsdp.audio.MicEndReason
import io.github.gcbond.openhc.core.dmsdp.audio.MicEvent
import io.github.gcbond.openhc.core.dmsdp.audio.MicStreamListener
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertSame
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VirtualModemFlowTest {
    private val phone = Phone()
    private val micEvents = mutableListOf<MicEvent>()
    private val listener = object : MicStreamListener {
        override fun onMicEvent(event: MicEvent) {
            micEvents.add(event)
        }
    }
    private var session = connect()

    private fun connect(udp: Boolean = false): DmsdpSession {
        val config = DmsdpConfig(
            host = Synthetic.host(), deviceId = Synthetic.SELF_ID, bluetoothMac = Synthetic.MAC,
            localIp = Synthetic.LOCAL_IP, phoneIp = Synthetic.PHONE_IP,
            speaker = DmsdpConfig.Speaker(), mic = DmsdpConfig.Mic(), virtualModem = DmsdpConfig.VirtualModem(),
        )
        val receiver = DmsdpSession(config, Synthetic.KEY, SequenceRandom(), micListener = listener)
        receiver.feed(DmsdpChannel.SESSION, hex(CrossVectors.SESSION_NEG_REQUEST))
        receiver.controlListenerReady(40001)
        receiver.onConnected(DmsdpChannel.CONTROL, 100_000L)
        val select = if (udp) "UdpKA: 1\r\nUdpKAport: 52000\r\n" else ""
        receiver.feed(DmsdpChannel.CONTROL, phone.plainFrame(CRYPTO_SELECT + select + "\r\n"), 100_000L)
        return receiver
    }

    private fun request(
        method: String,
        extra: String,
        body: String = "",
        type: Int = 9,
        id: Int = -42,
        service: String = "virmodemmic1",
    ): List<DmsdpOutput> {
        val headers = "$method * DMSDP/1.0\r\nCSeq: 7\r\nServiceID: $service\r\n" +
            "ServiceType: $type\r\nDataSessionID: $id\r\nSimple: 1\r\n$extra"
        return session.feed(DmsdpChannel.CONTROL, phone.encryptedText(headers + "Content-Length: " + body.length + "\r\n\r\n" + body))
    }

    private fun startCall(id: Int = -42) {
        request("SET_PARAMETER", "", "msdp_trigger_method: OPTIONS\r\n", id = id)
        session.virtualModemMicReady(42000)
        request("SETUP", "Transport: RTP/AVP/UDP;unicast;client_port=42002--1\r\n", id = id)
        assertTrue(session.virtualModemUplinkActive)
    }

    private fun callState(value: Int, module: Long = 1) =
        session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(module, 504, """{"callState":$value}""".toByteArray()))

    private fun assertStopped(outputs: List<DmsdpOutput>) {
        assertTrue(DmsdpAction.CloseVirtualModemMic in outputs)
        assertFalse(session.virtualModemUplinkActive)
        assertTrue(session.sendMicAudio(ByteArray(100), 0, 100, 110_001L).isEmpty())
        assertEquals(1, micEvents.filterIsInstance<MicEvent.Stopped>().size)
    }

    @Test
    fun confirmedCallEndsOnIdleEvenWithoutTeardown() {
        startCall()
        callState(2)
        session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 505, """{"voiceState":0}""".toByteArray()))
        assertTrue(session.virtualModemUplinkActive)
        assertStopped(callState(0, module = 4))
        callState(0)
        request("TEARDOWN", "")
        assertEquals(1, micEvents.filterIsInstance<MicEvent.Stopped>().size)
        callState(2)
        startCall()
        callState(0)
        assertFalse(session.virtualModemUplinkActive)
        assertEquals(2, micEvents.filterIsInstance<MicEvent.Stopped>().size)
    }

    @Test
    fun oldIdleDoesNotStopANewUnconfirmedUplink() {
        startCall()
        callState(0)
        assertTrue(session.virtualModemUplinkActive)
        callState(2)
        startCall(-43)
        callState(1)
        callState(0)
        assertTrue(session.virtualModemUplinkActive)
        assertEquals(1, micEvents.filterIsInstance<MicEvent.Stopped>().size)
    }

    @Test
    fun controlLossStopsUplinkWithoutWaitingForCallState() {
        startCall()
        assertStopped(session.onClosed(DmsdpChannel.CONTROL, 100_010L))
        session.close()
        assertEquals(1, micEvents.filterIsInstance<MicEvent.Stopped>().size)
    }

    @Test
    fun keepAliveTimeoutStopsUplinkAndRefusesLateStart() {
        for (udp in listOf(false, true)) {
            session = connect(udp)
            micEvents.clear()
            startCall()
            val ticks = if (udp) 162 else 10
            val timeout = (1..ticks).flatMap { session.onTick(100_000L + it * 1_000L) }
            assertTrue(timeout.any { it is DmsdpEvent.KeepAliveTimeout })
            assertStopped(timeout)
            val retry = request("SET_PARAMETER", "", "msdp_trigger_method: OPTIONS\r\n")
            assertFalse(DmsdpAction.OpenVirtualModemMic in retry)
            assertEquals(1, micEvents.filterIsInstance<MicEvent.Started>().size)
        }
    }

    private fun startVoice() {
        val params = "ParaAudio: SampleRate=16000;Format=16;ChannelNum=1;Codec=1\r\n"
        request("SET_PARAMETER", params, "msdp_trigger_method: OPTIONS\r\n", 2, 43, "mic1")
        request("SETUP", "Transport: RTP/AVP/UDP;unicast;client_port=50000--1\r\n", type = 2, id = 43, service = "mic1")
        session.micListenerReady(41000)
        session.onConnected(DmsdpChannel.MIC, 100_001L)
    }

    @Test
    fun restoreOnlyStillConnectedVoiceStreamAfterHangup() {
        startCall()
        callState(2)
        startVoice()
        assertEquals(1, micEvents.filterIsInstance<MicEvent.Started>().size)
        callState(0)
        assertEquals(listOf("-42", "43"), micEvents.filterIsInstance<MicEvent.Started>().map { it.parameters.dataSessionId })
        startCall(-43)
        session.onClosed(DmsdpChannel.MIC, 100_010L)
        assertEquals(1, micEvents.filterIsInstance<MicEvent.Stopped>().size)
        assertTrue(session.virtualModemUplinkActive)
        callState(2)
        callState(0)
        assertTrue(micEvents.last { it is MicEvent.Started || it is MicEvent.Stopped } is MicEvent.Stopped)
    }

    @Test
    fun newSpeakerRequestPrecedesFirstDatagramAndClosesTheSameStream() {
        val events = mutableListOf<AudioEvent>()
        val listener = object : AudioStreamListener {
            override fun onAudioEvent(event: AudioEvent) {
                events.add(event)
            }
        }
        val config = Synthetic.config(virtualModem = DmsdpConfig.VirtualModem())
        val receiver = encryptedSession(config, audio = listener).first
        fun trigger(method: String): List<DmsdpOutput> {
            val body = "msdp_trigger_method: $method\r\n"
            val headers = "SET_PARAMETER * DMSDP/1.0\r\nCSeq: 8\r\nServiceID: virmodemspeaker1\r\n" +
                "ServiceType: 10\r\nDataSessionID: -44\r\nSimple: 1\r\nContent-Length: " + body.length + "\r\n\r\n"
            return receiver.feed(DmsdpChannel.CONTROL, phone.encryptedText(headers + body))
        }
        assertTrue(DmsdpAction.OpenVirtualModemSpeakers in trigger("OPTIONS"))
        val stream = events.filterIsInstance<AudioEvent.Requested>().single().stream
        assertTrue(stream.virtualModem)
        receiver.virtualModemSpeakersReady(42004)
        receiver.onConnected(DmsdpChannel.VIRMODEM_SPEAKER, 100010L)
        trigger("TEARDOWN")
        assertSame(stream, events.filterIsInstance<AudioEvent.PeerClosed>().single().stream)
    }

    @Test
    fun capabilityRequiresEnabledModem() {
        fun query(target: DmsdpSession): Boolean {
            val message = """{"service":"virtualModem","subService":"capability","command":1}"""
            val data = phone.encryptedRecord(1, 523, message.toByteArray())
            return target.feed(DmsdpChannel.CONTROL, data).any { it is DmsdpEvent.VirtualModemCapabilityAnswered }
        }
        assertFalse(query(encryptedSession().first))
        assertTrue(query(session))
    }

    @Test
    fun explicitInvalidTeardownCannotTargetTheCurrentCall() {
        startCall()
        fun teardown(headers: String): List<DmsdpOutput> {
            val message = "TEARDOWN * DMSDP/1.0\r\nCSeq: 8\r\nServiceID: virmodemmic1\r\n" +
                headers + "Content-Length: 0\r\n\r\n"
            return session.feed(DmsdpChannel.CONTROL, phone.encryptedText(message))
        }
        for (headers in listOf("DataSessionID: invalid\r\n", "DataSessionID: -99\r\n", "ServiceType: 10\r\n")) {
            assertFalse(DmsdpAction.CloseVirtualModemMic in teardown(headers))
            assertTrue(session.virtualModemUplinkActive)
        }
        assertStopped(teardown(""))
    }

    @Test
    fun onlySendAfterValidSetupAndStopOnTeardown() {
        val options = "msdp_trigger_method: OPTIONS\r\n"
        assertFalse(DmsdpAction.OpenVirtualModemMic in request("SET_PARAMETER", "", options, 10))
        assertTrue(DmsdpAction.OpenVirtualModemMic in request("SET_PARAMETER", "", options))
        session.virtualModemMicReady(42000)
        fun setup(port: Int) = request("SETUP", "Transport: RTP/AVP/UDP;unicast;client_port=$port--1\r\n")
        request("SETUP", "Transport: RTP/AVP/TCP;unicast;client_port=42002--1\r\n")
        assertFalse(session.virtualModemUplinkActive)
        setup(0)
        assertFalse(session.virtualModemUplinkActive)
        setup(42002)
        assertTrue(session.virtualModemUplinkActive)
        val packet = session.sendMicAudio(ByteArray(100), 0, 100, 100010L)
            .filterIsInstance<DmsdpAction.SendVirtualModemMic>().first()
        assertEquals(42002, packet.port)
        request("SET_PARAMETER", "", "msdp_trigger_method: TEARDOWN\r\n")
        assertFalse(session.virtualModemUplinkActive)
    }

    // ---------------- 就绪幂等、异常状态、结束原因、90kHz 时间戳与汇总 ----------------

    private fun speakerRequest(method: String, id: Int = -44): List<DmsdpOutput> =
        request("SET_PARAMETER", "", "msdp_trigger_method: $method\r\n", type = 10, id = id, service = "virmodemspeaker1")

    private fun startCallWithMic(extra: String = "") {
        request("SET_PARAMETER", extra, "msdp_trigger_method: OPTIONS\r\n", id = -42)
        session.virtualModemMicReady(42000)
        request("SETUP", "Transport: RTP/AVP/UDP;unicast;client_port=42002--1\r\n", id = -42)
        assertTrue(session.virtualModemUplinkActive)
    }

    private fun openMic(frame: ByteArray): ByteArray {
        assertEquals(0xAB, frame[0].toInt() and 0xFF)
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(Synthetic.KEY, "AES"), IvParameterSpec(frame.copyOfRange(3, 19)))
        return cipher.doFinal(frame, 19, frame.size - 19)
    }

    private fun timestamp(rtp: ByteArray): Long =
        ((rtp[4].toLong() and 0xFF) shl 24) or ((rtp[5].toLong() and 0xFF) shl 16) or
            ((rtp[6].toLong() and 0xFF) shl 8) or (rtp[7].toLong() and 0xFF)

    private fun now90k(): Long = (System.nanoTime() / 1_000L) * 9L / 100L

    /** 32 位 RTP 时间戳是否落在 [before, after]（按 2^32 回绕处理）。 */
    private fun inWindow(ts: Long, before: Long, after: Long): Boolean {
        val base = before and 0xFFFF_FFFFL
        val span = ((after and 0xFFFF_FFFFL) - base) and 0xFFFF_FFFFL
        val offset = ((ts and 0xFFFF_FFFFL) - base) and 0xFFFF_FFFFL
        return offset <= span
    }

    private fun virtualModemOf(session: DmsdpSession): VirtualModemSession {
        val modemField = DmsdpSession::class.java.getDeclaredField("virtualModem").apply { isAccessible = true }
        return modemField.get(session) as VirtualModemSession
    }

    private fun setStreamState(session: DmsdpSession, streamField: String, stateName: String) {
        val modem = virtualModemOf(session)
        val stream = modem.javaClass.getDeclaredField(streamField).apply { isAccessible = true }.get(modem)!!
        val stateField = stream.javaClass.getDeclaredField("state").apply { isAccessible = true }
        val target = stateField.type.enumConstants.first { (it as Enum<*>).name == stateName }
        stateField.set(stream, target)
    }

    private fun setStreamInt(session: DmsdpSession, streamField: String, field: String, value: Int) {
        val modem = virtualModemOf(session)
        val stream = modem.javaClass.getDeclaredField(streamField).apply { isAccessible = true }.get(modem)!!
        stream.javaClass.getDeclaredField(field).apply { isAccessible = true }.setInt(stream, value)
    }

    /** 扬声器/麦克风端口重复就绪幂等：SETTING_UP 正常发消息，LISTENING/STREAMING 不重发、不关闭在途连接。 */
    @Test
    fun speakersAndMicReadyIgnoreRepeatsWithoutClosingTransfers() {
        assertTrue(DmsdpAction.OpenVirtualModemSpeakers in speakerRequest("OPTIONS"))
        val setupOut = session.virtualModemSpeakersReady(42004)
        val setupText = String(phone.openControlFrame(setupOut.sends(DmsdpChannel.CONTROL).single()))
        assertTrue(setupText.startsWith("SETUP * DMSDP/1.0") && "client_port=42004--1" in setupText, setupText)

        val listeningAgain = session.virtualModemSpeakersReady(42005)
        assertTrue(listeningAgain.all { it is DmsdpEvent.AudioNote }, "LISTENING 重复就绪只记说明、不产生动作: $listeningAgain")
        assertTrue(listeningAgain.filterIsInstance<DmsdpEvent.AudioNote>().any { "重复就绪（state=LISTENING）" in it.message })

        val established = session.onConnected(DmsdpChannel.VIRMODEM_SPEAKER, 100_010L)
        assertEquals(1, established.filterIsInstance<DmsdpEvent.VirtualModemSessionEstablished>().size)
        val streamingAgain = session.virtualModemSpeakersReady(42006)
        assertTrue(streamingAgain.all { it is DmsdpEvent.AudioNote }, "STREAMING 重复就绪只记说明、不关连接: $streamingAgain")
        assertTrue(streamingAgain.filterIsInstance<DmsdpEvent.AudioNote>().any { "重复就绪（state=STREAMING）" in it.message })
        assertTrue(session.onConnected(DmsdpChannel.VIRMODEM_SPEAKER, 100_011L).isEmpty(), "下行仍在，重复连接通知忽略")

        assertTrue(DmsdpAction.OpenVirtualModemMic in request("SET_PARAMETER", "", "msdp_trigger_method: OPTIONS\r\n", id = -42))
        val micReadyOut = session.virtualModemMicReady(42000)
        val optionsText = String(phone.openControlFrame(micReadyOut.sends(DmsdpChannel.CONTROL).single()))
        assertTrue(optionsText.startsWith("OPTIONS * DMSDP/1.0") && "CSeq:" in optionsText, optionsText)
        val micAgain = session.virtualModemMicReady(42001)
        assertTrue(micAgain.all { it is DmsdpEvent.AudioNote }, "LISTENING 重复就绪只记说明、不重发 OPTIONS: $micAgain")
        assertTrue(micAgain.filterIsInstance<DmsdpEvent.AudioNote>().any { "重复就绪（state=LISTENING）" in it.message })

        val setupReply = request("SETUP", "Transport: RTP/AVP/UDP;unicast;client_port=42002--1\r\n", id = -42)
        assertTrue(session.virtualModemUplinkActive)
        assertEquals(1, setupReply.sends(DmsdpChannel.CONTROL).size, "SETUP 回 200 带服务器端口")
        val streamingMicAgain = session.virtualModemMicReady(42003)
        assertTrue(streamingMicAgain.all { it is DmsdpEvent.AudioNote }, "STREAMING 重复就绪只记说明、不关上行: $streamingMicAgain")
        assertTrue(streamingMicAgain.filterIsInstance<DmsdpEvent.AudioNote>().any { "重复就绪（state=STREAMING）" in it.message })
        assertTrue(session.virtualModemUplinkActive, "重复就绪不能停掉通话上行")
        assertTrue(
            session.sendMicAudio(ByteArray(300), 0, 300, 100_020L).any { it is DmsdpAction.SendVirtualModemMic },
            "上行仍能送出声音",
        )
    }

    /** 没有待它就绪的会话时端口就绪：只要求关掉对应资源。 */
    @Test
    fun speakersAndMicReadyWithoutPendingSessionCloseResources() {
        val speakerOut = session.virtualModemSpeakersReady(42004)
        assertEquals(listOf(DmsdpAction.CloseVirtualModemSpeakers), speakerOut.filterIsInstance<DmsdpAction>())
        assertTrue(speakerOut.filterIsInstance<DmsdpEvent.AudioNote>().any { "已经没有等它的" in it.message })
        val micOut = session.virtualModemMicReady(42000)
        assertEquals(listOf(DmsdpAction.CloseVirtualModemMic), micOut.filterIsInstance<DmsdpAction>())
        assertTrue(micOut.filterIsInstance<DmsdpEvent.AudioNote>().any { "已经没有等它的" in it.message })
    }

    /** 状态不是 SETTING_UP（这里是 NEGOTIATING）时端口就绪：结束这段会话并清空，后续按没有会话处理。 */
    @Test
    fun readyInWrongStateEndsSessionAndClearsIt() {
        speakerRequest("OPTIONS")
        setStreamState(session, "speaker", "NEGOTIATING")
        val speakerOut = session.virtualModemSpeakersReady(42004)
        assertEquals(listOf(DmsdpAction.CloseVirtualModemSpeakers), speakerOut.filterIsInstance<DmsdpAction>())
        val speakerTorn = speakerOut.filterIsInstance<DmsdpEvent.VirtualModemSessionTornDown>().single()
        assertEquals("-44", speakerTorn.dataSessionId)
        assertEquals("端口就绪时状态不对", speakerTorn.reason)
        val afterSpeaker = session.virtualModemSpeakersReady(42005)
        assertEquals(listOf(DmsdpAction.CloseVirtualModemSpeakers), afterSpeaker.filterIsInstance<DmsdpAction>())
        assertTrue(afterSpeaker.filterIsInstance<DmsdpEvent.AudioNote>().any { "已经没有等它的" in it.message })
        assertTrue(DmsdpAction.OpenVirtualModemSpeakers in speakerRequest("OPTIONS", id = -55), "清除后新触发照常建会话")

        request("SET_PARAMETER", "", "msdp_trigger_method: OPTIONS\r\n", id = -42)
        setStreamState(session, "mic", "NEGOTIATING")
        val micOut = session.virtualModemMicReady(42000)
        assertEquals(listOf(DmsdpAction.CloseVirtualModemMic), micOut.filterIsInstance<DmsdpAction>())
        val micTorn = micOut.filterIsInstance<DmsdpEvent.VirtualModemSessionTornDown>().single()
        assertEquals("-42", micTorn.dataSessionId)
        assertEquals("端口就绪时状态不对", micTorn.reason)
        assertFalse(session.virtualModemUplinkActive)
        val afterMic = session.virtualModemMicReady(42001)
        assertEquals(listOf(DmsdpAction.CloseVirtualModemMic), afterMic.filterIsInstance<DmsdpAction>())
        assertTrue(afterMic.filterIsInstance<DmsdpEvent.AudioNote>().any { "已经没有等它的" in it.message })
    }

    /** 通话上行结束原因按路径准确：挂断、控制失联、手机拆除、连接关闭、整个会话关闭、被新会话替换。 */
    @Test
    fun micEndReasonsMatchEndingPaths() {
        fun reasonOf(path: String, finish: (DmsdpSession) -> Unit): MicEndReason {
            session = connect()
            micEvents.clear()
            startCall()
            finish(session)
            val stopped = micEvents.filterIsInstance<MicEvent.Stopped>()
            assertEquals(1, stopped.size, "$path 应只停一次: $stopped")
            assertEquals("-42", stopped.single().parameters.dataSessionId, path)
            return stopped.single().reason
        }
        assertEquals(MicEndReason.CALL_ENDED, reasonOf("挂断") { callState(2); callState(0) })
        assertEquals(MicEndReason.CONTROL_LOST, reasonOf("控制失联") { it.onClosed(DmsdpChannel.CONTROL, 100_010L) })
        assertEquals(MicEndReason.PEER_TEARDOWN, reasonOf("手机拆除") { request("TEARDOWN", "") })
        assertEquals(MicEndReason.PEER_CLOSED, reasonOf("对端关闭") { it.onClosed(DmsdpChannel.VIRMODEM_MIC, 100_010L) })
        assertEquals(MicEndReason.SESSION_CLOSED, reasonOf("整个会话关闭") { it.close() })
        assertEquals(MicEndReason.REPLACED, reasonOf("替换上行会话") { startCall(-43) })
    }

    /** 上行 RTP 时间戳从 90kHz 本机时钟起步（与按采样率推进的 90000/s 增量同频），AAC 与 PCM 都按采样数推进。 */
    @Test
    fun uplinkRtpTimestampsUse90kHzClockForAacAndPcm() {
        val beforeAac = now90k()
        startCallWithMic()
        val first = session.sendMicAudio(ByteArray(300) { 0x5A }, 0, 300, 100_001L)
            .filterIsInstance<DmsdpAction.SendVirtualModemMic>().single()
        val second = session.sendMicAudio(ByteArray(300) { 0x5B }, 0, 300, 100_021L)
            .filterIsInstance<DmsdpAction.SendVirtualModemMic>().single()
        val afterAac = now90k()
        val ts1 = timestamp(openMic(first.bytes))
        val ts2 = timestamp(openMic(second.bytes))
        assertTrue(inWindow(ts1, beforeAac, afterAac), "AAC 起始时间戳应是 90kHz 本机时钟：$ts1 不在 $beforeAac..$afterAac")
        assertEquals(1920L, (ts2 - ts1) and 0xFFFF_FFFFL, "1024 采样 @48kHz = 1920 个 90kHz 刻度")
        assertEquals(42002, first.port)
        assertEquals(Synthetic.PHONE_IP, first.host)

        session = connect()
        micEvents.clear()
        val beforePcm = now90k()
        startCallWithMic("AudioParameter: SampleRate=16000;Format=16;ChannelNum=1;Codec=1\r\n")
        val pcm1 = session.sendMicAudio(ByteArray(640), 0, 640, 100_001L)
            .filterIsInstance<DmsdpAction.SendVirtualModemMic>().single()
        val pcm2 = session.sendMicAudio(ByteArray(640), 0, 640, 100_021L)
            .filterIsInstance<DmsdpAction.SendVirtualModemMic>().single()
        val afterPcm = now90k()
        val pts1 = timestamp(openMic(pcm1.bytes))
        val pts2 = timestamp(openMic(pcm2.bytes))
        assertTrue(inWindow(pts1, beforePcm, afterPcm), "PCM 起始时间戳应是 90kHz 本机时钟：$pts1 不在 $beforePcm..$afterPcm")
        assertEquals(1800L, (pts2 - pts1) and 0xFFFF_FFFFL, "320 采样 @16kHz = 1800 个 90kHz 刻度")
    }

    /** 通话上行汇总反映真实送出的包数/线上字节/声音时长与丢弃块数，AAC 与 PCM 两种编码都核对。 */
    @Test
    fun micSummaryReflectsSentPacketsBytesAudioMillisAndDrops() {
        startCallWithMic()
        val aacFrames = listOf(300, 300).mapIndexed { i, size ->
            session.sendMicAudio(ByteArray(size) { (i + 1).toByte() }, 0, size, 100_001L + i)
                .filterIsInstance<DmsdpAction.SendVirtualModemMic>().single().bytes
        }
        assertTrue(session.sendMicAudio(ByteArray(2000), 0, 2000, 100_010L).isEmpty(), "超过一帧上限的 AAC 帧丢掉")
        request("SET_PARAMETER", "", "msdp_trigger_method: TEARDOWN\r\n")
        val aac = micEvents.filterIsInstance<MicEvent.Stopped>().single()
        assertEquals(MicEndReason.PEER_TEARDOWN, aac.reason)
        assertEquals("-42", aac.parameters.dataSessionId)
        assertEquals(2L, aac.summary.packets)
        assertEquals(331L * 2, aac.summary.bytes, "每帧 3 字节帧头 + 16 IV + 12 RTP + 300 载荷")
        assertEquals(aacFrames.sumOf { it.size.toLong() }, aac.summary.bytes)
        assertEquals(42L, aac.summary.audioMillis, "2048 采样 @48kHz → 42ms")
        assertEquals(1L, aac.summary.dropped)
        assertTrue(aac.summary.connected)
        assertEquals(42000, aac.summary.serverPort)

        session = connect()
        micEvents.clear()
        startCallWithMic("AudioParameter: SampleRate=16000;Format=16;ChannelNum=1;Codec=1\r\n")
        val pcmFrames = listOf(640, 640).map { size ->
            session.sendMicAudio(ByteArray(size), 0, size, 100_001L)
                .filterIsInstance<DmsdpAction.SendVirtualModemMic>().single().bytes
        }
        assertTrue(session.sendMicAudio(ByteArray(1), 0, 1, 100_010L).isEmpty(), "不足一个采样帧的 PCM 丢掉")
        request("SET_PARAMETER", "", "msdp_trigger_method: TEARDOWN\r\n")
        val pcm = micEvents.filterIsInstance<MicEvent.Stopped>().single()
        assertEquals(MicEndReason.PEER_TEARDOWN, pcm.reason)
        assertEquals(2L, pcm.summary.packets)
        assertEquals(683L * 2, pcm.summary.bytes, "每帧 3 字节帧头 + 16 IV + 12 RTP + 12 分片头 + 640 载荷")
        assertEquals(pcmFrames.sumOf { it.size.toLong() }, pcm.summary.bytes)
        assertEquals(40L, pcm.summary.audioMillis, "640 采样 @16kHz → 40ms")
        assertEquals(1L, pcm.summary.dropped)
    }

    /** 未推流、以及推流中手机收端端口为 0 时，上行声音都计入丢弃块数，不影响之后正常推流。 */
    @Test
    fun uplinkDroppedCountsAudioWhenNotStreamingOrWithoutPort() {
        val modem = virtualModemOf(session)
        request("SET_PARAMETER", "", "msdp_trigger_method: OPTIONS\r\n", id = -42)
        // 还在 SETTING_UP：声音丢掉并计数。
        modem.sendMicAudio(ByteArray(100), 0, 100, 100_000L, DmsdpSession.Outputs())
        session.virtualModemMicReady(42000)
        request("SETUP", "Transport: RTP/AVP/UDP;unicast;client_port=42002--1\r\n", id = -42)
        assertTrue(session.virtualModemUplinkActive)

        // 推流中但收端端口为 0：同样丢掉并计数（公开流程不会出现，借反射构造）。
        setStreamInt(session, "mic", "clientPort", 0)
        modem.sendMicAudio(ByteArray(100), 0, 100, 100_001L, DmsdpSession.Outputs())
        setStreamInt(session, "mic", "clientPort", 42002)
        val sent = session.sendMicAudio(ByteArray(300), 0, 300, 100_002L)
            .filterIsInstance<DmsdpAction.SendVirtualModemMic>().single()

        request("SET_PARAMETER", "", "msdp_trigger_method: TEARDOWN\r\n")
        val stopped = micEvents.filterIsInstance<MicEvent.Stopped>().single()
        assertEquals(MicEndReason.PEER_TEARDOWN, stopped.reason)
        assertEquals(1L, stopped.summary.packets)
        assertEquals(sent.bytes.size.toLong(), stopped.summary.bytes)
        assertEquals(21L, stopped.summary.audioMillis, "1024 采样 @48kHz → 21ms")
        assertEquals(2L, stopped.summary.dropped, "未推流一次 + 无端口一次")
    }

    /** note 带上当前会话的服务与会话上下文：扬声器优先于麦克风，两者都没有时不带上下文。 */
    @Test
    fun notesIncludeCurrentStreamContext() {
        speakerRequest("OPTIONS")
        session.virtualModemSpeakersReady(42004)
        val speakerRepeat = session.virtualModemSpeakersReady(42005)
        assertEquals(
            "虚拟 Modem（服务 virmodemspeaker1/10，会话 -44）：虚拟 Modem 扬声器端口重复就绪（state=LISTENING），忽略",
            speakerRepeat.filterIsInstance<DmsdpEvent.AudioNote>().single().message,
        )

        session = connect()
        request("SET_PARAMETER", "", "msdp_trigger_method: OPTIONS\r\n", id = -42)
        session.virtualModemMicReady(42000)
        val micRepeat = session.virtualModemMicReady(42001)
        assertEquals(
            "虚拟 Modem（服务 virmodemmic1/9，会话 -42）：虚拟 Modem 麦克风端口重复就绪（state=LISTENING），忽略",
            micRepeat.filterIsInstance<DmsdpEvent.AudioNote>().single().message,
        )

        session = connect()
        speakerRequest("OPTIONS")
        request("SET_PARAMETER", "", "msdp_trigger_method: OPTIONS\r\n", id = -42)
        session.virtualModemMicReady(42000)
        val micWithSpeaker = session.virtualModemMicReady(42001)
        assertTrue(
            micWithSpeaker.filterIsInstance<DmsdpEvent.AudioNote>().single().message
                .startsWith("虚拟 Modem（服务 virmodemspeaker1/10，会话 -44）："),
            "同时存在扬声器和麦克风时取当前 speaker",
        )

        session = connect()
        val noStream = session.virtualModemSpeakersReady(42004)
        assertEquals(
            "虚拟 Modem：虚拟 Modem 扬声器端口开好时已经没有等它的 SETUP，关掉",
            noStream.filterIsInstance<DmsdpEvent.AudioNote>().single().message,
        )
    }
}
