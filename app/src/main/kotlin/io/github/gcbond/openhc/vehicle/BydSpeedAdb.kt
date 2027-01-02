package io.github.gcbond.openhc.vehicle

import android.content.Context
import io.github.gcbond.openhc.AdbRuntimeConfig
import io.github.gcbond.openhc.core.common.adb.AdbClient
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.wifi.LocalAdbRunner
import java.io.BufferedInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale

/** 一次读取车辆总线的结果。没有 ADB 授权、adbd 没开都只是“没读到”，不是异常。 */
enum class BydSpeedStatus { READY, ADB_OFF, NOT_APPROVED, TLS_ONLY, FAILED }

data class BydSpeedReading(
    val status: BydSpeedStatus,
    val kmh: Double? = null,
    /** 读到了 ADB 但结果不对时的简短原因；不包含原始输出。 */
    val detail: String? = null,
)

/** 诊断日志里的简短写法；状态、数值和原因，不含原始回包。 */
internal fun BydSpeedReading.forLog(): String = buildString {
    append(status.name)
    kmh?.let { append("，").append(String.format(Locale.ROOT, "%.1f", it)).append(" km/h") }
    detail?.let { append("（").append(it).append("）") }
}

/** 解析比亚迪 `service call autoservice` 的 Parcel 回包，纯逻辑、可在电脑上测。 */
object BydSpeedReply {
    internal fun words(output: String?): List<Long> {
        val body = output?.substringAfter("Parcel(", "")?.substringBefore('\'') ?: return emptyList()
        return body.trim().split(Regex("\\s+")).mapNotNull { word ->
            word.takeIf { it.length == 8 }?.toLongOrNull(16)
        }
    }

    /**
     * 回包是 `Result: Parcel(异常码 32位浮点位模式 '...')`。异常码必须为 0，第二字的位模式按 IEEE-754 float
     * 解成 km/h；只接受有限、0～300 的值。HiPlay 在宋 Plus / Android 10 上实车用过同一命令。
     */
    fun kmh(output: String?): Double? {
        val words = words(output)
        if (words.size < 2 || words[0] != 0L) return null
        val value = Float.fromBits(words[1].toInt()).toDouble()
        if (!value.isFinite() || value < 0.0 || value > MAX_KMH) return null
        return value
    }

    private const val MAX_KMH = 300.0
}

/**
 * 只读地用本机网络 ADB 读比亚迪轮速。与其他 ADB 功能共用同一把应用 ADB 钥匙；[read] 默认绝不请求授权，
 * 只有用户在设置页明确点“获取 ADB 授权”时才传 [mayAsk]。
 * 命令与 Parcel 解析来自 HiPlay 的 BydWheelSpeed / BydAdbShell（GPL-3.0），按 OpenHC 的 ADB 客户端改写。
 */
internal object BydSpeedAdb {
    /** 比亚迪 autoservice 的轮速通道；返回值是 float km/h。 */
    const val SPEED_COMMAND = "service call autoservice 7 i32 1013 i32 -1807745016"

    /** 与随速监控共用标签，验收时过滤 OpenHC-Speed 就能看到试读、授权和运行状态。 */
    private const val TAG = "OpenHC-Speed"

    /** 会话里每秒轮询用的短超时：ADB 卡住也不能拖住速度线程。 */
    private val POLL_TUNING = AdbRuntimeConfig(
        connectTimeoutMs = 800,
        handshakeTimeoutMs = 1_200,
        commandTimeoutMs = 1_200,
    )

    /** 用户在设置页主动授权时可以按默认等待较久（系统授权框要人点）。 */
    private val ASK_TUNING = AdbRuntimeConfig()

