package io.github.gcbond.openhc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** 有线/无线运行参数（RuntimeTuning.kt）：默认值、自定义值、合法边界和构造校验。 */
class RuntimeTuningTest {

    @Test
    fun wiredDefaultsMatchDocumentedRuntimeValues() {
        val config = WiredRuntimeConfig()
        assertEquals("192.168.66.150", config.carIp)
        assertEquals("OpenHC", config.vpnSessionName)
        assertEquals(200L, config.linkDrainMs)
        assertEquals(15_000L, config.stopTimeoutMs)
        assertEquals(5_000L, config.replugAbsentMs)
        assertEquals(500L, config.gatePollMs)
        assertEquals(60_000L, config.watchSliceMs)
    }

    @Test
    fun wiredKeepsCustomValues() {
        val config = WiredRuntimeConfig(
            carIp = "10.0.0.1",
            vpnSessionName = "OpenHC-Test",
            linkDrainMs = 10L,
            stopTimeoutMs = 2_000L,
            replugAbsentMs = 1_000L,
            gatePollMs = 50L,
            watchSliceMs = 5_000L,
        )
        assertEquals("10.0.0.1", config.carIp)
        assertEquals("OpenHC-Test", config.vpnSessionName)
        assertEquals(10L, config.linkDrainMs)
        assertEquals(2_000L, config.stopTimeoutMs)
        assertEquals(1_000L, config.replugAbsentMs)
        assertEquals(50L, config.gatePollMs)
        assertEquals(5_000L, config.watchSliceMs)
    }

    @Test
    fun wiredAcceptsBoundaryValues() {
        val min = WiredRuntimeConfig(
            carIp = "0.0.0.0",
            vpnSessionName = "x",
            linkDrainMs = 0L,
            stopTimeoutMs = 1L,
            replugAbsentMs = 1L,
            gatePollMs = 1L,
            watchSliceMs = 1L,
        )
        assertEquals("0.0.0.0", min.carIp)
        assertEquals(0L, min.linkDrainMs)
        assertEquals(1L, min.stopTimeoutMs)
        assertEquals(1L, min.replugAbsentMs)
        assertEquals(1L, min.gatePollMs)
        assertEquals(1L, min.watchSliceMs)

        val max = WiredRuntimeConfig(carIp = "255.255.255.255")
        assertEquals("255.255.255.255", max.carIp)
    }

    @Test
    fun wiredRejectsInvalidCarIp() {
        val bad = listOf(
            "",
            "192.168.66",
            "192.168.66.150.1",
            "192.168.66.256",
            "192.168.66.-1",
            "192.168.66.x",
            "192.168..1",
            " 192.168.66.150",
        )
        for (ip in bad) {
            val error = assertFailsWith<IllegalArgumentException>("carIp=「$ip」应被拒绝") {
                WiredRuntimeConfig(carIp = ip)
            }
            assertEquals("carIp 必须是合法 IPv4: $ip", error.message)
        }
    }

    @Test
    fun wiredRejectsBlankVpnSessionName() {
        for (name in listOf("", " ", "\t", "   ")) {
            val error = assertFailsWith<IllegalArgumentException> {
                WiredRuntimeConfig(vpnSessionName = name)
            }
            assertEquals("vpnSessionName 不能为空", error.message)
        }
    }

    @Test
    fun wiredRejectsInvalidTimings() {
        val cases = listOf<Pair<String, () -> WiredRuntimeConfig>>(
            "linkDrainMs=-1" to { WiredRuntimeConfig(linkDrainMs = -1L) },
            "stopTimeoutMs=0" to { WiredRuntimeConfig(stopTimeoutMs = 0L) },
            "stopTimeoutMs=-1" to { WiredRuntimeConfig(stopTimeoutMs = -1L) },
            "replugAbsentMs=0" to { WiredRuntimeConfig(replugAbsentMs = 0L) },
            "replugAbsentMs=-1" to { WiredRuntimeConfig(replugAbsentMs = -1L) },
            "gatePollMs=0" to { WiredRuntimeConfig(gatePollMs = 0L) },
            "watchSliceMs=0" to { WiredRuntimeConfig(watchSliceMs = 0L) },
            "watchSliceMs=-1" to { WiredRuntimeConfig(watchSliceMs = -1L) },
        )
        for ((label, create) in cases) {
            val error = assertFailsWith<IllegalArgumentException>(label) { create() }
            assertEquals("运行参数时序必须为正", error.message, label)
        }
    }

    @Test
    fun adbDefaultsMatchDocumentedRuntimeValues() {
        val config = AdbRuntimeConfig()
        assertEquals("127.0.0.1", config.host)
        assertEquals(5555, config.port)
        assertEquals(2_000, config.connectTimeoutMs)
        assertEquals(8_000, config.handshakeTimeoutMs)
        assertEquals(3_000, config.offerWaitMs)
        assertEquals(60_000L, config.approvalTimeoutMs)
        assertEquals(2_000L, config.approvalPollMs)
        assertEquals(20_000, config.commandTimeoutMs)
    }

    @Test
    fun adbKeepsCustomValues() {
        val config = AdbRuntimeConfig(
            host = "127.0.0.2",
            port = 5556,
            connectTimeoutMs = 100,
            handshakeTimeoutMs = 700,
            offerWaitMs = 300,
            approvalTimeoutMs = 5_000L,
            approvalPollMs = 250L,
            commandTimeoutMs = 3_000,
        )
        assertEquals("127.0.0.2", config.host)
        assertEquals(5556, config.port)
        assertEquals(100, config.connectTimeoutMs)
        assertEquals(700, config.handshakeTimeoutMs)
        assertEquals(300, config.offerWaitMs)
        assertEquals(5_000L, config.approvalTimeoutMs)
        assertEquals(250L, config.approvalPollMs)
        assertEquals(3_000, config.commandTimeoutMs)
    }

