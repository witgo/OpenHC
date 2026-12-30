package io.github.gcbond.openhc.core.dmsdp.audio

import io.github.gcbond.openhc.core.dmsdp.ControlAudioFrames.fragments
import io.github.gcbond.openhc.core.dmsdp.ControlAudioFrames.group
import io.github.gcbond.openhc.core.dmsdp.ControlAudioFrames.pcm
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** 控制连接上的声音：分片的识别、按组拼接、组头校验。数据都是合成的。 */
class ControlChannelAudioTest {

    /** 拼出的一组：流号、服务类型、用途、路号和 PCM。 */
    private data class Out(val stream: Long, val service: Int, val usage: Int, val bus: Int, val pcm: ByteArray)

    private fun sink(out: MutableList<Out>): (ControlChannelAudio.Group) -> Unit = { g ->
        out += Out(g.stream, g.service, g.usage, g.bus, g.data.copyOfRange(g.offset, g.offset + g.length))
    }

    private fun collect(audio: ControlChannelAudio, input: List<ByteArray>): List<Out> {
        val out = ArrayList<Out>()
        for (f in input) assertTrue(audio.feed(f, sink(out)))
        return out
    }

    @Test
    fun threeFragmentsWithShortGroupHeaderMakeOneGroupOfPcm() {
        val audio = ControlChannelAudio()
        val expected = listOf(pcm(1024, 1), pcm(1024, 2))
        val out = collect(audio, expected.withIndex().flatMap { (seq, samples) -> fragments(seq.toLong(), group(samples), 3) })
        assertEquals(2, out.size)
        assertContentEquals(expected[0], out[0].pcm)
        assertContentEquals(expected[1], out[1].pcm)
        // 14 字节组头不带用途和路号。
        assertEquals(0, out[0].usage)
        assertEquals(AudioBus.UNKNOWN, out[0].bus)
        assertEquals(2, audio.groups)
        assertEquals(0, audio.dropped)
    }

    /** 一组 6 片（中间 4 片的位置标记都是 2），组头 18 字节，带用途和路号。 */
    @Test
    fun sixFragmentsWithLongGroupHeaderCarryUsageAndBus() {
        val audio = ControlChannelAudio()
        val samples = pcm(2048, 3)
        val out = collect(
            audio,
            fragments(40, group(samples, header = 18, usage = 1, bus = 8), 6) +
                fragments(41, group(pcm(2048, 4), header = 18, usage = 12, bus = 0), 6),
        )
        assertEquals(2, out.size)
        assertContentEquals(samples, out[0].pcm)
        assertEquals(1 to 8, out[0].usage to out[0].bus)
        assertContentEquals(pcm(2048, 4), out[1].pcm)
        assertEquals(12 to 0, out[1].usage to out[1].bus)
        assertEquals(0, audio.dropped)
    }

    /** 两路声音（流号不同）的片交替到达：各拼各的，都不丢。 */
    @Test
    fun interleavedStreamsAreAssembledSeparately() {
        val audio = ControlChannelAudio()
        val music = fragments(5, group(pcm(2048, 7), 18), 6, stream = 0x11111111)
        val guide = fragments(9, group(pcm(1024, 8)), 3, stream = 0x22222222)
        val order = listOf(music[0], guide[0], music[1], music[2], guide[1], music[3], guide[2], music[4], music[5])
        val out = collect(audio, order)
        assertEquals(listOf(0x22222222L, 0x11111111L), out.map { it.stream })
        assertContentEquals(pcm(1024, 8), out[0].pcm)
        assertContentEquals(pcm(2048, 7), out[1].pcm)
        assertEquals(0, audio.dropped)
    }

