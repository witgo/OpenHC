package io.github.gcbond.openhc.vehicle

import android.content.Context
import android.os.SystemClock
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.media.SpeedEstimator
import io.github.gcbond.openhc.platform.media.SpeedGainCurve
import io.github.gcbond.openhc.platform.media.SpeedGainSmoother
import io.github.gcbond.openhc.settings.SpeedVolumeSettings
import io.github.gcbond.openhc.settings.SpeedVolumeSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** 随速音量状态里“当前真正在用的来源”，不是设置里选的偏好。 */
enum class SpeedActiveSource { OFF, VEHICLE, LOCATION, HELD, NONE }

/** 设置页看到的当前状态；每个 tick 由监控发布。 */
data class SpeedVolumeStatus(
    val running: Boolean = false,
    val source: SpeedActiveSource = SpeedActiveSource.OFF,
    val speedKmh: Double = 0.0,
    val gainDb: Double = 0.0,
    val vehicle: BydSpeedReading? = null,
    val locationAvailable: Boolean = false,
    val locationError: String? = null,
)

/** 进程内最近一次随速监控状态；设置页和会话里的监控通过它解耦。 */
object SpeedVolumeRuntime {
    private val mutable = MutableStateFlow(SpeedVolumeStatus())
    val status: StateFlow<SpeedVolumeStatus> = mutable.asStateFlow()

    fun publish(status: SpeedVolumeStatus) {
        mutable.value = status
    }
}

/**
 * 一次声音会话里的随速增益监控：车辆总线（ADB）优先，定位兜底；每秒一个 tick，输出平滑后的 dB。
 *
 * 关掉总开关时 [start] 什么都不做。没有 ADB 授权 / adbd 没开 / 读数无效都只记到状态里，不抛异常；
 * 定位没权限或没有 provider 也同样按“没有来源”处理。关闭时停掉所有线程/订阅并把增益归零。
 */
