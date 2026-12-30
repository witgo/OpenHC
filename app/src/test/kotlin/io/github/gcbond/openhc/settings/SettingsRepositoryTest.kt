package io.github.gcbond.openhc.settings

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gcbond.openhc.platform.media.AudioStreamChoice
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * 设置快照与预加载仓库：默认值与各 Preferences 类的默认一致、委托属性跟随无线快照、copy 不改原对象；
 * Robolectric 下预加载发布快照，后台加载失败时 loaded=true 且 loadError 非空。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsRepositoryTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        for (file in listOf("openhc-wireless", "openhc-audio", "openhc-car-hotspot-auto", "openhc")) {
            context.getSharedPreferences(file, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test
    fun `无线快照默认值与无线设置默认一致`() {
        // WirelessPreferences: wiredOnly=false(20), connectOnBluetooth=true(44), wifiDirect=false(52), carHotspot=false(63)
        // CarHotspotAutoPreferences: enabled=false(13)
        val wireless = WirelessSettingsSnapshot()
        assertFalse(wireless.wiredOnly)
        assertTrue(wireless.connectOnBluetooth)
        assertFalse(wireless.wifiDirect)
        assertFalse(wireless.carHotspot)
        assertFalse(wireless.carHotspotAuto)
    }

    @Test
    fun `声音快照默认值与声音设置默认一致`() {
        // AudioPreferences: enabled=true(27), micEnabled=true(88), micPermissionAsked=false(101),
        // delayMillis=0(50), navigationStream/mediaStream/callStream=AUTO(60/65/70),
        // navigationGainDb=0(83), callQuieterDb=0(75), lowLatency=true(55), pcmFallbackRecords 默认空
        val audio = AudioSettingsSnapshot()
        assertTrue(audio.enabled)
        assertTrue(audio.micEnabled)
        assertFalse(audio.micPermissionAsked)
        assertEquals(0, audio.delayMillis)
        assertEquals(AudioStreamChoice.AUTO, audio.navigationStream)
        assertEquals(0, audio.navigationGainDb)
        assertEquals(AudioStreamChoice.AUTO, audio.mediaStream)
        assertEquals(AudioStreamChoice.AUTO, audio.callStream)
        assertEquals(0, audio.callQuieterDb)
        assertTrue(audio.lowLatency)
        assertTrue(audio.pcmFallbackRecords.isEmpty())
    }

    @Test
    fun `快照初始未加载且持有默认子快照`() {
        val snapshot = SettingsSnapshot()
        assertFalse(snapshot.loaded)
        assertNull(snapshot.loadError)
        assertEquals(WirelessSettingsSnapshot(), snapshot.wireless)
        assertEquals(AudioSettingsSnapshot(), snapshot.audio)
        assertFalse(snapshot.wiredOnly)
        assertTrue(snapshot.connectOnBluetooth)
    }

    @Test
    fun `快照委托属性跟随无线快照的两种取值`() {
        val on = SettingsSnapshot(wireless = WirelessSettingsSnapshot(wiredOnly = true, connectOnBluetooth = false))
        assertTrue(on.wiredOnly)
        assertFalse(on.connectOnBluetooth)

        val off = SettingsSnapshot(wireless = WirelessSettingsSnapshot(wiredOnly = false, connectOnBluetooth = true))
        assertFalse(off.wiredOnly)
        assertTrue(off.connectOnBluetooth)
    }

    @Test
    fun `copy更新字段且不影响原快照`() {
        val base = SettingsSnapshot()
        val record = PcmPhoneRecord(
            key = "00112233aabbccdd",
            name = "合成手机",
            pcmWorked = false,
            failures = 1,
            useAac = true,
            updatedAtMillis = 1_000L,
            lastFailure = "无数据会话",
        )
        // 只改部分字段时，未显式传入的 connectOnBluetooth 保持默认 true。
        assertTrue(base.wireless.copy(wiredOnly = true).connectOnBluetooth)
        val updated = base.copy(
            loaded = true,
            loadError = "合成加载错误",
            wireless = base.wireless.copy(wiredOnly = true, connectOnBluetooth = false, carHotspotAuto = true),
            audio = base.audio.copy(enabled = false, delayMillis = 100, pcmFallbackRecords = listOf(record)),
        )
        // 新快照字段正确更新。
        assertTrue(updated.loaded)
        assertEquals("合成加载错误", updated.loadError)
        assertTrue(updated.wiredOnly)
        assertFalse(updated.connectOnBluetooth)
        assertTrue(updated.wireless.carHotspotAuto)
        assertFalse(updated.audio.enabled)
        assertEquals(100, updated.audio.delayMillis)
        assertEquals(listOf(record), updated.audio.pcmFallbackRecords)
        // 原快照保持不变。
        assertFalse(base.loaded)
        assertNull(base.loadError)
        assertFalse(base.wiredOnly)
        assertTrue(base.connectOnBluetooth)
        assertFalse(base.wireless.carHotspotAuto)
        assertTrue(base.audio.enabled)
        assertEquals(0, base.audio.delayMillis)
        assertTrue(base.audio.pcmFallbackRecords.isEmpty())
        assertNotEquals(base, updated)
    }

    @Test
    fun `预加载成功时快照 loaded 且 loadError 为 null`() {
        val repository = SettingsRepository(context)
        repository.preload()
        await("预加载快照") { repository.state.value.loaded }
        val snapshot = repository.state.value
        assertTrue(snapshot.loaded)
        assertNull(snapshot.loadError)
        assertTrue(snapshot.connectOnBluetooth, "默认快照来自真实 Preferences")
    }

    @Test
    fun `加载失败时发布 loaded 且 loadError 非空`() {
        // 给布尔键写入字符串：后台读 wired_only 时抛 ClassCastException，验证失败也会发布加载完成和原因。
        context.getSharedPreferences("openhc-wireless", Context.MODE_PRIVATE)
            .edit().putString("wired_only", "合成错误").commit()
        val repository = SettingsRepository(context)
        repository.preload()
        await("加载失败快照") { repository.state.value.loaded }
        val snapshot = repository.state.value
        assertTrue(snapshot.loaded)
        val error = assertNotNull(snapshot.loadError)
        assertTrue("ClassCastException" in error, error)
        assertTrue("Boolean" in error, "加载原因要说明读布尔键失败：$error")
        // 失败快照仍保留默认子快照，界面不会因此崩溃。
        assertEquals(WirelessSettingsSnapshot(), snapshot.wireless)
        assertEquals(AudioSettingsSnapshot(), snapshot.audio)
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
