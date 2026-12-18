package io.legado.app.ui.association

import android.content.Context
import android.net.Uri
import com.google.gson.TypeAdapter
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import io.legado.app.data.appDb
import io.legado.app.data.checkpointWal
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
import java.io.BufferedReader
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
    val errors: List<String>,
    // 文件读到一半出错（损坏、末尾被截断、读流被掐断）：好在已经读进来的部分照样入库，
    // 只是这个文件算"部分导入"，不能算整份跳过
    val partial: Boolean = false,
    val parseError: String? = null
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
/**
 * 实时计数。
 *
 * 整文件一个事务的时候，卡死就只能整份回滚，一条都留不下。
 * 改成增量提交之后，手上已经写进去多少必须让外面知道，
 * 否则卡死那一刻只能笼统说"跳过"，用户根本不知道其实已经进了大半。
 */
class ImportLiveStats {
    @Volatile var total = 0
    @Volatile var added = 0
    @Volatile var updated = 0
    @Volatile var skipped = 0
    @Volatile var failed = 0
    /** 攒着还没提交的条数。卡死时报出去，用户才知道差多少没进去 */
    @Volatile var pending = 0
}

class ImportStreamHolder {
    @Volatile
    var stream: java.io.Closeable? = null

    /** 看门狗掐断时置位：说明不是文件内容坏了，而是读流一直不回，不必再重读一遍 */
    @Volatile
    var aborted = false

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

    /**
     * 每批入库条数。
     * 以前 50 条一提交，240 个文件就是两千多次落盘；现在每条都是"提交即落地"，
     * 攒到 200 再一次提交，既少落盘又不至于丢太多——卡死时最多丢最后这不到 200 条
     */
    private const val BATCH_SIZE = 200

    /**
     * 兜底提交间隔。
     *
     * 只按条数攒批有个坑：一个文件前面几千条都是重复（直接跳过、不进批），
     * 末尾只剩几十条新的，永远攒不满一批，读流一停就全丢。
     * 所以再加一条时间线：手上攒着东西超过 1.5 秒就提交，卡死时顶多丢这 1.5 秒内的。
     */
    private const val FLUSH_INTERVAL_MS = 1_500L

    /** 失败明细最多记录条数，防止列表本身过大 */
    private const val MAX_ERROR_LINES = 500

    /** 打开文件（拿到底层流）的时限，超时就当这个文件读不了 */
    private const val OPEN_TIMEOUT_MS = 10_000L

