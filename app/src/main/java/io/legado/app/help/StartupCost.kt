package io.legado.app.help

import android.os.Build
import android.os.Process
import android.os.SystemClock
import io.legado.app.utils.getPrefString
import io.legado.app.utils.putPrefString
import splitties.init.appCtx

/**
 * 记录上一次启动各阶段花了多少时间。
 *
 * 为什么要从“进程创建”算起：启动慢到底慢在哪，靠感觉判断不了。
 * 早先只从 Application.onCreate 第一行开始算，看不到类加载、dex 校验这一截，
 * 而那一截恰恰是低端机上最容易被忽略的一段。现在起点换成进程创建时刻，
 * 终点分两处：应用初始化结束、首屏可见。两者一减，就知道是代码慢还是界面慢。
 *
 * 用户进“其它设置 → 上次启动耗时”能听到完整分项。
 */
object StartupCost {

    private const val KEY = "startup_cost_last"

    private var origin = 0L
    private val marks = LinkedHashMap<String, Long>()

    private val startPoint: Long
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            Process.getStartElapsedRealtime()
        } else {
            SystemClock.elapsedRealtime()
        }

    private fun cost(): Long = SystemClock.elapsedRealtime() - origin

    fun begin() {
        origin = startPoint
        marks.clear()
    }

    fun mark(label: String) {
        if (origin <= 0L) return
        marks[label] = cost()
    }

    /** Application 走完先落一版；首屏出来后会被带首屏数据的版本覆盖 */
    fun finish() {
        if (origin <= 0L) return
        marks["应用初始化完成"] = cost()
        write()
    }

    /**
     * 首屏可见时调用。到这里才把“进程到界面能用”这段完整记下来，
     * 写到同一个键，用户看到的永远是最新的那一版。
     */
    fun firstFrame(label: String = "首屏可见") {
        if (origin <= 0L) return
        marks[label] = cost()
        write()
        origin = 0L
    }

    private fun write() {
        val sb = StringBuilder()
        marks.forEach { (label, cost) ->
            if (sb.isNotEmpty()) sb.append("，")
            sb.append(label).append(" ").append(cost).append(" 毫秒")
        }
        appCtx.putPrefString(KEY, sb.toString())
    }

    private const val EMPTY_TIP = "还没有记录，完整重启一次再来看"

    /** 给设置项当摘要用 */
    val summary: String
        get() = appCtx.getPrefString(KEY, EMPTY_TIP) ?: EMPTY_TIP
}
