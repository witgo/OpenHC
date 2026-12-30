package io.github.gcbond.openhc

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.settings.SettingsRepository
import io.github.gcbond.openhc.settings.WirelessPreferences
import io.github.gcbond.openhc.wifi.CarHotspotAutoPreferences
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Robolectric 下的 Android 适配行为：SharedPreferences 原子写入、预加载仓库、同步落盘的待关闭记号，
 * 以及内部启动动作的防伪校验。应用用普通 Application，避免拉起 OpenHcApp 的后台线程/服务副作用。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RobolectricAppIntegrationTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        for (file in listOf("openhc-wireless", "openhc-audio", "openhc-car-hotspot-auto", "openhc")) {
            context.getSharedPreferences(file, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test
    fun setWirelessModeWritesBothMutuallyExclusiveKeysTogether() {
        val prefs = WirelessPreferences(context)
        assertFalse(prefs.wifiDirect)
        assertFalse(prefs.carHotspot)
        assertEquals(false, prefs.usesWifiDirect)

        prefs.setWirelessMode(wifiDirect = true, carHotspot = false)
        assertTrue(prefs.wifiDirect)
        assertFalse(prefs.carHotspot)
        assertTrue(prefs.usesWifiDirect)
        val first = context.getSharedPreferences("openhc-wireless", Context.MODE_PRIVATE).all
        assertEquals(true, first["wifi_direct"])
        assertEquals(false, first["car_hotspot"])

        // 反向切换：一次提交里两个键同时翻转，不能残留上一次的组合。
        prefs.setWirelessMode(wifiDirect = false, carHotspot = true)
        assertFalse(prefs.wifiDirect)
        assertTrue(prefs.carHotspot)
        assertFalse(prefs.usesWifiDirect)
        val second = context.getSharedPreferences("openhc-wireless", Context.MODE_PRIVATE).all
        assertEquals(false, second["wifi_direct"])
        assertEquals(true, second["car_hotspot"])
        // 两个开关同时为 true 也原样保存（由设置页保证互斥，这里验证写入函数不做隐式改写）。
        prefs.setWirelessMode(wifiDirect = true, carHotspot = true)
        assertTrue(prefs.wifiDirect && prefs.carHotspot)
    }

    @Test
    fun carHotspotAutoPreferencesPendingIsWrittenSynchronously() {
        val prefs = CarHotspotAutoPreferences(context)
        assertFalse(prefs.enabled)
        assertFalse(prefs.pending)

        prefs.enabled = true
        assertTrue(CarHotspotAutoPreferences(context).enabled)

        prefs.pending = true
        // commit 同步写入：换一个 Context/实例马上能读到，原始文件里也已经落盘。
        assertTrue(CarHotspotAutoPreferences(context).pending)
        assertEquals(true, context.getSharedPreferences("openhc-car-hotspot-auto", Context.MODE_PRIVATE).all["pending"])

        prefs.pending = false
        assertFalse(CarHotspotAutoPreferences(context).pending)
        assertEquals(false, context.getSharedPreferences("openhc-car-hotspot-auto", Context.MODE_PRIVATE).all["pending"])
        // enabled 与 pending 互不影响。
        assertTrue(CarHotspotAutoPreferences(context).enabled)
    }

    @Test
    fun settingsRepositoryPreloadsPreferencesAndPublishesRefreshedSnapshot() {
        val wireless = WirelessPreferences(context)
        wireless.wiredOnly = true
        wireless.connectOnBluetooth = false
        wireless.setWirelessMode(wifiDirect = true, carHotspot = false)
        val hotspot = CarHotspotAutoPreferences(context)
        hotspot.enabled = true
        val audio = AudioPreferences(context)
        audio.enabled = false
        audio.micEnabled = false
        audio.micPermissionAsked = true
        audio.delayMillis = 100
        audio.lowLatency = false
        audio.mediaStream = 3
        audio.navigationStream = 5
        audio.callStream = 9
        audio.callQuieterDb = 8
        audio.navigationGainDb = 6

        val repository = SettingsRepository(context)
        assertFalse(repository.state.value.loaded, "预加载前快照应为未加载")
        repository.preload()
        await("预加载快照") { repository.state.value.loaded }
        val snapshot = repository.state.value
        assertTrue(snapshot.loaded)
        assertNull(snapshot.loadError, "成功加载时不应有加载错误")
        assertTrue(snapshot.wiredOnly)
        assertFalse(snapshot.connectOnBluetooth)
        assertTrue(snapshot.wireless.wifiDirect)
        assertFalse(snapshot.wireless.carHotspot)
        assertTrue(snapshot.wireless.carHotspotAuto)
        assertFalse(snapshot.audio.enabled)
        assertFalse(snapshot.audio.micEnabled)
        assertTrue(snapshot.audio.micPermissionAsked)
        assertEquals(100, snapshot.audio.delayMillis)
        assertFalse(snapshot.audio.lowLatency)
        assertEquals(3, snapshot.audio.mediaStream)
        assertEquals(5, snapshot.audio.navigationStream)
        assertEquals(9, snapshot.audio.callStream)
        assertEquals(8, snapshot.audio.callQuieterDb)
        assertEquals(6, snapshot.audio.navigationGainDb)
        assertTrue(snapshot.audio.pcmFallbackRecords.isEmpty())

        // 修改设置后 refresh：新快照反映新值，旧快照不会原地变化。
        val old = repository.state.value
        wireless.wiredOnly = false
        wireless.connectOnBluetooth = true
        wireless.setWirelessMode(wifiDirect = false, carHotspot = true)
        hotspot.enabled = false
        audio.enabled = true
        repository.refresh()
        await("刷新快照") {
            val s = repository.state.value
            !s.wiredOnly && s.connectOnBluetooth && !s.wireless.wifiDirect && s.wireless.carHotspot &&
                !s.wireless.carHotspotAuto && s.audio.enabled
        }
        val updated = repository.state.value
        assertTrue(old.wiredOnly, "旧快照保持不可变")
        assertFalse(updated.wiredOnly)
        assertTrue(updated.connectOnBluetooth)
        assertFalse(updated.wireless.wifiDirect)
        assertTrue(updated.wireless.carHotspot)
        assertFalse(updated.wireless.carHotspotAuto)
        assertTrue(updated.audio.enabled)
    }

    @Test
    fun internalLaunchRejectsForgedActionsAndAcceptsItsOwnIntent() {
        val action = "io.github.gcbond.openhc.ACTION_BOOT"
        assertFalse(InternalLaunch.isTrusted(null))
        assertFalse(InternalLaunch.isTrusted(Intent(action)))
        assertFalse(InternalLaunch.isTrusted(Intent(action).putExtra("io.github.gcbond.openhc.extra.INTERNAL_TOKEN", "forged")))

        val trusted = InternalLaunch.intent(context, action)
        assertEquals(MainActivity::class.java.name, trusted.component?.className)
        assertEquals(action, trusted.action)
        assertTrue(trusted.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertTrue(InternalLaunch.isTrusted(trusted))
        // 同一个令牌只认本进程生成的那个：改掉 action 但仍带令牌，令牌本身仍有效（动作校验由调用方按 action 分支）。
        assertTrue(InternalLaunch.isTrusted(Intent(trusted)))
        // 复制 Intent 后篡改 token 立刻失效。
        val tampered = Intent(trusted).putExtra("io.github.gcbond.openhc.extra.INTERNAL_TOKEN", "other")
        assertFalse(InternalLaunch.isTrusted(tampered))
        assertNotNull(trusted.getStringExtra("io.github.gcbond.openhc.extra.INTERNAL_TOKEN"))
    }

    private fun await(what: String, timeoutMillis: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(5)
        }
        fail("等待 $what 超时（${timeoutMillis}ms）")
    }
}
