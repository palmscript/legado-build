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

    /** 限幅阈值：留一点余量，顶着满刻度播有些机型会判故障直接切喇叭 */
    private const val LIMIT_THRESHOLD = 0.85f

    /** 限幅释放时间：0.05 秒，压下去之后慢慢放回来，避免“抽气”感 */
    private const val RELEASE_SECONDS = 0.05f

    /**
     * 判断合成出来的文件能不能拿去播。
     *
     * 引擎偶发在写完最后一帧之前回调完成，头部声明的数据长度会大于实际字节数；
     * 这种半截文件播起来就是“只读一个字”，必须丢掉重新合成。
     */
    fun isUsable(file: File): Boolean {
        val len = file.length()
        if (len < 48L) return false
        return runCatching {
            val head = ByteArray(minOf(len, 4096L).toInt())
            java.io.RandomAccessFile(file, "r").use { it.readFully(head) }
            var offset = 12
            var declared = -1
            var dataOffset = -1
            while (offset + 8 <= head.size) {
                val id = String(head, offset, 4, Charsets.US_ASCII)
                val size = readInt(head, offset + 4)
                if (size < 0) return@runCatching false
                if (id == "data") {
                    declared = size
                    dataOffset = offset + 8
                    break
                }
                offset += 8 + size + (size and 1)
            }
            declared > 0 && dataOffset >= 0 && declared.toLong() <= len - dataOffset
        }.getOrDefault(false)
    }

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
            // 引擎偶尔在写完最后一帧之前就回调完成，文件头里写的长度比实际字节多，
            // 播放器照着头部长度播，就只播开头一小段然后判定结束——表现是“只读一个字”。
            // 这里一律按实际字节数回写 RIFF 与 data 两处长度，残缺也播到最后一个有效样本。
            writeInt(bytes, 4, bytes.size - 8)
            writeInt(bytes, format.dataSizeOffset, format.dataLength)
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
        val channels: Int,
        /** data 块里“长度”字段的位置，用来按实际字节数回写 */
        val dataSizeOffset: Int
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
        var dataSizeOffset = -1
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
                    dataSizeOffset = offset + 4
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
        return WavFormat(dataOffset, dataLength, sampleRate, channels, dataSizeOffset)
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
        // 不做整段归一：整段等比缩放会把刚抬起来的低频又按回去，听感上像“没效果”。
        // 峰顶交给包络限幅——先算每个样本需要的衰减，再向未来看 2 毫秒取最小值，
        // 压缩在波峰到达之前就开始，增益曲线连续，波形不被削平，也就不会长出谐音。
        limit(out, frames, format.sampleRate)
        index = format.dataOffset
        for (i in 0 until frames) {
            val value = (if (out[i].isFinite()) out[i] * 32767f else 0f).toInt()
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
     * 包络限幅：不改波形，只压增益。
     *
     * 逐样本硬裁或软膝都会把峰顶压平，波形一平就带谐波，听感正是“爆音、尖锐、发闷”。
     * 这里先算每一点所需增益（超过阈值就降），再对增益做两毫秒前瞻取最小、
     * 五十毫秒释放，得到一条连续曲线乘回样本，峰顶不削、声音不变形。
     */
    private fun limit(samples: FloatArray, count: Int, sampleRate: Int) {
        val thresh = LIMIT_THRESHOLD
        val look = (sampleRate * 0.002f).toInt().coerceIn(1, 512)
        val need = FloatArray(count + look) { 1f }
        for (i in 0 until count) {
            val abs = kotlin.math.abs(samples[i])
            need[i] = if (abs > thresh) thresh / abs else 1f
        }
        // 滑动窗口最小值：峰值到达前两毫秒就开始压，不在峰顶事后补救
        val window = FloatArray(count)
        val deque = IntArray(count + look)
        var head = 0
        var tail = 0
        for (i in 0 until count) {
            val add = i + look
            while (tail > head && need[deque[tail - 1]] >= need[add]) tail--
            deque[tail++] = add
            while (deque[head] < i) head++
            window[i] = need[deque[head]]
        }
        val release = 1f - kotlin.math.exp(-1.0 / (sampleRate * RELEASE_SECONDS.toDouble())).toFloat()
        var gain = 1f
        for (i in 0 until count) {
            val target = window[i]
            gain = if (target < gain) target else gain + (target - gain) * release
            samples[i] *= gain
        }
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

    private fun writeInt(bytes: ByteArray, offset: Int, value: Int) {
        if (offset < 0 || offset + 3 >= bytes.size) return
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value shr 8) and 0xFF).toByte()
        bytes[offset + 2] = ((value shr 16) and 0xFF).toByte()
        bytes[offset + 3] = ((value shr 24) and 0xFF).toByte()
    }
}
