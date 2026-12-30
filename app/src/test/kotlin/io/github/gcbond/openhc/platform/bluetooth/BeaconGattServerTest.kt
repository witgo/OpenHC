package io.github.gcbond.openhc.platform.bluetooth

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGattServerCallback
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gcbond.openhc.platform.wifi.MacText
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** Robolectric 下验证 GATT 服务端的高频请求日志按客户端和请求种类限频。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BeaconGattServerTest {

    private val logs = ArrayList<String>()
    private lateinit var server: BeaconGattServer

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        server = BeaconGattServer(
            context,
            object : BeaconGattServer.Events {
                override fun onReady() = Unit
                override fun onFailed(message: String) = Unit
                override fun onClientConnected(address: String) = Unit
            },
            logs::add,
        )
    }

    @Test
    fun sameClientRequestLogsAreThrottledPerKindAndReportSuppressed() {
        val callback = BeaconGattServer::class.java
            .getDeclaredField("callback")
            .apply { isAccessible = true }
            .get(server) as BluetoothGattServerCallback
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("0A:1B:2C:3D:4E:5F")
        val masked = MacText.mask(device.address)
        val mtuMessage = "GATT：$masked 协商 MTU 1500"
        val executeMessage = "GATT：$masked 取消分段写"

        callback.onMtuChanged(device, 1500)
        callback.onMtuChanged(device, 1501)
        assertEquals(listOf(mtuMessage), logs, "同一客户端同类 MTU 日志在 2 秒窗口内只保留第一条")

        callback.onExecuteWrite(device, 1, false)
        callback.onExecuteWrite(device, 2, false)
        assertEquals(
            listOf(mtuMessage, executeMessage),
            logs,
            "不同请求种类使用独立 key，同类重复请求仍被抑制",
        )

        Thread.sleep(2_100)
        callback.onMtuChanged(device, 1502)
        callback.onExecuteWrite(device, 3, false)
        assertEquals(
            listOf(
                mtuMessage,
                executeMessage,
                "GATT：$masked 协商 MTU 1502（此前同类省略 1 条）",
                "GATT：$masked 取消分段写（此前同类省略 1 条）",
            ),
            logs,
            "窗口过后放行并附上此前同类省略条数",
        )
    }
}
