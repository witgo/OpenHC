package io.github.gcbond.openhc.platform.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 麦克风自检的判定：每个音源都测，但“会话会不会出声”只看第一个能构造并开始录音的音源。 */
class MicSelfTestTest {
    private val aacOk = MicSelfTest.AacCheck(true, "产出 2 帧")

    @Test
    fun withoutPermissionItDoesNotOpenAnything() {
        val source = FakeSource(3)
        val report = MicSelfTest(source, { aacOk }).diagnose(permitted = false, millisPerSource = 20)
        assertFalse(report.permitted)
        assertFalse(report.ok)
        assertEquals(0, source.opened)
        assertTrue(report.results.isEmpty())
    }

    @Test
    fun aHealthyFirstSourceIsTheSessionSource() {
        val report = MicSelfTest(FakeSource(3), { aacOk }).diagnose(permitted = true, millisPerSource = 80)
        assertTrue(report.ok)
        assertEquals(3, report.results.size)
        assertEquals(MicCapture.SOURCES.map { it.second }, report.results.map { it.source })
        assertEquals("VOICE_COMMUNICATION", report.sessionSource?.source)
        assertEquals(MicSelfTest.Verdict.OK, report.sessionSource?.verdict)
        assertTrue(report.results.all { it.opened && it.verdict == MicSelfTest.Verdict.OK })
    }

    @Test
    fun everySourceSilentIsReported() {
        val report = MicSelfTest(FakeSource(3, silent = true), { aacOk }).diagnose(permitted = true, millisPerSource = 80)
        assertFalse(report.ok)
        assertEquals(3, report.results.size)
        assertTrue(report.results.all { it.verdict == MicSelfTest.Verdict.SILENT && it.peak == 0 })
        assertEquals(MicSelfTest.Verdict.SILENT, report.sessionSource?.verdict)
    }

    @Test
    fun aSlowRecorderIsNotHealthy() {
        val report = MicSelfTest(FakeSource(3, fraction = 4), { aacOk }).diagnose(permitted = true, millisPerSource = 120)
        assertFalse(report.ok)
        assertTrue(report.results.all { it.verdict == MicSelfTest.Verdict.SLOW })
        assertTrue(report.results.all { it.realtimePercent in 1..70 })
    }

    @Test
    fun aSilentFirstSourceIsNotHiddenByALaterHealthyOne() {
        // 真实会话选第一个能开始录音的音源，不管它是否静音；自检不能因为后面的正常就报“正常”。
        val report = MicSelfTest(
            FakeSource(3, silentAt = setOf(0)),
            { aacOk },
        ).diagnose(permitted = true, millisPerSource = 80)
        assertFalse(report.ok)
        assertEquals("VOICE_COMMUNICATION", report.sessionSource?.source)
        assertEquals(MicSelfTest.Verdict.SILENT, report.sessionSource?.verdict)
        assertEquals(MicSelfTest.Verdict.OK, report.results[1].verdict)
        assertEquals(MicSelfTest.Verdict.OK, report.results[2].verdict)
    }

    @Test
    fun aSourceThatCannotOpenIsRecordedAndTheNextOneIsTried() {
        val report = MicSelfTest(FakeSource(3, unavailableAt = setOf(0)), { aacOk }).diagnose(
            permitted = true,
            millisPerSource = 80,
        )
        assertEquals(MicSelfTest.Verdict.OPEN_FAILED, report.results[0].verdict)
        assertFalse(report.results[0].opened)
        assertEquals("VOICE_RECOGNITION", report.sessionSource?.source)
        assertTrue(report.ok)
    }

    @Test
    fun aSourceThatOpensButFailsToStartFallsThroughToTheNextSource() {
        val report = MicSelfTest(FakeSource(3, startFailAt = setOf(0)), { aacOk }).diagnose(
            permitted = true,
            millisPerSource = 80,
        )
        assertTrue(report.ok, "VOICE_COMMUNICATION 启动失败后应继续用 VOICE_RECOGNITION")
        assertEquals("VOICE_RECOGNITION", report.sessionSource?.source)
        assertEquals(MicSelfTest.Verdict.OK, report.sessionSource?.verdict)
        assertEquals(MicSelfTest.Verdict.OPEN_FAILED, report.results[0].verdict)
        assertTrue(report.results[0].opened)
    }

    @Test
    fun aSourceThatFailsAtThePreferredRateFallsThroughToAnotherRateFirst() {
        val report = MicSelfTest(
            FakeSource(1, startFailAtRates = setOf(0 to 16_000)),
            { aacOk },
        ).diagnose(permitted = true, millisPerSource = 80)
        assertTrue(report.ok)
        assertEquals("VOICE_COMMUNICATION", report.sessionSource?.source)
        assertEquals(48_000, report.sessionSource?.sampleRate, "16kHz 启动失败后先试同一个音源的 48kHz")
        assertEquals(MicSelfTest.Verdict.OK, report.results[0].verdict)
        assertTrue(report.results[0].opened)
    }

    @Test
    fun noSourceAtAllIsReportedWithoutFailing() {
        val report = MicSelfTest(FakeSource(0), { aacOk }).diagnose(permitted = true, millisPerSource = 20)
        assertFalse(report.ok)
        assertTrue(report.results.all { it.verdict == MicSelfTest.Verdict.OPEN_FAILED })
        assertEquals(null, report.sessionSource)
    }

    @Test
    fun aacCheckFailureIsOnlyPartOfTheReport() {
        val report = MicSelfTest(FakeSource(3), { throw IllegalStateException("no encoder") }).diagnose(
            permitted = true,
            millisPerSource = 80,
        )
        assertTrue(report.ok, "麦克风本身正常仍应算正常")
        assertFalse(report.aac.available)
        assertTrue(report.aac.detail.contains("IllegalStateException"))
    }

    @Test
    fun permissionAndAacCheckAreCarriedIntoTheReport() {
        val report = MicSelfTest(FakeSource(3), { aacOk }).diagnose(permitted = true, millisPerSource = 80)
        assertNotNull(report.sessionSource)
        assertTrue(report.aac.available)
        assertTrue(report.aac.detail.contains("2 帧"))
    }

    /** 每个音源一个假录音器；fraction=4 表示每 20ms 只交四分之一的实时数据。 */
    private class FakeSource(
        private val sources: Int,
        private val silent: Boolean = false,
        private val fraction: Int = 1,
        private val silentAt: Set<Int> = emptySet(),
        private val unavailableAt: Set<Int> = emptySet(),
        private val startFailAt: Set<Int> = emptySet(),
        private val startFailAtRates: Set<Pair<Int, Int>> = emptySet(),
    ) : MicSelfTest.Source {
        var opened = 0

        override fun open(attempt: Int, rate: Int): MicSelfTest.Recorder? {
            if (attempt >= sources || attempt in unavailableAt) return null
            opened++
            val sourceName = MicCapture.SOURCES.getOrNull(attempt)?.second ?: "SOURCE_$attempt"
            val isSilent = silent || attempt in silentAt
            return object : MicSelfTest.Recorder {
                override val source: String = sourceName
                override val sampleRate: Int = rate
                override fun start(): Boolean = attempt !in startFailAt && (attempt to rate) !in startFailAtRates

                override fun read(into: ByteArray, length: Int): Int {
                    val usable = (length / fraction) - (length / fraction) % 2
                    java.util.Arrays.fill(into, 0, usable, 0)
                    if (!isSilent && usable >= 2) {
                        into[0] = 0x40
                        into[1] = 0x1F
                    }
                    Thread.sleep(20)
                    return usable
                }

                override fun release() = Unit
            }
        }
    }
}
