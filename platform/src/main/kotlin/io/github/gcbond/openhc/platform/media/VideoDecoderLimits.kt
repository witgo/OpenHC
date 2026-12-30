package io.github.gcbond.openhc.platform.media

/** 视频解码输入缓冲的尺寸计算（纯逻辑，可单测）：按整帧像素估算但限制在固定上限内，避免异常 SPS 造成超大缓冲。 */
internal object VideoDecoderLimits {
    const val MIN_INPUT_SIZE = 512 * 1024
    const val MAX_INPUT_SIZE = 16 * 1024 * 1024

    fun inputSize(maxInputSize: Int, codedWidth: Int, codedHeight: Int): Int {
        val pixels = codedWidth.toLong() * codedHeight.toLong()
        return maxOf(maxInputSize.toLong(), pixels, MIN_INPUT_SIZE.toLong())
            .coerceAtMost(MAX_INPUT_SIZE.toLong())
            .toInt()
    }
}
