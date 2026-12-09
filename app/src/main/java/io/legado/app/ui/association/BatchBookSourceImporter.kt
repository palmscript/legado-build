package io.legado.app.ui.association

import android.content.Context
import android.net.Uri
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSource
import io.legado.app.help.book.ContentProcessor
import io.legado.app.help.config.AppConfig
import io.legado.app.help.http.decompressed
import io.legado.app.help.source.SourceHelp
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
        onProgress: (Int, String) -> Unit = { _, _ -> }
    ): BatchImportSummary = withContext(Dispatchers.IO) {
        uri.inputStream(context).getOrThrow().use { input ->
            importCore(JsonReader(InputStreamReader(input, Charsets.UTF_8)), onProgress)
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

    private suspend fun importCore(
        reader: JsonReader,
        onProgress: (Int, String) -> Unit
    ): BatchImportSummary {
        val localMap = appDb.bookSourceDao.getAllPartSync().associateBy { it.bookSourceUrl }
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
                appDb.bookSourceDao.insert(*pending.toTypedArray())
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
            if (total % BATCH_SIZE == 0) onProgress(total, "已解析 $total 条")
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
        ContentProcessor.upReplaceRules()
        if (added + updated > 0) {
            runCatching { SourceHelp.adjustSortNumber() }
        }
        if (parseError != null) recordError("解析中断：$parseError")
        if (total == 0) throw IllegalStateException(parseError ?: "没有读到任何书源")
        return BatchImportSummary(total, added, updated, skipped, failed, errors)
    }
}
