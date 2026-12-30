package io.github.gcbond.openhc

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 控制器与 WiFi 恢复提示用到的字符串资源：Robolectric 下从真实资源读出来，确认存在、非空且格式化占位符能被替换。
 * 控制器在 Android 上通过 `app.getString(R.string.*)` 使用这些文案，资源缺失或占位符写错会导致运行期崩溃或提示残缺。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class StringResourcesTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun controllerNoticeStringsExistWithExpectedText() {
        assertEquals("没有配对过的手机", context.getString(R.string.wireless_notice_no_paired_phone))
        assertEquals("前台服务启动失败", context.getString(R.string.wireless_notice_foreground_failed))
        val carHotspot = context.getString(R.string.wireless_notice_car_hotspot_missing)
        assertTrue("车机自带热点" in carHotspot, carHotspot)
        assertTrue(carHotspot.isNotBlank())
    }

    @Test
    fun controllerFormattedNoticeStringsEmbedTheirReason() {
        val cases = listOf(
            R.string.notice_display_params_invalid to "屏幕参数不对",
            R.string.notice_config_invalid to "配置不合法",
            R.string.notice_port_unavailable to "找不到能用的端口",
        )
        for ((id, prefix) in cases) {
            val reason = "合成原因-${context.resources.getResourceEntryName(id)}"
            val formatted = context.getString(id, reason)
            assertTrue(formatted.startsWith(prefix), formatted)
            assertTrue(reason in formatted, "$formatted 应包含传入原因")
            assertFalse("%1\$s" in formatted, "占位符应被替换，实际：$formatted")
        }
    }

    @Test
    fun settingChangedAndCarHotspotBandStringsExist() {
        assertEquals("设置已更改", context.getString(R.string.end_setting_changed))
        assertTrue(context.getString(R.string.end_setting_changed).isNotBlank())
        assertEquals("2.4 GHz", context.getString(R.string.settings_car_hotspot_band_2g))
        assertEquals("5 GHz", context.getString(R.string.settings_car_hotspot_band_5g))
    }

    @Test
    fun audioAndMicTerminologyUsesTrialNotExperiment() {
        assertEquals("声音（试验）", context.getString(R.string.settings_audio))
        assertEquals("调试开关（试验用）", context.getString(R.string.settings_audio_debug_title))
        val micHint = context.getString(R.string.settings_mic_hint)
        assertTrue("（试验）" in micHint, "车机麦克风说明应统一用「试验」：$micHint")
        assertFalse("实验" in micHint, "不应残留「实验」：$micHint")
        val micDenied = context.getString(R.string.mic_permission_denied)
        assertTrue("声音（试验）" in micDenied, "权限提示应指向「声音（试验）」：$micDenied")
        assertFalse("实验" in micDenied, "不应残留「实验」：$micDenied")
    }

    @Test
    fun wifiRestoreCardStringsExist() {
        val ids = listOf(
            R.string.wireless_restore_title,
            R.string.wireless_restore_text,
            R.string.wireless_restore_open_panel,
            R.string.wireless_restore_open_settings,
            R.string.wireless_restore_dismiss,
            R.string.wireless_restore_unavailable,
        )
        for (id in ids) {
            val name = context.resources.getResourceEntryName(id)
            assertTrue(context.getString(id).isNotBlank(), "字符串资源 $name 不能为空")
        }
        assertEquals("车机 WiFi 还关着", context.getString(R.string.wireless_restore_title))
        assertEquals("知道了", context.getString(R.string.wireless_restore_dismiss))
    }
}
