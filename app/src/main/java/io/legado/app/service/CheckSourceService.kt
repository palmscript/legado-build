package io.legado.app.service

import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.lifecycle.lifecycleScope
import com.script.ScriptException
import io.legado.app.R
import io.legado.app.base.BaseService
import io.legado.app.constant.AppConst
import io.legado.app.constant.BookSourceType
import io.legado.app.constant.EventBus
import io.legado.app.constant.IntentAction
import io.legado.app.constant.NotificationId
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.exception.ContentEmptyException
import io.legado.app.exception.NoStackTraceException
import io.legado.app.exception.TocEmptyException
import io.legado.app.help.IntentData
import io.legado.app.help.source.exploreKinds
import io.legado.app.model.CheckResultStore
import io.legado.app.model.CheckSource
import io.legado.app.model.Debug
import io.legado.app.model.webBook.WebBook
import io.legado.app.ui.book.source.manage.BookSourceActivity
import io.legado.app.utils.activityPendingIntent
import io.legado.app.utils.onEachParallel
import io.legado.app.utils.postEvent
import io.legado.app.constant.AppLog
import io.legado.app.utils.servicePendingIntent
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import org.mozilla.javascript.WrappedException
import splitties.init.appCtx
import splitties.systemservices.notificationManager
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.Executors
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 校验书源
 */
class CheckSourceService : BaseService() {
    private val threadCount = checkThreadCount()
    /** 停滞判定轮数（每轮 30 秒），随单项时限放大 */
    private val stallRoundsLimit: Int
        get() = maxOf(8, ((CheckSource.timeout * 4) / 30_000L).toInt())
    private var searchCoroutine =
        Executors.newFixedThreadPool(threadCount).asCoroutineDispatcher()
    private var notificationMsg = appCtx.getString(R.string.service_starting)
    private var checkJob: Job? = null

    /** 停滞看门狗：剩下几条卡在不可中断的请求里时，按已完成的结果收尾 */
    private var stallWatchJob: Job? = null
    private var originSize = 0
    // 完成数直接以“已落结果”为准：以前自己在 onEach 里 ++，
    // 某条在 checkSource 里抛异常提前返回时就不加了，145 条只算 42 条
    private val finishCount: Int
        get() = CheckResultStore.sessionDoneCount

    /** 本批要校验的全部 url，停滞收尾时用来算哪些还没回来 */
    private var sessionIds: List<String> = emptyList()

    /** 停滞收尾时留下的未返回条数，onDestroy 要把这个数交出去，而不是一律报 0 */
    private var stalledPending = 0