    /** 服务类型：扬声器 3、通话扬声器 10、13 都认；组头第 0 字节和片头的服务类型对不上的组丢掉。 */
    @Test
    fun serviceTypesAreCheckedAgainstTheGroupHeader() {
        val audio = ControlChannelAudio()
        val out = collect(audio, fragments(1, group(pcm(64, 1), service = 10), 2, service = 10))
        assertEquals(10, out.single().service)
        assertTrue(audio.feed(fragments(2, group(pcm(64, 2), service = 13), 1, service = 13).single(), sink(ArrayList())))
        val mismatched = fragments(3, group(pcm(64, 3), service = 3), 2, service = 10)
        val more = ArrayList<Out>()
        for (f in mismatched) assertTrue(audio.feed(f, sink(more)))
        assertTrue(more.isEmpty())
        assertEquals(1, audio.dropped)
    }

    @Test
    fun missingOrShuffledFragmentsDropTheGroupButKeepGoing() {
        val audio = ControlChannelAudio()
        val out = ArrayList<Out>()
        val first = fragments(7, group(pcm(256, 3)), 3)
        val second = fragments(8, group(pcm(256, 4)), 3)
        // 第 7 组缺中间一片：认得出，但拼不成。
        assertTrue(audio.feed(first[0], sink(out)))
        assertTrue(audio.feed(first[2], sink(out)))
        // 第 8 组完整。
        for (f in second) audio.feed(f, sink(out))
        assertEquals(1, out.size)
        assertContentEquals(pcm(256, 4), out[0].pcm)
        assertEquals(1, audio.dropped)
        // 组头里的总长对不上：丢掉。
        val bad = group(pcm(64, 5)).also { it[13] = (it[13] + 1).toByte() }
        for (f in fragments(9, bad, 2)) assertTrue(audio.feed(f, sink(out)))
        assertEquals(1, out.size)
        assertEquals(2, audio.dropped)
        // 末片的组号和前面不一样：丢掉。
        val mixed = fragments(10, group(pcm(64, 6)), 2).toMutableList()
        mixed[1] = fragments(11, group(pcm(64, 6)), 2)[1]
        for (f in mixed) assertTrue(audio.feed(f, sink(out)))
        assertEquals(1, out.size)
        assertEquals(3, audio.dropped)
    }

    /** 回调里看到的一组：属性、数据范围和指向的底层数组（用于验证复用）。 */
    private data class View(
        val stream: Long,
        val service: Int,
        val usage: Int,
        val bus: Int,
        val header: Int,
        val offset: Int,
        val length: Int,
        val pcm: ByteArray,
        val dataRef: ByteArray,
    )

    /**
     * 同一路连续两组：每组的内容、长度、offset、header、usage、bus 都要正确；两次回调拿到的 `Group.data`
     * 是同一个数组（拼组数组按路复用、不再每组分配）；第一组回调后留下的引用在第二组时已被覆盖
     * （`Group.data` 只在回调期间有效的既有约定）。
     */
    @Test
    fun `连续两组复用同一个拼组数组且范围属性正确`() {
        val audio = ControlChannelAudio()
        val firstPcm = pcm(2048, 21)
        val secondPcm = pcm(1024, 22)
        val stream = 0x11111111L
        val views = ArrayList<View>()
        val onGroup: (ControlChannelAudio.Group) -> Unit = { g ->
            views += View(
                g.stream, g.service, g.usage, g.bus, g.header, g.offset, g.length,
                g.data.copyOfRange(g.offset, g.offset + g.length), g.data,
            )
        }
        for (f in fragments(20, group(firstPcm, header = 18, usage = 1, bus = 8), 6, stream = stream)) {
            assertTrue(audio.feed(f, onGroup))
        }
        for (f in fragments(21, group(secondPcm, header = 18, usage = 12, bus = 0), 6, stream = stream)) {
            assertTrue(audio.feed(f, onGroup))
        }

        assertEquals(2, views.size)
        assertEquals(2, audio.groups)
        assertEquals(0, audio.dropped)

        val first = views[0]
        assertEquals(stream, first.stream)
        assertEquals(3, first.service)
        assertEquals(1, first.usage)
        assertEquals(8, first.bus)
        assertEquals(18, first.header)
        assertEquals(18, first.offset)
        assertEquals(8192, first.length)
        assertContentEquals(firstPcm, first.pcm)

        val second = views[1]
        assertEquals(stream, second.stream)
        assertEquals(3, second.service)
        assertEquals(12, second.usage)
        assertEquals(0, second.bus)
        assertEquals(18, second.header)
        assertEquals(18, second.offset)
        assertEquals(4096, second.length)
        assertContentEquals(secondPcm, second.pcm)
        assertContentEquals(secondPcm, second.dataRef.copyOfRange(second.offset, second.offset + second.length))

        assertSame(first.dataRef, second.dataRef, "连续两组复用同一个数组")
        // 第一组回调结束后持有的数组引用已指向第二组的数据，不能再当作第一组的内容使用。
        assertContentEquals(secondPcm, first.dataRef.copyOfRange(18, 18 + secondPcm.size))
    }

