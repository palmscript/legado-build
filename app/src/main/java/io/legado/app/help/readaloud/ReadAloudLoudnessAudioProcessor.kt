package io.legado.app.help.readaloud

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.tanh

class ReadAloudLoudnessAudioProcessor : BaseAudioProcessor() {

    @Volatile
    private var targetGain = 1f
    private var currentGain = 1f
    private var rampSamplesRemaining = 0

    // ---- 频段调节 ----
    // 三段一阶滤波：300Hz 以下取低频，1~2kHz 取中频，3kHz 以上取高频。
    // 每采样只有几次乘加，长文本朗读的开销可以忽略。
    private var baseLowDb = 0f
    private var baseMidDb = 0f
    private var baseHighDb = 0f
    private var offsetLowDb = 0f
    private var offsetMidDb = 0f
    private var offsetHighDb = 0f
    @Volatile
    private var gainLow = 1f
    @Volatile
    private var gainMid = 1f
    @Volatile
    private var gainHigh = 1f
    private var lowAlpha = 0.07f
    private var midAlpha = 0.45f
    private var highAlpha = 0.62f
    private var lowState = 0f
    private var midState = 0f
    private var highState = 0f

    /** 预设档位给定的基线（dB），滑条只做微调，两者相加 */
    fun setTone(preset: String) {
        when (preset) {
            "warm" -> {
                baseLowDb = 2f
                baseMidDb = 1f
                baseHighDb = -3f
            }
            "bright" -> {
                baseLowDb = 0f
                baseMidDb = 2f
                baseHighDb = 1f
            }
            "clear" -> {
                baseLowDb = -1f
                baseMidDb = 3f
                baseHighDb = -2f
            }
            else -> {
                baseLowDb = 0f
                baseMidDb = 0f
                baseHighDb = 0f
            }
        }
        applyGains()
    }

    /** 用户滑条的偏移（dB），-6 到 +6 */
    fun setBandOffsets(lowDb: Float, midDb: Float, highDb: Float) {
        offsetLowDb = lowDb
        offsetMidDb = midDb
        offsetHighDb = highDb
        applyGains()
    }

    private fun applyGains() {
        gainLow = dbToGain(baseLowDb + offsetLowDb)
        gainMid = dbToGain(baseMidDb + offsetMidDb)
        gainHigh = dbToGain(baseHighDb + offsetHighDb)
    }

    private fun dbToGain(db: Float): Float = 10f.pow(db / 20f)

    private fun updateToneCoefficients(sampleRate: Int) {
        val rate = sampleRate.coerceAtLeast(8000).toFloat()
        lowAlpha = (1.0 - exp(-2.0 * Math.PI * 300.0 / rate)).toFloat().coerceIn(0.001f, 0.9f)
        midAlpha = (1.0 - exp(-2.0 * Math.PI * 2000.0 / rate)).toFloat().coerceIn(0.001f, 0.98f)
        highAlpha = (1.0 - exp(-2.0 * Math.PI * 3000.0 / rate)).toFloat().coerceIn(0.001f, 0.98f)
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
            lowState += lowAlpha * (input - lowState)
            midState += midAlpha * (input - midState)
            highState += highAlpha * (input - highState)
            val low = lowState
            // 中频 = 2kHz 低通减去 300Hz 低通，只有 300Hz~2kHz 这一段
            val mid = midState - lowState
            // 高频 = 原信号减去 3kHz 低通
            val high = input - highState
            val toned = input +
                (gainLow - 1f) * low +
                (gainMid - 1f) * mid +
                (gainHigh - 1f) * high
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
        highState = 0f
    }

    override fun onReset() {
        targetGain = 1f
        currentGain = 1f
        rampSamplesRemaining = 0
        lowState = 0f
        midState = 0f
        highState = 0f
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
