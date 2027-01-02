package io.github.gcbond.openhc.platform.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** 麦克风相关类里不依赖安卓运行时的纯逻辑：格式校验与说明、下游出错事件说明、编码器构造参数校验。 */
class MicMediaLogicTest {

    @Test
    fun `麦克风音源顺序先通话再识别最后普通麦克风`() {
        assertEquals(
            listOf("VOICE_COMMUNICATION", "VOICE_RECOGNITION", "MIC"),
            MicCapture.SOURCES.map { it.second },
        )
    }

    @Test
    fun `麦克风格式的块大小与校验`() {
        val mono16k = MicCapture.Format(16_000, 1)
        assertEquals("16000Hz/1声道/16位", mono16k.toString())
        assertEquals(320, mono16k.chunkFrames)
        assertEquals(640, mono16k.chunkBytes)
        val stereo48k = MicCapture.Format(48_000, 2)
        assertEquals(960, stereo48k.chunkFrames)
        assertEquals(3840, stereo48k.chunkBytes)

        assertFailsWith<IllegalArgumentException> { MicCapture.Format(7_000, 1) }
        assertFailsWith<IllegalArgumentException> { MicCapture.Format(16_000, 3) }
    }

    @Test
    fun `麦克风开好事件的说明按实际输出声道数`() {
        val mono = MicCapture.Event.Opened("MIC", 48_000, 3840, true, null)
        assertEquals(1, mono.outputChannels, "默认输出单声道")
        assertEquals(
            "麦克风开好：音源 MIC，采 48000Hz，输出 1 声道，缓冲 3840 字节，回声消除 已开，降噪 系统没有",
            mono.toString(),
        )
        val stereo = MicCapture.Event.Opened("VOICE_COMMUNICATION", 16_000, 1280, false, false, 2)
        assertEquals(2, stereo.outputChannels)
        assertEquals(
            "麦克风开好：音源 VOICE_COMMUNICATION，采 16000Hz，输出 2 声道，缓冲 1280 字节，回声消除 没开成，降噪 没开成",
            stereo.toString(),
        )
    }

    @Test
    fun `麦克风下游出错事件的说明带出细节`() {
        assertEquals(
            "麦克风下游处理出错：IllegalStateException：boom",
            MicCapture.Event.SinkFailed("IllegalStateException：boom").toString(),
        )
    }

    @Test
    fun `AAC 编码器在触碰安卓编码器前校验采样率和声道`() {
        val sink = MicAacEncoder.FrameSink { }
        assertFailsWith<IllegalArgumentException> { MicAacEncoder(12_345, 1, sink) }
        assertFailsWith<IllegalArgumentException> { MicAacEncoder(48_000, 3, sink) }
    }
}
