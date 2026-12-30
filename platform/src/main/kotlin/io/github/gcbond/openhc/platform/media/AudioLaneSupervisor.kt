package io.github.gcbond.openhc.platform.media

/**
 * 一路声音的播放器失败后的重建决策：第一次立即重建，之后按指数退避，最多 [MAX_REBUILDS] 次；
 * 重建后安稳出声超过 [RESET_AFTER_MILLIS] 才重新给满重试次数。
 *
 * 纯逻辑，不依赖安卓；[AudioOutput] 在播放器 fatal 失败时调用它安排重建。
 */
class AudioLaneSupervisor(
    private val maxRebuilds: Int = MAX_REBUILDS,
    private val baseDelayMillis: Long = BASE_DELAY_MILLIS,
    private val maxDelayMillis: Long = MAX_DELAY_MILLIS,
    private val resetAfterMillis: Long = RESET_AFTER_MILLIS,
) {
    /** 已安排的重建次数（重建后出声没有稳定超过静默期时不清零）。 */
    var attempts = 0
        private set
    private var lastFatalAt = Long.MIN_VALUE

    /**
     * 收到一次 fatal 失败：可以重建时返回要等多少毫秒（第一次 0，之后指数退避），
     * 达到上限返回 null（放弃重建）。
     */
    @Synchronized
    fun onFatal(nowMillis: Long): Long? {
        if (attempts >= maxRebuilds) return null
        val delay = backoff(attempts)
        attempts++
        lastFatalAt = nowMillis
        return delay
    }

    /** 播放器开始/恢复出声：距离上次失败超过静默期才清零重试次数。 */
    @Synchronized
    fun onSound(nowMillis: Long) {
        if (attempts > 0 && nowMillis - lastFatalAt >= resetAfterMillis) {
            attempts = 0
            lastFatalAt = Long.MIN_VALUE
        }
    }

    private fun backoff(failed: Int): Long {
        if (failed == 0) return 0L
        var delay = baseDelayMillis
        repeat((failed - 1).coerceAtMost(20)) { delay = minOf(maxDelayMillis, delay * 2) }
        return delay
    }

    companion object {
        const val MAX_REBUILDS = 3
        const val BASE_DELAY_MILLIS = 500L
        const val MAX_DELAY_MILLIS = 8_000L
        const val RESET_AFTER_MILLIS = 30_000L
    }
}
