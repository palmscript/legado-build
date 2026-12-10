package io.legado.app.help.readaloud

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.tanh

class ReadAloudLoudnessAudioProcessor : BaseAudioProcessor() {

    @Volatile
    private var targetGain = 1f
    private var currentGain = 1f
    private var rampSamplesRemaining = 0

    // ---- 听感调节（实验）----
    // 一阶低通/高通各一路，做出"低频厚度"和"高频明亮度"两个维度，
    // 每采样只有几次乘加，长文本朗读时开销可忽略。
    @Volatile
    private var toneBassGain = 1f
    @Volatile
    private var toneTrebleGain = 1f
    private var lowAlpha = 0.07f
    private var midAlpha = 0.6f
    private var lowState = 0f
    private var midState = 0f

    fun setTone(preset: String) {
        when (preset) {
            "warm" -> {
                toneBassGain = 1.35f
                toneTrebleGain = 0.98f
            }
            "bright" -> {
                toneBassGain = 0.95f
                toneTrebleGain = 1.22f
            }
            "clear" -> {
                toneBassGain = 0.90f
                toneTrebleGain = 1.35f
            }
            else -> {
                toneBassGain = 1f
                toneTrebleGain = 1f
            }
        }
    }

    private fun updateToneCoefficients(sampleRate: Int) {
        val rate = sampleRate.coerceAtLeast(8000).toFloat()
        lowAlpha = (1.0 - exp(-2.0 * Math.PI * 400.0 / rate)).toFloat().coerceIn(0.001f, 0.9f)
        midAlpha = (1.0 - exp(-2.0 * Math.PI * 3000.0 / rate)).toFloat().coerceIn(0.001f, 0.98f)
    }

    fun setGain(gain: Float) {
        val next = gain.coerceIn(0.35f, 2.4f)
        if (abs(next - targetGain) < 0.01f) return
        targetGain = next
        rampSamplesRemaining = 1_600
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        updateToneCoefficients(inputAudioFormat.sampleRate)
        return inputAudioFormat
    }

    override fun isActive(): Boolean = true

    override fun queueInput(inputBuffer: ByteBuffer) {
        val output = replaceOutputBuffer(inputBuffer.remaining())
        while (inputBuffer.remaining() >= 2) {
            val lo = inputBuffer.get().toInt() and 0xFF
            val hi = inputBuffer.get().toInt()
            val sample = ((hi shl 8) or lo).toShort().toInt()
            val gain = nextGain()
            val input = sample / 32768f
            // 低频分量（一阶低通的输出），高頻分量为原信号减去它
            lowState += lowAlpha * (input - lowState)
            midState += midAlpha * (input - midState)
            val low = lowState
            // 3kHz 以上的才算高频，中频保持原样，免得"明亮"听起来只是变响
            val high = input - midState
            val toned = input +
                (toneBassGain - 1f) * low +
                (toneTrebleGain - 1f) * high
            val normalized = toned * gain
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
        currentGain = targetGain
        rampSamplesRemaining = 0
        lowState = 0f
        midState = 0f
    }

    override fun onReset() {
        targetGain = 1f
        currentGain = 1f
        rampSamplesRemaining = 0
        lowState = 0f
        midState = 0f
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
        if (absValue <= 0.92f) return value
        val sign = if (value < 0f) -1f else 1f
        val excess = absValue - 0.92f
        val limited = 0.92f + (0.08f * tanh((excess / 0.08f).toDouble()).toFloat())
        return sign * limited.coerceAtMost(1f)
    }
}
