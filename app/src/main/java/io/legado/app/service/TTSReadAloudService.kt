package io.legado.app.service

import android.app.PendingIntent
import android.os.Bundle
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.lifecycle.lifecycleScope
import io.legado.app.R
import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.MediaHelp
import io.legado.app.help.config.AppConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.readaloud.ReadAloudPlaybackState
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadBook
import io.legado.app.utils.LogUtils
import io.legado.app.utils.servicePendingIntent
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/**
 * 本地朗读
 */
class TTSReadAloudService : BaseReadAloudService(), TextToSpeech.OnInitListener {

    private data class UtteranceRef(
        val sessionId: Long,
        val generation: Long,
        val cueIndex: Int
    ) {
        val queueToken: TtsQueueToken
            get() = TtsQueueToken(sessionId, generation)
    }

    private data class QueueContext(
        val ref: UtteranceRef,
        val content: List<String>,
        val startCueIndex: Int,
        val startOffset: Int
    )

    private data class QueueFillResult(
        val addedCount: Int,
        val flushFailed: Boolean = false,
        val exhaustedAndEmpty: Boolean = false
    )

    private data class SpeakAttempt(
        val reservation: TtsQueueReservation,
        val text: String,
        val result: Int,
        val error: Throwable?
    )

    private var textToSpeech: TextToSpeech? = null
    private var ttsInitFinish = false
    private var pendingPlayOnInit = false
    private val ttsUtteranceListener = TTSUtteranceListener()
    private var speakJob: Coroutine<*>? = null
    private val utteranceGeneration = AtomicLong(0L)
    private val queueStateLock = Any()
    private val queueWindow = TtsQueueWindow(TTS_QUEUE_WINDOW_SIZE)
    private var queueContext: QueueContext? = null
    private val TAG = "TTSReadAloudService"

    // ---- 引擎沉默看门狗 ----
    // 引擎的 onStart/onDone 只是进度信令，不是事实。有些引擎在两次 speak 之间自己放弃
    // 焦点、进程被省电策略冻结，回调就迟到甚至不来；队列没人补填，朗读停在原地，
    // 播放条却还画着"进行中"。这里不看某个 utterance 的回调是否准时，
    // 只看"整体有没有进展"：预计该念完的时间到了还没有任何回调，就自己接管。
    @Volatile
    private var lastTtsCallbackAt = SystemClock.elapsedRealtime()

    @Volatile
    private var silenceRecoveries = 0

    private var silenceWatchdogJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        kotlin.runCatching {
            initTts()
        }.onFailure {
            AppLog.put("${getString(R.string.tts_init_failed)}\n$it", it, true)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        clearTTS()
    }

    @Synchronized
    private fun initTts() {
        ttsInitFinish = false
        val engine = resolveSystemTtsEngine(ReadAloud.speechRoute.engineValue)
        LogUtils.d(TAG, "initTts engine:$engine")
        textToSpeech = if (engine.isNullOrBlank()) {
            TextToSpeech(this, this)
        } else {
            TextToSpeech(this, this, engine)
        }
        upSpeechRate()
    }

    private fun resolveSystemTtsEngine(engineValue: String): String? {
        val value = engineValue.trim()
        if (value.isBlank()) return null
        // 指针是整段 JSON（列表里每个系统引擎都包成 {"title":..,"value":..}）时只取其中的值。
        // 以前取不到就把整段 JSON 当引擎包名兜底，TextToSpeech 必然初始化失败，
        // 失败之后悄悄退回系统默认引擎——用户看到的正是“选了别的引擎还是系统那个”。
        if (value.startsWith("{")) {
            return runCatching {
                val obj = JSONObject(value)
                obj.optString("value")
                    .ifBlank { obj.optString("engineValue") }
                    .takeIf { it.isNotBlank() }
            }.getOrNull()
        }
        return value
    }

