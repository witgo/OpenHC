package io.github.gcbond.openhc.core.dmsdp

import io.github.gcbond.openhc.core.dmsdp.audio.AudioCodec
import io.github.gcbond.openhc.core.dmsdp.audio.AudioEvent
import io.github.gcbond.openhc.core.dmsdp.audio.AudioPacket
import io.github.gcbond.openhc.core.dmsdp.audio.AudioRoute
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamInfo
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamListener
import io.github.gcbond.openhc.core.dmsdp.audio.AudioSynthetic
import io.github.gcbond.openhc.core.dmsdp.audio.AudioTransport
import io.github.gcbond.openhc.core.dmsdp.audio.FrameKind
import io.github.gcbond.openhc.core.dmsdp.audio.MicCodec
import io.github.gcbond.openhc.core.dmsdp.audio.MicEvent
import io.github.gcbond.openhc.core.dmsdp.audio.MicStreamListener
import io.github.gcbond.openhc.core.dmsdp.audio.PcmByteOrder
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * 虚拟 Modem 通话音频的采样参数（`AudioParameter`）：触发时的初始 speakerInfo、下行参数变化重建拆包器、
 * 上行参数变化通知采集端并按新参数打包、未开始推流时只记参数、相同格式不重建不通知。
 *
 * 直接驱动 [VirtualModemSession]：控制消息用 [DmsdpMessage] 构造，UDP 数据报直接喂给 `feedSpeaker`。
 */
class VirtualModemParameterTest {

    private class AudioRecorder : AudioStreamListener {
        val events = ArrayList<AudioEvent>()
        val packets = ArrayList<Packet>()

        override fun onAudioEvent(event: AudioEvent) {
            events += event
        }

        override fun onAudioPacket(packet: AudioPacket) {
            packets += Packet(
                packet.stream,
                packet.sequence,
                packet.codec,
                packet.byteOrder,
                packet.route,
                packet.copyPayload(),
            )
        }

        data class Packet(
            val stream: AudioStreamInfo,
            val sequence: Int,
            val codec: AudioCodec,
            val byteOrder: PcmByteOrder,
            val route: AudioRoute,
            val payload: ByteArray,
        )
    }

    private class MicRecorder : MicStreamListener {
        val events = ArrayList<MicEvent>()

        override fun onMicEvent(event: MicEvent) {
            events += event
        }
    }

    private class Fixture(audio: AudioStreamListener, mic: MicStreamListener) {
        val sent = ArrayList<ByteArray>()
        private var cseq = 0
        val session = VirtualModemSession(
            cipher = AesCtr(Synthetic.KEY),
            random = SequenceRandom(),
            phoneIp = Synthetic.PHONE_IP,
            listener = audio,
            micListener = mic,
            sendText = { bytes, outputs ->
                sent += bytes
                outputs.send(DmsdpChannel.CONTROL, bytes)
            },
            nextCSeq = { ++cseq },
        )
    }

    private val speakerId = DmsdpConfig.VIRMODEM_SPEAKER_SERVICE_ID
    private val micId = DmsdpConfig.VIRMODEM_MIC_SERVICE_ID
    private val speakerType = VirtualModemSession.SESSION_TYPE_VIRMODEM_SPEAKER.toString()
    private val micType = VirtualModemSession.SESSION_TYPE_VIRMODEM_MIC.toString()

    private fun message(method: String, headers: List<Pair<String, String>>, body: String = ""): DmsdpMessage =
        DmsdpMessage("$method * DMSDP/1.0", headers, body.toByteArray(Charsets.US_ASCII))

    private fun triggerMessage(
        serviceId: String,
        serviceType: String,
        sessionId: String,
        cseq: String,
        extra: List<Pair<String, String>>,
    ): DmsdpMessage {
        val body = "msdp_trigger_method: OPTIONS\r\n"
        return message(
            "SET_PARAMETER",
            listOf(
                "CSeq" to cseq,
                "ServiceID" to serviceId,
                "ServiceType" to serviceType,
                "DataSessionID" to sessionId,
                "Simple" to "1",
            ) + extra,
            body,
        )
    }

