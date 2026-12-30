package io.github.gcbond.openhc.settings

import io.github.gcbond.openhc.platform.media.AudioStreamChoice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 设置快照的纯 Kotlin 部分：默认值与各 Preferences 类的默认一致、委托属性跟随无线快照、copy 不改原对象。
 * SettingsRepository 的后台 SharedPreferences 读写与 StateFlow 发布依赖 Android Context，需仪器化/真机验证。
 */
class SettingsRepositoryTest {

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
            wireless = base.wireless.copy(wiredOnly = true, connectOnBluetooth = false, carHotspotAuto = true),
            audio = base.audio.copy(enabled = false, delayMillis = 100, pcmFallbackRecords = listOf(record)),
        )
        // 新快照字段正确更新。
        assertTrue(updated.loaded)
        assertTrue(updated.wiredOnly)
        assertFalse(updated.connectOnBluetooth)
        assertTrue(updated.wireless.carHotspotAuto)
        assertFalse(updated.audio.enabled)
        assertEquals(100, updated.audio.delayMillis)
        assertEquals(listOf(record), updated.audio.pcmFallbackRecords)
        // 原快照保持不变。
        assertFalse(base.loaded)
        assertFalse(base.wiredOnly)
        assertTrue(base.connectOnBluetooth)
        assertFalse(base.wireless.carHotspotAuto)
        assertTrue(base.audio.enabled)
        assertEquals(0, base.audio.delayMillis)
        assertTrue(base.audio.pcmFallbackRecords.isEmpty())
        assertNotEquals(base, updated)
    }
}
