package io.github.gcbond.openhc.core.dmsdp.audio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MicCodecTest {

    @Test
    fun conversionsMatchAudioCodecWireAndCompressedFlag() {
        assertEquals(0, MicCodec.PCM.compressedFlag)
        assertEquals(1, MicCodec.AAC.compressedFlag)
        assertEquals(AudioCodec.PCM, MicCodec.PCM.toAudioCodec())
        assertEquals(AudioCodec.AAC, MicCodec.AAC.toAudioCodec())

        for (codec in AudioCodec.entries) {
            val mic = MicCodec.fromAudioCodec(codec)
            assertEquals(codec, mic.toAudioCodec(), "AudioCodec.$codec 应与 MicCodec.${mic.name} 互通")
            assertEquals(codec.wire, mic.compressedFlag, "压缩标志与 AudioCodec.wire 编号一致")
            assertEquals(mic, MicCodec.fromCompressedFlag(codec.wire), "按 AudioCodec.wire 还原 MicCodec")
        }

        assertNull(MicCodec.fromCompressedFlag(-1))
        assertNull(MicCodec.fromCompressedFlag(2))
        assertNull(MicCodec.fromPara(2))
    }
}
