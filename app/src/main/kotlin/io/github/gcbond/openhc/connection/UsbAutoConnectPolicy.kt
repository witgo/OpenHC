package io.github.gcbond.openhc.connection

import io.github.gcbond.openhc.platform.usb.UsbPermissionHistory
import io.github.gcbond.openhc.platform.usb.UsbPermissionTarget
import io.github.gcbond.openhc.platform.usb.UsbStage

/**
 * 只记系统确认过的 USB 设备类型和阶段，不存序列号，也不用拔插后会变的设备路径。
 * 同型号手机可能共用这个等待提示。能不能访问当前设备，始终由系统决定。
 *
 * 旧版只记「插线拉起过」（[attachAccepted]），没有设备类型。它只在新记录表为空时用于首次迁移；
 * 一旦有了新记录，就只对已知厂商/产品型号的另一个阶段兜底，避免旧标记让每台新手机都白等 3 秒。
 */
internal class UsbAutoConnectPolicy(
    private val enabled: () -> Boolean,
    private val attachAccepted: () -> Boolean,
    private val saved: (String) -> Boolean,
    private val historyEmpty: () -> Boolean,
    private val save: (String) -> Unit,
) : UsbPermissionHistory {
    override fun shouldWait(target: UsbPermissionTarget): Boolean =
        enabled() && (saved(key(target)) || (attachAccepted() && legacyApplies(target)))

    override fun rememberGranted(target: UsbPermissionTarget) {
        val key = key(target)
        if (!saved(key)) save(key)
    }

    private fun key(target: UsbPermissionTarget) = "${target.vendorId}:${target.productId}:${target.stage.name}"

    /** 旧版标记没有设备型号：只有首次迁移，或这型号另一个阶段已经有新记录时才沿用。 */
    private fun legacyApplies(target: UsbPermissionTarget): Boolean =
        historyEmpty() || UsbStage.entries.any { stage -> saved(key(target.copy(stage = stage))) }

    companion object {
        const val PERMISSION_GRACE_MS = 3_000L
    }
}
