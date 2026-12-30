package io.github.gcbond.openhc

import android.Manifest
import android.app.Notification
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.gcbond.openhc.platform.log.Log

/**
 * 有线/无线前台服务的公共部分：连接期间的保活、通知渠道和通知内容更新。
 * 连接本身由各自控制器调度，子类只提供控制器绑定和状态到通知的映射。
 */
abstract class ControllerService : Service() {

    protected abstract val tag: String
    protected abstract val channelId: String
    protected abstract val notificationId: Int

    protected abstract fun bindController()

    protected abstract fun unbindController()

    /** 调度是否要求留在前台。 */
    protected abstract fun wantsForegroundNow(): Boolean

    /** 同步调度记录的前台服务是否真的在前台。 */
    protected abstract fun setServiceInForeground(value: Boolean)

    /** 前台服务起不来，请调度处理当前连接。 */
    protected abstract fun onControllerStartFailed(message: String)

    /** 前台服务不是自己要退出、却被系统销毁了。 */
    protected abstract fun onControllerDestroyed()

    protected abstract fun notificationContent(): NotificationContent

    private var inForeground = false
    private var lastStartId = 0

    /** 自己要退出（调度不再要求前台）：销毁时不用再通知调度。 */
    private var leaving = false
    private var lastNotification: NotificationContent? = null

    override fun onCreate() {
        super.onCreate()
        bindController()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        leaving = false
        // 用 startForegroundService 起的服务必须尽快进前台，哪怕马上就要退出。
        if (!enterForeground()) return START_NOT_STICKY
        if (!wantsForegroundNow()) leave()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        unbindController()
        if (inForeground) setServiceInForeground(false)
        if (!leaving) onControllerDestroyed()
        super.onDestroy()
    }

    /** 控制器状态变化时由子类监听器转来：需要时刷新通知或退出前台。 */
    protected fun handleControllerChanged() {
        if (!wantsForegroundNow()) {
            leave()
            return
        }
        if (!inForeground) return
        val content = notificationContent()
        if (content == lastNotification) return
        lastNotification = content
        // 安卓 13 起没有通知权限时通知不显示，前台服务照常运行。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        ) {
            try {
                NotificationManagerCompat.from(this).notify(notificationId, buildNotification(content))
            } catch (e: SecurityException) {
                Log.w(tag, "更新通知失败：${e.message}")
            }
        }
    }

    private fun enterForeground(): Boolean {
        val content = notificationContent()
        return try {
            ServiceCompat.startForeground(this, notificationId, buildNotification(content), foregroundType())
            inForeground = true
            setServiceInForeground(true)
            lastNotification = content
            true
        } catch (e: RuntimeException) {
            // 安卓 12 起后台启动被拒（ForegroundServiceStartNotAllowedException）、安卓 14 起前置条件不满足（SecurityException）。
            Log.e(tag, "进不了前台", e)
            onControllerStartFailed("${e.javaClass.simpleName}：${e.message}")
            leaving = true
            stopSelf(lastStartId)
            false
        }
    }

    private fun leave() {
        if (leaving) return
        leaving = true
        if (inForeground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            inForeground = false
            setServiceInForeground(false)
        }
        // 只在没有更新的启动请求时才真的停：调度刚放手又马上要求前台时，新的请求还排在后面。
        stopSelf(lastStartId)
    }

    private fun createChannel() {
        val channel = NotificationChannelCompat.Builder(channelId, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(getString(R.string.notification_channel_name))
            .setShowBadge(false)
            .build()
        NotificationManagerCompat.from(this).createNotificationChannel(channel)
    }

    private fun buildNotification(content: NotificationContent): Notification =
        NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(content.title))
            .setContentText(getString(content.text))
            .setContentIntent(AppIntents.openApp(this))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()

    private fun foregroundType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0

    /** 通知显示的两行文字（字符串资源 id）。 */
    data class NotificationContent(val title: Int, val text: Int)
}