    private fun audioParameterMessage(
        serviceId: String,
        serviceType: String,
        sessionId: String,
        cseq: String,
        parameter: String,
    ): DmsdpMessage = message(
        "SET_PARAMETER",
        listOf(
            "CSeq" to cseq,
            "ServiceID" to serviceId,
            "ServiceType" to serviceType,
            "DataSessionID" to sessionId,
            "AudioParameter" to parameter,
        ),
    )

    private fun micSetup(sessionId: String, clientPort: Int, cseq: String = "8"): DmsdpMessage = message(
        "SETUP",
        listOf(
            "CSeq" to cseq,
            "ServiceID" to micId,
            "ServiceType" to micType,
            "DataSessionID" to sessionId,
            "Simple" to "1",
            "Transport" to "RTP/AVP/UDP;unicast;client_port=$clientPort--1",
        ),
    )

    private fun triggerSpeaker(
        fixture: Fixture,
        extra: List<Pair<String, String>> = emptyList(),
        sessionId: String = "-44",
        cseq: String = "7",
    ): DmsdpSession.Outputs {
        val out = DmsdpSession.Outputs()
        fixture.session.onMessage(triggerMessage(speakerId, speakerType, sessionId, cseq, extra), 0L, out)
        return out
    }

    private fun triggerMic(
        fixture: Fixture,
        extra: List<Pair<String, String>> = emptyList(),
        sessionId: String = "-42",
        cseq: String = "7",
    ): DmsdpSession.Outputs {
        val out = DmsdpSession.Outputs()
        fixture.session.onMessage(triggerMessage(micId, micType, sessionId, cseq, extra), 0L, out)
        return out
    }

    private fun DmsdpSession.Outputs.controlTexts(): List<String> =
        list.filterIsInstance<DmsdpAction.Send>()
            .filter { it.channel == DmsdpChannel.CONTROL }
            .map { String(it.bytes, Charsets.US_ASCII) }

    /** 3 个完整 UDP 数据报：每帧 `AB ‖ 长度 ‖ IV16 ‖ 密文(RTP)`，载荷是双声道 PCM。 */
    private fun datagrams(firstSequence: Int, count: Int, ivBase: Int): List<ByteArray> =
        (0 until count).map { i ->
            val rtp = AudioSynthetic.rtp(firstSequence + i, AudioSynthetic.pcm(i * 1024))
            AudioSynthetic.frame(FrameKind.CONTROL, AudioSynthetic.seal(rtp, ivBase + i), sealed = true)
        }

    private fun Fixture.feedSpeaker(data: ByteArray): DmsdpSession.Outputs {
        val out = DmsdpSession.Outputs()
        session.feedSpeaker(data, 0, data.size, out)
        return out
    }

    private fun sendMicActions(fixture: Fixture, chunk: ByteArray): List<DmsdpAction.SendVirtualModemMic> {
        val out = DmsdpSession.Outputs()
        fixture.session.sendMicAudio(chunk, 0, chunk.size, 0L, out)
        return out.list.filterIsInstance<DmsdpAction.SendVirtualModemMic>()
    }

