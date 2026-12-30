package io.github.gcbond.openhc.wireless

import io.github.gcbond.openhc.ControllerService
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.R

/**
 * 无线投屏的前台服务：有连接期间（等扫码、连接、投屏）留在前台，切到后台也不断。连接本身由 [WirelessController] 调度，
 * 这里只负责前台状态和通知。
 *
 * 类型是 connectedDevice。安卓 14 起这个类型要满足运行时前置条件之一：本应用有清单里的 CHANGE_NETWORK_STATE，
 * 无线开始前也已拿到蓝牙运行时权限（安卓 12 起）。
 */
class WirelessService : ControllerService() {

    private lateinit var controller: WirelessController
    private val listener = WirelessController.HostListener { handleControllerChanged() }

    override val tag = "OpenHC-Wireless"
    override val channelId = "connection"
    override val notificationId = 2

    override fun bindController() {
        controller = (application as OpenHcApp).wireless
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

    override fun notificationContent(): NotificationContent {
        val state = controller.state.value
        return when (state.phase) {
            WirelessPhase.PROJECTING ->
                NotificationContent(R.string.notification_projecting, R.string.notification_projecting_text)
            WirelessPhase.CONNECTING ->
                NotificationContent(R.string.wireless_notification_connecting, R.string.notification_connecting_text)
            WirelessPhase.STOPPING ->
                NotificationContent(R.string.wireless_notification_waiting, R.string.notification_stopping_text)
            WirelessPhase.IDLE, WirelessPhase.PREPARING, WirelessPhase.WAITING_FOR_SCAN ->
                if (state.autoReconnect) {
                    NotificationContent(R.string.wireless_notification_waiting, R.string.wireless_auto_notification_text)
                } else {
                    NotificationContent(R.string.wireless_notification_waiting, R.string.wireless_notification_scan_text)
                }
        }
    }
}
