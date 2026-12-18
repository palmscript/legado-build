package io.legado.app

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.os.Build
import android.util.Log
import com.github.liuyueyi.quick.transfer.constants.TransType
import com.jeremyliao.liveeventbus.LiveEventBus
import com.jeremyliao.liveeventbus.logger.DefaultLogger
import com.script.rhino.ReadOnlyJavaObject
import com.script.rhino.RhinoScriptEngine
import com.script.rhino.RhinoWrapFactory
import io.legado.app.base.AppContextWrapper
import io.legado.app.constant.AppConst.channelIdDownload
import io.legado.app.constant.AppConst.channelIdAiTask
import io.legado.app.constant.AppConst.channelIdReadAloud
import io.legado.app.constant.AppConst.channelIdWeb
import io.legado.app.constant.PreferKey
import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.HttpTTS
import io.legado.app.data.entities.RssSource
import io.legado.app.data.entities.rule.BookInfoRule
import io.legado.app.data.entities.rule.ContentRule
import io.legado.app.data.entities.rule.ExploreRule
import io.legado.app.data.entities.rule.SearchRule
import io.legado.app.help.AppFreezeMonitor
import io.legado.app.help.AppCloudStorage
import io.legado.app.help.CrashHandler
import io.legado.app.help.DefaultData
import io.legado.app.help.DispatchersMonitor
import io.legado.app.help.LifecycleHelp
import io.legado.app.help.RuleBigDataHelp
import io.legado.app.help.StartupCost
import io.legado.app.help.book.BookHelp
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.AppearanceKitManager
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.help.config.ThemeConfig.applyDayNight
import io.legado.app.help.config.ThemeConfig.applyDayNightInit
import io.legado.app.lib.theme.ThemeRuntimeKeys
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.http.Cronet
import io.legado.app.help.http.ObsoleteUrlFactory
import io.legado.app.help.http.okHttpClient
import io.legado.app.help.rhino.NativeBaseSource
import io.legado.app.help.source.SourceHelp
import io.legado.app.help.storage.Backup
import io.legado.app.help.storage.ReaderDataRepair
import io.legado.app.help.storage.RestoreJournal
import io.legado.app.model.BookCover
import io.legado.app.service.AutoTaskService
import io.legado.app.utils.ChineseUtils
import io.legado.app.utils.LogUtils
import io.legado.app.utils.defaultSharedPreferences
import io.legado.app.utils.getPrefBoolean
import io.legado.app.utils.putPrefBoolean
import io.legado.app.utils.isDebuggable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.chromium.base.ThreadUtils
import splitties.init.appCtx
import splitties.systemservices.notificationManager
import java.net.URL
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Level
import io.legado.app.data.AppDatabase
import java.io.File

class App : Application() {

    private companion object {
        /** -wal 超过这个体积就认为自动归档已经失效，启动前直接丢弃 */
        const val OVERSIZED_WAL_BYTES = 32L * 1024 * 1024

        /** 发现页坏缓存只清一次，清过就置位，之后交给修好的解析逻辑 */
        const val KEY_PURGED_DISCOVERY_CACHE = "purged_discovery_cache_1146"
    }

    private lateinit var oldConfig: Configuration
    private val themeConfigurationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 页面退出后仍需继续跑完的长任务挂在这里（批量导入等）。
     * 与 Activity 的 lifecycleScope 不同，它不随页面销毁而取消。
     */
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var themeConfigurationJob: Job? = null
    private val themeConfigurationMutex = Mutex()
    private val themeConfigurationGeneration = AtomicLong()

