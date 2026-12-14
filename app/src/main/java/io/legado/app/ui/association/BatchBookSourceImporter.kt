package io.legado.app.ui.association

import android.content.Context
import android.net.Uri
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.help.book.ContentProcessor
import io.legado.app.help.config.AppConfig
import io.legado.app.help.http.decompressed
import io.legado.app.help.source.SourceHelp
import io.legado.app.ui.book.source.manage.ImportResultStore
import io.legado.app.utils.GSON
import io.legado.app.utils.inputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ResponseBody
import java.io.InputStream
import java.io.InputStreamReader
import java.io.StringReader

/**
 * 大批量书源导入结果
 */
data class BatchImportSummary(
    val total: Int,
    val added: Int,
    val updated: Int,
    val skipped: Int,
    val failed: Int,
    val errors: List<String>
) {
    fun toReadableText(): String = buildString {
        appendLine("书源导入完成（逐行滑动可逐条听结果）")
        appendLine("解析总数：$total")
        appendLine("新增：$added")
        appendLine("覆盖更新：$updated")
        appendLine("跳过：$skipped")
        appendLine("失败：$failed")
        if (errors.isNotEmpty()) {
            appendLine()
            appendLine("失败明细：")
            errors.forEach { appendLine(it) }
        }
    }
}

/** 用户在进度对话框里点了取消 */
class ImportCancelledException : Exception("批量导入被用户取消")

/**
 * 流式批量导入：逐条解析、分批入库，避免一次性把全部书源读进内存导致 OOM。
 * 文件、网络响应、纯文本三种来源共用同一套解析与入库逻辑。
 */
object BatchBookSourceImporter {

    /** 每批入库条数，控制单次内存峰值 */
    private const val BATCH_SIZE = 50

    /** 失败明细最多记录条数，防止列表本身过大 */
    private const val MAX_ERROR_LINES = 500

    /**
     * 从本地文件 URI 导入
     */
    suspend fun importFromUri(
        context: Context,
        uri: Uri,
        onProgress: (Int, String) -> Unit = { _, _ -> },
        // 多个文件按顺序导入时，库里的书源快照没必要每个文件都重读一遍全表；
        // 传进来复用，既省时间也不给堆再压一份几千条的对象
        known: Map<String, BookSourcePart>? = null,
        // 批量导入时把收尾交给整批做一次，不要每个文件都去查一遍全表、重算一遍替换规则
        postProcess: Boolean = true
    ): BatchImportSummary = withContext(Dispatchers.IO) {
        uri.inputStream(context).getOrThrow().use { input ->
            importCore(
                JsonReader(InputStreamReader(input, Charsets.UTF_8)),
                onProgress, known, postProcess
            )
        }
    }

    /**
     * 从纯文本导入（粘贴、分享进来的大段 JSON）
     */
    suspend fun importFromText(
        text: String,
        onProgress: (Int, String) -> Unit = { _, _ -> }
    ): BatchImportSummary = withContext(Dispatchers.IO) {
        importCore(JsonReader(StringReader(text)), onProgress)
    }

    /**
     * 从网络响应导入，无 4MB 限制
     */
    suspend fun importFromResponse(
        body: ResponseBody,
        onProgress: (Int, String) -> Unit = { _, _ -> }
    ): BatchImportSummary = withContext(Dispatchers.IO) {
        body.decompressed().byteStream().use { input ->
            importCore(JsonReader(InputStreamReader(input, Charsets.UTF_8)), onProgress)
        }
    }

