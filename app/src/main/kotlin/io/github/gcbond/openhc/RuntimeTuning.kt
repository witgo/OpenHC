package io.github.gcbond.openhc

/**
 * 有线/无线控制器的运行参数（可整体替换或在测试里传入自定义值）。
 * 协议固定常量不在这里：这里只放会随车型、连接方式或调试需要调整的时序与本地地址。
 */
data class WiredRuntimeConfig(
    /** 车机在 USB 网卡上的地址。 */
    val carIp: String = "192.168.66.150",
    val vpnSessionName: String = "OpenHC",
    /** 执行器收尾后再等这么久才停有线链路，让 TEARDOWN 等最后几个包经 USB 发出去。 */
    val linkDrainMs: Long = 200L,
    /** 停有线会话后等它报结束的上限。 */
    val stopTimeoutMs: Long = 15_000L,
    /** 手机要连续拔下这么久，才自动开始下一次连接。 */
    val replugAbsentMs: Long = 5_000L,
    val gatePollMs: Long = 500L,
    val watchSliceMs: Long = 60_000L,
) {
    init {
        val octets = carIp.split('.')
        require(octets.size == 4 && octets.all { it.toIntOrNull() in 0..255 }) { "carIp 必须是合法 IPv4: $carIp" }
        require(vpnSessionName.isNotBlank()) { "vpnSessionName 不能为空" }
        require(linkDrainMs >= 0 && stopTimeoutMs > 0 && replugAbsentMs > 0 && gatePollMs > 0 && watchSliceMs > 0) {
            "运行参数时序必须为正"
        }
    }
}

/** 经车机本机网络 ADB 执行辅助命令的运行参数（只连本机地址）。 */
data class AdbRuntimeConfig(
    val host: String = "127.0.0.1",
    val port: Int = 5555,
    val connectTimeoutMs: Int = 2_000,
    val handshakeTimeoutMs: Int = 8_000,
    val offerWaitMs: Int = 3_000,
    val approvalTimeoutMs: Long = 60_000L,
    val approvalPollMs: Long = 2_000L,
    val commandTimeoutMs: Int = 20_000,
) {
    init {
        require(host.isNotBlank()) { "ADB 主机不能为空" }
        require(port in 1..65535) { "ADB 端口越界: $port" }
        require(
            connectTimeoutMs > 0 && handshakeTimeoutMs > 0 && offerWaitMs > 0 &&
                approvalTimeoutMs > 0 && approvalPollMs > 0 && commandTimeoutMs > 0,
        ) { "ADB 运行参数超时/轮询间隔必须为正" }
    }
}

data class WirelessRuntimeConfig(
    /** 同一台手机两次车机主动回连之间至少隔这么久。 */
    val reconnectCooldownMs: Long = 60_000L,
    /** 车机主动回连时界面不在前台：带到前台后等这么久再拨。 */
    val surfaceWaitMs: Long = 1_500L,
    /** 声音日志里的连接编号起点：无线的从 1001 起，和有线的 1、2、3… 分开。 */
    val audioIdBase: Int = 1000,
    val watchSliceMs: Long = 60_000L,
) {
    init {
        require(reconnectCooldownMs >= 0 && surfaceWaitMs >= 0 && watchSliceMs > 0) { "无线运行时序必须为非负/正数" }
        require(audioIdBase >= 0) { "audioIdBase 不能为负: $audioIdBase" }
    }
}