internal class SpeedVolumeMonitor(
    context: Context,
    private val settings: SpeedVolumeSettings,
    private val onGainDb: (Double) -> Unit,
    private val onStatus: (SpeedVolumeStatus) -> Unit = {},
    private val log: (String) -> Unit = { Log.i(TAG, it) },
    private val readVehicle: (Context) -> BydSpeedReading = { BydSpeedAdb.read(it) },
) {
    private val app: Context = context.applicationContext ?: context
    private val curve = settings.curve()
    private val estimator = SpeedEstimator()
    private val smoother = SpeedGainSmoother()
    private val ticker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "OpenHC-SpeedGain").apply {
            isDaemon = true
            uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { t, e ->
                Log.e(TAG, "后台线程 ${t.name} 意外退出", e)
            }
        }
    }

    @Volatile
    private var started = false

    @Volatile
    private var running = false

    @Volatile
    private var vehicle: BydSpeedReading? = null

    @Volatile
    private var vehicleAtMillis = 0L

    @Volatile
    private var locationKmh: Double? = null

    @Volatile
    private var locationAtMillis = 0L

    private var location: LocationSpeed? = null
    private var locationError: String? = null

    @Volatile
    private var lastTickAt = 0L
    private var lastLoggedSource: SpeedActiveSource? = null
    private var lastLoggedGain = Double.NaN
    private var lastLoggedAt = 0L

    /** 开始监控；总开关关着时立即返回，不碰 ADB 和定位。 */
    fun start() {
        if (started) return
        started = true
        if (!settings.enabled) {
            onGainDb(0.0)
            onStatus(SpeedVolumeStatus())
            return
        }
        running = true
        if (settings.source != SpeedVolumeSource.LOCATION) startVehicle()
        if (settings.source != SpeedVolumeSource.VEHICLE) startLocation()
        onGainDb(0.0)
        onStatus(SpeedVolumeStatus(running = true, source = SpeedActiveSource.NONE))
        try {
            ticker.scheduleWithFixedDelay({ tick() }, 0L, TICK_MILLIS, TimeUnit.MILLISECONDS)
        } catch (e: RuntimeException) {
            Log.w(TAG, "启动随速音量定时器失败：${e.javaClass.simpleName}")
        }
        log(
            "开始随速音量：%.0f km/h → 0 dB，%.0f km/h → +%.1f dB，来源偏好 ${settings.source.name.lowercase()}".format(
                curve.startKmh, curve.fullKmh, curve.maxGainDb,
            ),
        )
    }

    private fun startVehicle() {
        val thread = Thread({
            var nextTryAt = 0L
            var lastStatus: BydSpeedStatus? = null
            while (running) {
                val now = SystemClock.elapsedRealtime()
                if (now >= nextTryAt) {
                    val reading = try {
                        readVehicle(app)
                    } catch (e: RuntimeException) {
                        BydSpeedReading(BydSpeedStatus.FAILED, detail = e.javaClass.simpleName)
                    }
                    vehicle = reading
                    vehicleAtMillis = SystemClock.elapsedRealtime()
                    if (reading.status != lastStatus) {
                        lastStatus = reading.status
                        log(
                            "车辆总线状态：${reading.status}" +
                                (reading.kmh?.let { "，${"%.1f".format(java.util.Locale.ROOT, it)} km/h" } ?: "") +
                                (reading.detail?.let { "（$it）" } ?: ""),
                        )
                    }
                    nextTryAt = SystemClock.elapsedRealtime() + when (reading.status) {
                        BydSpeedStatus.READY -> if (reading.kmh == null) 2_000L else 1_000L
                        BydSpeedStatus.FAILED -> 3_000L
                        else -> 5_000L
                    }
                }
                try {
                    Thread.sleep(ADB_POLL_SLEEP_MILLIS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@Thread
                }
            }
        }, "OpenHC-SpeedAdb").apply { isDaemon = true }
        thread.start()
    }

    private fun startLocation() {
        val speed = LocationSpeed(app) { kmh ->
            if (kmh != null) {
                locationKmh = kmh
                locationAtMillis = SystemClock.elapsedRealtime()
            }
        }
        if (speed.start()) {
            location = speed
            locationError = null
        } else {
            locationError = speed.failure
            speed.close()
            log("定位不可用：${locationError ?: "未知原因"}，不影响车辆总线")
        }
    }

    private fun tick() {
        if (!running) return
        try {
            val now = SystemClock.elapsedRealtime()
            val elapsed = if (lastTickAt == 0L) 0L else now - lastTickAt
            lastTickAt = now
            val vehicleKmh = vehicle?.kmh
            val vehicleFresh = settings.source != SpeedVolumeSource.LOCATION &&
                vehicleKmh != null && now - vehicleAtMillis <= VEHICLE_FRESH_MILLIS
            val locationFresh = settings.source != SpeedVolumeSource.VEHICLE &&
                locationKmh != null && now - locationAtMillis <= LOCATION_FRESH_MILLIS
            val kmh = when {
                vehicleFresh -> vehicleKmh
                locationFresh -> locationKmh
                else -> null
            }
            if (kmh != null) estimator.onFix(kmh, now)
            val speed = estimator.speedKmh(now)
            val gain = smoother.next(curve.gainDb(speed), elapsed)
            val source = when {
                vehicleFresh -> SpeedActiveSource.VEHICLE
                locationFresh -> SpeedActiveSource.LOCATION
                // 没有新读数但估计器仍在用最后速度（包括刚断线的几秒和 45 秒保持期）时，
                // 状态要说「保持」而不是「没有来源」，否则界面会在增益还在生效时说没读到。
                speed > 0.0 && kmh == null -> SpeedActiveSource.HELD
                else -> SpeedActiveSource.NONE
            }
            val status = SpeedVolumeStatus(
                running = true,
                source = source,
                speedKmh = speed,
                gainDb = gain,
                vehicle = vehicle,
                locationAvailable = location?.isRunning == true,
                locationError = locationError,
            )
            onGainDb(gain)
            onStatus(status)
            if (source != lastLoggedSource || lastLoggedGain.isNaN() || kotlin.math.abs(gain - lastLoggedGain) >= 1.0) {
                if (now - lastLoggedAt >= 2_000) {
                    lastLoggedSource = source
                    lastLoggedGain = gain
                    lastLoggedAt = now
                    log(
                        "当前 %.0f km/h，来源 %s，增益 %+.1f dB".format(
                            speed, source.name.lowercase(), gain,
                        ),
                    )
                }
            }
        } catch (e: RuntimeException) {
            // 一次 tick 出错不能把周期任务停掉，也不能影响播放。
            Log.w(TAG, "随速音量计算出错：${e.javaClass.simpleName}：${e.message}")
        }
    }

    /** 停止监控：不再读 ADB、取消定位、增益归零。可重复调用。 */
    fun close() {
        if (!started) return
        started = false
        running = false
        ticker.shutdownNow()
        location?.close()
        location = null
        estimator.reset()
        smoother.reset()
        vehicle = null
        locationKmh = null
        onGainDb(0.0)
        onStatus(SpeedVolumeStatus())
    }

    private companion object {
        const val TAG = "OpenHC-Speed"
        const val TICK_MILLIS = 1_000L
        const val ADB_POLL_SLEEP_MILLIS = 200L
        const val VEHICLE_FRESH_MILLIS = 4_000L
        const val LOCATION_FRESH_MILLIS = 6_000L
    }
}
