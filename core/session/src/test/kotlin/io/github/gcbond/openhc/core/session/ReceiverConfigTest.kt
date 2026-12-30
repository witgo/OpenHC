package io.github.gcbond.openhc.core.session

import io.github.gcbond.openhc.core.auth.InMemoryTrustStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ReceiverConfigTest {

    private fun config(
        audioPortMin: Int = 20_000,
        audioPortMax: Int = 29_998,
        audioPortAttempts: Int = 8,
        virmodemPortMin: Int = 30_000,
        virmodemPortMax: Int = 39_998,
    ) = ReceiverConfig(
        identity = Synthetic.IDENTITY,
        bluetoothAddress = Synthetic.BLUETOOTH,
        localIp = Synthetic.LOCAL_IP,
        controlPort = Synthetic.PORT,
        display = DisplaySettings(1280, 720, 30, 160, 1.0),
        authEnvelopeVersion = Synthetic.ENVELOPE_VERSION,
        trustStore = InMemoryTrustStore(),
        audioPortMin = audioPortMin,
        audioPortMax = audioPortMax,
        audioPortAttempts = audioPortAttempts,
        virmodemPortMin = virmodemPortMin,
        virmodemPortMax = virmodemPortMax,
    )

    @Test
    fun defaultsAreValidAndHaveExpectedRanges() {
        val cfg = config()
        assertEquals(20_000, cfg.audioPortMin)
        assertEquals(29_998, cfg.audioPortMax)
        assertEquals(8, cfg.audioPortAttempts)
        assertEquals(30_000, cfg.virmodemPortMin)
        assertEquals(39_998, cfg.virmodemPortMax)
    }

    @Test
    fun customNonOverlappingRangesAreAccepted() {
        val cfg = config(
            audioPortMin = 40_000,
            audioPortMax = 40_010,
            audioPortAttempts = 3,
            virmodemPortMin = 50_000,
            virmodemPortMax = 50_006,
        )
        assertEquals(40_000, cfg.audioPortMin)
        assertEquals(40_010, cfg.audioPortMax)
        assertEquals(3, cfg.audioPortAttempts)
        assertEquals(50_000, cfg.virmodemPortMin)
        assertEquals(50_006, cfg.virmodemPortMax)

        val lowerBoundary = config(
            audioPortMin = 1024,
            audioPortMax = 1028,
            audioPortAttempts = 1,
            virmodemPortMin = 1032,
            virmodemPortMax = 1036,
        )
        assertEquals(1024, lowerBoundary.audioPortMin)
        assertEquals(1036, lowerBoundary.virmodemPortMax)
    }

    @Test
    fun invalidPortRangesAttemptsAndOverlapAreRejected() {
        fun rejects(message: String, block: () -> Unit) {
            val error = assertFailsWith<IllegalArgumentException> { block() }
            assertEquals(message, error.message)
        }
        rejects("媒体音频端口范围非法: 1023..59998") {
            config(audioPortMin = 1023, audioPortMax = 59_998)
        }
        rejects("媒体音频端口范围非法: 20000..65535") {
            config(audioPortMin = 20_000, audioPortMax = 65535)
        }
        rejects("媒体音频端口范围非法: 59998..20000") {
            config(audioPortMin = 59_998, audioPortMax = 20_000)
        }
        rejects("audioPortAttempts 必须为正: 0") { config(audioPortAttempts = 0) }
        rejects("audioPortAttempts 必须为正: -1") { config(audioPortAttempts = -1) }
        rejects("虚拟 Modem 端口范围非法: 1023..39998") {
            config(virmodemPortMin = 1023, virmodemPortMax = 39_998)
        }
        rejects("虚拟 Modem 端口范围非法: 30000..65535") {
            config(virmodemPortMin = 30_000, virmodemPortMax = 65_535)
        }
        rejects("虚拟 Modem 端口范围非法: 30000..30003") {
            config(virmodemPortMin = 30_000, virmodemPortMax = 30_003)
        }
        rejects("媒体音频与虚拟 Modem 端口范围不能重叠") {
            config(audioPortMin = 20_000, audioPortMax = 30_000, virmodemPortMin = 30_000, virmodemPortMax = 30_004)
        }
    }
}
