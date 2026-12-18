package io.legado.app.ui.book.source.manage

import android.app.AlertDialog
import android.os.Bundle
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.SubMenu
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.snackbar.Snackbar
import io.legado.app.App
import io.legado.app.R
import io.legado.app.base.VMBaseActivity
import io.legado.app.constant.AppLog
import io.legado.app.constant.EventBus
import io.legado.app.data.AppDatabase
import io.legado.app.data.appDb
import io.legado.app.lib.dialogs.alert
import io.legado.app.data.entities.BookSourceImportKey
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.databinding.ActivityBookSourceBinding
import io.legado.app.help.DirectLinkUpload
import io.legado.app.help.book.ContentProcessor
import io.legado.app.help.source.SourceHelp
import io.legado.app.help.config.LocalConfig
import io.legado.app.model.CheckResultStore
import io.legado.app.model.CheckSource
import io.legado.app.model.Debug
import io.legado.app.ui.association.ImportBookSourceDialog
import io.legado.app.ui.association.showShibbolethDialog
import io.legado.app.ui.book.search.SearchActivity
import io.legado.app.ui.book.search.SearchScope
import io.legado.app.ui.book.source.debug.BookSourceDebugActivity
import io.legado.app.ui.book.source.edit.BookSourceEditActivity
import io.legado.app.ui.config.CheckSourceConfig
import io.legado.app.ui.file.HandleFileContract
import io.legado.app.ui.login.SourceLoginActivity
import io.legado.app.ui.qrcode.QrCodeResult
import io.legado.app.ui.widget.SelectActionBar
import io.legado.app.ui.widget.compose.AppManagementAction
import io.legado.app.ui.widget.compose.AppManagementMenuAction
import io.legado.app.ui.widget.compose.AppManagementScaffold
import io.legado.app.ui.widget.compose.AppDialogFrame
import io.legado.app.ui.widget.compose.ComposeDialogFragment
import io.legado.app.ui.widget.compose.AppDialogSize
import io.legado.app.ui.widget.compose.LegadoMiuixActionButton
import io.legado.app.ui.widget.compose.LegadoMiuixActionRow
import io.legado.app.ui.widget.compose.rememberAppDialogStyle
import io.legado.app.ui.widget.compose.replaceByIndex
import io.legado.app.ui.widget.compose.replaceFirst
import io.legado.app.ui.widget.compose.replaceMatching
import io.legado.app.ui.widget.compose.showComposeActionListDialog
import io.legado.app.ui.widget.compose.showComposeConfirmDialog
import io.legado.app.ui.widget.compose.showComposeSuggestionTextInputDialog
import io.legado.app.ui.widget.compose.showComposeTextInputDialog
import io.legado.app.ui.widget.compose.toMiuixPalette
import io.legado.app.utils.ACache
import io.legado.app.utils.NetworkUtils
import io.legado.app.utils.ShibbolethCodec
import io.legado.app.utils.cnCompare
import io.legado.app.utils.flowWithLifecycleAndDatabaseChange
import io.legado.app.utils.isAbsUrl
import io.legado.app.utils.launch
import io.legado.app.utils.observeEvent
import io.legado.app.utils.sendToClip
import io.legado.app.utils.share
import io.legado.app.utils.showDialogFragment
import io.legado.app.utils.showHelp
import io.legado.app.utils.splitNotBlank
import io.legado.app.utils.startActivity
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.transaction
import io.legado.app.utils.viewbindingdelegate.viewBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import io.legado.app.ui.association.BatchBookSourceImporter
import io.legado.app.ui.association.ImportLiveStats
import io.legado.app.ui.association.ImportStreamHolder
import io.legado.app.ui.association.ImportCancelledException
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * 书源管理界面
 */
