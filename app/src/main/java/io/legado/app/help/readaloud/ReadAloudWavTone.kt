package io.legado.app.help.readaloud

import java.io.File

/**
 * 对合成出来的 wav 直接做听感处理。
 *
 * 为什么要在文件上做一遍：播放端的音频处理器受机型、通道、播放模式影响，
 * 个别机器上会被绕过；而合成出来的 wav 是我们自己写的，改完再播一定生效。
 * 只处理 16 位 PCM 的 wav，其余格式一律跳过，不做任何猜测。
 */
object ReadAloudWavTone {

    private const val VOICED_CHANNELS = 2
    private const val KNEE = 0.84f

    fun applyInPlace(file: File, preset: String): Boolean {
        val label = presetLabel(preset)
        if (!file.exists() || file.length() < 44L) {
            ReadAloudToneDiagnostics.record("$label 跳过：合成文件还没落地")
            return false
        }
        val profile = ReadAloudTone.profileOf(preset)
        if (profile.gains.all { it == 0f } && profile.harmonic == 0f) {
            ReadAloudToneDiagnostics.record("$label 跳过：原样档不做处理")
            return false
        }
        return runCatching {
            val source = file.readBytes()
            val bytes = source.copyOf()
            val format = parse(bytes)
            if (format == null) {
                ReadAloudToneDiagnostics.record("$label 跳过：$lastReason")
                return@runCatching false
            }
            val filters = Array(minOf(format.channels, VOICED_CHANNELS)) {
                ReadAloudToneFilter().apply {
                    configure(format.sampleRate)
                    setProfile(preset)
                }
            }
            val peak = process(bytes, format, filters)
            // 处理完发现整段没能量或者数值跑飞，就一个字节都不写，宁可原样播也不静音
            if (!peak.isFinite() || peak < 1e-4f) {
                ReadAloudToneDiagnostics.record("$label 跳过：处理后整段没有能量")
                return@runCatching false
            }
            val temp = File(file.parentFile, file.name + ".tone")
            temp.writeBytes(bytes)
            if (!temp.renameTo(file)) {
                file.writeBytes(bytes)
                temp.delete()
            }
            ReadAloudToneDiagnostics.record(
                "$label 已处理 峰值" + String.format(java.util.Locale.US, "%.2f", peak) +
                    " " + format.sampleRate + "赫兹 " + format.channels + "声道" +
                    " 跳过" + (if (filters.isEmpty()) 0 else filters[0].skippedBands) + "段"
            )
            true
        }.getOrDefault(false)
    }

    private fun presetLabel(preset: String): String = when (preset) {
        "balanced" -> "温润均衡"
        "bright" -> "通透高亮"
        "thick" -> "醇厚饱满"
        "bass" -> "澎湃低音"
        "test" -> "自检"
        else -> "原样"
    }

    private class WavFormat(
        val dataOffset: Int,
        val dataLength: Int,
        val sampleRate: Int,
        val channels: Int
    )

    @Volatile
    private var lastReason = "未知原因"

    private fun parse(bytes: ByteArray): WavFormat? {
        if (bytes.size < 44) {
            lastReason = "文件太短"
            return null
        }
        if (bytes[0] != 'R'.code.toByte() || bytes[1] != 'I'.code.toByte()) {
            lastReason = "不是 WAV，可能是引擎直接给了 MP3"
            return null
        }
        var offset = 12
        var sampleRate = 0
        var channels = 0
        var bits = 0
        var audioFormat = 0
        var dataOffset = -1
        var dataLength = 0
        while (offset + 8 <= bytes.size) {
            val id = String(bytes, offset, 4, Charsets.US_ASCII)
            val size = readInt(bytes, offset + 4)
            if (size < 0) {
                lastReason = "WAV 块长度异常"
                return null
            }
            when (id) {
                "fmt " -> {
                    if (offset + 24 > bytes.size) return null
                    audioFormat = readShort(bytes, offset + 8)
                    channels = readShort(bytes, offset + 10)
                    sampleRate = readInt(bytes, offset + 12)
                    bits = readShort(bytes, offset + 22)
                }
                "data" -> {
                    dataOffset = offset + 8
                    dataLength = minOf(size, bytes.size - dataOffset)
                }
            }
            if (dataOffset >= 0 && audioFormat != 0) break
            offset += 8 + size + (size and 1)
        }
        if (dataOffset < 0 || dataLength <= 0) {
            lastReason = "没找到音频数据块"
            return null
        }
        if (audioFormat != 1 || bits != 16) {
            lastReason = "不是 PCM16（格式" + audioFormat + "，" + bits + "位）"
            return null
        }
        if (channels !in 1..VOICED_CHANNELS || sampleRate < 8000) {
            lastReason = "声道" + channels + "或采样率" + sampleRate + "不支持"
            return null
        }
        return WavFormat(dataOffset, dataLength, sampleRate, channels)
    }

    private fun process(bytes: ByteArray, format: WavFormat, filters: Array<ReadAloudToneFilter>): Float {
        val end = format.dataOffset + format.dataLength
        val frames = format.dataLength / 2
        // 先过一遍滤波器并记住峰值：提升低频会把峰值顶出去，
        // 直接裁到 ±1 就是硬削波，听起来就是破音。这里统一做软膝。
        val out = FloatArray(frames)
        var peak = 0f
        var index = format.dataOffset
        var channel = 0
        var frame = 0
        while (index + 1 < end && frame < frames) {
            val sample = readShort(bytes, index) / 32768f
            val shaped = filters[channel].process(sample)
            out[frame] = shaped
            val abs = kotlin.math.abs(shaped)
            if (abs > peak) peak = abs
            index += 2
            frame++
            channel = (channel + 1) % format.channels
        }
        // 不做整段归一。整段等比缩放会把刚抬起来的低频又按回去，
        // 听感上就是“声音变小、好像没效果”；峰顶交给逐样本削峰处理，电平保持不变。
        index = format.dataOffset
        for (i in 0 until frames) {
            val shaped = softKnee(out[i])
            val value = (if (shaped.isFinite()) shaped * 32767f else 0f).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            if (index + 1 < bytes.size) {
                bytes[index] = (value and 0xFF).toByte()
                bytes[index + 1] = ((value shr 8) and 0xFF).toByte()
            }
            index += 2
        }
        lastPeak = peak
        return peak
    }

    /**
     * 削峰只动峰顶：0.84 以下原样保留，之上用软膝渐压到 1.0，不做硬裁。
     * 阈值放得比满刻度低一些，是为了给手机扬声器留余量——
     * 顶着 1.0 播放，部分机型会当成故障信号直接把喇叭切断。
     */
    private fun softKnee(value: Float): Float {
        val abs = kotlin.math.abs(value)
        if (abs <= KNEE) return value
        val sign = if (value < 0f) -1f else 1f
        val span = 1f - KNEE
        val limited = KNEE + span * kotlin.math.tanh(((abs - KNEE) / span).toDouble()).toFloat()
        return sign * limited
    }

    @Volatile
    var lastPeak = 0f
        private set

    private fun readShort(bytes: ByteArray, offset: Int): Int {
        return ((bytes[offset].toInt() and 0xFF) or (bytes[offset + 1].toInt() shl 8)).toShort().toInt()
    }

    private fun readInt(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }
}