    @Synchronized
    fun clearTTS() {
        speakJob?.cancel()
        speakJob = null
        pendingPlayOnInit = false
        val tts = synchronized(queueStateLock) {
            utteranceGeneration.incrementAndGet()
            queueWindow.clear()
            queueContext = null
            textToSpeech.also { textToSpeech = null }
        }
        tts?.runCatching {
            stop()
            shutdown()
        }
        ttsInitFinish = false
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            textToSpeech?.let {
                it.setOnUtteranceProgressListener(ttsUtteranceListener)
                ttsInitFinish = true
                if (pendingPlayOnInit) {
                    play()
                }
            }
        } else {
            toastOnUi(R.string.tts_init_failed)
        }
    }

    @Synchronized
    override fun play() {
        if (!ttsInitFinish) {
            pendingPlayOnInit = true
            return
        }
        pendingPlayOnInit = false
        if (!requestFocus()) return
        if (contentList.isEmpty()) {
            AppLog.putDebug("朗读列表为空")
            pauseReadAloud(abandonFocus = false)
            postReadAloudPlaybackPhase(
                ReadAloudPlaybackState.PHASE_PAUSED,
                message = "朗读内容为空",
                playing = false
            )
            return
        }
        super.play()
        MediaHelp.playSilentSound(this@TTSReadAloudService)
        speakJob?.cancel()
        val sessionId = currentReadAloudSessionId
        val queueRef = synchronized(queueStateLock) {
            val generation = utteranceGeneration.incrementAndGet()
            UtteranceRef(sessionId, generation, nowSpeak).also { ref ->
                queueContext = QueueContext(
                    ref = ref,
                    content = contentList,
                    startCueIndex = nowSpeak,
                    startOffset = paragraphStartPos
                )
                queueWindow.reset(ref.queueToken, nowSpeak)
            }
        }
        speakJob = execute {
            LogUtils.d(TAG, "朗读列表大小 ${contentList.size}")
            LogUtils.d(TAG, "朗读页数 ${textChapter?.pageSize}")
            ensureActive()
            val fillResult = fillTtsQueue(queueRef)
            when {
                fillResult.flushFailed -> recoverFromFlushFailure(queueRef)
                fillResult.exhaustedAndEmpty -> moveToNextChapterAfterEmptyQueue(queueRef)
                else -> LogUtils.d(
                    TAG,
                    "TTS queue primed ${fillResult.addedCount}/$TTS_QUEUE_WINDOW_SIZE"
                )
            }
        }.onError {
            AppLog.put("tts朗读出错\n${it.localizedMessage}", it, true)
        }
        startSilenceWatchdog(sessionId)
    }

    private fun fillTtsQueue(ref: UtteranceRef): QueueFillResult {
        var addedCount = 0
        while (true) {
            val attempt = synchronized(queueStateLock) {
                val context = activeQueueContextLocked(ref)
                    ?: return QueueFillResult(addedCount)
                val reservation = queueWindow.reserve(
                    token = ref.queueToken,
                    cueCount = context.content.size
                ) { cueIndex ->
                    context.speakText(cueIndex) != null
                } ?: return QueueFillResult(
                    addedCount = addedCount,
                    exhaustedAndEmpty = queueWindow.exhausted && queueWindow.queuedCount == 0
                )
                val text = checkNotNull(context.speakText(reservation.cueIndex))
                val tts = textToSpeech
                val result: Result<Int> = if (tts == null) {
                    Result.failure(NoStackTraceException("tts is null"))
                } else {
                    runCatching {
                        tts.speak(
                            text,
                            if (reservation.flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD,
                            ttsParamsForCue(reservation.cueIndex),
                            utteranceId(ref.sessionId, ref.generation, reservation.cueIndex)
                        )
                    }
                }
                val resultCode = result.getOrDefault(TextToSpeech.ERROR)
                if (resultCode == TextToSpeech.ERROR) {
                    queueWindow.complete(ref.queueToken, reservation.cueIndex)
                }
                SpeakAttempt(
                    reservation = reservation,
                    text = text,
                    result = resultCode,
                    error = result.exceptionOrNull()
                )
            }
            if (attempt.result != TextToSpeech.ERROR) {
                addedCount++
                continue
            }
            attempt.error?.let {
                AppLog.put("tts出错\n${it.localizedMessage}", it, true)
            }
            if (attempt.reservation.flush) {
                return QueueFillResult(addedCount, flushFailed = true)
            }
            AppLog.put("tts朗读出错:${attempt.text}")
        }
    }

    private fun QueueContext.speakText(cueIndex: Int): String? {
        var text = content.getOrNull(cueIndex) ?: return null
        if (cueIndex == startCueIndex && startOffset > 0) {
            text = text.substring(startOffset.coerceIn(0, text.length))
        }
        return text.takeUnless { it.matches(AppPattern.notReadAloudRegex) }
    }

    private fun activeQueueContextLocked(ref: UtteranceRef): QueueContext? {
        val context = queueContext ?: return null
        return context.takeIf {
            it.ref.queueToken == ref.queueToken &&
                    queueWindow.isActive(ref.queueToken) &&
                    utteranceGeneration.get() == ref.generation &&
                    isCurrentReadAloudSession(ref.sessionId) &&
                    !pause
        }
    }

    private fun completeQueuedUtterance(ref: UtteranceRef): Boolean {
        return synchronized(queueStateLock) {
            activeQueueContextLocked(ref) != null &&
                    queueWindow.complete(ref.queueToken, ref.cueIndex)
        }
    }

    private fun finishUtteranceAndRefill(ref: UtteranceRef) {
        if (!completeQueuedUtterance(ref) || pause) return
        if (ref.cueIndex == nowSpeak && !moveToNextCue()) {
            nextChapter()
            return
        }
        val fillResult = fillTtsQueue(ref)
        if (fillResult.flushFailed) {
            recoverFromFlushFailure(ref)
        }
    }

    private fun recoverFromFlushFailure(ref: UtteranceRef) {
        val active = synchronized(queueStateLock) {
            activeQueueContextLocked(ref) != null
        }
        if (!active) return
        AppLog.put("tts出错 尝试重新初始化")
        clearTTS()
        initTts()
    }

    private fun markTtsCallback() {
        lastTtsCallbackAt = SystemClock.elapsedRealtime()
    }

    /**
     * 估算当前这段念完要多久。
     * 故意取保守上限：宁可判晚，也不要把还在念的一句抢掉。
     */
    private fun expectedCueDurationMs(cueIndex: Int): Long {
        val length = contentList.getOrNull(cueIndex)?.length ?: 0
        val speed = ((AppConfig.ttsSpeechRate + 5) / 10f).coerceIn(0.5f, 2.0f)
        val base = (length * 210L / speed).toLong()
        return (base * 1.4f + 900L).toLong().coerceIn(2600L, 30000L)
    }

    private fun startSilenceWatchdog(sessionId: Long) {
        silenceWatchdogJob?.cancel()
        silenceWatchdogJob = null
        if (!AppConfig.ttsSilenceRecovery) return
        markTtsCallback()
        silenceWatchdogJob = lifecycleScope.launch {
            while (true) {
                delay(900)
                if (!isCurrentReadAloudSession(sessionId) || pause) return@launch
                if (!AppConfig.ttsSilenceRecovery || !ttsInitFinish) continue
                val expected = expectedCueDurationMs(nowSpeak)
                val silent = SystemClock.elapsedRealtime() - lastTtsCallbackAt
                if (silent < expected) continue
                if (silenceRecoveries >= 3) {
                    AppLog.put("TTS 引擎连续沉默 ${silenceRecoveries} 次，停止自动接管")
                    return@launch
                }
                silenceRecoveries++
                AppLog.put(
                    "TTS 引擎沉默 ${silent}ms（预期 ${expected}ms），第 ${silenceRecoveries} 次接管，" +
                            "当前第 ${nowSpeak} 段"
                )
                markTtsCallback()
                // 播放条不能一直画"进行中"：既然判定它该出声了，就把状态推过去
                postReadAloudPlaybackPhase(
                    ReadAloudPlaybackState.PHASE_PLAYING,
                    cueIndex = nowSpeak
                )
                // 先试续填队列：窗口还在的话，不用把当前这段重念一遍
                val ref = synchronized(queueStateLock) {
                    queueContext?.ref?.takeIf { queueWindow.isActive(it.queueToken) }
                }
                val filled = if (ref != null) {
                    runCatching { fillTtsQueue(ref).addedCount }.getOrDefault(0)
                } else 0
                if (filled > 0) continue
                // 续不上只能重起：清掉引擎自己的队列，从当前段重新填
                runCatching { textToSpeech?.stop() }
                synchronized(queueStateLock) {
                    utteranceGeneration.incrementAndGet()
                    queueWindow.clear()
                    queueContext = null
                }
                play()
            }
        }
    }

    private fun moveToNextChapterAfterEmptyQueue(ref: UtteranceRef) {
        val active = synchronized(queueStateLock) {
            activeQueueContextLocked(ref) != null && queueWindow.queuedCount == 0
        }
        if (!active) return
        playStop()
        val stopGeneration = utteranceGeneration.get()
        lifecycleScope.launch {
            delay(1000)
            if (isCurrentReadAloudSession(ref.sessionId) &&
                utteranceGeneration.get() == stopGeneration &&
                !pause
            ) {
                nextChapter()
            }
        }
    }

    private fun ttsParamsForCue(cueIndex: Int): Bundle {
        return Bundle().apply {
            putFloat(
                TextToSpeech.Engine.KEY_PARAM_VOLUME,
                speakerLoudnessInfo(cueIndex).gain.coerceIn(0f, 1f)
            )
        }
    }

    private fun utteranceId(sessionId: Long, generation: Long, cueIndex: Int): String =
        "${AppConst.APP_TAG}|$sessionId|$generation|$cueIndex"

    @Synchronized
    override fun playStop() {
        silenceWatchdogJob?.cancel()
        silenceWatchdogJob = null
        speakJob?.cancel()
        speakJob = null
        pendingPlayOnInit = false
        val tts = synchronized(queueStateLock) {
            utteranceGeneration.incrementAndGet()
            queueWindow.clear()
            queueContext = null
            textToSpeech
        }
        tts?.runCatching {
            stop()
        }
    }

    /**
     * 更新朗读速度
     */
    override fun upSpeechRate(reset: Boolean) {
        if (AppConfig.ttsFlowSys) {
            if (reset) {
                clearTTS()
                initTts()
            }
        } else {
            val speechRate = (AppConfig.ttsSpeechRate + 5) / 10f
            textToSpeech?.setSpeechRate(speechRate)
        }
    }

    /**
     * 暂停朗读
     */
    override fun pauseReadAloud(abandonFocus: Boolean) {
        super.pauseReadAloud(abandonFocus)
        playStop()
    }

    /**
     * 恢复朗读
     */
    override fun resumeReadAloud() {
        if (resumeBlockedReadAloudIfNeeded()) return
        super.resumeReadAloud()
        play()
    }

    /**
     * 朗读监听
     */
    private inner class TTSUtteranceListener : UtteranceProgressListener() {

        private val TAG = "TTSUtteranceListener"

        private fun utteranceRef(utteranceId: String?): UtteranceRef? {
            val parts = utteranceId
                ?.removePrefix("${AppConst.APP_TAG}|")
                ?.split('|')
                ?: return null
            if (parts.size != 3) return null
            val ref = UtteranceRef(
                sessionId = parts[0].toLongOrNull() ?: return null,
                generation = parts[1].toLongOrNull() ?: return null,
                cueIndex = parts[2].toIntOrNull() ?: return null
            )
            return ref.takeIf {
                isCurrentReadAloudSession(it.sessionId) &&
                        utteranceGeneration.get() == it.generation &&
                        it.cueIndex in contentList.indices
            }
        }

        private fun looseCueIndex(utteranceId: String?): Int? =
            utteranceId
                ?.removePrefix("${AppConst.APP_TAG}|")
                ?.split('|')
                ?.getOrNull(2)
                ?.toIntOrNull()

        override fun onStart(s: String) {
            markTtsCallback()
            silenceRecoveries = 0
            val ref = utteranceRef(s)
            val cueIndex = ref?.cueIndex ?: looseCueIndex(s) ?: return
            if (pause) return
            // 旧队列的迟到回调：只认当前这一段，别去动已经前进的进度
            if (ref == null && cueIndex != nowSpeak) return
            if (cueIndex != nowSpeak) {
                syncToCueIndex(cueIndex)
            }
            val cueStartOffset = paragraphStartPos.takeIf { cueIndex == nowSpeak } ?: 0
            postReadAloudPlaybackPhase(
                ReadAloudPlaybackState.PHASE_PLAYING,
                cueIndex = cueIndex
            )
            LogUtils.d(TAG, "onStart nowSpeak:$nowSpeak pageIndex:$pageIndex utteranceId:$s")
            textChapter?.let {
                if (contentList.getOrNull(nowSpeak)?.matches(AppPattern.notReadAloudRegex) == true) {
                    nextParagraph()
                }
                if (pageIndex + 1 < it.pageSize
                    && readAloudNumber + cueStartOffset + 1 > it.getReadLength(pageIndex + 1)
                ) {
                    pageIndex++
                    // 用户已经自己翻走，就别再把页面拽回朗读页
                    if (ReadBook.durPageIndex == pageIndex - 1) {
                        ReadBook.moveToNextPage(fromReadAloud = true)
                    }
                }
                upTtsProgress(readAloudNumber + cueStartOffset + 1)
            }
        }

        override fun onDone(s: String) {
            markTtsCallback()
            silenceRecoveries = 0
            LogUtils.d(TAG, "onDone utteranceId:$s")
            val ref = utteranceRef(s)
            if (ref == null) {
                // 认不回来的旧队列回调，交给看门狗，不在这里静默吞掉
                LogUtils.d(TAG, "onDone 未匹配当前队列 utteranceId:$s")
                return
            }
            finishUtteranceAndRefill(ref)
        }

        override fun onStop(utteranceId: String?, interrupted: Boolean) {
            markTtsCallback()
            super.onStop(utteranceId, interrupted)
        }

        override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
            super.onRangeStart(utteranceId, start, end, frame)
            markTtsCallback()
            val cueIndex = utteranceRef(utteranceId)?.cueIndex ?: looseCueIndex(utteranceId) ?: return
            if (pause) return
            if (cueIndex != nowSpeak) {
                syncToCueIndex(cueIndex)
            }
            val cueStartOffset = paragraphStartPos.takeIf { cueIndex == nowSpeak } ?: 0
            val msg =
                "onRangeStart nowSpeak:$nowSpeak pageIndex:$pageIndex utteranceId:$utteranceId start:$start end:$end frame:$frame"
            LogUtils.d(TAG, msg)
            textChapter?.let {
                if (pageIndex + 1 < it.pageSize
                    && readAloudNumber + cueStartOffset + start > it.getReadLength(pageIndex + 1)
                ) {
                    pageIndex++
                    // 同上：用户翻到哪页就留在哪页，朗读不替他翻
                    if (ReadBook.durPageIndex == pageIndex - 1) {
                        ReadBook.moveToNextPage(fromReadAloud = true)
                    }
                    upTtsProgress(readAloudNumber + cueStartOffset + start)
                }
            }
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            markTtsCallback()
            val ref = utteranceRef(utteranceId)
            if (ref == null) {
                LogUtils.d(TAG, "onError 未匹配当前队列 errorCode:$errorCode")
                return
            }
            val cueIndex = ref.cueIndex
            postReadAloudPlaybackPhase(
                ReadAloudPlaybackState.PHASE_ERROR,
                cueIndex = cueIndex,
                message = "TTS错误 $errorCode"
            )
            LogUtils.d(
                TAG,
                "onError nowSpeak:$nowSpeak pageIndex:$pageIndex utteranceId:$utteranceId errorCode:$errorCode"
            )
            finishUtteranceAndRefill(ref)
        }

        private fun nextParagraph() {
            //跳过全标点段落
            if (!moveToNextCue()) {
                nextChapter()
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onError(s: String) {
            markTtsCallback()
            val ref = utteranceRef(s) ?: return
            val cueIndex = ref.cueIndex
            postReadAloudPlaybackPhase(
                ReadAloudPlaybackState.PHASE_ERROR,
                cueIndex = cueIndex,
                message = "TTS错误"
            )
            LogUtils.d(TAG, "onError nowSpeak:$nowSpeak pageIndex:$pageIndex s:$s")
            finishUtteranceAndRefill(ref)
        }

    }

    override fun aloudServicePendingIntent(actionStr: String): PendingIntent? {
        return servicePendingIntent<TTSReadAloudService>(actionStr)
    }

    private companion object {
        const val TTS_QUEUE_WINDOW_SIZE = 4
    }

}
