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
            val bytes = file.readBytes()
            val format = parse(bytes) ?: return false
            val filters = Array(minOf(format.channels, VOICED_CHANNELS)) {
                ReadAloudToneFilter().apply {
                    configure(format.sampleRate)
                    setProfile(preset)
                }
            }
            process(bytes, format, filters)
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

    private fun process(bytes: ByteArray, format: WavFormat, filters: Array<ReadAloudToneFilter>) {
        val end = format.dataOffset + format.dataLength
        var index = format.dataOffset
        var channel = 0
        while (index + 1 < end) {
            val sample = readShort(bytes, index) / 32768f
            val shaped = filters[channel].process(sample)
            val value = (shaped.coerceIn(-1f, 1f) * 32767f).toInt()
            bytes[index] = (value and 0xFF).toByte()
            bytes[index + 1] = ((value shr 8) and 0xFF).toByte()
            index += 2
            channel = (channel + 1) % format.channels
        }
    }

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
