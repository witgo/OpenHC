package io.github.gcbond.openhc.vehicle

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 用定位推算车速，作为没有 ADB / 车辆总线读不到时的兜底。只订阅能给出真实位置的 provider。
 *
 * 定位 fix 经常没有 speed 字段（网络定位尤其如此），这时用前后两次位置算距离/时间；低于走路速度算 0。
 * 没有权限、没有 provider、收不到 fix 都只是“暂时没有速度”，不会抛给界面。
 */
internal class LocationSpeed(
    context: Context,
    private val onFix: (Double?) -> Unit,
) : AutoCloseable {
    private val app: Context = context.applicationContext ?: context
    private val manager: LocationManager? = app.getSystemService(LocationManager::class.java)
    private val providers: List<String> = manager?.let { m ->
        buildList {
            add(LocationManager.GPS_PROVIDER)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
        }.filter { it in m.allProviders }
    }.orEmpty()

    private var lastLocation: Location? = null
    private var started = false

    /** 没能启动时的原因，给状态/试读显示；启动成功为 null。 */
    var failure: String? = null
        private set

    val isRunning: Boolean get() = started

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            onFix(kmhOf(location))
            lastLocation = location
        }

        override fun onProviderEnabled(provider: String) = Unit

        override fun onProviderDisabled(provider: String) = Unit

        @Deprecated("Old head units still call it")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    }

    /** 启动定位；返回是否有至少一个 provider 接受。参数回调在主线程。 */
    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (started) return true
        failure = null
        val m = manager
        if (m == null) {
            failure = "系统没有定位服务"
            return false
        }
        if (!permitted()) {
            failure = "定位权限未授予"
            return false
        }
        var subscribed = 0
        for (provider in providers) {
            try {
                m.requestLocationUpdates(
                    provider,
                    UPDATE_MILLIS,
                    MIN_DISTANCE_METERS,
                    listener,
                    Looper.getMainLooper(),
                )
                subscribed++
            } catch (e: SecurityException) {
                // 权限可能在检查后被撤销；换下一个 provider 也没用，下面统一算没启动。
            } catch (e: RuntimeException) {
                // 某个 provider 列着但设备上没有/不能用。
            }
        }
        started = subscribed > 0
        if (!started) failure = "系统没有可用的定位来源"
        return started
    }

    fun stop() {
        if (!started) return
        started = false
        lastLocation = null
        try {
            manager?.removeUpdates(listener)
        } catch (e: RuntimeException) {
            // 服务已经没了。
        }
    }

    override fun close() = stop()

    private fun permitted(): Boolean =
        ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun kmhOf(location: Location): Double? {
        if (location.hasSpeed() && location.speed.isFinite() && location.speed >= 0f) {
            return (location.speed * 3.6).toDouble().takeIf { it <= MAX_KMH }
        }
        val previous = lastLocation ?: return null
        val seconds = (location.elapsedRealtimeNanos - previous.elapsedRealtimeNanos) / 1_000_000_000.0
        if (seconds <= 0.4) return null
        val kmh = distanceMeters(previous, location) / seconds * 3.6
        return if (kmh < MIN_DERIVED_KMH) 0.0 else kmh.takeIf { it <= MAX_KMH }
    }

    private fun distanceMeters(a: Location, b: Location): Double {
        val lat1 = Math.toRadians(a.latitude)
        val lat2 = Math.toRadians(b.latitude)
        val dLat = lat2 - lat1
        val dLon = Math.toRadians(b.longitude - a.longitude)
        val h = sin(dLat / 2) * sin(dLat / 2) + cos(lat1) * cos(lat2) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * 6_371_000.0 * asin(sqrt(h.coerceIn(0.0, 1.0)))
    }

    private companion object {
        const val UPDATE_MILLIS = 1_000L
        const val MIN_DISTANCE_METERS = 0f
        const val MIN_DERIVED_KMH = 2.0
        const val MAX_KMH = 300.0
    }
}
