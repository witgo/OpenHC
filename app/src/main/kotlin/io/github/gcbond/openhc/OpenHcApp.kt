package io.github.gcbond.openhc

import android.app.Application
import io.github.gcbond.openhc.connection.ConnectionController
import io.github.gcbond.openhc.connection.Phase
import io.github.gcbond.openhc.diagnostics.LogRecorder
import io.github.gcbond.openhc.mirror.MirrorHost
import kotlinx.coroutines.flow.map
import io.github.gcbond.openhc.startup.BootStart
import io.github.gcbond.openhc.startup.ProjectionSurfacer
import io.github.gcbond.openhc.wireless.BluetoothConnectionReceiver
import io.github.gcbond.openhc.wireless.BluetoothTrigger
import io.github.gcbond.openhc.wireless.LePairingNames
import io.github.gcbond.openhc.wireless.WirelessStateHolder
import io.github.gcbond.openhc.wifi.CarHotspotAuto
import io.github.gcbond.openhc.wifi.ScanPause
import io.github.gcbond.openhc.wifi.createCarHotspotAuto
import io.github.gcbond.openhc.wifi.createScanPause
import io.github.gcbond.openhc.wireless.WirelessController
import io.github.gcbond.openhc.settings.SettingsRepository
import io.github.gcbond.openhc.settings.WirelessPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import io.github.gcbond.openhc.wireless.WirelessUiState
import io.github.gcbond.openhc.platform.media.VideoDecoder

class OpenHcApp : Application() {

    /** 有线投屏的总调度，进程内唯一。 */
    val connection: ConnectionController by lazy { ConnectionController(this) }

    private lateinit var wiredMirror: MirrorHost
    private var wirelessMirror: MirrorHost? = null

    internal fun restoreMirror(wireless: Boolean) {
        if (wireless) wirelessMirror?.restore() else wiredMirror.restore()
    }

    /** 无线状态流：无线控制器没创建时也能给界面提供空闲状态。 */
    private val wirelessStateHolder = WirelessStateHolder()
    val wirelessState: StateFlow<WirelessUiState> get() = wirelessStateHolder.state
    val wirelessDecoder: StateFlow<VideoDecoder?> get() = wirelessStateHolder.decoder
    val wirelessTouchResets: StateFlow<Int> get() = wirelessStateHolder.touchResets

    private val mutableWirelessController = MutableStateFlow<WirelessController?>(null)

    /** 无线控制器创建后对外发布，界面（如 WiFi 恢复提示卡片）据此可观察地重建；未创建时为 null。 */
    internal val wirelessController: StateFlow<WirelessController?> = mutableWirelessController

    private val wirelessLazy = lazy {
        WirelessController(
            this,
            wiredActive = { connection.state.value.active },
            // 有线在准备或等插线、车机上又没插着手机：只是在等插线，认识的手机蓝牙连上时让给无线。
            wiredWaitingForPhone = {
                connection.state.value.phase in WIRED_WAITING_PHASES && !BootStart.phonePlugged(this)
            },
            stopWiredWaiting = { connection.stop() },
            resumeWiredWaiting = { connection.start() },
            phoneOnCable = { BootStart.phonePlugged(this) },
            stateHolder = wirelessStateHolder,
        ).also { controller ->
            mutableWirelessController.value = controller
            wirelessMirror = MirrorHost(
                this, controller.state.map { it.projection }, controller.decoder, controller.touchResets,
                controller::sendInput, controller::sendMirror, controller::stop,
            )
            controller.addHostListener { surfacer.onStateChanged() }
        }
    }

    /** 无线投屏的总调度，进程内唯一；和有线互斥（有线在进行时不开始）。 */
    val wireless: WirelessController by wirelessLazy

    /** 无线调度已经建了才返回它：只想看一眼状态时不为此去建。 */
    internal val wirelessIfCreated: WirelessController? get() = if (wirelessLazy.isInitialized()) wireless else null

    /**
     * 界面回到前台：无线控制器已经建了就照常看要不要自动拨号；
     * 还没建时只有确实可能自动回连（开着自动连接手机、没开只用数据线、有连成功过的手机）才为它创建。
     */
    internal fun onAppForeground() {
        wirelessIfCreated?.let {
            it.onAppForeground()
            return
        }
        val prefs = WirelessPreferences(this)
        if (BluetoothTrigger.listens(prefs.connectOnBluetooth, prefs.wiredOnly) && prefs.lastPhone != null) {
            wireless.onAppForeground()
        }
    }

    /** 「连接时暂停车机 WiFi 扫描」（可选，默认关）。 */
    internal val scanPause: ScanPause by lazy { createScanPause(this) }

    /** 「自动打开车机热点」（可选，默认关）。 */
    internal val carHotspotAuto: CarHotspotAuto by lazy { createCarHotspotAuto(this) }

    /** 本应用有没有界面在前台。 */
    internal val uiVisibility = UiVisibility()

    /** 设置的预加载仓库：后台读取并发布快照，界面组合期只读快照。 */
    val settings: SettingsRepository by lazy { SettingsRepository(this) }

    /** 开机静默连接：手机连上时把界面带到前台（静默关着时什么都不做）。 */
    private val surfacer by lazy { ProjectionSurfacer(this) }

    override fun onCreate() {
        super.onCreate()
        // 一启动就开始记自己的日志（「设置 → 诊断 → 导出诊断日志」用），越早越能把启动过程记全。
        LogRecorder.start(this)
        // 设置先在后台读一遍，界面组合期只读快照，不在主线程解析 JSON/首次加载 SharedPreferences。
        settings.preload()
        registerActivityLifecycleCallbacks(uiVisibility)
        // 有线开始时无线让出等回连，有线结束后无线再回到等待。
        wiredMirror = MirrorHost(
            this, connection.state, connection.decoder, connection.touchResets,
            connection::sendInput, connection::sendMirror, connection::stop,
        )
        connection.addHostListener {
            wirelessIfCreated?.onWiredChanged()
            surfacer.onStateChanged()
        }
        // 清单里的蓝牙连上入口默认停用；启动时按设置对齐一次，不创建无线控制器。
        val wirelessPrefs = WirelessPreferences(this)
        BluetoothConnectionReceiver.sync(
            this,
            BluetoothTrigger.listens(wirelessPrefs.connectOnBluetooth, wirelessPrefs.wiredOnly),
        )
        // 「补全手机蓝牙配对」上次没改回去的车机蓝牙名称（进程中途没了）：现在改回去，蓝牙关着就等它打开。
        LePairingNames.restoreIfNeeded(this, "应用启动")
        // 上次暂停了车机 WiFi 扫描、没来得及恢复（进程中途没了）：现在恢复。
        scanPause.recover("应用启动")
        // 上次自动打开的车机热点没来得及关：现在关掉。
        carHotspotAuto.recover("应用启动")
    }

    private companion object {
        /** 有线还没接上手机的阶段：准备中、等插线。 */
        val WIRED_WAITING_PHASES = setOf(Phase.PREPARING, Phase.WAITING_FOR_PHONE)
    }
}
