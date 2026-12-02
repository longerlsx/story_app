package com.longerlsx.storyapp.feature.reader

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSession
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.longerlsx.storyapp.MainActivity
import com.longerlsx.storyapp.StoryApplication
import com.longerlsx.storyapp.core.model.Book
import com.longerlsx.storyapp.core.model.Chapter
import com.longerlsx.storyapp.core.model.ImportSourceType
import com.longerlsx.storyapp.core.model.ListeningProgress
import com.longerlsx.storyapp.core.model.ReaderTtsSettings
import com.longerlsx.storyapp.core.model.ReaderTtsTimerPreset
import com.longerlsx.storyapp.data.reader.TextBlockRule
import com.longerlsx.storyapp.data.reader.TextBlockRules
import com.longerlsx.storyapp.feature.reader.tts.ReaderTtsNotificationFactory
import com.longerlsx.storyapp.feature.reader.tts.ReaderTtsService
import com.longerlsx.storyapp.feature.reader.tts.ReaderTtsSessionState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Real engine, AudioTrack, Service and reader UI. Host audio capture supplies sound-content evidence. */
@RunWith(AndroidJUnit4::class)
class ReaderOfflineListeningTest {
    private val application = ApplicationProvider.getApplicationContext<StoryApplication>()
    private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private val audioManager = application.getSystemService(AudioManager::class.java)
    private val controller get() = application.readerTtsController

