package io.github.gcbond.openhc.platform.wifi

import android.annotation.SuppressLint
import android.content.Context
import android.content.IntentFilter
import android.net.wifi.WifiManager

/**
 * 只读查询车机自带热点是否开着，给 Android 13 的 Wi-Fi Direct BUSY 判定用。
 *
 * 先问系统隐藏接口（有的车机暴露、有的不让读），再退回 `WIFI_AP_STATE_CHANGED` sticky 广播。
 * 三个来源都读不到时返回 null——调用方必须把“未知”当成“不能用这条判定”，不能当成热点没开。
 * 不打开、不关闭热点；也不按网卡是否存在判断（比亚迪热点关了网卡也可能还在）。
 * 状态来源顺序参考 HiPlay 的 CarHotspotStatus（GPL-3.0）。
 */
object CarHotspotStatus {
    private const val ACTION = "android.net.wifi.WIFI_AP_STATE_CHANGED"
    private const val EXTRA_STATE = "wifi_state"
    private const val EXTRA_MODE = "wifi_ap_mode"

    /** 返回 null 表示系统没有给出可靠答案。 */
    @SuppressLint("PrivateApi", "UnspecifiedRegisterReceiverFlag")
    fun isEnabled(context: Context): Boolean? {
        val app = context.applicationContext ?: context
        val wifi = try {
            app.getSystemService(WifiManager::class.java)
        } catch (e: RuntimeException) {
            null
        }
        val sticky = try {
            app.registerReceiver(null, IntentFilter(ACTION))
        } catch (e: RuntimeException) {
            null
        }
        return read(
            state = {
                runCatching {
                    WifiManager::class.java.getMethod("getWifiApState").invoke(wifi) as? Int
                }.getOrNull()
            },
            enabled = {
                runCatching {
                    WifiManager::class.java.getMethod("isWifiApEnabled").invoke(wifi) as? Boolean
                }.getOrNull()
            },
            stickyMode = sticky?.let { intent ->
                if (intent.hasExtra(EXTRA_MODE)) intent.getIntExtra(EXTRA_MODE, -1) else null
            },
            stickyState = sticky?.let { intent ->
                if (intent.hasExtra(EXTRA_STATE)) intent.getIntExtra(EXTRA_STATE, -1) else null
            },
        )
    }

    /** 纯逻辑：按隐藏接口的状态、布尔接口、sticky 广播依次取第一个有效答案。测试可直接调用。 */
    internal fun read(
        state: () -> Int?,
        enabled: () -> Boolean?,
        stickyMode: Int?,
        stickyState: Int?,
    ): Boolean? {
        stateEnabled(runCatching(state).getOrNull())?.let { return it }
        runCatching(enabled).getOrNull()?.let { return it }
        if (stickyMode != null && stickyMode != AP_MODE) return null
        return stateEnabled(stickyState)
    }

    /** 10 关闭中、11 已关闭、12 打开中、13 已打开、14 失败；其他值算未知。 */
    internal fun stateEnabled(state: Int?): Boolean? =
        state?.takeIf { it in 10..14 }?.let { it == 13 }

    private const val AP_MODE = 1
}
