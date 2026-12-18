package io.legado.app.model

import io.legado.app.utils.toastOnUi
import splitties.init.appCtx
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 校验结果与进度存储。
 *
 * - last_result.txt：每行 `OK|FAIL|名称|url|原因|耗时ms`
 * - progress.txt：第一行总条数，其后每行一个已校验完成的 url
 *
 * 服务重启时若总条数一致，则读回已完成集合实现断点续跑。
 */
object CheckResultStore {
    private val dir: File by lazy { File(appCtx.filesDir, "checkSource") }
    private val resultFile: File by lazy { File(dir, "last_result.txt") }
    private val progressFile: File by lazy { File(dir, "progress.txt") }

    private val resultBuffer = StringBuilder()
    private val progressBuffer = StringBuilder()
    private var bufferedCount = 0
    private const val FLUSH_EVERY = 20

    private var sessionTotal = 0
        private set

    /**
     * 本次会话真正落了结果的 url（内存态）。
     *
     * 以前"完成数"靠回读 progress.txt 推算：缓冲还没落盘、写失败、或者某条在
     * checkSource 里抛异常没走到计数那一步，都会让数字和实际入库条数对不上，
     * 出现过 145 条只算 42 条完成。改成以 record 为准的内存集合，
     * 计数与"未返回清单"都从这一份来，不再猜。
     */
    private val sessionDoneSet: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** 本次会话已完成（已落结果）的条数 */
    val sessionDoneCount: Int get() = sessionDoneSet.size

    val resultPath: String get() = resultFile.absolutePath

    fun hasResult(): Boolean = resultFile.exists() && resultFile.length() > 0

    /**
     * 开始一次校验任务。返回已完成的 url 集合（无历史进度时为空）。
     */
    @Synchronized
    fun beginSession(ids: List<String>): Set<String> {
        dir.mkdirs()
        sessionTotal = ids.size
        val fingerprint = "${ids.size}|${ids.hashCode()}"
        val savedHeader = runCatching {
            progressFile.readLines().firstOrNull()?.trim()
        }.getOrNull()
        val done = if (savedHeader == fingerprint && resultFile.exists()) {
            runCatching {
                progressFile.readLines().drop(1)
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .toSet()
            }.getOrDefault(emptySet())
        } else {
            resultBuffer.clear()
            progressBuffer.clear()
            bufferedCount = 0
            resultFile.delete()
            progressFile.writeText("$fingerprint\n")
            emptySet()
        }
        sessionDoneSet.clear()
        sessionDoneSet.addAll(done)
        return done
    }

    /** 最近一次没等到结果的书源 url，界面据此问用户要不要只重跑这几条 */
    @Volatile
    var lastPendingIds: List<String> = emptyList()

    /**
     * 本次会话里还没落结果的 url。
     * 必须在 endSession 之前调用，因为 endSession 会把进度文件删掉。
     */
    @Synchronized
    fun sessionPendingIds(allIds: List<String>): List<String> {
        flush()
        return allIds.filter { it !in sessionDoneSet }
    }

    /**
     * 一次校验正常跑完：删除进度文件，下次是新任务而不是继续上次。
     */
    fun endSession() {
        flush()
        runCatching { progressFile.delete() }
        sessionDoneSet.clear()
    }

    fun reset() {
        dir.mkdirs()
        resultBuffer.clear()
        progressBuffer.clear()
        resultFile.delete()
        progressFile.delete()
        sessionDoneSet.clear()
        bufferedCount = 0
    }

    @Synchronized
    fun record(
        url: String,
        name: String,
        success: Boolean,
        reason: String,
        costMs: Long
    ) {
        val cleanName = name.replace('\n', ' ').replace('|', '/').take(60)
        val cleanReason = reason.replace('\n', ' ').replace('|', '/').take(120)
        resultBuffer
            .append(if (success) "OK" else "FAIL").append('|')
            .append(cleanName).append('|')
            .append(url).append('|')
            .append(cleanReason).append('|')
            .append(costMs).append('\n')
        progressBuffer.append(url).append('\n')
        sessionDoneSet.add(url)
        bufferedCount++
        if (bufferedCount >= FLUSH_EVERY) flush()
    }

    @Synchronized
    fun flush() {
        if (bufferedCount == 0) return
        val ok = runCatching {
            dir.mkdirs()
            resultFile.appendText(resultBuffer.toString())
            progressFile.appendText(progressBuffer.toString())
        }.isSuccess
        // 写失败时保留缓冲以便下次重试；缓冲过大时强制丢弃，避免内存膨胀
        if (ok || bufferedCount > 5000) {
            resultBuffer.clear()
            progressBuffer.clear()
            bufferedCount = 0
        }
    }

    data class Summary(
        val total: Int,
        val ok: Int,
        val fail: Int,
        val failLines: List<String>
    )

    fun readAllLines(): List<String> {
        flush()
        return runCatching { resultFile.readLines() }.getOrDefault(emptyList())
    }

    fun summarize(maxFailLines: Int = 400): Summary {
        val lines = readAllLines()
        val ok = lines.count { it.startsWith("OK|") }
        val failLines = lines.filter { it.startsWith("FAIL|") }
        return Summary(lines.size, ok, failLines.size, failLines.take(maxFailLines))
    }

    fun readResultText(maxFailLines: Int = 400): String {
        val summary = summarize(maxFailLines)
        return buildString {
            appendLine("书源校验结果")
            appendLine("已校验：${summary.total}")
            appendLine("通过：${summary.ok}")
            appendLine("失败：${summary.fail}")
            appendLine()
            appendLine("格式：结果|名称|书源地址|失败原因|耗时毫秒")
            appendLine()
            summary.failLines.forEach { appendLine(it) }
            if (summary.fail > summary.failLines.size) {
                appendLine("……另有 ${summary.fail - summary.failLines.size} 条失败未列出")
            }
        }
    }

    /**
     * 校验结束后提示用户
     * @param pending 因超时或停滞没有返回结果的条数
     */
    fun notifyFinished(pending: Int = 0) {
        flush()
        val summary = summarize(0)
        if (summary.total > 0) {
            if (pending > 0) {
                appCtx.toastOnUi(
                    "校验已收尾：通过 ${summary.ok}，失败 ${summary.fail}，${pending} 条超时未返回"
                )
            } else {
                appCtx.toastOnUi("校验完成：通过 ${summary.ok}，失败 ${summary.fail}")
            }
        }
    }

    /**
     * 把失败的书源按分组计数，便于用户决定后续处理（不自动删除）
     */
    fun groupCounts(): Map<String, Int> {
        val lines = readAllLines().filter { it.startsWith("FAIL|") }
        val counter = HashMap<String, Int>()
        lines.forEach { line ->
            val parts = line.split('|')
            val reason = parts.getOrNull(3)
                ?.substringBefore("，")
                ?.take(12)
                ?.ifBlank { "未知原因" } ?: "未知原因"
            counter[reason] = (counter[reason] ?: 0) + 1
        }
        return counter
    }
}
