package io.github.gcbond.openhc.platform.media

import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 播放前给 16 位 PCM 乘一个增益，并用软限幅代替直接夹平（纯逻辑，可在电脑上测）。
 *
 * 手机送来的声音偏低时（导航增益、随速增益）需要放大；直接乘完夹到 16 位会把大信号削成方波。
 * 这里在 [DEFAULT_KNEE] 满幅以下原样放大，超过后按一条平滑饱和曲线压住，峰值仍然有界，
 * 但不是硬削波。只作用于传进来的这一路；不改采样率、声道和缓冲。
 * 软限幅曲线参考 HiPlay 的 HiCarPcmGain（GPL-3.0），按 OpenHC 的接口重写。
 */
object PcmGain {
    /** 分贝换成线性倍数；0 dB 正好 1。 */
    fun linear(db: Int): Float = linear(db.toDouble())

    /** 分贝换成线性倍数；无效值按 1 倍（不改声音）。 */
    fun linear(db: Double): Float = if (!db.isFinite() || db == 0.0) 1f else 10.0.pow(db / 20.0).toFloat()

    /**
     * 把 [src] 从 [offset] 起的 [length] 字节按小端 16 位采样乘 [gain]，写进 [dst] 开头。
     * 增益大于 1 时超过 [DEFAULT_KNEE] 满幅的部分走软限幅；增益小于等于 1 时直接缩放。
     * 长度不是偶数时最后一个字节原样复制。要求 [dst] 至少有 [length] 字节。
     */
    @JvmOverloads
    fun apply(
        src: ByteArray,
        offset: Int,
        length: Int,
        gain: Float,
        dst: ByteArray,
        knee: Double = DEFAULT_KNEE,
    ) {
        require(offset >= 0 && length >= 0 && offset <= src.size - length) { "范围非法" }
        require(dst.size >= length) { "目标缓冲太小" }
        if (gain == 1f) {
            System.arraycopy(src, offset, dst, 0, length)
            return
        }
        val usable = length - (length and 1)
        val gainLimited = gain > 1f
        val kneeValue = FULL_SCALE * knee.coerceIn(0.0, 0.99)
        val headroom = FULL_SCALE - kneeValue
        var i = 0
        while (i < usable) {
            val sample = ((src[offset + i + 1].toInt() shl 8) or (src[offset + i].toInt() and 0xFF)).toShort().toInt()
            val amplified = sample * gain.toDouble()
            val magnitude = abs(amplified)
            val limited = if (gainLimited && magnitude > kneeValue) {
                val x = (magnitude - kneeValue) / headroom
                val value = kneeValue + headroom * (x / (1.0 + x))
                if (amplified < 0.0) -value else value
            } else {
                amplified
            }
            val scaled = limited.roundToInt().coerceIn(MIN, MAX)
            dst[i] = (scaled and 0xFF).toByte()
            dst[i + 1] = ((scaled shr 8) and 0xFF).toByte()
            i += 2
        }
        if (usable < length) dst[usable] = src[offset + usable]
    }

    /** 软限幅开始工作的拐点：0.8 满幅（约 -2 dBFS）。 */
    const val DEFAULT_KNEE = 0.80

    const val MIN = -32768
    const val MAX = 32767

    private const val FULL_SCALE = 32767.0
}
