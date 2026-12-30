package io.github.gcbond.openhc.core.dmsdp

import io.github.gcbond.openhc.core.common.MalformedMessageException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * DMSDP 协议与文件分享的失败注入/模糊测试：会话帧、控制帧、设备记录拆帧，以及文件控制/管理消息的畸形输入。
 * 拆帧解析只能抛 [MalformedMessageException]；文件分享出错必须变成 [DmsdpEvent.FileShareFailed]（关闭文件连接），
 * 不能逃出异常或让 DMSDP 会话失效。
 */
class FailureInjectionFuzzTest {

    private class Lcg(seed: Long) {
        private var state = seed
        fun nextInt(bound: Int): Int {
            state = state * 6364136223846793005L + 1442695040888963407L
            return ((state ushr 33).toInt() and Int.MAX_VALUE) % bound
        }
        fun nextByte(): Int = nextInt(256)
        fun bytes(n: Int): ByteArray = ByteArray(n) { nextByte().toByte() }
    }

    private fun fileShareConfig() = DmsdpConfig(
        host = Synthetic.host(),
        deviceId = Synthetic.SELF_ID,
        bluetoothMac = Synthetic.MAC,
        localIp = Synthetic.LOCAL_IP,
        phoneIp = Synthetic.PHONE_IP,
        fileShare = DmsdpConfig.FileShare(),
    )

    private fun le32(value: Int) = byteArrayOf(value.toByte(), (value ushr 8).toByte(), (value ushr 16).toByte(), (value ushr 24).toByte())

    private fun le32(value: Long) = byteArrayOf(value.toByte(), (value ushr 8).toByte(), (value ushr 16).toByte(), (value ushr 24).toByte())

