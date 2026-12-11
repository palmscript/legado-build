package io.legado.app.help.readaloud

import kotlin.math.pow

/**
 * 听感的公共参数表：八段频点 + 各档增益 + 谐波注入 + 整体预增益。
 *
 * 频点按读屏软件的自定义听感方案对齐（100、180、320、500、1k、2k、4k、6k），
 * 这样“澎湃低音”这类档位提升的是手机扬声器真能放出来的区域，而不是 100Hz 以下。
 */
object ReadAloudTone {

    const val PRESET_ORIGINAL = "original"
    const val PRESET_BALANCED = "balanced"
    const val PRESET_BRIGHT = "bright"
    const val PRESET_THICK = "thick"
    const val PRESET_BASS = "bass"

    /** 八段中心频率，单位 Hz */
    val bandCenters = floatArrayOf(100f, 180f, 320f, 500f, 1000f, 2000f, 4000f, 6000f)

    class Profile(
        val gains: FloatArray,
        /** 低频谐波注入量，0~0.6；手机小喇叭靠它产生“有低音”的错觉 */
        val harmonic: Float,
        /** 整体预增益，dB；抬得越高扣得越多，避免削波后发糊 */
        val preGainDb: Float
    )

    private val original = Profile(
        floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f), 0f, 0f
    )
    private val balanced = Profile(
        floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, -4f, -7f), 0f, 0f
    )
    private val bright = Profile(
        floatArrayOf(-1f, -1f, -1f, 0f, 1f, 2f, 2f, 1f), 0f, 0f
    )
    private val thick = Profile(
        floatArrayOf(1f, 1f, 2f, 2f, 1f, 0f, -5f, -7f), 0.25f, -1.5f
    )
    private val bass = Profile(
        floatArrayOf(1f, 1f, 2f, 1f, 0f, -1f, -6f, -8f), 0.5f, -1.5f
    )

    /** 诊断档：只把 1kHz、2kHz 各抬 6dB，听不出变化就说明处理没落到音频上 */
    private val test = Profile(
        floatArrayOf(0f, 0f, 0f, 0f, 6f, 6f, 0f, 0f), 0f, -1f
    )

    fun profileOf(preset: String): Profile {
        return when (preset) {
            PRESET_BALANCED, "warm" -> balanced
            PRESET_BRIGHT, "clear" -> bright
            PRESET_THICK -> thick
            PRESET_BASS -> bass
            "test" -> test
            else -> original
        }
    }

    fun dbToGain(db: Float): Float = 10f.pow(db / 20f)
}

/**
 * 八段并联带通均衡，外加低频谐波注入。
 *
 * 每段用状态变量滤波器，中心频率与带宽固定，增益随时可改；
 * 状态保存在实例里，换段朗读时调用 [reset]，避免上一段的尾巴串到下一段。
 */
class ReadAloudToneFilter {

    private val ic1 = FloatArray(8)
    private val ic2 = FloatArray(8)
    private val a1 = FloatArray(8)
    private val a2 = FloatArray(8)
    private val a3 = FloatArray(8)

    private var gains = FloatArray(8) { 1f }
    private var harmonic = 0f
    private var preGain = 1f
    private var harmonicSide = 0f
    private var harmonicIc1 = 0f
    private var harmonicIc2 = 0f
    private var harmonicA1 = 0f
    private var harmonicA2 = 0f
    private var harmonicA3 = 0f
    private var harmonicK = 0.7f
    private var sampleRate = 0

