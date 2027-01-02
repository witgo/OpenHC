package io.github.gcbond.openhc.platform.media

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlin.math.max

/**
 * 不用连手机也能跑的麦克风自检：按真实采集的音源顺序逐个录音，报告每个音源是否打得开、有没有声音、
 * 采集能不能跟上实时；另外检查 AAC 编码器能否建起来并产出帧。
 *
 * 只读，不向手机发任何数据；一次最多占用 3×[DEFAULT_MILLIS_PER_SOURCE] 的麦克风。调用方在后台线程运行。
 * 自检会测全部三个音源，每个音源按和真实 [MicCapture] 相同的采样率顺序试到真正开始录音为止，所以报告单独指出「会话会先用谁」。
 * 自检思路参考 HiPlay 的 HiCarMicProbe（GPL-3.0），改成结构化结果并多测了音源顺序。
 */
class MicSelfTest internal constructor(
    private val source: Source,
    private val aacCheck: () -> AacCheck,
) {
    constructor() : this(AndroidSource(), ::checkAac)

    enum class Verdict { OK, SILENT, SLOW, OPEN_FAILED, NO_DATA }

    /** 一个音源的结果。[opened] 表示 AudioRecord 建起来了；建起来但启动失败仍是 [Verdict.OPEN_FAILED]。 */
    data class SourceResult(
        val source: String,
        val opened: Boolean,
        val verdict: Verdict,
        val sampleRate: Int?,
        val peak: Int,
        val realtimePercent: Int,
    )

    data class AacCheck(val available: Boolean, val detail: String)

    data class Report(
        val permitted: Boolean,
        val results: List<SourceResult>,
        /** 真实会话会先选的音源（第一个能建起并开始录音的），即使它静音；没有可用音源为 null。 */
        val sessionSource: SourceResult?,
        val aac: AacCheck,
    ) {
        /** 会话实际会用的音源是否健康。别的音源正常不能把它盖过去。 */
        val ok: Boolean get() = sessionSource?.verdict == Verdict.OK
    }

    /** 录音设备的最小接口；自检的测量和结论不依赖安卓，测试里可以换成假的。 */
    internal interface Recorder {
        val source: String
        val sampleRate: Int
        fun start(): Boolean
        fun read(into: ByteArray, length: Int): Int
        fun release()
    }

    /** 打开第 [attempt] 个音源、只用 [sampleRate]；打不开返回 null。试哪些采样率由 [diagnose] 决定，顺序与 [MicCapture] 相同。 */
    internal fun interface Source {
        fun open(attempt: Int, sampleRate: Int): Recorder?
    }

    /** 检查录音权限并运行；不修改设置，不向手机发送声音。 */
    fun run(context: Context, millisPerSource: Long = DEFAULT_MILLIS_PER_SOURCE): Report {
        val app = context.applicationContext ?: context
        val permitted = app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        return diagnose(permitted, millisPerSource)
    }

    internal fun diagnose(permitted: Boolean, millisPerSource: Long = DEFAULT_MILLIS_PER_SOURCE): Report {
        if (!permitted) {
            return Report(false, emptyList(), null, AacCheck(false, "没有录音权限"))
        }
        val results = ArrayList<SourceResult>(MicCapture.SOURCES.size)
        val format = MicCapture.Format(DEFAULT_SAMPLE_RATE, 1)
        val rates = MicCapture.captureRates(format.sampleRate)
        for (attempt in MicCapture.SOURCES.indices) {
            var openedAtLeastOnce = false
            var lastOpenedRate: Int? = null
            var result: SourceResult? = null
            for (rate in rates) {
                val opened = try {
                    source.open(attempt, rate)
                } catch (e: SecurityException) {
                    null
                } catch (e: RuntimeException) {
                    null
                }
                if (opened == null) continue
                openedAtLeastOnce = true
                lastOpenedRate = opened.sampleRate
                val measuredResult = try {
                    val started = try {
                        opened.start()
                    } catch (e: RuntimeException) {
                        false
                    }
                    if (!started) {
                        null
                    } else {
                        val buffer = ByteArray(
                            max(
                                format.chunkBytes,
                                opened.sampleRate / MicCapture.CHUNKS_PER_SECOND * MicCapture.BYTES_PER_SAMPLE,
                            ),
                        )
                        val measured = measure(opened, buffer, millisPerSource)
                        if (measured == null) {
                            SourceResult(opened.source, true, Verdict.NO_DATA, opened.sampleRate, 0, 0)
                        } else {
                            SourceResult(
                                opened.source,
                                true,
                                measured.verdict,
                                opened.sampleRate,
                                measured.peak,
                                measured.percent,
                            )
                        }
                    }
                } finally {
                    try {
                        opened.release()
                    } catch (e: RuntimeException) {
                        // 释放失败不影响已有结果。
                    }
                }
                if (measuredResult != null) {
                    result = measuredResult
                    break
                }
            }
            results += result ?: SourceResult(
                MicCapture.SOURCES[attempt].second,
                openedAtLeastOnce,
                Verdict.OPEN_FAILED,
                lastOpenedRate,
                0,
                0,
            )
        }
        val aac = try {
            aacCheck()
        } catch (e: RuntimeException) {
            AacCheck(false, "${e.javaClass.simpleName}：${e.message ?: "没有说明"}")
        }
        return Report(
            permitted = true,
            results = results,
            sessionSource = results.firstOrNull { it.opened && it.verdict != Verdict.OPEN_FAILED },
            aac = aac,
        )
    }

    private class Measured(val verdict: Verdict, val peak: Int, val percent: Int)

    private fun measure(recorder: Recorder, buffer: ByteArray, millis: Long): Measured? {
        val started = System.nanoTime()
        var bytes = 0L
        var peak = 0
        var reads = 0
        while (true) {
            val elapsed = (System.nanoTime() - started) / 1_000_000
            if (elapsed >= millis) break
            val read = try {
                recorder.read(buffer, buffer.size)
            } catch (e: RuntimeException) {
                -1
            }
            if (read <= 0) break
            reads++
            bytes += read
            var i = 0
            while (i + 1 < read) {
                val sample = ((buffer[i].toInt() and 0xFF) or (buffer[i + 1].toInt() shl 8)).toShort().toInt()
                val magnitude = if (sample < 0) -sample else sample
                if (magnitude > peak) peak = magnitude
                i += 2
            }
        }
        if (reads == 0) return null
        val elapsed = ((System.nanoTime() - started) / 1_000_000).coerceAtLeast(1)
        val expected = recorder.sampleRate.toLong() * MicCapture.BYTES_PER_SAMPLE * elapsed / 1_000
        val percent = (bytes * 100 / expected.coerceAtLeast(1)).toInt()
        val verdict = when {
            percent < MIN_REALTIME_PERCENT -> Verdict.SLOW
            peak == 0 -> Verdict.SILENT
            else -> Verdict.OK
        }
        return Measured(verdict, peak, percent)
    }

    @SuppressLint("MissingPermission")
    private class AndroidSource : Source {
        override fun open(attempt: Int, rate: Int): Recorder? {
            val (audioSource, name) = MicCapture.SOURCES.getOrNull(attempt) ?: return null
            val minimum = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minimum <= 0) return null
            val bufferBytes = MicCapture.recordBufferBytes(rate, minimum)
            val record = try {
                AudioRecord(audioSource, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferBytes)
            } catch (e: SecurityException) {
                return null
            } catch (e: IllegalArgumentException) {
                return null
            }
            if (record.state == AudioRecord.STATE_INITIALIZED) {
                return object : Recorder {
                    override val source: String = name
                    override val sampleRate: Int = rate
                    override fun start(): Boolean {
                        if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) return true
                        return try {
                            record.startRecording()
                            record.recordingState == AudioRecord.RECORDSTATE_RECORDING
                        } catch (e: RuntimeException) {
                            false
                        }
                    }

                    override fun read(into: ByteArray, length: Int): Int = try {
                        record.read(into, 0, length)
                    } catch (e: RuntimeException) {
                        -1
                    }

                    override fun release() {
                        try {
                            record.stop()
                        } catch (e: RuntimeException) {
                            // 还没启动或已经停了。
                        }
                        record.release()
                    }
                }
            }
            record.release()
            return null
        }
    }

    private companion object {
        const val DEFAULT_SAMPLE_RATE = 16_000
        const val DEFAULT_MILLIS_PER_SOURCE = 2_000L
        const val MIN_REALTIME_PERCENT = 50

        fun checkAac(): AacCheck {
            var frames = 0
            val format = MicCapture.Format(DEFAULT_SAMPLE_RATE, 1)
            try {
                val encoder = MicAacEncoder(DEFAULT_SAMPLE_RATE, 1) { frames++ }
                try {
                    val silence = ByteArray(format.chunkBytes)
                    repeat(AAC_CHECK_CHUNKS) { encoder.encode(silence, silence.size) }
                } finally {
                    encoder.close()
                }
                return if (frames > 0) {
                    AacCheck(true, "产出 $frames 帧")
                } else {
                    AacCheck(false, "编码器没有产出帧")
                }
            } catch (e: RuntimeException) {
                return AacCheck(false, "${e.javaClass.simpleName}：${e.message ?: "没有说明"}")
            }
        }

        /** 0.5 秒（25 块 × 20ms）：有些编码器要攒够输入才输出第一帧。 */
        const val AAC_CHECK_CHUNKS = 25
    }
}
