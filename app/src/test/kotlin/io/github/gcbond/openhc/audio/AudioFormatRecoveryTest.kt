package io.github.gcbond.openhc.audio

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gcbond.openhc.core.dmsdp.audio.AudioCodec
import io.github.gcbond.openhc.core.dmsdp.audio.AudioPacket
import io.github.gcbond.openhc.core.dmsdp.audio.AudioRoute
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamInfo
import io.github.gcbond.openhc.core.dmsdp.audio.AudioTransport
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import kotlin.test.assertTrue

/**
 * 异常格式只影响当时那份音频参数，不能把同一个数字会话号以后的新参数也挡掉。
 *
 * 回归旧版问题：以前不支持格式时按 `dataSessionId` 字符串记住，手机换了音频参数或重新请求、
 * 但数字会话号没变就一直静音。现在记忆的是 AudioStreamInfo 对象，新对象要能重新尝试。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AudioFormatRecoveryTest {

    private lateinit var context: Context
    private lateinit var output: AudioOutput

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ShadowLog.clear()
        output = AudioOutput(context, 9) { }
    }

    @After
    fun tearDown() {
        output.close()
    }

    @Test
    fun unsupportedFormatDoesNotBlockNewParametersWithTheSameSessionId() {
        val unsupported = stream("77", bitsPerSample = 24)
        output.onAudioPacket(packet(unsupported))
        assertTrue(
            audioLogs("放不了这次的声音").isNotEmpty(),
            "24 位 PCM 应被跳过并记日志：" + ShadowLog.getLogsForTag("OpenHC-Audio").joinToString("\n") { it.msg },
        )
        assertTrue(audioLogs("建播放器").isEmpty(), "不支持的格式不能建播放器")

        // 数字会话号相同，但手机换了新的参数对象（16 位 PCM）；不能被上一份参数的失败连坐。
        val supported = stream("77", bitsPerSample = 16)
        output.onAudioPacket(packet(supported))
        assertTrue(
            audioLogs("建播放器").isNotEmpty(),
            "同一数字会话号的新 AudioStreamInfo 应能重新开始：" +
                ShadowLog.getLogsForTag("OpenHC-Audio").joinToString("\n") { it.msg },
        )
    }

    private fun stream(id: String, bitsPerSample: Int) = AudioStreamInfo(
        dataSessionId = id,
        sampleRate = 48_000,
        channels = 2,
        bitsPerSample = bitsPerSample,
        requestedCodec = null,
        codec = AudioCodec.PCM,
        transport = AudioTransport.TCP,
        parameters = "",
    )

    private fun packet(info: AudioStreamInfo): AudioPacket {
        val constructor = AudioPacket::class.java.getDeclaredConstructor(AudioStreamInfo::class.java)
            .apply { isAccessible = true }
        val packet = constructor.newInstance(info)
        setField(packet, "codec", AudioCodec.PCM)
        setField(packet, "lane", 0L)
        setField(packet, "route", AudioRoute.MEDIA)
        return packet
    }

    private fun setField(target: Any, name: String, value: Any) {
        val field = target.javaClass.getDeclaredField(name).apply { isAccessible = true }
        field.set(target, value)
    }

    private fun audioLogs(marker: String) =
        ShadowLog.getLogsForTag("OpenHC-Audio").filter { marker in it.msg }
}