    private val notificationBuilder by lazy {
        NotificationCompat.Builder(this, AppConst.channelIdReadAloud)
            .setSmallIcon(R.drawable.ic_network_check)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentTitle(getString(R.string.check_book_source))
            .setContentIntent(
                activityPendingIntent<BookSourceActivity>("activity")
            )
            .addAction(
                R.drawable.ic_stop_black_24dp,
                getString(R.string.cancel),
                servicePendingIntent<CheckSourceService>(IntentAction.stop)
            )
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            IntentAction.start -> IntentData.get<List<String>>("checkSourceSelectedIds")?.let {
                check(it)
            }

            IntentAction.resume -> upNotification()
            IntentAction.stop -> stopSelf()
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onDestroy() {
        super.onDestroy()
        CheckResultStore.flush()
        Debug.finishChecking()
        searchCoroutine.close()
        postEvent(EventBus.CHECK_SOURCE_DONE, stalledPending)
        notificationManager.cancel(NotificationId.CheckSourceService)
    }

    private fun check(ids: List<String>) {
        if (checkJob?.isActive == true) {
            toastOnUi("已有书源在校验,等完成后再试")
            return
        }
        Debug.clearCheckingCache()
        val doneSet = CheckResultStore.beginSession(ids)
        sessionIds = ids
        if (doneSet.isNotEmpty()) {
            toastOnUi("上次已校验 ${doneSet.size} 条，本次从断点继续")
        }
        val pending = ids.filter { it !in doneSet }
        checkJob = lifecycleScope.launch(searchCoroutine) {
            flow {
                // 分批查询，避免 1800+ 条逐条查库，同时控制内存峰值
                pending.chunked(200).forEach { chunk ->
                    appDb.bookSourceDao.getBookSourcesByIds(chunk).forEach {
                        emit(it)
                    }
                }
            }.onStart {
                originSize = ids.size
                notificationMsg = getString(R.string.progress_show, "", finishCount, originSize)
                upNotification()
            }.onEachParallel(threadCount) {
                checkSource(it)
            }.onEach {
                notificationMsg = getString(
                    R.string.progress_show,
                    it.bookSourceName,
                    finishCount,
                    originSize
                )
                upNotification()
                appDb.bookSourceDao.update(it)
            }.onCompletion { cause ->
                stallWatchJob?.cancel()
                CheckResultStore.flush()
                if (cause == null) {
                    CheckResultStore.notifyFinished()
                    CheckResultStore.endSession()
                }
                stopSelf()
            }.collect()
        }
        startStallWatch(ids.size)
    }

    /**
     * 停滞看门狗。
     *
     * 现实里总有几条书源连到无响应或者只回一点点就不动的地址，
     * withTimeout 抛得出来，可底下那次同步请求还占着线程不放手，
     * 于是进度条就停在 99% 一动不动，用户只能自己去取消。
     * 这里改成：一分钟没有任何推进，就按已经完成的结果收尾，把数字交出来。
     */
    private fun startStallWatch(total: Int) {
        stallWatchJob?.cancel()
        stallWatchJob = lifecycleScope.launch {
            var lastFinish = -1
            var staleRounds = 0
            while (isActive) {
                delay(30_000L)
                if (finishCount >= total) break
                if (finishCount == lastFinish) {
                    staleRounds++
                    // 一轮 30 秒，阈值跟着单项时限放大：默认 30 秒时约 4 分钟，
                    // 调到 180 秒时约 12 分钟，避免慢源正跑着被判死
                    if (staleRounds >= stallRoundsLimit) {
                        // 先算清楚哪些还没回来，再 endSession——它会删进度文件
                        val pendingIds = CheckResultStore.sessionPendingIds(sessionIds)
                        CheckResultStore.lastPendingIds = pendingIds
                        stalledPending = pendingIds.size
                        AppLog.put("书源校验停滞在 $finishCount/$total，按已完成结果收尾，${pendingIds.size} 条未返回")
                        dumpPending(pendingIds)
                        CheckResultStore.flush()
                        CheckResultStore.notifyFinished(pendingIds.size)
                        CheckResultStore.endSession()
                        checkJob?.cancel()
                        stopSelf()
                        break
                    }
                } else {
                    staleRounds = 0
                    lastFinish = finishCount
                }
            }
        }
    }

    /**
     * 把没等到结果的书源写成一份清单，带名称、地址和它们最后停在哪一步。
     * 文件落在应用私有目录的 check_source_pending.txt。
     */
    private fun dumpPending(pendingIds: List<String>) = kotlin.runCatching {
        val dir = getExternalFilesDir(null) ?: filesDir
        val f = File(dir, "check_source_pending.txt")
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
        val text = buildString {
            appendLine("导出时间：${fmt.format(Date())}")
            appendLine("本次共 ${sessionIds.size} 条，未返回 ${pendingIds.size} 条")
            appendLine("单项时限 ${CheckSource.timeout / 1000} 秒，线程 ${threadCount}")
            pendingIds.forEach { url ->
                val src = appDb.bookSourceDao.getBookSource(url)
                appendLine("———")
                appendLine("名称：${src?.bookSourceName ?: "（取不到）"}")
                appendLine("地址：$url")
                appendLine("最后一步：${Debug.debugMessageMap[url] ?: "无记录"}")
            }
        }
        f.writeText(text)
        AppLog.put("未返回清单已写入 ${f.absolutePath}")
    }

    private suspend fun checkSource(source: BookSource) {
        val startTime = System.currentTimeMillis()
        var failReason = ""
        kotlin.runCatching {
            // 整条总预算：单项时限 × 5，最多 20 分钟。单项时限由用户设定，这里跟着放大
            withTimeout(minOf(CheckSource.timeout * 5, 20 * 60_000L)) {
                doCheckSource(source)
            }
        }.onSuccess {
            Debug.updateFinalMessage(source.bookSourceUrl, "校验成功")
        }.onFailure {
            currentCoroutineContext().ensureActive()
            failReason = when (it) {
                is TimeoutCancellationException -> {
                    source.addGroup("校验超时")
                    "校验超时"
                }

                is ScriptException, is WrappedException -> {
                    source.addGroup("js失效")
                    "js失效"
                }

                !is NoStackTraceException -> {
                    source.addGroup("网站失效")
                    it.localizedMessage?.take(80) ?: "网站失效"
                }

                else -> it.localizedMessage?.take(80) ?: "校验失败"
            }
            if (CheckSource.wSourceComment) {
                source.addErrorComment(it)
            }
            Debug.updateFinalMessage(source.bookSourceUrl, "校验失败:${it.localizedMessage}")
        }
        source.respondTime = Debug.getRespondTime(source.bookSourceUrl)
        CheckResultStore.record(
            url = source.bookSourceUrl,
            name = source.bookSourceName ?: "",
            success = failReason.isEmpty(),
            reason = failReason,
            costMs = System.currentTimeMillis() - startTime
        )
    }

    private suspend fun isDomainReachable(domain: String): Boolean {
        return kotlin.runCatching {
            withTimeout(2000) {
                val url = URI(domain.substringBefore("#"))
                val port = url.port.takeIf { it > 0 }
                    ?: if (url.scheme.equals("https", true)) 443 else 80
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(url.host, port), 1600)
                    true
                }
            }
        }.getOrDefault(false)
    }

    private suspend fun doCheckSource(source: BookSource) {
        Debug.startChecking(source)
        source.updateGroups {
            removeInvalidGroups()
        }
        if (CheckSource.wSourceComment) {
            source.updateGroups {
                removeErrorComment()
            }
        }
        //检测源地址可访问性
        if (CheckSource.checkDomain) {
            val domain = source.bookSourceUrl
            if (!domain.startsWith("http", ignoreCase = true)) {
                throw NoStackTraceException("源地址不是http链接")
            }
            else if (isDomainReachable(domain)) {
                source.removeGroupSafe("域名失效")
            } else {
                source.addGroupSafe("域名失效")
                throw NoStackTraceException("源地址不可访问")
            }
        }
        if (CheckSource.quickMode) {
            checkSourceBranchesFast(source)
        } else {
            // 一步一步来，每一步各自计时，慢站点不会把整条的时间吃光
            withTimeout(CheckSource.timeout) { checkSearchBranch(source) }
            withTimeout(CheckSource.timeout) { checkDiscoveryBranch(source) }
        }
        val finalCheckMessage = source.getInvalidGroupNames()
        if (finalCheckMessage.isNotBlank()) {
            throw NoStackTraceException(finalCheckMessage)
        }
    }

    private suspend fun checkSourceBranchesFast(source: BookSource) = supervisorScope {
        listOf(
            async { kotlin.runCatching { withTimeout(CheckSource.timeout) { checkSearchBranch(source) } } },
            async { kotlin.runCatching { withTimeout(CheckSource.timeout) { checkDiscoveryBranch(source) } } }
        ).awaitAll().firstOrNull { it.isFailure }?.exceptionOrNull()?.let {
            throw it
        }
    }

    private suspend fun checkSearchBranch(source: BookSource) {
        //校验搜索书籍
        if (CheckSource.checkSearch) {
            val searchWord = source.getCheckKeyword(CheckSource.keyword)
            // JS 源没有 searchUrl，整条搜索由 mainJs 执行
            if (source.isJsSource() || !source.searchUrl.isNullOrBlank()) {
                source.removeGroupSafe("搜索链接规则为空")
                val searchBooks = WebBook.searchBookAwait(
                    source,
                    searchWord,
                    shouldBreak = { it > 0 }
                )
                if (searchBooks.isEmpty()) {
                    source.addGroupSafe("搜索失效")
                } else {
                    source.removeGroupSafe("搜索失效")
                    checkBook(searchBooks.first().toBook(), source)
                }
            } else {
                source.addGroupSafe("搜索链接规则为空")
            }
        }
    }

    private suspend fun checkDiscoveryBranch(source: BookSource) {
        //校验发现书籍
        if (CheckSource.checkDiscovery && source.isJsSource() && source.exploreUrl.isNullOrBlank()) {
            // JS 源可以不配发现地址，没配就不校验发现，避免误判失效
            return
        }
        if (CheckSource.checkDiscovery && !source.exploreUrl.isNullOrBlank()) {
            val url = source.exploreKinds().firstOrNull {
                !it.url.isNullOrBlank()
            }?.url
            if (url.isNullOrBlank()) {
                source.addGroupSafe("发现规则为空")
            } else {
                source.removeGroupSafe("发现规则为空")
                val exploreBooks = WebBook.exploreBookAwait(
                    source,
                    url,
                    shouldBreak = { it > 0 }
                )
                if (exploreBooks.isEmpty()) {
                    source.addGroupSafe("发现失效")
                } else {
                    source.removeGroupSafe("发现失效")
                    checkBook(exploreBooks.first().toBook(), source, false)
                }
            }
        }
    }

    /**
     *校验书源的详情目录正文
     */
    private suspend fun checkBook(book: Book, source: BookSource, isSearchBook: Boolean = true) {
        kotlin.runCatching {
            if (!CheckSource.shouldCheckInfo()) {
                return
            }
            //校验详情
            if (book.tocUrl.isBlank()) {
                withTimeout(CheckSource.timeout) {
                    WebBook.getBookInfoAwait(source, book)
                }
            }
            if (!CheckSource.shouldCheckCategory() || source.bookSourceType == BookSourceType.file) {
                return
            }
            //校验目录
            val toc = withTimeout(CheckSource.timeout) {
                WebBook.getChapterListAwait(source, book).getOrThrow()
            }.asSequence()
                .filter { !(it.isVolume && it.url.startsWith(it.title)) }
                .take(2)
                .toList()
            val nextChapterUrl = toc.getOrNull(1)?.url ?: toc.first().url
            if (!CheckSource.shouldCheckContent()) {
                return
            }
            //校验正文
            withTimeout(CheckSource.timeout) {
                WebBook.getContentAwait(
                    bookSource = source,
                    book = book,
                    bookChapter = toc.first(),
                    nextChapterUrl = nextChapterUrl,
                    needSave = false
                )
            }
        }.onFailure {
            val bookType = if (isSearchBook) "搜索" else "发现"
            when (it) {
                is ContentEmptyException -> source.addGroupSafe("${bookType}正文失效")
                is TocEmptyException -> source.addGroupSafe("${bookType}目录失效")
                else -> throw it
            }
        }.onSuccess {
            val bookType = if (isSearchBook) "搜索" else "发现"
            source.removeGroupSafe("${bookType}目录失效")
            source.removeGroupSafe("${bookType}正文失效")
        }
    }

    private inline fun BookSource.updateGroups(block: BookSource.() -> Unit) {
        synchronized(this) {
            block()
        }
    }

    private fun BookSource.addGroupSafe(group: String) {
        updateGroups {
            addGroup(group)
        }
    }

    private fun BookSource.removeGroupSafe(group: String) {
        updateGroups {
            removeGroup(group)
        }
    }

    private fun upNotification() {
        notificationBuilder.setContentText(notificationMsg)
        notificationBuilder.setProgress(originSize, finishCount, false)
        postEvent(EventBus.CHECK_SOURCE, notificationMsg)
        notificationManager.notify(NotificationId.CheckSourceService, notificationBuilder.build())
    }

    /**
     * 更新通知
     */
    override fun startForegroundNotification() {
        notificationBuilder.setContentText(notificationMsg)
        notificationBuilder.setProgress(originSize, finishCount, false)
        postEvent(EventBus.CHECK_SOURCE, notificationMsg)
        startForeground(NotificationId.CheckSourceService, notificationBuilder.build())
    }

    private fun checkThreadCount(): Int {
        return CheckSource.normalizedThreadCount()
    }

}