class BookSourceActivity : VMBaseActivity<ActivityBookSourceBinding, BookSourceViewModel>(),
    MenuItem.OnMenuItemClickListener,
    SelectActionBar.CallBack {
    override val binding by viewBinding(ActivityBookSourceBinding::inflate)
    override val viewModel by viewModels<BookSourceViewModel>()
    private val importRecordKey = "bookSourceRecordKey"
    private var sourceFlowJob: Job? = null
    private var checkMessageRefreshJob: Job? = null
    private val groups = linkedSetOf<String>()
    private var groupMenu: SubMenu? = null
    private var sort = BookSourceSort.Default
        private set
    private var sortAscending = true
        private set
    private var snackBar: Snackbar? = null
    private var groupSourcesByDomain = false
    // 同一页面里只主动弹一次"上次导入结果"，避免每次回来都打扰
    private var pendingPrompted = false
    private val hostMap = hashMapOf<String, String>()
    private val finalMessageRegex = Regex("成功|失败")
    private val sourcesState = mutableStateListOf<BookSourcePart>()
    // 最近一次校验的书源，供中断弹窗里「全部重跑」用
    private var lastCheckSources: List<BookSourcePart> = emptyList()
    private val selectedUrls = mutableStateOf<Set<String>>(emptySet())
    private val isSelectMode = mutableStateOf(false)
    private val searchQueryState = mutableStateOf("")
    private val showSourceHostState = mutableStateOf(false)
    private val sourceHostHeaders = mutableStateMapOf<String, String?>()
    private val debugMessagesState = mutableStateMapOf<String, String>()
    private val isCheckingState = mutableStateOf(Debug.isChecking)
    private val qrResult = registerForActivityResult(QrCodeResult()) {
        it ?: return@registerForActivityResult
        showDialogFragment(ImportBookSourceDialog(it))
    }
    private val importDoc = registerForActivityResult(HandleFileContract()) {
        it.uri?.let { uri ->
            showDialogFragment(ImportBookSourceDialog(uri.toString()))
        }
    }
    private val multiImportDoc = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        importMultipleSourceFiles(uris)
    }
    private val exportCheckResult = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(CheckResultStore.readResultText().toByteArray(Charsets.UTF_8))
                    }
                }
            }
            if (result.isSuccess) {
                this@BookSourceActivity.toastOnUi("校验结果已导出")
            } else {
                this@BookSourceActivity.toastOnUi(
                    "导出失败：${result.exceptionOrNull()?.localizedMessage}"
                )
            }
        }
    }

    // 批量导入进度对话框的状态：进度条报文件数，文字报条数，各占一个焦点
    private var importProgressDialog: AlertDialog? = null
    private var importProgressBarView: ProgressBar? = null
    private var importProgressDetailView: TextView? = null
    @Volatile private var importFileTotal = 0
    @Volatile private var importFileIndex = 0
    @Volatile private var importFileName = ""
    @Volatile private var importParsedInFile = 0
    @Volatile private var importCurrentSource = ""
    private var lastProgressPaintAt = 0L

    /** 单个文件超过这么久没有任何解析推进，就认为它卡死了 */
    private val FILE_STALL_MS = 60_000L

    /**
     * 取消一个还没结束的导入子任务。
     * 光 cancel 对憋在内容提供器里的阻塞读没用，线程照样挂着；
     * 这里等三秒，等不到就走，进度框不能陪着它一起耗。
     */
    private suspend fun cancelAndJoin(job: Job) {
        job.cancel()
        withTimeoutOrNull(3_000) { job.join() }
    }

    private fun importMultipleSourceFiles(uris: List<Uri>) {
        if (ImportResultStore.isRunning) {
            toastOnUi("上一批导入还在进行，等它结束再开新的一批")
            return
        }
        ImportResultStore.clearCancel()
        ImportResultStore.setRunning(true)
        importFileTotal = uris.size
        importFileIndex = 0
        importFileName = ""
        importParsedInFile = 0
        importCurrentSource = ""
        showImportProgressDialog(uris.size)
        // 导入挂在应用级作用域：页面被关掉不会中断，结果先写盘
        (application as App).appScope.launch {
            val startedAt = System.currentTimeMillis()
            // 导入期间把落盘同步降一档：WAL 下 NORMAL 只影响"整机断电"那一瞬，
            // 应用崩溃、被杀、被系统回收都不会丢已提交的事务。
            // 每文件一个事务，出问题最多影响当前这一个文件，导完立刻恢复原值。
            val originalSync = sqliteSyncLevel()
            // 读不到原值（-1）或者本来就是 NORMAL 时不动它，避免"改成了宽档却还原不了"
            val syncRelaxed = originalSync > 0 && originalSync != 1
            if (syncRelaxed) setSqliteSyncLevel(1)
            val sb = StringBuilder()
            var totalParsed = 0
            var totalAdded = 0
            var totalUpdated = 0
            var totalSkippedEntries = 0
            var skippedFiles = 0
            // 读了一半就断的文件不算"跳过"：已读进来的那部分照样入库，只是要标明不完整
            var partialFiles = 0
            val partialNames = mutableListOf<String>()
            var consecutiveSkips = 0
            val skipReasonCount = linkedMapOf<String, Int>()
            // 跳过原因只报个数，用户还得往下翻才知道是哪个文件。
            // 名字一起收着，表头那一句就能带出来
            val skipReasonFiles = linkedMapOf<String, MutableList<String>>()
            var interrupted = false
            // 一次快照给所有文件共用，不给每个文件重读一遍全表。
            // 判重只需要 url 和最后更新时间这几个字段，没必要把规则、事件脚本那些大文本
            // 十几万条全读进内存：快照更小，建索引也更快
            val knownSources = runCatching {
                appDb.bookSourceDao.getImportKeysSync().associateBy { it.bookSourceUrl }
            }.getOrDefault(emptyMap<String, BookSourceImportKey>())
            try {
                for ((index, uri) in uris.withIndex()) {
                    val fileStart = System.currentTimeMillis()
                    // 先用 URI 尾巴垫个名字，真名交给子任务去问内容提供器
                    val name = uri.lastPathSegment?.substringAfterLast('/')
                        ?: "文件${index + 1}"
                    importFileIndex = index + 1
                    importFileName = name
                    importCurrentSource = ""
                    importParsedInFile = 0
                    updateImportProgressUi(force = true)
                    // 这里原来会再开一个流去扫全文件、算"共多少条"当分母。
                    // 那是每文件第二次打开同一个文件，碰上要联网或权限要握手的来源会一直等，
                    // 而且它在看门狗之外，整批就永远停在这一格——之前几次都卡在 38% 就是它。
                    AppLog.put(
                        "批量导入开始第${index + 1}/${uris.size}个文件：$name"
                    )
                    try {
                        val lastTick = AtomicLong(System.currentTimeMillis())
                        // 这个文件已经真正写进库里多少条，卡死的时候靠它如实报出来
                        val stats = ImportLiveStats()
                        var stallClosed = false
                        val holder = ImportStreamHolder()
                        val work = async(Dispatchers.IO) {
                            // 这里不再去问内容提供器要文件名。散装书源是几百个小文件，
                            // 每多一次跨进程往返就多等一次，网盘来源还会直接挂住；
                            // 文件名用 URI 尾巴就够认，代价为零。
                            BatchBookSourceImporter.importFromUri(
                                applicationContext, uri,
                                onProgress = { parsed, sourceName ->
                                    lastTick.set(System.currentTimeMillis())
                                    importParsedInFile = parsed
                                    // 这里以前把书源名写进"文件名"里，进度框报的是某个书源的名字，
                                    // 用户根本看不出卡在第几个文件，只看到条数不动
                                    importCurrentSource = sourceName
                                    updateImportProgressUi()
                                },
                                known = knownSources,
                                postProcess = false,
                                holder = holder,
                                // 不再整文件一个事务：卡死时整份回滚等于白读，
                                // 改成每 200 条提交一次，写进去的就是写进去了
                                singleTransaction = false,
                                stats = stats
                            )
                        }
                        // 单个文件两分钟没有任何推进就放弃它，接着导下一个。
                        // 有些文件放在网盘或分享目录里，打开流会一直等下去；
                        // 不设上限，整批就永远停在这个文件上，界面一直卡在那一个百分比。
                        while (!work.isCompleted) {
                            // 完成即返回：以前固定等 5 秒才醒一次，文件一多，
                            // 光这些空等就凭空多出好几分钟。
                            withTimeoutOrNull(1_000) { work.join() }
                            if (work.isCompleted) break
                            if (ImportResultStore.isCancelRequested) {
                                holder.closeQuietly()
                                cancelAndJoin(work)
                                throw ImportCancelledException()
                            }
                            if (System.currentTimeMillis() - lastTick.get() > FILE_STALL_MS) {
                                // 先关流：阻塞在 read 里的线程会立刻抛异常返回，
                                // 光 cancel 是叫不醒它的，句柄和线程会一起挂着，越积越多
                                stallClosed = true
                                // 打个标记，导入器看到就知道是读流卡住，不用再重读一遍去做抢救
                                holder.aborted = true
                                holder.closeQuietly()
                                // 给它 3 秒按正常路径收尾：已经解析进来的那部分能提交就提交，
                                // 这样卡住的文件也是"部分导入"，而不是整份白读
                                withTimeoutOrNull(3_000) { work.join() }
                                if (!work.isCompleted) cancelAndJoin(work)
                                break
                            }
                        }
                        var skipReason: String? = null
                        val summary = if (work.isCompleted) {
                            try {
                                work.await()
                            } catch (e: ImportCancelledException) {
                                throw e
                            } catch (e: Throwable) {
                                skipReason = "${e.javaClass.simpleName}：${e.message.orEmpty()}"
                                null
                            }
                        } else {
                            skipReason = "${FILE_STALL_MS / 1000} 秒没有任何进展"
                            null
                        }
                        if (summary == null) {
                            if (ImportResultStore.isCancelRequested) throw ImportCancelledException()
                            // 读流卡住，但前面每 200 条都已经提交过了：
                            // 这些是真进库了，不能跟着这个文件一起被判"跳过"
                            if (stallClosed && stats.total > 0) {
                                val imported = stats.added + stats.updated
                                partialFiles++
                                if (partialNames.size < 5) {
                                    partialNames.add("$importFileName（$imported 条）")
                                }
                                totalParsed += stats.total
                                totalAdded += stats.added
                                totalUpdated += stats.updated
                                totalSkippedEntries += stats.skipped
                                // 只说"已导入 N 条"容易误读：N 是 0 的时候，
                                // 分不清是整份白读，还是这文件跟库里本来就一样、全被判重复。
                                // 所以把新增、更新、还没写进去的末批都写出来
                                sb.appendLine(
                                    "【${index + 1}】$importFileName：读流停滞（${FILE_STALL_MS / 1000} 秒没有推进），" +
                                        "已导入 $imported 条（新增 ${stats.added}、更新 ${stats.updated}），" +
                                        "末批 ${stats.pending} 条没来得及写，部分导入"
                                )
                                AppLog.put(
                                    "批量导入部分导入（$importFileName）：读流停滞，已导入 $imported 条"
                                )
                                val partialMsg = "第 ${index + 1} 个文件 $importFileName 部分导入，" +
                                    "已导入 $imported 条"
                                runOnUiThread {
                                    importProgressDetailView?.announceForAccessibility(partialMsg)
                                }
                                consecutiveSkips = 0
                                continue
                            }
                            skippedFiles++
                            consecutiveSkips++
                            val reasonKey = when {
                                skipReason.orEmpty().contains("超时") -> "打开文件超时"
                                skipReason.orEmpty().contains("没有任何进展") -> "长时间没有进展"
                                skipReason.orEmpty().contains("没有读到任何书源") -> "不是书源文件"
                                else -> skipReason.orEmpty().substringBefore("：").ifBlank { "其他" }
                            }
                            skipReasonCount[reasonKey] = (skipReasonCount[reasonKey] ?: 0) + 1
                            val names = skipReasonFiles.getOrPut(reasonKey) { mutableListOf() }
                            if (names.size < 5) names.add(importFileName)
                            sb.appendLine("【${index + 1}】$importFileName：$skipReason，已跳过")
                            AppLog.put("批量导入跳过文件（$importFileName）：$skipReason")
                            // 跳过要当场出声：以前只有整批结束后的结果框里才有这一行，
                            // 用户听着进度一直不动，还以为它没在干活
                            val skipMsg = "第 ${index + 1} 个文件 $importFileName 已跳过：$skipReason"
                            runOnUiThread {
                                importProgressDetailView?.announceForAccessibility(skipMsg)
                            }
                            continue
                        }
                        consecutiveSkips = 0
                        totalParsed += summary.total
                        totalAdded += summary.added
                        totalUpdated += summary.updated
                        totalSkippedEntries += summary.skipped
                        // 带上单文件耗时：用户听着就知道到底慢在哪个文件上，
                        // 也方便把最慢那几个名字发出来，按名字单独查
                        val cost = (System.currentTimeMillis() - fileStart) / 1000.0
                        val partialNote = when {
                            // 读流卡住被掐断：手里的部分已经提交，只是这个文件不完整
                            stallClosed -> "${FILE_STALL_MS / 1000} 秒没有推进，读流被中止，已导入 ${summary.total} 条"
                            // 文件内容本身有损坏，坏点之后靠抢救重读补回来一部分
                            summary.partial -> summary.parseError ?: "文件不完整，已导入 ${summary.total} 条"
                            else -> null
                        }
                        if (partialNote == null) {
                            sb.appendLine(
                                "【${index + 1}】$importFileName：解析 ${summary.total}，新增 ${summary.added}，" +
                                    "更新 ${summary.updated}，跳过 ${summary.skipped}，失败 ${summary.failed}，" +
                                    "耗时 ${String.format("%.1f", cost)} 秒"
                            )
                        } else {
                            partialFiles++
                            if (partialNames.size < 5) {
                                partialNames.add("$importFileName（${summary.total} 条）")
                            }
                            sb.appendLine(
                                "【${index + 1}】$importFileName：$partialNote；" +
                                    "新增 ${summary.added}，更新 ${summary.updated}，跳过 ${summary.skipped}，" +
                                    "耗时 ${String.format("%.1f", cost)} 秒，部分导入"
                            )
                            AppLog.put("批量导入部分导入（$importFileName）：$partialNote")
                            val partialMsg = "第 ${index + 1} 个文件 $importFileName 部分导入，" +
                                "已导入 ${summary.total} 条"
                            runOnUiThread {
                                importProgressDetailView?.announceForAccessibility(partialMsg)
                            }
                        }
                        if (summary.errors.isNotEmpty()) {
                            sb.appendLine("    失败：" + summary.errors.take(5).joinToString("；"))
                        }
                    } catch (e: ImportCancelledException) {
                        throw e
                    } catch (e: Throwable) {
                        // 以前只拦 Exception。内存不足这类 Error 会一路冒出去，
                        // 收尾代码被跳过，进度框永远等不到关闭，就停在这个百分比上不动。
                        sb.appendLine(
                            "【${index + 1}】$importFileName：导入失败，" +
                                "${e.javaClass.simpleName}：${e.message.orEmpty()}"
                        )
                        AppLog.put("批量导入第${index + 1}个文件异常（$importFileName）", e)
                    }
                    // 连着十几个文件都打不开，多半是这批来源本身不让读，
                    // 再往下磨只是拿时间换同样的结果，停下来把原因说清楚
                    if (consecutiveSkips >= 15) {
                        sb.appendLine("连续 $consecutiveSkips 个文件都跳过，已停止本批。")
                        AppLog.put("批量导入连续 $consecutiveSkips 个文件跳过，提前停止")
                        break
                    }
                    AppLog.put(
                        "批量导入第${index + 1}个文件（$importFileName）耗时" +
                            "${System.currentTimeMillis() - fileStart}ms"
                    )
                }
                // 全部文件写完，统一做一次收尾：重算替换规则、整理排序。
                // 以前每个文件都做一遍，文件多就是几十次全表扫描，纯属自己拖自己。
                runCatching { ContentProcessor.upReplaceRules() }
                if (totalAdded + totalUpdated > 0) {
                    runCatching { SourceHelp.adjustSortNumber() }
                }
            } catch (e: ImportCancelledException) {
                interrupted = true
                sb.appendLine(
                    "【$importFileIndex】$importFileName：已取消，" +
                        "停在已解析 $importParsedInFile 条"
                )
                AppLog.put(
                    "批量导入被取消：中断于第 $importFileIndex/${uris.size} 个文件，" +
                        "$importFileName，第 $importParsedInFile 条"
                )
            } catch (e: Throwable) {
                // 兜底：无论出什么错都要走到下面的收尾，进度框必须能关掉并给出结果
                sb.appendLine(
                    "导入中断于第 $importFileIndex/${uris.size} 个文件：" +
                        "${e.javaClass.simpleName}：${e.message.orEmpty()}"
                )
                AppLog.put("批量导入异常中断", e)
            } finally {
                // 无论正常结束、取消还是异常，同步级别都要还原，别把这个宽档留给别的操作
                if (syncRelaxed) setSqliteSyncLevel(originalSync)
                ImportResultStore.setRunning(false)
                ImportResultStore.clearCancel()
            }
            if (interrupted) {
                sb.insert(
                    0,
                    "已取消：中断于第 $importFileIndex/${uris.size} 个文件，" +
                        "$importFileName，第 $importParsedInFile 条\n" +
                        "已导入 $totalAdded 条，已解析 $totalParsed 条\n\n"
                )
            } else {
                val partialSummary = if (partialFiles > 0) {
                    "\n部分导入 $partialFiles 个：" + partialNames.joinToString("、")
                } else {
                    ""
                }
                val skipSummary = if (skippedFiles > 0) {
                    "\n文件跳过 $skippedFiles 个：" +
                        skipReasonCount.entries.joinToString("，") { entry ->
                            val names = skipReasonFiles[entry.key].orEmpty()
                            val nameText = if (names.isEmpty()) {
                                ""
                            } else {
                                val more = if (entry.value > names.size) " 等" else ""
                                "（${names.joinToString("、")}$more）"
                            }
                            "${entry.key} ${entry.value}$nameText"
                        }
                } else {
                    ""
                }
                sb.insert(
                    0,
                    "共 ${uris.size} 个文件，解析 $totalParsed 条，新增 $totalAdded，" +
                        "更新 $totalUpdated，条目跳过 $totalSkippedEntries" +
                        partialSummary + skipSummary + "\n\n"
                )
            }
            ImportResultStore.saveResult(sb.toString())
            if (!interrupted) {
                AppLog.put(
                    "批量导入完成：${uris.size} 个文件，新增 $totalAdded 条，总耗时" +
                        "${System.currentTimeMillis() - startedAt}ms"
                )
            }
            withContext(Dispatchers.Main) {
                dismissImportProgressDialog()
                if (isFinishing || isDestroyed) {
                    // 页面已经关了：结果留在文件里，下次进来自动弹
                    return@withContext
                }
                refreshBookSources()
                showImportResultDialog(sb.toString(), totalAdded, cancelled = interrupted)
            }
        }
    }

    private fun showImportProgressDialog(fileCount: Int) {
        dismissImportProgressDialog()
        if (isFinishing || isDestroyed) return
        val density = resources.displayMetrics.density
        val pad24 = (24 * density).toInt()
        val pad14 = (14 * density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad24, pad14, pad24, 0)
        }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = fileCount.coerceAtLeast(1)
            progress = 0
            isFocusable = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            contentDescription = "导入进度，还没开始，共 $fileCount 个文件"
        }
        val detail = TextView(this).apply {
            text = "准备中"
            textSize = 16f
            isFocusable = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            setPadding(0, pad14, 0, 0)
        }
        container.addView(
            bar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (12 * density).toInt()
            )
        )
        container.addView(
            detail,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        val dialog = AlertDialog.Builder(this)
            .setTitle("正在导入书源")
            .setView(container)
            .setNegativeButton("取消导入", null)
            .create()
        // 自己接管点击：默认行为是点完就关框，那样看不到"正在停止"
        dialog.setOnShowListener {
            val cancelButton = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
                ?: return@setOnShowListener
            cancelButton.setOnClickListener {
                ImportResultStore.requestCancel()
                // 只改上面那行小字不够：读屏摸到的还是同一个"取消导入"按钮，
                // 声音上没有任何变化，用户会以为没点上，于是反复点或者去按返回键。
                // 按钮本身必须变样：置灰 + 改字，读屏当场就能听出"已经点过了"。
                cancelButton.isEnabled = false
                cancelButton.text = "正在停止"
                detail.text = "正在停止，等这一批写完"
                detail.announceForAccessibility("正在停止，等这一批写完")
            }
        }
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnCancelListener {
            // 按返回只是关掉进度框，导入照旧在后台跑，不拦返回键
            toastOnUi("导入还在后台继续，跑完回书源页会给结果")
        }
        dialog.show()
        importProgressDialog = dialog
        importProgressBarView = bar
        importProgressDetailView = detail
    }

    /** 读当前 synchronous 级别：0 OFF / 1 NORMAL / 2 FULL / 3 EXTRA */
    private fun sqliteSyncLevel(): Int = runCatching {
        appDb.openHelper.writableDatabase.query("PRAGMA synchronous").use { c ->
            if (c.moveToFirst()) c.getInt(0) else -1
        }
    }.getOrDefault(-1)

    private fun setSqliteSyncLevel(level: Int) {
        runCatching {
            appDb.openHelper.writableDatabase.query("PRAGMA synchronous=$level").close()
        }
    }

    private fun updateImportProgressUi(force: Boolean = false) {
        val fileIndex = importFileIndex
        val fileTotal = importFileTotal
        val name = importFileName.ifBlank { "未命名文件" }
        val parsed = importParsedInFile
        val current = importCurrentSource
        val detailText = if (parsed > 0) {
            "$name，已解析 $parsed 条" + if (current.isNotBlank()) "，当前 $current" else ""
        } else if (fileIndex > 0) {
            "第 $fileIndex 个文件：$name，准备中"
        } else {
            "准备中"
        }
        val barText = if (fileTotal > 0 && fileIndex > 0) {
            "导入进度，第 $fileIndex 个文件，共 $fileTotal 个文件"
        } else {
            "导入进度，共 $fileTotal 个文件"
        }
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastProgressPaintAt < 250) return
        lastProgressPaintAt = now
        runOnUiThread {
            val bar = importProgressBarView
            val text = importProgressDetailView
            if (bar != null) {
                bar.max = fileTotal.coerceAtLeast(1)
                bar.progress = fileIndex
                if (bar.contentDescription != barText) bar.contentDescription = barText
            }
            if (text != null && text.text.toString() != detailText) {
                text.text = detailText
            }
        }
    }

    private fun dismissImportProgressDialog() {
        runCatching { importProgressDialog?.dismiss() }
        importProgressDialog = null
        importProgressBarView = null
        importProgressDetailView = null
    }

    /**
     * 结果框只在页面存活时弹；关框即清掉未读标记，避免下次进来重复打扰。
     */
    private fun showImportResultDialog(
        result: String,
        added: Int,
        fromPending: Boolean = false,
        cancelled: Boolean = false
    ) {
        showComposeTextInputDialog(
            title = when {
                fromPending -> "上次的批量导入结果"
                cancelled -> "批量导入已取消"
                else -> "批量导入结果"
            },
            hint = "结果",
            initialValue = result,
            readOnly = true,
            onPositive = {
                ImportResultStore.clear()
                window.decorView.announceForAccessibility(
                    if (cancelled) {
                        "导入已取消，已导入 $added 条，中断位置在结果里"
                    } else {
                        "导入完成，共新增 $added 条。点右上角「更多」可选「校验全部书源」，顶栏的勾图标是多选并全选"
                    }
                )
            }
        )
    }

    /**
     * 回到书源页时，把上一批没看完的导入结果主动交出来。
     */
    private fun showPendingImportResultIfAny() {
        if (pendingPrompted || !ImportResultStore.hasPendingResult()) return
        val text = ImportResultStore.peekResult() ?: return
        pendingPrompted = true
        val added = Regex("新增 (\\d+)").find(text)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        showImportResultDialog(text, added, fromPending = true)
    }
    private val exportDir = registerForActivityResult(HandleFileContract()) {
        it.uri?.let { uri ->
            val url = uri.toString()
            showComposeTextInputDialog(
                title = getString(R.string.export_success),
                hint = getString(R.string.path),
                initialValue = url,
                message = if (url.isAbsUrl()) {
                    DirectLinkUpload.getSummary()
                } else {
                    null
                },
                readOnly = true,
                neutralText = getString(R.string.shibboleth)
                    .takeIf { ShibbolethCodec.canEncodeUrl(url) },
                onPositive = {
                    sendToClip(url)
                },
                onNeutral = { showShibbolethDialog(url, ShibbolethCodec.BOOK_SOURCE) }
            )
        }
    }
    override fun onActivityCreated(savedInstanceState: Bundle?) {
        // 返回手势和返回键也走同一套：多选态先退多选
        onBackPressedDispatcher.addCallback(this) {
            if (!exitSelectModeIfNeeded()) finish()
        }
        initComposeContent()
        upBookSource()
        initLiveDataGroup()
        resumeCheckSource()
        if (!LocalConfig.bookSourcesHelpVersionIsLast) {
            showHelp("SourceMBookHelp")
        }
    }

    private fun initComposeContent() {
        binding.titleBar.visibility = View.GONE
        binding.selectActionBar.visibility = View.GONE
        val container = binding.recyclerView.parent as? ViewGroup ?: return
        val index = container.indexOfChild(binding.recyclerView)
        container.removeView(binding.recyclerView)
        val cv = ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setContent {
                AppManagementScaffold(
                    title = getString(R.string.book_source_manage),
                    selectedCount = selectedUrls.value.size,
                    totalCount = sourcesState.size,
                    searchQuery = searchQueryState.value,
                    searchHint = getString(R.string.search_book_source),
                    onSearchChange = ::updateSearchQuery,
                    topActions = listOf(
                        AppManagementAction(
                            text = getString(R.string.sort),
                            iconRes = R.drawable.ic_sort,
                            onClick = ::showSortMenu
                        ),
                        AppManagementAction(
                            text = getString(R.string.menu_action_group),
                            iconRes = R.drawable.ic_groups,
                            onClick = ::showFilterMenu
                        ),
                        AppManagementAction(
                            text = "多选并全选",
                            iconRes = R.drawable.ic_check,
                            onClick = {
                                if (sourcesState.isEmpty()) {
                                    toastOnUi("当前没有书源")
                                } else {
                                    selectAll(true)
                                }
                            }
                        ),
                        AppManagementAction(
                            text = getString(R.string.add_book_source),
                            iconRes = R.drawable.ic_add,
                            onClick = { startActivity<BookSourceEditActivity>() }
                        ),
                        AppManagementAction(
                            text = getString(R.string.more_menu),
                            iconRes = R.drawable.ic_more_vert,
                            menuActions = ::pageMenuActions
                        )
                    ),
                    bottomActions = listOf(
                        AppManagementAction(
                            text = getString(R.string.enable_selection),
                            onClick = ::enableSelected
                        ),
                        AppManagementAction(
                            text = getString(R.string.disable_selection),
                            onClick = ::disableSelected
                        ),
                        AppManagementAction(
                            text = getString(R.string.enable_explore),
                            onClick = ::enableExploreSelected
                        ),
                        AppManagementAction(
                            text = getString(R.string.disable_explore),
                            onClick = ::disableExploreSelected
                        ),
                        AppManagementAction(
                            text = getString(R.string.add_group),
                            onClick = ::selectionAddToGroups
                        ),
                        AppManagementAction(
                            text = getString(R.string.remove_group),
                            onClick = ::selectionRemoveFromGroups
                        ),
                        AppManagementAction(
                            text = getString(R.string.selection_to_top),
                            onClick = ::topSelected
                        ),
                        AppManagementAction(
                            text = getString(R.string.selection_to_bottom),
                            onClick = ::bottomSelected
                        ),
                        AppManagementAction(
                            text = getString(R.string.check_select_source),
                            onClick = { checkSource() }
                        ),
                        AppManagementAction(
                            text = getString(R.string.export_selection),
                            onClick = ::exportSelected
                        ),
                        AppManagementAction(
                            text = getString(R.string.share_selected_source),
                            onClick = ::shareSelected
                        ),
                        AppManagementAction(
                            text = getString(R.string.check_selected_interval),
                            onClick = ::checkSelectedInterval
                        ),
                        AppManagementAction(
                            text = getString(R.string.delete),
                            danger = true,
                            onClick = ::onClickSelectBarMainAction
                        )
                    ),
                    onBack = {
                        if (!exitSelectModeIfNeeded()) finish()
                    },
                    onSelectAll = {
                        // 同一处按钮承担全选与取消全选，和旧版的「全选 / 取消全选」行为一致
                        if (sourcesState.isNotEmpty() && selectedUrls.value.size >= sourcesState.size) {
                            selectAll(false)
                        } else {
                            selectAll(true)
                        }
                    },
                    onInvertSelection = { revertSelection() },
                    // 书源页让选择操作栏常驻，导入完成返回列表即可直接摸到「全选」
                    alwaysShowSelectionBar = true
                ) {
                    BookSourceScreen(
                        sources = sourcesState,
                        selectedUrls = selectedUrls.value,
                        isSelectMode = isSelectMode.value,
                        showSourceHost = showSourceHostState.value,
                        sourceHostHeaders = sourceHostHeaders,
                        debugMessages = debugMessagesState,
                        isChecking = isCheckingState.value,
                        reorderEnabled = sort == BookSourceSort.Default &&
                            searchQueryState.value.isBlank() &&
                            !groupSourcesByDomain,
                        onReorder = { reordered ->
                            val ordered = if (sortAscending) reordered else reordered.asReversed()
                            viewModel.upOrder(
                                ordered.mapIndexed { index, source ->
                                    source.copy(customOrder = index)
                                }
                            )
                        },
                        onToggleSelect = ::toggleSourceSelection,
                        onToggleEnabled = ::toggleSourceEnabled,
                        onEdit = ::edit,
                        sourceMenuActions = ::sourceMenuActions
                    )
                }
            }
        }
        container.addView(cv, index)
    }

    override fun onCompatCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.book_source, menu)
        return super.onCompatCreateOptionsMenu(menu)
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        groupMenu = menu.findItem(R.id.menu_group).subMenu
        val sortSubMenu = menu.findItem(R.id.action_sort).subMenu!!
        sortSubMenu.findItem(R.id.menu_sort_desc).isChecked = !sortAscending
        sortSubMenu.setGroupCheckable(R.id.menu_group_sort, true, true)
        upGroupMenu()
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onCompatOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.menu_add_book_source -> startActivity<BookSourceEditActivity>()
            R.id.menu_import_qr -> qrResult.launch()
            R.id.menu_group_manage -> showDialogFragment<GroupManageDialog>()
            R.id.menu_import_local -> importDoc.launch {
                mode = HandleFileContract.FILE
                allowExtensions = arrayOf("txt", "json")
            }

            R.id.menu_import_onLine -> showImportDialog()

            R.id.menu_sort_desc -> {
                sortAscending = !sortAscending
                item.isChecked = !sortAscending
                refreshBookSources()
            }

            R.id.menu_sort_manual -> {
                item.isChecked = true
                sort = BookSourceSort.Default
                refreshBookSources()
            }

            R.id.menu_sort_auto -> {
                item.isChecked = true
                sort = BookSourceSort.Weight
                refreshBookSources()
            }

            R.id.menu_sort_name -> {
                item.isChecked = true
                sort = BookSourceSort.Name
                refreshBookSources()
            }

            R.id.menu_sort_url -> {
                item.isChecked = true
                sort = BookSourceSort.Url
                refreshBookSources()
            }

            R.id.menu_sort_time -> {
                item.isChecked = true
                sort = BookSourceSort.Update
                refreshBookSources()
            }

            R.id.menu_sort_respondTime -> {
                item.isChecked = true
                sort = BookSourceSort.Respond
                refreshBookSources()
            }

            R.id.menu_sort_enable -> {
                item.isChecked = true
                sort = BookSourceSort.Enable
                refreshBookSources()
            }

            R.id.menu_enabled_group -> {
                updateSearchQuery(getString(R.string.enabled))
            }

            R.id.menu_disabled_group -> {
                updateSearchQuery(getString(R.string.disabled))
            }

            R.id.menu_group_login -> {
                updateSearchQuery(getString(R.string.need_login))
            }

            R.id.menu_group_null -> {
                updateSearchQuery(getString(R.string.no_group))
            }

            R.id.menu_enabled_explore_group -> {
                updateSearchQuery(getString(R.string.enabled_explore))
            }

            R.id.menu_disabled_explore_group -> {
                updateSearchQuery(getString(R.string.disabled_explore))
            }

            R.id.menu_group_sources_by_domain -> {
                item.isChecked = !item.isChecked
                setGroupSourcesByDomain(item.isChecked)
            }

            R.id.menu_help -> showHelp("SourceMBookHelp")
        }
        if (item.groupId == R.id.source_group) {
            updateSearchQuery("group:${item.title}")
        }
        return super.onCompatOptionsItemSelected(item)
    }

    private fun showSortMenu() {
        val labels = listOf(
            getString(R.string.sort_desc),
            getString(R.string.sort_manual),
            getString(R.string.sort_auto),
            getString(R.string.sort_by_name),
            getString(R.string.sort_by_url),
            getString(R.string.sort_by_lastUpdateTime),
            getString(R.string.sort_by_respondTime),
            getString(R.string.is_enabled)
        )
        showComposeActionListDialog(
            title = getString(R.string.sort),
            labels = labels
        ) { index ->
            when (index) {
                0 -> {
                    sortAscending = !sortAscending
                    refreshBookSources()
                }
                1 -> setSort(BookSourceSort.Default)
                2 -> setSort(BookSourceSort.Weight)
                3 -> setSort(BookSourceSort.Name)
                4 -> setSort(BookSourceSort.Url)
                5 -> setSort(BookSourceSort.Update)
                6 -> setSort(BookSourceSort.Respond)
                7 -> setSort(BookSourceSort.Enable)
            }
        }
    }

    private fun showFilterMenu() {
        val fixedLabels = listOf(
            getString(R.string.group_manage),
            getString(R.string.enabled),
            getString(R.string.disabled),
            getString(R.string.need_login),
            getString(R.string.no_group),
            getString(R.string.enabled_explore),
            getString(R.string.disabled_explore)
        )
        if (groups.size > GROUP_ACTION_LIST_LIMIT) {
            val labels = fixedLabels + getString(R.string.group_select)
            showComposeActionListDialog(
                title = getString(R.string.menu_action_group),
                labels = labels
            ) { index ->
                when (index) {
                    0 -> showDialogFragment<GroupManageDialog>()
                    1 -> updateSearchQuery(getString(R.string.enabled))
                    2 -> updateSearchQuery(getString(R.string.disabled))
                    3 -> updateSearchQuery(getString(R.string.need_login))
                    4 -> updateSearchQuery(getString(R.string.no_group))
                    5 -> updateSearchQuery(getString(R.string.enabled_explore))
                    6 -> updateSearchQuery(getString(R.string.disabled_explore))
                    7 -> showSourceGroupFilterDialog()
                }
            }
            return
        }
        val labels = fixedLabels + groups
        showComposeActionListDialog(
            title = getString(R.string.menu_action_group),
            labels = labels
        ) { index ->
            when (index) {
                0 -> showDialogFragment<GroupManageDialog>()
                1 -> updateSearchQuery(getString(R.string.enabled))
                2 -> updateSearchQuery(getString(R.string.disabled))
                3 -> updateSearchQuery(getString(R.string.need_login))
                4 -> updateSearchQuery(getString(R.string.no_group))
                5 -> updateSearchQuery(getString(R.string.enabled_explore))
                6 -> updateSearchQuery(getString(R.string.disabled_explore))
                else -> updateSearchQuery("group:${labels[index]}")
            }
        }
    }

    private fun showSourceGroupFilterDialog() {
        showDialogFragment(
            SourceGroupFilterDialog.create(groups.toList()) { group ->
                updateSearchQuery("group:$group")
            }
        )
    }

    private fun pageMenuActions(): List<AppManagementMenuAction> {
        return listOf(
            AppManagementMenuAction("校验全部书源（${sourcesState.size} 条）") {
                if (sourcesState.isEmpty()) {
                    toastOnUi("当前没有书源")
                } else {
                    checkSource(useAll = true)
                }
            },
            AppManagementMenuAction("导出全部书源") {
                if (sourcesState.isEmpty()) {
                    toastOnUi("当前没有书源")
                } else {
                    viewModel.saveToFile(
                        sourcesState,
                        sourcesState.size,
                        searchQueryState.value,
                        sortAscending,
                        sort
                    ) { file, name ->
                        exportDir.launch {
                            mode = HandleFileContract.EXPORT
                            fileData = HandleFileContract.FileData(
                                name,
                                file,
                                "application/json"
                            )
                        }
                    }
                }
            },
            AppManagementMenuAction("取消选择") {
                if (selectedUrls.value.isEmpty()) {
                    toastOnUi("当前没有选中的书源")
                } else {
                    selectAll(false)
                    toastOnUi("已取消选择")
                }
            },
            AppManagementMenuAction(getString(R.string.import_local)) {
                importDoc.launch {
                    mode = HandleFileContract.FILE
                    allowExtensions = arrayOf("txt", "json")
                }
            },
            AppManagementMenuAction("批量导入多个文件") {
                multiImportDoc.launch(arrayOf("application/json", "text/plain", "*/*"))
            },
            AppManagementMenuAction("导出上次校验结果") {
                if (CheckResultStore.hasResult()) {
                    exportCheckResult.launch("书源校验结果.txt")
                } else {
                    toastOnUi("还没有校验记录，先跑一次书源校验")
                }
            },
            AppManagementMenuAction(getString(R.string.import_on_line)) {
                showImportDialog()
            },
            AppManagementMenuAction(getString(R.string.import_by_qr_code)) {
                qrResult.launch()
            },
            AppManagementMenuAction(
                text = getString(R.string.group_sources_by_domain),
                checked = groupSourcesByDomain
            ) {
                setGroupSourcesByDomain(!groupSourcesByDomain)
                toastOnUi(
                    if (groupSourcesByDomain) "已开启按域名分组显示" else "已关闭按域名分组显示"
                )
            },
            AppManagementMenuAction(getString(R.string.help)) {
                showHelp("SourceMBookHelp")
            }
        )
    }

    private fun setSort(next: BookSourceSort) {
        sort = next
        refreshBookSources()
    }

    private fun setGroupSourcesByDomain(enabled: Boolean) {
        groupSourcesByDomain = enabled
        showSourceHostState.value = enabled
        updateSourceHostHeaders(sourcesState)
        refreshBookSources()
    }

    private fun refreshBookSources() {
        upBookSource(searchQueryState.value)
    }

    private fun upBookSource(searchKey: String? = null) {
        sourceFlowJob?.cancel()
        sourceFlowJob = lifecycleScope.launch {
            when {
                searchKey.isNullOrEmpty() -> {
                    appDb.bookSourceDao.flowAll()
                }

                searchKey == getString(R.string.enabled) -> {
                    appDb.bookSourceDao.flowEnabled()
                }

                searchKey == getString(R.string.disabled) -> {
                    appDb.bookSourceDao.flowDisabled()
                }

                searchKey == getString(R.string.need_login) -> {
                    appDb.bookSourceDao.flowLogin()
                }

                searchKey == getString(R.string.no_group) -> {
                    appDb.bookSourceDao.flowNoGroup()
                }

                searchKey == getString(R.string.enabled_explore) -> {
                    appDb.bookSourceDao.flowEnabledExplore()
                }

                searchKey == getString(R.string.disabled_explore) -> {
                    appDb.bookSourceDao.flowDisabledExplore()
                }

                searchKey.startsWith("group:") -> {
                    val key = searchKey.substringAfter("group:")
                    appDb.bookSourceDao.flowGroupSearch(key)
                }

                else -> {
                    appDb.bookSourceDao.flowSearch(searchKey)
                }
            }.map { data ->
                hostMap.clear()
                if (groupSourcesByDomain) {
                    data.sortedWith(
                        compareBy<BookSourcePart> { getSourceHost(it.bookSourceUrl) == "#" }
                            .thenBy { getSourceHost(it.bookSourceUrl) }
                            .thenByDescending { it.lastUpdateTime })
                } else if (sortAscending) {
                    when (sort) {
                        BookSourceSort.Weight -> data.sortedBy { it.weight }
                        BookSourceSort.Name -> data.sortedWith { o1, o2 ->
                            o1.bookSourceName.cnCompare(o2.bookSourceName)
                        }

                        BookSourceSort.Url -> data.sortedBy { it.bookSourceUrl }
                        BookSourceSort.Update -> data.sortedByDescending { it.lastUpdateTime }
                        BookSourceSort.Respond -> data.sortedBy { it.respondTime }
                        BookSourceSort.Enable -> data.sortedWith { o1, o2 ->
                            var sort = -o1.enabled.compareTo(o2.enabled)
                            if (sort == 0) {
                                sort = o1.bookSourceName.cnCompare(o2.bookSourceName)
                            }
                            sort
                        }

                        else -> data
                    }
                } else {
                    when (sort) {
                        BookSourceSort.Weight -> data.sortedByDescending { it.weight }
                        BookSourceSort.Name -> data.sortedWith { o1, o2 ->
                            o2.bookSourceName.cnCompare(o1.bookSourceName)
                        }

                        BookSourceSort.Url -> data.sortedByDescending { it.bookSourceUrl }
                        BookSourceSort.Update -> data.sortedBy { it.lastUpdateTime }
                        BookSourceSort.Respond -> data.sortedByDescending { it.respondTime }
                        BookSourceSort.Enable -> data.sortedWith { o1, o2 ->
                            var sort = o1.enabled.compareTo(o2.enabled)
                            if (sort == 0) {
                                sort = o1.bookSourceName.cnCompare(o2.bookSourceName)
                            }
                            sort
                        }

                        else -> data.reversed()
                    }
                }
            }.flowWithLifecycleAndDatabaseChange(
                lifecycle,
                table = AppDatabase.BOOK_SOURCE_TABLE_NAME
            ).catch {
                AppLog.put("书源界面更新书源出错", it)
            }.flowOn(IO).conflate().collect { data ->
                // 数据量越大，每轮全量比对、重建选中集合、刷新调试消息的开销越高。
                // 书源上千条时把轮询间隔放宽，避免每 500 毫秒在界面线程上重复做一遍全量工作，
                // 造成滑动和读屏响应迟滞。小数据量仍保持原来的响应速度。
                val interval = if (data.size > 1000) 2000L else 500L
                // 导入、校验进行中：数据库的每批变化都会触发这里，
                // 若每次都做全量重算，主线程会被占满，正是卡顿的来源。先让路，结束后自然重算一次。
                if (ImportResultStore.isRunning || Debug.isChecking) {
                    delay(interval)
                    return@collect
                }
                sourcesState.replaceByIndex(data, ::sameBookSourcePartContent)
                val currentUrls = data.mapTo(mutableSetOf()) { it.bookSourceUrl }
                selectedUrls.value = selectedUrls.value.filter { it in currentUrls }.toSet()
                isSelectMode.value = selectedUrls.value.isNotEmpty()
                updateSourceHostHeaders(data)
                refreshDebugMessages()
                upCountView()
                delay(interval)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        showPendingImportResultIfAny()
    }

    override fun onPause() {
        super.onPause()
    }


    private fun initLiveDataGroup() {
        lifecycleScope.launch {
            appDb.bookSourceDao.flowGroups()
                .flowWithLifecycleAndDatabaseChange(
                    lifecycle,
                    table = AppDatabase.BOOK_SOURCE_TABLE_NAME
                )
                .conflate()
                .distinctUntilChanged()
                .collect {
                    groups.clear()
                    groups.addAll(it)
                    upGroupMenu()
                    delay(500)
                }
        }
    }

    override fun selectAll(selectAll: Boolean) {
        if (selectAll) {
            selectedUrls.value = sourcesState.map { it.bookSourceUrl }.toSet()
        } else {
            selectedUrls.value = emptySet()
        }
        isSelectMode.value = selectedUrls.value.isNotEmpty()
        upCountView()
        if (selectAll && sourcesState.isNotEmpty()) {
            // 多选态出现后主动播报，避免读屏用户不知道界面已经切换、也不知道接下来去哪找操作栏
            window.decorView.announceForAccessibility(
                "已进入多选，共 ${sourcesState.size} 条，已选中 ${selectedUrls.value.size} 条，" +
                    "底部操作栏可选校验、导出、分享、删除"
            )
        }
    }

    override fun revertSelection() {
        val allUrls = sourcesState.map { it.bookSourceUrl }.toSet()
        selectedUrls.value = allUrls - selectedUrls.value
        isSelectMode.value = selectedUrls.value.isNotEmpty()
        upCountView()
    }

    override fun onClickSelectBarMainAction() {
        if (selectedUrls.value.isEmpty()) {
            toastOnUi("还没有选中任何书源，先点左下角的「全选」")
            return
        }
        showComposeConfirmDialog(
            title = getString(R.string.draw),
            message = getString(R.string.sure_del),
            positiveText = getString(R.string.yes),
            negativeText = getString(R.string.no),
            dangerPositive = true,
            onPositive = {
                viewModel.del(getSelectedSources())
                selectedUrls.value = emptySet()
                isSelectMode.value = false
                upCountView()
            }
        )
    }

    private fun initSelectActionBar() {
        binding.selectActionBar.setMainActionText(R.string.delete)
        binding.selectActionBar.inflateMenu(R.menu.book_source_sel)
        binding.selectActionBar.setOnMenuItemClickListener(this)
        binding.selectActionBar.setCallBack(this)
    }

    override fun onMenuItemClick(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.menu_enable_selection -> enableSelected()
            R.id.menu_disable_selection -> disableSelected()
            R.id.menu_enable_explore -> enableExploreSelected()
            R.id.menu_disable_explore -> disableExploreSelected()
            R.id.menu_check_source -> checkSource()
            R.id.menu_top_sel -> topSelected()
            R.id.menu_bottom_sel -> bottomSelected()
            R.id.menu_add_group -> selectionAddToGroups()
            R.id.menu_remove_group -> selectionRemoveFromGroups()
            R.id.menu_export_selection -> exportSelected()
            R.id.menu_share_source -> shareSelected()

            R.id.menu_check_selected_interval -> checkSelectedInterval()
        }
        return true
    }

    private fun enableSelected() {
        val selection = getSelectedSources()
        updateSelectedEnabled(true)
        viewModel.enableSelection(selection)
    }

    private fun disableSelected() {
        val selection = getSelectedSources()
        updateSelectedEnabled(false)
        viewModel.disableSelection(selection)
    }

    private fun enableExploreSelected() {
        val selection = getSelectedSources()
        updateSelectedExplore(true)
        viewModel.enableSelectExplore(selection)
    }

    private fun disableExploreSelected() {
        val selection = getSelectedSources()
        updateSelectedExplore(false)
        viewModel.disableSelectExplore(selection)
    }

    private fun topSelected() {
        viewModel.topSource(*getSelectedSources().toTypedArray())
    }

    private fun bottomSelected() {
        viewModel.bottomSource(*getSelectedSources().toTypedArray())
    }

    private fun exportSelected() {
        viewModel.saveToFile(
            getSelectedSources(),
            sourcesState.size,
            searchQueryState.value,
            sortAscending,
            sort
        ) { file, name ->
            exportDir.launch {
                mode = HandleFileContract.EXPORT
                fileData = HandleFileContract.FileData(
                    name,
                    file,
                    "application/json"
                )
            }
        }
    }

    private fun shareSelected() {
        viewModel.saveToFile(
            getSelectedSources(),
            sourcesState.size,
            searchQueryState.value,
            sortAscending,
            sort
        ) { file, _ ->
            share(file)
        }
    }

    private fun checkSource(useAll: Boolean = false) {
        showComposeTextInputDialog(
            title = getString(R.string.search_book_key),
            hint = "search word",
            initialValue = CheckSource.keyword,
            neutralText = getString(R.string.check_source_config),
            onPositive = { text ->
                keepScreenOn(true)
                if (text.isNotEmpty()) {
                    CheckSource.keyword = text
                }
                // useAll=true 时直接校验当前列表的全部书源，不要求先做多选。
                val selectItems = if (useAll) sourcesState else getSelectedSources()
                if (selectItems.isNotEmpty()) {
                    lastCheckSources = selectItems.toList()
                }
                CheckSource.start(this@BookSourceActivity, selectItems)
                val currentItems = sourcesState
                val firstItem = currentItems.indexOf(selectItems.firstOrNull())
                val lastItem = currentItems.indexOf(selectItems.lastOrNull())
                Debug.isChecking = firstItem >= 0 && lastItem >= 0
                updateCheckingState(Debug.isChecking)
                refreshDebugMessages(force = true)
                startCheckMessageRefreshJob(firstItem, lastItem)
            },
            onNeutral = {
                showDialogFragment<CheckSourceConfig>()
            }
        )
        //手动设置监听 避免点击打开校验设置后对话框关闭
    }

    /**
     * 单个书源直接校验，不弹关键词输入框，供单行「更多」菜单使用。
     */
    private fun checkSingleSource(bookSource: BookSourcePart) {
        keepScreenOn(true)
        lastCheckSources = listOf(bookSource)
        CheckSource.start(this@BookSourceActivity, listOf(bookSource))
        val index = sourcesState.indexOf(bookSource)
        Debug.isChecking = index >= 0
        updateCheckingState(Debug.isChecking)
        refreshDebugMessages(force = true)
        startCheckMessageRefreshJob(index, index)
    }

    private fun resumeCheckSource() {
        if (!Debug.isChecking) {
            return
        }
        keepScreenOn(true)
        CheckSource.resume(this)
        updateCheckingState(Debug.isChecking)
        refreshDebugMessages(force = true)
        startCheckMessageRefreshJob(0, 0)
    }

    private fun selectionAddToGroups() {
        showComposeSuggestionTextInputDialog(
            title = getString(R.string.add_group),
            hint = getString(R.string.group_name),
            suggestions = groups.toList(),
            onPositive = { text ->
                if (text.isNotEmpty()) {
                    viewModel.selectionAddToGroups(getSelectedSources(), text)
                }
            }
        )
    }

    private fun selectionRemoveFromGroups() {
        showComposeSuggestionTextInputDialog(
            title = getString(R.string.remove_group),
            hint = getString(R.string.group_name),
            suggestions = groups.toList(),
            onPositive = { text ->
                if (text.isNotEmpty()) {
                    viewModel.selectionRemoveFromGroups(getSelectedSources(), text)
                }
            }
        )
    }

    private fun upGroupMenu() = groupMenu?.transaction { menu ->
        menu.removeGroup(R.id.source_group)
        groups.forEach {
            menu.add(R.id.source_group, Menu.NONE, Menu.NONE, it)
        }
    }

    private fun showImportDialog() {
        val aCache = ACache.get(cacheDir = false)
        val cacheUrls: MutableList<String> = aCache
            .getAsString(importRecordKey)
            ?.splitNotBlank(",")
            ?.toMutableList() ?: mutableListOf()
        showComposeSuggestionTextInputDialog(
            title = getString(R.string.import_on_line),
            hint = "url",
            suggestions = cacheUrls,
            deletable = true,
            onPositive = { text ->
                if (text.isAbsUrl() && !cacheUrls.contains(text)) {
                    cacheUrls.add(0, text)
                    aCache.put(importRecordKey, cacheUrls.joinToString(","))
                }
                showDialogFragment(ImportBookSourceDialog(text))
            },
            onSuggestionDeleted = { url ->
                cacheUrls.remove(url)
                aCache.put(importRecordKey, cacheUrls.joinToString(","))
            }
        )
    }

    override fun observeLiveBus() {
        observeEvent<String>(EventBus.CHECK_SOURCE) { msg ->
            snackBar?.setText(msg) ?: let {
                snackBar = Snackbar
                    .make(binding.root, msg, Snackbar.LENGTH_INDEFINITE)
                    .setAction(R.string.cancel) {
                        CheckSource.stop(this)
                        Debug.finishChecking()
                        updateCheckingState(false)
                        refreshDebugMessages(force = true)
                    }.apply { show() }
            }
        }
        observeEvent<Int>(EventBus.CHECK_SOURCE_DONE) { pending ->
            keepScreenOn(false)
            snackBar?.dismiss()
            snackBar = null
            updateCheckingState(false)
            refreshDebugMessages(force = true)
            groups.forEach { group ->
                if (group.contains("失效") && searchQueryState.value.isEmpty()) {
                    updateSearchQuery("失效")
                    toastOnUi("发现有失效书源，已为您自动筛选！")
                }
            }
            // 中途停滞收尾的情况：问一句要不要把没回来的那几条再跑一遍
            if (pending > 0 && CheckResultStore.lastPendingIds.isNotEmpty()) {
                alert(
                    "校验中断",
                    "$pending 条未返回，是只补跑这几条，还是全部重跑？\n未返回的明细已记进 check_source_pending.txt"
                ) {
                    positiveButton("确定") {
                        val ids = CheckResultStore.lastPendingIds
                        if (ids.isEmpty()) {
                            toastOnUi("没有待补跑的书源")
                        } else {
                            CheckResultStore.lastPendingIds = emptyList()
                            CheckSource.startByIds(this@BookSourceActivity, ids)
                        }
                    }
                    neutralButton("全部重跑") {
                        CheckResultStore.lastPendingIds = emptyList()
                        val all = lastCheckSources
                        if (all.isEmpty()) {
                            toastOnUi("没记住这次的校验范围，请重新发起校验")
                        } else {
                            keepScreenOn(true)
                            CheckSource.start(this@BookSourceActivity, all)
                        }
                    }
                    negativeButton("取消") {
                        CheckResultStore.lastPendingIds = emptyList()
                    }
                }
            }
        }
    }

    private fun startCheckMessageRefreshJob(firstItem: Int, lastItem: Int) {
        checkMessageRefreshJob?.cancel()
        checkMessageRefreshJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    refreshDebugMessages()
                    if (!Debug.isChecking) {
                        updateCheckingState(false)
                        refreshDebugMessages(force = true)
                        checkMessageRefreshJob?.cancel()
                    }
                    delay(500L)
                }
            }
        }
    }

    /**
     * 保持亮屏
     */
    private fun keepScreenOn(on: Boolean) {
        val isScreenOn =
            (window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0
        if (on == isScreenOn) return
        if (on) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    /**
     * 多选态下按返回，先退多选、留在书源管理页，而不是一路退回书架。
     * 用户全选一万多条之后误触返回手势，情理上应该回到这个列表，还能再全选一次；
     * 直接 finish 等于把整页丢掉，得从头进来。
     */
    private fun exitSelectModeIfNeeded(): Boolean {
        if (selectedUrls.value.isEmpty() && !isSelectMode.value) return false
        selectAll(false)
        window.decorView.announceForAccessibility(
            "已退出多选，回到书源管理，共 ${sourcesState.size} 条书源"
        )
        return true
    }

    private fun upCountView() {
        binding.selectActionBar
            .upCountView(getSelectedSources().size, sourcesState.size)
    }

    private fun getSelectedSources(): List<BookSourcePart> {
        val urls = selectedUrls.value
        return sourcesState.filter { it.bookSourceUrl in urls }
    }

    private fun toggleSourceSelection(source: BookSourcePart) {
        val current = selectedUrls.value.toMutableSet()
        if (source.bookSourceUrl in current) {
            current.remove(source.bookSourceUrl)
        } else {
            current.add(source.bookSourceUrl)
        }
        selectedUrls.value = current
        isSelectMode.value = current.isNotEmpty()
        upCountView()
    }

    private fun toggleSourceEnabled(source: BookSourcePart, enabled: Boolean) {
        val updated = sourcesState.replaceFirst(
            predicate = { it.bookSourceUrl == source.bookSourceUrl },
            transform = { it.copy(enabled = enabled) }
        ) ?: source.copy(enabled = enabled)
        viewModel.enable(enabled, listOf(updated))
    }

    private fun updateSelectedEnabled(enabled: Boolean) {
        val urls = selectedUrls.value
        if (urls.isEmpty()) return
        sourcesState.replaceMatching({ it.bookSourceUrl in urls }) { it.copy(enabled = enabled) }
    }

    private fun updateSelectedExplore(enabled: Boolean) {
        val urls = selectedUrls.value
        if (urls.isEmpty()) return
        sourcesState.replaceMatching({ it.bookSourceUrl in urls }) {
            it.copy(enabledExplore = enabled)
        }
    }

    private fun updateSearchQuery(query: String) {
        if (searchQueryState.value == query) {
            return
        }
        searchQueryState.value = query
        upBookSource(query)
    }

    private fun checkSelectedInterval() {
        val urls = selectedUrls.value
        val positions = sourcesState.mapIndexedNotNull { index, source ->
            if (source.bookSourceUrl in urls) index else null
        }
        if (positions.isEmpty()) return
        val newSelected = urls.toMutableSet()
        for (index in positions.min()..positions.max()) {
            newSelected.add(sourcesState[index].bookSourceUrl)
        }
        selectedUrls.value = newSelected
        isSelectMode.value = newSelected.isNotEmpty()
        upCountView()
    }

    private fun buildSourceHostHeaders(sources: List<BookSourcePart>): Map<String, String?> {
        if (!groupSourcesByDomain) return emptyMap()
        val headers = linkedMapOf<String, String?>()
        var lastHost: String? = null
        sources.forEachIndexed { index, source ->
            val host = getSourceHost(source.bookSourceUrl)
            headers[source.bookSourceUrl] = if (index == 0 || host != lastHost) host else null
            lastHost = host
        }
        return headers
    }

    private fun updateSourceHostHeaders(sources: List<BookSourcePart>) {
        val next = buildSourceHostHeaders(sources)
        sourceHostHeaders.keys
            .filter { it !in next }
            .toList()
            .forEach { sourceHostHeaders.remove(it) }
        next.forEach { (url, header) ->
            if (sourceHostHeaders[url] != header) {
                sourceHostHeaders[url] = header
            }
        }
    }

    private fun refreshDebugMessages(force: Boolean = false) {
        val next = buildDebugMessagesSnapshot()
        debugMessagesState.keys
            .filter { it !in next }
            .toList()
            .forEach { debugMessagesState.remove(it) }
        next.forEach { (url, message) ->
            if (force || debugMessagesState[url] != message) {
                debugMessagesState[url] = message
            }
        }
    }

    private fun updateCheckingState(checking: Boolean) {
        if (isCheckingState.value != checking) {
            isCheckingState.value = checking
        }
    }

    private fun buildDebugMessagesSnapshot(): Map<String, String> {
        return sourcesState.mapNotNull { source ->
            val initial = Debug.debugMessageMap[source.bookSourceUrl].orEmpty()
            if (initial.isBlank()) {
                null
            } else {
                if (!Debug.isChecking && !initial.contains(finalMessageRegex)) {
                    Debug.updateFinalMessage(source.bookSourceUrl, "校验失败")
                }
                val latest = Debug.debugMessageMap[source.bookSourceUrl].orEmpty()
                source.bookSourceUrl to latest
            }
        }.toMap()
    }

    private fun getSourceHost(origin: String): String {
        return hostMap.getOrPut(origin) {
            NetworkUtils.getSubDomainOrNull(origin) ?: "#"
        }
    }

    private fun sourceMenuActions(bookSource: BookSourcePart): List<AppManagementMenuAction> {
        return buildList {
            if (sort == BookSourceSort.Default) {
                add(AppManagementMenuAction(getString(R.string.to_top)) { toTop(bookSource) })
                add(AppManagementMenuAction(getString(R.string.to_bottom)) { toBottom(bookSource) })
            }
            if (bookSource.hasLoginUrl) {
                add(
                    AppManagementMenuAction(getString(R.string.login)) {
                        startActivity<SourceLoginActivity> {
                            putExtra("type", "bookSource")
                            putExtra("key", bookSource.bookSourceUrl)
                        }
                    }
                )
            }
            add(AppManagementMenuAction(getString(R.string.search)) { searchBook(bookSource) })
            // 行内编辑图标已不再占用读屏焦点，编辑入口在这里补一条
            add(AppManagementMenuAction(getString(R.string.edit)) { edit(bookSource) })
            add(AppManagementMenuAction("校验此书源") { checkSingleSource(bookSource) })
            add(AppManagementMenuAction(getString(R.string.debug)) { debug(bookSource) })
            add(
                AppManagementMenuAction(
                    text = getString(R.string.delete),
                    danger = true,
                    onClick = { del(bookSource) }
                )
            )
            if (bookSource.hasExploreUrl) {
                add(
                    AppManagementMenuAction(
                        if (bookSource.enabledExplore) {
                            getString(R.string.disable_explore)
                        } else {
                            getString(R.string.enable_explore)
                        }
                    ) {
                        enableExplore(!bookSource.enabledExplore, bookSource)
                    }
                )
            }
        }
    }

    private fun del(bookSource: BookSourcePart) {
        showComposeConfirmDialog(
            title = getString(R.string.draw),
            message = getString(R.string.sure_del) + "\n" + bookSource.bookSourceName,
            positiveText = getString(R.string.yes),
            negativeText = getString(R.string.no),
            dangerPositive = true,
            onPositive = { viewModel.del(listOf(bookSource)) }
        )
    }

    private fun edit(bookSource: BookSourcePart) {
        startActivity<BookSourceEditActivity> {
            putExtra("sourceUrl", bookSource.bookSourceUrl)
        }
    }

    private fun upOrder(items: List<BookSourcePart>) {
        viewModel.upOrder(items)
    }

    private fun enable(enable: Boolean, bookSource: BookSourcePart) {
        viewModel.enable(enable, listOf(bookSource))
    }

    private fun enableExplore(enable: Boolean, bookSource: BookSourcePart) {
        val updated = sourcesState.replaceFirst(
            predicate = { it.bookSourceUrl == bookSource.bookSourceUrl },
            transform = { it.copy(enabledExplore = enable) }
        ) ?: bookSource.copy(enabledExplore = enable)
        viewModel.enableExplore(enable, listOf(updated))
    }

    private fun sameBookSourcePartContent(old: BookSourcePart, new: BookSourcePart): Boolean {
        return old.bookSourceUrl == new.bookSourceUrl &&
            old.bookSourceName == new.bookSourceName &&
            old.bookSourceGroup == new.bookSourceGroup &&
            old.customOrder == new.customOrder &&
            old.enabled == new.enabled &&
            old.enabledExplore == new.enabledExplore &&
            old.hasLoginUrl == new.hasLoginUrl &&
            old.lastUpdateTime == new.lastUpdateTime &&
            old.respondTime == new.respondTime &&
            old.weight == new.weight &&
            old.hasExploreUrl == new.hasExploreUrl &&
            old.eventListener == new.eventListener &&
            old.bookSourceType == new.bookSourceType
    }

    private fun toTop(bookSource: BookSourcePart) {
        if (sortAscending) {
            viewModel.topSource(bookSource)
        } else {
            viewModel.bottomSource(bookSource)
        }
    }

    private fun toBottom(bookSource: BookSourcePart) {
        if (sortAscending) {
            viewModel.bottomSource(bookSource)
        } else {
            viewModel.topSource(bookSource)
        }
    }

    private fun searchBook(bookSource: BookSourcePart) {
        SearchActivity.start(this, bookSource)
    }

    private fun debug(bookSource: BookSourcePart) {
        startActivity<BookSourceDebugActivity> {
            putExtra("key", bookSource.bookSourceUrl)
        }
    }

    override fun finish() {
        if (searchQueryState.value.isEmpty()) {
            super.finish()
        } else {
            updateSearchQuery("")
        }
    }

    override fun onDestroy() {
        dismissImportProgressDialog()
        if (ImportResultStore.isRunning) {
            Toast.makeText(
                applicationContext,
                "导入仍在后台继续，跑完回书源页会给结果",
                Toast.LENGTH_LONG
            ).show()
        }
        AppLog.put(
            "书源页销毁：isFinishing=$isFinishing " +
                "isChangingConfigurations=$isChangingConfigurations " +
                "导入进行中=${ImportResultStore.isRunning}"
        )
        super.onDestroy()
        if (!Debug.isChecking) {
            Debug.debugMessageMap.clear()
        }
    }

}

private const val GROUP_ACTION_LIST_LIMIT = 48

private class SourceGroupFilterDialog : ComposeDialogFragment() {

    override val dialogSize: AppDialogSize = AppDialogSize.Form

    private var groups: List<String> = emptyList()
    private var onGroupSelected: ((String) -> Unit)? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        return ComposeView(requireContext()).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                val allGroups = remember { groups }
                var query by rememberSaveable { mutableStateOf("") }
                val style = rememberAppDialogStyle()
                val filteredGroups by remember(allGroups, query) {
                    derivedStateOf {
                        val key = query.trim()
                        if (key.isBlank()) {
                            allGroups
                        } else {
                            allGroups.filter { it.contains(key, ignoreCase = true) }
                        }
                    }
                }
                AppDialogFrame(
                    title = stringResource(R.string.group_select),
                    scrollContent = false,
                    content = {
                        CompositionLocalProvider(
                            LocalTextStyle provides LocalTextStyle.current.copy(
                                fontFamily = style.bodyFontFamily
                            )
                        ) {
                            OutlinedTextField(
                                value = query,
                                onValueChange = { query = it },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                label = { Text(stringResource(R.string.search)) },
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedTextColor = style.primaryText,
                                    unfocusedTextColor = style.primaryText,
                                    focusedContainerColor = style.fieldSurface,
                                    unfocusedContainerColor = style.fieldSurface,
                                    cursorColor = style.accent,
                                    focusedBorderColor = style.accent.copy(alpha = 0.55f),
                                    unfocusedBorderColor = style.stroke,
                                    focusedLabelColor = style.accent,
                                    unfocusedLabelColor = style.secondaryText
                                ),
                                textStyle = MaterialTheme.typography.bodyMedium.copy(
                                    color = style.primaryText,
                                    fontFamily = style.bodyFontFamily
                                )
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                text = "${filteredGroups.size}/${allGroups.size}",
                                color = style.secondaryText,
                                fontFamily = style.bodyFontFamily,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            val palette = style.toMiuixPalette()
                            LazyColumn(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 420.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                if (filteredGroups.isEmpty()) {
                                    item("empty") {
                                        Text(
                                            text = stringResource(R.string.empty),
                                            color = style.secondaryText,
                                            fontFamily = style.bodyFontFamily
                                        )
                                    }
                                } else {
                                    items(filteredGroups, key = { it }) { group ->
                                        LegadoMiuixActionRow(
                                            text = group,
                                            palette = palette,
                                            onClick = {
                                                dismissAllowingStateLoss()
                                                onGroupSelected?.invoke(group)
                                            },
                                            cornerRadius = style.actionRadius
                                        )
                                    }
                                }
                            }
                        }
                    },
                    actions = {
                        LegadoMiuixActionButton(
                            text = stringResource(R.string.cancel),
                            palette = style.toMiuixPalette(),
                            onClick = { dismissAllowingStateLoss() },
                            cornerRadius = style.actionRadius
                        )
                    }
                )
            }
        }
    }

    companion object {
        fun create(
            groups: List<String>,
            onGroupSelected: (String) -> Unit
        ): SourceGroupFilterDialog {
            return SourceGroupFilterDialog().apply {
                this.groups = groups
                this.onGroupSelected = onGroupSelected
            }
        }
    }
}
