package io.github.gcbond.openhc.platform.bluetooth

import java.io.IOException
import java.io.InputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** RFCOMM 读循环的异常路径：坏掉的蓝牙 socket 不能把读线程带崩。 */
class RfcommReaderTest {

    private class Sink(private val closedFlag: Boolean = false) : RfcommReader.Sink {
        val data = ArrayList<String>()
        var closed = 0
        var errors = ArrayList<String>()

        override fun isClosed(): Boolean = closedFlag
        override fun onClosed() {
            closed++
        }

        override fun onData(bytes: ByteArray) {
            data += String(bytes)
        }

        override fun onError(message: String) {
            errors += message
        }
    }

    private fun input(block: (ByteArray) -> Int) = object : InputStream() {
        override fun read(): Int = error("只该用数组 read")
        override fun read(b: ByteArray): Int = block(b)
    }

    @Test
    fun readsDataAndReportsNormalEndOfStream() {
        var calls = 0
        val sink = Sink()
        RfcommReader.pump(
            openInput = {
                input { b ->
                    if (calls++ == 0) {
                        b[0] = 'O'.code.toByte()
                        b[1] = 'K'.code.toByte()
                        2
                    } else {
                        -1
                    }
                }
            },
            bufferSize = 8,
            sink = sink,
        )
        assertEquals(listOf("OK"), sink.data)
        assertEquals(1, sink.closed)
        assertTrue(sink.errors.isEmpty())
    }

    @Test
    fun peerClosedTextIsReportedAsClosedNotEmptyError() {
        val sink = Sink()
        RfcommReader.pump(
            openInput = { input { throw IOException("read return: -1") } },
            bufferSize = 8,
            sink = sink,
        )
        assertEquals(1, sink.closed)
        assertTrue(sink.errors.isEmpty())
    }

    @Test
    fun ioErrorIsReportedAsReadFailure() {
        val sink = Sink()
        RfcommReader.pump(
            openInput = { input { throw IOException("boom") } },
            bufferSize = 8,
            sink = sink,
        )
        assertEquals(0, sink.closed)
        assertEquals(listOf("读失败：IOException：boom"), sink.errors)
    }

    @Test
    fun runtimeExceptionWhileOpeningInputDoesNotEscape() {
        val sink = Sink()
        RfcommReader.pump(
            openInput = { throw NullPointerException("no input stream") },
            bufferSize = 8,
            sink = sink,
        )
        assertEquals(0, sink.closed)
        assertEquals(listOf("读失败：NullPointerException：no input stream"), sink.errors)
    }

    @Test
    fun runtimeExceptionWhileReadingDoesNotEscape() {
        val sink = Sink()
        RfcommReader.pump(
            openInput = { input { throw NullPointerException("read failed") } },
            bufferSize = 8,
            sink = sink,
        )
        assertEquals(0, sink.closed)
        assertEquals(listOf("读失败：NullPointerException：read failed"), sink.errors)
    }

    @Test
    fun alreadyClosedConnectionDoesNotReportCallbacks() {
        val sink = Sink(closedFlag = true)
        RfcommReader.pump(
            openInput = { input { throw NullPointerException("late failure") } },
            bufferSize = 8,
            sink = sink,
        )
        assertEquals(0, sink.closed)
        assertTrue(sink.errors.isEmpty())
    }
}
