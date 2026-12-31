package io.legado.app.help.readaloud

import kotlin.math.pow

/**
 * 听感的公共参数表：八段频点 + 各档增益 + 整体预增益。
 *
 * 频点按读屏软件的自定义听感方案对齐（100、180、320、500、1k、2k、4k、6k）。
 * 每档的骨架都一样：低频往上抬、1kHz 往下压、4kHz 以上基本不动。
 * 之所以不砍高频：低频感是低频抬升和中频下压拉出来的相对关系，
 * 把高频削掉只会让整体塌下去，听起来发闷、发扁、没有圆润感。
 * 全程幅度压在正负六分贝出头，预增益最多扣两分贝。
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
        /** 低频谐波注入量，当前一律为 0，留字段兼容旧调用 */
        val harmonic: Float,
        /** 整体预增益，dB；只用来给峰值留一点余地，不做大负增益兜底 */
        val preGainDb: Float
    )

    private val original = Profile(
        floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f), 0f, 0f
    )

    /** 温润均衡：低频缓升，千赫轻压，高频微抬，整体没有明显偏向 */
    private val balanced = Profile(
        floatArrayOf(2.4f, 3.9f, 1.8f, -0.6f, -2.1f, -1.2f, 0.6f, 1.2f), 0f, 0f
    )

    /** 通透高亮：中高频抬起来，低频也跟着抬，亮而不闷 */
    private val bright = Profile(
        floatArrayOf(3.6f, 2.4f, 1.2f, 0.6f, -2.1f, 0.6f, 2.4f, 1.2f), 0f, -2f
    )

    /** 醇厚饱满：低频与五百赫兹同时抬，千赫不压反抬，中间那段变厚 */
    private val thick = Profile(
        floatArrayOf(4.5f, 3.9f, 1.2f, 3.0f, 1.6f, -2.4f, 0.9f, 0.6f), 0f, -2f
    )

    /** 澎湃低音：低频推到底，两千赫兹以下全抬，四五千赫兹只轻降 */
    private val bass = Profile(
        floatArrayOf(6.6f, 4.8f, 3.3f, 0f, 0f, -2.4f, -0.9f, -0.6f), 0f, -2f
    )

    /** 诊断档：只把 1kHz、2kHz 各抬 4dB，听不出变化就说明处理没落到音频上 */
    private val test = Profile(
        floatArrayOf(0f, 0f, 0f, 0f, 4f, 4f, 0f, 0f), 0f, 0f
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
 * 八段并联带通均衡。
 *
 * 每段用状态变量滤波器，中心频率与带宽固定，增益随时可改；
 * 状态保存在实例里，换句朗读时调用 [reset]，避免上一句的尾巴串到下一句。
 *
 * 关键一条：中心频率离奈奎斯特太近的频段整段跳过，不参与运算。
 * 采样率低的时候（引擎常常只给 8k、16k），硬算这些频段的系数会发散，
 * 或者退化成一个极窄的共振峰，灌进喇叭就是尖锐、破音、有时直接没声。
 */
class ReadAloudToneFilter {

    private val ic1 = FloatArray(8)
    private val ic2 = FloatArray(8)
    private val a1 = FloatArray(8)
    private val a2 = FloatArray(8)
    private val a3 = FloatArray(8)
    private val skipped = BooleanArray(8)

    private var gains = FloatArray(8) { 1f }
    private var preGain = 1f
    private var sampleRate = 0

    /** 本次配置跳过了几个频段，写进诊断用 */
    var skippedBands = 0
        private set

    fun configure(sampleRate: Int) {
        if (sampleRate == this.sampleRate && sampleRate > 0) return
        this.sampleRate = sampleRate
        val rate = sampleRate.coerceAtLeast(8000).toFloat()
        val nyquist = rate * 0.5f
        // 阻尼系数 k = 1/Q。内置方案八段的 Q 全是 1.0，所以这里必须取 1.0。
        // 早先取 0.35（Q≈2.86）属于窄带高 Q，滤波器自己会振铃、峰顶被顶出去，
        // 三段低频一叠，灌进喇叭就是爆音、尖锐、有时直接没声——参数本身没错，错在 Q。
        val k = 1.0f
        var skip = 0
        for (i in 0 until 8) {
            val fc = ReadAloudTone.bandCenters[i]
            // 采信上限从 0.87 收到 0.75：16k 采样的奈奎斯特是 8k，
            // 6000Hz 那一段贴着边缘，Q=1 的带通在边缘相位畸变最重，
            // 它就是残余爆音的来源。收窄之后 6k 在 16k 下直接跳过，不再硬算。
            val usable = fc <= nyquist * 0.75f
            skipped[i] = !usable
            if (!usable) {
                skip++
                a1[i] = 0f
                a2[i] = 0f
                a3[i] = 0f
                continue
            }
            val g = kotlin.math.tan(Math.PI.toFloat() * fc / rate)
            a1[i] = 1f / (1f + g * (g + k))
            a2[i] = g * a1[i]
            a3[i] = g * a2[i]
        }
        skippedBands = skip
        reset()
    }

    fun setProfile(preset: String) {
        val profile = ReadAloudTone.profileOf(preset)
        val next = FloatArray(8)
        for (i in 0 until 8) {
            next[i] = ReadAloudTone.dbToGain(profile.gains[i])
        }
        gains = next
        // 抬高某个频段之前先整体留出同样的余量（headroom），净增益永远不超过 1。
        // 否则引擎把音量拉满、波形本来就在满刻度，再抬 6.6dB 低音，波峰直接顶平，
        // 听感就是爆音。这样改相对频响不变，只是整体电平压下去一点，绝不会削波。
        val maxBoostDb = (profile.gains.maxOrNull() ?: 0f).coerceAtLeast(0f)
        preGain = ReadAloudTone.dbToGain(profile.preGainDb - maxBoostDb)
    }

    fun reset() {
        java.util.Arrays.fill(ic1, 0f)
        java.util.Arrays.fill(ic2, 0f)
    }

    fun process(input: Float): Float {
        var sum = input
        for (i in 0 until 8) {
            if (skipped[i]) continue
            val gain = gains[i]
            if (gain == 1f) continue
            val v3 = input - ic2[i]
            val v1 = a1[i] * ic1[i] + a2[i] * v3
            val v2 = ic2[i] + a2[i] * ic1[i] + a3[i] * v3
            ic1[i] = 2f * v1 - ic1[i]
            ic2[i] = 2f * v2 - ic2[i]
            sum += (gain - 1f) * v1
        }
        return sum * preGain
    }

}
