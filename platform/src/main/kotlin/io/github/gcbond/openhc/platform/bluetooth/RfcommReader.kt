package io.github.gcbond.openhc.platform.bluetooth

import java.io.IOException
import java.io.InputStream

/**
 * RFCOMM 连接上的读循环。和安卓的 BluetoothSocket 分开，方便直接测异常路径；
 * [RfcommServer] 负责把回调接到连接事件和收尾上。
 */
internal object RfcommReader {
    interface Sink {
        fun isClosed(): Boolean
        fun onClosed()
        fun onData(bytes: ByteArray)
        fun onError(message: String)
    }

    fun pump(openInput: () -> InputStream, bufferSize: Int, sink: Sink) {
        try {
            val input = openInput()
            val buffer = ByteArray(bufferSize)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) {
                    if (!sink.isClosed()) sink.onClosed()
                    return
                }
                if (n > 0 && !sink.isClosed()) sink.onData(buffer.copyOf(n))
            }
        } catch (e: IOException) {
            if (sink.isClosed()) return
            // 对端关闭时安卓的蓝牙 socket 不返回 -1，而是抛出带「read return: -1」的异常。
            if (e.message?.contains(PEER_CLOSED_TEXT) == true) sink.onClosed() else sink.onError("读失败：${describe(e)}")
        } catch (e: RuntimeException) {
            // 部分车机的 BluetoothSocket 会从 inputStream/read 抛 NPE 等运行时异常；按读失败收尾，不能让线程崩掉。
            if (!sink.isClosed()) sink.onError("读失败：${describe(e)}")
        }
    }

    private const val PEER_CLOSED_TEXT = "read return: -1"

    private fun describe(e: Throwable): String = e.javaClass.simpleName + (e.message?.let { "：$it" } ?: "")
}
