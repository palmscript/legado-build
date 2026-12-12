package io.legado.app.help

import android.os.SystemClock
import io.legado.app.utils.getPrefString
import io.legado.app.utils.putPrefString
import splitties.init.appCtx

/**
 * 记录上一次启动各阶段花了多少时间。
 *
 * 为什么要有这个：启动慢到底慢在哪，靠感觉判断不了。
 * 这里只做两件事——在主线程的关键节点打点，把结果写进配置；
 * 用户进“其它设置”就能听到上次启动的总耗时和分项。
 *
 * 只在主线程走过的那一段计时，后台协程不计入，
 * 因为后台任务再多也不该让界面转圈。
 */
object StartupCost {

    private const val KEY = "startup_cost_last"

    private var origin = 0L
    private val marks = LinkedHashMap<String, Long>()

    fun begin() {
        origin = SystemClock.uptimeMillis()
        marks.clear()
    }

    fun mark(label: String) {
        if (origin <= 0L) return
        marks[label] = SystemClock.uptimeMillis() - origin
    }

    fun finish() {
        if (origin <= 0L) return
        marks["主线程结束"] = SystemClock.uptimeMillis() - origin
        origin = 0L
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
