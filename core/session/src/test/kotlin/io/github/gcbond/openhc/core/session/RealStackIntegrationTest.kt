package io.github.gcbond.openhc.core.session

import io.github.gcbond.openhc.core.auth.AccessoryAuthenticatorFactory
import io.github.gcbond.openhc.core.auth.AuthFailure
import io.github.gcbond.openhc.core.auth.AuthMode
import io.github.gcbond.openhc.core.auth.HcError
import io.github.gcbond.openhc.core.auth.HiCarAuthAction
import io.github.gcbond.openhc.core.auth.HiCarAuthConfig
import io.github.gcbond.openhc.core.auth.HiCarAuthSession
import io.github.gcbond.openhc.core.auth.InMemoryTrustStore
import io.github.gcbond.openhc.core.auth.KotlinAccessoryAuthenticator
import io.github.gcbond.openhc.core.auth.ServiceId
import io.github.gcbond.openhc.core.auth.TrustStore
import io.github.gcbond.openhc.core.common.ByteReader
import io.github.gcbond.openhc.core.common.ByteWriter
import io.github.gcbond.openhc.core.common.MalformedMessageException
import io.github.gcbond.openhc.core.common.codec.Crc16Arc
import io.github.gcbond.openhc.core.common.hexToBytes
import io.github.gcbond.openhc.core.common.identity.NearbyKeyMaterial
import io.github.gcbond.openhc.core.dmsdp.DmsdpConfig
import io.github.gcbond.openhc.core.dmsdp.KeepAliveMode
import io.github.gcbond.openhc.core.dmsdp.audio.AudioEvent
import io.github.gcbond.openhc.core.dmsdp.audio.AudioPacket
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamInfo
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamListener
import io.github.gcbond.openhc.core.hisight.AccessUnitSink
import io.github.gcbond.openhc.core.hisight.HiSightConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * 真实三层串联：真实的 NearbySession、真实的 HiCarAuthSession + KotlinAccessoryAuthenticator + InMemoryTrustStore、
 * 真实的 DmsdpSession（含音频控制/数据连接）以及真实的 SocketRunner 阻塞 I/O，全部在本机回环 TCP 上跑通。
 *
 * 手机侧按协议格式独立构造帧：nearby 控制帧、认证外层 JSON/认证库消息（取自 core:auth 的合成对照向量，
 * 只复制成 session 测试资源）、DMSDP 会话/控制帧和音频 RTP 包。认证器用 vector 里的车机认证身份与确定性随机源，
 * 只替换 ReceiverConfig 推导出的 deviceId -> 认证身份这一处桥接，其余层（nearby/dmsdp/hisight）都直接用
 * ProductionLayers 的正式实现，信任库存的是真实 InMemoryTrustStore。
 */
class RealStackIntegrationTest {

    private object Vectors {
        val root: JsonObject by lazy {
            val text = RealStackIntegrationTest::class.java
                .getResourceAsStream("/io/github/gcbond/openhc/core/session/accessory-vectors.json")!!
                .use { it.readBytes().toString(Charsets.UTF_8) }
            Json.parseToJsonElement(text).jsonObject
        }
        val pin: String get() = root.getValue("pin").jsonPrimitive.content
        val carAuthId: String get() = root.getValue("carAuthId").jsonPrimitive.content
        val phoneAuthId: String get() = root.getValue("phoneAuthId").jsonPrimitive.content

        fun phoneMessages(scenario: String): List<String> =
            root.getValue(scenario).jsonObject.getValue("messages").jsonArray
                .map { it.jsonObject }
                .filter { it.getValue("from").jsonPrimitive.content == "phone" }
                .map { it.getValue("message").jsonPrimitive.content }

        fun carSeed(scenario: String): String =
            root.getValue(scenario).jsonObject.getValue("carSeed").jsonPrimitive.content

        fun sessionKey(scenario: String): ByteArray =
            root.getValue(scenario).jsonObject.getValue("sessionKey").jsonPrimitive.content.hexToBytes()
    }

    /**
     * 与 core:auth 测试里 TestPhone 相同的确定性随机源：SHA-256(seed ‖ BE32(i)) 依次拼接。
     * core:auth 测试的类不在本模块测试类路径里，所以这里按同样算法另写一份。
     */
    private class SequenceRandom(seed: String) : SecureRandom() {
        private val seedBytes = seed.toByteArray(Charsets.US_ASCII)
        private var block = ByteArray(0)
        private var position = 0
        private var counter = 0

        @Synchronized
        override fun nextBytes(bytes: ByteArray) {
            for (i in bytes.indices) {
                if (position == block.size) {
                    val md = MessageDigest.getInstance("SHA-256")
                    md.update(seedBytes)
                    md.update(byteArrayOf((counter ushr 24).toByte(), (counter ushr 16).toByte(), (counter ushr 8).toByte(), counter.toByte()))
                    block = md.digest()
                    counter++
                    position = 0
                }
                bytes[i] = block[position++]
            }
        }
    }

