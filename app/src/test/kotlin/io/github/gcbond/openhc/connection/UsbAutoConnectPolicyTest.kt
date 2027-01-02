package io.github.gcbond.openhc.connection

import io.github.gcbond.openhc.platform.usb.UsbPermissionTarget
import io.github.gcbond.openhc.platform.usb.UsbStage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UsbAutoConnectPolicyTest {
    private val phone = UsbPermissionTarget(0x12D1, 0x107D, UsbStage.PHONE)
    private val network = phone.copy(stage = UsbStage.USB_NETWORK)
    private var enabled = true
    private var attachAccepted = false
    private val saved = mutableListOf<String>()

    private fun policy() = UsbAutoConnectPolicy(
        enabled = { enabled },
        attachAccepted = { attachAccepted },
        saved = saved::contains,
        historyEmpty = { saved.isEmpty() },
        save = { saved.add(it) },
    )

    @Test
    fun slowHeadUnitsGetThreeSecondsToRestorePermission() {
        assertEquals(3_000L, UsbAutoConnectPolicy.PERMISSION_GRACE_MS)
    }

    @Test
    fun remembersBothStagesAcrossRestartsWithoutAnActivityLaunch() {
        assertFalse(policy().shouldWait(phone))
        policy().rememberGranted(phone)
        val restarted = policy()
        assertTrue(restarted.shouldWait(phone))
        assertFalse(restarted.shouldWait(network), "USB 网卡与普通手机产品号相同也要分开")
        restarted.rememberGranted(network)
        assertTrue(policy().shouldWait(network))
        assertTrue(policy().shouldWait(phone))
        assertFalse(policy().shouldWait(phone.copy(vendorId = 0x339B)))
        assertFalse(policy().shouldWait(phone.copy(productId = 0x107E)))
        policy().rememberGranted(phone)
        assertEquals(2, saved.size, "重插已记过的手机无需重复写盘")
    }

    @Test
    fun checksSettingsWhenTheDeviceAppearsAndHonorsOldAttachRecords() {
        val waitingForCable = policy()
        assertFalse(waitingForCable.shouldWait(phone))
        attachAccepted = true
        assertTrue(waitingForCable.shouldWait(phone))
        assertTrue(waitingForCable.shouldWait(network))
        enabled = false
        assertFalse(waitingForCable.shouldWait(network))
        waitingForCable.rememberGranted(phone)
        assertFalse(waitingForCable.shouldWait(phone))
        attachAccepted = false
        enabled = true
        assertTrue(waitingForCable.shouldWait(phone))
    }

    @Test
    fun oldAttachRecordDoesNotMakeEveryNewPhoneWaitAfterMigration() {
        val policy = policy()
        policy.rememberGranted(phone)
        attachAccepted = true
        assertFalse(policy.shouldWait(phone.copy(vendorId = 0x339B)), "旧标记不能套到另一台新手机上")
        assertTrue(policy.shouldWait(network), "同一台手机切到 USB 网卡的另一个阶段仍可用旧标记兜底")
    }
}
