package io.github.gcbond.openhc.platform.wifi

/**
 * Wi-Fi Direct 建组失败是不是“Android 在等用户确认关掉车机热点”。
 *
 * Android 13 起系统可以为了建直连组询问是否关闭另一个 Wi-Fi 角色（车机自带热点），用户没回应前
 * `createGroup` 返回 BUSY。这样的 BUSY 不能换频点再问一遍：每换一个频点就会再弹一次确认框。
 * 驱动自己快速拒绝的 BUSY 没有弹框，仍应继续试下一个频点。
 *
 * 用“回调耗时”区分：要人等确认的通常超过 1 秒，驱动直接拒绝则很快。这个阈值来自 HiPlay 在真机上的
 * 经验，不是系统给的原因码；所以只有系统版本、BUSY、热点确实开着、耗时四条同时满足才停止重试，
 * 任何一条不确定都保持原来的换频点行为。
 */
object P2pHotspotConflict {
    const val PROMPT_REPLY_MILLIS = 1_000L
    private const val ANDROID_13 = 33

    fun isPrompt(sdkInt: Int, hotspotEnabled: Boolean?, busy: Boolean, replyMillis: Long): Boolean =
        sdkInt >= ANDROID_13 && hotspotEnabled == true && busy && replyMillis >= PROMPT_REPLY_MILLIS
}