    override fun onCreate() {
        super.onCreate()
        StartupCost.begin()
        CrashHandler(this)
        if (isDebuggable) {
            ThreadUtils.setThreadAssertsDisabledForTesting(true)
        }
        repairReaderDataBeforeUi()
        StartupCost.mark("数据库")
        oldConfig = Configuration(resources.configuration)
        applyDayNightInit(this)
        StartupCost.mark("主题与配置")
        registerActivityLifecycleCallbacks(LifecycleHelp)
        defaultSharedPreferences.registerOnSharedPreferenceChangeListener(AppConfig)
        Coroutine.async {
            RestoreJournal.recoverIfNeeded("应用启动检测到上次恢复未完成")
            RestoreJournal.markStableIfPending()
            // 数据修复挪到这里：不占主线程，但仍然在同一次启动内完成
            // 库里一本书都没有（首次安装、或从没导入过书），这些修复没有对象可修，
            // 空跑一遍只是白读几轮表，直接跳过。
            if (runCatching { appDb.bookDao.allBookCount }.getOrDefault(0) > 0) {
                runCatching { ReaderDataRepair.repairOnAppStart() }
            }
            LogUtils.init(this@App)
            LogUtils.d("App", "onCreate")
            LogUtils.logDeviceInfo()
            createNotificationChannels()
            LiveEventBus.config()
                .lifecycleObserverAlwaysActive(true)
                .autoClear(false)
                .enableLogger(AppConfig.recordLog)
                .setLogger(EventLogger())
            DefaultData.upVersion()
            // 卡顿监控要常驻 Looper 回调并频繁落日志，没开日志时不该占这份开销
            if (AppConfig.recordLog) {
                AppFreezeMonitor.init(this@App)
            }
            DispatchersMonitor.init()
            URL.setURLStreamHandlerFactory(ObsoleteUrlFactory(okHttpClient))
            launch { installGmsTlsProvider(appCtx) }
            initRhino()
            //初始化封面
            BookCover.toString()
            AutoTaskService.restoreSchedule(appCtx)
        }
        // 首屏优先：下面这些不着急的事等界面起来再补。
        // 原来它们全都挤在启动协程里，和首屏抢 CPU，表现就是启动卡半天，
        // 而且空数据库也一样卡，因为干的活跟数据多少没关系。
        Coroutine.async {
            delay(4000)
            runCatching { Cronet.preDownload() }
            runCatching { appDb.cacheDao.clearDeadline(System.currentTimeMillis()) }
            runCatching {
                if (getPrefBoolean(PreferKey.autoClearExpired, true)) {
                    val clearTime = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1)
                    appDb.searchBookDao.clearExpired(clearTime)
                }
            }
            runCatching { appDb.searchBookDao.clearUnsafeRows() }
            runCatching { RuleBigDataHelp.clearInvalid() }
            runCatching { BookHelp.clearInvalidCache() }
            runCatching { Backup.clearCache() }
            runCatching { ReadBookConfig.clearBgAndCache() }
        }
        // 书源排序检查已经挪到“导入书源之后”触发，启动这条不再扫全表。
        // 书源数量上千、序号又乱的时候，这一条能把首屏直接拖住好几秒。
        Coroutine.async {
            delay(8000)
            runCatching {
                if (AppConfig.syncBookProgress) {
                    AppCloudStorage.downloadAllBookProgress()
                }
            }
        }
        // 简繁词典好几兆，以前在启动第一波就强制全量加载，读一次分表就能把后面的任务全堵住。
        // 现在只做轻初始化，真正用到翻译时再按需加载。
        Coroutine.async {
            delay(12_000)
            runCatching {
                when (AppConfig.chineseConverterType) {
                    1 -> {
                        ChineseUtils.fixT2sDict()
                        ChineseUtils.preLoad(false, TransType.TRADITIONAL_TO_SIMPLE)
                    }

                    2 -> ChineseUtils.preLoad(false, TransType.SIMPLE_TO_TRADITIONAL)
                }
            }
        }
        StartupCost.finish()
    }

    /**
     * 只把数据库打开放在 UI 之前，修复本身不占主线程。
     * 修复要读全量配置再写回，摆在主线程就是白屏多转几秒；
     * 而它修的东西下一次进阅读页才会用到，晚这几百毫秒没有影响。
     */
    private fun repairReaderDataBeforeUi() {
        rescueOversizedWal()
        runCatching {
            appDb.openHelper.writableDatabase
        }.onFailure {
            Log.e("App", "open database before reader data repair failed", it)
        }
        purgeBrokenDiscoveryCacheOnce()
    }

    /**
     * 清一次发现页缓存，只在升级后第一次启动时做。
     *
     * v1.1.45 及更早版本里，发现页缓存的反序列化靠字段的泛型签名去判断
     * “这列是 SearchBook”，打包时 R8 把这个签名抹掉了，Gson 于是把每条结果
     * 解析成 LinkedTreeMap，之后按 SearchBook 强转必然抛 ClassCastException，
     * 表现就是“一打开就闪退、清空数据又能用、再逛一次发现页又崩”。
     *
     * 这些缓存本来就是可重建的，删掉零损失；不删的话，装上新包第一次启动
     * 仍会读到旧缓存，照样崩在同一个地方。所以这里是让新包能顺利起来的前提，
     * 不是可选优化。
     */
    private fun purgeBrokenDiscoveryCacheOnce() {
        runCatching {
            if (getPrefBoolean(KEY_PURGED_DISCOVERY_CACHE, false)) {
                return@runCatching
            }
            appDb.cacheDao.deleteByKeyPrefix("discovery_modern_result_")
            appDb.cacheDao.deleteByKeyPrefix("discovery_suite_snapshot_")
            putPrefBoolean(KEY_PURGED_DISCOVERY_CACHE, true)
            AppLog.put("发现页缓存解析存在类型隐患，已清理一次旧缓存")
        }.onFailure {
            Log.e("App", "purge discovery cache failed", it)
        }
    }

    /**
     * 日志文件大到会拖死启动时，先把它丢掉再开库。
     *
     * SQLite 的 -wal 是"已提交但还没并回主库"的部分。正常情况下开库会把它回放一次，
     * 但如果它涨到几十上百 MB（搜索和导入一边读一边写，自动 checkpoint 被读锁饿死，
     * 日志只增不减），这次回放就会长到被系统判为无响应、直接把进程杀掉：
     * 上次还能用，再打开就闪退，清空数据立刻就好——症状完全对得上。
     *
     * 删掉 -wal 等于回滚到上一次 checkpoint，代价只是最近一小段还没归档的写入
     * （搜索缓存那类可重建的东西），比"打不开"划算得多。
     * 阈值取 32MB：正常收尾后这里是 0 字节，真到这个量级一定是出问题了。
     */
    private fun rescueOversizedWal() {
        runCatching {
            val dbFile = getDatabasePath(AppDatabase.DATABASE_NAME)
            val wal = File(dbFile.absolutePath + "-wal")
            if (!wal.exists() || wal.length() < OVERSIZED_WAL_BYTES) return@runCatching
            val size = wal.length()
            val shm = File(dbFile.absolutePath + "-shm")
            runCatching { wal.delete() }
            runCatching { shm.delete() }
            AppLog.put("数据库日志异常膨胀（${size / 1024 / 1024}MB），已丢弃未归档部分以恢复正常启动")
        }
    }

    override fun attachBaseContext(base: Context) {
        runCatching {
            ThemeRuntimeKeys.migrateLegacyNightValues(base)
        }
        super.attachBaseContext(AppContextWrapper.wrap(base))
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        //只处理真正的亮暗切换，忽略车载/底座等 uiMode 类型变化，避免无谓重建
        val nightChanged = (newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK) !=
            (oldConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK)
        if (nightChanged && AppConfig.themeMode == "0") {
            val expectedNight = newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                Configuration.UI_MODE_NIGHT_YES
            val generation = themeConfigurationGeneration.incrementAndGet()
            themeConfigurationJob?.cancel()
            themeConfigurationJob = themeConfigurationScope.launch {
                try {
                    themeConfigurationMutex.lock()
                    try {
                        currentCoroutineContext().ensureActive()
                        if (generation != themeConfigurationGeneration.get()) return@launch
                        val applied = AppearanceKitManager.applyCurrentModeTheme(this@App, expectedNight)
                        currentCoroutineContext().ensureActive()
                        if (!applied || generation != themeConfigurationGeneration.get()) return@launch
                    } finally {
                        themeConfigurationMutex.unlock()
                    }
                    withContext(Dispatchers.Main.immediate) {
                        //必须用 newConfig 的 expectedNight，resources.configuration 被包装上下文固定为启动模式，跟随系统切换后不更新，否则会跳过 applyDayNight
                        if (generation == themeConfigurationGeneration.get() &&
                            AppConfig.themeMode == "0"
                        ) {
                            applyDayNight(this@App, expectedNight)
                        }
                    }
                } catch (_: CancellationException) {
                    // A newer system theme request superseded this one.
                } catch (e: Throwable) {
                    AppLog.put("apply system theme failed\n${e.localizedMessage}", e)
                }
            }
        }
        oldConfig = Configuration(newConfig)
    }

    /**
     * 尝试在安装了GMS的设备上(GMS或者MicroG)使用GMS内置的Conscrypt
     * 作为首选JCE提供程序，而使Okhttp在低版本Android上
     * 能够启用TLSv1.3
     * https://f-droid.org/zh_Hans/2020/05/29/android-updates-and-tls-connections.html
     * https://developer.android.google.cn/reference/javax/net/ssl/SSLSocket
     *
     * @param context
     * @return
     */
    private fun installGmsTlsProvider(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return
        }
        try {
            val gmsPackageName = "com.google.android.gms"
            val appInfo = packageManager.getApplicationInfo(gmsPackageName, 0)
            if ((appInfo.flags and ApplicationInfo.FLAG_SYSTEM) == 0) {
                return
            }
            val gms = context.createPackageContext(
                gmsPackageName,
                CONTEXT_INCLUDE_CODE or CONTEXT_IGNORE_SECURITY
            )
            gms.classLoader
                .loadClass("com.google.android.gms.common.security.ProviderInstallerImpl")
                .getMethod("insertProvider", Context::class.java)
                .invoke(null, gms)
        } catch (e: java.lang.Exception) {
            e.printStackTrace()
        }
    }

    /**
     * 创建通知ID
     */
    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val downloadChannel = NotificationChannel(
            channelIdDownload,
            getString(R.string.action_download),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }

        val readAloudChannel = NotificationChannel(
            channelIdReadAloud,
            getString(R.string.read_aloud),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }

        val webChannel = NotificationChannel(
            channelIdWeb,
            getString(R.string.web_service),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }

        val aiTaskChannel = NotificationChannel(
            channelIdAiTask,
            "AI任务",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }

        //向notification manager 提交channel
        notificationManager.createNotificationChannels(
            listOf(
                downloadChannel,
                readAloudChannel,
                webChannel,
                aiTaskChannel
            )
        )
    }

    private fun initRhino() {
        RhinoScriptEngine
        RhinoWrapFactory.register(BookSource::class.java, NativeBaseSource.factory)
        RhinoWrapFactory.register(RssSource::class.java, NativeBaseSource.factory)
        RhinoWrapFactory.register(HttpTTS::class.java, NativeBaseSource.factory)
        RhinoWrapFactory.register(ExploreRule::class.java, ReadOnlyJavaObject.factory)
        RhinoWrapFactory.register(SearchRule::class.java, ReadOnlyJavaObject.factory)
        RhinoWrapFactory.register(BookInfoRule::class.java, ReadOnlyJavaObject.factory)
        RhinoWrapFactory.register(ContentRule::class.java, ReadOnlyJavaObject.factory)
        RhinoWrapFactory.register(BookChapter::class.java, ReadOnlyJavaObject.factory)
        RhinoWrapFactory.register(Book.ReadConfig::class.java, ReadOnlyJavaObject.factory)
    }

    class EventLogger : DefaultLogger() {

        override fun log(level: Level, msg: String) {
            super.log(level, msg)
            LogUtils.d(TAG, msg)
        }

        override fun log(level: Level, msg: String, th: Throwable?) {
            super.log(level, msg, th)
            LogUtils.d(TAG, "$msg\n${th?.stackTraceToString()}")
        }

        companion object {
            private const val TAG = "[LiveEventBus]"
        }
    }

}
