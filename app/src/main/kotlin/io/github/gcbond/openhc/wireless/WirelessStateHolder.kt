package io.github.gcbond.openhc.wireless

import io.github.gcbond.openhc.platform.media.VideoDecoder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 无线连接状态流的持有者：应用对象一直持有它，界面在无线控制器还没创建时也能读到空闲状态，
 * 只有真正要用无线（开始连接、蓝牙触发、开机静默连接等）时才创建 [WirelessController]，控制器写入同一份状态。
 */
class WirelessStateHolder {
    internal val mutableState = MutableStateFlow(WirelessUiState())
    internal val mutableDecoder = MutableStateFlow<VideoDecoder?>(null)
    internal val mutableTouchResets = MutableStateFlow(0)

    val state: StateFlow<WirelessUiState> = mutableState.asStateFlow()
    val decoder: StateFlow<VideoDecoder?> = mutableDecoder.asStateFlow()
    val touchResets: StateFlow<Int> = mutableTouchResets.asStateFlow()
}
