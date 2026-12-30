package io.github.gcbond.openhc.core.nearby

import io.github.gcbond.openhc.core.common.ByteWriter
import io.github.gcbond.openhc.core.common.MalformedMessageException
import io.github.gcbond.openhc.core.common.toHex
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * nearby 解析边界的失败注入与模糊测试：NearbyFrameDecoder、Tlv、CarInfo、WifiConnectionInfo/WifiLinkMessages。
 * 非法输入必须抛 [MalformedMessageException]（或按约定返回 null / buffered 等待更多字节），不能越界、静默丢弃或产出错误对象。
 */
class MalformedInputFuzzTest {

    private class Lcg(seed: Long) {
        private var state = seed
        fun nextInt(bound: Int): Int {
            state = state * 6364136223846793005L + 1442695040888963407L
            return ((state ushr 33).toInt() and Int.MAX_VALUE) % bound
        }
        fun nextByte(): Int = nextInt(256)
        fun bytes(n: Int): ByteArray = ByteArray(n) { nextByte().toByte() }
    }

    @Test
    fun frameDecoderRejectsMalformedFramesAndClearsBuffer() {
        val valid = NearbyFrame.plain(0, byteArrayOf(1, 2, 3, 4, 5)).encode()

        // 合法帧逐前缀喂入：未完整只返回 null 并缓冲，完整时解出一帧。
        for (cut in 1 until valid.size) {
            val decoder = NearbyFrameDecoder()
            decoder.feed(valid, 0, cut)
            assertNull(decoder.next(), "截断 $cut 不应解出帧")
            assertTrue(decoder.buffered > 0)
        }
        val full = NearbyFrameDecoder()
        full.feed(valid)
        assertContentEquals(byteArrayOf(1, 2, 3, 4, 5), full.next()!!.payload)
        assertNull(full.next())
        assertEquals(0, full.buffered)

        // 帧头/载荷/CRC 任意单字节改动：要么按 EA 非最短编码解析成另一帧（结构仍自洽），
        // 要么必须抛 MalformedMessageException 并清空缓冲；出错后同实例还能继续拆下一帧。
        for (pos in valid.indices) {
            for (flip in intArrayOf(0x01, 0x40, 0x80)) {
                val mutated = valid.copyOf().also { it[pos] = (it[pos].toInt() xor flip).toByte() }
                val decoder = NearbyFrameDecoder()
                decoder.feed(mutated)
                try {
                    decoder.next()
                } catch (e: MalformedMessageException) {
                    assertEquals(0, decoder.buffered, "出错后必须清空缓冲")
                    decoder.feed(valid)
                    assertContentEquals(byteArrayOf(1, 2, 3, 4, 5), decoder.next()!!.payload)
                } catch (t: Throwable) {
                    fail("位置 $pos 翻转 $flip 抛出非 MalformedMessageException：${t.javaClass.name}")
                }
            }
        }
        // 载荷与 CRC 区域改动必然校验失败：明确拒绝而不是返回错帧。
        val payloadAndCrc = (valid.size - 2 until valid.size) + (5 until valid.size - 2)
        for (pos in payloadAndCrc) {
            val mutated = valid.copyOf().also { it[pos] = (it[pos].toInt() xor 0x01).toByte() }
            val decoder = NearbyFrameDecoder()
            decoder.feed(mutated)
            assertFailsWith<MalformedMessageException>("载荷/CRC 位置 $pos") { decoder.next() }
            assertEquals(0, decoder.buffered)
        }

        // 首字节不是 0x7F。
        val badHead = NearbyFrameDecoder()
        badHead.feed(byteArrayOf(0x7E, 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x00, 0x00))
        assertFailsWith<MalformedMessageException> { badHead.next() }
        assertEquals(0, badHead.buffered)

        // 长度超过本机上限：不等数据到齐就直接拒绝，防止无限攒缓冲。
        val hugePayload = ByteWriter().u8(0x7F).ea(0).ea(0).ea(0).ea(NearbyFrameDecoder.DEFAULT_MAX_PAYLOAD + 1).toByteArray()
        val huge = NearbyFrameDecoder()
        huge.feed(hugePayload)
        assertFailsWith<MalformedMessageException> { huge.next() }
        assertEquals(0, huge.buffered)

        val hugeFlag = ByteWriter().u8(0x7F).ea(0).ea(0).ea(NearbyFrameDecoder.MAX_FLAG_VALUE + 1).toByteArray()
        val flagDecoder = NearbyFrameDecoder()
        flagDecoder.feed(hugeFlag)
        assertFailsWith<MalformedMessageException> { flagDecoder.next() }
        assertEquals(0, flagDecoder.buffered)

        // 固定种子随机字节：只能返回 null、合法帧或 MalformedMessageException。
        val rnd = Lcg(0xF7A3EL)
        repeat(400) { round ->
            val data = rnd.bytes(1 + rnd.nextInt(80))
            val decoder = NearbyFrameDecoder()
            decoder.feed(data)
            try {
                while (true) {
                    val frame = decoder.next() ?: break
                    assertTrue(frame.outerType >= 0 && frame.payload.size <= NearbyFrameDecoder.DEFAULT_MAX_PAYLOAD)
                }
            } catch (e: MalformedMessageException) {
                assertEquals(0, decoder.buffered, "第 $round 轮出错后缓冲应清空")
            } catch (t: Throwable) {
                fail("第 $round 轮抛出非 MalformedMessageException：${t.javaClass.name}: ${t.message}")
            }
        }
    }

