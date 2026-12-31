package io.legado.app.help.readaloud

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.tanh

/**
 * 朗读音频的播放端处理：听感（八段）在前，发言人响度在后。
 *
 * 听感曲线来自 [ReadAloudTone]，“系统语音增强”的文件层处理也用同一张表，
 * 两条路径听起来一致。
 */
class ReadAloudLoudnessAudioProcessor : BaseAudioProcessor() {

    private companion object {
        /** 峰值归一的目标：留 2% 余量给后面的软限幅，别每次都紧贴着满刻度走。 */
        const val PEAK_TARGET = 0.97f
    }

    private val toneFilter = ReadAloudToneFilter()

    @Volatile
    private var targetGain = 1f
    private var currentGain = 1f
    private var rampSamplesRemaining = 0

    // 换句（flush）之后做一小段淡入：滤波器状态是跨句延续的，
    // 上一句末尾的状态直接接下一句第一个采样，电平一突变就会“砰”一下。
    // 十五毫秒足够盖住这个接缝，耳朵听不出来，但不会有爆音。
    private var sampleRateHz = 48_000
    private var fadeTotalSamples = 720
    private var fadeStep = 1f / 720f
    private var fadeRemaining = 0
    private var fadeEnv = 1f

    // 峰值归一（限幅）状态：
    // 按约十毫秒一个子块统计“这一小块最响到哪儿”，会顶穿天花板才压，不顶穿就一点不动。
    // 压下去之后用 300 毫秒线性放开，不是一下子弹回原样——弹太快耳朵听到的是“喘气”。
    private var limitGain = 1f
    private var releaseStep = 0.00005f
    private var subBlockSamples = 512
    private var blockBuf = FloatArray(512)

    fun setGain(gain: Float) {
        // 上限交给调用方（最大增益设置项）去限，这里只兜一个绝对安全范围。
        // 以前这里锁 1.0、只能压不能提，引擎小音量的句子被永远压着，
        // 听感就是“比读屏小一截”。现在允许提，越界由峰值归一一律兜住。
        val next = gain.coerceIn(0.35f, 2.4f)
        if (abs(next - targetGain) < 0.01f) return
        targetGain = next
        rampSamplesRemaining = 1_600
    }

    fun setTone(preset: String) {
        toneFilter.setProfile(preset)
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        sampleRateHz = inputAudioFormat.sampleRate
        fadeTotalSamples = (inputAudioFormat.sampleRate / 1000 * 15).coerceAtLeast(60)
        fadeStep = 1f / fadeTotalSamples.toFloat()
        // 子块约十毫秒：够细，能逮住单个强音节引起的峰；又不至于碎到让限幅器抖动。
        subBlockSamples = (inputAudioFormat.sampleRate / 100).coerceIn(128, 2048)
        blockBuf = FloatArray(subBlockSamples)
        // 从被压下的状态线性放回原样，用 300 毫秒。
        releaseStep = (1f - 0.3f) / (inputAudioFormat.sampleRate * 0.3f)
        limitGain = 1f
        toneFilter.configure(inputAudioFormat.sampleRate)
        return inputAudioFormat
    }

    override fun isActive(): Boolean = true

    override fun queueInput(inputBuffer: ByteBuffer) {
        val output = replaceOutputBuffer(inputBuffer.remaining())
        while (inputBuffer.remaining() >= 2) {
            // 先把这一子块算出来（含听感滤波、增益、淡入），才知道它最响到哪儿；
            // 不先量就压，等于闭着眼睛限幅。
            val blockSize = (inputBuffer.remaining() / 2).coerceAtMost(subBlockSamples)
            val block = blockBuf
            var peak = 0f
            var i = 0
            while (i < blockSize) {
                val lo = inputBuffer.get().toInt() and 0xFF
                val hi = inputBuffer.get().toInt()
                val sample = ((hi shl 8) or lo).toShort().toInt()
                val input = sample / 32768f
                val toned = toneFilter.process(input)
                var env = 1f
                if (fadeRemaining > 0) {
                    env = fadeEnv
                    fadeEnv += fadeStep
                    fadeRemaining--
                }
                val value = toned * nextGain() * env
                block[i] = value
                val absValue = abs(value)
                if (absValue > peak) peak = absValue
                i++
            }
            val startLimit = limitGain
            val blockLimit = if (peak > PEAK_TARGET) PEAK_TARGET / peak else 1f
            // 要压就整块立刻用压后的值，一个采样都不漏；要放才慢慢放。
            val fromLimit: Float
            val endLimit: Float
            if (blockLimit <= startLimit) {
                fromLimit = blockLimit
                endLimit = blockLimit
            } else {
                fromLimit = startLimit
                endLimit = (startLimit + releaseStep * blockSize).coerceAtMost(blockLimit)
            }
            limitGain = endLimit
            // 块内从起点线性走到终点，避免块边上一格一格跳。
            for (j in 0 until blockSize) {
                val frac = (j + 1).toFloat() / blockSize
                val gainNow = fromLimit + (endLimit - fromLimit) * frac
                val shaped = softLimit(block[j] * gainNow)
                val out = (shaped * 32767f).toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                output.put((out and 0xFF).toByte())
                output.put(((out shr 8) and 0xFF).toByte())
            }
        }
        while (inputBuffer.hasRemaining()) {
            output.put(inputBuffer.get())
        }
        output.flip()
    }

    override fun onFlush() {
        // 以前这里把当前增益直接对齐到目标增益，等于跳过斜坡：
        // 在暂停状态切开关会把目标值抬上去，一恢复播放，第一帧就按高增益出声，
        // 整句都在削平，听感就是喇叭破裂。flush 之后改为重新爬一段斜坡（约 33ms）。
        if (abs(currentGain - targetGain) > 0.01f) {
            rampSamplesRemaining = 1_600
        }
        fadeRemaining = fadeTotalSamples
        fadeEnv = 0f
        // 这里以前会 toneFilter.reset()：每次换句都清零滤波器历史，
        // 换句后头几十毫秒低频还没“热身”，听感就是从原声慢慢长成澎湃——
        // 句子短的时候几乎整句都没热身好，听着就是一阵一阵飘。
        // 换句不该切断同一副滤波器的状态，只有真正的重配（onReset）才清。
    }

    override fun onReset() {
        targetGain = 1f
        currentGain = 1f
        rampSamplesRemaining = 0
        fadeRemaining = 0
        fadeEnv = 1f
        limitGain = 1f
        toneFilter.reset()
    }

    private fun nextGain(): Float {
        val remaining = rampSamplesRemaining
        if (remaining <= 0) {
            currentGain = targetGain
            return currentGain
        }
        currentGain += (targetGain - currentGain) / remaining
        rampSamplesRemaining = remaining - 1
        return currentGain
    }

    private fun softLimit(value: Float): Float {
        val absValue = abs(value)
        if (absValue <= 0.99f) return value
        val sign = if (value < 0f) -1f else 1f
        val excess = absValue - 0.99f
        val limited = 0.99f + (0.01f * tanh((excess / 0.01f).toDouble()).toFloat())
        return sign * limited.coerceAtMost(1f)
    }
}