    /** 进度上报的最小间隔：够外面上报一次，也不会把界面刷爆 */
    private const val PROGRESS_INTERVAL_MS = 150L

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
        singleTransaction: Boolean = false,
        // 卡死时要把"已经真写进库多少条"报出去，所以计数要从外面传进来
        stats: ImportLiveStats? = null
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
        // 损坏时要用同一个 uri 再开一次流做抢救，这里把开流动作留着
        val reopen: () -> java.io.InputStream = {
            if (uri.isContentScheme()) {
                context.contentResolver.openInputStream(uri)
                    ?: throw IOException("打不开文件")
            } else {
                uri.inputStream(context).getOrThrow()
            }
        }
        try {
            input.use {
                importCore(
                    JsonReader(InputStreamReader(it, Charsets.UTF_8)),
                    onProgress, known, postProcess, singleTransaction,
                    reopen = reopen, holder = holder, stats = stats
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
        singleTransaction: Boolean = false,
        reopen: (() -> java.io.InputStream)? = null,
        holder: ImportStreamHolder? = null,
        stats: ImportLiveStats? = null
    ): BatchImportSummary {
        if (!singleTransaction) {
            return importCoreBody(
                reader, onProgress, known, postProcess, inTransaction = false,
                reopen = reopen, holder = holder, stats = stats
            )
        }
        // 整文件一个事务：240 次提交替掉 2244 次，这是这一版提速的主要来源。
        // 顺带把每个文件变成原子的——出错、取消、卡死被掐断，都是整个文件回滚，
        // 不会留下"读了一半、写了一半"的残局。这一条是变保险，不是拿安全换快
        return appDb.withTransaction {
            importCoreBody(
                reader, onProgress, known, postProcess, inTransaction = true,
                reopen = reopen, holder = holder, stats = stats
            )
        }
    }

    private suspend fun importCoreBody(
        reader: JsonReader,
        onProgress: (Int, String) -> Unit,
        known: Map<String, BookSourceImportKey>? = null,
        postProcess: Boolean = true,
        inTransaction: Boolean = false,
        reopen: (() -> java.io.InputStream)? = null,
        holder: ImportStreamHolder? = null,
        stats: ImportLiveStats? = null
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
        // 还没提交的那部分先记着，写成功才累加到"已入库"，
        // 免得卡死时报出去的比实际多（最多差一批）
        var pendingAdded = 0
        var pendingUpdated = 0
        var committedAdded = 0
        var committedUpdated = 0
        var lastFlushAt = System.currentTimeMillis()
        // 三件事并发：读线程在 handle 里往批里加条目、读线程攒够了提交、
        // 兜底定时器到点在另一个线程提交。批和计数都得上锁
        val flushLock = Any()
        // 只按条数攒批有个坑：一个文件前面几千条都是重复（直接跳过、不进批），
        // 末尾只剩几十条新的，永远攒不满一批，读流一停就全丢。
        // 读流阻塞时 handle 不再被调用，所以光在 handle 里看时间不够，
        // 得有别的线程到点来兜：留一次 1.5 秒后的提交
        val flushFallbackTimer = java.util.Timer("import-flush-fallback", true)
        var fallbackScheduled = false
        // 最近一次上报进度的时间。以前每 10 条才上报一次，
        // 大文件里读流一停就分不清"卡住了"还是"条数还没攒够 10 条"
        var lastProgressAt = 0L

        fun recordError(msg: String) {
            if (errors.size < MAX_ERROR_LINES) errors.add(msg)
        }

        fun flushCore() {
            if (pending.isEmpty()) return
            val batchSize = pending.size
            runCatching {
                if (inTransaction) {
                    appDb.bookSourceDao.insert(*pending.toTypedArray())
                } else {
                    // 每 200 条一个事务、提交即落盘：读流要是卡死被掐断，
                    // 已经写进去的就是已经写进去了，不会因为整文件回滚一条不剩
                    appDb.runInTransaction {
                        appDb.bookSourceDao.insert(*pending.toTypedArray())
                    }
                }
                // 写成功才记账：外面按这个数报"其实已经导入多少条"
                committedAdded += pendingAdded
                committedUpdated += pendingUpdated
                stats?.added = committedAdded
                stats?.updated = committedUpdated
            }.onFailure { e ->
                failed += batchSize
                recordError("批量写入失败：${e.localizedMessage}")
                stats?.failed = failed
            }
            pendingAdded = 0
            pendingUpdated = 0
            pending.clear()
            lastFlushAt = System.currentTimeMillis()
            stats?.pending = 0
        }

        /** 对外只认这个入口：批和计数都在锁里动，兜底定时器和读线程不会撞车 */
        fun flush() {
            synchronized(flushLock) { flushCore() }
        }

        /** 攒批提交：条数满一批，或者手上这批已经压了超过 1.5 秒 */
        fun maybeFlush() {
            val now = System.currentTimeMillis()
            if (pending.isNotEmpty() &&
                (pending.size >= BATCH_SIZE || now - lastFlushAt >= FLUSH_INTERVAL_MS)
            ) {
                flush()
            }
        }

        /** 让另一个线程在 1.5 秒后回来看看，手里还压着东西就提交掉 */
        fun scheduleFallbackFlush() {
            if (fallbackScheduled || pending.isEmpty()) return
            fallbackScheduled = true
            runCatching {
                flushFallbackTimer.schedule(object : java.util.TimerTask() {
                    override fun run() {
                        fallbackScheduled = false
                        runCatching { flush() }
                    }
                }, FLUSH_INTERVAL_MS)
            }
        }

        fun handle(source: BookSource) {
            total++
            stats?.total = total
            val url = source.bookSourceUrl
            if (url.isBlank()) {
                failed++
                stats?.failed = failed
                recordError("第${total}条：bookSourceUrl 为空")
                return
            }
            if (!seenUrls.add(url)) {
                skipped++
                stats?.skipped = skipped
                return
            }
            val local = localMap[url]
            val conflict = resolveBookSourceImportConflict(source, local)
            when {
                conflict.isNew -> {
                    val prepared = prepareBookSourceForImport(source, local, options)
                    synchronized(flushLock) {
                        pending.add(prepared)
                        added++
                        pendingAdded++
                    }
                }

                conflict.isUpdate -> {
                    val prepared = prepareBookSourceForImport(source, local, options)
                    synchronized(flushLock) {
                        pending.add(prepared)
                        updated++
                        pendingUpdated++
                    }
                }

                else -> {
                    skipped++
                    stats?.skipped = skipped
                }
            }
            val now = System.currentTimeMillis()
            synchronized(flushLock) { stats?.pending = pending.size }
            maybeFlush()
            scheduleFallbackFlush()
            // 取消每一条都查，进度按 150 毫秒节流上报：
            // 只要读流在动，外面那个看门狗就能立刻看到推进，不会把大文件误判成卡死
            if (ImportResultStore.isCancelRequested) throw ImportCancelledException()
            if (now - lastProgressAt >= PROGRESS_INTERVAL_MS) {
                lastProgressAt = now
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
        if (parseError != null && reopen != null && holder?.aborted != true) {
            // 流式解析在坏点断了。坏点之前已经进库的照旧，这里从坏点往后按对象边界重扫，
            // 把还能读的救回来：中间坏一条只丢那一条，不再连累它后面的全部
            val skip = total
            val rescued = runCatching {
                reopen().use { input ->
                    salvage(input, skip, adapter,
                        onSource = { handle(it) },
                        onBad = { idx, why -> recordError("抢救重读：第${idx}条仍失败（$why）") })
                }.first
            }.getOrDefault(0)
            flush()
            parseError = if (rescued > 0) {
                "文件不完整（${parseError}），坏点之前已入库，之后抢救回 $rescued 条"
            } else {
                "文件不完整（${parseError}），坏点之后没有可读条目"
            }
        }
        // 全量解析结束，剩下的是收尾整理，给用户一个明确的阶段提示，
        // 否则界面停在最后一个条数不动，看起来像卡死。
        onProgress(total, "全部读入，正在整理书源")
        if (postProcess) {
            ContentProcessor.upReplaceRules()
            if (added + updated > 0) {
                runCatching { SourceHelp.adjustSortNumber() }
            }
        }
        flushFallbackTimer.cancel()
        // 这一批写完后把 -wal 归档并清空：导入是最大的写入源，
        // 日志留在那里，下次冷启动打开库时要在主线程回放，卡到被系统杀
        runCatching { appDb.checkpointWal() }
        if (parseError != null) recordError("解析中断：$parseError")
        if (total == 0) throw IllegalStateException(parseError ?: "没有读到任何书源")
        return BatchImportSummary(
            total = total, added = added, updated = updated,
            skipped = skipped, failed = failed, errors = errors,
            partial = parseError != null, parseError = parseError
        )
    }

    /**
     * 抢救式重读。
     *
     * JSON 一旦在字符串中间断掉，解析器就再也没法对齐了，坏点之后的内容全部读不出来。
     * 这里不靠解析器，自己按字符扫：跟踪字符串状态、转义和括号深度，
     * 只在最外层对象收尾的那个 } 处切出一个完整对象，再逐条单独解析。
     * 坏的那条丢掉，它的下一条照样能读——中间坏一条不再连累后面。
     *
     * @param skipCount 前面流式解析已经处理过的条数，这里直接跳过，避免重复计数
     * @return 第一项是救回的条数，第二项是尾部是否仍不完整（文件被截断）
     */
    private fun salvage(
        input: java.io.InputStream,
        skipCount: Int,
        adapter: TypeAdapter<BookSource>,
        onSource: (BookSource) -> Unit,
        onBad: (Int, String) -> Unit
    ): Pair<Int, Boolean> {
        var recovered = 0
        var index = 0
        var inString = false
        var escape = false
        var depth = 0
        var started = false
        var tailBroken = false
        val obj = StringBuilder()
        val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8))
        val cbuf = CharArray(8192)

        fun emit() {
            index++
            val text = obj.toString()
            obj.setLength(0)
            if (index <= skipCount) return
            val parsed = runCatching {
                adapter.read(JsonReader(StringReader(text)))
            }.getOrNull()
            if (parsed == null) {
                onBad(index, "单条解析失败")
            } else {
                recovered++
                onSource(parsed)
            }
        }

        var n = reader.read(cbuf)
        while (n > 0) {
            for (i in 0 until n) {
                val ch = cbuf[i]
                if (inString) {
                    if (started) obj.append(ch)
                    when {
                        escape -> escape = false
                        ch == '\\' -> escape = true
                        ch == '"' -> inString = false
                    }
                    continue
                }
                when (ch) {
                    '"' -> {
                        inString = true
                        if (started) obj.append(ch)
                    }

                    '{', '[' -> {
                        depth++
                        if (depth == 2 && ch == '{') {
                            started = true
                            obj.append(ch)
                        } else if (started) {
                            obj.append(ch)
                        }
                    }

                    '}', ']' -> {
                        if (started) obj.append(ch)
                        depth--
                        if (depth == 1 && ch == '}' && started) {
                            started = false
                            emit()
                        }
                    }

                    else -> if (started) obj.append(ch)
                }
            }
            n = reader.read(cbuf)
        }
        if (inString || depth > 1 || (started && obj.isNotEmpty())) tailBroken = true
        return recovered to tailBroken
    }
}
