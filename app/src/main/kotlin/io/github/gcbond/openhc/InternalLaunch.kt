package io.github.gcbond.openhc

import android.content.Context
import android.content.Intent
import java.util.UUID

/**
 * 本应用内部拉起 [MainActivity] 的动作防伪。MainActivity 必须导出（桌面启动器要能启动它），
 * 但开机拉起、开机静默连接把界面带到前台这类只有本进程会用的动作，需要额外带一个本次进程随机生成的令牌；
 * 外部应用拿不到令牌，无法用这些动作触发内部流程。
 */
internal object InternalLaunch {
    private const val EXTRA_TOKEN = "io.github.gcbond.openhc.extra.INTERNAL_TOKEN"

    /** 本次进程随机生成，只在内存里，不落盘。 */
    private val token: String = UUID.randomUUID().toString()

    fun isTrusted(intent: Intent?): Boolean =
        intent != null && intent.getStringExtra(EXTRA_TOKEN) == token

    /** 构造带本次进程令牌的内部启动 Intent（带 NEW_TASK，可在非界面上下文启动）。 */
    fun intent(context: Context, action: String): Intent =
        Intent(context, MainActivity::class.java)
            .setAction(action)
            .putExtra(EXTRA_TOKEN, token)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}
