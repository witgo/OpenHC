package io.github.gcbond.openhc.platform.wifi

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class P2pHotspotConflictTest {
    @Test
    fun onlyAnAndroid13BusyWhileHotspotIsKnownOnAfterTheThresholdStopsRetries() {
        assertTrue(P2pHotspotConflict.isPrompt(33, true, true, 1_000))
        assertTrue(P2pHotspotConflict.isPrompt(34, true, true, 3_500))
        assertFalse(P2pHotspotConflict.isPrompt(33, true, true, 999), "快速拒绝继续换频点")
        assertFalse(P2pHotspotConflict.isPrompt(32, true, true, 5_000), "安卓 10 不参与")
        assertFalse(P2pHotspotConflict.isPrompt(33, false, true, 5_000), "热点没开")
        assertFalse(P2pHotspotConflict.isPrompt(33, null, true, 5_000), "热点状态未知不能阻止重试")
        assertFalse(P2pHotspotConflict.isPrompt(33, true, false, 5_000), "不是 BUSY")
        assertFalse(P2pHotspotConflict.isPrompt(33, true, true, 0))
    }
}