    @Test
    fun tlvParserRejectsIncompleteLengthsAndRandomBytes() {
        val valid = encodeTlv(3, byteArrayOf(1, 2, 3))
        for (cut in 0 until valid.size) {
            try {
                val items = Tlv.parseAll(valid, 0, cut)
                if (cut < valid.size) assertTrue(items.isEmpty(), "不完整 TLV 不应产出条目（cut=$cut）")
            } catch (e: MalformedMessageException) {
                // 解析到一半发现长度超出剩余字节，允许拒绝。
            } catch (t: Throwable) {
                fail("截断 $cut 抛出非 MalformedMessageException：${t.javaClass.name}")
            }
        }
        val parsed = Tlv.parseAll(valid).single()
        assertEquals(3, parsed.tag)
        assertContentEquals(byteArrayOf(0x01, 0x02, 0x03), parsed.value)

        // 声明长度大于实际剩余：必须拒绝。
        assertFailsWith<MalformedMessageException> { Tlv.parseAll(byteArrayOf(0x81.toByte(), 0x85.toByte(), 0x01)) }
        // 末尾只剩 tag 没有长度字节：必须拒绝。
        assertFailsWith<MalformedMessageException> { Tlv.parseAll(byteArrayOf(0x81.toByte())) }

        val rnd = Lcg(0x71F0L)
        repeat(400) { round ->
            val data = rnd.bytes(1 + rnd.nextInt(64))
            try {
                val items = Tlv.parseAll(data)
                // 能完整解析时，重新编码必须和原字节一致（没有偷偷截断或跳过）。
                val re = ByteWriter().also { w -> for (t in items) w.ea(t.tag).ea(t.length).bytes(t.value) }.toByteArray()
                assertContentEquals(data, re, "第 $round 轮")
            } catch (e: MalformedMessageException) {
                // 预期拒绝。
            } catch (t: Throwable) {
                fail("第 $round 轮抛出非 MalformedMessageException：${t.javaClass.name}: ${t.message}")
            }
        }
    }

    @Test
    fun carInfoRejectsEveryTruncationMutationAndRandomInput() {
        val good = NearbySession.carInfo(Vectors.HOST_1, Vectors.BT_1, Vectors.IP_1, Vectors.PORT_1)
        for (len in 0..100) {
            val data = ByteArray(len) { good[it % good.size] }
            try {
                CarInfo.parse(data)
                assertEquals(CarInfo.LENGTH, len, "只有 91 字节且布局合法才可能解析成功")
            } catch (e: MalformedMessageException) {
                // 预期拒绝。
            } catch (t: Throwable) {
                fail("长度 $len 抛出非 MalformedMessageException：${t.javaClass.name}: ${t.message}")
            }
        }
        for (pos in good.indices) {
            for (value in intArrayOf(0x00, 0x7F, 0xFF)) {
                val mutated = good.copyOf().also { it[pos] = value.toByte() }
                try {
                    val info = CarInfo.parse(mutated)
                    // 落在可变字段（例如 deviceId、蓝牙地址）上仍可能合法：往返编码必须一致。
                    assertContentEquals(mutated, info.encode(), "位置 $pos 写入 $value")
                } catch (e: MalformedMessageException) {
                    // 预期拒绝。
                } catch (t: Throwable) {
                    fail("位置 $pos 写入 $value 抛出非 MalformedMessageException：${t.javaClass.name}")
                }
            }
        }
        val rnd = Lcg(0xCA41L)
        repeat(300) { round ->
            val data = rnd.bytes(rnd.nextInt(120))
            try {
                val info = CarInfo.parse(data)
                assertEquals(CarInfo.LENGTH, data.size, "第 $round 轮")
                assertContentEquals(data, info.encode())
            } catch (e: MalformedMessageException) {
                // 预期拒绝。
            } catch (t: Throwable) {
                fail("第 $round 轮抛出非 MalformedMessageException：${t.javaClass.name}: ${t.message}")
            }
        }
    }

