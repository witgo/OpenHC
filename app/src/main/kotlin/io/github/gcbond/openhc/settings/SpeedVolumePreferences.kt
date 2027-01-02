package io.github.gcbond.openhc.settings

import android.content.Context
import androidx.core.content.edit
import io.github.gcbond.openhc.platform.media.SpeedGainCurve

/** 随速音量的速度来源偏好；[AUTO] 先用车辆总线，读不到再用定位。 */
enum class SpeedVolumeSource { AUTO, VEHICLE, LOCATION }

/** 一次随速音量设置快照。总开关默认关，打开后音乐跟随曲线；导航、通话各自再开关。 */
data class SpeedVolumeSettings(
    val enabled: Boolean = false,
    val source: SpeedVolumeSource = SpeedVolumeSource.AUTO,
    val startKmh: Int = DEFAULT_START_KMH,
    val fullKmh: Int = DEFAULT_FULL_KMH,
    val maxGainDb: Int = DEFAULT_MAX_GAIN_DB,
    val navigationGain: Boolean = true,
    val callGain: Boolean = false,
) {
    fun curve(): SpeedGainCurve = SpeedGainCurve(
        startKmh = startKmh.coerceIn(START_MIN..START_MAX).toDouble(),
        fullKmh = fullKmh.coerceIn((startKmh + 1).coerceAtLeast(FULL_MIN), FULL_MAX).toDouble(),
        maxGainDb = maxGainDb.coerceIn(0, MAX_GAIN_MAX).toDouble(),
    )

    companion object {
        const val START_MIN = 10
        const val START_MAX = 90
        const val FULL_MIN = 50
        const val FULL_MAX = 160
        const val MAX_GAIN_MAX = SpeedGainCurve.MAX_ALLOWED_DB.toInt()
        const val DEFAULT_START_KMH = 30
        const val DEFAULT_FULL_KMH = 100
        const val DEFAULT_MAX_GAIN_DB = 10
    }
}

/** 随速音量设置（单独一个 SharedPreferences 文件）。连接开始时读一次，改动下次连接生效。 */
class SpeedVolumePreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 总开关，默认关。关着时不读 ADB、不订阅定位、不改增益。 */
    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(value) = prefs.edit { putBoolean(KEY_ENABLED, value) }

    var source: SpeedVolumeSource
        get() = runCatching { SpeedVolumeSource.valueOf(prefs.getString(KEY_SOURCE, null) ?: "") }
            .getOrDefault(SpeedVolumeSource.AUTO)
        set(value) = prefs.edit { putString(KEY_SOURCE, value.name) }

    var startKmh: Int
        get() = prefs.getInt(KEY_START, SpeedVolumeSettings.DEFAULT_START_KMH)
            .coerceIn(SpeedVolumeSettings.START_MIN, SpeedVolumeSettings.START_MAX)
        set(value) = prefs.edit {
            val start = value.coerceIn(SpeedVolumeSettings.START_MIN, SpeedVolumeSettings.START_MAX)
            putInt(KEY_START, start)
            if (fullKmh <= start) putInt(KEY_FULL, (start + 1).coerceAtMost(SpeedVolumeSettings.FULL_MAX))
        }

    var fullKmh: Int
        get() = prefs.getInt(KEY_FULL, SpeedVolumeSettings.DEFAULT_FULL_KMH)
            .coerceIn(
                maxOf(SpeedVolumeSettings.FULL_MIN, startKmh + 1),
                SpeedVolumeSettings.FULL_MAX,
            )
        set(value) = prefs.edit {
            putInt(KEY_FULL, value.coerceIn(maxOf(SpeedVolumeSettings.FULL_MIN, startKmh + 1), SpeedVolumeSettings.FULL_MAX))
        }

    var maxGainDb: Int
        get() = prefs.getInt(KEY_MAX_GAIN, SpeedVolumeSettings.DEFAULT_MAX_GAIN_DB)
            .coerceIn(0, SpeedVolumeSettings.MAX_GAIN_MAX)
        set(value) = prefs.edit { putInt(KEY_MAX_GAIN, value.coerceIn(0, SpeedVolumeSettings.MAX_GAIN_MAX)) }

    var navigationGain: Boolean
        get() = prefs.getBoolean(KEY_NAVIGATION_GAIN, true)
        set(value) = prefs.edit { putBoolean(KEY_NAVIGATION_GAIN, value) }

    var callGain: Boolean
        get() = prefs.getBoolean(KEY_CALL_GAIN, false)
        set(value) = prefs.edit { putBoolean(KEY_CALL_GAIN, value) }

    fun read(): SpeedVolumeSettings = SpeedVolumeSettings(
        enabled = enabled,
        source = source,
        startKmh = startKmh,
        fullKmh = fullKmh,
        maxGainDb = maxGainDb,
        navigationGain = navigationGain,
        callGain = callGain,
    )

    private companion object {
        const val FILE = "openhc-speed-volume"
        const val KEY_ENABLED = "enabled"
        const val KEY_SOURCE = "source"
        const val KEY_START = "start_kmh"
        const val KEY_FULL = "full_kmh"
        const val KEY_MAX_GAIN = "max_gain_db"
        const val KEY_NAVIGATION_GAIN = "navigation_gain"
        const val KEY_CALL_GAIN = "call_gain"
    }
}