    /** 拓扑变换状态变量滤波器，对高中心频率（6kHz）也稳定 */
    fun configure(sampleRate: Int) {
        if (sampleRate == this.sampleRate && sampleRate > 0) return
        this.sampleRate = sampleRate
        val rate = sampleRate.coerceAtLeast(8000).toFloat()
        val k = 0.35f
        for (i in 0 until 8) {
            val fc = ReadAloudTone.bandCenters[i].coerceAtMost(rate * 0.45f)
            val g = kotlin.math.tan(Math.PI * fc / rate).toFloat()
            a1[i] = 1f / (1f + g * (g + k))
            a2[i] = g * a1[i]
            a3[i] = g * a2[i]
        }
        // 谐波要落在 500Hz 以上：手机扬声器 300Hz 以下基本没有输出，
        // 把低频能量折成 400~900Hz 的谐波，耳朵才会觉得“底下有东西”。
        val hFc = HARMONIC_BAND.coerceAtMost(rate * 0.45f)
        val hG = kotlin.math.tan(Math.PI * hFc / rate).toFloat()
        harmonicA1 = 1f / (1f + hG * (hG + harmonicK))
        harmonicA2 = hG * harmonicA1
        harmonicA3 = hG * harmonicA2
        reset()
    }

    fun setProfile(preset: String) {
        val profile = ReadAloudTone.profileOf(preset)
        val next = FloatArray(8)
        for (i in 0 until 8) {
            next[i] = ReadAloudTone.dbToGain(profile.gains[i])
        }
        gains = next
        harmonic = profile.harmonic
        preGain = ReadAloudTone.dbToGain(profile.preGainDb)
    }

    fun reset() {
        java.util.Arrays.fill(ic1, 0f)
        java.util.Arrays.fill(ic2, 0f)
        harmonicSide = 0f
        harmonicIc1 = 0f
        harmonicIc2 = 0f
    }

    fun process(input: Float): Float {
        var sum = input
        var lowBandSum = 0f
        for (i in 0 until 8) {
            val v3 = input - ic2[i]
            val v1 = a1[i] * ic1[i] + a2[i] * v3
            val v2 = ic2[i] + a2[i] * ic1[i] + a3[i] * v3
            ic1[i] = 2f * v1 - ic1[i]
            ic2[i] = 2f * v2 - ic2[i]
            val gain = gains[i]
            if (gain != 1f) {
                sum += (gain - 1f) * v1
            }
            if (i < 3) {
                lowBandSum += v1 * gain.coerceAtMost(2f)
            }
        }
        if (harmonic > 0f) {
            // 低频包络 → 平方只留二次谐波（不含基频，不会把低频再堆一遍）
            // → 高通到 500Hz 以上 → 按比例混回主信号。
            harmonicSide += 0.15f * (lowBandSum - harmonicSide)
            if (!harmonicSide.isFinite() || kotlin.math.abs(harmonicSide) < 0.05f) {
                // 静音段、或者状态跑飞了，直接不加，免得铺一层底噪或把波形顶爆
                return sum * preGain
            }
            val squared = harmonicSide * harmonicSide
            val hv3 = squared - harmonicIc2
            val hv1 = harmonicA1 * harmonicIc1 + harmonicA2 * hv3
            val hv2 = harmonicIc2 + harmonicA2 * harmonicIc1 + harmonicA3 * hv3
            harmonicIc1 = 2f * hv1 - harmonicIc1
            harmonicIc2 = 2f * hv2 - harmonicIc2
            val highPass = squared - harmonicK * hv1 - hv2
            if (!highPass.isFinite()) {
                harmonicIc1 = 0f
                harmonicIc2 = 0f
                return sum * preGain
            }
            // 谐波只是给耳朵一个“底下有东西”的暗示，一旦让它自由生长就是满幅方波，
            // 那种波形会被部分手机的扬声器保护当成故障信号直接切掉输出。
            val injection = (highPass * harmonic * HARMONIC_LEVEL).coerceIn(-HARMONIC_LIMIT, HARMONIC_LIMIT)
            sum += injection
        }
        return sum * preGain
    }

    private companion object {
        /** 谐波高通的转折频率 */
        const val HARMONIC_BAND = 500f

        /** 谐波混入的固定倍数，与 [ReadAloudTone.Profile.harmonic] 相乘 */
        const val HARMONIC_LEVEL = 3.2f

        /** 谐波注入的硬上限，宁可少一点，也不让波形变成方波 */
        const val HARMONIC_LIMIT = 0.22f
    }
}
