package io.github.gcbond.openhc.projection

import kotlin.math.abs

/**
 * 投屏视图和本次连接声明给手机的画布是否已经不是同一个宽高比。
 *
 * 方向或可用区域变了，手机仍按旧画布排版；本地只是把旧画面等比缩放，补不出手机的新界面。
 * 宽高比相同、只有分辨率大小不同时不用重连，本地缩放和触摸换算都能处理。
 */
internal object ProjectionGeometry {
    /** 宽高比相对变化达到这个百分比才算变了；避开取整、系统栏一两像素变化。 */
    const val ASPECT_CHANGE_PERCENT = 5

    /** 视图尺寸连续不变这么久再重连：转屏、分屏动画中间会经过多个不完整的尺寸。 */
    const val SETTLE_MILLIS = 800L

    fun aspectChanged(
        viewWidth: Int,
        viewHeight: Int,
        canvasWidth: Int,
        canvasHeight: Int,
    ): Boolean {
        if (viewWidth <= 0 || viewHeight <= 0 || canvasWidth <= 0 || canvasHeight <= 0) return false
        // 交叉相乘比较两个宽高比，避免浮点误差。
        val view = viewWidth.toLong() * canvasHeight
        val canvas = canvasWidth.toLong() * viewHeight
        val larger = maxOf(view, canvas)
        return larger > 0L && abs(view - canvas).toDouble() / larger * 100.0 >= ASPECT_CHANGE_PERCENT
    }
}
