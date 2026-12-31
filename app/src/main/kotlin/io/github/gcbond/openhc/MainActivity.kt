package io.github.gcbond.openhc

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import io.github.gcbond.openhc.audio.MicPermission
import io.github.gcbond.openhc.connection.CarHome
import io.github.gcbond.openhc.connection.ConnectionController
import io.github.gcbond.openhc.connection.DeviceInfo
import io.github.gcbond.openhc.connection.Notice
import io.github.gcbond.openhc.connection.Phase
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.net.VpnConsent
import io.github.gcbond.openhc.platform.usb.PhoneUsbMode
import io.github.gcbond.openhc.platform.usb.UsbDescriber
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.settings.PendingSetting
import io.github.gcbond.openhc.settings.ReconnectReminder
import io.github.gcbond.openhc.startup.BootStart
import io.github.gcbond.openhc.startup.BootStartPolicy
import io.github.gcbond.openhc.ui.HomeActions
import io.github.gcbond.openhc.ui.HomeScreen
import io.github.gcbond.openhc.ui.OpenHcTheme
import io.github.gcbond.openhc.ui.Palette
import io.github.gcbond.openhc.ui.applyDark
import io.github.gcbond.openhc.ui.ProjectionScreen
import io.github.gcbond.openhc.ui.ReconnectReminderDialog
import io.github.gcbond.openhc.ui.SettingsScreen
import io.github.gcbond.openhc.ui.isSystemNight
import io.github.gcbond.openhc.ui.WirelessActions
import io.github.gcbond.openhc.ui.pendingSettingsSnapshot
import io.github.gcbond.openhc.wireless.WirelessController
import io.github.gcbond.openhc.wireless.WirelessPhase
import io.github.gcbond.openhc.wireless.WirelessStartFlow

/**
 * 唯一的界面：首页、设置、全屏投屏页。连接本身在 [ConnectionController] 和前台服务里，界面关掉不影响。
 *
 * 插线拉起：设置「插线时不再弹窗」打开后（见 UsbAutoConnect），清单里给华为、荣耀手机声明的 USB 设备过滤器才生效，
 * 插线时系统会问用不用本应用打开，勾了「默认」以后就直接拉起来（经 [onNewIntent] 或 [onCreate]）。
 * 会话中途手机重新枚举也会再拉一次，由调度按状态忽略。
 *
 * 开机自动打开：设置打开后，开机广播接收器打开本界面（见 [BootStart]），这里当作点了「开始」，进入等插线；
 * 要做无线自动回连、插线又能自己把有线带起来时不进入，让无线先等（见 BootStartPolicy.waitForCable）。
 * 「开机静默连接」开着时开机不打开本界面，等待在后台开始；手机连上时用 SHOW_PROJECTION 把本界面带到前台，
 * 这时不开始任何连接，投屏页、连接码由下面按连接状态自己切过去。
 *
 * 开始之前要的授权按顺序拿：通知权限（安卓 13 起，只问一次，拒绝了也照常连接）→ 录音权限（开着车机麦克风时，
 * 只自动问一次，拒绝了照常连接、不声明麦克风）→ VPN 授权（有线连接必需）。
 *
 * 首页只有一张「连接手机」卡片（[HomeScreen]）：点「开始连接」走无线扫码，插线走有线；无线开始前的运行时权限由
 * [WirelessStartFlow] 申请。两种连接同时只能有一种。插线优先：真插上了华为 / 荣耀手机（界面开着时的设备接入、或回到前台时
 * 手机插着，都要闸门开着——手机切换模式的重新枚举不算）就开始有线，无线还在等手机（扫码、等回连、车机在拨）时让出；
 * 手机已经连上无线时不管插线（多半是在充电）。用户在手机插着时点了「停止」，这次插入不再自动开始。
 * 界面回到前台时还看看要不要自动连接无线（[WirelessController.onAppForeground]）。
 */
class MainActivity : ComponentActivity() {

    /**
     * 开始有线的来由。START：点了按钮；BOOT：开机等插线；USB_ATTACHED：系统按「设备接入」拉起（闸门关着的重新枚举也会来）；
     * PLUGGED：确认真插上了手机（界面开着时的设备接入、或回到前台时手机插着），插线优先。
     */
    private enum class StartKind { START, USB_ATTACHED, BOOT, PLUGGED }

