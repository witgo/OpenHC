package io.github.gcbond.openhc.wifi

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gcbond.openhc.AdbRuntimeConfig
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.ServerSocket
import kotlin.test.assertEquals

/**
 * 本机网络 ADB 执行器（[LocalAdbRunner]）按 [AdbRuntimeConfig] 连本机端口：
 * 端口连不上时返回 [AdbSwitchResult.ADB_OFF]，不弹授权流程。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LocalAdbRunnerTest {

    @Test
    fun unreachableConfiguredPortReturnsAdbOff() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val port = ServerSocket(0).use { it.localPort }
        val helper = AdbHelper("com.example.AdbMain", "合成头", setOf("check"))
        val runner = LocalAdbRunner(
            context,
            helper,
            "OpenHC-AdbTest",
            AdbRuntimeConfig(port = port, connectTimeoutMs = 200, handshakeTimeoutMs = 200),
        )

        assertEquals(AdbSwitchResult.ADB_OFF, runner.run("check", ask = false))
        assertEquals(AdbSwitchResult.ADB_OFF, runner.run("check", ask = true))
    }
}
