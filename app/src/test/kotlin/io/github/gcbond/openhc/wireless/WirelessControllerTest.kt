package io.github.gcbond.openhc.wireless

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.os.Handler
import androidx.test.core.app.ApplicationProvider
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.platform.bluetooth.BluetoothStatus
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.WirelessPreferences
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBluetoothAdapter
import java.lang.reflect.Field
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * 无线控制器的可观察状态与「等界面再拨」取消逻辑：
 * 状态流与 [WirelessStateHolder] 是同一份（界面与控制器看到同一对象），阻塞通知会发布到状态流；
 * 用户停止/切换设置等入口调用的 cancelWaitingForUi 会移除已排的延时拨号任务，并按标记让有线回到等插线。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WirelessControllerTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        for (file in listOf("openhc-wireless", "openhc", "openhc-settings", "openhc-audio", "openhc-car-hotspot-auto")) {
            context.getSharedPreferences(file, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test
    fun carHotspotMissingBlocksBeforeRequestingForegroundService() {
        val app = context as Application
        shadowOf(app).grantPermissions(
            WirelessPermissions.BLUETOOTH_CONNECT,
            WirelessPermissions.NEARBY_WIFI_DEVICES,
        )
        ShadowBluetoothAdapter.setIsBluetoothSupported(true)
        val adapter = BluetoothStatus.adapter(context)
        assertNotNull(adapter, "前置条件：Robolectric 有蓝牙适配器")
        shadowOf(adapter).setEnabled(true)
        // 系统属性读不到车机蓝牙地址时用设置里手填的地址；填一个非本机管理位的地址。
        AppSettings(context).manualBluetoothAddress = "00:11:22:33:44:55"
        val prefs = WirelessPreferences(context)
        prefs.carHotspot = true
        prefs.carHotspotName = ""
        prefs.carHotspotPassword = ""
        shadowOf(app).clearStartedServices()

        val controller = WirelessController(context, wiredActive = { false })
        controller.start()

        await("车机自带热点配置缺失被拦下") { controller.state.value.notice is WirelessNotice.StartFailed }
        val notice = assertIs<WirelessNotice.StartFailed>(controller.state.value.notice)
        val expected = context.getString(R.string.wireless_notice_car_hotspot_missing)
        assertTrue("车机自带热点" in notice.reason, notice.reason)
        assertTrue(expected in notice.reason || notice.reason == expected, notice.reason)
        assertFalse(controller.wantsForeground, "配置校验在 requestForeground 之前，不应要求前台服务")
        assertNull(shadowOf(app).nextStartedService, "不应启动前台服务")
        assertEquals(WirelessPhase.IDLE, controller.state.value.phase)
        assertFalse(controller.isActive)
    }

    @Test
    fun stateFlowsComeFromTheSharedHolderAndPublishBlockedNotice() {
        val holder = WirelessStateHolder()
        val controller = WirelessController(context, wiredActive = { false }, stateHolder = holder)
        assertSame(holder.state, controller.state, "界面读的 state 就是应用持有者那一份")
        assertSame(holder.decoder, controller.decoder)
        assertSame(holder.touchResets, controller.touchResets)
        assertEquals(WirelessUiState(), controller.state.value)
        assertEquals(WirelessPhase.IDLE, controller.state.value.phase)

        controller.reportBlocked(WirelessNotice.BluetoothOff)
        await("阻塞通知发布") { controller.state.value.notice == WirelessNotice.BluetoothOff }
        assertEquals(WirelessNotice.BluetoothOff, controller.state.value.notice)
        assertEquals(WirelessPhase.IDLE, controller.state.value.phase)
        assertEquals(WirelessNotice.BluetoothOff, holder.state.value.notice, "应用持有者看到同一次状态更新")
        assertFalse(controller.isActive)
    }

    @Test
    fun cancelWaitingForUiRemovesScheduledTaskAndResumesWired() {
        val resumed = AtomicInteger(0)
        val controller = WirelessController(
            context,
            wiredActive = { false },
            resumeWiredWaiting = { resumed.incrementAndGet() },
        )
        val handler = handler(controller)
        val task = Runnable { }
        handler.postDelayed(task, 60_000L)
        assertTrue(handler.hasCallbacks(task), "前置条件：任务已排进调度 Handler")
        setWaiting(controller, task, waiting = true, resumeWired = true)

        cancelWaitingForUi(controller)

        assertFalse(handler.hasCallbacks(task), "已排的等待界面拨号任务要被移除")
        assertFalse(field(controller, "waitingForUi") as Boolean)
        assertNull(field(controller, "waitingForUiTask"))
        assertFalse(field(controller, "waitingForUiResumeWired") as Boolean)
        assertEquals(1, resumed.get(), "有线为这次让出来的，取消后要让它回到等插线")

        // 再调一次是空操作：状态已清，不会重复恢复有线。
        cancelWaitingForUi(controller)
        assertEquals(1, resumed.get())
    }

    @Test
    fun cancelWaitingForUiRemovesTaskWithoutResumingWiredWhenNotFlagged() {
        val resumed = AtomicInteger(0)
        val controller = WirelessController(
            context,
            wiredActive = { false },
            resumeWiredWaiting = { resumed.incrementAndGet() },
        )
        val handler = handler(controller)
        val task = Runnable { }
        handler.postDelayed(task, 60_000L)
        assertTrue(handler.hasCallbacks(task))
        setWaiting(controller, task, waiting = true, resumeWired = false)

        cancelWaitingForUi(controller)

        assertFalse(handler.hasCallbacks(task))
        assertEquals(0, resumed.get(), "不是为无线让出来的有线，不应被恢复")
        assertFalse(field(controller, "waitingForUi") as Boolean)
    }

    @Test
    fun reconnectAlsoPlansBleBroadcastWhenPermissionAndHardwareAllowIt() {
        shadowOf(context as Application).grantPermissions(WirelessPermissions.BLUETOOTH_ADVERTISE)
        ShadowBluetoothAdapter.setIsBluetoothSupported(true)
        val adapter = BluetoothStatus.adapter(context)
        assertNotNull(adapter, "前置条件：Robolectric 有蓝牙适配器")
        shadowOf(adapter).setEnabled(true)
        shadowOf(adapter).setIsMultipleAdvertisementSupported(true)

        val kindClass = Class.forName("io.github.gcbond.openhc.wireless.WirelessController\$Kind")
        val reconnect = kindClass.enumConstants!!.first { (it as Enum<*>).name == "RECONNECT" }
        val plan = WirelessController::class.java
            .getDeclaredMethod("beaconPlan", kindClass, BluetoothAdapter::class.java)
            .apply { isAccessible = true }
            .invoke(WirelessController(context, wiredActive = { false }), reconnect, adapter)

        assertNotNull(plan, "车机主动回连也要发 BLE 广播，让手机能自己连回来")
        assertTrue((plan as ReconnectBeacon.Options).gatt)
    }

    private fun handler(controller: WirelessController): Handler =
        field(controller, "handler") as Handler

    private fun field(owner: Any, name: String): Any? =
        WirelessController::class.java.getDeclaredField(name).apply { isAccessible = true }.get(owner)

    private fun setWaiting(controller: WirelessController, task: Runnable, waiting: Boolean, resumeWired: Boolean) {
        declaredField("waitingForUiTask").set(controller, task)
        declaredField("waitingForUi").setBoolean(controller, waiting)
        declaredField("waitingForUiResumeWired").setBoolean(controller, resumeWired)
    }

    private fun cancelWaitingForUi(controller: WirelessController) {
        WirelessController::class.java.getDeclaredMethod("cancelWaitingForUi")
            .apply { isAccessible = true }
            .invoke(controller)
    }

    private fun declaredField(name: String): Field =
        WirelessController::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun await(what: String, timeoutMillis: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(5)
        }
        fail("等待 $what 超时（${timeoutMillis}ms）")
    }
}
