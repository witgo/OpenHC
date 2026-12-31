package io.github.gcbond.openhc.projection

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gcbond.openhc.connection.DisplayArea
import io.github.gcbond.openhc.core.common.diag.LogLimiter
import io.github.gcbond.openhc.settings.AppSettings
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 投屏视图尺寸变化日志限频（[ProjectionView.onSizeChanged]）：500 毫秒内同类日志只记一条，放行时附省略条数；
 * 实测投屏区域的设置仍按真实尺寸更新。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ProjectionViewTest {

    private lateinit var context: Context
    private lateinit var view: ProjectionView

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("openhc-settings", Context.MODE_PRIVATE).edit().clear().commit()
        resetDisplayAreaCache()
        ShadowLog.clear()
        view = ProjectionView(context)
    }

    @After
    fun tearDown() {
        resetDisplayAreaCache()
        context.getSharedPreferences("openhc-settings", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun sizeChangesAreLoggedWithThrottleAndSuppressedCount() {
        invokeOnSizeChanged(200, 100, 0, 0)
        invokeOnSizeChanged(200, 100, 0, 0)
        val first = sizeLogs()
        assertEquals(1, first.size, "相同尺寸反复回调 500 毫秒内只记一条：${first.joinToString("\n") { it.msg }}")
        assertTrue("投屏区域 200x100" in first.single().msg)
        assertFalse("省略" in first.single().msg, "首次放行没有省略说明")
        assertTrue(AppSettings(context).projectionArea!!.startsWith("200,100,true,"), AppSettings(context).projectionArea)

        // 尺寸变化仍更新实测区域；限频窗口过期后放行，附上被抑制的 1 条。
        expireLimiter()
        invokeOnSizeChanged(300, 100, 200, 0)
        val logs = sizeLogs()
        assertEquals(2, logs.size, logs.joinToString("\n") { it.msg })
        assertTrue("投屏区域 300x100" in logs.last().msg)
        assertTrue("（此前同类日志省略 1 条）" in logs.last().msg, logs.last().msg)
        assertTrue(AppSettings(context).projectionArea!!.startsWith("300,100,true,"), AppSettings(context).projectionArea)
    }

    @Test
    fun areaChangesReachListenerEvenWhenTheLogIsThrottledAndFloatingIsSilent() {
        val areas = ArrayList<Pair<Int, Int>>()
        view.onAreaChanged = { width, height -> areas += width to height }

        invokeOnSizeChanged(200, 100, 0, 0)
        invokeOnSizeChanged(300, 100, 200, 0)
        assertEquals(listOf(200 to 100, 300 to 100), areas, "日志限频不能吞掉重新协商需要的尺寸变化")

        view.floating = true
        invokeOnSizeChanged(400, 100, 300, 0)
        assertEquals(listOf(200 to 100, 300 to 100), areas, "悬浮小窗的尺寸不能触发整屏画布重连")
    }

    private fun invokeOnSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        val method = ProjectionView::class.java.getDeclaredMethod(
            "onSizeChanged",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        method.isAccessible = true
        method.invoke(view, width, height, oldWidth, oldHeight)
    }

    private fun sizeLogs() =
        ShadowLog.getLogsForTag("OpenHC-Projection").filter { "投屏区域" in it.msg }

    private fun expireLimiter() {
        val limiter = ProjectionView::class.java.getDeclaredField("sizeLogLimiter")
            .apply { isAccessible = true }
            .get(view) as LogLimiter
        val buckets = LogLimiter::class.java.getDeclaredField("buckets")
            .apply { isAccessible = true }
            .get(limiter) as Map<*, *>
        for (bucket in buckets.values) {
            bucket!!.javaClass.getDeclaredField("nextAt").apply { isAccessible = true }.setLong(bucket, 0L)
        }
    }

    private fun resetDisplayAreaCache() {
        DisplayArea::class.java.getDeclaredField("cachedWindowArea").apply { isAccessible = true }.set(DisplayArea, null)
        DisplayArea::class.java.getDeclaredField("cachedProjectionArea").apply { isAccessible = true }.set(DisplayArea, null)
    }
}