    /** 解开一帧虚拟 Modem 麦克风上行（`AB ‖ BE16 长度 ‖ IV16 ‖ 密文`），返回 RTP 包。 */
    private fun openMicFrame(frame: ByteArray): ByteArray {
        assertEquals(0xAB, frame[0].toInt() and 0xFF, "加密帧的标志字节")
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(Synthetic.KEY, "AES"), IvParameterSpec(frame.copyOfRange(3, 19)))
        return cipher.doFinal(frame, 19, frame.size - 19)
    }

    private fun rtpTimestamp(rtp: ByteArray): Long =
        ((rtp[4].toLong() and 0xFF) shl 24) or ((rtp[5].toLong() and 0xFF) shl 16) or
            ((rtp[6].toLong() and 0xFF) shl 8) or (rtp[7].toLong() and 0xFF)

    // ---------------- (a) 触发时的 speakerInfo ----------------

    @Test
    fun `触发时携带自定义 AudioParameter 的 speakerInfo 生效`() {
        val audio = AudioRecorder()
        val fixture = Fixture(audio, MicRecorder())
        val parameter = "SampleRate=16000;Format=16;ChannelNum=1;Codec=1"

        val out = triggerSpeaker(fixture, extra = listOf("AudioParameter" to parameter))

        assertEquals(
            "DMSDP/1.0 200 OK\r\nServiceID: $speakerId\r\nServiceType: $speakerType\r\nDataSessionID: -44\r\nCSeq: 7\r\n\r\n",
            out.controlTexts().single(),
        )
        assertTrue(DmsdpAction.OpenVirtualModemSpeakers in out.list)
        val stream = audio.events.filterIsInstance<AudioEvent.Requested>().single().stream
        assertEquals("-44", stream.dataSessionId)
        assertEquals(16_000, stream.sampleRate)
        assertEquals(1, stream.channels)
        assertEquals(16, stream.bitsPerSample)
        assertEquals(1, stream.requestedCodec)
        assertEquals(AudioCodec.PCM, stream.codec)
        assertEquals(AudioTransport.UDP, stream.transport)
        assertEquals(parameter, stream.parameters)
        assertTrue(stream.virtualModem)
    }

    @Test
    fun `触发时携带 ParaAudio 也用于初始化 speakerInfo`() {
        val audio = AudioRecorder()
        val fixture = Fixture(audio, MicRecorder())
        val parameter = "SampleRate=44100;Format=16;ChannelNum=2;Codec=0"

        triggerSpeaker(fixture, extra = listOf("ParaAudio" to parameter))

        val stream = audio.events.filterIsInstance<AudioEvent.Requested>().single().stream
        assertEquals(44_100, stream.sampleRate)
        assertEquals(2, stream.channels)
        assertEquals(0, stream.requestedCodec)
        assertEquals(AudioCodec.AAC, stream.codec)
        assertEquals(parameter, stream.parameters)
        assertTrue(stream.virtualModem)
    }

    @Test
    fun `解析不了的 AudioParameter 回退到默认 48k 双声道 16 位 AAC`() {
        val audio = AudioRecorder()
        val fixture = Fixture(audio, MicRecorder())
        val parameter = "SampleRate=96000;Format=16;ChannelNum=2;Codec=0"

        triggerSpeaker(fixture, extra = listOf("AudioParameter" to parameter))

        val stream = audio.events.filterIsInstance<AudioEvent.Requested>().single().stream
        assertEquals(48_000, stream.sampleRate)
        assertEquals(2, stream.channels)
        assertEquals(16, stream.bitsPerSample)
        assertEquals(null, stream.requestedCodec)
        assertEquals(AudioCodec.AAC, stream.codec)
        assertEquals(parameter, stream.parameters)
        assertTrue(stream.virtualModem)
    }

    // ---------------- (b) 下行参数变化 ----------------

    @Test
    fun `下行收到新 AudioParameter 先请求新流再关闭旧下行并按新参数拆包`() {
        val audio = AudioRecorder()
        val fixture = Fixture(audio, MicRecorder())
        val oldParameter = "SampleRate=48000;Format=16;ChannelNum=2;Codec=0"
        triggerSpeaker(fixture, extra = listOf("AudioParameter" to oldParameter))
        val oldInfo = audio.events.filterIsInstance<AudioEvent.Requested>().single().stream
        assertEquals(AudioCodec.AAC, oldInfo.codec)

        fixture.session.speakersReady(42004, DmsdpSession.Outputs())
        fixture.session.speakerConnected(DmsdpSession.Outputs())
        val oldDatagrams = datagrams(firstSequence = 100, count = 3, ivBase = 1)
        for (d in oldDatagrams) fixture.feedSpeaker(d)
        assertEquals(3, audio.packets.size)
        assertTrue(audio.packets.all { it.stream === oldInfo }, "旧下行按旧流信息交出")
        assertEquals(listOf(AudioRoute.CALL, AudioRoute.CALL, AudioRoute.CALL), audio.packets.map { it.route })
        val oldReceived = oldDatagrams.sumOf { it.size.toLong() }

        audio.events.clear()
        audio.packets.clear()
        val newParameter = "SampleRate=44100;Format=16;ChannelNum=2;Codec=1"
        val out = DmsdpSession.Outputs()
        fixture.session.onMessage(
            audioParameterMessage(speakerId, speakerType, "-44", "12", newParameter),
            0L,
            out,
        )
        assertEquals(
            "DMSDP/1.0 200 OK\r\nServiceID: $speakerId\r\nServiceType: $speakerType\r\nDataSessionID: -44\r\nCSeq: 12\r\n\r\n",
            out.controlTexts().single(),
        )

        assertEquals(2, audio.events.size, "只应有新请求和旧关闭：${audio.events}")
        val requested = assertIs<AudioEvent.Requested>(audio.events[0])
        val closed = assertIs<AudioEvent.PeerClosed>(audio.events[1])
        val newInfo = requested.stream
        assertTrue(newInfo !== oldInfo)
        assertEquals(44_100, newInfo.sampleRate)
        assertEquals(2, newInfo.channels)
        assertEquals(16, newInfo.bitsPerSample)
        assertEquals(1, newInfo.requestedCodec)
        assertEquals(AudioCodec.PCM, newInfo.codec)
        assertEquals(AudioTransport.UDP, newInfo.transport)
        assertEquals(newParameter, newInfo.parameters)
        assertTrue(newInfo.virtualModem)
        assertTrue(closed.stream === oldInfo, "旧下行关闭通知的是创建时的旧 info")
        assertEquals(oldReceived, closed.bytes)

        val newDatagrams = datagrams(firstSequence = 200, count = 3, ivBase = 50)
        for (d in newDatagrams) fixture.feedSpeaker(d)
        assertEquals(3, audio.packets.size, "后续数据由新下行拆包")
        assertTrue(audio.packets.all { it.stream === newInfo }, "新包带新 stream info")
        assertEquals(listOf(200, 201, 202), audio.packets.map { it.sequence })
        assertTrue(audio.packets.all { it.codec == AudioCodec.PCM }, "新参数为 PCM，载荷也按 PCM 判断")
        newDatagrams.forEachIndexed { i, _ ->
            assertContentEquals(AudioSynthetic.pcm(i * 1024), audio.packets[i].payload)
        }
        assertEquals(listOf(AudioRoute.CALL, AudioRoute.CALL, AudioRoute.CALL), audio.packets.map { it.route })
    }

    @Test
    fun `serviceId 不匹配的 AudioParameter 只应答不改变当前下行`() {
        val audio = AudioRecorder()
        val fixture = Fixture(audio, MicRecorder())
        triggerSpeaker(fixture, extra = listOf("AudioParameter" to "SampleRate=48000;Format=16;ChannelNum=2;Codec=1"))
        val info = audio.events.filterIsInstance<AudioEvent.Requested>().single().stream
        fixture.session.speakersReady(42004, DmsdpSession.Outputs())
        fixture.session.speakerConnected(DmsdpSession.Outputs())
        audio.events.clear()

        val out = DmsdpSession.Outputs()
        fixture.session.onMessage(
            audioParameterMessage("speaker-other", speakerType, "-44", "12", "SampleRate=8000;Format=16;ChannelNum=1;Codec=1"),
            0L,
            out,
        )
        assertEquals(
            "DMSDP/1.0 200 OK\r\nServiceID: speaker-other\r\nServiceType: $speakerType\r\nDataSessionID: -44\r\nCSeq: 12\r\n\r\n",
            out.controlTexts().single(),
        )
        assertTrue(audio.events.isEmpty(), "serviceId 不匹配不通知也不重建")

        val datagrams = datagrams(firstSequence = 400, count = 3, ivBase = 90)
        for (d in datagrams) fixture.feedSpeaker(d)
        assertEquals(3, audio.packets.size)
        assertTrue(audio.packets.all { it.stream === info })
    }

    // ---------------- (c) 上行推流中参数变化 ----------------

    @Test
    fun `上行开始推流后参数变化通知新参数并按新参数发送声音`() {
        val audio = AudioRecorder()
        val mic = MicRecorder()
        val fixture = Fixture(audio, mic)
        val oldParameter = "SampleRate=48000;Format=16;ChannelNum=2;Codec=1"
        val triggerOut = triggerMic(fixture, extra = listOf("AudioParameter" to oldParameter))
        assertEquals(
            "DMSDP/1.0 200 OK\r\nServiceID: $micId\r\nServiceType: $micType\r\nDataSessionID: -42\r\nCSeq: 7\r\n\r\n",
            triggerOut.controlTexts().single(),
        )
        assertTrue(DmsdpAction.OpenVirtualModemMic in triggerOut.list)

        val readyOut = DmsdpSession.Outputs()
        fixture.session.micReady(42000, readyOut)
        val options = readyOut.controlTexts().single()
        assertTrue(options.startsWith("OPTIONS * DMSDP/1.0\r\n"), options)
        assertTrue("Codec: 0\r\n" in options, "PCM 写 compressedFlag 0：$options")

        val setupOut = DmsdpSession.Outputs()
        fixture.session.onMessage(micSetup("-42", 42002), 0L, setupOut)
        assertEquals(
            "DMSDP/1.0 200 OK\r\nServiceID: $micId\r\nServiceType: $micType\r\nDataSessionID: -42\r\nCSeq: 8\r\n" +
                "Transport: RTP/AVP/UDP;unicast;server_port=42000--1\r\n\r\n",
            setupOut.controlTexts().single(),
        )
        val started = mic.events.filterIsInstance<MicEvent.Started>().single().parameters
        assertEquals("-42", started.dataSessionId)
        assertEquals(48_000, started.sampleRate)
        assertEquals(2, started.channels)
        assertEquals(MicCodec.PCM, started.codec)
        assertTrue(fixture.session.uplinkStreaming)

        mic.events.clear()
        val newParameter = "SampleRate=8000;Format=16;ChannelNum=1;Codec=1"
        val updateOut = DmsdpSession.Outputs()
        fixture.session.onMessage(
            audioParameterMessage(micId, micType, "-42", "12", newParameter),
            0L,
            updateOut,
        )
        assertEquals(
            "DMSDP/1.0 200 OK\r\nServiceID: $micId\r\nServiceType: $micType\r\nDataSessionID: -42\r\nCSeq: 12\r\n\r\n",
            updateOut.controlTexts().single(),
        )
        assertEquals(1, mic.events.size, "应只通知一次参数变化：${mic.events}")
        val changed = assertIs<MicEvent.ParametersChanged>(mic.events.single()).parameters
        assertEquals("-42", changed.dataSessionId)
        assertEquals(8_000, changed.sampleRate)
        assertEquals(1, changed.channels)
        assertEquals(16, changed.bitsPerSample)
        assertEquals(MicCodec.PCM, changed.codec)
        assertEquals(newParameter, changed.parameters)

        // 8kHz 单声道 16 位：6 字节是 3 个采样帧；旧参数 48kHz 双声道的帧是 4 字节，会被截成 4 字节。
        val chunk = ByteArray(6) { (it + 1).toByte() }
        val first = sendMicActions(fixture, chunk).single()
        assertEquals(Synthetic.PHONE_IP, first.host)
        assertEquals(42002, first.port)
        val rtp1 = openMicFrame(first.bytes)
        val t1 = rtpTimestamp(rtp1)
        assertEquals(12 + 12 + 6, rtp1.size, "按 2 字节帧全是整帧")
        assertEquals(0, rtp1[1].toInt() and 0x7F, "PT 0（PCM）")
        assertContentEquals(chunk, rtp1.copyOfRange(24, rtp1.size))
        val rtp2 = openMicFrame(sendMicActions(fixture, chunk).single().bytes)
        assertEquals(
            3L * 90_000L / 8_000L,
            (rtpTimestamp(rtp2) - t1) and 0xFFFF_FFFFL,
            "按新采样率 8kHz 推进时间戳",
        )
    }

    // ---------------- (d) 未开始推流时参数变化 ----------------

    @Test
    fun `未开始推流时参数变化不通知并在开始推流时使用新参数`() {
        val mic = MicRecorder()
        val fixture = Fixture(AudioRecorder(), mic)
        triggerMic(fixture, extra = listOf("AudioParameter" to "SampleRate=48000;Format=16;ChannelNum=2;Codec=1"))
        fixture.session.micReady(42000, DmsdpSession.Outputs())
        assertTrue(mic.events.isEmpty(), "还没 SETUP，不通知采集")

        val newParameter = "SampleRate=16000;Format=16;ChannelNum=1;Codec=1"
        val updateOut = DmsdpSession.Outputs()
        fixture.session.onMessage(
            audioParameterMessage(micId, micType, "-42", "12", newParameter),
            0L,
            updateOut,
        )
        assertEquals(
            "DMSDP/1.0 200 OK\r\nServiceID: $micId\r\nServiceType: $micType\r\nDataSessionID: -42\r\nCSeq: 12\r\n\r\n",
            updateOut.controlTexts().single(),
        )
        assertTrue(mic.events.isEmpty(), "未开始推流时不发 ParametersChanged")

        fixture.session.onMessage(micSetup("-42", 42002), 0L, DmsdpSession.Outputs())
        val started = mic.events.filterIsInstance<MicEvent.Started>().single().parameters
        assertEquals("-42", started.dataSessionId)
        assertEquals(16_000, started.sampleRate)
        assertEquals(1, started.channels)
        assertEquals(16, started.bitsPerSample)
        assertEquals(MicCodec.PCM, started.codec)
        assertEquals(newParameter, started.parameters)
        assertTrue(mic.events.none { it is MicEvent.ParametersChanged })

        val chunk = ByteArray(4) { (it + 1).toByte() } // 16kHz 单声道：2 个采样帧
        val rtp = openMicFrame(sendMicActions(fixture, chunk).single().bytes)
        assertContentEquals(chunk, rtp.copyOfRange(24, rtp.size))
        val rtp2 = openMicFrame(sendMicActions(fixture, chunk).single().bytes)
        assertEquals(
            2L * 90_000L / 16_000L,
            (rtpTimestamp(rtp2) - rtpTimestamp(rtp)) and 0xFFFF_FFFFL,
            "按新采样率 16kHz 推进时间戳",
        )
    }

    // ---------------- (e) 相同格式重复参数 ----------------

    @Test
    fun `下行相同格式的重复 AudioParameter 不重建流`() {
        val audio = AudioRecorder()
        val fixture = Fixture(audio, MicRecorder())
        val parameter = "SampleRate=48000;Format=16;ChannelNum=2;Codec=1"
        triggerSpeaker(fixture, extra = listOf("AudioParameter" to parameter))
        val info = audio.events.filterIsInstance<AudioEvent.Requested>().single().stream
        fixture.session.speakersReady(42004, DmsdpSession.Outputs())
        fixture.session.speakerConnected(DmsdpSession.Outputs())
        audio.events.clear()

        // 字段顺序不同但采样率、声道、位深、编码相同。
        val sameFormat = "ChannelNum=2;SampleRate=48000;Format=16;Codec=1"
        val out = DmsdpSession.Outputs()
        fixture.session.onMessage(
            audioParameterMessage(speakerId, speakerType, "-44", "12", sameFormat),
            0L,
            out,
        )
        assertEquals(
            "DMSDP/1.0 200 OK\r\nServiceID: $speakerId\r\nServiceType: $speakerType\r\nDataSessionID: -44\r\nCSeq: 12\r\n\r\n",
            out.controlTexts().single(),
        )
        assertTrue(audio.events.isEmpty(), "格式相同不重新请求也不关闭旧下行：${audio.events}")

        val datagrams = datagrams(firstSequence = 300, count = 3, ivBase = 70)
        for (d in datagrams) fixture.feedSpeaker(d)
        assertEquals(3, audio.packets.size)
        assertTrue(audio.packets.all { it.stream === info }, "仍由原下行按原 stream info 拆包")
    }

    @Test
    fun `上行相同格式的重复 AudioParameter 不通知参数变化`() {
        val mic = MicRecorder()
        val fixture = Fixture(AudioRecorder(), mic)
        val parameter = "SampleRate=16000;Format=16;ChannelNum=1;Codec=1"
        triggerMic(fixture, extra = listOf("AudioParameter" to parameter))
        fixture.session.micReady(42000, DmsdpSession.Outputs())
        fixture.session.onMessage(micSetup("-42", 42002), 0L, DmsdpSession.Outputs())
        mic.events.clear()

        val sameFormat = "ChannelNum=1;SampleRate=16000;Format=16;Codec=1"
        val out = DmsdpSession.Outputs()
        fixture.session.onMessage(
            audioParameterMessage(micId, micType, "-42", "12", sameFormat),
            0L,
            out,
        )
        assertEquals(
            "DMSDP/1.0 200 OK\r\nServiceID: $micId\r\nServiceType: $micType\r\nDataSessionID: -42\r\nCSeq: 12\r\n\r\n",
            out.controlTexts().single(),
        )
        assertTrue(mic.events.isEmpty(), "格式相同不发 ParametersChanged：${mic.events}")

        val chunk = ByteArray(4) { (it + 1).toByte() }
        val rtp = openMicFrame(sendMicActions(fixture, chunk).single().bytes)
        assertContentEquals(chunk, rtp.copyOfRange(24, rtp.size))
    }
}