    fun read(context: Context, mayAsk: Boolean = false): BydSpeedReading {
        val app = context.applicationContext ?: context
        val keys = try {
            LocalAdbRunner.loadKeys(app)
        } catch (e: Exception) {
            val failed = BydSpeedReading(BydSpeedStatus.FAILED, detail = "ADB 钥匙不可用")
            if (mayAsk) Log.i(TAG, "设置页读取车辆总线：${failed.forLog()}")
            return failed
        }
        val reading = if (mayAsk) {
            ask(keys, app, ASK_TUNING)
        } else {
            once(keys, app, SPEED_COMMAND, mayAsk = false, tuning = POLL_TUNING)
        }
        // 自动轮询不写这条（状态变化由随速监控记），只有设置页按钮的主动读取才记结果。
        if (mayAsk) Log.i(TAG, "设置页读取车辆总线：${reading.forLog()}")
        return reading
    }

    /** 只用于设置页按钮：车机不认钥匙时发一次公钥让系统弹授权框，等车主点允许后重连确认。 */
    private fun ask(keys: java.security.KeyPair, app: Context, tuning: AdbRuntimeConfig): BydSpeedReading {
        val prompt = open(tuning) ?: return BydSpeedReading(BydSpeedStatus.ADB_OFF)
        try {
            val first = runOn(prompt, keys, SPEED_COMMAND, mayAsk = true, tuning = tuning)
            if (first.status != BydSpeedStatus.NOT_APPROVED) return first
            Log.i(TAG, "已向车机请求 ADB 授权，等待车主点「允许」")
            val deadline = System.currentTimeMillis() + tuning.approvalTimeoutMs
            while (System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(tuning.approvalPollMs)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return BydSpeedReading(BydSpeedStatus.FAILED, detail = "等待授权被中断")
                }
                val result = once(keys, app, SPEED_COMMAND, mayAsk = false, tuning = tuning)
                if (result.status != BydSpeedStatus.NOT_APPROVED) return result
            }
            return BydSpeedReading(BydSpeedStatus.NOT_APPROVED)
        } finally {
            prompt.close()
        }
    }

    private fun once(
        keys: java.security.KeyPair,
        app: Context,
        command: String,
        mayAsk: Boolean,
        tuning: AdbRuntimeConfig,
    ): BydSpeedReading {
        val socket = open(tuning) ?: return BydSpeedReading(BydSpeedStatus.ADB_OFF)
        return socket.use { runOn(it, keys, command, mayAsk, tuning) }
    }

    private fun open(tuning: AdbRuntimeConfig): Socket? {
        val socket = Socket()
        return try {
            socket.connect(
                InetSocketAddress(InetAddress.getByName(tuning.host), tuning.port),
                tuning.connectTimeoutMs,
            )
            socket
        } catch (e: IOException) {
            socket.close()
            null
        } catch (e: RuntimeException) {
            socket.close()
            null
        }
    }

    private fun runOn(
        socket: Socket,
        keys: java.security.KeyPair,
        command: String,
        mayAsk: Boolean,
        tuning: AdbRuntimeConfig,
    ): BydSpeedReading = try {
        socket.tcpNoDelay = true
        socket.soTimeout = tuning.handshakeTimeoutMs
        val client = AdbClient(
            BufferedInputStream(socket.getInputStream()),
            socket.getOutputStream(),
            keys,
            "OpenHC",
        )
        when (client.connect(mayAsk)) {
            AdbClient.Access.READY -> {
                socket.soTimeout = tuning.commandTimeoutMs
                val kmh = BydSpeedReply.kmh(client.shell(command))
                BydSpeedReading(BydSpeedStatus.READY, kmh, if (kmh == null) "输出里没有可用的轮速" else null)
            }
            AdbClient.Access.NOT_APPROVED -> BydSpeedReading(BydSpeedStatus.NOT_APPROVED)
            AdbClient.Access.TLS_ONLY -> BydSpeedReading(BydSpeedStatus.TLS_ONLY)
            AdbClient.Access.FAILED -> BydSpeedReading(BydSpeedStatus.FAILED)
        }
    } catch (e: IOException) {
        BydSpeedReading(BydSpeedStatus.FAILED, detail = e.javaClass.simpleName)
    } catch (e: RuntimeException) {
        BydSpeedReading(BydSpeedStatus.FAILED, detail = e.javaClass.simpleName)
    }
}