    /** 真实的 nearby/dmsdp/hisight 层来自 ProductionLayers，只把认证器接到对照向量的车机认证身份与真实信任库。 */
    private class VectorLayers(
        private val config: ReceiverConfig,
        private val store: TrustStore,
        private val carSeed: String,
        private val pin: String?,
        audio: AudioStreamListener,
    ) : Layers {
        private val real = ProductionLayers(config, audio)

        override fun nearby(): NearbyLayer = real.nearby()

        override fun auth(): AuthLayer {
            val session = HiCarAuthSession(
                HiCarAuthConfig(
                    service = config.identity.authService,
                    selfAuthId = Vectors.carAuthId,
                    envelopeVersion = config.authEnvelopeVersion,
                    pin = pin,
                ),
                AccessoryAuthenticatorFactory { authConfig ->
                    // 每次重发握手都按确定种子重建认证器，与生成对照向量时一致。
                    KotlinAccessoryAuthenticator(authConfig, store, SequenceRandom(carSeed))
                },
                SecureRandom(),
            ) { config.authDeviceInfo() }
            return object : AuthLayer {
                override fun feed(data: ByteArray, offset: Int, length: Int) = session.feed(data, offset, length)
                override fun onConnectionClosed() = session.onConnectionClosed()
            }
        }

        override fun dmsdp(sessionKey: ByteArray, device: DmsdpConfig): DmsdpLayer =
            real.dmsdp(sessionKey, device)

        override fun hisight(sessionKey: ByteArray, sink: AccessUnitSink, stream: HiSightConfig): HiSightLayer =
            real.hisight(sessionKey, sink, stream)
    }

    /** 一次真实会话：真实会话编排、真实各层、真实 SocketRunner。 */
    private class RealStack(
        val config: ReceiverConfig,
        store: TrustStore,
        carSeed: String,
        pin: String?,
        audio: AudioStreamListener = AudioStreamListener.NONE,
    ) {
        val events: MutableList<SessionEvent> = Collections.synchronizedList(ArrayList())
        private val layers = VectorLayers(config, store, carSeed, pin, audio)
        val session = ReceiverSession(config, AccessUnitSink { }, layers)
        private val threadPrefix = "real-stack-${COUNTER.incrementAndGet()}"
        val runner = SocketRunner(session, { events += it }, SocketRunner.Options(threadName = threadPrefix))

        fun start() {
            runner.start()
            awaitEvent("控制监听") { it is SessionEvent.ControlListening }
        }

        fun awaitEvent(what: String, timeoutMillis: Long = 5_000, predicate: (SessionEvent) -> Boolean): SessionEvent {
            awaitCondition(timeoutMillis, what) {
                val snapshot = synchronized(events) { events.toList() }
                snapshot.firstOrNull(predicate)
            }
            return synchronized(events) { events.first(predicate) }
        }

        fun awaitCondition(timeoutMillis: Long = 5_000, what: String = "条件", predicate: () -> Any?) {
            val deadline = System.nanoTime() + timeoutMillis * 1_000_000
            while (System.nanoTime() < deadline) {
                if (predicate() != null) return
                Thread.sleep(5)
            }
            val diagnostic = synchronized(events) { events.joinToString(" | ") { it.toString() } }
            fail("等待 $what 超时（${timeoutMillis}ms）：$diagnostic")
        }

        fun awaitCount(predicate: (SessionEvent) -> Boolean, count: Int, timeoutMillis: Long = 5_000) {
            awaitCondition(timeoutMillis, "$count 个事件") {
                val n = synchronized(events) { events.count(predicate) }
                if (n >= count) n else null
            }
        }

        fun ended(timeoutMillis: Long = 5_000): EndReason {
            val event = awaitEvent("会话结束", timeoutMillis) { it is SessionEvent.Ended }
            return assertIs<SessionEvent.Ended>(event).reason
        }

        fun close() {
            runner.close()
            val alive = Thread.getAllStackTraces().keys.filter { it.name.startsWith(threadPrefix) && it.isAlive }
            assertTrue(alive.isEmpty(), "SocketRunner 线程没有退出：${alive.map { it.name }}")
        }
    }

    private class AudioRecorder : AudioStreamListener {
        val events: MutableList<AudioEvent> = Collections.synchronizedList(ArrayList())
        val raw = ByteArrayOutputStream()
        val packets: MutableList<ByteArray> = Collections.synchronizedList(ArrayList())

        override fun onAudioEvent(event: AudioEvent) {
            events += event
        }

        @Synchronized
        override fun onAudioRawData(stream: AudioStreamInfo, data: ByteArray, offset: Int, length: Int) {
            raw.write(data, offset, length)
        }

        override fun onAudioPacket(packet: AudioPacket) {
            packets += packet.copyPayload()
        }
    }

    /** 手机一侧的 nearby 控制帧构造/解密，密钥材料来自合成身份资产。 */
    private class PhoneNearby(keys: NearbyKeyMaterial) {
        private val root: ByteArray = run {
            val a = keys.constA
            val b = keys.constB
            val r = keys.rootKey
            val n = r.size
            val h1 = ByteArray(n) { i -> (a[(i + 3) % n].toInt() xor b[i].toInt()).toByte() }
            ByteArray(n) { i -> (h1[(i - 5 + n) % n].toInt() xor r[i].toInt()).toByte() }
        }
        private var counter = 0

        fun tlv(tag: Int, value: ByteArray = ByteArray(0)): ByteArray =
            ByteWriter().ea(tag).ea(value.size).bytes(value).toByteArray()