    /**
     * 预估一个文件里有多少条书源：只扫原始字节找 "bookSourceUrl"，不解析 JSON。
     * 解析本身是 CPU 重活，这一步只是顺序读，代价远小于解析，能换来进度对话框的分母。
     * 预估失败（网络流、格式异常）时返回 null，界面就只报已解析条数。
     */
    suspend fun estimateSourceCount(context: Context, uri: Uri): Int? = withContext(Dispatchers.IO) {
        runCatching {
            val key = "\"bookSourceUrl\"".toByteArray(Charsets.UTF_8)
            var count = 0
            uri.inputStream(context).getOrThrow().use { input ->
                val buf = ByteArray(1 shl 16)
                var carry = ByteArray(0)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    val chunk = ByteArray(carry.size + read)
                    System.arraycopy(carry, 0, chunk, 0, carry.size)
                    System.arraycopy(buf, 0, chunk, carry.size, read)
                    var i = 0
                    val limit = chunk.size - key.size
                    while (i <= limit) {
                        var matched = true
                        var j = 0
                        while (j < key.size) {
                            if (chunk[i + j] != key[j]) {
                                matched = false
                                break
                            }
                            j++
                        }
                        if (matched) {
                            count++
                            i += key.size
                        } else {
                            i++
                        }
                    }
                    val keep = minOf(key.size - 1, chunk.size)
                    carry = chunk.copyOfRange(chunk.size - keep, chunk.size)
                }
            }
            count
        }.getOrNull()?.takeIf { it > 0 }
    }

    private suspend fun importCore(
        reader: JsonReader,
        onProgress: (Int, String) -> Unit,
        known: Map<String, BookSourcePart>? = null,
        postProcess: Boolean = true
    ): BatchImportSummary {
        // 上一批点了取消还没清掉标记时，不要白跑一遍
        if (ImportResultStore.isCancelRequested) throw ImportCancelledException()
        val localMap = known
            ?: appDb.bookSourceDao.getAllPartSync().associateBy { it.bookSourceUrl }
        val options = BookSourceImportOptions(
            keepName = AppConfig.importKeepName,
            keepGroup = AppConfig.importKeepGroup,
            keepEnable = AppConfig.importKeepEnable,
            groupName = null,
            addGroup = false
        )
        val adapter = GSON.getAdapter(BookSource::class.java)

        var total = 0
        var added = 0
        var updated = 0
        var skipped = 0
        var failed = 0
        val errors = ArrayList<String>()
        val seenUrls = HashSet<String>()
        val pending = ArrayList<BookSource>(BATCH_SIZE)

        fun recordError(msg: String) {
            if (errors.size < MAX_ERROR_LINES) errors.add(msg)
        }

        fun flush() {
            if (pending.isEmpty()) return
            runCatching {
                // 以前一批 50 条各自独立提交：每条都是一次事务、一次磁盘落盘，
                // 一千多条下来就是一千多次 fsync，越到后面越慢，界面看着像卡死。
                // 包进同一个事务，50 条只提交一次。
                appDb.runInTransaction {
                    appDb.bookSourceDao.insert(*pending.toTypedArray())
                }
            }.onFailure { e ->
                failed += pending.size
                recordError("批量写入失败：${e.localizedMessage}")
            }
            pending.clear()
        }

        fun handle(source: BookSource) {
            total++
            val url = source.bookSourceUrl
            if (url.isBlank()) {
                failed++
                recordError("第${total}条：bookSourceUrl 为空")
                return
            }
            if (!seenUrls.add(url)) {
                skipped++
                return
            }
            val local = localMap[url]
            val conflict = resolveBookSourceImportConflict(source, local)
            when {
                conflict.isNew -> {
                    pending.add(prepareBookSourceForImport(source, local, options))
                    added++
                }

                conflict.isUpdate -> {
                    pending.add(prepareBookSourceForImport(source, local, options))
                    updated++
                }

                else -> skipped++
            }
            if (pending.size >= BATCH_SIZE) flush()
            // 以前每 50 条才回一次进度，最后不足 50 的那一段完全不刷新，
            // 停在第 1150 条这种位置看着就像死了。改成每 10 条回一次，取消也更跟手。
            if (total % 10 == 0) {
                if (ImportResultStore.isCancelRequested) throw ImportCancelledException()
                onProgress(total, source.bookSourceName.ifBlank { "未命名书源" })
            }
        }

        var parseError: String? = null
        runCatching {
            when (reader.peek()) {
                JsonToken.BEGIN_ARRAY -> {
                    reader.beginArray()
                    while (reader.hasNext()) {
                        val result = runCatching { adapter.read(reader) }
                        val parsed = result.getOrNull()
                        if (parsed != null) {
                            handle(parsed)
                        } else {
                            total++
                            failed++
                            val reason = result.exceptionOrNull()?.message ?: "条目为空"
                            recordError("第${total}条解析失败：$reason")
                            if (reader.peek() != JsonToken.END_ARRAY) {
                                runCatching { reader.skipValue() }
                            }
                        }
                    }
                    reader.endArray()
                }

                JsonToken.BEGIN_OBJECT -> {
                    val parsed = adapter.read(reader)
                    if (parsed == null) {
                        failed++
                        recordError("解析失败：条目为空")
                    } else {
                        handle(parsed)
                    }
                }

                else -> throw IllegalStateException("不是书源文件")
            }
        }.onFailure {
            parseError = it.localizedMessage ?: "读取失败"
        }
        flush()
        // 全量解析结束，剩下的是收尾整理，给用户一个明确的阶段提示，
        // 否则界面停在最后一个条数不动，看起来像卡死。
        onProgress(total, "全部读入，正在整理书源")
        if (postProcess) {
            ContentProcessor.upReplaceRules()
            if (added + updated > 0) {
                runCatching { SourceHelp.adjustSortNumber() }
            }
        }
        if (parseError != null) recordError("解析中断：$parseError")
        if (total == 0) throw IllegalStateException(parseError ?: "没有读到任何书源")
        return BatchImportSummary(total, added, updated, skipped, failed, errors)
    }
}
