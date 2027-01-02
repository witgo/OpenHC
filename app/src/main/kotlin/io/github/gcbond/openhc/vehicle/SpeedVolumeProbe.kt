package io.github.gcbond.openhc.vehicle

import android.content.Context
import android.os.SystemClock
import io.github.gcbond.openhc.platform.log.Log
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/**
 * 设置页“试读一次”：不建立音频会话，也不改增益。读一次车辆总线，同时最多等 [WINDOW_MILLIS] 的定位；
 * 两项结果都如实返回。没有 ADB 授权或定位权限都只是结果说明，不是异常。
 */
internal object SpeedVolumeProbe {
    const val WINDOW_MILLIS = 6_000L

    data class Result(
        val vehicle: BydSpeedReading,
        val locationStarted: Boolean,
        val locationKmh: Double?,
        val locationFailure: String?,
        val millis: Long,
    )

    /** 阻塞调用，放在后台线程。 */
    fun run(context: Context, windowMillis: Long = WINDOW_MILLIS): Result {
        val app = context.applicationContext ?: context
        val startedAt = SystemClock.elapsedRealtime()
        val locationKmh = AtomicReference<Double?>(null)
        val location = LocationSpeed(app) { kmh -> if (kmh != null) locationKmh.set(kmh) }
        val locationStarted = location.start()
        val locationFailure = location.failure
        try {
            val vehicle = BydSpeedAdb.read(app)
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            val remaining = windowMillis - elapsed
            if (remaining > 0) {
                try {
                    Thread.sleep(remaining)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            val result = Result(
                vehicle = vehicle,
                locationStarted = locationStarted,
                locationKmh = locationKmh.get(),
                locationFailure = locationFailure,
                millis = SystemClock.elapsedRealtime() - startedAt,
            )
            Log.i(
                TAG,
                "试读一次：车辆总线 ${result.vehicle.forLog()}；定位 ${locationLog(result)}；用时 ${result.millis}ms",
            )
            return result
        } finally {
            location.close()
        }
    }

    private fun locationLog(result: Result): String = when {
        !result.locationStarted -> "未启动" + (result.locationFailure?.let { "（$it）" } ?: "")
        result.locationKmh != null -> String.format(Locale.ROOT, "%.1f km/h", result.locationKmh)
        else -> "没有读数" + (result.locationFailure?.let { "（$it）" } ?: "")
    }

    private const val TAG = "OpenHC-Speed"
}