    private lateinit var settings: AppSettings
    private var pendingStart: StartKind? = null

    private val controller: ConnectionController get() = (application as OpenHcApp).connection

    /** 无线连接开始前申请权限；结果回调要在 onCreate 之前注册，所以在构造时创建。 */
    private val wirelessStart = WirelessStartFlow(this) { (application as OpenHcApp).wireless }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            if (isFinishing || isDestroyed) return@registerForActivityResult
            askNextPermission()
        }

    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (isFinishing || isDestroyed) return@registerForActivityResult
            if (!granted) {
                Log.i(TAG, "用户没有给录音权限：这次不声明车机麦克风")
                Toast.makeText(this, R.string.mic_permission_denied, Toast.LENGTH_LONG).show()
            }
            askNextPermission()
        }

    private val vpnConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (isFinishing || isDestroyed) return@registerForActivityResult
        val kind = pendingStart
        pendingStart = null
        if (kind == null) return@registerForActivityResult
        if (result.resultCode == RESULT_OK && VpnConsent.isGranted(this)) {
            dispatch(kind)
        } else {
            Log.i(TAG, "用户没有同意 VPN 授权")
            controller.reportBlocked(Notice.VpnConsentRequired)
        }
    }

    /** 记录窗口尺寸的监听；onDestroy 时移除，避免销毁后还回调。 */
    private val layoutListener = android.view.View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        recordWindowArea()
    }

    override fun onResume() {
        super.onResume()
        CarHome.attach(this)
        io.github.gcbond.openhc.mirror.MirrorSystemBars.attach(window)
        // 用主窗口量系统栏。悬浮窗只能拿到与自己相交的部分，移到状态栏下方后顶部插入量会变成零。
        window.decorView.post {
            if (isFinishing || isDestroyed) return@post
            val insets = androidx.core.view.ViewCompat.getRootWindowInsets(window.decorView) ?: return@post
            val top = insets.getInsetsIgnoringVisibility(
                androidx.core.view.WindowInsetsCompat.Type.statusBars() or
                    androidx.core.view.WindowInsetsCompat.Type.displayCutout(),
            ).top
            io.github.gcbond.openhc.connection.DisplayArea.measuredStatusBarHeight = top
            io.github.gcbond.openhc.connection.DisplayArea.measuredCutoutTop = insets.displayCutout?.safeInsetTop ?: 0
            val bar = insets.getInsetsIgnoringVisibility(androidx.core.view.WindowInsetsCompat.Type.navigationBars()).bottom
            if (bar > 0) io.github.gcbond.openhc.connection.DisplayArea.measuredNavigationBarHeight = bar
            recordWindowArea()
        }
    }

    /** 车机切昼夜（uiMode 配置，清单里声明了不重建界面）：跟随模式下界面跟着换。 */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyTheme()
    }

    /** 界面深浅色：默认跟随车机昼夜，设置里固定过就按固定的；顺带把车机的昼夜告诉手机。 */
    private fun applyTheme() {
        val uiMode = resources.configuration.uiMode
        val night = isSystemNight(uiMode)
        val dark = settings.themeMode.isDark(night)
        Log.i(TAG, "车机昼夜：${if (night) "黑夜" else "白天"}（uiMode=$uiMode，主题设置 ${settings.themeMode}，界面${if (dark) "深色" else "浅色"}）")
        applyDark(dark, window)
        controller.sendDayNight(night)
        // 无线控制器没建时不去建它：只有正在用/曾用无线时才需要同步昼夜。
        (application as? OpenHcApp)?.wirelessIfCreated?.sendDayNight(night)
    }

    /**
     * 记下 Activity 窗口大小（像素）。车机把屏幕的一部分留给系统时，应用窗口比整屏小；沉浸式投屏时投屏视图
     * 就是这块窗口，所以这里量到的尺寸连接时直接能用（见 [io.github.gcbond.openhc.connection.DisplayArea.screenFor]）。
     *
     * 安卓 11 起有窗口大小的接口；更老的系统由「内容区 + 系统栏」反推（首页默认让系统栏占位）。
     * 投屏页在显示时内容区已经是整块窗口，不能再这样反推，跳过（等投屏视图实测）。
     */
    private fun recordWindowArea() {
        val width: Int
        val height: Int
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            width = bounds.width()
            height = bounds.height()
        } else {
            if (io.github.gcbond.openhc.connection.DisplayArea.projectionVisible) return
            val decor = window.decorView
            if (decor.width <= 0 || decor.height <= 0) return
            val insets = androidx.core.view.ViewCompat.getRootWindowInsets(decor) ?: return
            val bars = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.displayCutout(),
            )
            width = decor.width + bars.left + bars.right
            height = decor.height + bars.top + bars.bottom
        }
        if (width > 0 && height > 0) {
            io.github.gcbond.openhc.connection.DisplayArea.onWindowArea(this, width, height)
        }
    }

    override fun onPause() {
        io.github.gcbond.openhc.mirror.MirrorSystemBars.detach(window)
        CarHome.detach(this)
        super.onPause()
    }

    /**
     * 界面没处理的方向盘、媒体键交给 [io.github.gcbond.openhc.input.MediaKeys]：有能发键的连接时转给手机并吃掉，
     * 系统就不再把它派给别的媒体应用；没有连接时照常交给系统。
     */
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean =
        io.github.gcbond.openhc.input.MediaKeys.onWindowKey(event) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: android.view.KeyEvent): Boolean =
        io.github.gcbond.openhc.input.MediaKeys.onWindowKey(event) || super.onKeyUp(keyCode, event)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = AppSettings(this)
        applyTheme()
        val identity = IdentityLoader.load(this)
        val actions = HomeActions(
            onStart = { requestStart(StartKind.START) },
            onStop = { controller.stop() },
            onRetryNow = { controller.retryNow() },
            onGrantVpn = { requestStart(StartKind.START) },
            onResetTrustStore = { controller.resetTrustStoreAndStart() },
            phonePlugged = { controller.phonePlugged() },
        )
        setContent {
            OpenHcTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = Palette.Background) {
                    AppRoot(controller, settings, identity, actions, application as OpenHcApp, wirelessStart)
                }
            }
        }
        // 窗口大小变了（车机切分屏、转屏、系统栏增减）就重新记一次；投屏页自己的布局由投屏视图实测。
        window.decorView.addOnLayoutChangeListener(layoutListener)
        if (savedInstanceState == null) handleLaunch(intent)
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(this, usbAttached, IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED), ContextCompat.RECEIVER_NOT_EXPORTED)
        // 回到前台时手机插着：当作刚插上。还没同意过 VPN 授权时不自动弹授权框（拒绝后回到前台会一直弹），等用户点首页的按钮。
        controller.startIfPlugged {
            if (isFinishing || isDestroyed) return@startIfPlugged
            if (VpnConsent.isGranted(this)) requestStart(StartKind.PLUGGED)
        }
        (application as? OpenHcApp)?.onAppForeground()
    }

    override fun onDestroy() {
        window.decorView.removeOnLayoutChangeListener(layoutListener)
        super.onDestroy()
    }

    override fun onStop() {
        unregisterReceiver(usbAttached)
        super.onStop()
    }

    /**
     * 界面开着时插上华为 / 荣耀手机：确认是真插线（不是手机切换模式的重新枚举）就开始有线（「插线时不再弹窗」关着时
     * 系统不拉起本应用，靠这里）。
     */
    private val usbAttached = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            @Suppress("DEPRECATION")
            val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE) ?: return
            if (UsbDescriber.phoneMode(device) == PhoneUsbMode.NOT_A_PHONE) return
            controller.checkPlug { real ->
                if (real) {
                    Log.i(TAG, "界面开着时插上了手机（${UsbDescriber.summary(device)}）")
                    requestStart(StartKind.PLUGGED)
                } else {
                    Log.i(TAG, "设备接入（${UsbDescriber.summary(device)}）：在连接中或手机没拔够时间，多半是切换模式，不算插线")
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunch(intent)
    }

    private fun handleLaunch(intent: Intent?) {
        if (BootStart.isBootLaunch(intent)) {
            if (!InternalLaunch.isTrusted(intent)) {
                Log.w(TAG, "忽略不可信的开机拉起动作")
                return
            }
            if (BootStart.waitForCable(this)) {
                Log.i(TAG, "开机自动打开：开始等插线")
                requestStart(StartKind.BOOT)
            } else {
                Log.i(TAG, "开机自动打开：不等插线（插线时由系统拉起本应用再开始有线），无线自动连手机")
            }
        } else if (intent?.action == BootStartPolicy.ACTION_SHOW_PROJECTION) {
            if (!InternalLaunch.isTrusted(intent)) {
                Log.w(TAG, "忽略不可信的带到前台动作")
                return
            }
            Log.i(TAG, "开机静默连接：手机连上了，界面带到前台")
        } else {
            handleUsbAttach(intent)
        }
    }

    private fun handleUsbAttach(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        // 任务最初是插线拉起的话，从「最近任务」重开时系统会把那次的 Intent 再给一遍，那不是插线。
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        // 不信任外部可伪造的 Intent 标志：以系统 USB 设备列表为准，确实插着手机才继续。
        val usb = getSystemService(Context.USB_SERVICE) as? UsbManager
        val attached = try {
            usb?.deviceList?.values?.firstOrNull { UsbDescriber.phoneMode(it) != PhoneUsbMode.NOT_A_PHONE }
        } catch (e: RuntimeException) {
            null
        }
        if (usb == null || attached == null) {
            Log.w(TAG, "收到设备接入动作，但系统里没有插着的手机，忽略")
            return
        }
        // 只有系统确实授权了这台已插入的手机，才认为是用户同意「用本应用打开」过：之后有线会话先等系统自动授权。
        val permitted = try {
            usb.hasPermission(attached)
        } catch (e: RuntimeException) {
            false
        }
        if (permitted) settings.usbAttachAccepted = true
        Log.i(TAG, "插线拉起")
        // 真插线（没在连接、没在停止保护中、闸门开着）才按插线优先办；手机退回普通状态的重新枚举不开始。
        controller.checkPlug { real ->
            if (real) {
                requestStart(StartKind.PLUGGED)
            } else {
                Log.i(TAG, "插线拉起：在连接中、停止保护中或手机没拔够时间，多半是重新枚举，不开始")
            }
        }
    }

    private fun requestStart(kind: StartKind) {
        val wireless = (application as? OpenHcApp)?.wirelessIfCreated
        if (kind == StartKind.PLUGGED) {
            // 插线优先，但手机已经连着无线（正在连、投屏中）时不管插线：多半是在充电。
            if (wireless?.phoneOnWireless == true) {
                Log.i(TAG, "手机已经连着无线，插线不开始有线")
                return
            }
        } else if (wireless?.blocksWired == true) {
            // 两种连接同时只能有一种：用户点开始时给出原因。
            Log.i(TAG, "无线连接正在进行，不开始有线连接（$kind）")
            if (kind == StartKind.START) controller.reportBlocked(Notice.StartFailed(getString(R.string.wireless_notice_wireless_active)))
            return
        }
        pendingStart = kind
        askNextPermission()
    }

    /** 开始前的运行时权限按顺序问，每样只自动问一次；问完（同意与否）接着 [continueStart]。 */
    private fun askNextPermission() {
        if (isFinishing || isDestroyed) {
            pendingStart = null
            return
        }
        if (pendingStart == null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !settings.notificationPermissionAsked &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            settings.notificationPermissionAsked = true
            try {
                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            } catch (e: RuntimeException) {
                Log.w(TAG, "打不开通知权限申请：${e.javaClass.simpleName}")
                askNextPermission()
            }
            return
        }
        val audio = AudioPreferences(this)
        if (audio.micEnabled && !audio.micPermissionAsked && !MicPermission.granted(this)) {
            audio.micPermissionAsked = true
            try {
                micPermission.launch(Manifest.permission.RECORD_AUDIO)
            } catch (e: RuntimeException) {
                Log.w(TAG, "打不开录音权限申请：${e.javaClass.simpleName}")
                askNextPermission()
            }
            return
        }
        continueStart()
    }

    private fun continueStart() {
        if (isFinishing || isDestroyed) {
            pendingStart = null
            return
        }
        val kind = pendingStart ?: return
        when (val consent = VpnConsent.check(this)) {
            VpnConsent.Status.Granted -> {
                pendingStart = null
                dispatch(kind)
            }
            is VpnConsent.Status.NeedsUserConsent -> try {
                vpnConsent.launch(consent.intent)
            } catch (e: ActivityNotFoundException) {
                pendingStart = null
                controller.reportBlocked(Notice.VpnUnavailable(getString(R.string.vpn_dialog_missing)))
            } catch (e: RuntimeException) {
                pendingStart = null
                Log.w(TAG, "打不开 VPN 授权界面：${e.javaClass.simpleName}：${e.message}")
                controller.reportBlocked(Notice.VpnUnavailable(getString(R.string.vpn_dialog_missing)))
            }
            is VpnConsent.Status.Unavailable -> {
                pendingStart = null
                controller.reportBlocked(Notice.VpnUnavailable(consent.reason))
            }
        }
    }

    private fun dispatch(kind: StartKind) {
        if (isFinishing || isDestroyed) return
        // 无线还在等手机的话先让出：真插线时扫码等待、车机在拨也让；点开始、开机等插线时只让自动进入的等回连。
        (application as? OpenHcApp)?.wirelessIfCreated?.yieldToWired(plugged = kind == StartKind.PLUGGED)
        when (kind) {
            StartKind.START, StartKind.BOOT -> controller.start()
            StartKind.USB_ATTACHED, StartKind.PLUGGED -> controller.onUsbAttached()
        }
    }

    private companion object {
        const val TAG = "OpenHC-App"
    }
}

