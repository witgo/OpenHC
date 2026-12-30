package io.github.gcbond.openhc.settings

import android.content.Context
import io.github.gcbond.openhc.platform.media.AudioStreamChoice
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.wifi.CarHotspotAutoPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.Executors

/** 首页/设置页在组合期需要的一份设置快照（不可变）。 */
data class WirelessSettingsSnapshot(
    val wiredOnly: Boolean = false,
    val connectOnBluetooth: Boolean = true,
    val wifiDirect: Boolean = false,
    val carHotspot: Boolean = false,
    val carHotspotAuto: Boolean = false,
)

/** 声音设置快照；[pcmFallbackRecords] 已在后台解析好，界面组合期不再解析 JSON。 */
data class AudioSettingsSnapshot(
    val enabled: Boolean = true,
    val micEnabled: Boolean = true,
    val micPermissionAsked: Boolean = false,
    val delayMillis: Int = 0,
    val navigationStream: Int = AudioStreamChoice.AUTO,
    val navigationGainDb: Int = 0,
    val mediaStream: Int = AudioStreamChoice.AUTO,
    val callStream: Int = AudioStreamChoice.AUTO,
    val callQuieterDb: Int = 0,
    val lowLatency: Boolean = true,
    val pcmFallbackRecords: List<PcmPhoneRecord> = emptyList(),
)

data class SettingsSnapshot(
    val loaded: Boolean = false,
    /** 后台加载设置失败时的原因（不含密钥内容）；成功加载时为 null。 */
    val loadError: String? = null,
    val wireless: WirelessSettingsSnapshot = WirelessSettingsSnapshot(),
    val audio: AudioSettingsSnapshot = AudioSettingsSnapshot(),
) {
    val wiredOnly: Boolean get() = wireless.wiredOnly
    val connectOnBluetooth: Boolean get() = wireless.connectOnBluetooth
}

/**
 * 设置的预加载仓库：在后台线程读 SharedPreferences、解析 PCM 兜底 JSON，把不可变快照发布到 [state]；
 * 界面组合期只读快照，不在主线程同步读文件/解析 JSON。写设置仍走各 Preferences 类，写完调用 [refresh] 更新快照。
 */
class SettingsRepository(context: Context) {
    private val app: Context = context.applicationContext ?: context
    private val mutableState = MutableStateFlow(SettingsSnapshot())
    val state: StateFlow<SettingsSnapshot> = mutableState.asStateFlow()

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OpenHC-Settings").apply {
            isDaemon = true
            uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { t, e ->
                Log.e("OpenHC-Settings", "后台线程 ${t.name} 意外退出", e)
            }
        }
    }

    /** 启动时在后台读一遍；不阻塞调用线程。 */
    fun preload() {
        submit { reloadNow() }
    }

    /** 设置改动后在后台重新读快照并发布。 */
    fun refresh() {
        submit { reloadNow() }
    }

    /** 忘记一台手机的 PCM 兜底记录，并在后台刷新快照。 */
    fun forgetPcmFallback(key: String) {
        submit {
            AudioPreferences(app).forgetPcmFallback(key)
            reloadNow()
        }
    }

    private fun submit(task: () -> Unit) {
        try {
            worker.execute {
                try {
                    task()
                } catch (e: RuntimeException) {
                    Log.w(TAG, "后台加载设置出错：${e.javaClass.simpleName}：${e.message}")
                    mutableState.update {
                        it.copy(loaded = true, loadError = e.javaClass.simpleName + (e.message?.let { m -> "：$m" } ?: ""))
                    }
                }
            }
        } catch (e: RuntimeException) {
            // 线程池关闭等：保留旧快照。
        }
    }

    private fun reloadNow() {
        val wirelessPrefs = WirelessPreferences(app)
        val audioPrefs = AudioPreferences(app)
        val hotspotAuto = CarHotspotAutoPreferences(app)
        val snapshot = SettingsSnapshot(
            loaded = true,
            wireless = WirelessSettingsSnapshot(
                wiredOnly = wirelessPrefs.wiredOnly,
                connectOnBluetooth = wirelessPrefs.connectOnBluetooth,
                wifiDirect = wirelessPrefs.wifiDirect,
                carHotspot = wirelessPrefs.carHotspot,
                carHotspotAuto = hotspotAuto.enabled,
            ),
            audio = AudioSettingsSnapshot(
                enabled = audioPrefs.enabled,
                micEnabled = audioPrefs.micEnabled,
                micPermissionAsked = audioPrefs.micPermissionAsked,
                delayMillis = audioPrefs.delayMillis,
                navigationStream = audioPrefs.navigationStream,
                navigationGainDb = audioPrefs.navigationGainDb,
                mediaStream = audioPrefs.mediaStream,
                callStream = audioPrefs.callStream,
                callQuieterDb = audioPrefs.callQuieterDb,
                lowLatency = audioPrefs.lowLatency,
                pcmFallbackRecords = audioPrefs.pcmFallbacks().records,
            ),
        )
        mutableState.value = snapshot
    }

    private companion object {
        const val TAG = "OpenHC-Settings"
    }
}
