package io.github.gcbond.openhc.platform.usb

import io.github.gcbond.openhc.platform.usb.UsbPermissionWait.Action
import kotlin.test.Test
import kotlin.test.assertEquals

class UsbPermissionWaitTest {
    @Test
    fun availablePermissionIsUsedImmediatelyEvenAtTheDeadline() {
        for (at in listOf(0L, 50L, 800L, 2_950L, 3_000L, 3_050L)) {
            val wait = UsbPermissionWait(3_000)
            for (t in 0L until minOf(at, 3_000L) step 50L) {
                assertEquals(Action.WAIT, wait.check(t, false))
            }
            assertEquals(Action.GRANTED, wait.check(at, true))
        }
    }

    @Test
    fun oneRequestOnlyWhenAndroidHasNotRestoredAccess() {
        val wait = UsbPermissionWait(3_000)
        assertEquals(Action.WAIT, wait.check(800, false))
        assertEquals(Action.WAIT, wait.check(2_999, false))
        assertEquals(Action.REQUEST, wait.check(3_000, false))
        assertEquals(Action.PENDING, wait.check(4_000, false))
        assertEquals(Action.DENIED, wait.check(4_250, false, result = false))
    }

    @Test
    fun anAllowBroadcastAloneNeverGrantsAccessOrOpensAnotherDialog() {
        val wait = UsbPermissionWait(0)
        assertEquals(Action.REQUEST, wait.check(0, false))
        assertEquals(Action.PENDING, wait.check(500, false, result = true))
        assertEquals(Action.PENDING, wait.check(1_500, false))
        assertEquals(Action.GRANTED, wait.check(2_500, true))
    }

    @Test
    fun aLateBroadcastFromAnotherRequestDoesNotShortenTheGracePeriod() {
        val wait = UsbPermissionWait(4_000)
        assertEquals(Action.WAIT, wait.check(1_500, false, result = false))
        assertEquals(Action.WAIT, wait.check(2_000, false, result = true))
        assertEquals(Action.GRANTED, wait.check(3_000, true))
    }
}
