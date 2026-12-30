package io.github.gcbond.openhc.wireless

import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 「蓝牙连上自动连接」的系统广播入口：清单里默认启用（安装/更新后还没打开过应用时也能按默认设置被系统拉起）；
 * 设置里的开关关闭后由 [BluetoothConnectionReceiver.sync] 显式写 DISABLED，重新打开时写 ENABLED。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BluetoothConnectionReceiverTest {

    private lateinit var context: Application
    private lateinit var component: ComponentName

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        component = ComponentName(context, BluetoothConnectionReceiver::class.java)
    }

    @Test
    fun receiverIsEnabledByDefaultInManifest() {
        val info = context.packageManager.getReceiverInfo(component, 0)
        assertTrue(info.enabled, "清单里默认启用：安装后还没打开过应用时也要能收到蓝牙连上广播")
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
            context.packageManager.getComponentEnabledSetting(component),
            "初始组件状态是 DEFAULT（按清单的 enabled=true 解析为启用）",
        )
    }

    @Test
    fun syncWritesExplicitDisabledAndEnabledStates() {
        BluetoothConnectionReceiver.sync(context, enabled = false)
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            context.packageManager.getComponentEnabledSetting(component),
            "关闭「自动连接手机」时要显式停用，不能写 DEFAULT（清单默认为 true 会解析回启用）",
        )

        BluetoothConnectionReceiver.sync(context, enabled = true)
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            context.packageManager.getComponentEnabledSetting(component),
            "重新打开时显式启用",
        )

        // 重复同步同一状态保持幂等。
        BluetoothConnectionReceiver.sync(context, enabled = true)
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            context.packageManager.getComponentEnabledSetting(component),
        )
    }
}
