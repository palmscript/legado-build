package io.legado.app.service

import io.legado.app.help.http.dns.DnsScope
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.offline.DefaultDownloaderFactory
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.Downloader
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.script.ScriptException
import io.legado.app.R
import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern
import io.legado.app.data.appDb
import io.legado.app.data.entities.HttpTTS
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.ai.AiReadAloudRoleService
import io.legado.app.help.book.characterBookKey
import io.legado.app.help.config.AppConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.exoplayer.InputStreamDataSource
import io.legado.app.help.http.mediaHttpClient as okHttpClient
import io.legado.app.help.readaloud.ReadAloudLoudnessAudioProcessor
import io.legado.app.help.readaloud.ReadAloudWavTone
import io.legado.app.help.readaloud.ReadAloudPlaybackState
import io.legado.app.help.readaloud.ReadAloudSpeakerLoudnessManager
import io.legado.app.help.readaloud.ReadAloudSpeechPlan
import io.legado.app.help.readaloud.ReadAloudSpeechPlanItem
import io.legado.app.help.readaloud.ReadAloudSpeechPlanner
import io.legado.app.help.readaloud.ReadAloudToneDiagnostics
import io.legado.app.help.readaloud.speech.SpeechRoute
import io.legado.app.help.readaloud.speech.SpeechVoiceCatalogRepository
import io.legado.app.help.readaloud.speech.SpeechVoiceGroupRepository
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadBook
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.ui.book.read.page.entities.TextChapter
import io.legado.app.ui.book.read.page.entities.buildReadAloudCues
import io.legado.app.ui.book.read.page.entities.indexForChapterPosition
import io.legado.app.utils.FileUtils
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.printOnDebug
import io.legado.app.utils.servicePendingIntent
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import org.json.JSONObject
import org.mozilla.javascript.WrappedException
import splitties.init.appCtx
import java.io.File
import java.io.InputStream
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 在线朗读
 */
