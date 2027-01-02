package io.github.gcbond.openhc.platform.usb

/** 手机切成 USB 网卡后产品号可能不变，两次授权要分开记。这里的记录只用于等系统授权。 */
data class UsbPermissionTarget(val vendorId: Int, val productId: Int, val stage: UsbStage)

/** 在有线工作线程上调用。每次枚举到设备时再查，覆盖先开始等插线、后插手机的情况。 */
interface UsbPermissionHistory {
    fun shouldWait(target: UsbPermissionTarget): Boolean
    fun rememberGranted(target: UsbPermissionTarget)
}

/** 一次枚举只请求一次。系统授权可能晚于接入广播，也可能晚于用户点「允许」的结果广播。 */
internal class UsbPermissionWait(private val deadlineMs: Long) {
    enum class Action { GRANTED, WAIT, REQUEST, PENDING, DENIED }

    private var requested = false

    fun check(nowMs: Long, hasPermission: Boolean, result: Boolean? = null): Action = when {
        hasPermission -> Action.GRANTED
        requested && result == false -> Action.DENIED
        requested -> Action.PENDING
        nowMs < deadlineMs -> Action.WAIT
        else -> {
            requested = true
            Action.REQUEST
        }
    }
}
