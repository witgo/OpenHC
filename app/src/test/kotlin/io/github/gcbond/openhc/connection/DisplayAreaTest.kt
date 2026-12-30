package io.github.gcbond.openhc.connection

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gcbond.openhc.settings.AppSettings
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * 实测投屏区域的内存缓存（[DisplayArea]）：布局反复回调且尺寸相同时不再重写设置；尺寸变化会更新缓存和设置。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DisplayAreaTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("openhc-settings", Context.MODE_PRIVATE).edit().clear().commit()
        resetCache()
    }

    @After
    fun tearDown() {
        resetCache()
        context.getSharedPreferences("openhc-settings", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun repeatedSameWindowAreaDoesNotRewriteSettingsAndSizeChangeUpdates() {
        val screen = DeviceInfo.screen(context)
        assertNull(AppSettings(context).windowArea, "前置条件：没有旧值")

        DisplayArea.onWindowArea(context, 1680, 1080)
        val first = WindowArea(1680, 1080, screen.width, screen.height)
        assertEquals(first.encode(), AppSettings(context).windowArea)
        assertEquals(first, cachedWindowArea())

        // 外部改了落盘值后，再回调同样的窗口尺寸：命中缓存直接返回，不重写设置。
        val external = WindowArea(100, 100, screen.width, screen.height)
        AppSettings(context).windowArea = external.encode()
        DisplayArea.onWindowArea(context, 1680, 1080)
        assertEquals(external.encode(), AppSettings(context).windowArea, "反复相同布局不应重写设置")

        // 尺寸变化：缓存和设置一起更新。
        DisplayArea.onWindowArea(context, 1600, 1080)
        val changed = WindowArea(1600, 1080, screen.width, screen.height)
        assertEquals(changed.encode(), AppSettings(context).windowArea)
        assertEquals(changed, cachedWindowArea())
    }

    @Test
    fun repeatedSameProjectionAreaDoesNotRewriteSettingsAndSizeChangeUpdates() {
        val screen = DeviceInfo.screen(context)
        val window = WindowArea(1680, 1080, screen.width, screen.height)
        DisplayArea.onWindowArea(context, window.width, window.height)
        assertNull(AppSettings(context).projectionArea, "前置条件：没有旧值")

        DisplayArea.onProjectionArea(context, 1600, 980, fullScreen = true)
        val first = ProjectionArea(1600, 980, true, screen.width, screen.height, window)
        assertEquals(first.encode(), AppSettings(context).projectionArea)
        assertEquals(first, cachedProjectionArea())

        val external = ProjectionArea(100, 100, true, screen.width, screen.height, window)
        AppSettings(context).projectionArea = external.encode()
        DisplayArea.onProjectionArea(context, 1600, 980, fullScreen = true)
        assertEquals(external.encode(), AppSettings(context).projectionArea, "反复相同布局不应重写设置")

        DisplayArea.onProjectionArea(context, 1500, 980, fullScreen = false)
        val changed = ProjectionArea(1500, 980, false, screen.width, screen.height, window)
        assertEquals(changed.encode(), AppSettings(context).projectionArea)
        assertEquals(changed, cachedProjectionArea())
    }

    private fun resetCache() {
        DisplayArea::class.java.getDeclaredField("cachedWindowArea").apply { isAccessible = true }.set(DisplayArea, null)
        DisplayArea::class.java.getDeclaredField("cachedProjectionArea").apply { isAccessible = true }.set(DisplayArea, null)
    }

    private fun cachedWindowArea(): WindowArea? =
        DisplayArea::class.java.getDeclaredField("cachedWindowArea").apply { isAccessible = true }.get(DisplayArea) as WindowArea?

    private fun cachedProjectionArea(): ProjectionArea? =
        DisplayArea::class.java.getDeclaredField("cachedProjectionArea").apply { isAccessible = true }.get(DisplayArea) as ProjectionArea?
}
