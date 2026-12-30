package io.github.gcbond.openhc.wireless

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * 车机蓝牙原名称的记录与恢复（[LePairingNames]）：蓝牙关着时登记蓝牙开关广播和 10 分钟超时；
 * 超时或恢复完成都要注销广播并清掉等待状态，重复调用不重复注册。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LePairingNamesTest {

    private lateinit var context: Context
    private lateinit var app: Application

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        app = context as Application
        resetNames()
        prefs().edit().clear().commit()
    }

    @After
    fun tearDown() {
        resetNames()
        prefs().edit().clear().commit()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun waitsForBluetoothOnAndRegistersReceiverAndTimeout() {
        val before = shadowOf(app).registeredReceivers.size
        registerWaiting()

        val receiver = assertNotNull(pendingReceiver(), "蓝牙关着时应登记蓝牙开关广播")
        assertTrue(waitingForBluetooth())
        assertNotNull(pendingTimeout(), "同时要排 10 分钟超时")
        assertEquals(before + 1, shadowOf(app).registeredReceivers.size, "广播只注册一个")
        // 恢复前原名称记录仍在。
        assertEquals("Car-0001", LePairingNames.saved(context))
    }

    @Test
    fun repeatedRestoreCallsDoNotRegisterTwice() {
        val before = shadowOf(app).registeredReceivers.size
        registerWaiting()
        val receiver = assertNotNull(pendingReceiver())
        val timeout = assertNotNull(pendingTimeout())
        val afterFirst = shadowOf(app).registeredReceivers.size

        assertFalse(LePairingNames.restoreIfNeeded(context, "再试一次"))

        assertSame(receiver, pendingReceiver(), "重复调用复用同一个接收器")
        assertSame(timeout, pendingTimeout(), "不重复排超时")
        assertEquals(afterFirst, shadowOf(app).registeredReceivers.size, "不重复注册广播")
        assertEquals(before + 1, afterFirst)
    }

    @Test
    fun timeoutUnregistersReceiverAndClearsWaiting() {
        val before = shadowOf(app).registeredReceivers.size
        registerWaiting()
        val receiver = assertNotNull(pendingReceiver())

        // 差 100 毫秒到 10 分钟：仍在等。
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(RESTORE_WAIT_MS - 100))
        assertSame(receiver, pendingReceiver())
        assertTrue(waitingForBluetooth(), "未到超时继续等待")

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
        assertNull(pendingReceiver(), "超时后注销广播")
        assertNull(pendingTimeout(), "超时回调已跑完")
        assertFalse(waitingForBluetooth(), "等待状态清掉")
        assertEquals(before, shadowOf(app).registeredReceivers.size, "接收器已注销")
    }

    @Test
    fun bluetoothOnBroadcastFinishesRestoreAndClearsWaiting() {
        val before = shadowOf(app).registeredReceivers.size
        registerWaiting()
        assertNotNull(pendingReceiver())

        // 原名称记录已删掉（不再需要改回）：收到蓝牙打开广播即可收尾注销。
        LePairingNames.forget(context)
        context.sendBroadcast(
            Intent(BluetoothAdapter.ACTION_STATE_CHANGED)
                .putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_ON),
        )
        shadowOf(Looper.getMainLooper()).idle()

        assertNull(pendingReceiver(), "收尾后注销广播")
        assertNull(pendingTimeout(), "超时任务一并移除")
        assertFalse(waitingForBluetooth())
        assertEquals(before, shadowOf(app).registeredReceivers.size, "接收器已注销")

        // 超时时间过去也不会残留清理动作。
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(RESTORE_WAIT_MS + 100))
        assertNull(pendingReceiver())
    }

    private fun registerWaiting() {
        // 记着原名称且蓝牙关着：改不回去 → 登记等蓝牙打开。
        prefs().edit().putString("original_name", "Car-0001").commit()
        assertFalse(LePairingNames.restoreIfNeeded(context, "测试"))
    }

    private fun prefs() = context.getSharedPreferences("openhc-le-pairing", Context.MODE_PRIVATE)

    private fun resetNames() {
        val receiver = pendingReceiver()
        if (receiver != null) {
            invokeClearPending(receiver)
        } else {
            pendingTimeout()?.let { timeout ->
                val main = field("main").get(LePairingNames) as Handler
                main.removeCallbacks(timeout)
            }
            field("pendingTimeout").set(LePairingNames, null)
            field("waitingForBluetooth").setBoolean(LePairingNames, false)
        }
        LePairingNames.active = null
    }

    private fun invokeClearPending(receiver: BroadcastReceiver) {
        LePairingNames::class.java
            .getDeclaredMethod("clearPending", Context::class.java, BroadcastReceiver::class.java)
            .apply { isAccessible = true }
            .invoke(LePairingNames, app, receiver)
    }

    private fun pendingReceiver(): BroadcastReceiver? = field("pendingReceiver").get(LePairingNames) as BroadcastReceiver?

    private fun pendingTimeout(): Runnable? = field("pendingTimeout").get(LePairingNames) as Runnable?

    private fun waitingForBluetooth(): Boolean = field("waitingForBluetooth").getBoolean(LePairingNames)

    private fun field(name: String) = LePairingNames::class.java.getDeclaredField(name).apply { isAccessible = true }

    private companion object {
        const val RESTORE_WAIT_MS = 10 * 60_000L
    }
}
