package io.github.gcbond.openhc.audio

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gcbond.openhc.core.dmsdp.audio.AudioCodec
import io.github.gcbond.openhc.core.dmsdp.audio.AudioPacket
import io.github.gcbond.openhc.core.dmsdp.audio.AudioRoute
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamInfo
import io.github.gcbond.openhc.core.dmsdp.audio.AudioTransport
import io.github.gcbond.openhc.settings.AudioPreferences
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import kotlin.test.assertTrue

/** 5 GHz 直连按设置取声音垫底，其它无线方式保持 300ms。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AudioOutputDirectCushionTest {
    private lateinit var context: Context
    private val opened = ArrayList<AudioOutput>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("openhc-audio", Context.MODE_PRIVATE).edit().clear().commit()
        ShadowLog.clear()
    }

    @After
    fun tearDown() {
        opened.forEach { it.close() }
    }

    @Test
    fun directLinkUsesTheConfiguredValueAndOtherWirelessStaysAtThreeHundred() {
        AudioPreferences(context).directCushionMillis = 200
        play(wireless = true, directLink = true, id = "direct")
        assertTrue(
            playerLog().contains("无线垫底 +200ms"),
            "5 GHz 直连应使用设置的 200ms：" + playerLog(),
        )

        ShadowLog.clear()
        play(wireless = true, directLink = false, id = "hotspot")
        assertTrue(
            playerLog().contains("无线垫底 +300ms"),
            "车机热点等其它无线方式应保持 300ms：" + playerLog(),
        )
    }

    private fun play(wireless: Boolean, directLink: Boolean, id: String) {
        val output = AudioOutput(context, 20, wireless = wireless, directLink = directLink) { }
        opened += output
        output.onAudioPacket(packet(stream(id)))
    }

    private fun playerLog() =
        ShadowLog.getLogsForTag("OpenHC-Audio").filter { "建播放器" in it.msg }.joinToString("\n") { it.msg }

    private fun stream(id: String) = AudioStreamInfo(
        dataSessionId = id,
        sampleRate = 48_000,
        channels = 2,
        bitsPerSample = 16,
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
}