    @Test
    fun adbAcceptsBoundaryValues() {
        val min = AdbRuntimeConfig(
            port = 1,
            connectTimeoutMs = 1,
            handshakeTimeoutMs = 1,
            offerWaitMs = 1,
            approvalTimeoutMs = 1L,
            approvalPollMs = 1L,
            commandTimeoutMs = 1,
        )
        assertEquals(1, min.port)
        assertEquals(1, min.connectTimeoutMs)
        assertEquals(1, min.handshakeTimeoutMs)
        assertEquals(1, min.offerWaitMs)
        assertEquals(1L, min.approvalTimeoutMs)
        assertEquals(1L, min.approvalPollMs)
        assertEquals(1, min.commandTimeoutMs)

        val max = AdbRuntimeConfig(port = 65535)
        assertEquals(65535, max.port)
    }

    @Test
    fun adbRejectsBlankHost() {
        for (host in listOf("", " ", "\t", "   ")) {
            val error = assertFailsWith<IllegalArgumentException>("host=「$host」应被拒绝") {
                AdbRuntimeConfig(host = host)
            }
            assertEquals("ADB 主机不能为空", error.message)
        }
    }

    @Test
    fun adbRejectsPortOutsideRange() {
        for (port in listOf(0, -1, 65536)) {
            val error = assertFailsWith<IllegalArgumentException>("port=$port 应被拒绝") {
                AdbRuntimeConfig(port = port)
            }
            assertEquals("ADB 端口越界: $port", error.message)
        }
    }

    @Test
    fun adbRejectsNonPositiveTimeouts() {
        val cases = listOf<Pair<String, () -> AdbRuntimeConfig>>(
            "connectTimeoutMs=0" to { AdbRuntimeConfig(connectTimeoutMs = 0) },
            "connectTimeoutMs=-1" to { AdbRuntimeConfig(connectTimeoutMs = -1) },
            "handshakeTimeoutMs=0" to { AdbRuntimeConfig(handshakeTimeoutMs = 0) },
            "handshakeTimeoutMs=-1" to { AdbRuntimeConfig(handshakeTimeoutMs = -1) },
            "offerWaitMs=0" to { AdbRuntimeConfig(offerWaitMs = 0) },
            "approvalTimeoutMs=0" to { AdbRuntimeConfig(approvalTimeoutMs = 0L) },
            "approvalTimeoutMs=-1" to { AdbRuntimeConfig(approvalTimeoutMs = -1L) },
            "approvalPollMs=0" to { AdbRuntimeConfig(approvalPollMs = 0L) },
            "approvalPollMs=-1" to { AdbRuntimeConfig(approvalPollMs = -1L) },
            "commandTimeoutMs=0" to { AdbRuntimeConfig(commandTimeoutMs = 0) },
            "commandTimeoutMs=-1" to { AdbRuntimeConfig(commandTimeoutMs = -1) },
        )
        for ((label, create) in cases) {
            val error = assertFailsWith<IllegalArgumentException>(label) { create() }
            assertEquals("ADB 运行参数超时/轮询间隔必须为正", error.message, label)
        }
    }

    @Test
    fun wirelessDefaultsMatchDocumentedRuntimeValues() {
        val config = WirelessRuntimeConfig()
        assertEquals(60_000L, config.reconnectCooldownMs)
        assertEquals(1_500L, config.surfaceWaitMs)
        assertEquals(1000, config.audioIdBase)
        assertEquals(60_000L, config.watchSliceMs)
    }

    @Test
    fun wirelessKeepsCustomValues() {
        val config = WirelessRuntimeConfig(
            reconnectCooldownMs = 5_000L,
            surfaceWaitMs = 300L,
            audioIdBase = 2_000,
            watchSliceMs = 10_000L,
        )
        assertEquals(5_000L, config.reconnectCooldownMs)
        assertEquals(300L, config.surfaceWaitMs)
        assertEquals(2_000, config.audioIdBase)
        assertEquals(10_000L, config.watchSliceMs)
    }

    @Test
    fun wirelessAcceptsBoundaryValues() {
        val config = WirelessRuntimeConfig(
            reconnectCooldownMs = 0L,
            surfaceWaitMs = 0L,
            audioIdBase = 0,
            watchSliceMs = 1L,
        )
        assertEquals(0L, config.reconnectCooldownMs)
        assertEquals(0L, config.surfaceWaitMs)
        assertEquals(0, config.audioIdBase)
        assertEquals(1L, config.watchSliceMs)
    }

    @Test
    fun wirelessRejectsInvalidTimings() {
        val cases = listOf<Pair<String, () -> WirelessRuntimeConfig>>(
            "reconnectCooldownMs=-1" to { WirelessRuntimeConfig(reconnectCooldownMs = -1L) },
            "surfaceWaitMs=-1" to { WirelessRuntimeConfig(surfaceWaitMs = -1L) },
            "watchSliceMs=0" to { WirelessRuntimeConfig(watchSliceMs = 0L) },
            "watchSliceMs=-1" to { WirelessRuntimeConfig(watchSliceMs = -1L) },
        )
        for ((label, create) in cases) {
            val error = assertFailsWith<IllegalArgumentException>(label) { create() }
            assertEquals("无线运行时序必须为非负/正数", error.message, label)
        }
    }

    @Test
    fun wirelessRejectsNegativeAudioIdBase() {
        val error = assertFailsWith<IllegalArgumentException> {
            WirelessRuntimeConfig(audioIdBase = -1)
        }
        assertEquals("audioIdBase 不能为负: -1", error.message)
    }
}
