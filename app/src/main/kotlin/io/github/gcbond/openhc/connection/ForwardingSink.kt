package io.github.gcbond.openhc.connection

import io.github.gcbond.openhc.core.hisight.AccessUnit
import io.github.gcbond.openhc.core.hisight.AccessUnitSink

/**
 * 视频回调的转接：解码器要等协商出参数才建，建好前到的帧丢掉（第一帧总在 PLAY 之后）。
 * 有线、无线控制器共用。
 */
internal class ForwardingSink : AccessUnitSink {
    @Volatile
    var target: AccessUnitSink? = null

    override fun onAccessUnit(unit: AccessUnit) {
        target?.onAccessUnit(unit)
    }

    override fun onVideoSuppressed() {
        target?.onVideoSuppressed()
    }
}
