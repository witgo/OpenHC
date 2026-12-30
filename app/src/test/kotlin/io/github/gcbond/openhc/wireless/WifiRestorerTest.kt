package io.github.gcbond.openhc.wireless

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import io.github.gcbond.openhc.core.common.diag.LogLimiter
import io.github.gcbond.openhc.platform.wifi.LocalHotspotOwner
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
import kotlin.test.assertTrue

/**
 * 「退出后恢复车机 WiFi」的可观察状态：安卓 10 起应用打不开 WiFi，最后一次复查仍关着时
 * [WifiRestorer.needsUser] 发布 true（界面据此显示 WifiRestoreCard）；WiFi 恢复或点「知道了」后收起。
 * 热点被顶掉的记号（[LocalHotspotOwner.stationWasOnBeforeHotspot]）只在复查了结时清掉。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WifiRestorerTest {

    private lateinit var context: Context
    private lateinit var owner: LocalHotspotOwner

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val wifi = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
        shadowOf(wifi).setWifiState(WifiManager.WIFI_STATE_DISABLED)
        owner = LocalHotspotOwner.get(context)
        setStationNote(owner, true)
    }

    @After
    fun tearDown() {
        shadowOf(Looper.getMainLooper()).idle()
        setStationNote(owner, false)
        setOwnerInstance(null)
    }

    @Test
    fun lastCheckPublishesNeedsUserAndDismissAndWifiEnabledHideIt() {
        val logs = ArrayList<String>()
        val restorer = WifiRestorer(context, Handler(Looper.getMainLooper()), { true }) { logs += it }
        assertFalse(restorer.needsUser.value)
        restorer.onConnectionOver(userStopped = true, id = 1)
        assertEquals(1, logs.size, logs.joinToString("\n"))
        assertTrue(logs.single().startsWith("第 1 次无线连接 "), "连接结束日志带本次连接编号：${logs.single()}")
        assertTrue("连接结束（用户停止）" in logs.single())
        assertTrue(owner.stationWasOnBeforeHotspot, "连接结束时记号还在")
        assertFalse(restorer.needsUser.value, "刚排复查时不提示")

        // 前两次复查（2 秒、5 秒）安卓 10 起继续等系统自己恢复，不提示、也不清记号。
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2_000))
        assertFalse(restorer.needsUser.value)
        assertTrue(owner.stationWasOnBeforeHotspot)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(3_000))
        assertFalse(restorer.needsUser.value)
        assertTrue(owner.stationWasOnBeforeHotspot)

        // 最后一次复查（9 秒）仍关着：提示车主，并清掉「WiFi 被顶掉」的记号。
        // 同类日志 2 秒限频按真实时钟算，这里让限频窗口过期，确认最后一次复查的日志带连接编号写出。
        expireLogLimiter(restorer)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(4_000))
        assertTrue(restorer.needsUser.value, "最后一次复查仍关着要提示车主")
        assertFalse(owner.stationWasOnBeforeHotspot)
        assertTrue(
            logs.any { it.startsWith("第 1 次无线连接 ") && "提示车主" in it },
            "最后一次复查的日志要带连接编号：${logs.joinToString("\n")}",
        )

        // 车机 WiFi 被打开（系统广播）：提示自动收起。
        context.sendBroadcast(
            Intent(WifiManager.WIFI_STATE_CHANGED_ACTION)
                .putExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_ENABLED),
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(restorer.needsUser.value, "车机 WiFi 打开后自动收起提示")

        // 再次进入提示状态后，车主点「知道了」也能收起。
        setStationNote(owner, true)
        restorer.onConnectionOver(userStopped = true, id = 2)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(9_000))
        assertTrue(restorer.needsUser.value)
        restorer.dismiss()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(restorer.needsUser.value, "点「知道了」后收起提示")
    }

    @Test
    fun hotspotRequestedCancelsPendingChecksWithoutClearingStationNote() {
        val logs = ArrayList<String>()
        val restorer = WifiRestorer(context, Handler(Looper.getMainLooper()), { true }) { logs += it }
        restorer.onConnectionOver(userStopped = false, id = 5)
        assertEquals(1, logs.size, logs.joinToString("\n"))
        assertTrue(logs.single().startsWith("第 5 次无线连接 "))
        assertTrue("连接结束（连接自己结束）" in logs.single())

        // 2 秒限频内的同类日志被抑制，不再写出「取消复查」。
        restorer.onHotspotRequested()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, logs.size, "2 秒内同类日志应被抑制：${logs.joinToString("\n")}")
        assertFalse(logs.any { "取消复查" in it })

        // 限频窗口过后放行；之前被抑制的 1 条要在日志里说明。
        expireLogLimiter(restorer)
        restorer.onConnectionOver(userStopped = false, id = 6)
        assertEquals(2, logs.size, logs.joinToString("\n"))
        assertTrue(logs[1].startsWith("第 6 次无线连接 "), logs[1])
        assertTrue("（此前同类日志省略 1 条）" in logs[1], logs[1])

        expireLogLimiter(restorer)
        restorer.onHotspotRequested()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(3, logs.size, logs.joinToString("\n"))
        assertTrue(logs[2].startsWith("第 6 次无线连接 "), logs[2])
        assertTrue("取消复查" in logs[2], logs[2])

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
        assertFalse(restorer.needsUser.value, "已取消的复查到点也不再执行")
        assertTrue(owner.stationWasOnBeforeHotspot, "取消复查不清理记号，留到下一次连接结束判断")
    }

    /** 让恢复车机 WiFi 的日志限频窗口立即过期（生产按真实时钟限频，测试里不用等 2 秒）。 */
    private fun expireLogLimiter(restorer: WifiRestorer) {
        val limiter = WifiRestorer::class.java.getDeclaredField("logLimiter")
            .apply { isAccessible = true }
            .get(restorer) as LogLimiter
        val buckets = LogLimiter::class.java.getDeclaredField("buckets")
            .apply { isAccessible = true }
            .get(limiter) as Map<*, *>
        for (bucket in buckets.values) {
            bucket!!.javaClass.getDeclaredField("nextAt").apply { isAccessible = true }.setLong(bucket, 0L)
        }
    }

    private fun setStationNote(target: LocalHotspotOwner, value: Boolean) {
        LocalHotspotOwner::class.java.getDeclaredField("stationNote")
            .apply { isAccessible = true }
            .setBoolean(target, value)
    }

    private fun setOwnerInstance(value: LocalHotspotOwner?) {
        LocalHotspotOwner::class.java.getDeclaredField("instance")
            .apply { isAccessible = true }
            .set(null, value)
    }
}
