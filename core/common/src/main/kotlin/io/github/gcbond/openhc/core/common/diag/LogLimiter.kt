package io.github.gcbond.openhc.core.common.diag

/**
 * 高频诊断日志限频：同一 [key] 两次放行至少间隔 [intervalMillis]，避免对端重复请求把日志刷满。
 *
 * 放行时返回上次放行以来被抑制的条数（首次为 0），调用方可在消息里说明省略了多少条；
 * 仍被抑制时返回 null。状态按 key 有界保存，长会话里动态 key 不会无限增长。
 * 线程安全；默认用单调时钟，测试可传入自己的时钟。
 */
class LogLimiter(
    private val intervalMillis: Long,
    private val maxKeys: Int = 64,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    init {
        require(intervalMillis >= 0) { "intervalMillis 不能为负: $intervalMillis" }
        require(maxKeys > 0) { "maxKeys 必须为正: $maxKeys" }
    }

    private class Bucket(var nextAt: Long, var suppressed: Int)

    private val buckets = object : LinkedHashMap<String, Bucket>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bucket>?): Boolean = size > maxKeys
    }

    /** 允许输出时返回上次以来被抑制的条数；仍在限频窗口内时返回 null。 */
    @Synchronized
    fun allow(key: String): Int? {
        val now = clock()
        val bucket = buckets[key]
        if (bucket == null) {
            buckets[key] = Bucket(now + intervalMillis, 0)
            return 0
        }
        if (now < bucket.nextAt) {
            if (bucket.suppressed < Int.MAX_VALUE) bucket.suppressed++
            return null
        }
        val suppressed = bucket.suppressed
        bucket.suppressed = 0
        bucket.nextAt = now + intervalMillis
        return suppressed
    }

    /** 清空限频状态（会话结束或测试隔离时调用）。 */
    @Synchronized
    fun clear() {
        buckets.clear()
    }
}
