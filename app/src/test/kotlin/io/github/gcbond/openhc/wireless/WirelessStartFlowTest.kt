package io.github.gcbond.openhc.wireless

import android.app.Application
import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.settings.WirelessPreferences
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.fail

/**
 * 界面点「开始无线连接」前的权限申请（[WirelessStartFlow]）：
 * 安卓 12 起手动开始等扫码时车机也要发 BLE 广播（见 [WirelessController.beaconPlan]），
 * 所以不管「自动连接手机」开没开都要申请蓝牙广播权限；只用数据线连接时不申请任何权限，直接交给调度。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WirelessStartFlowTest {

    private lateinit var context: Application
    private lateinit var controller: WirelessController
    private lateinit var activity: ComponentActivity
    private lateinit var flow: WirelessStartFlow

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        for (file in listOf("openhc-wireless", "openhc-audio", "openhc-settings", "openhc")) {
            context.getSharedPreferences(file, Context.MODE_PRIVATE).edit().clear().commit()
        }
        // 只验证广播权限：必须权限都先给上，通知和录音权限的首次询问记号也先记上。
        shadowOf(context).grantPermissions(
            WirelessPermissions.BLUETOOTH_CONNECT,
            WirelessPermissions.NEARBY_WIFI_DEVICES,
        )
        AppSettings(context).notificationPermissionAsked = true
        AudioPreferences(context).micPermissionAsked = true
        controller = WirelessController(context, wiredActive = { false })
        // 没有清单登记也能拉起：给 ComponentActivity 补一条 ActivityInfo。
        shadowOf(context.packageManager)
            .addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        // WirelessStartFlow 要在 Activity 进入 STARTED 之前创建（权限结果回调要在 onCreate 之前注册）。
        val activityController: ActivityController<ComponentActivity> =
            Robolectric.buildActivity(ComponentActivity::class.java)
        activity = activityController.get()
        flow = WirelessStartFlow(activity) { controller }
        activityController.setup()
    }

    @Test
    fun requestsAdvertiseWhenAutoConnectIsOff() {
        WirelessPreferences(context).connectOnBluetooth = false

        flow.start()

        val requested = shadowOf(activity).lastRequestedPermission?.requestedPermissions?.toList()
        assertEquals(
            listOf(WirelessPermissions.BLUETOOTH_ADVERTISE),
            requested,
            "关闭「自动连接手机」时手动开始仍要申请蓝牙广播权限（车机发 BLE 广播靠它）",
        )
        assertNull(controller.state.value.notice, "权限申请还没结果，不应交给调度")
        assertEquals(WirelessPhase.IDLE, controller.state.value.phase)
    }

    @Test
    fun requestsAdvertiseWhenAutoConnectIsOn() {
        WirelessPreferences(context).connectOnBluetooth = true

        flow.start()

        val requested = shadowOf(activity).lastRequestedPermission?.requestedPermissions?.toList()
        assertEquals(
            listOf(WirelessPermissions.BLUETOOTH_ADVERTISE),
            requested,
            "开着「自动连接手机」时的申请行为保持不变",
        )
        assertNull(controller.state.value.notice)
    }

    @Test
    fun wiredOnlySkipsPermissionsAndDelegatesToController() {
        val prefs = WirelessPreferences(context)
        prefs.wiredOnly = true
        prefs.connectOnBluetooth = false

        flow.start()

        assertNull(shadowOf(activity).lastRequestedPermission, "只用数据线连接时不应申请任何权限")
        await("调度收到开始请求并提示只用数据线连接") {
            controller.state.value.notice == WirelessNotice.WiredOnly
        }
        assertEquals(WirelessNotice.WiredOnly, controller.state.value.notice)
        assertEquals(WirelessPhase.IDLE, controller.state.value.phase)
    }

    private fun await(what: String, timeoutMillis: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(5)
        }
        fail("等待 $what 超时（${timeoutMillis}ms）")
    }
}
