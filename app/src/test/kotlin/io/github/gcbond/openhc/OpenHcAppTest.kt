package io.github.gcbond.openhc

import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * 应用对象对外发布的状态流：无线控制器是懒创建的，创建前 [OpenHcApp.wirelessController] 为 null，
 * 访问 [OpenHcApp.wireless] 后立即发布同一个实例，界面（如 WifiRestoreCard）能可观察地拿到它；
 * 无线状态流与控制器共用同一份持有者。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OpenHcApp::class)
class OpenHcAppTest {

    @Test
    fun wirelessControllerFlowPublishesLazilyCreatedController() {
        val app = ApplicationProvider.getApplicationContext<OpenHcApp>()
        assertNull(app.wirelessController.value, "无线控制器未创建前发布 null")
        assertNull(app.wirelessIfCreated, "未创建前不为此创建控制器")

        val controller = app.wireless

        assertSame(controller, app.wirelessController.value, "创建后发布同一实例")
        assertSame(controller, app.wirelessIfCreated)
        assertSame(controller.state, app.wirelessState, "控制器与应用持有同一份无线状态流")
        assertSame(controller.decoder, app.wirelessDecoder)
        assertSame(controller.touchResets, app.wirelessTouchResets)
    }
}
