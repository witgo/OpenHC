package io.github.gcbond.openhc.connection

import io.github.gcbond.openhc.ControllerService
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.R

/**
 * 有线投屏的前台服务：用户要求连接期间（等插线、连接、投屏、等拔线重插）留在前台，切到后台也不断连。
 * 连接本身由 [ConnectionController] 调度，这里只负责前台状态和通知。
 *
 * 类型是 connectedDevice（安卓 14 起必须声明类型）。安卓 14 起这个类型还要求满足运行时前置条件之一，
 * 本应用靠清单里的 CHANGE_NETWORK_STATE 满足：开始等插线时手机还没插上，还没有 USB 设备授权可用。
 * 起不来（前置条件不满足、安卓 12 起在后台被拒）时报给调度，连接随之结束。
 */
class ConnectionService : ControllerService() {

    private lateinit var controller: ConnectionController
    private val listener = ConnectionController.HostListener { handleControllerChanged() }

    override val tag = "OpenHC-Connection"
    override val channelId = "connection"
    override val notificationId = 1

    override fun bindController() {
        controller = (application as OpenHcApp).connection
        controller.addHostListener(listener)
    }

    override fun unbindController() {
        controller.removeHostListener(listener)
    }

    override fun wantsForegroundNow(): Boolean = controller.wantsForeground

    override fun setServiceInForeground(value: Boolean) {
        controller.serviceInForeground = value
    }

    override fun onControllerStartFailed(message: String) {
        controller.onServiceStartFailed(message)
    }

    override fun onControllerDestroyed() {
        controller.onServiceDestroyed()
    }

    override fun notificationContent(): NotificationContent = when (controller.state.value.phase) {
        Phase.PROJECTING -> NotificationContent(R.string.notification_projecting, R.string.notification_projecting_text)
        Phase.PAIRING -> NotificationContent(R.string.notification_connecting, R.string.notification_pairing_text)
        Phase.CONFIRM_ON_PHONE, Phase.CONNECTING, Phase.WAITING_USB_PERMISSION, Phase.USB_DEBUGGING_ON ->
            NotificationContent(R.string.notification_connecting, R.string.notification_connecting_text)
        Phase.REPLUG_REQUIRED -> NotificationContent(R.string.notification_waiting, R.string.notification_replug_text)
        Phase.STOPPING -> NotificationContent(R.string.notification_waiting, R.string.notification_stopping_text)
        Phase.IDLE, Phase.PREPARING, Phase.WAITING_FOR_PHONE ->
            NotificationContent(R.string.notification_waiting, R.string.notification_waiting_text)
    }
}
