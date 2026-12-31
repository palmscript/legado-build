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

    fun setGain(gain: Float) {
        // 上限 1.0：只能压，不能提。放大就会把引擎本来就满刻度的波峰顶平，产生爆音。
        val next = gain.coerceIn(0.35f, 1f)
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
        toneFilter.configure(inputAudioFormat.sampleRate)
        return inputAudioFormat
    }

    override fun isActive(): Boolean = true

    override fun queueInput(inputBuffer: ByteBuffer) {
        val output = replaceOutputBuffer(inputBuffer.remaining())
        while (inputBuffer.remaining() >= 2) {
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
            val normalized = toned * nextGain() * env
            val shaped = softLimit(normalized)
            val out = (shaped * 32767f).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            output.put((out and 0xFF).toByte())
            output.put(((out shr 8) and 0xFF).toByte())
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