    /** 缺片、乱序、组头不对、PCM 长度为奇数：都丢掉，但后续正常的组照常认。 */
    @Test
    fun `缺片乱序组头不对和奇数长度仍丢弃`() {
        val audio = ControlChannelAudio()
        val out = ArrayList<Out>()
        fun feedAll(frames: List<ByteArray>) {
            for (f in frames) assertTrue(audio.feed(f, sink(out)))
        }

        // 缺中间片：先收到首片再收到末片。
        val missing = fragments(1, group(pcm(128, 1)), 3)
        feedAll(listOf(missing[0], missing[2]))
        assertEquals(1, audio.dropped)

        // 乱序：首片之后直接来末片（片序号对不上），剩下的中间片被忽略。
        val shuffled = fragments(2, group(pcm(128, 2)), 3)
        feedAll(listOf(shuffled[0], shuffled[2], shuffled[1]))
        assertEquals(2, audio.dropped)

        // 组头最后 4 字节的整组长度对不上。
        val wrongLength = group(pcm(128, 3)).also { it[13] = (it[13] + 1).toByte() }
        feedAll(fragments(3, wrongLength, 2))
        assertEquals(3, audio.dropped)

        // 组头正确但 PCM 长度是奇数：一半采样装不下，丢掉。
        val oddPcm = ByteArray(129) { (it + 1).toByte() }
        feedAll(fragments(4, group(oddPcm), 2))
        assertEquals(4, audio.dropped)

        assertTrue(out.isEmpty())
        assertEquals(0, audio.groups)

        // 之后来一组完整的仍能拼出来。
        val goodPcm = pcm(64, 4)
        feedAll(fragments(5, group(goodPcm), 2))
        assertEquals(1, out.size)
        assertContentEquals(goodPcm, out[0].pcm)
        assertEquals(4, audio.dropped)
    }

    @Test
    fun otherPayloadsAreNotRecognized() {
        val audio = ControlChannelAudio()
        val never: (ControlChannelAudio.Group) -> Unit = { error("不该交出") }
        val ok = fragments(1, group(pcm(16, 6)), 1).single()
        assertFalse(audio.feed(ok.copyOf(ControlChannelAudio.HEADER - 1), never), "太短")
        assertFalse(audio.feed(ok.copyOf().also { it[17] = (it[17] + 1).toByte() }, never), "长度字段对不上")
        assertFalse(audio.feed(ok.copyOf().also { it[6] = 0 }, never), "固定值不对")
        assertFalse(audio.feed(ok.copyOf().also { it[8] = 4 }, never), "服务类型不认")
        assertFalse(audio.feed(ok.copyOf().also { it[9] = 0 }, never), "位置标记为 0")
        assertFalse(audio.feed(ok.copyOf().also { it[9] = 4 }, never), "位置标记超出")
        assertFalse(audio.feed("{\"a\":1}".toByteArray(), never))
        assertEquals(0, audio.fragments)
    }
}
