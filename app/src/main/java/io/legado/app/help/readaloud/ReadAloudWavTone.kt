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

    fun applyInPlace(file: File, preset: String): Boolean {
        if (!file.exists() || file.length() < 44L) return false
        val profile = ReadAloudTone.profileOf(preset)
        if (profile.gains.all { it == 0f } && profile.harmonic == 0f) return false
        return runCatching {
            val source = file.readBytes()
            val bytes = source.copyOf()
            val format = parse(bytes) ?: return@runCatching false
            val filters = Array(minOf(format.channels, VOICED_CHANNELS)) {
                ReadAloudToneFilter().apply {
                    configure(format.sampleRate)
                    setProfile(preset)
                }
            }
            val peak = process(bytes, format, filters)
            // 处理完发现整段没能量或者数值跑飞，就一个字节都不写，宁可原样播也不静音
            if (!peak.isFinite() || peak < 1e-4f) return@runCatching false
            val temp = File(file.parentFile, file.name + ".tone")
            temp.writeBytes(bytes)
            if (!temp.renameTo(file)) {
                file.writeBytes(bytes)
                temp.delete()
            }
            true
        }.getOrDefault(false)
    }

    private class WavFormat(
        val dataOffset: Int,
        val dataLength: Int,
        val sampleRate: Int,
        val channels: Int
    )

    private fun parse(bytes: ByteArray): WavFormat? {
        if (bytes.size < 44) return null
        if (bytes[0] != 'R'.code.toByte() || bytes[1] != 'I'.code.toByte()) return null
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
            if (size < 0) return null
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
        if (dataOffset < 0 || dataLength <= 0) return null
        if (audioFormat != 1 || bits != 16) return null
        if (channels !in 1..VOICED_CHANNELS || sampleRate < 8000) return null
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
        // 只有明显过冲才整体让一让：轻微过冲交给软膝，压得太狠会把刚提上来的低频按回去；
        // 但任它顶到满刻度又会被压成方波，部分手机会把这当成故障信号直接切断喇叭输出。
        val headroom = 1.10f
        val scale = if (peak > headroom) headroom / peak else 1f
        index = format.dataOffset
        for (i in 0 until frames) {
            val shaped = softKnee(out[i] * scale)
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

    /** 0.99 以下原样保留，之上用软膝压到 1.0 以内，不做硬裁 */
    private fun softKnee(value: Float): Float {
        val abs = kotlin.math.abs(value)
        if (abs <= 0.99f) return value
        val sign = if (value < 0f) -1f else 1f
        val limited = 0.99f + 0.01f * kotlin.math.tanh(((abs - 0.99f) / 0.01f).toDouble()).toFloat()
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
