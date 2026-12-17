package io.legado.app.ui.association

import android.content.Context
import android.net.Uri
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourceImportKey
import io.legado.app.help.book.ContentProcessor
import io.legado.app.help.config.AppConfig
import io.legado.app.help.http.decompressed
import io.legado.app.help.source.SourceHelp
import io.legado.app.ui.book.source.manage.ImportResultStore
import androidx.room.withTransaction
import io.legado.app.utils.GSON
import io.legado.app.utils.inputStream
import io.legado.app.utils.isContentScheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ResponseBody
import java.io.InputStreamReader
import java.io.IOException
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
 * 当前正在读的流句柄。
 *
 * 用来在两件事上兜底：
 * 1. 卡死时能从外面直接关流：阻塞在 read 里的线程会立刻抛异常退出，
 *    否则协程取消对它无效，这个线程连同流句柄一起挂着；
 * 2. 句柄不会漏。内容提供器对并发句柄数是有上限的，前面漏几个，
 *    后面的文件就会打开一直不回，看起来像"文件突然都打不开了"。
 */
class ImportStreamHolder {
    @Volatile
    var stream: java.io.Closeable? = null

    fun closeQuietly() {
        runCatching { stream?.close() }
        stream = null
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

    /** 打开文件（拿到底层流）的时限，超时就当这个文件读不了 */
    private const val OPEN_TIMEOUT_MS = 10_000L

    /**
     * 从本地文件 URI 导入
     */
    suspend fun importFromUri(
        context: Context,
        uri: Uri,
        onProgress: (Int, String) -> Unit = { _, _ -> },
        // 多个文件按顺序导入时，库里的书源快照没必要每个文件都重读一遍全表；
        // 传进来复用，既省时间也不给堆再压一份几千条的对象
        known: Map<String, BookSourceImportKey>? = null,
        // 批量导入时把收尾交给整批做一次，不要每个文件都去查一遍全表、重算一遍替换规则
        postProcess: Boolean = true,
        holder: ImportStreamHolder? = null,
        // 一个文件包成一个事务：一个文件只提交一次，也不再出现"半个文件写进去了"的中间态
        singleTransaction: Boolean = false
    ): BatchImportSummary = withContext(Dispatchers.IO) {
        // 打开文件这一步会进内容提供器，网盘、分享目录这类来源可能一直不回。
        // 以前没有时限，看门狗也管不到它，整批就停在那一个百分比上。
        // 内容型 URI 直接开流：原来的 uri.inputStream 每次还要先构造一次 DocumentFile
        // 去取文档元信息，等于每个文件多一次跨进程往返。散装书源动辄几百个小文件，
        // 这点开销乘以文件数就是肉眼可见的慢。
        val input = withTimeoutOrNull(OPEN_TIMEOUT_MS) {
            runInterruptible {
                if (uri.isContentScheme()) {
                    context.contentResolver.openInputStream(uri)
                        ?: throw IOException("打不开文件")
                } else {
                    uri.inputStream(context).getOrThrow()
                }
            }
        } ?: throw IOException("打开文件超时（${OPEN_TIMEOUT_MS / 1000} 秒）")
        holder?.stream = input
        try {
            input.use {
                importCore(
                    JsonReader(InputStreamReader(it, Charsets.UTF_8)),
                    onProgress, known, postProcess, singleTransaction
                )
            }
        } finally {
            holder?.stream = null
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
        onProgress: (Int, String) -> Unit,
        known: Map<String, BookSourceImportKey>? = null,
        postProcess: Boolean = true,
        singleTransaction: Boolean = false
    ): BatchImportSummary {
        if (!singleTransaction) {
            return importCoreBody(reader, onProgress, known, postProcess, inTransaction = false)
        }
        // 整文件一个事务：240 次提交替掉 2244 次，这是这一版提速的主要来源。
        // 顺带把每个文件变成原子的——出错、取消、卡死被掐断，都是整个文件回滚，
        // 不会留下"读了一半、写了一半"的残局。这一条是变保险，不是拿安全换快
        return appDb.withTransaction {
            importCoreBody(reader, onProgress, known, postProcess, inTransaction = true)
        }
    }

    private suspend fun importCoreBody(
        reader: JsonReader,
        onProgress: (Int, String) -> Unit,
        known: Map<String, BookSourceImportKey>? = null,
        postProcess: Boolean = true,
        inTransaction: Boolean = false
    ): BatchImportSummary {
        // 上一批点了取消还没清掉标记时，不要白跑一遍
        if (ImportResultStore.isCancelRequested) throw ImportCancelledException()
        val localMap = known
            ?: appDb.bookSourceDao.getImportKeysSync().associateBy { it.bookSourceUrl }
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
                // 现在分两层：单个事务里先 50 条一攒、攒满一次写完，
                // 整个文件再由外层那一个事务统一提交，一个文件只落一次盘。
                if (inTransaction) {
                    appDb.bookSourceDao.insert(*pending.toTypedArray())
                } else {
                    appDb.runInTransaction {
                        appDb.bookSourceDao.insert(*pending.toTypedArray())
                    }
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