private enum class Screen { HOME, SETTINGS, PROJECTION }

@Composable
private fun AppRoot(
    controller: ConnectionController,
    settings: AppSettings,
    identity: IdentityLoader.Result,
    actions: HomeActions,
    host: OpenHcApp,
    wirelessStart: WirelessStartFlow,
) {
    val state by controller.state.collectAsState()
    val decoder by controller.decoder.collectAsState()
    val touchResets by controller.touchResets.collectAsState()
    val wState by host.wirelessState.collectAsState()
    val wDecoder by host.wirelessDecoder.collectAsState()
    val wTouchResets by host.wirelessTouchResets.collectAsState()
    val wirelessProjecting = wState.phase == WirelessPhase.PROJECTING
    val wirelessWindow = wState.projection.mirror != null
    val wiredWindow = state.mirror != null
    var screen by rememberSaveable { mutableStateOf(Screen.HOME) }
    // 投屏页显示的是哪种连接的画面。
    var projectionWireless by rememberSaveable { mutableStateOf(false) }
    // 已经自动切到投屏页的那次连接：用户按返回回到首页后，同一次连接不再强拉回去。
    var autoShownAttempt by remember { mutableIntStateOf(0) }
    var autoShownWireless by remember { mutableIntStateOf(0) }
    val context = LocalContext.current
    val showingWindow = if (projectionWireless) wirelessWindow else wiredWindow
    // 进设置页时「下次连接才生效」各项的值；回首页时对比，正在进行的连接用不上的改动弹框提醒。
    var settingsOnEntry by remember { mutableStateOf<Map<PendingSetting, String>?>(null) }
    var reconnectReminder by remember { mutableStateOf<List<PendingSetting>>(emptyList()) }
    var reminderWhileProjecting by remember { mutableStateOf(false) }
    val openSettings = {
        settingsOnEntry = pendingSettingsSnapshot(context, settings)
        screen = Screen.SETTINGS
    }

    // 投屏开始时补发一次昼夜；night 不当键，免得切昼夜时和 applyTheme 重复发。
    val night = isSystemNight(LocalConfiguration.current.uiMode)
    LaunchedEffect(state.phase, wState.phase) {
        if (state.phase == Phase.PROJECTING) controller.sendDayNight(night)
        if (wState.phase == WirelessPhase.PROJECTING) host.wirelessIfCreated?.sendDayNight(night)
    }
    LaunchedEffect(state.phase, state.attempt, wState.phase, wState.attempt) {
        when {
            wirelessProjecting && autoShownWireless != wState.attempt -> {
                autoShownWireless = wState.attempt
                projectionWireless = true
                screen = if (wirelessWindow) Screen.HOME else Screen.PROJECTION
            }
            state.phase == Phase.PROJECTING && autoShownAttempt != state.attempt -> {
                autoShownAttempt = state.attempt
                projectionWireless = false
                screen = if (wiredWindow) Screen.HOME else Screen.PROJECTION
            }
            // 投屏结束回首页（首页两栏各自写着结束原因）。
            screen == Screen.PROJECTION && projectionWireless && !wirelessProjecting -> screen = Screen.HOME
            screen == Screen.PROJECTION && !projectionWireless && state.phase != Phase.PROJECTING -> screen = Screen.HOME
            // 要输连接码时回首页，免得用户停在设置页看不到。
            state.phase == Phase.PAIRING && screen == Screen.SETTINGS -> screen = Screen.HOME
        }
    }
    // 设置可能改了：空闲时照回到前台一样看要不要自动连接；正在进行的连接（含还在等手机的）不重开，改动要重新连接才生效，提醒一下。
    val closeSettings = {
        val before = settingsOnEntry
        settingsOnEntry = null
        if (before != null) {
            reconnectReminder = ReconnectReminder.changed(
                before,
                pendingSettingsSnapshot(context, settings),
                wiredActive = ReconnectReminder.wiredUsesOldSettings(state.phase),
                wirelessActive = ReconnectReminder.wirelessUsesOldSettings(wState.phase),
            )
            reminderWhileProjecting = state.phase == Phase.PROJECTING || wirelessProjecting
        }
        host.wirelessIfCreated?.onSettingsClosed()
        // 设置页改过的项写回快照，回到首页/下次打开设置页直接读到新值。
        host.settings.refresh()
        screen = Screen.HOME
    }
    // 返回键：设置页、投屏页都回首页；投屏时连接保持，可以再回到投屏画面。
    BackHandler(enabled = screen != Screen.HOME) {
        if (screen == Screen.SETTINGS) closeSettings() else screen = Screen.HOME
    }

    when (screen) {
        Screen.HOME -> HomeScreen(
            wired = state,
            wireless = wState,
            identity = identity,
            actions = actions,
            wirelessActions = WirelessActions(
                onStart = wirelessStart::start,
                onStop = { host.wireless.stop() },
                onShowProjection = {
                    if (wirelessWindow) host.restoreMirror(true) else if (wirelessProjecting) {
                        projectionWireless = true
                        screen = Screen.PROJECTION
                    }
                },
                onOpenSettings = openSettings,
                onOpenAppSettings = wirelessStart::openAppSettings,
                onEnableBluetooth = wirelessStart::requestEnableBluetooth,
                onResetTrustStore = { host.wireless.resetTrustStoreAndStart() },
            ),
            onShowProjection = {
                if (wiredWindow) host.restoreMirror(false) else if (state.phase == Phase.PROJECTING) {
                    projectionWireless = false
                    screen = Screen.PROJECTION
                }
            },
            onOpenSettings = openSettings,
        )
        Screen.SETTINGS -> {
            val screenSpec = remember { io.github.gcbond.openhc.connection.DisplayArea.screenFor(context, settings.fullScreen) }
            val systemBluetooth = remember { DeviceInfo.systemBluetoothAddress() }
            SettingsScreen(settings, screenSpec, systemBluetooth, onBack = closeSettings)
        }
        // 恢复保存过的导航状态时，也不能把悬浮窗的解码器再绑到 Activity。
        Screen.PROJECTION -> if (showingWindow) {
            LaunchedEffect(Unit) { screen = Screen.HOME }
        } else if (projectionWireless) {
            ProjectionScreen(
                wState.projection, wDecoder, wTouchResets,
                onInput = { host.wireless.sendInput(it) },
                onAreaChanged = { width, height ->
                    host.wireless.onProjectionAreaSettled(wState.attempt, width, height)
                },
            )
        } else {
            ProjectionScreen(state, decoder, touchResets, onInput = controller::sendInput)
        }
    }
    if (reconnectReminder.isNotEmpty() && screen == Screen.HOME) {
        ReconnectReminderDialog(reconnectReminder, reminderWhileProjecting) { reconnectReminder = emptyList() }
    }
}
