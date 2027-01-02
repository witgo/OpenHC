package io.github.gcbond.openhc.platform.media

import kotlin.math.abs
import kotlin.math.pow

/**
 * 车速对应的音乐增益（分贝）：低于起步速度不增益，中间按线性升，到满档速度后封顶。
 * 值只决定目标增益；真正乘到 PCM 上的是 [PcmGain] 的软限幅。
 * 曲线、平滑和保持逻辑参考 HiPlay 的 HiCarSpeedGain / HiCarSpeedEstimator（GPL-3.0），按 OpenHC 风格重写。
 */
class SpeedGainCurve(
    val startKmh: Double = DEFAULT_START_KMH,
    val fullKmh: Double = DEFAULT_FULL_KMH,
    val maxGainDb: Double = DEFAULT_MAX_GAIN_DB,
) {
    init {
        require(startKmh >= 0.0) { "车速增益起点不能为负" }
        require(fullKmh > startKmh) { "满档速度必须大于起步速度" }
        require(maxGainDb in 0.0..MAX_ALLOWED_DB) { "车速增益上限超出范围" }
    }

    /** 无效速度按停车处理。 */
    fun gainDb(kmh: Double): Double {
        if (!kmh.isFinite() || kmh <= startKmh) return 0.0
        if (kmh >= fullKmh) return maxGainDb
        return maxGainDb * (kmh - startKmh) / (fullKmh - startKmh)
    }

    fun linear(kmh: Double): Double = 10.0.pow(gainDb(kmh) / 20.0)

    companion object {
        const val DEFAULT_START_KMH = 30.0
        const val DEFAULT_FULL_KMH = 100.0
        const val DEFAULT_MAX_GAIN_DB = 10.0
        const val MAX_ALLOWED_DB = 18.0
    }
}

/** 把实际应用的增益慢慢推向目标：速度读数跳变时不要突然变响或变轻。 */
class SpeedGainSmoother(
    private val maxDbPerSecond: Double = DEFAULT_DB_PER_SECOND,
) {
    private var currentDb = 0.0
    private var initialized = false

    val valueDb: Double get() = currentDb

    /** 第一次调用直接到位；之后每秒最多移动 [maxDbPerSecond]，按 elapsedMillis 计算。 */
    fun next(targetDb: Double, elapsedMillis: Long): Double {
        val target = if (targetDb.isFinite()) targetDb else 0.0
        if (!initialized) {
            initialized = true
            currentDb = target
            return currentDb
        }
        if (elapsedMillis <= 0) return currentDb
        val step = maxDbPerSecond * (elapsedMillis / 1000.0)
        val delta = target - currentDb
        currentDb = when {
            abs(delta) <= step -> target
            delta > 0 -> currentDb + step
            else -> currentDb - step
        }
        return currentDb
    }

    fun reset() {
        currentDb = 0.0
        initialized = false
    }

    companion object {
        const val DEFAULT_DB_PER_SECOND = 1.5
    }
}

/**
 * 速度信号中断时怎么办：先停在最后速度，再按固定速度下降，不能把“没读到”当成停车。
 * 隧道里保持 [DEFAULT_HOLD_AFTER_STALE_MILLIS] 左右，之后每秒降 [DEFAULT_DECAY_KMH_PER_SECOND]，
 * 回到 0 后不再降。调用方传单调时钟毫秒。
 */
class SpeedEstimator(
    private val staleAfterMillis: Long = DEFAULT_STALE_AFTER_MILLIS,
    private val holdAfterStaleMillis: Long = DEFAULT_HOLD_AFTER_STALE_MILLIS,
    private val decayKmhPerSecond: Double = DEFAULT_DECAY_KMH_PER_SECOND,
    private val maxKmh: Double = DEFAULT_MAX_KMH,
) {
    private var lastKmh = 0.0
    private var lastFixAtMillis = 0L
    private var haveFix = false

    /** 最近一次有效读数仍在 [staleAfterMillis] 内。 */
    fun isFresh(nowMillis: Long): Boolean = haveFix && nowMillis - lastFixAtMillis <= staleAfterMillis

    /** 已经过期，但还在保持窗口里。 */
    fun isHeld(nowMillis: Long): Boolean {
        if (!haveFix) return false
        val age = nowMillis - lastFixAtMillis
        return age > staleAfterMillis && age <= staleAfterMillis + holdAfterStaleMillis
    }

    /** [kmh] 为 null 是“没有新消息”，保留旧读数，不等于停车。 */
    fun onFix(kmh: Double?, atMillis: Long) {
        if (kmh == null || !kmh.isFinite()) return
        lastKmh = kmh.coerceIn(0.0, maxKmh)
        lastFixAtMillis = atMillis
        haveFix = true
    }

    fun speedKmh(nowMillis: Long): Double {
        if (!haveFix) return 0.0
        val age = (nowMillis - lastFixAtMillis).coerceAtLeast(0L)
        val trustedUntil = staleAfterMillis + holdAfterStaleMillis
        if (age <= trustedUntil) return lastKmh
        val decayed = lastKmh - decayKmhPerSecond * ((age - trustedUntil) / 1000.0)
        return decayed.coerceIn(0.0, maxKmh)
    }

    fun reset() {
        lastKmh = 0.0
        lastFixAtMillis = 0L
        haveFix = false
    }

    companion object {
        const val DEFAULT_STALE_AFTER_MILLIS = 8_000L
        const val DEFAULT_HOLD_AFTER_STALE_MILLIS = 45_000L
        const val DEFAULT_DECAY_KMH_PER_SECOND = 4.0
        const val DEFAULT_MAX_KMH = 300.0
    }
}
