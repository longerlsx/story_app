package com.longerlsx.storyapp.feature.reader.tts

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.longerlsx.storyapp.LibraryInitializationState
import com.longerlsx.storyapp.StoryApplication
import com.longerlsx.storyapp.core.model.Chapter
import com.longerlsx.storyapp.core.model.ListeningProgress
import com.longerlsx.storyapp.core.model.ReaderTtsSettings
import com.longerlsx.storyapp.core.model.ReaderTtsTimerPreset
import com.longerlsx.storyapp.data.reader.TextBlockRule
import com.longerlsx.storyapp.data.reader.TextBlockRules
import com.longerlsx.storyapp.data.reader.TextProjection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.coroutines.coroutineContext

/** A session owns one chapter queue, at most one prepared chapter, and one audio engine. */
class ReaderTtsService : Service(), ReaderTtsEngine.Callback {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val storyApplication by lazy { applicationContext as StoryApplication }
    private val controller by lazy { storyApplication.readerTtsController }
    private val repository by lazy { storyApplication.bookRepository }
    private val settingsStore by lazy { storyApplication.readerSettingsStore }
    private val progressStore by lazy { storyApplication.listeningProgressStore }
    private val notificationFactory by lazy { ReaderTtsNotificationFactory(this) }
    private val audioManager by lazy { getSystemService(AudioManager::class.java) }
    private val wakeLock by lazy {
        getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "storyapp:listening")
            .apply { setReferenceCounted(false) }
    }
    private lateinit var mediaSession: MediaSession
    private val audioFocusManager by lazy {
        ReaderTtsAudioFocusManager(
            onPauseForFocusLoss = { pauseForAudioFocusLoss(it) },
            onResumeAfterFocusGain = {
                if (controller.playbackState == ReaderTtsSessionState.PAUSED_BY_AUDIO_FOCUS) {
                    if (!resumeRetainedAudioAfterFocus()) {
                        Log.i(TAG, "focusRestore retained=false")
                        runPlaybackOperation { resumePlayback(fromAudioFocus = true, token = it) }
                    }
                }
            },
            canAutoResume = { controller.playbackState.isSpeakingSession() && !controller.runtimeState.value.isVoicePreviewing },
        )
    }
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) pauseByUserAction()
        }
    }

    private var engine: ReaderTtsEngine? = null
    private var engineInitialization: Deferred<Result<List<ReaderTtsVoiceOption>>>? = null
    private var focusRequest: AudioFocusRequest? = null
    private var focusEpoch = 0L
    private var activeStartRequest: ReaderTtsStartRequest? = null
    private var activeQueue: List<ReaderTtsQueuedSegment> = emptyList()
    private var activeProjection: TextProjection? = null
    private var activeRules: List<TextBlockRule> = emptyList()
    private var ruleRevision = 0L
    private var ruleRefresh: Job? = null
    private var transitionStart: ReaderTextStartLocation? = null
    private var activeScannedThrough: ReaderTtsScannedPosition? = null
    private var activeQueueIndex = 0
    private var nextChapter: Deferred<ReaderTtsChapterQueueResult>? = null
    private var progressSession = 0L
    private var confirmedProgress: ListeningProgress? = null
    private var progressNeedsEnqueue = false
    private var activeUtteranceId: String? = null
    private var activeUtteranceStarted = false
    private var sessionHasStartedAudio = false
    private var focusPauseGate: CompletableDeferred<Unit>? = null
    private var pausedResumeLocation: ReaderTextStartLocation? = null
    private var activeChapters: List<Chapter> = emptyList()
    private var activeSettings = ReaderTtsSettings()
    private var remainingTimerMillis: Long? = null
    private var countdownStartedAtMillis: Long? = null
    private var countdownBaseRemainingMillis: Long? = null
    private var timerTickerJob: Job? = null
    private var preparationJob: Job? = null
    private var consumptionJob: Job? = null
    private var utteranceWatchdog: Job? = null
    private var utteranceTimeout: UtteranceTimeout? = null
    private var utteranceWatchdogStartedAt = 0L
    private var playbackToken = 0L
    private var utteranceSequence = 0L
    private var foreground = false
    private var destroyed = false

    override fun onCreate() {
        super.onCreate()
        mediaSession = MediaSession(this, "StoryAppListening").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() {
                    val state = this@ReaderTtsService.controller.runtimeState.value
                    if (state.isVoicePreviewing ||
                        (state.playbackState.isSpeakingSession() && activeStartRequest != null)) return
                    promoteToForeground()
                    runPlaybackOperation { resumePlayback(fromAudioFocus = false, token = it) }
                }
                override fun onPause() = pauseByUserAction()
                override fun onStop() {
                    this@ReaderTtsService.controller.markStoppedByUser()
                    stopPlaybackService()
                }
                override fun onCustomAction(action: String, extras: Bundle?) {
                    if (action == ReaderTtsIntentFactory.ACTION_STOP) onStop()
                    else super.onCustomAction(action, extras)
                }
            })
            isActive = true
        }
        ContextCompat.registerReceiver(
            this, noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        val rules = TextBlockRules.forContext(this).rules
        serviceScope.launch { rules.collect { applyTextRules(it.filter(TextBlockRule::enabled)) } }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            when (intent?.action) {
                ReaderTtsIntentFactory.ACTION_START, ReaderTtsIntentFactory.ACTION_RESTART -> {
                    // Foreground promotion must precede storage/model suspension, including cold resume.
                    promoteToForeground()
                    val request = ReaderTtsIntentFactory.extractStartRequest(intent)
                        ?: ReaderTtsIntentFactory.extractRestartRequest(intent)
                    requireNotNull(request) { "朗读请求缺少必要参数" }
                    val keepTimer = intent.action == ReaderTtsIntentFactory.ACTION_RESTART && activeStartRequest != null
                    runPlaybackOperation { startPlayback(request, it, keepTimer) }
                }
                ReaderTtsIntentFactory.ACTION_RESUME -> {
                    promoteToForeground()
                    if (!controller.runtimeState.value.isVoicePreviewing &&
                        (!controller.playbackState.isSpeakingSession() || activeStartRequest == null)) {
                        runPlaybackOperation { resumePlayback(fromAudioFocus = false, token = it) }
                    }
                }
                ReaderTtsIntentFactory.ACTION_PAUSE -> pauseByUserAction()
                ReaderTtsIntentFactory.ACTION_STOP -> {
                    controller.markStoppedByUser()
                    stopPlaybackService()
                }
                ReaderTtsIntentFactory.ACTION_UPDATE_SETTINGS -> {
                    requireNotNull(ReaderTtsIntentFactory.extractSettings(intent)).let(::applyRuntimeSettings)
                }
                ReaderTtsIntentFactory.ACTION_PREVIEW -> {
                    promoteToForeground()
                    val settings = requireNotNull(ReaderTtsIntentFactory.extractSettings(intent))
                    pauseByUserAction()
                    runPlaybackOperation { previewVoice(settings, it) }
                }
                else -> if (activeStartRequest == null) stopSelf()
            }
        } catch (failure: Exception) {
            failPlayback(failure.message ?: "无法处理朗读操作，请重试")
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        enqueueConfirmedProgress()
        destroyed = true
        invalidatePlayback()
        timerTickerJob?.cancel()
        serviceScope.cancel()
        engine?.shutdown()
        engine = null
        releaseWakeLock()
        audioFocusManager.clearAutoResume()
        abandonAudioFocus()
        unregisterReceiver(noisyReceiver)
        mediaSession.release()
        controller.onServiceDisconnected()
        super.onDestroy()
    }

    /** Cancelling display/loading never lets an old completion mutate the next session. */
    private fun runPlaybackOperation(replacingText: Boolean = false, operation: suspend (Long) -> Unit) {
        if (!replacingText && activeStartRequest != null) freezeTimerBudget()
        invalidatePlayback(keepPreparedAudio = replacingText)
        val token = playbackToken
        preparationJob = serviceScope.launch {
            try {
                acquireWakeLock()
                withTimeout(PREPARATION_TIMEOUT_MILLIS) { operation(token) }
            } catch (cancelled: CancellationException) {
                if (cancelled is kotlinx.coroutines.TimeoutCancellationException && isCurrent(token)) {
                    failPlayback("声音或正文准备超时，请重试")
                }
            } catch (failure: Exception) {
                if (isCurrent(token)) failPlayback(failure.message ?: "朗读失败，请重试")
            }
        }
    }

    private suspend fun startPlayback(
        request: ReaderTtsStartRequest, token: Long, keepTimer: Boolean, replacingText: Boolean = false,
    ) {
        // Accepted old checkpoints already have their place in the application writer;
        // late callbacks from that session cannot enqueue over this explicit new start.
        enqueueConfirmedProgress()
        progressSession = progressStore.beginSession()
        confirmedProgress = null
        progressNeedsEnqueue = false
        activeStartRequest = request
        pausedResumeLocation = ReaderTextStartLocation(request.chapterIndex, request.charOffset)
        transitionStart = pausedResumeLocation
        activeQueue = emptyList()
        activeProjection = null
        activeScannedThrough = null
        activeQueueIndex = 0
        sessionHasStartedAudio = false
        audioFocusManager.clearAutoResume()
        val library = storyApplication.awaitLibraryReady()
        check(library is LibraryInitializationState.Ready) { "书库尚未就绪，请打开应用重试" }
        if (!isCurrent(token)) return
        activeChapters = repository.getChapters(request.bookId).sortedBy(Chapter::chapterIndex)
        check(activeChapters.isNotEmpty()) { "书籍目录不可用，请返回书架检查书籍" }
        activeSettings = withContext(Dispatchers.IO) { settingsStore.load().ttsSettings }
        controller.preparePlayback(request, activeSettings)
        if (!keepTimer) remainingTimerMillis = activeSettings.timerPreset.toInitialTimerMillis()
        controller.updateRemainingTimerMillis(remainingTimerMillis)
        refreshNotification()
        var revision: Long
        var queue: ReaderTtsChapterQueueResult
        do {
            revision = ruleRevision
            queue = loadChapterQueue(request.bookId, requireNotNull(pausedResumeLocation))
        } while (revision != ruleRevision)
        if (!isCurrent(token)) return
        if (queue.segments.isEmpty()) {
            queue.scannedThrough?.let { confirmLocation(it) }
            completeBook(token)
            return
        }
        activeQueue = queue.segments
        activeProjection = queue.projection
        activeScannedThrough = queue.scannedThrough
        activeQueueIndex = 0
        confirmLocation(activeQueue.first(), activeQueue.first().segment.startCharOffset)
        enqueueConfirmedProgress()
        if (!isCurrent(token)) return
        initializeEngine()
        if (!isCurrent(token)) return
        engine?.applySettings(activeSettings)
        check(requestAudioFocus()) { "无法获取音频焦点，请关闭其他播放后重试" }
        if (replacingText) {
            val selectedEngine = requireNotNull(engine)
            val candidates = firstSpeechSegments(activeQueue, selectedEngine, ReaderTtsAudioPreparation.MAX_FUTURE_SEGMENTS)
            if (!isCurrent(token)) return
            selectedEngine.prepareAfterTextChange(candidates,
                activeQueue.first().segment.chapterIndex.takeIf { candidates.size < ReaderTtsAudioPreparation.MAX_FUTURE_SEGMENTS })
        }
        speakCurrentSegment(token, initialPlayback = true)
    }

    private suspend fun initializeEngine() {
        val pending = engineInitialization ?: run {
            val created = storyApplication.createReaderTtsEngine(this)
            engine = created
            // Shared initialization survives a user pause. A timed-out caller can still exit promptly.
            serviceScope.async { created.initialize() }.also { engineInitialization = it }
        }
        val voices = pending.await().getOrElse { failure ->
            engine?.shutdown()
            engine = null
            engineInitialization = null
            throw failure
        }
        controller.updateAvailableVoices(voices)
    }

    private suspend fun resumePlayback(fromAudioFocus: Boolean, token: Long) {
        if (!fromAudioFocus) {
            audioFocusManager.clearAutoResume()
            abandonAudioFocus()
        }
        var request = activeStartRequest
        if (request == null) {
            val progress = progressStore.loadLast()
            check(progress != null && !progress.completed) { "没有可继续的听书位置，请从正文开始" }
            request = ReaderTtsStartRequest(
                progress.bookId, progress.bookTitle, progress.chapterIndex, progress.charOffset,
                progress.chapterTitle, "朗读中",
            )
            if (!isCurrent(token)) return
            startPlayback(request, token, keepTimer = false)
            return
        }
        val location = pausedResumeLocation ?: currentRecoverableLocation()
            ?: ReaderTextStartLocation(request.chapterIndex, request.charOffset)
        startPlayback(
            request.copy(chapterIndex = location.chapterIndex, charOffset = location.charOffset),
            token, keepTimer = true,
        )
    }

    private suspend fun loadChapterQueue(bookId: String, location: ReaderTextStartLocation): ReaderTtsChapterQueueResult {
        val rules = activeRules
        val chapters = activeChapters
        return withContext(Dispatchers.Default) {
            ReaderTtsChapterQueue.load(chapters, location,
                loadText = { chapterIndex ->
                    repository.getChapterText(bookId, chapterIndex)
                        ?: error("无法读取章节，请返回书架检查书籍")
                },
                rules = rules,
                segment = ::segmentChapter,
            )
        }
    }

    private fun segmentChapter(chapterIndex: Int, text: String, offset: Int) =
        ReaderTtsSegmenter.segment(chapterIndex, text, startCharOffset = offset,
            maxChunkChars = MAX_SPEECH_CHUNK_CHARACTERS, targetChunkChars = TARGET_SPEECH_CHUNK_CHARACTERS,
            boundaries = AndroidReaderTtsTextBoundaries.analyze(text))

    private fun applyTextRules(rules: List<TextBlockRule>) {
        if (rules == activeRules) return
        activeRules = rules
        ruleRevision++
        ruleRefresh?.cancel()
        ruleRefresh = null
        nextChapter?.cancel()
        nextChapter = null
        val request = activeStartRequest ?: return
        if (controller.runtimeState.value.isVoicePreviewing || !controller.playbackState.isOngoingSession() ||
            confirmedProgress?.completed == true) return
        val current = activeQueue.getOrNull(activeQueueIndex)
        val id = activeUtteranceId
        val old = activeProjection
        if (current == null || old == null || id == null) {
            // An initial chapter load retries if its revision changes. Paused sessions
            // reload at their recoverable source position when playback is requested.
            if (controller.playbackState.isPausedSession()) {
                checkPausedBookEnd(request, rules)
                return
            }
            if (activeQueue.isEmpty()) return
            val location = transitionStart ?: currentRecoverableLocation() ?: return
            restartForRules(request, location)
            return
        }
        val token = playbackToken
        val pendingStart = transitionStart
        ruleRefresh = serviceScope.launch {
            try {
                val updated = withContext(Dispatchers.Default) { TextProjection(old.raw, rules) }
                if (!isCurrent(token) || id != activeUtteranceId) return@launch
                val segment = current.segment
                // A scheduled but not yet audible head may have skipped a now-restored
                // passage between the last completed boundary and its own start.
                val precedingChanged = pendingStart != null && (pendingStart.chapterIndex != segment.chapterIndex ||
                    old.visibleOffset(segment.startCharOffset) - old.visibleOffset(pendingStart.charOffset) !=
                    updated.visibleOffset(segment.startCharOffset) - updated.visibleOffset(pendingStart.charOffset))
                if (precedingChanged || !ReaderTtsChapterQueue.retainsCurrent(segment, old, updated)) {
                    val location = pendingStart ?: ReaderTextStartLocation(segment.chapterIndex, segment.startCharOffset)
                    if (controller.playbackState.isPausedSession()) {
                        pausedResumeLocation = location
                        invalidatePlayback()
                        if (updated.text.isBlank()) checkPausedBookEnd(request, rules)
                    } else restartForRules(request, location)
                    return@launch
                }
                val tail = withContext(Dispatchers.Default) {
                    ReaderTtsChapterQueue.projectedSegments(segment.chapterIndex, updated, segment.endCharOffset, ::segmentChapter)
                        .map { ReaderTtsQueuedSegment(it, current.chapterTitle) }
                }
                if (!isCurrent(token) || id != activeUtteranceId) return@launch
                val next = tail.firstOrNull()?.segment
                val shortPause = next != null && segment.endBoundary == ReaderTtsEndBoundary.PARAGRAPH &&
                    ReaderTtsSegmenter.shortReplyPair(updated.text,
                        updated.visibleOffset(segment.startCharOffset), updated.visibleOffset(segment.endCharOffset),
                        updated.visibleOffset(next.startCharOffset), updated.visibleOffset(next.endCharOffset))
                activeQueue = listOf(current.copy(segment = segment.copy(shortReplyPause = shortPause))) + tail
                activeQueueIndex = 0
                activeProjection = updated
                engine?.let { it.updateShortReplyPause(id, playbackSegment(activeQueue, 0, it).shortReplyPause) }
                ruleRefresh = null
                prepareUpcomingAudio(token, id, replacingRules = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (isCurrent(token)) failPlayback(failure.message ?: "无法更新朗读正文")
            }
        }
    }

    /** A paused session can finish silently. Check its chapter first; other readable chapters
     * (including ones already heard) keep the book restorable and the session paused. */
    private fun checkPausedBookEnd(request: ReaderTtsStartRequest, rules: List<TextBlockRule>) {
        if (rules.isEmpty()) return
        val token = playbackToken
        val chapterAtPause = currentRecoverableLocation()?.chapterIndex ?: request.chapterIndex
        ruleRefresh = serviceScope.launch {
            try {
                val bookEnd = withContext(Dispatchers.Default) {
                    val chapters = repository.getChapters(request.bookId)
                    val lastChapter = chapters.maxByOrNull(Chapter::chapterIndex) ?: return@withContext null
                    var end: ReaderTtsScannedPosition? = null
                    for (chapter in chapters.sortedBy { it.chapterIndex != chapterAtPause }) {
                        coroutineContext.ensureActive()
                        val raw = repository.getChapterText(request.bookId, chapter.chapterIndex) ?: return@withContext null
                        if (TextProjection(raw, rules).text.isNotBlank()) return@withContext null
                        if (chapter == lastChapter) end = ReaderTtsScannedPosition(chapter.chapterIndex, raw.length, chapter.title)
                    }
                    end
                } ?: return@launch
                if (!isCurrent(token) || !controller.playbackState.isPausedSession()) return@launch
                ruleRefresh = null
                confirmLocation(bookEnd)
                completeBook(token)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "Cannot confirm whether the paused book is fully hidden", failure)
            }
        }
    }

    private fun restartForRules(request: ReaderTtsStartRequest, location: ReaderTextStartLocation) {
        // The countdown already belongs to this session. Keep its real deadline
        // while replacing an affected utterance or a pending chapter transition.
        runPlaybackOperation(replacingText = true) { token ->
            startPlayback(request.copy(chapterIndex = location.chapterIndex, charOffset = location.charOffset),
                token, keepTimer = true, replacingText = true)
        }
    }

    private fun prepareUpcomingAudio(token: Long, utteranceId: String, replacingRules: Boolean = false) {
        if (!isCurrent(token) || activeUtteranceId != utteranceId || ruleRefresh?.isActive == true) return
        val revision = ruleRevision
        val selectedEngine = engine ?: return
        val request = activeStartRequest ?: return
        val chapter = activeQueue.lastOrNull()?.segment?.chapterIndex ?: return
        val remaining = activeQueue.subList(activeQueueIndex + 1, activeQueue.size)
        val limit = ReaderTtsAudioPreparation.MAX_FUTURE_SEGMENTS
        val pending = prepareNextChapter(request.bookId, chapter)
        serviceScope.launch {
            try {
                val upcoming = firstSpeechSegments(remaining, selectedEngine, limit)
                if (!isCurrent(token) || revision != ruleRevision || activeUtteranceId != utteranceId || engine !== selectedEngine) return@launch
                if (replacingRules) {
                    selectedEngine.prepareAfterTextChange(upcoming, chapter.takeIf { upcoming.size < limit })
                } else if (upcoming.isNotEmpty()) {
                    // Start this chapter's known prefix while the next chapter is loading.
                    selectedEngine.prepareUpcoming(upcoming, retainMatchingTail = upcoming.size < limit)
                }
                if (upcoming.size == limit) return@launch
                val next = try {
                    firstSpeechSegments(pending.await().segments, selectedEngine, limit - upcoming.size)
                } catch (_: Exception) {
                    coroutineContext.ensureActive()
                    return@launch
                }
                if (isCurrent(token) && revision == ruleRevision && activeUtteranceId == utteranceId && engine === selectedEngine) {
                    if (replacingRules) selectedEngine.prepareAfterTextChange(upcoming + next)
                    else selectedEngine.prepareUpcoming(upcoming + next)
                }
            } catch (_: Exception) {
                coroutineContext.ensureActive()
                // Preparation failure is reported if/when the user actually reaches this chapter.
            }
        }
    }

    private suspend fun firstSpeechSegments(
        candidates: List<ReaderTtsQueuedSegment>,
        selectedEngine: ReaderTtsEngine,
        limit: Int,
    ): List<ReaderTtsSegment> = withContext(Dispatchers.Default) {
        val speech = ArrayList<ReaderTtsSegment>(limit)
        for (index in candidates.indices) {
            coroutineContext.ensureActive()
            val candidate = playbackSegment(candidates, index, selectedEngine)
            if (selectedEngine.hasSpeech(candidate)) {
                speech += candidate
                if (speech.size == limit) break
            }
            yield()
        }
        speech
    }

    private fun playbackSegment(
        queue: List<ReaderTtsQueuedSegment>, index: Int, selectedEngine: ReaderTtsEngine,
    ): ReaderTtsSegment {
        val segment = queue[index].segment
        if (!segment.shortReplyPause) return segment
        val next = queue.getOrNull(index + 1)?.segment
        return if (next != null && selectedEngine.canReadShortReply(segment) && selectedEngine.canReadShortReply(next)) segment
        else segment.copy(shortReplyPause = false)
    }

    private fun prepareNextChapter(bookId: String, chapter: Int): Deferred<ReaderTtsChapterQueueResult> =
        nextChapter ?: serviceScope.async {
            withTimeout(PREPARATION_TIMEOUT_MILLIS) {
                loadChapterQueue(bookId, ReaderTextStartLocation(chapter + 1, 0))
            }
        }.also { nextChapter = it }

    private suspend fun initialNextSegment(token: Long, utteranceId: String): ReaderTtsSegment? =
        withContext(Dispatchers.Main.immediate) {
            if (!isCurrent(token) || activeUtteranceId != utteranceId || ruleRefresh?.isActive == true) return@withContext null
            val revision = ruleRevision
            val selectedEngine = engine ?: return@withContext null
            val currentChapterNext = firstSpeechSegments(activeQueue.drop(activeQueueIndex + 1), selectedEngine, 1).firstOrNull()
            if (!isCurrent(token) || revision != ruleRevision || activeUtteranceId != utteranceId || engine !== selectedEngine) return@withContext null
            if (currentChapterNext != null) return@withContext currentChapterNext
            val request = activeStartRequest ?: return@withContext null
            val chapter = activeQueue.getOrNull(activeQueueIndex)?.segment?.chapterIndex ?: return@withContext null
            try {
                // Inspect only the current and one prepared chapter. Entirely unknown
                // chapters continue through normal Skipped consumption, not a book scan.
                val next = firstSpeechSegments(prepareNextChapter(request.bookId, chapter).await().segments, selectedEngine, 1).firstOrNull()
                next.takeIf { isCurrent(token) && revision == ruleRevision && activeUtteranceId == utteranceId && engine === selectedEngine }
            } catch (_: Exception) {
                coroutineContext.ensureActive()
                // Let the head play; the existing chapter transition reports a failed load.
                null
            }
        }

    private fun speakCurrentSegment(token: Long, initialPlayback: Boolean = false) {
        if (!isCurrent(token)) return
        val queued = activeQueue.getOrNull(activeQueueIndex) ?: error("朗读位置失效，请重试")
        pausedResumeLocation = ReaderTextStartLocation(queued.segment.chapterIndex, queued.segment.startCharOffset)
        activeStartRequest?.let {
            controller.preparePlayback(it.copy(chapterTitleOrSummary = queued.chapterTitle), activeSettings)
        }
        acquireWakeLock()
        val id = "$token-${++utteranceSequence}"
        activeUtteranceId = id
        activeUtteranceStarted = false
        armUtteranceWatchdog(id, PREPARATION_TIMEOUT_MILLIS, "声音生成超时，请重试")
        val selectedEngine = requireNotNull(engine)
        val segment = playbackSegment(activeQueue, activeQueueIndex, selectedEngine)
        val accepted = if (initialPlayback || !sessionHasStartedAudio) {
            selectedEngine.speak(id, segment) { initialNextSegment(token, id) }
        } else selectedEngine.speak(id, segment)
        check(accepted) { "声音无法开始播放，请重试" }
        refreshNotification()
    }

    override fun onUtteranceStarted(utteranceId: String) {
        serviceScope.launch {
            if (utteranceId != activeUtteranceId) return@launch
            activeUtteranceStarted = true
            armUtteranceWatchdog(utteranceId, PLAYBACK_TIMEOUT_MILLIS, "声音播放中断，请继续或重新开始")
            if (controller.runtimeState.value.isVoicePreviewing) {
                refreshNotification()
                return@launch
            }
            val queued = activeQueue.getOrNull(activeQueueIndex) ?: return@launch
            transitionStart = null
            sessionHasStartedAudio = true
            enqueueConfirmedProgress()
            controller.onPlaybackStarted()
            controller.updatePlaybackSnapshot(
                ReaderTtsPlaybackSnapshot(
                    currentSegment = queued.segment,
                    lastConfirmedSpokenRange = ReaderTtsCharacterRange(queued.segment.startCharOffset, queued.segment.endCharOffset),
                    nextRecoverableCharOffset = queued.segment.startCharOffset,
                    nextRecoverableRange = ReaderTtsCharacterRange(queued.segment.startCharOffset, queued.segment.endCharOffset),
                ),
            )
            startTimerTickerIfNeeded()
            prepareUpcomingAudio(playbackToken, utteranceId)
            refreshNotification()
        }
    }

    override fun onUtteranceRangeStart(utteranceId: String, start: Int, end: Int) {
        serviceScope.launch {
            if (utteranceId != activeUtteranceId || controller.runtimeState.value.isVoicePreviewing) return@launch
            val segment = activeQueue.getOrNull(activeQueueIndex)?.segment ?: return@launch
            // Range-start is highlighting, never evidence that these characters finished playing.
            controller.updatePlaybackSnapshot(
                controller.playbackSnapshot.copy(lastConfirmedSpokenRange = segment.sourceRangeForSpokenRange(start, end)),
            )
        }
    }

    override fun onUtteranceCompleted(utteranceId: String) = consumeUtterance(utteranceId, skipped = false)

    override fun onUtteranceSkipped(utteranceId: String) = consumeUtterance(utteranceId, skipped = true)

    private fun consumeUtterance(utteranceId: String, skipped: Boolean) {
        consumptionJob = serviceScope.launch {
            if (utteranceId != activeUtteranceId) return@launch
            val token = playbackToken
            // A future prepared NoSpeech unit is not consumption. A retained focus
            // pause must not let even a silent current unit advance past its start.
            // A completion that races a rule edit must consume the newly determined successor.
            do {
                ruleRefresh?.join()
                awaitRetainedAudioFocus(token)
            } while (ruleRefresh?.isActive == true)
            if (!isCurrent(token) || utteranceId != activeUtteranceId ||
                !controller.runtimeState.value.isVoicePreviewing && !controller.playbackState.isSpeakingSession()) return@launch
            activeUtteranceId = null
            activeUtteranceStarted = false
            utteranceWatchdog?.cancel()
            utteranceWatchdog = null
            utteranceTimeout = null
            if (controller.runtimeState.value.isVoicePreviewing) {
                finishPreview()
                return@launch
            }
            if (!controller.playbackState.isSpeakingSession()) return@launch
            try {
                val completed = activeQueue.getOrNull(activeQueueIndex) ?: return@launch
                Log.i(TAG, "completionStart utterance=$utteranceId chapter=${completed.segment.chapterIndex} offset=${completed.segment.startCharOffset} elapsedRealtime=${SystemClock.elapsedRealtime()}")
                pausedResumeLocation = ReaderTextStartLocation(completed.segment.chapterIndex, completed.segment.endCharOffset)
                transitionStart = pausedResumeLocation
                controller.updatePlaybackSnapshot(
                    (if (skipped) ReaderTtsPlaybackSnapshot() else controller.playbackSnapshot).copy(
                        nextRecoverableCharOffset = completed.segment.endCharOffset,
                        nextRecoverableRange = ReaderTtsCharacterRange(completed.segment.endCharOffset, completed.segment.endCharOffset),
                    ),
                )
                confirmLocation(completed, completed.segment.endCharOffset)
                if (!skipped) enqueueConfirmedProgress()
                Log.i(TAG, "progressConfirmed utterance=$utteranceId chapter=${completed.segment.chapterIndex} offset=${completed.segment.startCharOffset} nextOffset=${completed.segment.endCharOffset} skipped=$skipped elapsedRealtime=${SystemClock.elapsedRealtime()}")
                activeQueueIndex++
                if (activeQueueIndex >= activeQueue.size) {
                    // The segmenter may omit only silent trailing ranges. They become
                    // consumed here, never while this chapter is merely prefetched.
                    activeScannedThrough?.let { confirmLocation(it) }
                    val request = activeStartRequest ?: return@launch
                    val queue = withTimeout(PREPARATION_TIMEOUT_MILLIS) {
                        nextChapter?.await() ?: loadChapterQueue(
                            request.bookId, ReaderTextStartLocation(completed.segment.chapterIndex + 1, 0),
                        )
                    }
                    awaitRetainedAudioFocus(token)
                    if (!isCurrent(token) || !controller.playbackState.isSpeakingSession()) return@launch
                    nextChapter = null
                    activeQueue = queue.segments
                    activeProjection = queue.projection
                    activeScannedThrough = queue.scannedThrough
                    activeQueueIndex = 0
                    if (queue.segments.isEmpty()) {
                        queue.scannedThrough?.let { confirmLocation(it) }
                        withTimeout(PREPARATION_TIMEOUT_MILLIS) {
                            completeBook(token)
                        }
                        return@launch
                    }
                    // Confirm only source actually skipped while crossing this boundary.
                    // Loading an ordinary next chapter must not replace the completed
                    // checkpoint before its first readable unit succeeds.
                    val first = activeQueue.first()
                    if (first.segment.chapterIndex > completed.segment.chapterIndex + 1 || first.segment.startCharOffset > 0) {
                        confirmLocation(first, first.segment.startCharOffset)
                    }
                }
                if (skipped) yield()
                awaitRetainedAudioFocus(token)
                if (!isCurrent(token) || !controller.playbackState.isSpeakingSession()) return@launch
                speakCurrentSegment(token)
            } catch (failure: Exception) {
                if (isCurrent(token) && failure !is CancellationException) failPlayback(failure.message ?: "下一段准备失败，请重试")
                if (isCurrent(token) && failure is kotlinx.coroutines.TimeoutCancellationException) failPlayback("下一段准备超时，请重试")
            }
        }
    }

    override fun onUtteranceError(utteranceId: String, message: String) {
        serviceScope.launch {
            if (utteranceId == activeUtteranceId) failPlayback(message)
        }
    }

    private fun confirmLocation(queued: ReaderTtsQueuedSegment, offset: Int) =
        confirmLocation(ReaderTtsScannedPosition(queued.segment.chapterIndex, offset, queued.chapterTitle))

    private fun confirmLocation(position: ReaderTtsScannedPosition) {
        val request = activeStartRequest ?: return
        val progress = ListeningProgress(
            request.bookId, request.bookTitle, position.chapterIndex, position.charOffset,
            position.chapterTitle, System.currentTimeMillis(), false,
        )
        confirmedProgress = progress
        progressNeedsEnqueue = true
        pausedResumeLocation = ReaderTextStartLocation(position.chapterIndex, position.charOffset)
        controller.updateListeningProgress(progress)
    }

    private fun enqueueConfirmedProgress() {
        if (!progressNeedsEnqueue) return
        val progress = confirmedProgress ?: return
        val completion = progressStore.enqueue(progress, progressSession) ?: return
        progressNeedsEnqueue = false
        val token = playbackToken
        val owner = progressSession
        serviceScope.launch {
            val failure = completion.await().exceptionOrNull() ?: return@launch
            Log.e(TAG, "listeningProgressWriteFailed", failure)
            if (isCurrent(token) && owner == progressSession) failPlayback("听书位置保存失败，已保留本次位置，请重试")
        }
    }

    private fun flushConfirmedProgress(stopWhenDone: Boolean = false) {
        enqueueConfirmedProgress()
        val token = playbackToken
        serviceScope.launch {
            try {
                withTimeout(PREPARATION_TIMEOUT_MILLIS) { progressStore.awaitPendingWrites() }
            } catch (failure: Exception) {
                if (failure !is CancellationException && isCurrent(token)) {
                    controller.handleStartupFailure("听书位置保存失败，已保留本次位置，请重试")
                }
            } finally {
                if (stopWhenDone && isCurrent(token)) stopSelf()
            }
        }
    }

    private suspend fun completeBook(token: Long) {
        val request = activeStartRequest ?: return
        val checkpoint = confirmedProgress?.takeIf { it.bookId == request.bookId }
            ?: ListeningProgress(request.bookId, request.bookTitle, request.chapterIndex, request.charOffset,
                request.chapterTitleOrSummary, System.currentTimeMillis())
        val completed = checkpoint.copy(completed = true, updatedAt = System.currentTimeMillis())
        confirmedProgress = completed
        progressNeedsEnqueue = true
        enqueueConfirmedProgress()
        progressStore.awaitPendingWrites()
        if (!isCurrent(token)) return
        controller.updateListeningProgress(completed)
        controller.stopAtBookEnd()
        stopPlaybackService()
    }

    private fun pauseByUserAction() {
        audioFocusManager.clearAutoResume()
        if (controller.runtimeState.value.isVoicePreviewing) {
            invalidatePlayback()
            finishPreview()
            return
        }
        if (!controller.playbackState.isOngoingSession()) return
        pausedResumeLocation = currentRecoverableLocation() ?: pausedResumeLocation
        invalidatePlayback()
        flushConfirmedProgress()
        freezeTimerBudget()
        controller.pauseByUser()
        releaseWakeLock()
        abandonAudioFocus()
        refreshNotification()
    }

    private fun pauseForAudioFocusLoss(focusChange: Int) {
        if (controller.runtimeState.value.isVoicePreviewing) {
            pauseByUserAction()
            return
        }
        val temporary = focusChange != AudioManager.AUDIOFOCUS_LOSS
        if (controller.playbackState == ReaderTtsSessionState.PAUSED_BY_AUDIO_FOCUS && !temporary) {
            // A permanent loss can follow a temporary one before it returns focus.
            invalidatePlayback()
            return
        }
        if (!controller.playbackState.isSpeakingSession()) return
        pausedResumeLocation = currentRecoverableLocation() ?: pausedResumeLocation
        // A suspended initial/replacement start owns its own timeout and may still update the
        // controller. There is no current PCM yet; cancel/rebuild that operation on focus return.
        val canRetain = activeUtteranceId != null || preparationJob?.isActive != true
        if (temporary && canRetain && engine?.pauseForAudioFocus() == true) {
            focusPauseGate = CompletableDeferred()
            utteranceTimeout = utteranceTimeout?.let {
                it.copy(remainingMillis = (it.remainingMillis - (SystemClock.elapsedRealtime() - utteranceWatchdogStartedAt)).coerceAtLeast(1))
            }
            utteranceWatchdog?.cancel()
            utteranceWatchdog = null
        } else {
            invalidatePlayback()
        }
        freezeTimerBudget()
        controller.pauseByAudioFocus()
        flushConfirmedProgress()
        releaseWakeLock()
        refreshNotification()
    }

    private fun resumeRetainedAudioAfterFocus(): Boolean {
        val gate = focusPauseGate ?: return false
        if (engine?.resumeAfterAudioFocus() != true) return false
        focusPauseGate = null
        controller.resumeFromPause()
        if (!activeUtteranceStarted) {
            activeStartRequest?.let { request ->
                controller.preparePlayback(request.copy(
                    chapterTitleOrSummary = activeQueue.getOrNull(activeQueueIndex)?.chapterTitle ?: request.chapterTitleOrSummary,
                ), activeSettings)
            }
        }
        acquireWakeLock()
        utteranceTimeout?.let { armUtteranceWatchdog(it.id, it.remainingMillis, it.message) }
        if (activeUtteranceStarted) startTimerTickerIfNeeded()
        gate.complete(Unit)
        Log.i(TAG, "focusRestore retained=true utterance=$activeUtteranceId")
        refreshNotification()
        return true
    }

    private suspend fun awaitRetainedAudioFocus(token: Long) {
        while (isCurrent(token)) {
            val gate = focusPauseGate ?: return
            gate.await()
        }
        throw CancellationException("Playback replaced while waiting for audio focus")
    }

    private fun currentRecoverableLocation(): ReaderTextStartLocation? {
        // This location also represents consumed silent ranges, which deliberately
        // never create a spoken/highlighted segment in the playback snapshot.
        transitionStart?.let { return it }
        pausedResumeLocation?.let { return it }
        val snapshot = controller.playbackSnapshot
        val segment = snapshot.currentSegment ?: return pausedResumeLocation
        return ReaderTextStartLocation(segment.chapterIndex, snapshot.nextRecoverableCharOffset ?: segment.startCharOffset)
    }

    private suspend fun previewVoice(settings: ReaderTtsSettings, token: Long) {
        controller.setVoicePreviewing(true)
        refreshNotification()
        initializeEngine()
        if (!isCurrent(token)) return
        engine?.applySettings(settings)
        check(requestAudioFocus()) { "无法获取音频焦点，请重试试听" }
        val text = "夜色渐深，他合上书，望向窗外。明天的故事，仍在前方等着我们。"
        val segment = ReaderTtsSegment(0, 0, text.length, text)
        val id = "$token-preview-${++utteranceSequence}"
        activeUtteranceId = id
        armUtteranceWatchdog(id, PREPARATION_TIMEOUT_MILLIS, "试听准备超时，请重试")
        check(engine?.speak(id, segment) == true) { "无法播放试听，请重试" }
    }

    private fun finishPreview(error: String? = null) {
        activeUtteranceId = null
        utteranceWatchdog?.cancel()
        engine?.stop()
        engine?.applySettings(activeSettings)
        controller.setVoicePreviewing(false, error)
        releaseWakeLock()
        abandonAudioFocus()
        if (activeStartRequest == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foreground = false
            stopSelf()
        } else refreshNotification()
    }

    private fun applyRuntimeSettings(settings: ReaderTtsSettings) {
        val changedTimer = activeSettings.timerPreset != settings.timerPreset
        val changedPreparation = activeSettings.voiceName != settings.voiceName ||
            activeSettings.speechRate != settings.speechRate
        activeSettings = settings
        if (!controller.runtimeState.value.isVoicePreviewing) {
            engine?.applySettings(settings)
            if (changedPreparation && activeUtteranceStarted) {
                // The current sentence keeps its speed. Measure future PCM at the new rate.
                activeUtteranceId?.let { prepareUpcomingAudio(playbackToken, it) }
            }
        }
        if (changedTimer) resetTimerBudget(settings.timerPreset)
        refreshNotification()
    }

    private fun promoteToForeground() {
        notificationFactory.ensureChannel()
        mediaSession.isActive = true
        updateMediaSession()
        ServiceCompat.startForeground(
            this, ReaderTtsNotificationFactory.NOTIFICATION_ID,
            notificationFactory.build(controller.runtimeState.value, mediaSession.sessionToken),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
        )
        foreground = true
    }

    private fun refreshNotification() {
        if (destroyed || !foreground) return
        updateMediaSession()
        getSystemService(android.app.NotificationManager::class.java).notify(
            ReaderTtsNotificationFactory.NOTIFICATION_ID,
            notificationFactory.build(controller.runtimeState.value, mediaSession.sessionToken),
        )
    }

    private fun updateMediaSession() {
        val state = controller.runtimeState.value
        val mediaState = when {
            state.isVoicePreviewing -> PlaybackState.STATE_PLAYING
            state.playbackState == ReaderTtsSessionState.PLAYING -> PlaybackState.STATE_PLAYING
            state.playbackState == ReaderTtsSessionState.STARTING -> PlaybackState.STATE_BUFFERING
            state.playbackState.isPausedSession() -> PlaybackState.STATE_PAUSED
            state.playbackState == ReaderTtsSessionState.FAILED -> PlaybackState.STATE_ERROR
            else -> PlaybackState.STATE_STOPPED
        }
        mediaSession.setPlaybackState(
            PlaybackState.Builder().setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP)
                // Android 13+ builds media-card buttons from PlaybackState, not notification actions.
                .addCustomAction(ReaderTtsIntentFactory.ACTION_STOP, "停止", android.R.drawable.ic_menu_close_clear_cancel)
                .setState(mediaState, PlaybackState.PLAYBACK_POSITION_UNKNOWN, if (mediaState == PlaybackState.STATE_PLAYING) 1f else 0f).build(),
        )
        mediaSession.setMetadata(MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, state.currentBookTitle ?: "声音试听")
            .putString(MediaMetadata.METADATA_KEY_ARTIST, state.currentPlaybackSummary.orEmpty()).build())
        state.currentBookId?.let {
            mediaSession.setSessionActivity(ReaderTtsIntentFactory.createNotificationContentPendingIntent(this, it, state.notificationReaderRequest()))
        }
    }

    private fun requestAudioFocus(): Boolean {
        if (focusRequest != null) return true
        val epoch = ++focusEpoch
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setOnAudioFocusChangeListener { change ->
                if (epoch == focusEpoch) {
                    Log.i(TAG, "audioFocus change=$change state=${controller.playbackState} utterance=$activeUtteranceId elapsedRealtime=${SystemClock.elapsedRealtime()}")
                    if (change == AudioManager.AUDIOFOCUS_LOSS) focusRequest = null
                    audioFocusManager.onFocusChange(change)
                }
            }
            .setWillPauseWhenDucked(true).build()
        val granted = audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (granted) focusRequest = request
        return granted
    }

    private fun abandonAudioFocus() {
        focusEpoch++
        focusRequest?.let(audioManager::abandonAudioFocusRequest)
        focusRequest = null
    }

    private fun acquireWakeLock() {
        // Renew at each bounded utterance; all pause/error/stop paths release immediately.
        wakeLock.acquire(PLAYBACK_TIMEOUT_MILLIS + PREPARATION_TIMEOUT_MILLIS)
    }

    private fun releaseWakeLock() {
        if (wakeLock.isHeld) wakeLock.release()
    }

    private fun armUtteranceWatchdog(id: String, timeout: Long, message: String) {
        utteranceWatchdog?.cancel()
        utteranceTimeout = UtteranceTimeout(id, timeout, message)
        utteranceWatchdogStartedAt = SystemClock.elapsedRealtime()
        utteranceWatchdog = serviceScope.launch {
            delay(timeout)
            if (id == activeUtteranceId) failPlayback(message)
        }
    }

    private fun startTimerTickerIfNeeded() {
        val budget = remainingTimerMillis ?: return
        if (timerTickerJob != null) return
        countdownBaseRemainingMillis = budget
        countdownStartedAtMillis = SystemClock.elapsedRealtime()
        timerTickerJob = serviceScope.launch {
            while (true) {
                delay(1_000)
                val base = countdownBaseRemainingMillis ?: break
                val startedAt = countdownStartedAtMillis ?: break
                remainingTimerMillis = (base - (SystemClock.elapsedRealtime() - startedAt)).coerceAtLeast(0)
                controller.updateRemainingTimerMillis(remainingTimerMillis)
                refreshNotification()
                if (remainingTimerMillis == 0L) {
                    controller.stopByTimer()
                    stopPlaybackService()
                    break
                }
            }
        }
    }

    private fun freezeTimerBudget() {
        val base = countdownBaseRemainingMillis
        val startedAt = countdownStartedAtMillis
        if (base != null && startedAt != null) remainingTimerMillis = (base - (SystemClock.elapsedRealtime() - startedAt)).coerceAtLeast(0)
        controller.updateRemainingTimerMillis(remainingTimerMillis)
        timerTickerJob?.cancel()
        timerTickerJob = null
        countdownBaseRemainingMillis = null
        countdownStartedAtMillis = null
    }

    private fun resetTimerBudget(preset: ReaderTtsTimerPreset) {
        freezeTimerBudget()
        remainingTimerMillis = preset.toInitialTimerMillis()
        controller.updateRemainingTimerMillis(remainingTimerMillis)
        if (controller.playbackState == ReaderTtsSessionState.PLAYING) startTimerTickerIfNeeded()
    }

    private fun failPlayback(message: String) {
        if (controller.runtimeState.value.isVoicePreviewing) {
            invalidatePlayback()
            finishPreview(message)
        } else {
            controller.handleStartupFailure(message)
            stopPlaybackService()
        }
    }

    private fun stopPlaybackService() {
        invalidatePlayback()
        flushConfirmedProgress(stopWhenDone = true)
        freezeTimerBudget()
        remainingTimerMillis = null
        controller.updateRemainingTimerMillis(null)
        controller.setVoicePreviewing(false, controller.localErrorMessage)
        activeQueue = emptyList()
        activeProjection = null
        activeScannedThrough = null
        activeQueueIndex = 0
        activeStartRequest = null
        releaseWakeLock()
        audioFocusManager.clearAutoResume()
        abandonAudioFocus()
        mediaSession.isActive = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        foreground = false
    }

    private fun invalidatePlayback(keepPreparedAudio: Boolean = false) {
        playbackToken++
        ruleRefresh?.cancel()
        ruleRefresh = null
        transitionStart = null
        focusPauseGate?.cancel()
        focusPauseGate = null
        preparationJob?.cancel()
        preparationJob = null
        consumptionJob?.cancel()
        consumptionJob = null
        utteranceWatchdog?.cancel()
        utteranceWatchdog = null
        utteranceTimeout = null
        nextChapter?.cancel()
        nextChapter = null
        activeUtteranceId = null
        activeUtteranceStarted = false
        if (keepPreparedAudio) engine?.interruptForTextChange() else engine?.stop()
    }

    private fun isCurrent(token: Long) = !destroyed && token == playbackToken

    private data class UtteranceTimeout(val id: String, val remainingMillis: Long, val message: String)

    companion object {
        private const val TAG = "ReaderTtsService"
        private const val TARGET_SPEECH_CHUNK_CHARACTERS = 40
        private const val MAX_SPEECH_CHUNK_CHARACTERS = 80
        private const val PREPARATION_TIMEOUT_MILLIS = 60_000L
        private const val PLAYBACK_TIMEOUT_MILLIS = 180_000L
    }
}