    @Test
    fun wifiConnectionInfoRejectsMalformedStringsAndRoundTripsAcceptedOnes() {
        val hotspot = WifiConnectionInfo(
            WifiMode.HOTSPOT, "192.168.88.2", "OpenHC-测试", "0a:1b:2c:3d:4e:5f", "12345678", 2437, 40100, "192.168.88.1",
        )
        val direct = WifiConnectionInfo(
            WifiMode.DIRECT, "192.168.49.2", "DIRECT-ab-OpenHC", "0a:1b:2c:3d:4e:5f", "12345678", 5745, 41000, "192.168.49.1",
        )
        assertEquals(WifiMode.HOTSPOT, WifiConnectionInfo.parse(hotspot.encode()).mode)
        assertEquals(WifiMode.DIRECT, WifiConnectionInfo.parse(direct.encode()).mode)

        val samples = listOf(hotspot.encode(), direct.encode())
        for (text in samples) {
            for (cut in 0 until text.length) {
                val prefix = text.substring(0, cut)
                try {
                    WifiConnectionInfo.parse(prefix)
                    fail("截断连接串被接受：$prefix")
                } catch (e: MalformedMessageException) {
                    // 预期拒绝。
                } catch (t: Throwable) {
                    fail("截断 $cut 抛出非 MalformedMessageException：${t.javaClass.name}: ${t.message}")
                }
            }
            for (pos in text.indices) {
                for (ch in charArrayOf('\u0000', '\\', '#', 'x', '\n')) {
                    if (text[pos] == ch) continue
                    val mutated = text.substring(0, pos) + ch + text.substring(pos + 1)
                    try {
                        val info = WifiConnectionInfo.parse(mutated)
                        val again = WifiConnectionInfo.parse(info.encode())
                        assertEquals(info.mode, again.mode)
                        assertEquals(info.port, again.port)
                        assertEquals(info.frequencyMhz, again.frequencyMhz)
                        assertEquals(info.phoneIp, again.phoneIp)
                        assertEquals(info.carIp, again.carIp)
                    } catch (e: MalformedMessageException) {
                        // 预期拒绝。
                    } catch (t: Throwable) {
                        fail("位置 $pos 替换为 '$ch' 抛出非 MalformedMessageException：${t.javaClass.name}: ${t.message}")
                    }
                }
            }
        }

        // 明确的结构性非法值：版本、段数、信道不一致、端口为 0、频率不是信道、SSID 含 ##、密码过短。
        val bad = listOf(
            "",
            "##",
            "192.168.88.2##ssid\n0a:1b:2c:3d:4e:5f\n12345678\n2437\n1##version:2##40100##6##hicarApIp:192.168.88.1",
            hotspot.encode().replace("##40100##6", "##0##6"),
            hotspot.encode().replace("2437", "2438"),
            hotspot.encode().replace("##6##", "##7##"),
            hotspot.encode().replace("12345678", "1234567"),
            hotspot.encode().replace("OpenHC-测试", "Open##HC"),
            hotspot.encode().replace("version:3", "version:4"),
            hotspot.encode().replace("hicarApIp:", "car:"),
        )
        for (sample in bad) {
            assertFailsWith<MalformedMessageException>(sample) { WifiConnectionInfo.parse(sample) }
        }
    }

    @Test
    fun peerMacParserRejectsMalformedAsciiAndNonAscii() {
        assertEquals("0a:1b:2c:3d:4e:5f", WifiLinkMessages.parsePeerMac("0A:1B:2C:3D:4E:5F".toByteArray()))
        assertNull(WifiLinkMessages.parsePeerMac("busy".toByteArray()))
        val bad = listOf("", "busy ", "0a:1b:2c:3d:4e", "0a-1b-2c-3d-4e-5f", "0a:1b:2c:3d:4e:5g", "0a:1b:2c:3d:4e:5f:66", "０a:1b:2c:3d:4e:5f")
        for (text in bad) {
            assertFailsWith<MalformedMessageException>(text) { WifiLinkMessages.parsePeerMac(text.toByteArray(Charsets.UTF_8)) }
        }
        assertFailsWith<MalformedMessageException> { WifiLinkMessages.parsePeerMac(byteArrayOf(0x30, 0xFF.toByte())) }

        val rnd = Lcg(0x4DACL)
        repeat(300) { round ->
            val data = rnd.bytes(rnd.nextInt(32))
            try {
                val mac = WifiLinkMessages.parsePeerMac(data)
                if (mac != null) assertEquals(17, mac.length, "第 $round 轮")
            } catch (e: MalformedMessageException) {
                // 预期拒绝。
            } catch (t: Throwable) {
                fail("第 $round 轮抛出非 MalformedMessageException：${t.javaClass.name}: ${t.message}")
            }
        }
    }
}