    private fun fileControlFrame(code: Int, content: String): ByteArray {
        val json = "{\"cmdType\":$code,\"cmdContent\":\"${content.replace("\\", "\\\\").replace("\"", "\\\"")}\"}".toByteArray()
        return le32(json.size) + json
    }

    private fun offerFrame(vararg files: Pair<String, Long>): ByteArray =
        fileControlFrame(101, files.joinToString(",", "[", "]") { "{\"fileName\":\"${it.first}\",\"fileSize\":${it.second}}" })

    private fun connectedTransfer(): Pair<IncomingFileTransfer, DmsdpSession.Outputs> {
        val transfer = IncomingFileTransfer(fileShareConfig(), DmsdpConfig.FileShare())
        val setup = DmsdpSession.Outputs()
        assertTrue(transfer.onManagement("{\"cmdId\":\"7\",\"port\":40100}".toByteArray(), {}, setup))
        assertTrue(transfer.onManagement("{\"cmdId\":\"8\",\"port\":40101}".toByteArray(), {}, setup))
        transfer.onConnected(DmsdpChannel.FILE_CONTROL, setup)
        transfer.onConnected(DmsdpChannel.FILE_DATA, setup)
        setup.list.clear()
        return transfer to setup
    }

    @Test
    fun sessionAndControlFrameDecodersRejectMalformedAndTruncatedInputs() {
        val validSession = SessionFrames.encode(SessionFrames.MODULE_SESSION, byteArrayOf(1, 2, 3, 4))
        for (cut in 0 until validSession.size) {
            val decoder = SessionFrameDecoder()
            decoder.append(validSession, 0, cut)
            assertNull(decoder.next(), "会话帧截断 $cut 不应解出帧")
        }
        val full = SessionFrameDecoder()
        full.append(validSession, 0, validSession.size)
        assertContentEquals(byteArrayOf(1, 2, 3, 4), full.next()!!.payload)
        assertNull(full.next())

        // 帧头 EA 编码改动可能让解析器等待更多字节或按非最短编码重解释；载荷与 CRC 改动必须校验失败。
        for (pos in validSession.indices) {
            val mutated = validSession.copyOf().also { it[pos] = (it[pos].toInt() xor 0x01).toByte() }
            val decoder = SessionFrameDecoder()
            decoder.append(mutated, 0, mutated.size)
            try {
                decoder.next()
            } catch (e: MalformedMessageException) {
                // 预期之一。
            } catch (t: Throwable) {
                fail("会话帧位置 $pos 改动抛出非 MalformedMessageException：${t.javaClass.name}")
            }
        }
        for (pos in 3 until validSession.size) {
            val mutated = validSession.copyOf().also { it[pos] = (it[pos].toInt() xor 0x01).toByte() }
            val decoder = SessionFrameDecoder()
            decoder.append(mutated, 0, mutated.size)
            assertFailsWith<MalformedMessageException>("会话帧载荷/CRC 位置 $pos 改动") { decoder.next() }
        }

        // 超过本机单帧上限：不等数据到齐直接拒绝。
        val len = SessionFrames.MAX_PAYLOAD + 1
        val ea = io.github.gcbond.openhc.core.common.codec.Ea.encode(len)
        val header = byteArrayOf(0x7F, 0x81.toByte()) + ea
        val decoderTooLong = SessionFrameDecoder()
        decoderTooLong.append(header, 0, header.size)
        assertFailsWith<MalformedMessageException> { decoderTooLong.next() }

        val validControl = ControlFrames.encode(ControlFrames.FLAG_PLAIN, "hello".toByteArray())
        for (cut in 0 until validControl.size) {
            val decoder = ControlFrameDecoder()
            decoder.append(validControl, 0, cut)
            assertNull(decoder.next(), "控制帧截断 $cut 不应解出帧")
        }
        val controlFull = ControlFrameDecoder()
        controlFull.append(validControl, 0, validControl.size)
        val frame = controlFull.next()!!
        assertTrue(!frame.encrypted)
        assertContentEquals("hello".toByteArray(), frame.payload)
        assertNull(controlFull.next())

        for (bad in listOf(
            byteArrayOf(0x01, 0x00, 0x01, 0x41), // 不认识的标志
            byteArrayOf(0x00, 0x00, 0x00), // 长度为 0
            byteArrayOf(0xAB.toByte(), 0x00, 0x00), // 加密但长度 0
        )) {
            val decoder = ControlFrameDecoder()
            decoder.append(bad, 0, bad.size)
            assertFailsWith<MalformedMessageException>(bad.joinToString { "%02x".format(it) }) { decoder.next() }
        }

        val rnd = Lcg(0xD3D9L)
        repeat(300) { round ->
            val data = rnd.bytes(1 + rnd.nextInt(80))
            try {
                val decoder = SessionFrameDecoder()
                decoder.append(data, 0, data.size)
                decoder.next()
            } catch (e: MalformedMessageException) {
                // 预期拒绝。
            } catch (t: Throwable) {
                fail("第 $round 轮会话帧拆帧抛出非 MalformedMessageException：${t.javaClass.name}: ${t.message}")
            }
            try {
                val decoder = ControlFrameDecoder()
                decoder.append(data, 0, data.size)
                decoder.next()
            } catch (e: MalformedMessageException) {
                // 预期拒绝。
            } catch (t: Throwable) {
                fail("第 $round 轮控制帧拆帧抛出非 MalformedMessageException：${t.javaClass.name}: ${t.message}")
            }
        }
    }

    @Test
    fun deviceRecordsRejectMalformedAndRandomInput() {
        val good = DeviceRecords.encode(1, 17, "{\"cmdId\":\"1\"}".toByteArray())
        assertTrue(DeviceRecords.parseAll(ByteArray(0)).isEmpty())
        for (cut in 1 until good.size) {
            val data = good.copyOf(cut)
            assertFailsWith<MalformedMessageException>("截断 $cut") { DeviceRecords.parseAll(data) }
        }
        assertContentEquals(good, DeviceRecords.encode(1, 17, DeviceRecords.parseAll(good).single().data))

        assertFailsWith<MalformedMessageException> { DeviceRecords.parseAll(byteArrayOf(0x24, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2, 1)) }
        assertFailsWith<MalformedMessageException> { DeviceRecords.parseAll(byteArrayOf(0x23, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)) }

        for (pos in good.indices) {
            val mutated = good.copyOf().also { it[pos] = (it[pos].toInt() xor 0x01).toByte() }
            try {
                val records = DeviceRecords.parseAll(mutated)
                // 改在数据字段上仍可能合法；重新编码必须与改动后的字节一致。
                if (records.size == 1) {
                    assertContentEquals(mutated, DeviceRecords.encode(records[0].module, records[0].type, records[0].data))
                }
            } catch (e: MalformedMessageException) {
                // 预期拒绝。
            } catch (t: Throwable) {
                fail("位置 $pos 改动抛出非 MalformedMessageException：${t.javaClass.name}")
            }
        }

        val rnd = Lcg(0xD3C0L)
        repeat(400) { round ->
            val data = rnd.bytes(rnd.nextInt(96))
            try {
                val records = DeviceRecords.parseAll(data)
                // parseAll 不应留下未处理的字节：非空数据的记录重新编码必须等于原输入。
                if (records.all { it.data.isNotEmpty() }) {
                    val re = records.fold(ByteArray(0)) { acc, r -> acc + DeviceRecords.encode(r.module, r.type, r.data) }
                    assertContentEquals(data, re, "第 $round 轮")
                }
            } catch (e: MalformedMessageException) {
                // 预期拒绝。
            } catch (t: Throwable) {
                fail("第 $round 轮抛出非 MalformedMessageException：${t.javaClass.name}: ${t.message}")
            }
        }
    }

    @Test
    fun malformedFileControlAndManagementOnlyFailFileShare() {
        val rnd = Lcg(0xF11E10FFL)

        // 管理消息：任意非法 UTF-8/JSON 只能变成 FileShareFailed，不能抛出去。
        repeat(80) { round ->
            val transfer = IncomingFileTransfer(fileShareConfig(), DmsdpConfig.FileShare())
            val out = DmsdpSession.Outputs()
            val bad = byteArrayOf(0xFF.toByte()) + rnd.bytes(1 + rnd.nextInt(24))
            val handled = try {
                transfer.onManagement(bad, { _ -> }, out)
            } catch (t: Throwable) {
                fail("第 $round 轮管理消息抛出异常：${t.javaClass.name}: ${t.message}")
            }
            assertTrue(handled, "长度大于 1 的非法管理消息应由文件分享处理")
            assertTrue(out.list.any { it is DmsdpEvent.FileShareFailed }, "第 $round 轮应报告文件分享失败")
        }

        // 文件控制帧：长度非法、非 UTF-8、截断 JSON、未知命令（超 Int 范围）等都必须只结束文件分享。
        val malformedControlFrames = ArrayList<ByteArray>()
        malformedControlFrames += le32(0)
        malformedControlFrames += le32(IncomingFileTransfer.MAX_CONTROL_BYTES + 1)
        repeat(30) {
            val payload = byteArrayOf(0xFF.toByte()) + rnd.bytes(rnd.nextInt(24))
            malformedControlFrames += le32(payload.size) + payload
        }
        val truncatedJson = "{\"cmdType\":".toByteArray()
        malformedControlFrames += le32(truncatedJson.size) + truncatedJson
        malformedControlFrames += le32(1) + "x".toByteArray()
        malformedControlFrames += fileControlFrame(999, "")
        malformedControlFrames += fileControlFrame(102, "unexpected")
        val tooLargeCode = "{\"cmdType\":4294967397,\"cmdContent\":\"[]\"}".toByteArray()
        malformedControlFrames += le32(tooLargeCode.size) + tooLargeCode
        for ((index, frame) in malformedControlFrames.withIndex()) {
            val (transfer, out) = connectedTransfer()
            try {
                transfer.feed(DmsdpChannel.FILE_CONTROL, frame, 0, frame.size, 0L, out)
            } catch (t: Throwable) {
                fail("控制帧 $index 抛出异常：${t.javaClass.name}: ${t.message}")
            }
            assertTrue(out.list.any { it is DmsdpEvent.FileShareFailed }, "控制帧 $index 应报告文件分享失败")
            assertTrue(out.list.any { it is DmsdpAction.Close && it.channel == DmsdpChannel.FILE_CONTROL }, "控制帧 $index 应关闭控制连接")
            assertTrue(out.list.none { it is DmsdpEvent.FileOffered }, "控制帧 $index 不应产出文件请求")
        }

        // 文件数据：非法文件名长度、非 UTF-8 文件名、清单里的文件之外的名字，都只结束文件分享。
        val malformedData = ArrayList<ByteArray>()
        malformedData += le32(0)
        malformedData += le32(256) + ByteArray(256)
        malformedData += le32(2) + byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        malformedData += le32(5) + "other".toByteArray() + "abc".toByteArray()
        repeat(20) {
            val payload = byteArrayOf(0xFF.toByte()) + rnd.bytes(rnd.nextInt(8))
            malformedData += le32(payload.size) + payload
        }
        for ((index, data) in malformedData.withIndex()) {
            val (transfer, out) = connectedTransfer()
            transfer.feed(DmsdpChannel.FILE_CONTROL, offerFrame("a.txt" to 3), 0, offerFrame("a.txt" to 3).size, 0L, out)
            val offerId = assertIs<DmsdpEvent.FileOffered>(out.list.single()).offerId
            out.list.clear()
            transfer.accept(offerId, 0L, out)
            transfer.feed(DmsdpChannel.FILE_DATA, data, 0, data.size, 1L, out)
            assertTrue(out.list.any { it is DmsdpEvent.FileShareFailed }, "数据帧 $index 应报告文件分享失败")
        }
    }

    @Test
    fun dmsdpSessionSurvivesFuzzedFileShareErrorsAndRemainsEncrypted() {
        val session = encryptedSession(config = fileShareConfig()).first
        val phone = Phone()
        fun reconnectFileShare() {
            assertEquals(
                DmsdpChannel.FILE_CONTROL,
                assertIs<DmsdpAction.Connect>(
                    session.feed(
                        DmsdpChannel.CONTROL,
                        phone.encryptedRecord(1, 17, "{\"cmdId\":\"7\",\"port\":40100}".toByteArray()),
                    ).single(),
                ).channel,
            )
            assertEquals(
                DmsdpChannel.FILE_DATA,
                assertIs<DmsdpAction.Connect>(
                    session.feed(
                        DmsdpChannel.CONTROL,
                        phone.encryptedRecord(1, 17, "{\"cmdId\":8,\"port\":40101}".toByteArray()),
                    ).single(),
                ).channel,
            )
            assertTrue(session.onConnected(DmsdpChannel.FILE_CONTROL, 0).isEmpty())
            assertTrue(session.onConnected(DmsdpChannel.FILE_DATA, 0).isEmpty())
        }

        val rnd = Lcg(0x5F1E5E5L)
        for (round in 0 until 40) {
            reconnectFileShare()
            val bad = when (round % 4) {
                0 -> le32(0)
                1 -> le32(IncomingFileTransfer.MAX_CONTROL_BYTES + 1)
                2 -> {
                    val payload = byteArrayOf(0xFF.toByte()) + rnd.bytes(rnd.nextInt(16))
                    le32(payload.size) + payload
                }
                else -> {
                    val payload = "{\"cmdT!".toByteArray()
                    le32(payload.size) + payload
                }
            }
            val out = session.feed(DmsdpChannel.FILE_CONTROL, bad, 0, bad.size, 10L + round)
            assertTrue(out.any { it is DmsdpEvent.FileShareFailed }, "第 $round 轮")
        }
        assertTrue(session.isEncrypted, "文件分享失败后 DMSDP 会话仍保持加密可用")
        // 会话本身还能正常处理控制消息：查询能力仍能回 9。
        val reply = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 17, "{\"cmdId\":\"1\"}".toByteArray()),
        )
        val frame = reply.sends(DmsdpChannel.CONTROL).single()
        val record = DeviceRecords.parseAll(phone.openControlFrame(frame)).single()
        assertEquals(1L, record.module)
        assertEquals(17, record.type)
        assertEquals("{\"cmdId\":\"9\"}", String(record.data))
    }
}
