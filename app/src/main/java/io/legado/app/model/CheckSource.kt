package io.legado.app.model

import android.content.Context
import io.legado.app.R
import io.legado.app.constant.IntentAction
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.help.CacheManager
import io.legado.app.help.IntentData
import io.legado.app.service.CheckSourceService
import io.legado.app.utils.startService
import splitties.init.appCtx

object CheckSource {
    var keyword = "我的"

    //校验设置
    // 单条校验上限。以前是 180 秒，四千多条里只要有几条连到无响应的地址，
    // 最后这一点就看起来永远停在 99%。太短又会让本来能通的源判死，30 秒是折中：
    // 正常响应一两秒就回来，连不上的没必要陪着等三分钟。
    var timeout = (CacheManager.getLong("checkSourceTimeout") ?: 30000L).coerceIn(5_000L, 30_000L)
    var threadCount = CacheManager.getInt("checkSourceThreadCount") ?: 8
    var quickMode = CacheManager.get("checkSourceQuickMode")?.toBoolean() ?: false
    var wSourceComment = CacheManager.get("wSourceComment")?.toBoolean() ?: true
    var checkDomain = CacheManager.get("checkDomain")?.toBoolean() ?: false
    var checkSearch = CacheManager.get("checkSearch")?.toBoolean() ?: true
    var checkDiscovery = CacheManager.get("checkDiscovery")?.toBoolean() ?: true
    var checkInfo = CacheManager.get("checkInfo")?.toBoolean() ?: true
    var checkCategory = CacheManager.get("checkCategory")?.toBoolean() ?: true
    var checkContent = CacheManager.get("checkContent")?.toBoolean() ?: true
    val summary get() = upSummary()

    fun start(context: Context, sources: List<BookSourcePart>) {
        val selectedIds = sources.map {
            it.bookSourceUrl
        }
        IntentData.put("checkSourceSelectedIds", selectedIds)
        context.startService<CheckSourceService> {
            action = IntentAction.start
        }
    }

    /** 按书源 url 直接发起校验，用于停滞收尾后只补跑没回来的那几条 */
    fun startByIds(context: Context, ids: List<String>) {
        IntentData.put("checkSourceSelectedIds", ids)
        context.startService<CheckSourceService> {
            action = IntentAction.start
        }
    }

    fun stop(context: Context) {
        context.startService<CheckSourceService> {
            action = IntentAction.stop
        }
    }

    fun resume(context: Context) {
        context.startService<CheckSourceService> {
            action = IntentAction.resume
        }
    }

    fun putConfig() {
        CacheManager.put("checkSourceTimeout", timeout)
        CacheManager.put("checkSourceThreadCount", normalizedThreadCount())
        CacheManager.put("checkSourceQuickMode", quickMode)
        CacheManager.put("wSourceComment", wSourceComment)
        CacheManager.put("checkDomain", checkDomain)
        CacheManager.put("checkSearch", checkSearch)
        CacheManager.put("checkDiscovery", checkDiscovery)
        CacheManager.put("checkInfo", checkInfo)
        CacheManager.put("checkCategory", checkCategory)
        CacheManager.put("checkContent", checkContent)
    }

    fun normalizedThreadCount(): Int {
        return threadCount.coerceIn(1, 64)
    }

    fun shouldCheckInfo(): Boolean {
        return checkInfo
    }

    fun shouldCheckCategory(): Boolean {
        return checkCategory
    }

    fun shouldCheckContent(): Boolean {
        return checkContent
    }

    private fun upSummary(): String {
        var checkItem = ""
        if (checkDomain) checkItem = "$checkItem ${appCtx.getString(R.string.domain)}"
        if (checkSearch) checkItem = "$checkItem ${appCtx.getString(R.string.search)}"
        if (checkDiscovery) checkItem = "$checkItem ${appCtx.getString(R.string.discovery)}"
        if (shouldCheckInfo()) checkItem = "$checkItem ${appCtx.getString(R.string.source_tab_info)}"
        if (shouldCheckCategory()) checkItem = "$checkItem ${appCtx.getString(R.string.chapter_list)}"
        if (shouldCheckContent()) checkItem = "$checkItem ${appCtx.getString(R.string.main_body)}"
        return appCtx.getString(
            R.string.check_source_config_summary_ext,
            (timeout / 1000).toString(),
            normalizedThreadCount().toString(),
            if (quickMode) appCtx.getString(R.string.check_source_mode_quick)
            else appCtx.getString(R.string.check_source_mode_manual),
            checkItem
        )
    }
}
