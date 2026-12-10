package io.legado.app.ui.book.source.manage

import splitties.init.appCtx
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 批量导入的运行状态与结果落地。
 *
 * 导入跑在应用级作用域里，页面可能先被关掉，结果必须先写盘；
 * 页面再回来时从这里读，避免"结果框一次都没出现过"。
 */
object ImportResultStore {

    private val running = AtomicBoolean(false)

    /** 用户点了「取消导入」：导入循环在同一条协程里自查，不靠别的手段打断 */
    private val cancelRequested = AtomicBoolean(false)

    val isCancelRequested: Boolean get() = cancelRequested.get()

    fun requestCancel() {
        cancelRequested.set(true)
    }

    fun clearCancel() {
        cancelRequested.set(false)
    }

    /** 是否有一批导入正在跑（用于暂停列表的全量刷新） */
    val isRunning: Boolean get() = running.get()

    fun setRunning(value: Boolean) {
        running.set(value)
    }

    private fun resultFile(): File = File(appCtx.filesDir, "last_batch_import_result.txt")

    fun saveResult(text: String) {
        runCatching { resultFile().writeText(text, Charsets.UTF_8) }
    }

    fun hasPendingResult(): Boolean = resultFile().exists()

    /** 读出结果但不删除，用户确实看过之后再 clear() */
    fun peekResult(): String? =
        runCatching {
            resultFile().takeIf { it.exists() }?.readText(Charsets.UTF_8)
        }.getOrNull()

    fun clear() {
        runCatching { resultFile().delete() }
    }
}
