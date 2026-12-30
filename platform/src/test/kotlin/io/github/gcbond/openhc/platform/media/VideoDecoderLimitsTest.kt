package io.github.gcbond.openhc.platform.media

import org.junit.Test
import kotlin.test.assertEquals

class VideoDecoderLimitsTest {

    @Test
    fun inputSizeNeverDropsBelowMinimum() {
        // 0 尺寸与极小尺寸都按下限 MIN_INPUT_SIZE（512 KiB）计算，不返回小于下限的值。
        assertEquals(VideoDecoderLimits.MIN_INPUT_SIZE, VideoDecoderLimits.inputSize(0, 0, 0))
        assertEquals(VideoDecoderLimits.MIN_INPUT_SIZE, VideoDecoderLimits.inputSize(0, 16, 16))
        assertEquals(VideoDecoderLimits.MIN_INPUT_SIZE, VideoDecoderLimits.inputSize(0, 640, 360))
    }

    @Test
    fun inputSizeUsesPixelAreaAboveMinimum() {
        // 2048×1024 = 2,097,152 像素，介于下限 512 KiB 与上限 16 MiB 之间，按像素面积返回。
        assertEquals(2_097_152, VideoDecoderLimits.inputSize(0, 2048, 1024))
        // 1920×1088 = 2,088,960 像素（1080p 编码尺寸），精确按面积计算。
        assertEquals(2_088_960, VideoDecoderLimits.inputSize(0, 1920, 1088))
    }

    @Test
    fun inputSizeKeepsLargerExplicitMaxInput() {
        // 传入的 maxInputSize 比像素面积和下限都大、且未超过上限时保留该值。
        assertEquals(3_000_000, VideoDecoderLimits.inputSize(3_000_000, 640, 360))
    }

    @Test
    fun inputSizeClampsOversizedToMaximum() {
        // 恰好等于上限的 4096×4096 像素仍为 MAX_INPUT_SIZE。
        assertEquals(VideoDecoderLimits.MAX_INPUT_SIZE, VideoDecoderLimits.inputSize(0, 4096, 4096))
        // 16384×16384 = 268,435,456 像素超过上限，限制到 MAX_INPUT_SIZE。
        assertEquals(VideoDecoderLimits.MAX_INPUT_SIZE, VideoDecoderLimits.inputSize(0, 16384, 16384))
        // Int.MAX_VALUE 平方在 Long 乘法下仍超出上限，不能因 Int 溢出变成负数而漏掉限制。
        assertEquals(VideoDecoderLimits.MAX_INPUT_SIZE, VideoDecoderLimits.inputSize(0, Int.MAX_VALUE, Int.MAX_VALUE))
        // 显式 maxInputSize 超过上限时同样限制到 MAX_INPUT_SIZE。
        assertEquals(
            VideoDecoderLimits.MAX_INPUT_SIZE,
            VideoDecoderLimits.inputSize(VideoDecoderLimits.MAX_INPUT_SIZE * 2, 16, 16),
        )
    }
}