    @Before
    fun setUp() {
        resetStoryAppState(application)
        application.setReaderTtsEngineFactoryForTests(null)
        val arguments = InstrumentationRegistry.getArguments()
        val settings = application.readerSettingsStore.load()
        application.readerSettingsStore.save(settings.copy(ttsSettings = settings.ttsSettings.copy(
            voiceName = arguments.getString("voiceName", ReaderTtsSettings.DEFAULT_VOICE_NAME),
            speechRate = arguments.getString("speechRate", "1").toFloat(),
        )))
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            device.executeShellCommand("pm grant ${application.packageName} android.permission.POST_NOTIFICATIONS")
        }
        device.wakeUp()
        device.pressMenu()
    }

    @After
    fun tearDown() {
        controller.stopByUser()
        device.wakeUp()
        device.pressMenu()
        resetStoryAppState(application)
    }

    @Test
    fun continuousOfflineSupplyAtConfiguredRateKeepsSynthesisAheadAcrossChapters() {
        val rate = InstrumentationRegistry.getArguments().getString("speechRate", "2").toFloat()
        val settings = application.readerSettingsStore.load()
        application.readerSettingsStore.save(settings.copy(ttsSettings = settings.ttsSettings.copy(speechRate = rate)))
        val longSentences = listOf(
            "他沿着河边的小路继续往前走，想起出门前家人反复叮嘱的话，又抬头看了看山间缓缓散开的薄雾，心里终于确定了今天要走的方向。",
            "等到同行的人陆续赶到桥头，他们把地图铺在平整的石头上，认真核对沿途的村庄和岔路，决定先去远处那座安静的小镇寻找落脚的地方。",
            "午后的风吹过树梢，年轻人把刚才听来的故事慢慢讲给大家听，老人一边整理肩上的行李一边点头，直到前方传来熟悉的招呼声才停下脚步。",
        )
        val texts = (1..2).map { chapter ->
            chapterBody(chapter).lineSequence().take(3).joinToString("\n") + "\n他停住脚步。\n" + longSentences.joinToString("\n")
        }
        val book = seedBook("offline-continuous-supply", texts)
        val begin = "continuousSupplyBegin=${SystemClock.elapsedRealtime()}"
        ActivityScenario.launch<MainActivity>(mainIntent()).use {
            Log.i(TAG, begin)
            startFromReader(book)
            awaitCondition("continuous real output begins", 60_000) {
                controller.playbackState == ReaderTtsSessionState.PLAYING && audioManager.isMusicActive
            }
            assertEquals(rate, controller.runtimeState.value.speechRate)
            awaitCondition("two chapters finish without pausing", 240_000) {
                controller.playbackState == ReaderTtsSessionState.STOPPED_AT_BOOK_END && progress(book.id)?.completed == true
            }
            val end = "continuousSupplyEnd=${SystemClock.elapsedRealtime()}"
            Log.i(TAG, end)
            val run = offlineEventsSince(begin).also { assertTrue(it.contains(end)) }.substringBefore(end)
            fun events(kind: String) = run.lineSequence().filter { it.contains(kind) }.map { line ->
                Regex("(\\w+)=(\\S+)").findAll(line).associate { it.groupValues[1] to it.groupValues[2] }
            }.toList()
            fun location(event: Map<String, String>) = event.getValue("chapter").toInt() to event.getValue("offset").toInt()
            fun time(event: Map<String, String>) = event.getValue("elapsedRealtime").toLong()
            val starts = events("playStart ")
            val ends = events("playEnd ")
            val synthesisStarts = events("synthesisStart ")
            val synthesisEnds = events("synthesisMs=")
            val readyChunks = events("chunkReady ")
            assertEquals("The input contains twenty natural speech segments", 20, starts.size)
            assertEquals(starts.size, ends.size)
            assertEquals(starts.size, synthesisStarts.size)
            assertEquals(starts.size, synthesisEnds.size)
            assertEquals(starts.size, starts.map(::location).distinct().size)
            assertEquals(setOf(0, 1), starts.map { location(it).first }.toSet())
            assertEquals(1 to texts.last().length, requireNotNull(progress(book.id)).position())
            val completed = starts.map { start ->
                val finish = ends.single { it.getValue("utterance") == start.getValue("utterance") }
                val synthesisStart = synthesisStarts.single { location(it) == location(start) }
                val synthesisEnd = synthesisEnds.single { location(it) == location(start) }
                val chunks = readyChunks.filter { location(it) == location(start) }
                assertTrue("Every spoken segment has ready PCM", chunks.isNotEmpty())
                val indices = chunks.map { it.getValue("unit").toInt() }
                assertEquals((indices.first()..indices.last()).toList(), indices)
                assertEquals(location(start), location(finish))
                assertTrue(time(synthesisStart) <= time(chunks.first()) && time(chunks.first()) <= time(start))
                assertTrue(time(synthesisEnd) <= time(finish) && time(chunks.last()) <= time(finish))
                assertTrue(time(start) < time(finish))
                Triple(start, finish, chunks.first())
            }
            val transitions = completed.zipWithNext().map { (previous, next) ->
                val from = location(previous.first)
                val to = location(next.first)
                assertTrue(to.first > from.first || to.first == from.first && to.second > from.second)
                val readyDelta = time(next.third) - time(previous.second)
                val late = readyDelta.coerceAtLeast(0)
                // Callback timestamps observe handoff; they are not an audio-silence measurement.
                val handoff = time(next.first) - time(previous.second)
                assertTrue("Playback intervals must stay in source order", handoff >= 0)
                Log.i(TAG, "continuousSupplyTransition from=${from.first}:${from.second} to=${to.first}:${to.second} " +
                    "kind=${if (readyDelta <= 0) "ready" else "late"} readyDeltaMs=$readyDelta synthesisLateMs=$late observedHandoffMs=$handoff")
                Triple(readyDelta, late, handoff)
            }
            val maxLate = transitions.maxOf { it.second }
            val maxHandoff = transitions.maxOf { it.third }
            val readyHandoff = transitions.filter { it.first <= 0 }.maxOfOrNull { it.third } ?: 0L
            val lateHandoff = transitions.filter { it.first > 0 }.maxOfOrNull { it.third } ?: 0L
            Log.i(TAG, "continuousSupplyResult rate=$rate segments=${starts.size} transitions=${transitions.size} " +
                "playbackSpanMs=${time(completed.last().second) - time(completed.first().first)} " +
                "naturalAudioMs=${synthesisEnds.sumOf { it.getValue("audioMs").toLong() }} " +
                "maxSynthesisLateMs=$maxLate maxObservedHandoffMs=$maxHandoff " +
                "readyMaxObservedHandoffMs=$readyHandoff lateMaxObservedHandoffMs=$lateHandoff")
            assertTrue("Continuous synthesis missed its playback deadline by $maxLate ms; limit=200 ms", maxLate <= 200)
            assertTrue("Already prepared PCM took $readyHandoff ms to hand off; limit=200 ms", readyHandoff <= 200)
            assertEquals(null, controller.localErrorMessage)
        }
    }

    @Test
    fun normalReaderPlaysAcrossChaptersAndScreenOffNotificationPauseResumeReturnsToListeningText() {
        // A normal 36-character unit followed by an 8-character chapter tail. The next
        // chapter must be prepared while the longer unit plays, not only during the tail.
        val firstChapter = "清晨，他推开窗，沿着河岸慢慢前行。路旁的树叶带着露水，远处有人打开木门。商量前面的路线。"
        val book = seedBook("offline-flow", listOf(firstChapter, chapterBody(2), chapterBody(3)))
        ActivityScenario.launch<MainActivity>(mainIntent()).use {
            startFromReader(book)
            awaitCondition("actual AudioTrack playback", 60_000) {
                controller.playbackState == ReaderTtsSessionState.PLAYING && audioManager.isMusicActive
            }
            awaitCondition("real playback crosses the first chapter", 60_000) { progress(book.id)?.chapterIndex == 1 }
            val beforeScreenOff = requireNotNull(progress(book.id)).position()
            device.sleep()
            assertFalse(device.isScreenOn)
            awaitCondition("completed speech advances while screen is off", 60_000) {
                progress(book.id)?.position()?.let { it != beforeScreenOff } == true && audioManager.isMusicActive
            }
            assertFalse(device.isScreenOn)
            sendNotificationAction("暂停")
            awaitCondition("notification pauses actual output", 5_000) {
                controller.playbackState == ReaderTtsSessionState.PAUSED_BY_USER && !audioManager.isMusicActive
            }
            val paused = progress(book.id)
            Thread.sleep(1_000)
            assertEquals(paused, progress(book.id))
            sendNotificationAction("继续")
            awaitCondition("notification resumes actual output while screen stays off", 60_000) {
                controller.playbackState == ReaderTtsSessionState.PLAYING && audioManager.isMusicActive
            }
            assertFalse(device.isScreenOn)
            awaitCondition("resumed playback completes new text", 60_000) {
                progress(book.id)?.position()?.let { it != paused?.position() } == true
            }
            sendNotificationAction("暂停")
            awaitCondition("freeze listening position for notification navigation", 5_000) {
                controller.playbackState == ReaderTtsSessionState.PAUSED_BY_USER
            }
            val chapterTitle = requireNotNull(controller.currentPlaybackSummary)
            device.wakeUp()
            device.pressMenu()
            ttsNotification().contentIntent.send()
            awaitCondition("notification opens the listening chapter", 8_000) {
                device.hasObject(By.desc("沉浸式章节：$chapterTitle")) ||
                    device.hasObject(By.desc("顶部栏标题：${book.title} $chapterTitle"))
            }
            assertEquals(book.id, controller.currentBookId)
            Log.i(TAG, "shortFlow=passed realAudio=true screenOffCrossChapter=true notificationControls=true")
        }
    }

    @Test
    fun unsupportedCharactersInFirstSegmentKeepReadableTextPlayingToItsOriginalEnd() {
        val text = "他看见𰻞字和#符号，🙂随后继续读完这一句。"
        val book = seedBook("offline-unsupported-first", listOf(text))
        val marker = "unsupportedFirstBegin=${SystemClock.elapsedRealtime()}"
        ActivityScenario.launch<MainActivity>(mainIntent()).use {
            Log.i(TAG, marker)
            startFromReader(book)
            awaitCondition("readable content around unknown characters emits real audio", 60_000) {
                controller.playbackState == ReaderTtsSessionState.PLAYING && audioManager.isMusicActive
            }
            awaitCondition("the same sentence finishes without requiring retry", 60_000) {
                controller.playbackState == ReaderTtsSessionState.STOPPED_AT_BOOK_END && progress(book.id)?.completed == true
            }
            val saved = requireNotNull(progress(book.id))
            assertEquals(0 to text.length, saved.position())
            assertEquals(null, controller.localErrorMessage)
            val events = offlineEventsSince(marker)
            assertTrue(events.contains("synthesisMs="))
            assertTrue(events.lineSequence().any { it.contains("playEnd ") && it.contains("chapter=0 ") })
        }
    }

    @Test
    fun blockingAnAudibleLongSentenceDropsItsTailAndPlaysBothInterjections() {
        val first = "他推开临河的小窗望着山路上最后一辆马车慢慢远去，直到车轮碾过碎石的声音消失在薄雾深处，才回头把今晚听到的每一句叮嘱仔细写在桌角那本已经泛黄的册子上。"
        val replies = listOf("嗯。", "呣。", "嗯，好。")
        val text = (listOf(first) + replies).joinToString("\n")
        val book = seedBook("offline-interrupt-chunks", listOf(text))
        val marker = "interruptChunksBegin=" + SystemClock.elapsedRealtime()
        val rules = TextBlockRules.forContext(application)
        val rule = TextBlockRule(first)
        try {
            ActivityScenario.launch<MainActivity>(mainIntent()).use {
                Log.i(TAG, marker)
                startFromReader(book)
                awaitCondition("first chunk of the long sentence is playing", 60_000) {
                    controller.playbackState == ReaderTtsSessionState.PLAYING && audioManager.isMusicActive
                }
                assertEquals(0, controller.playbackSnapshot.currentSegment?.startCharOffset)
                assertTrue(rules.add(listOf(rule)) != null)
                awaitCondition("remaining replies finish at the original book end", 60_000) {
                    controller.playbackState == ReaderTtsSessionState.STOPPED_AT_BOOK_END && progress(book.id)?.completed == true
                }
                val events = offlineEventsSince(marker).lines()
                fun offsets(event: String) = events.filter { it.contains(event) }.map {
                    it.substringAfter(" offset=").substringBefore(' ').toInt()
                }
                val starts = replies.map { text.indexOf("\n" + it) + 1 }
                assertEquals(listOf(0) + starts, offsets("playStart "))
                assertEquals(starts, offsets("playEnd "))
                assertEquals(0 to text.length, requireNotNull(progress(book.id)).position())
            }
        } finally {
            rules.delete(rule)
        }
    }

    @Test
    fun prefetchedUnknownCharactersAndSilentChaptersContinueOnlyWhenConsumed() {
        val firstText = "清晨，他推开窗看见远处的青山，河边的人慢慢走过小桥，准备沿着安静的河岸开始新的一天。"
        val silentTail = "\n　\n"
        val book = seedBook("offline-unsupported-next", listOf(
            firstText, "他看见𰻞字和#符号，仍然读完这一句。", "𰻞🙂🧑‍🚀", "……！？；：，。", "这一章继续正常朗读。", silentTail,
        ))
        val marker = "unsupportedNextBegin=${SystemClock.elapsedRealtime()}"
        ActivityScenario.launch<MainActivity>(mainIntent()).use {
            Log.i(TAG, marker)
            startFromReader(book)
            awaitCondition("the supported first chapter emits real audio", 60_000) {
                controller.playbackState == ReaderTtsSessionState.PLAYING && audioManager.isMusicActive
            }
            awaitCondition("the mixed next chapter is prepared during current playback", 10_000) {
                offlineEventsSince(marker).contains("synthesisStart chapter=1 offset=0 ")
            }
            assertEquals(ReaderTtsSessionState.PLAYING, controller.playbackState)
            assertTrue(audioManager.isMusicActive)
            assertEquals(null, controller.localErrorMessage)
            assertEquals(0 to 0, progress(book.id)?.position())

            awaitCondition("mixed text and silent chapters finish without stopping the book", 90_000) {
                controller.playbackState == ReaderTtsSessionState.STOPPED_AT_BOOK_END && progress(book.id)?.completed == true
            }
            awaitCondition("book completion releases actual output", 5_000) {
                !audioManager.isMusicActive
            }
            val saved = requireNotNull(progress(book.id))
            assertEquals("The empty suffix must still reach its original source end", 5 to silentTail.length, saved.position())
            assertEquals(null, controller.localErrorMessage)
            val events = offlineEventsSince(marker)
            assertEquals("Consuming prepared text must not regenerate it", 1,
                events.lineSequence().count { it.contains("synthesisStart chapter=1 offset=0 ") })
            for (chapter in listOf(0, 1, 4)) {
                assertTrue("Readable chapter $chapter must actually finish playing",
                    events.lineSequence().any { it.contains("playEnd ") && it.contains("chapter=$chapter ") })
            }
            for (chapter in listOf(2, 3, 5)) {
                assertFalse("Silent chapter $chapter must not generate PCM or report fake playback",
                    events.lineSequence().any {
                        it.contains("chapter=$chapter ") && (it.contains("synthesisMs=") || it.contains("playStart "))
                    })
            }
        }
    }

    @Test
    fun bookWithOnlyUnknownCharactersPunctuationAndWhitespaceCompletesWithoutAudio() {
        val silentTail = "\n　\n"
        val book = seedBook("offline-all-silent", listOf("𰻞🙂🧑‍🚀", "……！？；：，。", silentTail))
        val marker = "allSilentBegin=${SystemClock.elapsedRealtime()}"
        ActivityScenario.launch<MainActivity>(mainIntent()).use {
            Log.i(TAG, marker)
            startFromReader(book)
            awaitCondition("a silent book is consumed normally", 60_000) {
                assertFalse("A silent book must not activate an audio route", audioManager.isMusicActive)
                controller.playbackState == ReaderTtsSessionState.STOPPED_AT_BOOK_END && progress(book.id)?.completed == true
            }
            assertEquals(2 to silentTail.length, requireNotNull(progress(book.id)).position())
            assertEquals(null, controller.localErrorMessage)
            val events = offlineEventsSince(marker)
            assertFalse(events.contains("synthesisMs="))
            assertFalse(events.contains("trackBuilt "))
            assertFalse(events.contains("playStart "))
        }
    }

    @Test
    fun doubleSpeedReaderPauseResumeStopAndPageTopRestartKeepTimerChoice() {
        val firstChapter = "清晨，他推开窗，沿着河岸慢慢前行。路旁的树叶带着露水，远处有人打开木门。商量前面的路线。"
        val book = seedBook("offline-double-speed-controls", listOf(firstChapter, chapterBody(2), chapterBody(3)))
        fun phase(name: String) = Log.i(TAG, "doubleSpeedFlow=$name elapsedRealtime=${SystemClock.elapsedRealtime()}")
        @Suppress("DEPRECATION")
        fun serviceRunning() = application.getSystemService(ActivityManager::class.java)
            .getRunningServices(Int.MAX_VALUE).any { it.service.className == ReaderTtsService::class.java.name }
        ActivityScenario.launch<MainActivity>(mainIntent()).use {
            awaitReader(book)
            openListeningSettingsWithoutStarting()
            tapListeningControl("2×")
            tapListeningControl("30 分钟")
            awaitCondition("2× and thirty-minute choices are saved", 3_000) {
                application.readerSettingsStore.load().ttsSettings.let {
                    it.speechRate == 2f && it.timerPreset == ReaderTtsTimerPreset.Countdown(30)
                }
            }
            phase("startRequested")
            tapListeningControl("开始朗读")
            awaitCondition("2× actual output begins", 60_000) {
                controller.playbackState == ReaderTtsSessionState.PLAYING && audioManager.isMusicActive
            }
            assertEquals(2f, controller.runtimeState.value.speechRate)
            phase("firstAudio")
            awaitCondition("2× multi-segment audio crosses the first chapter", 60_000) {
                progress(book.id)?.chapterIndex == 1 && audioManager.isMusicActive
            }
            phase("crossedChapter")
            tapListeningControl("收起听书面板")
            assertTrue(device.wait(Until.hasObject(By.desc("展开听书面板")), 3_000))
            tapListeningControl("暂停朗读")
            awaitCondition("compact-bar pause stops actual output", 5_000) {
                controller.playbackState == ReaderTtsSessionState.PAUSED_BY_USER && !audioManager.isMusicActive
            }
            val pausedBudget = requireNotNull(controller.runtimeState.value.remainingTimerMillis)
            val pausedPosition = requireNotNull(progress(book.id)).position()
            assertTrue(pausedBudget in 1 until 30 * 60_000L)
            phase("paused")
            Thread.sleep(1_200)
            assertEquals(pausedBudget, controller.runtimeState.value.remainingTimerMillis)
            assertEquals(pausedPosition, progress(book.id)?.position())
            tapListeningControl("展开听书面板")
            assertEquals("Opening the panel must not resume playback", ReaderTtsSessionState.PAUSED_BY_USER, controller.playbackState)
            tapListeningControl("继续朗读")
            awaitCondition("panel resume emits real audio", 60_000) {
                controller.playbackState == ReaderTtsSessionState.PLAYING && audioManager.isMusicActive
            }
            assertTrue(requireNotNull(controller.runtimeState.value.remainingTimerMillis) <= pausedBudget)
            phase("resumedAudio")
            tapListeningControl("停止朗读")
            awaitCondition("direct stop removes service, notification and actual output", 5_000) {
                controller.playbackState == ReaderTtsSessionState.STOPPED_BY_USER &&
                    !audioManager.isMusicActive && ttsNotificationOrNull() == null && !serviceRunning()
            }
            val stoppedPosition = requireNotNull(progress(book.id)).position()
            phase("stopped")
            repeat(30) {
                Thread.sleep(100)
                assertEquals(ReaderTtsSessionState.STOPPED_BY_USER, controller.playbackState)
                assertFalse(audioManager.isMusicActive)
                assertTrue(ttsNotificationOrNull() == null && !serviceRunning())
            }
            assertEquals(null, controller.runtimeState.value.remainingTimerMillis)
            assertEquals(stoppedPosition, progress(book.id)?.position())
            assertEquals(2f, application.readerSettingsStore.load().ttsSettings.speechRate)
            assertEquals(ReaderTtsTimerPreset.Countdown(30), application.readerSettingsStore.load().ttsSettings.timerPreset)
            // Choose another visible page through the normal directory. New listening
            // must begin at this page top, never at the old session's saved position.
            tapListeningControl("收起听书面板")
            assertTrue(device.revealReaderChrome("目录"))
            assertTrue(device.tapPrimaryAction(ReaderPrimaryActionSlot.DIRECTORY))
            assertTrue(device.clickObjectCenter(requireNotNull(device.wait(Until.findObject(By.text("第3章 清晨")), 3_000))))
            awaitCondition("the requested third-chapter first page is visible", 8_000) {
                device.hasObject(By.desc("沉浸式章节：第3章 清晨")) ||
                    device.hasObject(By.desc("顶部栏标题：${book.title} 第3章 清晨"))
            }
            phase("pageTopRestartRequested")
            assertTrue(device.revealReaderChrome("朗读"))
            assertTrue(device.tapPrimaryAction(ReaderPrimaryActionSlot.TTS))
            awaitCondition("page-top restart emits real audio again", 60_000) {
                controller.playbackState == ReaderTtsSessionState.PLAYING && audioManager.isMusicActive
            }
            val restartedSegment = requireNotNull(controller.playbackSnapshot.currentSegment)
            assertEquals(2 to 0, restartedSegment.chapterIndex to restartedSegment.startCharOffset)
            assertTrue("停止后重新使用所选30分钟", requireNotNull(controller.runtimeState.value.remainingTimerMillis) > pausedBudget)
            phase("pageTopRestartAudio")
            awaitCondition("page-top restart actually completes new text", 60_000) {
                progress(book.id)?.let { it.chapterIndex == 2 && it.charOffset > 0 } == true
            }
            phase("passed")
        }
    }

    @Test
    fun notificationDuckResumesTheSameAudioWithoutGeneratingOrReplayingTheSentence() {
        val firstText = "清晨，他推开窗，看见远处的青山。河边的人慢慢走过小桥，准备开始新的一天。"
        val book = seedBook("offline-notification-duck", listOf(firstText, "他放下书，安静地等待。"))
        val marker = "notificationDuckBegin=${SystemClock.elapsedRealtime()}"
        val notificationFocus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            .setOnAudioFocusChangeListener({}, Handler(Looper.getMainLooper()))
            .build()
        try {
            ActivityScenario.launch<MainActivity>(mainIntent()).use {
                Log.i(TAG, marker)
                awaitReader(book)
                selectThirtyMinuteTimerWithoutStarting()
                startFromReader(book)
                awaitCondition("real speech before notification duck", 60_000) {
                    controller.playbackState == ReaderTtsSessionState.PLAYING && audioManager.isMusicActive
                }
                Thread.sleep(650)
                assertEquals(0, controller.playbackSnapshot.currentSegment?.chapterIndex)
                assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audioManager.requestAudioFocus(notificationFocus))
                awaitCondition("notification pauses actual AudioTrack", 5_000) {
                    controller.playbackState == ReaderTtsSessionState.PAUSED_BY_AUDIO_FOCUS && !audioManager.isMusicActive
                }
                val pausedPosition = progress(book.id)?.position()
                val pausedBudget = controller.runtimeState.value.remainingTimerMillis
                assertTrue(requireNotNull(pausedBudget) > 0)
                Thread.sleep(1_200)
                assertEquals(pausedPosition, progress(book.id)?.position())
                assertEquals(pausedBudget, controller.runtimeState.value.remainingTimerMillis)
                val gainAt = SystemClock.elapsedRealtime()
                audioManager.abandonAudioFocusRequest(notificationFocus)
                awaitCondition("notification returns to real speech", 60_000) {
                    controller.playbackState == ReaderTtsSessionState.PLAYING && audioManager.isMusicActive
                }
                fun playbackEvents(): String {
                    val logs = device.executeShellCommand("logcat -d -v brief -s OfflineReaderTts:I ReaderOfflineListening:I")
                    assertTrue("The start marker must still be in the device log", logs.contains(marker))
                    return logs.substringAfter(marker)
                }
                var events = playbackEvents()
                assertEquals("The interrupted first sentence must be synthesized only once", 1,
                    events.lineSequence().count { it.contains("synthesisStart chapter=0 offset=0 ") })
                awaitCondition("the retained AudioTrack actually advances again", 2_000) {
                    events = playbackEvents()
                    events.contains("focusResumed ")
                }
                // Same-session frame evidence comes from the real AudioTrack, never a fake engine.
                val paused = Regex("focusPaused utterance=(\\S+) session=(\\d+) frame=(\\d+)").find(events)
                val resumed = Regex("focusResumed utterance=(\\S+) session=(\\d+) frame=(\\d+) elapsedRealtime=(\\d+)").find(events)
                assertTrue("A playing AudioTrack must retain its pause point", paused != null && resumed != null)
                assertEquals(requireNotNull(paused).groupValues[1], requireNotNull(resumed).groupValues[1])
                assertEquals(paused.groupValues[2], resumed.groupValues[2])
                assertTrue(paused.groupValues[3].toLong() > 0)
                assertTrue("Playback must advance beyond its paused frame", resumed.groupValues[3].toLong() > paused.groupValues[3].toLong())
                val observedResumeMillis = resumed.groupValues[4].toLong() - gainAt
                assertTrue("Returning notification focus must not wait for synthesis: $observedResumeMillis ms",
                    observedResumeMillis in 0 until 1_000)
                awaitCondition("resumed first sentence completes and crosses the chapter", 30_000) {
                    progress(book.id)?.chapterIndex == 1
                }
                Log.i(TAG, "notificationDuck=passed observedResumeMs=$observedResumeMillis session=${resumed.groupValues[2]} pausedFrame=${paused.groupValues[3]} resumedFrame=${resumed.groupValues[3]}")
            }
        } finally {
            audioManager.abandonAudioFocusRequest(notificationFocus)
        }
    }

    @Test
    fun notificationDuringSynthesisHoldsCompletedAudioUntilFocusReturnsWithoutRegenerating() {
        val text = "清晨，他推开窗，看见远处的青山。河边的人慢慢走过小桥，准备开始新的一天。"
        val book = seedBook("offline-focus-during-synthesis", listOf(text))
        val marker = "generationFocusBegin=${SystemClock.elapsedRealtime()}"
        val notificationFocus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            .setOnAudioFocusChangeListener({}, Handler(Looper.getMainLooper()))
            .build()
        fun events(): String = device.executeShellCommand("logcat -d -v brief -s OfflineReaderTts:I ReaderOfflineListening:I")
            .also { assertTrue("The test marker must remain available", it.contains(marker)) }
            .substringAfter(marker)
        try {
            ActivityScenario.launch<MainActivity>(mainIntent()).use {
                Log.i(TAG, marker)
                startFromReader(book)
                awaitCondition("the current sentence has entered real synthesis", 60_000) {
                    events().contains("synthesisStart chapter=0 offset=0 ")
                }
                assertEquals(ReaderTtsSessionState.STARTING, controller.playbackState)
                assertFalse(audioManager.isMusicActive)
                assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audioManager.requestAudioFocus(notificationFocus))
                awaitCondition("generation is retained under temporary focus loss", 5_000) {
                    controller.playbackState == ReaderTtsSessionState.PAUSED_BY_AUDIO_FOCUS
                }
                val pausedPosition = progress(book.id)?.position()
                awaitCondition("real synthesis completes while focus remains elsewhere", 60_000) {
                    assertEquals(ReaderTtsSessionState.PAUSED_BY_AUDIO_FOCUS, controller.playbackState)
                    assertFalse("Generated audio must not start before focus returns", audioManager.isMusicActive)
                    assertEquals(pausedPosition, progress(book.id)?.position())
                    events().contains("synthesisMs=")
                }
                Thread.sleep(300)
                assertEquals(ReaderTtsSessionState.PAUSED_BY_AUDIO_FOCUS, controller.playbackState)
                assertFalse(audioManager.isMusicActive)
                assertEquals(pausedPosition, progress(book.id)?.position())
                audioManager.abandonAudioFocusRequest(notificationFocus)
                awaitCondition("retained generated audio actually begins", 5_000) {
                    controller.playbackState == ReaderTtsSessionState.PLAYING && audioManager.isMusicActive
                }
                assertEquals("Focus recovery must consume the already completed synthesis", 1,
                    events().lineSequence().count { it.contains("synthesisStart chapter=0 offset=0 ") })
                awaitCondition("the retained sentence completes through the real Service", 30_000) {
                    progress(book.id)?.completed == true && controller.playbackState == ReaderTtsSessionState.STOPPED_AT_BOOK_END
                }
                assertEquals(text.length, requireNotNull(progress(book.id)).charOffset)
                Log.i(TAG, "generationFocus=passed generatedOnce=true silentUntilGain=true completed=true")
            }
        } finally {
            audioManager.abandonAudioFocusRequest(notificationFocus)
        }
    }

    @Test
    fun realAudioFocusResumesOnlyAfterTransientLossWithoutAnExplicitUserPause() {
        val text = "清晨，他推开窗，看见远处的青山。河边的人慢慢走过小桥，准备开始新的一天。\n".repeat(12)
        val book = seedBook("offline-audio-focus", listOf(text))
        // A distinct listener creates a real competing focus client, without replacing the engine
        // or calling ReaderTtsAudioFocusManager.onFocusChange ourselves.
        val competingListener = object : AudioManager.OnAudioFocusChangeListener {
            override fun onAudioFocusChange(focusChange: Int) = Unit
        }
        fun competingRequest(gain: Int) = AudioFocusRequest.Builder(gain)
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setOnAudioFocusChangeListener(competingListener, Handler(Looper.getMainLooper()))
            .build()
        val transientFocus = competingRequest(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        val permanentFocus = competingRequest(AudioManager.AUDIOFOCUS_GAIN)
        fun assertRemainsPaused(expected: ReaderTtsSessionState) {
            val pausedPosition = progress(book.id)?.position()
            // Observe the state as well as output: an unwanted restart can still be generating
            // its first audio, so a silent AudioTrack alone would be a false pass.
            repeat(20) {
                Thread.sleep(100)
                assertEquals("Releasing focus must not override this pause", expected, controller.playbackState)
                assertFalse("Paused listening must not emit audio", audioManager.isMusicActive)
            }
            assertEquals(pausedPosition, progress(book.id)?.position())
        }
        try {
            ActivityScenario.launch<MainActivity>(mainIntent()).use {
                startFromReader(book)
                awaitCondition("real speech before competing focus", 60_000) {
                    controller.playbackState == ReaderTtsSessionState.PLAYING && audioManager.isMusicActive
                }
                assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audioManager.requestAudioFocus(transientFocus))
                awaitCondition("platform transient focus loss pauses speech", 5_000) {
                    controller.playbackState == ReaderTtsSessionState.PAUSED_BY_AUDIO_FOCUS && !audioManager.isMusicActive
                }
                val beforeAutomaticResume = progress(book.id)?.position()
                audioManager.abandonAudioFocusRequest(transientFocus)
                awaitCondition("platform focus gain automatically resumes speech", 60_000) {
                    controller.playbackState == ReaderTtsSessionState.PLAYING && audioManager.isMusicActive
                }
                awaitCondition("automatically resumed speech completes text", 60_000) {
                    progress(book.id)?.position()?.let { it != beforeAutomaticResume } == true
                }

                assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audioManager.requestAudioFocus(transientFocus))
                awaitCondition("second platform interruption pauses speech", 5_000) {
                    controller.playbackState == ReaderTtsSessionState.PAUSED_BY_AUDIO_FOCUS && !audioManager.isMusicActive
                }
                @Suppress("DEPRECATION")
                val sessionToken = ttsNotification().extras.getParcelable<MediaSession.Token>(Notification.EXTRA_MEDIA_SESSION)
                MediaController(application, requireNotNull(sessionToken)).transportControls.pause()
                awaitCondition("explicit media pause takes precedence over focus recovery", 5_000) {
                    controller.playbackState == ReaderTtsSessionState.PAUSED_BY_USER
                }
                audioManager.abandonAudioFocusRequest(transientFocus)
                assertRemainsPaused(ReaderTtsSessionState.PAUSED_BY_USER)
                sendNotificationAction("继续")
                awaitCondition("user resumes after choosing to stay paused", 60_000) {
                    controller.playbackState == ReaderTtsSessionState.PLAYING && audioManager.isMusicActive
                }

                assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audioManager.requestAudioFocus(permanentFocus))
                awaitCondition("platform permanent focus loss pauses speech", 5_000) {
                    controller.playbackState == ReaderTtsSessionState.PAUSED_BY_AUDIO_FOCUS && !audioManager.isMusicActive
                }
                val beforeExplicitResume = progress(book.id)?.position()
                audioManager.abandonAudioFocusRequest(permanentFocus)
                assertRemainsPaused(ReaderTtsSessionState.PAUSED_BY_AUDIO_FOCUS)
                sendNotificationAction("继续")
                awaitCondition("only explicit play resumes after permanent loss", 60_000) {
                    controller.playbackState == ReaderTtsSessionState.PLAYING && audioManager.isMusicActive
                }
                awaitCondition("explicitly resumed speech completes text", 60_000) {
                    progress(book.id)?.position()?.let { it != beforeExplicitResume } == true
                }
                Log.i(TAG, "platformAudioFocus=passed transientResume=true userPauseRespected=true permanentLossRequiresPlay=true")
            }
        } finally {
            audioManager.abandonAudioFocusRequest(transientFocus)
            audioManager.abandonAudioFocusRequest(permanentFocus)
        }
    }

    @Test
    fun configuredTimerKeepsRealOfflinePlaybackAdvancingWithScreenOffUntilItStops() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit long run: -e runLongListening true", arguments.getString("runLongListening") == "true")
        val durationMinutes = arguments.getString("durationMinutes", "30").toInt()
        require(durationMinutes == 15 || durationMinutes == 30) { "The long run supports the 15- or 30-minute timer preset" }
        val durationMillis = durationMinutes * 60_000L
        val holdBlockEditor = arguments.getString("holdBlockEditor") == "true"
        val opening = "路牌上有#号，旁边画着🙂，他看完后继续赶路。"
        val book = seedBook("offline-timed-listening", List(40) {
            opening + "\n" + chapterBody(it + 1)
        })
        ActivityScenario.launch<MainActivity>(mainIntent()).use {
            awaitReader(book)
            selectTimerWithoutStarting(durationMinutes)
            startFromReader(book)
            awaitCondition("first real speech starts", 60_000) {
                controller.playbackState == ReaderTtsSessionState.PLAYING && audioManager.isMusicActive
            }
            val startedAt = SystemClock.elapsedRealtime()
            assertEquals(ReaderTtsTimerPreset.Countdown(durationMinutes), controller.timerPreset)
            if (holdBlockEditor) {
                tapListeningControl("收起听书面板")
                assertTrue("The timed fixture rule must be new", TextBlockRules.forContext(application).rules.value.none { it.text == opening })
                assertTrue(device.longPressActionLabel(opening))
                requireNotNull(device.wait(Until.findObject(By.text("屏蔽此文本")), 5_000)).click()
                assertTrue(device.wait(Until.hasObject(By.desc("选择片段：$opening")), 5_000))
                assertTrue(device.wait(Until.hasObject(By.text("加入屏蔽 1 条").enabled(true)), 5_000))
                Log.i(TAG, "phase=blockEditorHeld chapter=0 timerMinutes=$durationMinutes")
            }
            device.sleep()
            assertFalse(device.isScreenOn)
            val ttsSettings = application.readerSettingsStore.load().ttsSettings
            Log.i(TAG, "phase=screenOffStart elapsedRealtime=$startedAt timerMinutes=$durationMinutes voice=${ttsSettings.voiceName} rate=${ttsSettings.speechRate}")
            var lastProgress = requireNotNull(progress(book.id)).position()
            var lastAdvanceAt = startedAt
            var lastProgressCheckAt = startedAt
            var inactiveSince: Long? = null
            var maximumObservedInactiveMillis = 0L
            var audioActiveSamples = 0
            var nextReportAt = startedAt + 5 * 60_000
            val endDeadline = startedAt + durationMillis + 15_000
            while (controller.playbackState != ReaderTtsSessionState.STOPPED_BY_TIMER && SystemClock.elapsedRealtime() < endDeadline) {
                val now = SystemClock.elapsedRealtime()
                val state = controller.playbackState
                if (state == ReaderTtsSessionState.STOPPED_BY_TIMER) break
                assertFalse("Long listening must not wake the display", device.isScreenOn)
                assertTrue("Unexpected listening terminal state: ${controller.runtimeState.value}",
                    state == ReaderTtsSessionState.STARTING || state == ReaderTtsSessionState.PLAYING)
                if (audioManager.isMusicActive) {
                    audioActiveSamples++
                    inactiveSince?.let { maximumObservedInactiveMillis = maxOf(maximumObservedInactiveMillis, now - it) }
                    inactiveSince = null
                } else {
                    if (inactiveSince == null) inactiveSince = now
                    val inactiveFor = now - requireNotNull(inactiveSince)
                    maximumObservedInactiveMillis = maxOf(maximumObservedInactiveMillis, inactiveFor)
                    assertTrue("No AudioTrack activity for 30 seconds", inactiveFor < 30_000)
                }
                if (now - lastProgressCheckAt >= 30_000) {
                    val current = requireNotNull(progress(book.id)).position()
                    if (current != lastProgress) {
                        lastProgress = current
                        lastAdvanceAt = now
                    }
                    assertTrue("Completed speech has not advanced for two minutes", now - lastAdvanceAt < 120_000)
                    lastProgressCheckAt = now
                }
                if (now >= nextReportAt) {
                    Log.i(TAG, "phase=screenOffMinutes${(now - startedAt) / 60_000} position=$lastProgress maxObservedInactiveMs=$maximumObservedInactiveMillis")
                    nextReportAt += 5 * 60_000
                }
                Thread.sleep(2_000)
            }
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            assertEquals(ReaderTtsSessionState.STOPPED_BY_TIMER, controller.playbackState)
            assertTrue("Timer fired before $durationMinutes actual minutes: $elapsed ms", elapsed >= durationMillis - 2_000)
            assertTrue("Real audio must have remained active across the sampling period", audioActiveSamples > 0)
            assertTrue("The test input must still have unread text at timer expiry", progress(book.id)?.completed == false)
            assertTrue("The real service must cross a chapter during the long run", requireNotNull(progress(book.id)).chapterIndex > 0)
            awaitCondition("timer stops actual audio", 5_000) { !audioManager.isMusicActive }
            assertFalse(device.isScreenOn)
            Log.i(TAG, "phase=timerStopped elapsedMs=$elapsed position=${progress(book.id)?.position()} activeSamples=$audioActiveSamples maxObservedInactiveMs=$maximumObservedInactiveMillis samplingMillis=2000")
            if (holdBlockEditor) confirmAndUndoAfterTimer(book.id, opening)
        }
    }

    private fun confirmAndUndoAfterTimer(bookId: String, opening: String) {
        val rules = TextBlockRules.forContext(application)
        val stoppedAt = progress(bookId)?.position()
        val marker = "blockAfterTimer=${SystemClock.elapsedRealtime()}"
        Log.i(TAG, marker)
        device.wakeUp()
        device.pressMenu()
        assertTrue("Editor must retain its original text after later chapters played",
            device.wait(Until.hasObject(By.desc("选择片段：$opening")), 5_000))
        try {
            requireNotNull(device.wait(Until.findObject(By.text("加入屏蔽 1 条").enabled(true)), 5_000)).click()
            awaitCondition("original selection saved after timer expiry", 5_000) { rules.rules.value.any { it.text == opening && it.enabled } }
            assertEquals(ReaderTtsSessionState.STOPPED_BY_TIMER, controller.playbackState)
            requireNotNull(device.wait(Until.findObject(By.text("撤销")), 4_000)).click()
            awaitCondition("batch undo persisted", 5_000) { rules.rules.value.none { it.text == opening } }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            assertEquals(ReaderTtsSessionState.STOPPED_BY_TIMER, controller.playbackState)
            assertEquals(stoppedAt, progress(bookId)?.position())
            assertFalse(audioManager.isMusicActive)
            assertFalse("Saving or undoing cannot start another utterance", offlineEventsSince(marker).contains("playStart "))
            Log.i(TAG, "phase=blockAfterTimerPassed saved=true undone=true position=$stoppedAt")
        } finally {
            rules.rules.value.firstOrNull { it.text == opening }?.let(rules::delete)
        }
    }

    private fun awaitReader(book: Book) {
        awaitCondition("reader opens the seeded first chapter", 10_000) {
            device.hasObject(By.desc("沉浸式章节：第1章 清晨")) ||
                device.hasObject(By.desc("顶部栏标题：${book.title} 第1章 清晨"))
        }
    }

    private fun startFromReader(book: Book) {
        awaitReader(book)
        assertTrue(device.revealReaderChrome("朗读"))
        assertTrue(device.tapPrimaryAction(ReaderPrimaryActionSlot.TTS))
        assertTrue("Direct start also opens the listening panel", device.wait(Until.hasObject(By.desc("听书面板")), 3_000))
    }

    private fun openListeningSettingsWithoutStarting() {
        assertTrue(device.revealReaderChrome("朗读"))
        assertTrue(device.longPressActionLabel("朗读"))
        assertTrue(device.wait(Until.hasObject(By.desc("听书面板")), 3_000))
        assertEquals("Opening settings must not start an audio session", ReaderTtsSessionState.OFF, controller.playbackState)
        assertFalse(audioManager.isMusicActive)
    }

    private fun tapListeningControl(description: String) {
        repeat(3) {
            val control = device.wait(Until.findObject(By.desc(description)), 1_000)
            if (control != null && device.clickObjectCenter(control)) return
        }
        throw AssertionError("听书面板操作不可达：$description")
    }

    private fun selectThirtyMinuteTimerWithoutStarting() = selectTimerWithoutStarting(30)

    private fun selectTimerWithoutStarting(minutes: Int) {
        openListeningSettingsWithoutStarting()
        tapListeningControl("$minutes 分钟")
        awaitCondition("timer choice is saved", 3_000) {
            application.readerSettingsStore.load().ttsSettings.timerPreset == ReaderTtsTimerPreset.Countdown(minutes)
        }
        tapListeningControl("收起听书面板")
    }

    private fun sendNotificationAction(label: String) {
        awaitCondition("notification action $label", 5_000) {
            ttsNotificationOrNull()?.actions?.any { it.title.toString() == label } == true
        }
        ttsNotification().actions.first { it.title.toString() == label }.actionIntent.send()
    }

    private fun ttsNotificationOrNull(): Notification? = application.getSystemService(NotificationManager::class.java)
        .activeNotifications.firstOrNull { it.id == ReaderTtsNotificationFactory.NOTIFICATION_ID }?.notification

    private fun ttsNotification(): Notification = requireNotNull(ttsNotificationOrNull())
    private fun progress(bookId: String): ListeningProgress? = runBlocking { application.listeningProgressStore.load(bookId) }
    private fun ListeningProgress.position(): Pair<Int, Int> = chapterIndex to charOffset

    private fun offlineEventsSince(marker: String): String =
        device.executeShellCommand("logcat -d -v brief -s OfflineReaderTts:I ReaderOfflineListening:I")
            .also { assertTrue("The test marker must remain available", it.contains(marker)) }
            .substringAfter(marker)

    private fun awaitCondition(
        label: String,
        timeoutMillis: Long,
        failOnPlaybackFailure: Boolean = true,
        predicate: () -> Boolean,
    ) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMillis
        while (SystemClock.elapsedRealtime() < deadline) {
            if (predicate()) return
            check(!failOnPlaybackFailure || controller.playbackState != ReaderTtsSessionState.FAILED) {
                "$label: ${controller.localErrorMessage}"
            }
            Thread.sleep(50)
        }
        throw AssertionError("Timed out: $label; state=${controller.runtimeState.value}")
    }

    private fun mainIntent() = Intent(application, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun chapterBody(number: Int): String = buildString {
        repeat(20) { paragraph ->
            append("第${number}段旅程里，他在清晨整理行囊，沿着河岸慢慢前行。路旁的树叶带着露水，远处有人推开木门，准备开始新的一天。\n")
            append("同行的人记下第${paragraph + 1}处风景，聊起昨天读过的故事。大家约好走到桥边再停下来，喝一口水，继续商量前面的路线。\n")
        }
    }

    private fun seedBook(id: String, texts: List<String>): Book {
        val chapters = texts.mapIndexed { index, text -> Chapter(id, index, "第${index + 1}章 清晨", 0, text.length, text.length) }
        val now = System.currentTimeMillis()
        val book = Book(id, "离线听书实测", "自写测试正文", ImportSourceType.LOCAL_FILE, "$id.txt", "/test/$id.txt",
            "UTF-8", id, texts.sumOf(String::length), chapters.size, now, now)
        runBlocking { application.bookRepository.saveImportedBook(book, chapters, texts.mapIndexed { index, text -> index to text }.toMap()) }
        application.anchorStore.setLastOpenedBookId(id)
        return book
    }

    private companion object { const val TAG = "ReaderOfflineListening" }
}
