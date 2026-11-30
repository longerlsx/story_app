package com.longerlsx.storyapp.feature.reader

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import com.longerlsx.storyapp.MainActivity
import com.longerlsx.storyapp.StoryApplication
import com.longerlsx.storyapp.core.model.ReadingMode
import com.longerlsx.storyapp.feature.reader.tts.ReaderTtsSessionState
import com.longerlsx.storyapp.data.reader.TextBlockRules
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReaderTextBlockInteractionTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Before @After
    fun clearFixtureRules() {
        val store = TextBlockRules.forContext(ApplicationProvider.getApplicationContext())
        val fixtures = setOf("www.bqg.com", "本站首发。", "记得收藏。", "渡口的灯熄了。", "书友广告请记得收藏。", "墨迹干了", "落款只剩半行。")
        store.rules.value.filter { it.text in fixtures }.forEach { store.delete(it) }
    }

    @Test
    fun hiddenInlineUrlStaysOutOfReselectionAndSingleRangeEditing() = checkInlineSelection(scroll = false)

    @Test
    fun scrollingReselectionOfTheSameInlineUrlUsesOnlyVisibleText() = checkInlineSelection(scroll = true)

    private fun checkInlineSelection(scroll: Boolean) {
        val original = "墨迹干了www.bqg.com落款只剩半行。"
        openBook(original, if (scroll) ReadingMode.SCROLL else ReadingMode.PAGE).use {
            longPress(original, original.indexOf("bqg"))
            confirm("加入屏蔽 1 条")
            val visible = "墨迹干了落款只剩半行。"
            waitForText(visible)
            if (!scroll) readFilteredSentence(visible, original.length)
            longPress(visible, 2)
            compose.onNodeWithText("选整段").performClick()
            compose.onNodeWithText("分别屏蔽 2 条").assertIsEnabled()
            compose.onNodeWithText("编辑").assertIsNotEnabled()
            compose.onNodeWithContentDescription("选择片段：落款只剩半行。").performClick()
            compose.onNodeWithText("编辑").performClick()
            compose.onNode(hasSetTextAction()).assertTextEquals("墨迹干了")
            compose.onNodeWithText("返回选择").performClick()
            compose.onNodeWithContentDescription("选择片段：落款只剩半行。").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithText("本章命中 1 处").fetchSemanticsNodes().size == 2 }
            confirm("分别屏蔽 2 条")
            waitForText("本书正文已全部屏蔽")
            compose.onNodeWithText("撤销").performClick()
            waitForText(visible)
        }
    }

    private val app get() = ApplicationProvider.getApplicationContext<StoryApplication>()
    private val device get() = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    private fun startListeningFromReader() {
        if (Build.VERSION.SDK_INT >= 33) device.executeShellCommand("pm grant ${app.packageName} android.permission.POST_NOTIFICATIONS")
        if (compose.onAllNodesWithContentDescription("朗读").fetchSemanticsNodes().isEmpty()) {
            compose.onRoot().performTouchInput { click(center) }
        }
        compose.onNodeWithContentDescription("朗读").performClick()
    }

    private fun playbackEventsSince(marker: String) =
        device.executeShellCommand("logcat -d -v brief -s ReaderBlockCheck:I OfflineReaderTts:I").substringAfter(marker, "")

    private fun readFilteredSentence(expected: String, rawEnd: Int) {
        val controller = app.readerTtsController
        val audio = app.getSystemService(AudioManager::class.java)
        val marker = "inlineBlockAudio start=${SystemClock.elapsedRealtime()}"
        Log.i("ReaderBlockCheck", marker)
        startListeningFromReader()
        compose.waitUntil(80_000) { controller.playbackState == ReaderTtsSessionState.PLAYING && audio.isMusicActive }
        val actual = requireNotNull(controller.runtimeState.value.playbackSnapshot.currentSegment)
        assertEquals(expected.filter(Char::isLetter), actual.spokenText.filter(Char::isLetter))
        assertEquals(0, actual.startCharOffset)
        assertEquals(rawEnd, actual.endCharOffset)
        Log.i("ReaderBlockCheck", "inlineBlockAudio spoken=${actual.spokenText} raw=${actual.startCharOffset}..${actual.endCharOffset}")
        compose.onNodeWithContentDescription("收起听书面板").performClick()
        compose.waitUntil(40_000) { controller.playbackState == ReaderTtsSessionState.STOPPED_AT_BOOK_END }
        val events = playbackEventsSince(marker)
        assertEquals(1, events.lineSequence().count { "playStart " in it })
        assertEquals(1, events.lineSequence().count { "playEnd " in it && " offset=0 chars=${actual.spokenText.length} " in it })
        Log.i("ReaderBlockCheck", "inlineBlockAudio completed")
    }

    @Test
    fun invalidSingleCharacterBlocksBatchUntilRemovedAndOneUndoRestoresBothAds() {
        val body = "本站首发。河面起雾。的。客船靠岸。记得收藏。"
        openBook(body).use {
            longPress(body, 1)
            compose.onNodeWithContentDescription("选择片段：的。").performClick()
            compose.onNodeWithText("加入屏蔽 1 条").assertIsNotEnabled()
            compose.onNodeWithContentDescription("选择片段：的。").performClick()
            compose.onNodeWithText("加入屏蔽 1 条").assertIsEnabled()
            val tail = hasContentDescription("选择片段：记得收藏。")
            compose.onNode(hasScrollToIndexAction() and hasAnyDescendant(hasContentDescription("选择片段：本站首发。")))
                .performScrollToNode(tail)
            compose.onNode(tail).performClick()
            confirm("分别屏蔽 2 条")
            waitForText("河面起雾。的。客船靠岸。")
            compose.onNodeWithText("撤销").performClick()
            waitForText(body)
        }
    }

    @Test
    fun disablingOnlyRuleRestoresTheCompletelyHiddenBook() {
        val body = "渡口的灯熄了。"
        openBook(body).use {
            longPress(body, 1)
            confirm("加入屏蔽 1 条")
            waitForText("本书正文已全部屏蔽")
            compose.onNodeWithText("管理屏蔽规则").performClick()
            compose.onNodeWithContentDescription("启用规则：$body").performClick()
            waitForText("已停用 · 固定文本")
            compose.onNodeWithText("关闭").performClick()
            waitForText(body)
        }
    }

    @Test
    fun undoBeforeCurrentAudioEndsRestoresThePreparedAdvertisement() = checkListening(undo = true)

    @Test
    fun blockingPreparedAdvertisementKeepsCurrentAudioAndSkipsToFollowingText() = checkListening(undo = false)

    /** Actual MNN/AudioTrack; these offsets associate the host recording with the audible book text. */
    private fun checkListening(undo: Boolean) {
        val first = "清晨的第一缕阳光照进了小小的院子，船夫推开木门沿着熟悉的石板路慢慢走向渡口，他一边整理手里的绳索一边望着河面上刚刚散开的薄雾。"
        val ad = "书友广告请记得收藏。"
        val last = "晚风吹过渡口，船夫收起了缆绳。"
        val body = "$first\n$ad\n$last"
        val controller = app.readerTtsController
        val audio = app.getSystemService(AudioManager::class.java)
        val marker = "blockPlayback undo=$undo start=${SystemClock.elapsedRealtime()}"

        openBook(body).use {
            waitForText(first)
            Log.i("ReaderBlockCheck", marker)
            startListeningFromReader()
            compose.onNodeWithContentDescription("收起听书面板").performClick()
            compose.waitUntil(80_000) {
                controller.playbackState == ReaderTtsSessionState.PLAYING && audio.isMusicActive
            }
            val adOffset = body.indexOf(ad)
            compose.waitUntil(15_000) {
                playbackEventsSince(marker).lineSequence().any { line -> "synthesisMs=" in line && " offset=$adOffset " in line }
            }
            longPress(ad, 1)
            compose.onNodeWithText("屏蔽此文本").performClick()
            confirm("加入屏蔽 1 条")
            waitForText("撤销")
            assertEquals(0, controller.runtimeState.value.playbackSnapshot.currentSegment?.startCharOffset)
            Log.i("ReaderBlockCheck", "hidden while first still playing undo=$undo")
            if (undo) {
                compose.onNodeWithText("撤销").performClick()
                waitForText(ad)
                assertEquals(0, controller.runtimeState.value.playbackSnapshot.currentSegment?.startCharOffset)
                Log.i("ReaderBlockCheck", "restored while first still playing")
            }
            compose.waitUntil(80_000) { controller.playbackState == ReaderTtsSessionState.STOPPED_AT_BOOK_END }
            val events = playbackEventsSince(marker)
            val starts = events.lineSequence().filter { "playStart " in it }.map { line ->
                line.substringAfter(" offset=").substringBefore(" ").toInt()
            }.toList()
            val expected = if (undo) listOf(0, adOffset, body.indexOf(last)) else listOf(0, body.indexOf(last))
            assertEquals("Exact order and one playStart per audible segment", expected, starts)
            if (undo) {
                assertEquals("Undo during the same sentence must reuse the already prepared advertisement", 1,
                    events.lineSequence().count { "synthesisStart " in it && " offset=$adOffset " in it })
            }
            Log.i("ReaderBlockCheck", "completed undo=$undo actualStarts=$starts")
        }
    }

    private fun confirm(label: String) {
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText(label).fetchSemanticsNodes().any { isEnabled().matches(it) }
        }
        compose.onNodeWithText(label).performClick()
    }

    private fun openBook(body: String, mode: ReadingMode = ReadingMode.PAGE): ActivityScenario<MainActivity> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        resetStoryAppState(context)
        val settings = app.readerSettingsStore
        settings.save(settings.load().copy(readingMode = mode))
        val file = File(context.cacheDir, "reader-block-test.txt")
        file.writeText(body + "\n")
        val intent = Intent(Intent.ACTION_VIEW, null, context, MainActivity::class.java).apply {
            setDataAndType(FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file), "text/plain")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return ActivityScenario.launch(intent)
    }

    private fun waitForText(text: String) {
        compose.waitUntil(8_000) {
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun longPress(text: String, offset: Int) {
        waitForText(text)
        val body = compose.onNodeWithText(text)
        val layouts = mutableListOf<TextLayoutResult>()
        body.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val point = layouts.single().getBoundingBox(offset).center
        body.performTouchInput { longClick(point) }
    }
}