        fun plain(outer: Int, payload: ByteArray): ByteArray =
            NearbyRaw(outer, 0, ByteArray(0), payload).encode()

        fun sealed(outer: Int, payload: ByteArray): ByteArray {
            val seed = ByteArray(8) { (0x30 + counter * 8 + it).toByte() }
            counter++
            val flagValue = tlv(1, seed)
            return NearbyRaw(outer, 1, flagValue, crypt(Cipher.ENCRYPT_MODE, seed, payload)).encode()
        }

        /** 解开车机发来的一帧：外层类型、是否加密、明文载荷。 */
        fun open(raw: NearbyRaw): Triple<Int, Boolean, ByteArray> {
            if (raw.flag and 1 == 0) return Triple(raw.outer, false, raw.payload)
            val items = parseTlv(raw.flagValue)
            val seed = items.single { it.first == 1 }.second
            assertEquals(8, seed.size, "加密帧种子长度")
            return Triple(raw.outer, true, crypt(Cipher.DECRYPT_MODE, seed, raw.payload))
        }

        private fun crypt(mode: Int, seed: ByteArray, data: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(root, "HmacSHA256"))
            val e = mac.doFinal(seed)
            val cipher = Cipher.getInstance("AES/CFB/NoPadding")
            cipher.init(mode, SecretKeySpec(e.copyOfRange(0, 16), "AES"), IvParameterSpec(e.copyOfRange(16, 32)))
            return cipher.doFinal(data)
        }