@SuppressLint("UnsafeOptInUsageError")
class HttpReadAloudService : BaseReadAloudService(),
    Player.Listener {
    private val loudnessAudioProcessor by lazy {
        ReadAloudLoudnessAudioProcessor()
    }
    private val renderersFactory by lazy {
        object : DefaultRenderersFactory(this@HttpReadAloudService) {
            override fun buildAudioSink(
                context: android.content.Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink {
                return DefaultAudioSink.Builder(context)
                    .setAudioProcessors(arrayOf(loudnessAudioProcessor))
                    .setEnableFloatOutput(false)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .build()
            }
        }
    }
    private val exoPlayer: ExoPlayer by lazy {
        ExoPlayer.Builder(this, renderersFactory).build().apply {
            val accessibility = AppConfig.readAloudAudioChannel == "accessibility"
            setAudioAttributes(
                androidx.media3.common.AudioAttributes.Builder()
                    .setUsage(
                        if (accessibility) C.USAGE_ASSISTANCE_ACCESSIBILITY
                        else C.USAGE_MEDIA
                    )
                    .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                    .build(),
                // 焦点统一由 BaseReadAloudService 那一层申请，播放器这边必须关掉自己那一套。
                // 两边都申请就是自己打自己：先拿到的那次立刻被后一次顶掉，
                // 表现正是“读出一个字就停”，而勾上“忽略音频焦点”后反而全好——
                // 因为那时两边都不申请，谁也不顶谁。
                false
            )
            appliedSpeed = readAloudSpeedFactor()
            setPlaybackSpeed(appliedSpeed)
        }
    }

    private var appliedSpeed = 1f

    /** 本批音频的听感已经在文件层做过，播放端不再重复施加同一曲线 */
    /**
     * 哪几段音频文件在生成时做过听感处理，按段记。
     *
     * 以前是一个全局布尔：一旦为真，后面某一段处理失败也会被当成“处理过了”，
     * 播放端就不再补那一层，于是一会儿是文件层做过的澎湃低音、一会儿是原声，听着飘。
     * 播放端只在这张表里查本段，查不到就自己补，谁也不会替别人作证。
     */
    /**
     * 听感只有一个来源：播放端的实时处理。
     *
     * v1.1.53 起，落盘音频一律是引擎原声，文件层不再改一个采样；
     * 八段低频与发言人响度都由播放端做，整次朗读一个档位、一副滤波器状态。
     * 这样缓存全部有效，也不会出现“同一句里一半处理过、一半是原声”。
     */

    /**
     * 正在现场合成、还没落盘的段。
     *
     * 看门狗以前只会看“多久没出声”，八秒一到就接管；可如果这一句本来就在合成，
     * 八秒只是它还没写完，接管反而把队列打乱，听着就是隔一阵顿一下、又自己恢复。
     * 有这个集合，看门狗就知道“等的是合成，不是播放端坏了”，不用靠猜时间。
     */
    private val synthesizingCues =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Int, Boolean>())

    /** 语速倍速档位：0 档=1.0 倍，每档加 0.5，最高 3.0 */
    private fun readAloudSpeedFactor(): Float =
        1.0f + 0.5f * AppConfig.readAloudSpeedBoost.coerceIn(0, 4)

    private companion object {
        /** 听感调参版本：参数一改就换号，旧目录整批作废，避免播放上一版处理过的文件 */
        const val TONE_CACHE_VERSION = "tone-v20"

        /** 合成被屏幕阅读器打断时的尝试次数，最后一次仍失败才计入降级 */
        const val SYNTH_RETRY_TIMES = 3

        /**
         * 单句合成的等待上限。
         *
         * 正常一句一秒左右就出；45 秒是四十多倍余量。超过这个数就按这一句失败处理，
         * 只影响这一句，不能把整段朗读拖在这里。
         */
        const val SYNTH_ONCE_TIMEOUT_MS = 45_000L

        /** 合成期间看文件的间隔：20 毫秒，文件一写完就能被看到 */
        const val SYNTH_FILE_POLL_MS = 20L

        /**
         * 能被当作“合成完成”的最小音频体积。
         * 引擎（尤其云引擎）会先把文件建出来、只写几十字节的头就停在那里，
         * 我们的“文件写完”判定在 60 毫秒内就把它认成成品，拿去播就是
         * UnrecognizedInputFormatException: Source error，再连错五次跳过。
         * 8k/16bit 单声道一秒约 16KB，最短一句话也远大于 2KB；静默占位是 2160 字节，刚好在上面。
         */
        const val MIN_AUDIO_BYTES = 2048L

        /** 文件超过这么久一个字节都不长，就当它不会长了，早点失败去走静默占位 */
        const val SYNTH_STAGNANT_TIMEOUT_MS = 3_000L

        /** 播放前瞻批大小：一次连续合成几段再交给播放器，手里有存货才不会播完一段就断 */
        const val READ_ALOUD_AHEAD_BATCH = 4
    }
    /**
     * 听感处理结果的目录。
     *
     * 目录按“调参版本 + 听感档位”分开：这里存的是处理过的 PCM 音频，文件一旦存在
     * 就不会重新合成，也不会有第二次处理的机会。所以参数一改就必须换目录，
     * 否则听到的永远是上一个版本处理完的残骸。
     */
    private fun ttsFolderPath(): String {
        val root = File(cacheDir, "httpTTS")
        val dir = File(File(root, TONE_CACHE_VERSION), AppConfig.readAloudTonePreset)
        FileUtils.createFolderIfNotExist(dir.absolutePath)
        return dir.absolutePath + File.separator
    }
    private val cache by lazy {
        SimpleCache(
            File(cacheDir, "httpTTS_cache"),
            LeastRecentlyUsedCacheEvictor(128 * 1024 * 1024),
            StandaloneDatabaseProvider(appCtx)
        )
    }
    private val cacheDataSinkFactory by lazy {
        CacheDataSink.Factory()
            .setCache(cache)
    }
    private val loadErrorHandlingPolicy by lazy {
        CustomLoadErrorHandlingPolicy()
    }
    private var speechRate: Int = AppConfig.speechRatePlay + 5
    private var downloadTask: Coroutine<*>? = null
    private var playIndexJob: Job? = null
    private var playErrorNo = 0

    /** 用户要播、但音频还没进播放列表的那一句；合成回来后会自己接上 */
    private var pendingCueIndex: Int? = null

    /** 开始等这一句的时刻；等太久就要自愈，否则翻过去会一直静着 */
    private var pendingCueSince = 0L

    /** 自愈重建用的落点：用户翻到的那一页 */
    private var pendingRetryPageIndex = 0
    private var pendingRetryPageStart = 0

    /** 等音频的上限；超过就直接按当前页重建整章，宁可空档不要无声 */
    private val pendingCueTimeoutMs = 6000L

    /** 静默看门狗：多久检查一次、多久没进度算"死了" */
    private val SILENT_WATCHDOG_CHECK_MS = 5000L
    private val SILENT_WATCHDOG_TIMEOUT_MS = 25000L
    private var silentWatchdogJob: Job? = null
    private var silentRebuilds = 0

    /** 被读屏等外部声音抢占后延迟检查一次，确认是不是真的停了 */
    private val resumeCheckHandler = Handler(Looper.getMainLooper())

    private val resumeCheckRunnable = Runnable {
        runCatching {
            if (pause) return@runCatching
            if (exoPlayer.mediaItemCount <= 0) return@runCatching
            if (exoPlayer.playbackState == Player.STATE_ENDED) return@runCatching
            if (!exoPlayer.isPlaying) {
                exoPlayer.play()
            }
        }
    }
    private val downloadTaskActiveLock = Mutex()

    /**
     * 云端朗读挂起看门狗。
     *
     * 音频是一次把整章塞进播放列表的，但“塞进列表”和“真的响起来”是两件事。
     * 一段念完，如果下一段的音频还没合成回来，就会停在“准备朗读”里干等，
     * 而且没有任何回调会通知这件事——只能自己盯。
     * 日志里的现场就是：18:03:25 进了 preparing，一直停到 18:04:31 用户自己
     * 进了一次发言人设置才被重建，中间 65 秒没有一次推进。
     */
    private var lastHttpAudioProgressAt = 0L
    private var httpAudioWatchdogJob: Job? = null
    private var httpAudioRecoveries = 0

    private fun markHttpAudioProgress() {
        lastHttpAudioProgressAt = SystemClock.elapsedRealtime()
    }

    /** 预计这一段该响多久：优先用音频真实时长，拿不到就按字数估 */
    private fun expectedHttpAudioDurationMs(cueIndex: Int): Long {
        val duration = runCatching { exoPlayer.duration }.getOrDefault(0L)
        if (duration > 0L) {
            return (duration * 1.25).toLong().coerceIn(3_000L, 60_000L)
        }
        val textLength = contentList.getOrNull(cueIndex)?.length ?: 0
        if (textLength <= 0) return 8_000L
        val speed = readAloudSpeedFactor().coerceIn(0.5f, 2.0f)
        val estimated = (textLength * 210L / speed * 1.4f).toLong() + 900L
        return estimated.coerceIn(4_000L, 40_000L)
    }

    private fun startHttpAudioWatchdog() {
        httpAudioWatchdogJob?.cancel()
        httpAudioWatchdogJob = null
        markHttpAudioProgress()
        httpAudioRecoveries = 0
        httpAudioWatchdogJob = lifecycleScope.launch {
            while (true) {
                delay(900)
                // 暂停时别退出：resumeReadAloud 只置 pause=false，不会重走 play()，
                // 一旦在这里 return，恢复播放之后就没有人盯着了。
                // 暂停期间也要刷新心跳，否则一恢复就拿着几小时前的时间差误判。
                if (pause) {
                    markHttpAudioProgress()
                    continue
                }
                // 播放列表空着、或播放器在 IDLE，说明音频还没进列表。
                // 合成这一侧已经改成“文件写完就算成”（20 毫秒一看，单句 45 秒封顶），
                // 所以一段音频从请求到落盘正常在一秒量级；这里再给 8 秒，
                // 八秒还没进列表就不该继续等——那是播放端的问题，不是合成慢。
                val state = exoPlayer.playbackState
                val idle = SystemClock.elapsedRealtime() - lastHttpAudioProgressAt
                val waitingForAudio = exoPlayer.mediaItemCount <= 0 || state == Player.STATE_IDLE
                if (waitingForAudio) {
                    if (idle < 8_000L) continue
                    // 这一段（或紧接着的下一段）还在合成。八秒对合成来说不说明什么，
                    // 单句上限本来就是四十五秒；这里给到三十秒，只在真正没进展时才接管。
                    if (idle < 30_000L &&
                        (synthesizingCues.contains(nowSpeak) || synthesizingCues.contains(nowSpeak + 1))
                    ) {
                        continue
                    }
                } else {
                    if (exoPlayer.isPlaying) {
                        // 播放器确实在出声，就说明它是活的：刷新心跳并清掉接管计数
                        markHttpAudioProgress()
                        httpAudioRecoveries = 0
                        continue
                    }
                    if (idle < expectedHttpAudioDurationMs(nowSpeak)) continue
                }
                if (httpAudioRecoveries >= 3) {
                    AppLog.put("云端朗读连续挂起 ${httpAudioRecoveries} 次，停止自动接管")
                    return@launch
                }
                httpAudioRecoveries++
                AppLog.put(
                    "云端朗读挂起 ${idle}ms，第 ${httpAudioRecoveries} 次接管，" +
                            "播放状态 $state，当前第 ${nowSpeak} 段，" +
                            "在合成 ${synthesizingCues.size} 段"
                )
                markHttpAudioProgress()
                postReadAloudPlaybackPhase(
                    ReadAloudPlaybackState.PHASE_BUFFERING,
                    cueIndex = nowSpeak,
                    message = "音频恢复中"
                )
                // 先试把“等着的那一句”接上：可能音频已经到了，只是没被接上
                if (pendingCueIndex != null) {
                    startPendingCue()
                    if (pendingCueIndex == null) continue
                }
                // 还接不上就重起当前这一段
                retryCurrentCue()
            }
        }
    }

    private data class NextChapterSpeechPlan(
        val chapter: TextChapter,
        val plan: ReadAloudSpeechPlan
    )

    private data class SpeakAudioRequest(
        val index: Int,
        val text: String,
        val speakText: String,
        val fileName: String,
        val route: SpeechRoute?,
        val speechItem: ReadAloudSpeechPlanItem?,
        val httpTts: HttpTTS?
    )

    private data class AudioDownloadTask(
        val request: SpeakAudioRequest,
        val downloader: Downloader
    )

    private data class SynthesisResult(
        val success: Boolean,
        val error: Throwable? = null
    )

    private fun suppressRouteTtsError(route: SpeechRoute?): Boolean {
        return AppConfig.aiReadAloudRoleEnabled && route?.isConfigured == true
    }

    override fun onCreate() {
        super.onCreate()
        exoPlayer.addListener(this)
        startSilentWatchdog()
    }

    /**
     * 静默看门狗。
     *
     * 长时间听书偶尔会走到"播放态、但没有声音、进度也不动"的死角：
     * 音频没合成回来、句柄丢了、或者解码器卡住。以前没有任何兜底，
     * 只能等用户发现不对再手动点一次。这里每 5 秒看一次进度时间戳，
     * 超过 25 秒没动就按当前页重建一次；连续三次还无效就停手并写日志，
     * 免得跟一个坏章死磕。
     */
    private fun startSilentWatchdog() {
        if (silentWatchdogJob?.isActive == true) return
        silentWatchdogJob = lifecycleScope.launch {
            while (isActive) {
                delay(SILENT_WATCHDOG_CHECK_MS)
                if (pause || !isPlay()) {
                    silentRebuilds = 0
                    continue
                }
                val last = lastProgressAt
                if (last <= 0L) continue
                val silentFor = System.currentTimeMillis() - last
                if (silentFor < SILENT_WATCHDOG_TIMEOUT_MS) {
                    silentRebuilds = 0
                    continue
                }
                if (silentRebuilds >= 3) {
                    AppLog.put(
                        "朗读连续${silentRebuilds}次静默重建仍无声音，停止自愈（静默${silentFor / 1000}秒）"
                    )
                    silentRebuilds = 0
                    lastProgressAt = System.currentTimeMillis()
                    continue
                }
                silentRebuilds++
                val page = ReadBook.durPageIndex
                val pageStart = runCatching {
                    ReadBook.curTextChapter?.getReadLength(page)
                }.getOrNull() ?: 0
                val offset = (ReadBook.durChapterPos - pageStart).coerceAtLeast(0)
                AppLog.put(
                    "朗读${silentFor / 1000}秒无进度推进，第${silentRebuilds}次按当前页重建" +
                            "（章${ReadBook.durChapterIndex} 页$page 偏移$offset）"
                )
                lastProgressAt = System.currentTimeMillis()
                runCatching { restartReadAloudAt(page, offset) }
                    .onFailure { AppLog.put("静默重建出错\n$it", it) }
            }
        }
    }

    override fun onDestroy() {
        silentWatchdogJob?.cancel()
        silentWatchdogJob = null
        httpAudioWatchdogJob?.cancel()
        httpAudioWatchdogJob = null
        // 引擎可能正忙着给读屏供声，stop()/shutdown() 会卡在它的 binder 上。
        // 这里是系统回调、跑在主线程，绝不能等它：只把引用摘掉，释放动作发到后台。
        val dyingTts = systemTts
        systemTts = null
        systemTtsReady = false
        releaseTtsOffThread(dyingTts)
        super.onDestroy()
        downloadTask?.cancel()
        exoPlayer.release()
        cache.release()
        Coroutine.async {
            removeCacheFile()
        }
    }

    override fun play() {
        pageChanged = false
        exoPlayer.stop()
        // 诊断：把这次到底由哪个引擎出声念出来。
        // 以后看日志一眼就能分清走的是云端（HttpReadAloudService + httpTTS 名称）
        // 还是本地系统 TTS（那条会打 initTts engine:包名），不用再靠猜。
        AppLog.putDebug(
            "朗读引擎 route=engineType:${ReadAloud.speechRoute.engineType} " +
                    "engineValue:${ReadAloud.speechRoute.engineValue} " +
                    "httpTTS:${ReadAloud.httpTTS?.name ?: "-"}(id=${ReadAloud.httpTTS?.id ?: "-"})"
        )
        if (!requestFocus()) return
        if (contentList.isEmpty()) {
            AppLog.putDebug("朗读列表为空")
            ReadBook.readAloud()
        } else {
            super.play()
            // 首句也要走一遍音量与语速适配，否则第一句和第二句声音对不上
            applySpeakerVolume(nowSpeak)
            if (AppConfig.streamReadAloudAudio) {
                downloadAndPlayAudiosStream()
            } else {
                downloadAndPlayAudios()
            }
            startHttpAudioWatchdog()
        }
    }

    override fun playStop() {
        downloadTask?.cancel()
        pendingCueIndex = null
        resumeCheckHandler.removeCallbacks(resumeCheckRunnable)
        httpAudioWatchdogJob?.cancel()
        httpAudioWatchdogJob = null
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        exoPlayer.volume = 1f
        loudnessAudioProcessor.setGain(1f)
        playIndexJob?.cancel()
    }

    private fun updateNextPos() {
        if (!moveToNextCue()) {
            nextChapter()
        }
    }

    protected override fun moveToCue(
        cueIndex: Int,
        chapterPosition: Int,
        expectedChapterIndex: Int,
        play: Boolean,
        fromUserPage: Boolean
    ) {
        if (expectedChapterIndex >= 0 && expectedChapterIndex != ReadBook.durChapterIndex) return
        val targetIndex = when {
            chapterPosition >= 0 -> readAloudCues.indexForChapterPosition(chapterPosition)
            cueIndex in contentList.indices -> cueIndex
            else -> -1
        }
        if (targetIndex !in contentList.indices) return
        val mediaIndex = (0 until exoPlayer.mediaItemCount).firstOrNull { index ->
            mediaItemCueIndex(exoPlayer.getMediaItemAt(index)) == targetIndex
        }
        if (mediaIndex == null) {
            // 音频还没进播放列表：可能是合成还没回来，也可能是跳到了还没生成的句子。
            // 以前的写法在这里直接 playStop()，而 playStop 会 cancel 掉 downloadTask，
            // 等于把自己的合成任务掐死，于是首句永远等不到，只能让用户点第二次。
            // 现在只记下想播的句子，等播放列表真正更新后再自己接上。
            pendingCueIndex = targetIndex
            pendingCueSince = System.currentTimeMillis()
            pendingRetryPageIndex = readAloudCues.getOrNull(targetIndex)?.pageIndex ?: pageIndex
            pendingRetryPageStart = chapterPosition.coerceAtLeast(0)
            if (fromUserPage) {
                alignCueToUserPage(targetIndex, chapterPosition)
                // 用户翻页但音频还没就绪：进度必须报“新页首”，不能报旧位置，
                // 否则阅读页拿到的是旧位置，1.5 秒让位一过就把页面拽回原处，
                // 表现就是“往回翻没反应、只能往后翻”。
                upTtsProgress(chapterPosition)
            } else {
                syncToCueIndex(targetIndex)
                upTtsProgress(readAloudNumber + 1)
            }
            if (!play) {
                pendingCueIndex = null
                playStop()
                pageChanged = true
                postReadAloudPlaybackPhase(ReadAloudPlaybackState.PHASE_PAUSED, playing = false)
            }
            return
        }
        playIndexJob?.cancel()
        if (fromUserPage) {
            // 用户翻页：朗读挪到这一页，阅读位置保持用户翻到的页首，不回弹
            alignCueToUserPage(targetIndex, chapterPosition)
        } else {
            syncToCueIndex(targetIndex)
        }
        applySpeakerVolume(targetIndex)
        upTtsProgress(readAloudNumber + 1)
        exoPlayer.seekTo(mediaIndex, 0L)
        if (exoPlayer.playbackState == Player.STATE_IDLE) {
            exoPlayer.prepare()
        }
        if (play) {
            if (pause) {
                super.resumeReadAloud()
            }
            exoPlayer.play()
            postExoPlaybackPhase()
            markHttpAudioProgress()
        } else {
            exoPlayer.pause()
            super.pauseReadAloud(abandonFocus = false)
            postReadAloudPlaybackPhase(ReadAloudPlaybackState.PHASE_PAUSED, playing = false)
        }
        upPlayPos()
    }

    /**
     * 想把等的那一句接上：音频已进播放列表就跳过去起播。
     * 没等到就继续等下一轮时间线更新，不取消任何任务。
     */
    private fun startPendingCue() {
        val pending = pendingCueIndex ?: return
        val index = (0 until exoPlayer.mediaItemCount).firstOrNull { i ->
            mediaItemCueIndex(exoPlayer.getMediaItemAt(i)) == pending
        } ?: run {
            // 等不到就不再干等：音频可能压根没排到这一句，翻过去就是永久无声。
            // 超过上限就按用户翻到的那一页整章重建一次，宁可一两秒空档也不要没声音。
            if (pendingCueSince > 0 &&
                System.currentTimeMillis() - pendingCueSince >= pendingCueTimeoutMs
            ) {
                pendingCueIndex = null
                pendingCueSince = 0
                AppLog.putDebug("等待音频超时（段$pending），按当前页重建朗读")
                restartReadAloudAt(pendingRetryPageIndex, pendingRetryPageStart)
            }
            return
        }
        pendingCueIndex = null
        pendingCueSince = 0
        playIndexJob?.cancel()
        syncToCueIndex(pending)
        // 首句以前没走过这一层，音量一直是默认值，第二句才切到学习到的增益
        applySpeakerVolume(pending)
        upTtsProgress(readAloudNumber + 1)
        exoPlayer.seekTo(index, 0L)
        if (exoPlayer.playbackState == Player.STATE_IDLE) {
            exoPlayer.prepare()
        }
        if (!pause) {
            exoPlayer.play()
        }
        postExoPlaybackPhase()
        markHttpAudioProgress()
        upPlayPos()
    }

    private fun mediaItemCueIndex(mediaItem: MediaItem?): Int? {
        return (mediaItem?.localConfiguration?.tag as? Int)
            ?.takeIf { it in contentList.indices }
    }

    private fun syncToMediaItemCue(mediaItem: MediaItem? = exoPlayer.currentMediaItem): Int {
        val cueIndex = mediaItemCueIndex(mediaItem)
        if (cueIndex != null) {
            if (cueIndex != nowSpeak) {
                syncToCueIndex(cueIndex)
            }
            applySpeakerVolume(cueIndex)
            return cueIndex
        }
        return nowSpeak
    }

    private fun applySpeakerVolume(cueIndex: Int = nowSpeak) {
        exoPlayer.volume = 1f
        loudnessAudioProcessor.setGain(speakerLoudnessInfo(cueIndex).gain)
        // 听感只走播放端这一条路，整次朗读从头到尾同一个档位。
        // 落盘的音频一律保持原声（文件层不再处理），所以这里永远用当前设定档，
        // 不按段判断、不按来源判断——播放途中没有第二次判定，就没有“念到一半变了”。
        loudnessAudioProcessor.setTone(AppConfig.readAloudTonePreset)
        val speed = readAloudSpeedFactor()
        if (speed != appliedSpeed) {
            appliedSpeed = speed
            exoPlayer.setPlaybackSpeed(speed)
        }
    }

    override fun onReadAloudAudioConfigChanged() {
        applySpeakerVolume()
    }

    private fun downloadAndPlayAudios() {
        exoPlayer.clearMediaItems()
        downloadTask?.cancel()
        downloadTask = execute {
            // 预取已经移到锁外，httpTts 必须在锁外就取好，否则作用域够不着
            val httpTts = ReadAloud.httpTTS
            downloadTaskActiveLock.withLock {
                ensureActive()
                val requests = buildCurrentAudioRequests(httpTts)
                val concurrency = maxSynthesisThreadCount(requests)
                // 系统引擎一次只能合成一句，但“合成一句、放一句、播完再等下一句”就是句间必停：
                // 播放列表里永远只有 0~1 段的存货，播放器一播完就得等下一段落盘。
                // 这里把整章切小批连续合成，合成跑在播放前面半步；头一批仍然只做一段，
                // 先把声音放出来，不让首句白等整批。
                val aheadBatch = maxOf(concurrency, READ_ALOUD_AHEAD_BATCH)
                var base = 0
                while (base < requests.size) {
                    ensureActive()
                    val size = if (base == 0) concurrency else aheadBatch
                    val end = minOf(base + size, requests.size)
                    val batch = requests.subList(base, end)
                    // 以前这里是一批失败就 return@execute：一章里只要有一段合不出来，
                    // 整章剩下的段全部不再合成，播放列表到那儿就断，听感就是“念到后面突然没了”。
                    // 越到章末需要现场合成的段越多，所以看起来是越往后越容易崩。
                    // 现在只有首批就失败才放弃（那说明引擎整体不可用）；
                    // 后续批里的失败段已经在 prepareAudioRequest 里补了静默占位，段数不会缺。
                    val batchOk = prepareAudioRequests(batch, pauseOnFailure = base == 0)
                    if (!batchOk && base == 0) return@execute
                    launch(Main) {
                        batch.forEach { request ->
                            val file = getSpeakFileAsMd5(request.fileName)
                            exoPlayer.addMediaItem(
                                mediaItemForRequest(request, Uri.fromFile(file))
                            )
                        }
                    }
                    base = end
                }
            }
            // 预取移出锁外：原来它在 downloadTaskActiveLock 里面等下一章，
            // 最长 10 分钟，这期间任何重建/重试都要排队等这把锁，
            // 于是“停一下、自己恢复、又停”的间隔越来越短。
            preDownloadAudios(httpTts)
        }.onError {
            if (it is CancellationException) return@onError
            AppLog.put("朗读下载出错\n${it.localizedMessage}", it, true)
        }
    }

    private suspend fun preDownloadAudios(httpTts: HttpTTS?) {
        val requests = waitForNextChapterAudioRequests(httpTts)
        prepareAudioRequests(requests, pauseOnFailure = false)
    }

    private fun downloadAndPlayAudiosStream() {
        exoPlayer.clearMediaItems()
        downloadTask?.cancel()
        downloadTask = execute {
            val httpTts = ReadAloud.httpTTS
            downloadTaskActiveLock.withLock {
                ensureActive()
                val requests = buildCurrentAudioRequests(httpTts)
                val workerCount = maxSynthesisThreadCount(requests)
                val downloaderChannel = Channel<AudioDownloadTask>((workerCount * 2).coerceAtLeast(4))
                repeat(workerCount) {
                    launch {
                        for (task in downloaderChannel) {
                            task.downloader.download(null)
                            learnSpeakerLoudness(task.request)
                        }
                    }
                }
                try {
                    requests.forEach { request ->
                        ensureActive()
                        val dataSourceFactory = createDataSourceFactory(
                            request.httpTts,
                            request.speakText,
                            request.route,
                            request.fileName
                        )
                        val downloader = createDownloader(dataSourceFactory, request.fileName)
                        downloaderChannel.send(AudioDownloadTask(request, downloader))
                        val mediaSource = createMediaSource(dataSourceFactory, request)
                        launch(Main) {
                            exoPlayer.addMediaSource(mediaSource)
                        }
                    }
                } finally {
                    downloaderChannel.close()
                }
            }
            // 同一条：预取不占锁。这里不再往 downloaderChannel 里塞任务，
            // 通道在 finally 里已经关了；预取只做文件层合成，下一章要播时直接读文件。
            preDownloadAudiosStream(httpTts)
        }.onError {
            if (it is CancellationException) return@onError
            AppLog.put("朗读下载出错\n${it.localizedMessage}", it, true)
        }
    }

    private suspend fun preDownloadAudiosStream(httpTts: HttpTTS?) {
        prepareAudioRequests(
            waitForNextChapterAudioRequests(httpTts),
            pauseOnFailure = false
        )
    }

    private suspend fun waitForNextChapterAudioRequests(httpTts: HttpTTS?): List<SpeakAudioRequest> {
        val bookUrl = ReadBook.book?.bookUrl ?: return emptyList()
        val currentChapterIndex = ReadBook.durChapterIndex
        // 没有下一章（书末）或下一章还没加载完：直接返回，不要在这儿空等。
        // 原来这里等 120 次 × 5 秒 = 10 分钟，而且是守在 downloadTaskActiveLock 里等的，
        // 期间任何重建都被挡在锁外面——这就是“读到后面停一下、自己恢复、间隔越来越短”。
        if (ReadBook.nextTextChapter == null) return emptyList()
        // 上限收到 30 秒：下一章的加载是由翻章触发的，这里多等也不会推动它。
        repeat(6) { attempt ->
            currentCoroutineContext().ensureActive()
            if (ReadBook.book?.bookUrl != bookUrl || ReadBook.durChapterIndex != currentChapterIndex) {
                return emptyList()
            }
            val requests = buildNextChapterAudioRequests(httpTts)
            if (requests.isNotEmpty()) return requests
            if (attempt < 5) delay(5_000)
        }
        return emptyList()
    }

    private fun buildCurrentAudioRequests(httpTts: HttpTTS?): List<SpeakAudioRequest> {
        return contentList.mapIndexedNotNull { index, content ->
            if (index < nowSpeak) return@mapIndexedNotNull null
            var text = content
            if (paragraphStartPos > 0 && index == nowSpeak) {
                text = text.substring(paragraphStartPos.coerceIn(0, text.length))
            }
            val route = speechRouteForIndex(index)
            val routeHttpTts = httpTtsForRoute(httpTts, route)
            buildAudioRequest(
                index = index,
                text = text,
                chapter = textChapter,
                route = route,
                speechItem = speechItems.getOrNull(index),
                httpTts = routeHttpTts
            )
        }
    }

    private fun buildNextChapterAudioRequests(httpTts: HttpTTS?): List<SpeakAudioRequest> {
        val nextPlan = buildNextChapterSpeechPlan() ?: return emptyList()
        return nextPlan.plan.cues.mapIndexed { index, cue ->
            val route = nextPlan.plan.routes.getOrNull(index)
            buildAudioRequest(
                index = index,
                text = cue.text,
                chapter = nextPlan.chapter,
                route = route,
                speechItem = nextPlan.plan.items.getOrNull(index),
                httpTts = httpTtsForRoute(httpTts, route)
            )
        }
    }

    private fun buildAudioRequest(
        index: Int,
        text: String,
        chapter: TextChapter?,
        route: SpeechRoute?,
        speechItem: ReadAloudSpeechPlanItem?,
        httpTts: HttpTTS?
    ): SpeakAudioRequest {
        val speakText = text.replace(AppPattern.notReadAloudRegex, "")
        if (speakText.isEmpty()) {
            AppLog.put("阅读段落内容为空，使用无声音频代替。\n朗读文本：$text")
        }
        return SpeakAudioRequest(
            index = index,
            text = text,
            speakText = speakText,
            fileName = md5SpeakFileName(text, chapter, route),
            route = route,
            speechItem = speechItem,
            httpTts = httpTts
        )
    }

    private suspend fun prepareAudioRequests(
        requests: List<SpeakAudioRequest>,
        pauseOnFailure: Boolean
    ): Boolean = coroutineScope {
        if (requests.isEmpty()) return@coroutineScope true
        val distinctRequests = requests.distinctBy { it.fileName }
        val engineSemaphores = distinctRequests
            .groupBy { it.engineLimitKey() }
            .mapValues { (_, items) ->
                Semaphore(items.maxOf { it.synthesisThreadCount() }.coerceIn(1, 8))
            }
        val globalSemaphore = Semaphore(maxSynthesisThreadCount(distinctRequests))
        distinctRequests.map { request ->
            async {
                globalSemaphore.withPermit {
                    engineSemaphores.getValue(request.engineLimitKey()).withPermit {
                        prepareAudioRequest(request, pauseOnFailure)
                    }
                }
            }
        }.awaitAll().all { it }
    }

    private suspend fun prepareAudioRequest(
        request: SpeakAudioRequest,
        pauseOnFailure: Boolean
    ): Boolean {
        if (request.speakText.isEmpty()) {
            createSilentSound(request.fileName)
            return true
        }
        if (hasSpeakFile(request.fileName)) {
            // 缓存直接复用。v1.1.52 曾把没有听感标记的老缓存全部作废重合成，
            // 结果每章几十句都要现场合成，播放器等不到音频，卡二十秒的老毛病当场回来。
            // 听感一致性交给播放端统一处理，缓存一个字节都不动。
            learnSpeakerLoudness(request)
            return true
        }
        synthesizingCues.add(request.index)
        return try {
            runCatching {
            val result = synthesizeRequestWithFallback(request)
            if (!result.success) {
                result.error?.let { throw it }
                createSilentSound(request.fileName)
            } else {
                learnSpeakerLoudness(request)
            }
            true
            }.getOrElse { throwable ->
                if (throwable is CancellationException) throw throwable
                // 这一段确实合不出来（超时、引擎报错、文件写不出来）。
                // 补一段静默占位，保证每个 cue 在播放列表里都有对应的项：
                // 缺项会让播放推进跳过整段甚至错位，比“这一段没声”严重得多。
                AppLog.put("合成失败，改用静默占位 cue=${request.index}", throwable)
                dumpReadAloudError("合成失败，静默占位", throwable)
                runCatching { createSilentSound(request.fileName) }
                if (pauseOnFailure) pauseReadAloud()
                false
            }
        } finally {
            synthesizingCues.remove(request.index)
        }
    }

    private fun learnSpeakerLoudness(request: SpeakAudioRequest) {
        if (request.speakText.isBlank()) return
        if (!ReadAloudSpeakerLoudnessManager.needsAnalysis(request.speechItem, request.route)) return
        lifecycleScope.launch(IO) {
            ReadAloudSpeakerLoudnessManager.analyzeAndRecord(
                file = getSpeakFileAsMd5(request.fileName),
                item = request.speechItem,
                route = request.route
            )
        }
    }

    private suspend fun synthesizeRequestWithFallback(request: SpeakAudioRequest): SynthesisResult {
        val primary = synthesizeToSpeakFile(
            fileName = request.fileName,
            speakText = request.speakText,
            route = request.route,
            httpTts = request.httpTts
        )
        if (primary.success || !AppConfig.aiReadAloudRoleEnabled) return primary
        val fallbackRoutes = fallbackRoutesFor(request.route)
        var lastError = primary.error
        fallbackRoutes.forEach { route ->
            currentCoroutineContext().ensureActive()
            val result = synthesizeToSpeakFile(
                fileName = request.fileName,
                speakText = request.speakText,
                route = route,
                httpTts = httpTtsForRoute(ReadAloud.httpTTS, route)
            )
            if (result.success) {
                SpeechVoiceGroupRepository.markInvalidRoute(request.route, reason = "合成失败")
                AppLog.putDebug("多角色 TTS 路由失败，已临时改用：${route.speakerName.ifBlank { route.engineType }}")
                return result
            }
            lastError = result.error ?: lastError
        }
        return SynthesisResult(false, lastError)
    }

    private suspend fun synthesizeToSpeakFile(
        fileName: String,
        speakText: String,
        route: SpeechRoute?,
        httpTts: HttpTTS?
    ): SynthesisResult {
        return runCatching {
            if (route?.engineType == SpeechRoute.ENGINE_SYSTEM || httpTts == null) {
                synthesizeSystemSpeakFile(fileName, speakText, route ?: defaultSystemRoute())
            } else {
                val inputStream = getSpeakStream(httpTts, speakText, route)
                if (inputStream != null) {
                    createSpeakFile(fileName, inputStream)
                    true
                } else {
                    false
                }
            }
        }.fold(
            onSuccess = { SynthesisResult(it) },
            onFailure = { throwable ->
                if (throwable is CancellationException) throw throwable
                SynthesisResult(false, throwable)
            }
        )
    }

    private fun maxSynthesisThreadCount(requests: List<SpeakAudioRequest>): Int {
        return requests.maxOfOrNull { it.synthesisThreadCount() }?.coerceIn(1, 8) ?: 1
    }

    private fun SpeakAudioRequest.synthesisThreadCount(): Int {
        if (route?.engineType == SpeechRoute.ENGINE_SYSTEM || httpTts == null) return 1
        return httpTts.synthesisThreadCount.coerceIn(1, 8)
    }

    private fun SpeakAudioRequest.usesSystemSynthesis(): Boolean {
        return route?.engineType == SpeechRoute.ENGINE_SYSTEM || httpTts == null
    }

    private fun SpeakAudioRequest.engineLimitKey(): String {
        return if (route?.engineType == SpeechRoute.ENGINE_SYSTEM || httpTts == null) {
            "system:${route?.engineValue.orEmpty()}"
        } else {
            "http:${httpTts.id}"
        }
    }

    private fun buildNextChapterSpeechPlan(): NextChapterSpeechPlan? {
        val chapter = ReadBook.nextTextChapter?.takeIf { it.isCompleted } ?: return null
        val baseCues = chapter.buildReadAloudCues(readAloudByPage)
        if (baseCues.isEmpty()) return null
        val roleCacheKey = if (AppConfig.aiReadAloudRoleEnabled) {
            AiReadAloudRoleService.cacheForPlayback(
                ReadBook.book,
                chapter,
                baseCues.map { it.text }
            )?.cacheKey ?: return null
        } else {
            null
        }
        val plan = ReadAloudSpeechPlanner.build(
            bookUrl = ReadBook.book?.characterBookKey(),
            chapter = chapter,
            baseCues = baseCues,
            multiRoleEnabled = AppConfig.aiReadAloudRoleEnabled,
            roleCacheKey = roleCacheKey
        )
        return NextChapterSpeechPlan(chapter, plan)
    }

    private fun createDataSourceFactory(
        httpTts: HttpTTS?,
        speakText: String,
        route: SpeechRoute? = null,
        fileName: String? = null
    ): CacheDataSource.Factory {
        val upstreamFactory = DataSource.Factory {
            InputStreamDataSource {
                if (speakText.isEmpty()) {
                    resources.openRawResource(R.raw.silent_sound)
                } else if ((route?.engineType == SpeechRoute.ENGINE_SYSTEM || httpTts == null) && !fileName.isNullOrBlank()) {
                    val file = getSpeakFileAsMd5(fileName)
                    if (!hasSpeakFile(fileName)) {
                        runBlocking(lifecycleScope.coroutineContext[Job]!!) {
                            synthesizeSystemSpeakFile(fileName, speakText, route ?: defaultSystemRoute())
                        }
                    }
                    file.takeIf { it.exists() && it.length() > 0L }?.inputStream()
                        ?: resources.openRawResource(R.raw.silent_sound)
                } else {
                    kotlin.runCatching {
                        runBlocking(lifecycleScope.coroutineContext[Job]!!) {
                            val sourceHttpTts = httpTts ?: return@runBlocking resources.openRawResource(R.raw.silent_sound)
                            getSpeakStreamWithFallback(sourceHttpTts, speakText, route, fileName)
                        }
                    }.onFailure {
                        when (it) {
                            is InterruptedException,
                            is CancellationException -> Unit

                            else -> pauseReadAloud()
                        }
                    }.getOrThrow()
                } ?: resources.openRawResource(R.raw.silent_sound)
            }
        }
        val factory = CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setCacheWriteDataSinkFactory(cacheDataSinkFactory)
        return factory
    }

    private suspend fun getSpeakStreamWithFallback(
        httpTts: HttpTTS,
        speakText: String,
        route: SpeechRoute?,
        fileName: String?
    ): InputStream? {
        val primary = runCatching {
            getSpeakStream(httpTts, speakText, route)
        }
        primary.getOrNull()?.let { return it }
        if (!AppConfig.aiReadAloudRoleEnabled) {
            primary.exceptionOrNull()?.let { throw it }
            return null
        }
        var lastError = primary.exceptionOrNull()
        fallbackRoutesFor(route).forEach { fallbackRoute ->
            currentCoroutineContext().ensureActive()
            val result = runCatching {
                if (fallbackRoute.engineType == SpeechRoute.ENGINE_SYSTEM) {
                    val targetFileName = fileName ?: return@runCatching null
                    if (synthesizeSystemSpeakFile(targetFileName, speakText, fallbackRoute)) {
                        getSpeakFileAsMd5(targetFileName).inputStream()
                    } else {
                        null
                    }
                } else {
                    val fallbackHttpTts = httpTtsForRoute(ReadAloud.httpTTS, fallbackRoute)
                        ?: return@runCatching null
                    getSpeakStream(fallbackHttpTts, speakText, fallbackRoute)
                }
            }
            result.getOrNull()?.let { stream ->
                SpeechVoiceGroupRepository.markInvalidRoute(route, reason = "合成失败")
                AppLog.putDebug("多角色 TTS 路由失败，已临时改用：${fallbackRoute.speakerName.ifBlank { fallbackRoute.engineType }}")
                return stream
            }
            lastError = result.exceptionOrNull() ?: lastError
        }
        lastError?.let { throw it }
        return null
    }

    private fun createDownloader(factory: CacheDataSource.Factory, fileName: String): Downloader {
        val uri = fileName.toUri()
        val request = DownloadRequest.Builder(fileName, uri).build()
        return DefaultDownloaderFactory(factory, okHttpClient.dispatcher.executorService)
            .createDownloader(request)
    }

    private fun mediaItemForRequest(request: SpeakAudioRequest, uri: Uri): MediaItem {
        return MediaItem.Builder()
            .setUri(uri)
            .setTag(request.index)
            .build()
    }

    private fun createMediaSource(factory: DataSource.Factory, request: SpeakAudioRequest): MediaSource {
        return DefaultMediaSourceFactory(this)
            .setDataSourceFactory(factory)
            .setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
            .createMediaSource(mediaItemForRequest(request, request.fileName.toUri()))
    }

    private suspend fun getSpeakStream(
        httpTts: HttpTTS,
        speakText: String,
        route: SpeechRoute? = null
    ): InputStream? {
        val suppressRouteError = suppressRouteTtsError(route)
        var downloadErrorNo = 0
        while (true) {
            try {
                val analyzeUrl = AnalyzeUrl(
                    httpTts.url,
                    dnsScope = DnsScope.MEDIA,
                    speakText = speakText,
                    speakSpeed = speechRate,
                    currentToneID = route?.toneID,
                    currentSpeakerName = route?.speakerName,
                    currentEmotionName = route?.emotionName,
                    currentEmotionTag = route?.emotionTag,
                    currentSpeechRouteJson = route?.toJson(),
                    source = httpTts,
                    readTimeout = 300 * 1000L,
                    allowWebSocket = true,
                    coroutineContext = currentCoroutineContext()
                )
                val checkJs = httpTts.loginCheckJs
                val response = kotlin.runCatching {
                    analyzeUrl.getResponseAwait().let {
                        currentCoroutineContext().ensureActive()
                        if (!checkJs.isNullOrBlank()) {
                            analyzeUrl.evalJS(checkJs, it) as Response
                        } else {
                            it
                        }
                    }
                }.getOrElse { throwable ->
                    currentCoroutineContext().ensureActive()
                    if (!checkJs.isNullOrBlank()) {
                        val errResponse = analyzeUrl.getErrResponse(throwable)
                        try {
                            (analyzeUrl.evalJS(checkJs, errResponse) as Response).also {
                                if (it.code == 500) {
                                    throw throwable
                                }
                            }
                        } catch (_: Throwable) {
                            throw throwable
                        }
                    } else {
                        throw throwable
                    }
                }
                response.headers["Content-Type"]?.let { contentType ->
                    val contentType = contentType.substringBefore(";")
                    val ct = httpTts.contentType
                    if (contentType == "application/json" || contentType.startsWith("text/")) {
                        throw NoStackTraceException(response.peekBody(8_192).string())
                    } else if (ct?.isNotBlank() == true) {
                        if (!contentType.matches(ct.toRegex())) {
                            throw NoStackTraceException(
                                "TTS服务器返回错误：" + response.peekBody(8_192).string()
                            )
                        }
                    }
                }
                currentCoroutineContext().ensureActive()
                response.body.byteStream().let { stream ->
                    return stream
                }
            } catch (e: Exception) {
                when (e) {
                    is CancellationException -> throw e
                    is ScriptException, is WrappedException -> {
                        if (suppressRouteError) {
                            AppLog.putDebug("多角色 TTS 脚本失败，准备尝试备用发言人：${route?.speakerName.orEmpty()}", e)
                        } else {
                            AppLog.put("js错误\n${e.localizedMessage}", e, true)
                        }
                        e.printOnDebug()
                        throw e
                    }

                    is SocketTimeoutException, is ConnectException -> {
                        downloadErrorNo++
                        if (downloadErrorNo > 5) {
                            val msg = "tts超时或连接错误超过5次\n${e.localizedMessage}"
                            if (suppressRouteError) {
                                AppLog.putDebug("多角色 TTS 超时，准备尝试备用发言人：${route?.speakerName.orEmpty()}", e)
                            } else {
                                AppLog.put(msg, e, true)
                            }
                            throw e
                        }
                    }

                    else -> {
                        downloadErrorNo++
                        val msg = "tts下载错误\n${e.localizedMessage}"
                        if (suppressRouteError) {
                            AppLog.putDebug("多角色 $msg", e)
                        } else {
                            AppLog.put(msg, e)
                        }
                        e.printOnDebug()
                        if (downloadErrorNo > 5) {
                            val msg1 = "TTS服务器连续5次错误，已暂停阅读。"
                            if (suppressRouteError) {
                                AppLog.putDebug("多角色 TTS 连续失败，准备尝试备用发言人：${route?.speakerName.orEmpty()}", e)
                            } else {
                                AppLog.put(msg1, e, true)
                            }
                            throw e
                        } else {
                            if (!suppressRouteError) {
                                AppLog.put("TTS下载音频出错，使用无声音频代替。\n朗读文本：$speakText")
                            }
                            delay((downloadErrorNo * 800L).coerceAtMost(4000L))
                            continue
                        }
                    }
                }
            }
        }
        return null
    }

    private fun speechRouteForIndex(index: Int): SpeechRoute? {
        val defaultRoute = ReadAloud.speechRoute.takeIf { it.isConfigured }
        if (!AppConfig.aiReadAloudRoleEnabled) return defaultRoute
        val speechItem = speechItems.getOrNull(index)
        if (speechItem?.roleType == "character" || speechItem?.roleType == "thought") {
            return freshSpeechRouteForItem(speechItem) ?: defaultRoute
        }
        if (index in speechRoutes.indices) {
            return speechRoutes[index] ?: defaultRoute
        }
        val book = ReadBook.book ?: return null
        val chapter = textChapter ?: return null
        return AiReadAloudRoleService.routeForCue(
            bookUrl = book.characterBookKey(),
            chapterIndex = chapter.chapter.index,
            cueIndex = index,
            cueText = contentList.getOrNull(index)
        ) ?: defaultRoute
    }

    private fun freshSpeechRouteForItem(item: ReadAloudSpeechPlanItem?): SpeechRoute? {
        val speechItem = item ?: return null
        if (speechItem.roleType != "character" && speechItem.roleType != "thought") return null
        val bookKey = ReadBook.book?.characterBookKey() ?: return null
        val route = AiReadAloudRoleService.routeForSegment(
            bookUrl = bookKey,
            segment = AiReadAloudRoleService.Segment(
                paragraphIndex = speechItem.sourceCueIndex,
                start = speechItem.sourceStart,
                end = speechItem.sourceEnd.coerceAtLeast(speechItem.sourceStart + 1),
                roleType = speechItem.roleType,
                characterName = speechItem.characterName,
                characterId = speechItem.characterId,
                emotionName = speechItem.emotionName,
                emotionTag = speechItem.route?.emotionTag.orEmpty(),
                confidence = 1.0
            )
        )
        return route ?: speechItem.route?.takeIf { it.isConfigured && speechItem.characterId <= 0L }
    }

    private fun httpTtsForRoute(defaultHttpTts: HttpTTS?, route: SpeechRoute?): HttpTTS? {
        if (route?.engineType == SpeechRoute.ENGINE_SYSTEM) return null
        val id = route?.engineValue?.toLongOrNull() ?: return defaultHttpTts
        return appDb.httpTTSDao.get(id) ?: defaultHttpTts
    }

    private fun defaultSystemRoute(): SpeechRoute {
        val route = ReadAloud.speechRoute
        if (route.engineType == SpeechRoute.ENGINE_SYSTEM && route.isConfigured) return route
        return SpeechRoute(
            engineType = SpeechRoute.ENGINE_SYSTEM,
            // 以前这里塞的是 ReadAloud.ttsEngine 的原始值，而它可能是整段路由 JSON。
            // 整段 JSON 当引擎包名交给 TextToSpeech 一定初始化失败，失败就悄悄退回系统默认引擎，
            // 用户看到的就是“选了别的引擎还是系统那个”。这里只取解析后的包名。
            engineValue = route.takeIf { it.engineType == SpeechRoute.ENGINE_SYSTEM }
                ?.engineValue
                .orEmpty(),
            speakerName = "系统默认",
            source = SpeechRoute.SOURCE_AUTO
        )
    }

    private fun fallbackRoutesFor(route: SpeechRoute?): List<SpeechRoute> {
        val httpTtsList = appDb.httpTTSDao.all
        val originalKey = route?.fallbackKey().orEmpty()
        val candidates = if (route?.isConfigured == true) {
            SpeechVoiceGroupRepository.assignableRoutes(httpTtsList)
                .ifEmpty { SpeechVoiceCatalogRepository.assignableRoutes(httpTtsList) }
        } else {
            emptyList()
        }
        return (candidates + defaultSystemRoute())
            .filter { it.isConfigured }
            .filterNot(SpeechVoiceGroupRepository::isBlockedRoute)
            .distinctBy { it.fallbackKey() }
            .filter { it.fallbackKey() != originalKey }
    }

    private fun SpeechRoute.fallbackKey(): String {
        return "$engineType|$engineValue|$toneID|$speakerName"
    }

    /** 系统语音引擎实例：整个服务只留一个，不再每合成一句就新建再销毁 */
    @Volatile
    private var systemTts: TextToSpeech? = null
    @Volatile
    private var systemTtsEngineKey: String? = null
    @Volatile
    private var systemTtsReady = false

    /** 同一个引擎实例不能同时合成两句，否则互相打断，表现就是“读一个字就断” */
    private val systemTtsMutex = Mutex()

    // 引擎的“停”与“释放”统一走父类的 releaseTtsOffThread / interruptTtsOffThread：
    // 那些调用会卡在引擎的 binder 上，只能发后台，见 BaseReadAloudService 里的注释。

    private suspend fun ensureSystemTts(engine: String?): TextToSpeech? {
        val key = engine.orEmpty()
        val existing = systemTts
        if (existing != null && systemTtsReady && systemTtsEngineKey == key) {
            return existing
        }
        // 换引擎才释放旧实例：频繁创建销毁会把引擎自身的服务进程拖垮，
        // 拖垮之后连屏幕阅读器和别的朗读一起没声音。
        // 旧实例的 stop()/shutdown() 只发后台，这里不占主线程、也不等它。
        val previousTts = systemTts
        systemTts = null
        systemTtsReady = false
        systemTtsEngineKey = key
        releaseTtsOffThread(previousTts)
        val initResult = CompletableDeferred<Int>()
        val created = withContext(Main) {
            if (engine.isNullOrBlank()) {
                TextToSpeech(this@HttpReadAloudService) { initResult.complete(it) }
            } else {
                TextToSpeech(this@HttpReadAloudService, { st -> initResult.complete(st) }, engine)
            }
        }
        val status = runCatching { withTimeout(20_000L) { initResult.await() } }.getOrNull()
        if (status != TextToSpeech.SUCCESS) {
            // 初始化没成功的实例同样不在主线程碰，它更可能卡在同一个 binder 上
            releaseTtsOffThread(created)
            ReadAloudToneDiagnostics.record("合成失败：语音库初始化不起来")
            return null
        }
        systemTts = created
        systemTtsReady = true
        return created
    }

    private suspend fun synthesizeSystemSpeakFile(
        fileName: String,
        speakText: String,
        route: SpeechRoute
    ): Boolean {
        val file = getSpeakFileAsMd5(fileName)
        if (file.exists() && file.length() > 0L) {
            if (ReadAloudWavTone.isUsable(file)) {
                // 重复的句子直接复用（文件保持原声，听感由播放端统一补）
                ReadAloudToneDiagnostics.record("缓存复用：${AppConfig.readAloudTonePreset} 这句没有重新合成")
                return true
            }
            // 上一轮落下的半截文件，删掉重来，不要拿去播
            file.delete()
            ReadAloudToneDiagnostics.record("缓存作废：没有本档位的听感标记，重新合成")
        }
        val tts = ensureSystemTts(resolveSystemTtsEngine(route.engineValue))
        if (tts == null) {
            noteSystemSynthesisFailure()
            return false
        }
        // 先把这一句的请求记下来：以后卡住时，能分清是“根本没请求”还是“请求了没回来”。
        // 只有文件名和字数，不带正文。
        AppLog.putDebug("系统合成请求 cue=$fileName 字数=${speakText.length}")
        // 屏幕阅读器与我们共用同一个语音引擎服务，它一开口就会把写文件的任务踢掉。
        // 这不是引擎坏了，重试一两次通常就过；连着几次真失败才计入降级。
        var attempt = 0
        while (attempt < SYNTH_RETRY_TIMES) {
            attempt++
            if (systemTtsMutex.withLock { synthesizeOnce(tts, file, speakText, fileName) }) {
                systemSynthesisFailures = 0
                return true
            }
            file.delete()
            if (attempt < SYNTH_RETRY_TIMES) {
                ReadAloudToneDiagnostics.record("合成被中断，第" + attempt + "次重试")
                delay(400L)
            }
        }
        noteSystemSynthesisFailure()
        return false
    }

    private val synthSequence = AtomicInteger(0)

    /**
     * 合成一句到文件。
     *
     * 关键在“怎么算合成完了”。以前只看引擎的 onDone 回调：请求发出去、引擎其实已经把文件
     * 写完了，回调却丢了，代码就只能在 await 上干等，最长挂到 120 秒；现场靠外层看门狗
     * 二十秒强行掐掉重来，用户听到的就是“念着念着停二十秒”，而且越听越密。
     *
     * 现在改成双通道，谁先到算谁：
     *   1 引擎回调 onDone，utteranceId 必须对得上——迟到的旧回调不许冒充这一句的完成；
     *   2 文件本身写完——先写 `.part`，长度稳定、容器声明长度也对得上，才算完整，写完再改名。
     * 文件是客观事实，回调只是通知。通知可以丢，事实不会。
     */
    private suspend fun synthesizeOnce(
        tts: TextToSpeech,
        file: File,
        speakText: String,
        fileName: String
    ): Boolean {
        val part = partFileOf(file)
        runCatching { if (part.exists()) part.delete() }
        val startedAt = SystemClock.elapsedRealtime()
        var callbackArrived = false
        var callbackMs = -1L
        var callbackResult = false
        var errorText = ""
        var fileReadyAt = -1L
        val finished = CompletableDeferred<Boolean>()
        try {
            if (!AppConfig.ttsFlowSys) {
                tts.setSpeechRate((AppConfig.ttsSpeechRate + 5) / 10f)
            }
            // utteranceId 每句唯一。复用一个引擎实例时，上一句迟到的回调会带着旧 id 回来，
            // 以前不校验 id，等于让上一次的完成冒充这一次，播出去就是半截音频。
            val utteranceId = "mixed_tts_${fileName}_${synthSequence.incrementAndGet()}"
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit

                override fun onDone(completedId: String?) {
                    if (completedId != utteranceId) return
                    callbackArrived = true
                    callbackMs = SystemClock.elapsedRealtime() - startedAt
                    callbackResult = true
                    finished.complete(true)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(failedId: String?) {
                    if (failedId != utteranceId) return
                    callbackArrived = true
                    callbackMs = SystemClock.elapsedRealtime() - startedAt
                    errorText = "onError"
                    finished.complete(false)
                }

                override fun onError(failedId: String?, errorCode: Int) {
                    if (failedId != utteranceId) return
                    callbackArrived = true
                    callbackMs = SystemClock.elapsedRealtime() - startedAt
                    errorText = "onError($errorCode)"
                    finished.complete(false)
                }
            })
            val params = Bundle()
            if (tts.synthesizeToFile(speakText, params, part, utteranceId) == TextToSpeech.ERROR) {
                ReadAloudToneDiagnostics.record("合成失败：语音库拒绝写入文件")
                AppLog.putDebug("系统合成失败 cue=$fileName 原因=引擎拒绝写入")
                runCatching { part.delete() }
                return false
            }

            // 两路同时等：回调来了就走，文件写完了也走，谁先到算谁
            var lastLen = -1L
            var stable = 0
            var stagnantMs = 0L
            var stagnantGiveUp = false
            while (!finished.isCompleted) {
                if (SystemClock.elapsedRealtime() - startedAt >= SYNTH_ONCE_TIMEOUT_MS) break
                val len = part.length()
                if (len > 0L && len == lastLen) {
                    stable++
                    stagnantMs += SYNTH_FILE_POLL_MS
                } else {
                    stable = 0
                    stagnantMs = 0L
                }
                lastLen = len
                // 建了文件却一直不长：不是“还在写”，是引擎把这一句丢了。
                // 以前会在这儿耗满 45 秒，加上重试三次就是一分多钟的静默。
                if (stagnantMs >= SYNTH_STAGNANT_TIMEOUT_MS) {
                    stagnantGiveUp = true
                    break
                }
                if (stable >= 3 && audioFileLooksComplete(part)) {
                    fileReadyAt = SystemClock.elapsedRealtime() - startedAt
                    break
                }
                delay(SYNTH_FILE_POLL_MS)
            }

            val usable = ReadAloudWavTone.isUsable(part)
            val callbackCompleted = finished.isCompleted && finished.getCompleted()
            // 体积门槛对三条路都成立：回调说完成、文件稳定、容器自洽，
            // 只要文件本身小得不像音频，就不许拿去播。44 字节的空壳就是从这里混进去的。
            val bigEnough = part.length() >= MIN_AUDIO_BYTES
            val ok = bigEnough && (usable || callbackCompleted || fileReadyAt >= 0L)
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            if (!ok) {
                val reason = when {
                    errorText.isNotEmpty() -> errorText
                    stagnantGiveUp -> "文件建了但3秒没有增长（引擎丢了这一句）"
                    finished.isCompleted -> "回调说完成但没写出可用文件"
                    part.length() < MIN_AUDIO_BYTES -> "文件只有${part.length()}字节，不可能是音频"
                    else -> "超时无回调、文件也没写完"
                }
                AppLog.putDebug(
                    "系统合成失败 cue=$fileName 原因=$reason 耗时=${elapsed}ms " +
                        "回调=${if (callbackArrived) callbackMs else "未到"} " +
                        "文件=${part.length()}字节"
                )
                ReadAloudToneDiagnostics.record("合成失败：$reason")
                runCatching { part.delete() }
                return false
            }
            ReadAloudToneDiagnostics.record("合成成功：" + part.length() / 1024 + "KB")
            // 文件层不再动 PCM：听感只在播放端做，整次朗读一条路径、一个档位。
            AppLog.putDebug(
                "系统合成完成 cue=$fileName 耗时=${elapsed}ms " +
                    "来源=${if (callbackCompleted) "回调" else "文件"} " +
                    "回调=${if (callbackArrived) callbackMs else "未到"} " +
                    "大小=${part.length()}字节"
            )
            if (!commitSpeakPart(file, part)) {
                AppLog.putDebug("系统合成落盘失败 cue=$fileName")
                runCatching { part.delete() }
                return false
            }
            return true
        } catch (e: CancellationException) {
            // 被外层取消（换章、按停）：让引擎把这一句也停下来，别留一个还在写盘的任务。
            // 但 stop() 会卡在引擎 binder 上，这里只发后台，合成线程不等它。
            interruptTtsOffThread(tts)
            runCatching { part.delete() }
            throw e
        }
    }

    /**
     * 合成中间名：写完才改名成正式缓存，播放侧永远只看得到完整文件。
     *
     * 中间名仍然是 .mp3 结尾（`xxx.part.mp3`）：有的语音引擎是看扩展名决定输出格式的，
     * 把结尾换成 .part 会让它改输出 mp3，后面按 wav 解析就全乱。
     */
    private fun partFileOf(target: File): File {
        val name = target.name
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        val partName = if (ext.isEmpty()) "$base.part" else "$base.part.$ext"
        return File(target.parentFile, partName)
    }

    /**
     * 判断合成出来的文件是不是“写完了”。
     *
     * RIFF 容器看头部声明的数据长度对不对得上实际字节，这正是“最后一帧落盘”的时刻；
     * 不是 RIFF（个别引擎直接给 mp3）就只能靠调用方保证的长度稳定来认。
     */
    private fun audioFileLooksComplete(file: File): Boolean {
        val len = file.length()
        // 体积先过门槛：几十字节的东西不可能是音频，无论它是什么容器
        if (len < MIN_AUDIO_BYTES) return false
        if (ReadAloudWavTone.isUsable(file)) return true
        // 声明自己是 RIFF、但数据没写全：继续等
        return !isRiffContainer(file)
    }

    private fun isRiffContainer(file: File): Boolean {
        return runCatching {
            if (file.length() < 4L) return@runCatching false
            val head = ByteArray(4)
            java.io.RandomAccessFile(file, "r").use { it.readFully(head) }
            String(head, Charsets.US_ASCII) == "RIFF"
        }.getOrDefault(false)
    }

    /** 把写完的中间名转成正式缓存；改名失败就复制，绝不留半截在正式名下 */
    private fun commitSpeakPart(target: File, part: File): Boolean {
        if (part.length() <= 0L) {
            runCatching { part.delete() }
            return false
        }
        target.parentFile?.mkdirs()
        runCatching { if (target.exists()) target.delete() }
        val committed = part.renameTo(target) ||
            runCatching {
                part.copyTo(target, overwrite = true)
                true
            }.getOrDefault(false)
        runCatching { part.delete() }
        return committed && target.length() > 0L
    }

    private fun resolveSystemTtsEngine(engineValue: String): String? {
        val value = engineValue.trim()
        if (value.isBlank()) return null
        // 整段路由 JSON 绝不能当引擎包名硬传：TextToSpeech 会初始化失败，
        // 失败之后又悄悄退回系统默认引擎，于是选择等于没选。
        if (value.startsWith("{")) {
            return runCatching {
                val obj = JSONObject(value)
                obj.optString("engineValue")
                    .ifBlank { obj.optString("value") }
                    .takeIf { it.isNotBlank() }
            }.getOrNull()
        }
        return value
    }

    private fun md5SpeakFileName(
        content: String,
        textChapter: TextChapter? = this.textChapter,
        route: SpeechRoute? = null
    ): String {
        val routeKey = route?.takeIf { it.isConfigured }?.toJson().orEmpty()
        val engineKey = ReadAloud.httpTTS?.url ?: ReadAloud.ttsEngine.orEmpty()
        return MD5Utils.md5Encode16(textChapter.readAloudTitle()) + "_" +
                MD5Utils.md5Encode16("$engineKey-|-$routeKey-|-$speechRate-|-$content")
    }

    private fun TextChapter?.readAloudTitle(): String {
        return this?.chapter?.title?.takeIf { it.isNotBlank() }.orEmpty()
    }

    private fun createSilentSound(fileName: String) {
        val file = createSpeakFile(fileName)
        file.writeBytes(resources.openRawResource(R.raw.silent_sound).readBytes())
    }

    private fun hasSpeakFile(name: String): Boolean {
        return FileUtils.exist("${ttsFolderPath()}$name.mp3")
    }

    private fun getSpeakFileAsMd5(name: String): File {
        return File("${ttsFolderPath()}$name.mp3")
    }

    private var systemSynthesisFailures = 0

    /**
     * 系统语音引擎不支持合成到文件时，原来会用静音段顶上，表现就是“朗读没声音”。
     * 连续失败就自动关掉增强、切回直接播报，至少保证有声。
     */
    private fun noteSystemSynthesisFailure() {
        systemSynthesisFailures++
        ReadAloudToneDiagnostics.record("合成失败：语音库没有产出音频，已用静音占位")
        // 连续失败只做本次降级，不改用户的增强开关。
        // 改了开关就等于永久放弃听感处理，用户看到的是“对某些语音库就是没效果”。
        if (systemSynthesisFailures >= 3) {
            systemSynthesisFailures = 0
            ReadAloudToneDiagnostics.record("连续三次合成失败，本次改回直接播报，开关保持开启")
            AppLog.put("系统语音合成连续失败，本次降级为直接播报，增强开关未关闭")
            ReadAloud.upReadAloudClass()
            ReadAloud.stop(this)
        }
    }

    private fun createSpeakFile(name: String): File {
        return FileUtils.createFileIfNotExist("${ttsFolderPath()}$name.mp3")
    }

    private fun createSpeakFile(name: String, inputStream: InputStream) {
        FileUtils.createFileIfNotExist("${ttsFolderPath()}$name.mp3").outputStream().use { out ->
            inputStream.use {
                it.copyTo(out)
            }
        }
    }

    /**
     * 移除缓存文件
     */
    private fun removeCacheFile() {
        val titleMd5 = MD5Utils.md5Encode16(textChapter.readAloudTitle())
        FileUtils.listDirsAndFiles(ttsFolderPath())?.forEach {
            val isSilentSound = it.length() == 2160L
            if ((!it.name.startsWith(titleMd5)
                        && System.currentTimeMillis() - it.lastModified() > 600000)
                || isSilentSound
            ) {
                FileUtils.delete(it.absolutePath)
            }
        }
    }


    override fun pauseReadAloud(abandonFocus: Boolean) {
        super.pauseReadAloud(abandonFocus)
        kotlin.runCatching {
            playIndexJob?.cancel()
            exoPlayer.pause()
        }
    }

    override fun resumeReadAloud() {
        if (resumeBlockedReadAloudIfNeeded()) return
        super.resumeReadAloud()
        kotlin.runCatching {
            // 只要播放列表是空的，play() 在列表上无事可做——以前就是这样：
            // 上一次报错把列表清空了，点“继续朗读”只有按钮亮，没有声音。
            if (pageChanged || exoPlayer.mediaItemCount == 0) {
                play()
            } else {
                // 上次报错时播放器可能被 stop() 过，状态是 IDLE：直接 play() 不会自己 prepare
                if (exoPlayer.playbackState == Player.STATE_IDLE) {
                    exoPlayer.prepare()
                }
                exoPlayer.play()
                postExoPlaybackPhase()
                upPlayPos()
            }
        }
    }

    /** 清空并按当前进度重建播放列表（跳过坏段、恢复无声时都用这条）。 */
    private fun rebuildPlayback() {
        playIndexJob?.cancel()
        downloadTask?.cancel()
        exoPlayer.stop()
        if (AppConfig.streamReadAloudAudio) {
            downloadAndPlayAudiosStream()
        } else {
            downloadAndPlayAudios()
        }
        markHttpAudioProgress()
    }

    private fun upPlayPos() {
        playIndexJob?.cancel()
        val textChapter = textChapter ?: return
        val cueIndex = syncToMediaItemCue()
        val cueText = contentList.getOrNull(cueIndex) ?: return
        val cueStartOffset = paragraphStartPos
            .takeIf { cueIndex == nowSpeak }
            ?.coerceIn(0, cueText.length)
            ?: 0
        playIndexJob = lifecycleScope.launch {
            upTtsProgress(readAloudNumber + cueStartOffset + 1)
            if (exoPlayer.duration <= 0) {
                return@launch
            }
            if (cueIndex != nowSpeak || contentList.getOrNull(cueIndex) != cueText) {
                return@launch
            }
            val speakTextLength = cueText.length - cueStartOffset
            if (speakTextLength <= 0) {
                return@launch
            }
            while (true) {
                if (cueIndex != nowSpeak || contentList.getOrNull(cueIndex) != cueText) {
                    return@launch
                }
                val duration = exoPlayer.duration
                if (duration <= 0L) return@launch
                val position = (speakTextLength * exoPlayer.currentPosition / duration)
                    .coerceIn(0L, speakTextLength.toLong())
                while (pageIndex + 1 < textChapter.pageSize &&
                    readAloudNumber + cueStartOffset + position >
                    textChapter.getReadLength(pageIndex + 1)
                ) {
                    pageIndex++
                    ReadBook.moveToNextPage(fromReadAloud = true)
                    upTtsProgress(readAloudNumber + cueStartOffset + position.toInt())
                }
                if (position >= speakTextLength) break
                delay(100L)
            }
        }
    }

    /**
     * 更新朗读速度
     */
    override fun upSpeechRate(reset: Boolean) {
        downloadTask?.cancel()
        exoPlayer.stop()
        speechRate = AppConfig.speechRatePlay + 5
        if (AppConfig.streamReadAloudAudio) {
            downloadAndPlayAudiosStream()
        } else {
            downloadAndPlayAudios()
        }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        super.onPlaybackStateChanged(playbackState)
        when (playbackState) {
            Player.STATE_IDLE -> {
                // 空闲
                postExoPlaybackPhase()
            }

            Player.STATE_BUFFERING -> {
                postExoPlaybackPhase("音频加载中")
            }

            Player.STATE_READY -> {
                // 准备好
                if (pause) return
                exoPlayer.play()
                postExoPlaybackPhase()
                upPlayPos()
            }

            Player.STATE_ENDED -> {
                // 结束
                playErrorNo = 0
                updateNextPos()
                exoPlayer.stop()
                exoPlayer.clearMediaItems()
            }
        }
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        when (reason) {
            Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED -> {
                if (!timeline.isEmpty && exoPlayer.playbackState == Player.STATE_IDLE) {
                    exoPlayer.prepare()
                }
                // 等的那一句合成回来了，接上接着播，不用等用户再点一次
                startPendingCue()
            }

            else -> {}
        }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) return
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
            playErrorNo = 0
            markHttpAudioProgress()
            httpAudioRecoveries = 0
        }
        if (mediaItemCueIndex(mediaItem) != null) {
            syncToMediaItemCue(mediaItem)
        } else {
            updateNextPos()
        }
        postExoPlaybackPhase()
        upPlayPos()
    }

    override fun onPlayerError(error: PlaybackException) {
        super.onPlayerError(error)
        AppLog.put("朗读错误\n${contentList.getOrNull(nowSpeak).orEmpty()}", error)
        deleteCurrentSpeakFile()
        playErrorNo++
        val errMsg = error.localizedMessage ?: "errorCode=${error.errorCode}"
        dumpReadAloudError(errMsg, error)
        if (playErrorNo >= 5) {
            // 连续五次都放不出来，说明这一段本身坏了（合成失败、文件不存在、格式不对）。
            // 以前这里直接 pauseReadAloud()，退出前还把播放列表清空了，
            // 用户点“继续朗读”只会去 play() 一个空列表——按钮亮着但永远没声。
            // 现在改成跳过这一段往下走，并把计数清零，不再一坏就整本停住。
            AppLog.put("朗读连续5次错误, 跳过本段($errMsg)", error)
            dumpReadAloudError("连续5次错误，跳过本段", error)
            playErrorNo = 0
            if (nowSpeak + 1 in contentList.indices) {
                toastOnUi("这一段放不出来，已跳过")
                nowSpeak++
                syncReadAloudPositionToCue()
                postReadAloudPlaybackPhase(
                    ReadAloudPlaybackState.PHASE_BUFFERING,
                    message = "跳过无法播放的段落"
                )
                rebuildPlayback()
            } else {
                toastOnUi("本章最后一段放不出来，继续下一章")
                updateNextPos()
            }
        } else {
            postReadAloudPlaybackPhase(ReadAloudPlaybackState.PHASE_BUFFERING, message = "重试当前音频")
            retryCurrentCue()
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        super.onIsPlayingChanged(isPlaying)
        postExoPlaybackPhase()
        if (isPlaying) {
            markHttpAudioProgress()
            httpAudioRecoveries = 0
            upPlayPos()
        }
        // 被读屏、来电这类外部声音顶停时，隔一会儿自己接回去。
        // 用户主动暂停（pause 为真）不在这里管。
        resumeCheckHandler.removeCallbacks(resumeCheckRunnable)
        if (!isPlaying && !pause) {
            resumeCheckHandler.postDelayed(resumeCheckRunnable, 1500L)
        }
    }

    private fun retryCurrentCue() {
        playIndexJob?.cancel()
        downloadTask?.cancel()
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        // 刚重启过，别让看门狗拿着上一次的时间差立刻再判一次
        markHttpAudioProgress()
        lifecycleScope.launch {
            delay((playErrorNo * 700L).coerceAtMost(3500L))
            if (pause || nowSpeak !in contentList.indices) return@launch
            syncReadAloudPositionToCue()
            upTtsProgress(readAloudNumber + 1)
            if (AppConfig.streamReadAloudAudio) {
                downloadAndPlayAudiosStream()
            } else {
                downloadAndPlayAudios()
            }
        }
    }

    private fun postExoPlaybackPhase(message: String = "") {
        val actualPlaying = exoPlayer.isPlaying
        val buffering = exoPlayer.playbackState == Player.STATE_BUFFERING ||
                (!pause && exoPlayer.playbackState == Player.STATE_READY && !actualPlaying)
        val phase = when {
            actualPlaying -> ReadAloudPlaybackState.PHASE_PLAYING
            pause -> ReadAloudPlaybackState.PHASE_PAUSED
            buffering -> ReadAloudPlaybackState.PHASE_BUFFERING
            exoPlayer.playbackState == Player.STATE_ENDED -> ReadAloudPlaybackState.PHASE_STOPPED
            else -> ReadAloudPlaybackState.PHASE_PREPARING
        }
        postReadAloudPlaybackPhase(
            phase = phase,
            cueIndex = syncToMediaItemCue(),
            message = message,
            playing = actualPlaying,
            buffering = buffering
        )
    }

    private fun deleteCurrentSpeakFile() {
        if (AppConfig.streamReadAloudAudio) {
            return
        }
        // 以前这里是 localConfiguration!! 再 uri.path!!：
        // 当前项是流式/静默项时 localConfiguration 为空，直接抛 NPE，
        // 而它是在 onPlayerError 里被调的，一抛就把后面的重试逻辑整段掐掉。
        val filePath = exoPlayer.currentMediaItem
            ?.localConfiguration
            ?.uri
            ?.path
            ?: return
        runCatching { File(filePath).delete() }
            .onFailure { AppLog.putDebug("删坏音频失败: ${it.localizedMessage}") }
    }

    /**
     * 把朗读错误落到单独的文件里。
     * 只播报不落盘的错误，用户那边一点痕迹都留不下（全盲，界面又不显示），
     * 之后取日志也带不上。这里同步追加，写完就 flush，不受日志开关与进程崩溃影响。
     */
    private fun dumpReadAloudError(message: String, throwable: Throwable? = null) {
        runCatching {
            val dir = File(cacheDir, "logs")
            if (!dir.exists()) dir.mkdirs()
            val stamp = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
            File(dir, "readaloud-error.txt").appendText(
                "$stamp cue=$nowSpeak/${contentList.size} $message\n" +
                        (throwable?.stackTraceToString()?.take(4000) ?: "") + "\n"
            )
        }
    }

    override fun aloudServicePendingIntent(actionStr: String): PendingIntent? {
        return servicePendingIntent<HttpReadAloudService>(actionStr)
    }

    class CustomLoadErrorHandlingPolicy : DefaultLoadErrorHandlingPolicy(0) {
        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            return C.TIME_UNSET
        }
    }

}