        companion object {
            /** 手机首包：版本 5、摘要（12 位十六进制加 NUL）、要求加密。 */
            val FIRST: ByteArray =
                ByteWriter()
                    .ea(1).ea(1).bytes(byteArrayOf(5))
                    .ea(3).ea(13).bytes("0123456789AB\u0000".toByteArray())
                    .ea(5).ea(1).bytes(byteArrayOf(2))
                    .toByteArray()
        }
    }

    /** 线上的一帧 nearby：`7F EA(外层) EA(标志) EA(标志段长度) 标志段 EA(载荷长度) 载荷 CRC16`。 */
    private class NearbyRaw(
        val outer: Int,
        val flag: Int,
        val flagValue: ByteArray,
        val payload: ByteArray,
    ) {
        fun encode(): ByteArray {
            val body = ByteWriter()
                .u8(0x7F)
                .ea(outer)
                .ea(flag).ea(flagValue.size).bytes(flagValue)
                .ea(payload.size).bytes(payload)
                .toByteArray()
            return ByteWriter().bytes(body).u16Le(Crc16Arc.compute(body)).toByteArray()
        }

        companion object {
            fun read(input: InputStream): NearbyRaw {
                val head = input.read()
                if (head != 0x7F) throw MalformedMessageException("nearby 帧头不是 0x7F：$head")
                val raw = ByteArrayOutputStream().apply { write(0x7F) }
                val outer = readEa(input, raw)
                val flag = readEa(input, raw)
                val flagLength = readEa(input, raw)
                val flagValue = readExactly(input, flagLength).also { raw.write(it) }
                val payloadLength = readEa(input, raw)
                val payload = readExactly(input, payloadLength).also { raw.write(it) }
                val crcBytes = readExactly(input, 2)
                val body = raw.toByteArray()
                val expected = (crcBytes[0].toInt() and 0xFF) or ((crcBytes[1].toInt() and 0xFF) shl 8)
                assertEquals(Crc16Arc.compute(body), expected, "nearby 帧 CRC 校验")
                return NearbyRaw(outer, flag, flagValue, payload)
            }
        }
    }

    private object PhoneDmsdp {
        val NEGOTIATION: ByteArray = "7f81900000000000000000000000000000000019e7".hexToBytes()

        fun plainFrame(text: String): ByteArray {
            val body = text.toByteArray(Charsets.US_ASCII)
            return byteArrayOf(0x00, (body.size ushr 8).toByte(), body.size.toByte()) + body
        }

        fun encryptedFrame(text: String, key: ByteArray, ivSeed: Int): ByteArray =
            encryptedFrame(text.toByteArray(Charsets.US_ASCII), key, ivSeed)

        fun encryptedFrame(plain: ByteArray, key: ByteArray, ivSeed: Int): ByteArray {
            val iv = ByteArray(16) { (ivSeed + it).toByte() }
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            val payload = iv + cipher.doFinal(plain)
            return byteArrayOf(0xAB.toByte(), (payload.size ushr 8).toByte(), payload.size.toByte()) + payload
        }

        fun decryptControl(payload: ByteArray, key: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(payload.copyOf(16)))
            return cipher.doFinal(payload, 16, payload.size - 16)
        }

        fun trigger(method: String, cseq: Int): String {
            val body = "msdp_trigger_method: $method\r\n"
            return "SET_PARAMETER * DMSDP/1.0\r\ncseq: $cseq\r\nserviceid: speaker1\r\nservicetype: 3\r\ndatasessionid: 314\r\n" +
                "simple: 1\r\nparaaudio: SampleRate=48000;Format=16;ChannelNum=2;Codec=0\r\ncontent-length: ${body.length}\r\n\r\n$body"
        }

        /** 4 字节大端长度 ‖ IV16 ‖ 加密的 RTP（载荷是 1024 帧的双声道正弦）。 */
        fun audioFrame(sequence: Int, key: ByteArray): Pair<ByteArray, ByteArray> {
            val pcm = ByteArray(4096)
            for (i in 0 until 1024) {
                val v = (6000 * sin(2 * PI * 440 * (sequence * 1024 + i) / 48_000.0)).roundToInt()
                for (c in 0 until 2) {
                    pcm[i * 4 + c * 2] = v.toByte()
                    pcm[i * 4 + c * 2 + 1] = (v shr 8).toByte()
                }
            }
            val rtp = byteArrayOf(0x80.toByte(), 97, 0, sequence.toByte(), 0, 0, 0, 0, 0x0A, 0x0B, 0x0C, 0x0D) + pcm
            val iv = ByteArray(16) { (0x30 + sequence + it).toByte() }
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            val sealed = iv + cipher.doFinal(rtp)
            val n = sealed.size
            return (byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()) + sealed) to pcm
        }
    }

    private class SessionFrame(val module: Int, val payload: ByteArray)

    private class ControlFrame(val encrypted: Boolean, val payload: ByteArray)

    private fun realConfig(
        port: Int,
        audio: AudioSettings? = null,
        pin: String? = null,
    ): ReceiverConfig = ReceiverConfig(
        identity = Synthetic.IDENTITY,
        bluetoothAddress = Synthetic.BLUETOOTH,
        localIp = LOOPBACK,
        controlPort = port,
        display = DisplaySettings(1280, 720, 30, dpi = 160, density = 1.0),
        authEnvelopeVersion = Synthetic.ENVELOPE_VERSION,
        trustStore = InMemoryTrustStore(),
        controlBindHost = LOOPBACK,
        wallClock = { 1_767_312_000_000L },
        timeZone = java.util.TimeZone.getTimeZone("UTC"),
        pin = pin,
        audio = audio,
    )

    private fun freePort(): Int = ServerSocket(0, 1, InetAddress.getByName(LOOPBACK)).use { it.localPort }

    private fun phoneEnvelope(operType: Int, data: String, version: String = Synthetic.ENVELOPE_VERSION): String =
        "{\"version\":${JsonPrimitive(version)},\"oper_type\":$operType,\"data\":${JsonPrimitive(data)}}"

    private fun handshake(hasPin: Boolean, phoneId: String = Vectors.phoneAuthId): String {
        val body = "{\"deviceId\":\"$phoneId\",\"has_pin\":$hasPin,\"usb_connection\":true,\"next\":\"1\"}"
        return phoneEnvelope(1, body)
    }

    private fun scenarioBytes(hasPin: Boolean, scenario: String, handshakeRepeats: Int = 1): ByteArray {
        val out = ByteArrayOutputStream()
        repeat(handshakeRepeats) { out.write(handshake(hasPin).toByteArray(Charsets.UTF_8)) }
        for (message in Vectors.phoneMessages(scenario)) {
            out.write(phoneEnvelope(3, message).toByteArray(Charsets.UTF_8))
        }
        return out.toByteArray()
    }

    private fun Socket.send(bytes: ByteArray) {
        getOutputStream().write(bytes)
        getOutputStream().flush()
    }

    private fun Socket.send(text: String) = send(text.toByteArray(Charsets.UTF_8))

    private fun readNearby(socket: Socket): NearbyRaw = NearbyRaw.read(socket.getInputStream())

    private fun readSessionFrame(socket: Socket, key: ByteArray? = null): SessionFrame {
        val input = socket.getInputStream()
        val head = input.read()
        assertEquals(0x7F, head, "DMSDP 会话帧头")
        val body = ByteArrayOutputStream().apply { write(0x7F) }
        val module = readEa(input, body)
        val length = readEa(input, body)
        val payload = readExactly(input, length).also { body.write(it) }
        val crc = readExactly(input, 2)
        val expected = (crc[0].toInt() and 0xFF) or ((crc[1].toInt() and 0xFF) shl 8)
        assertEquals(Crc16Arc.compute(body.toByteArray()), expected, "DMSDP 会话帧 CRC")
        return SessionFrame(module, payload)
    }

    private fun readControlFrame(socket: Socket): ControlFrame {
        val input = socket.getInputStream()
        val flag = input.read()
        assertTrue(flag == 0x00 || flag == 0xAB, "控制帧标志 0x${Integer.toHexString(flag)}")
        val hi = input.read()
        val lo = input.read()
        val length = (hi shl 8) or lo
        assertTrue(length > 0, "控制帧长度不能为 0")
        return ControlFrame(flag == 0xAB, readExactly(input, length))
    }

    private fun parseResponsePort(payload: ByteArray, expectedBusiness: Int, expectedTag: String): Int {
        val value = parseTlv(payload).single { it.first == 4 }.second
        val r = ByteReader(value)
        val status = r.ea()
        val port = r.ea()
        val channel = r.ea()
        val business = r.ea()
        val tag = r.bytes(r.ea())
        val protocol = r.ea()
        assertEquals(0, status, "建 socket 应答应为接受")
        assertEquals(6, channel)
        assertEquals(expectedBusiness, business)
        assertContentEquals(expectedTag.toByteArray(), tag)
        assertEquals(1, protocol)
        assertTrue(port in 1..65535, "监听端口应在 1..65535：$port")
        return port
    }

    private fun openSocket(port: Int, sockets: MutableList<Socket>): Socket {
        val socket = Socket(LOOPBACK, port).apply { soTimeout = 5_000 }
        sockets += socket
        return socket
    }

    /** 手机连控制通道并完成 nearby 加密握手：先收明文 connectId，再发首包，收 TLV7 和握手应答。 */
    private fun connectAndHandshakeNearby(port: Int, phone: PhoneNearby, sockets: MutableList<Socket>): Socket {
        val control = openSocket(port, sockets)
        val connectId = readNearby(control)
        assertEquals(0, connectId.outer)
        assertEquals(0, connectId.flag)
        assertTrue(connectId.payload.isNotEmpty(), "车机应先发明文 connectId")
        control.send(phone.plain(0, PhoneNearby.FIRST))
        val first = readNearby(control)
        val second = readNearby(control)
        assertEquals(0, first.outer)
        assertEquals(0, second.outer)
        assertTrue(first.flag and 1 == 1 && second.flag and 1 == 1, "加密握手后车机发加密帧")
        val (_, encrypted, reply) = phone.open(second)
        assertTrue(encrypted)
        val tags = parseTlv(reply).map { it.first }
        assertTrue(tags.containsAll(listOf(2, 4, 6)), "握手应答应含 TLV2/4/6：$tags")
        return control
    }

    private fun requestPort(control: Socket, phone: PhoneNearby, businessId: Int, tag: String): Int {
        val requestValue = ByteWriter()
            .ea(6).ea(businessId).ea(tag.length).bytes(tag.toByteArray()).ea(1)
            .toByteArray()
        val payload = phone.tlv(3, requestValue)
        control.send(phone.sealed(4, payload))
        val response = readNearby(control)
        assertEquals(4, response.outer)
        val (_, encrypted, plain) = phone.open(response)
        assertTrue(encrypted)
        return parseResponsePort(plain, businessId, tag)
    }

    private fun connectAuth(port: Int, sockets: MutableList<Socket>): Socket = openSocket(port, sockets)

    private fun sendAuth(socket: Socket, bytes: ByteArray) = socket.send(bytes)

    private fun sendAuth(socket: Socket, text: String) = socket.send(text)

    private fun readDmsdpControlPort(dmsdp: Socket): Int {
        val frame = readSessionFrame(dmsdp)
        assertEquals(1, frame.module)
        assertEquals(16, frame.payload.size)
        assertEquals(0, frame.payload[0].toInt(), "首轮协商应成功")
        return ((frame.payload[1].toInt() and 0xFF) shl 8) or (frame.payload[2].toInt() and 0xFF)
    }

    /** 手机连设备控制连接并选择加密（TCP 保活），等车机进入 DeviceSessionReady。 */
    private fun prepareEncryptedDmsdpControl(
        stack: RealStack,
        controlPort: Int,
        sockets: MutableList<Socket>,
        key: ByteArray,
    ): Socket {
        val dmsdpControl = openSocket(controlPort, sockets)
        val options = readControlFrame(dmsdpControl)
        assertFalse(options.encrypted)
        val optionsText = String(options.payload, Charsets.US_ASCII)
        assertTrue(optionsText.startsWith("OPTIONS * DMSDP/1.0\r\n") && "UdpKA: 1\r\n" in optionsText, optionsText)
        dmsdpControl.send(
            PhoneDmsdp.plainFrame(
                "SET_PARAMETER * DMSDP/1.0\r\nCSeq: 1\r\nCryptoVer: 1\r\nCryptoSwitch: 222\r\nCryptoAlg: aes128-ctr\r\nUdpKA: 0\r\n\r\n",
            ),
        )
        val selected = readControlFrame(dmsdpControl)
        assertFalse(selected.encrypted, "加密选择应答应为明文")
        val selectedText = String(selected.payload, Charsets.US_ASCII)
        assertTrue(selectedText.startsWith("DMSDP/1.0 200 OK") && "CSeq: 1\r\n" in selectedText, selectedText)
        stack.awaitEvent("设备会话就绪") { it is SessionEvent.DeviceSessionReady && it.keepAlive == KeepAliveMode.TCP }
        assertTrue(stack.session.isEnded.not())
        return dmsdpControl
    }

    @Test
    fun fullRealStackPairingEncryptsAndCarriesAudioOverLoopback() {
        val store = InMemoryTrustStore()
        val config = realConfig(freePort(), audio = AudioSettings())
        val recorder = AudioRecorder()
        val stack = RealStack(config, store, Vectors.carSeed("pair"), Vectors.pin, recorder)
        val sockets = ArrayList<Socket>()
        val key = Vectors.sessionKey("pair")
        val phone = PhoneNearby(Synthetic.IDENTITY.nearbyKeys)
        try {
            stack.start()
            val control = connectAndHandshakeNearby(config.controlPort, phone, sockets)
            val authPort = requestPort(control, phone, 19, "hicarAuth")
            val auth = connectAuth(authPort, sockets)

            // 设备握手连发两遍（中间没有认证数据）：真实 HiCarAuthSession 应按新的一次重新应答，之后仍配对成功。
            sendAuth(auth, scenarioBytes(hasPin = true, scenario = "pair", handshakeRepeats = 2))
            stack.awaitCount({ it is SessionEvent.AuthStarted }, 2)
            stack.awaitEvent("配对认证成功") { it is SessionEvent.Authenticated && it.mode == AuthMode.PIN_PAIRING }
            val serviceId = ServiceId.of(Synthetic.IDENTITY.authService)
            assertTrue(store.findPeer(serviceId, Vectors.phoneAuthId.toByteArray()) != null, "配对成功后信任库应记下手机")
            assertTrue(store.findLocalIdentity(serviceId, Vectors.carAuthId.toByteArray()) != null, "配对成功后信任库应记下车机长期身份")

            // 认证成功后手机请求业务 20，拿到业务 20 端口和另开的控制监听端口。
            val dmsdpPort = requestPort(control, phone, 20, "DMSDP")
            val dmsdp = openSocket(dmsdpPort, sockets)
            dmsdp.send(PhoneDmsdp.NEGOTIATION)
            val controlPort = readDmsdpControlPort(dmsdp)
            val dmsdpControl = prepareEncryptedDmsdpControl(stack, controlPort, sockets, key)

            // 音频控制：加密触发 OPTIONS → 车机回 200 并开数据端口 → 车机加密发 SETUP → 手机 200 并连数据端口推流。
            dmsdpControl.send(PhoneDmsdp.encryptedFrame(PhoneDmsdp.trigger("OPTIONS", 21), key, 0x10))
            val triggerAnswer = readControlFrame(dmsdpControl)
            assertTrue(triggerAnswer.encrypted)
            val triggerText = String(PhoneDmsdp.decryptControl(triggerAnswer.payload, key), Charsets.US_ASCII)
            assertTrue(triggerText.startsWith("DMSDP/1.0 200 OK") && "CSeq: 21\r\n" in triggerText, triggerText)

            val setupFrame = readControlFrame(dmsdpControl)
            assertTrue(setupFrame.encrypted)
            val setupText = String(PhoneDmsdp.decryptControl(setupFrame.payload, key), Charsets.US_ASCII)
            assertTrue(setupText.startsWith("SETUP * DMSDP/1.0\r\nServiceID: speaker1\r\n"), setupText)
            assertTrue("CSeq: 2\r\n" in setupText && "TCP: 1\r\nCodec: 1\r\n" in setupText, setupText)
            val audioPort = Regex("client_port=(\\d+)--1\\r\\n").find(setupText)?.groupValues?.get(1)?.toInt()
                ?: fail("SETUP 里没有 client_port：$setupText")
            assertEquals(0, audioPort % 2, "音频数据端口应为偶数")

            dmsdpControl.send(PhoneDmsdp.encryptedFrame("DMSDP/1.0 200 OK\r\nCSeq: 2\r\n\r\n", key, 0x20))
            val audio = openSocket(audioPort, sockets)
            val frames = (0 until 4).map { PhoneDmsdp.audioFrame(it, key) }
            val wire = frames.fold(ByteArray(0)) { acc, frame -> acc + frame.first }
            var pos = 0
            while (pos < wire.size) {
                val n = minOf(700, wire.size - pos)
                audio.send(wire.copyOfRange(pos, pos + n))
                pos += n
            }
            stack.awaitCondition(what = "收到 4 个音频包") {
                if (recorder.packets.size >= 4) recorder.packets.size else null
            }
            assertContentEquals(wire, recorder.raw.toByteArray())
            assertEquals(4, recorder.packets.size)
            frames.forEachIndexed { i, frame -> assertContentEquals(frame.second, recorder.packets[i], "第 $i 个音频包") }
            assertTrue(recorder.events.any { it is AudioEvent.FirstPacket }, recorder.events.toString())

            // 本机正常停止：先发 TEARDOWN 再关闭全部资源，事件 Ended(LocalStop) 只出现一次。
            stack.runner.close()
            val reason = assertIs<EndReason.LocalStop>(stack.ended())
            assertEquals("本机停止", reason.toString())
            assertEquals(1, synchronized(stack.events) { stack.events.count { it is SessionEvent.Ended } })
            // runner.close 已经等线程退出，close 里再确认一次不重复启动。
            val alive = Thread.getAllStackTraces().keys.filter { it.name.startsWith("real-stack-") && it.isAlive }
            assertTrue(alive.isEmpty(), "结束后没有遗留线程：${alive.map { it.name }}")
        } finally {
            sockets.forEach { runCatching { it.close() } }
            runCatching { stack.runner.close() }
        }
    }

    @Test
    fun wrongPinVectorFailsAuthAndEndsSession() {
        val store = InMemoryTrustStore()
        val config = realConfig(freePort())
        val stack = RealStack(config, store, Vectors.carSeed("wrongPin"), Vectors.pin)
        val sockets = ArrayList<Socket>()
        val phone = PhoneNearby(Synthetic.IDENTITY.nearbyKeys)
        try {
            stack.start()
            val control = connectAndHandshakeNearby(config.controlPort, phone, sockets)
            val authPort = requestPort(control, phone, 19, "hicarAuth")
            val auth = connectAuth(authPort, sockets)
            sendAuth(auth, scenarioBytes(hasPin = true, scenario = "wrongPin"))
            val reason = assertIs<EndReason.AuthFailed>(stack.ended())
            val failure = assertIs<AuthFailure.Local>(reason.failure)
            assertEquals(HcError.VERIFY_PROOF_FAILED, failure.error)
            assertEquals(1, synchronized(stack.events) { stack.events.count { it is SessionEvent.Ended } })
            assertEquals(0, store.snapshot().peers.size, "失败的配对不得写入信任库")
            assertEquals(0, store.snapshot().identities.size, "失败的配对不得持久化本机身份")
            // runner 已按协议关闭连接：控制连接收到 EOF。
            assertEquals(-1, try { control.getInputStream().read() } catch (e: java.net.SocketException) { -1 })
        } finally {
            sockets.forEach { runCatching { it.close() } }
            runCatching { stack.runner.close() }
        }
    }

    @Test
    fun trustedReconnectWithoutTrustIsRejected() {
        val store = InMemoryTrustStore()
        val config = realConfig(freePort())
        val stack = RealStack(config, store, Vectors.carSeed("sts"), null)
        val sockets = ArrayList<Socket>()
        val phone = PhoneNearby(Synthetic.IDENTITY.nearbyKeys)
        try {
            stack.start()
            val control = connectAndHandshakeNearby(config.controlPort, phone, sockets)
            val authPort = requestPort(control, phone, 19, "hicarAuth")
            val auth = connectAuth(authPort, sockets)
            sendAuth(auth, handshake(hasPin = false))
            val reason = assertIs<EndReason.AuthFailed>(stack.ended())
            assertEquals(AuthFailure.NotTrusted, reason.failure)
            assertEquals(-1, try { auth.getInputStream().read() } catch (e: java.net.SocketException) { -1 })
        } finally {
            sockets.forEach { runCatching { it.close() } }
            runCatching { stack.runner.close() }
        }
    }

    @Test
    fun closedAuthConnectionMidMessageReportsIncomplete() {
        val store = InMemoryTrustStore()
        val config = realConfig(freePort())
        val stack = RealStack(config, store, Vectors.carSeed("pair"), Vectors.pin)
        val sockets = ArrayList<Socket>()
        val phone = PhoneNearby(Synthetic.IDENTITY.nearbyKeys)
        try {
            stack.start()
            val control = connectAndHandshakeNearby(config.controlPort, phone, sockets)
            val authPort = requestPort(control, phone, 19, "hicarAuth")
            val auth = connectAuth(authPort, sockets)
            sendAuth(auth, handshake(hasPin = true))
            stack.awaitEvent("开始认证") { it is SessionEvent.AuthStarted }
            // 发了半条 JSON 后手机关掉认证连接：应按连接中断（带未完成消息）结束认证。
            auth.send("{\"oper_type\":3,\"data\":\"")
            // 这里只半关闭输出：直接 close() 时若还有没读走的握手应答，TCP 可能以 RST 结束，
            // 会被正确地归为网络错误，测不到「半条消息断开」这条路径。
            auth.shutdownOutput()
            val reason = assertIs<EndReason.AuthFailed>(stack.ended())
            val failure = assertIs<AuthFailure.ConnectionClosed>(reason.failure)
            assertTrue(failure.incompleteMessage)
        } finally {
            sockets.forEach { runCatching { it.close() } }
            runCatching { stack.runner.close() }
        }
    }

    @Test
    fun malformedAuthMessageEndsSessionAsProtocolError() {
        val store = InMemoryTrustStore()
        val config = realConfig(freePort())
        val stack = RealStack(config, store, Vectors.carSeed("pair"), Vectors.pin)
        val sockets = ArrayList<Socket>()
        val phone = PhoneNearby(Synthetic.IDENTITY.nearbyKeys)
        try {
            stack.start()
            val control = connectAndHandshakeNearby(config.controlPort, phone, sockets)
            val authPort = requestPort(control, phone, 19, "hicarAuth")
            val auth = connectAuth(authPort, sockets)
            sendAuth(auth, handshake(hasPin = true))
            stack.awaitEvent("开始认证") { it is SessionEvent.AuthStarted }
            auth.send("{\"oper_type\":9,\"data\":\"{}\"}")
            val reason = assertIs<EndReason.ProtocolError>(stack.ended())
            assertEquals(SessionLayer.AUTH, reason.layer)
            assertTrue("不支持的 oper_type" in reason.message, reason.message)
        } finally {
            sockets.forEach { runCatching { it.close() } }
            runCatching { stack.runner.close() }
        }
    }

    @Test
    fun malformedDmsdpPlaintextAfterEncryptionEndsSession() {
        val store = InMemoryTrustStore()
        val config = realConfig(freePort())
        val stack = RealStack(config, store, Vectors.carSeed("pair"), Vectors.pin)
        val sockets = ArrayList<Socket>()
        val key = Vectors.sessionKey("pair")
        val phone = PhoneNearby(Synthetic.IDENTITY.nearbyKeys)
        try {
            stack.start()
            val control = connectAndHandshakeNearby(config.controlPort, phone, sockets)
            val authPort = requestPort(control, phone, 19, "hicarAuth")
            val auth = connectAuth(authPort, sockets)
            sendAuth(auth, scenarioBytes(hasPin = true, scenario = "pair"))
            stack.awaitEvent("配对成功") { it is SessionEvent.Authenticated }
            val dmsdpPort = requestPort(control, phone, 20, "DMSDP")
            val dmsdp = openSocket(dmsdpPort, sockets)
            dmsdp.send(PhoneDmsdp.NEGOTIATION)
            val dmsdpControlPort = readDmsdpControlPort(dmsdp)
            val dmsdpControl = prepareEncryptedDmsdpControl(stack, dmsdpControlPort, sockets, key)
            // 加密之后又收到明文控制帧：协议错误，结束会话。
            dmsdpControl.send(PhoneDmsdp.plainFrame("SET_PARAMETER * DMSDP/1.0\r\nCSeq: 9\r\n\r\n"))
            val reason = assertIs<EndReason.ProtocolError>(stack.ended())
            assertEquals(SessionLayer.DMSDP, reason.layer)
            assertTrue("加密之后又收到明文控制帧" in reason.message, reason.message)
        } finally {
            sockets.forEach { runCatching { it.close() } }
            runCatching { stack.runner.close() }
        }
    }

    @Test
    fun pairThenDisconnectAndTrustedReconnectInNewSessionOverLoopback() {
        val store = InMemoryTrustStore()
        val phone = PhoneNearby(Synthetic.IDENTITY.nearbyKeys)
        val firstConfig = realConfig(freePort())
        val first = RealStack(firstConfig, store, Vectors.carSeed("pair"), Vectors.pin)
        val firstSockets = ArrayList<Socket>()
        try {
            first.start()
            val control = connectAndHandshakeNearby(firstConfig.controlPort, phone, firstSockets)
            val authPort = requestPort(control, phone, 19, "hicarAuth")
            val auth = connectAuth(authPort, firstSockets)
            sendAuth(auth, scenarioBytes(hasPin = true, scenario = "pair"))
            first.awaitEvent("首次配对成功") { it is SessionEvent.Authenticated && it.mode == AuthMode.PIN_PAIRING }
            // 认证完成后、设备会话还没开始，手机把控制通道 TCP 断开：会话应结束；之后新会话用同一信任库免码回连。
            control.close()
            val reason = assertIs<EndReason.PeerClosed>(first.ended())
            assertEquals(SessionChannel.CONTROL, reason.channel)
            assertTrue("设备会话还没开始" in reason.detail, reason.detail)
        } finally {
            firstSockets.forEach { runCatching { it.close() } }
            runCatching { first.runner.close() }
        }
        assertTrue(
            store.findPeer(ServiceId.of(Synthetic.IDENTITY.authService), Vectors.phoneAuthId.toByteArray()) != null,
            "首次配对后信任库应保留手机",
        )

        val secondConfig = realConfig(freePort())
        val second = RealStack(secondConfig, store, Vectors.carSeed("sts"), null)
        val secondSockets = ArrayList<Socket>()
        val key = Vectors.sessionKey("sts")
        try {
            second.start()
            val control = connectAndHandshakeNearby(secondConfig.controlPort, phone, secondSockets)
            val authPort = requestPort(control, phone, 19, "hicarAuth")
            val auth = connectAuth(authPort, secondSockets)
            sendAuth(auth, handshake(hasPin = false).toByteArray() + Vectors.phoneMessages("sts")
                .joinToString("") { phoneEnvelope(3, it) }.toByteArray())
            second.awaitEvent("免码回连成功") { it is SessionEvent.Authenticated && it.mode == AuthMode.TRUSTED_RECONNECT }
            val dmsdpPort = requestPort(control, phone, 20, "DMSDP")
            val dmsdp = openSocket(dmsdpPort, secondSockets)
            dmsdp.send(PhoneDmsdp.NEGOTIATION)
            val controlPort = readDmsdpControlPort(dmsdp)
            prepareEncryptedDmsdpControl(second, controlPort, secondSockets, key)
            assertEquals(1, synchronized(second.events) { second.events.count { it is SessionEvent.DeviceSessionReady } })
        } finally {
            secondSockets.forEach { runCatching { it.close() } }
            runCatching { second.runner.close() }
        }
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        val COUNTER = java.util.concurrent.atomic.AtomicInteger()
    }
}

private fun readExactly(input: InputStream, n: Int): ByteArray {
    val out = ByteArray(n)
    var off = 0
    while (off < n) {
        val r = input.read(out, off, n - off)
        if (r < 0) throw EOFException("连接提前结束，还需 ${n - off} 字节")
        off += r
    }
    return out
}

private fun readEa(input: InputStream, raw: ByteArrayOutputStream? = null): Int {
    var value = 0
    var shift = 0
    for (i in 0 until 4) {
        val b = input.read()
        if (b < 0) throw EOFException("EA 读到结尾")
        raw?.write(b)
        value = value or ((b and 0x7F) shl shift)
        if (b and 0x80 != 0) return value
        shift += 7
    }
    throw MalformedMessageException("EA 连续 4 字节没有终止位")
}

private fun parseTlv(payload: ByteArray): List<Pair<Int, ByteArray>> {
    val r = ByteReader(payload)
    val out = ArrayList<Pair<Int, ByteArray>>()
    while (r.remaining > 0) {
        val tag = r.ea()
        val length = r.ea()
        out += tag to r.bytes(length)
    }
    return out
}
