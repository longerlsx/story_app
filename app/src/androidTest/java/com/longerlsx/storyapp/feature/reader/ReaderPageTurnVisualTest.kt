package com.longerlsx.storyapp.feature.reader

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.longerlsx.storyapp.core.model.Book
import com.longerlsx.storyapp.core.model.Chapter
import com.longerlsx.storyapp.core.model.ImportSourceType
import com.longerlsx.storyapp.core.model.ReaderSettings
import com.longerlsx.storyapp.core.model.ReadingAnchor
import com.longerlsx.storyapp.data.book.InMemoryBookRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class ReaderPageTurnVisualTest {
    @get:Rule val ui = createComposeRule()
    private val texts = listOf("甲页。" + "河边的树还在风里轻轻摇动。".repeat(4), "乙页唯一正文。", "丙页唯一正文。")
    private val position = ReaderPositionState(ReadingAnchor(0, 0))
    private val reader get() = ui.onNodeWithTag("page-turn-reader")
    private val restarts = mutableListOf<ReadingAnchor>()

    private fun open(animated: Boolean) {
        val book = Book(
            id = "turns", title = "手势", author = null, importSourceType = ImportSourceType.LOCAL_FILE,
            importFileName = "turns.txt", storedPath = "unused", charset = "UTF-8", fileHash = "turns",
            wordCount = texts.sumOf { it.length }, chapterCount = texts.size, importedAt = 0L, lastReadAt = 0L,
        )
        val chapters = texts.mapIndexed { index, text ->
            Chapter(book.id, index, "第${index + 1}章", index * 100, index * 100 + text.length, text.length)
        }
        val repo = InMemoryBookRepository()
        runBlocking {
            repo.saveImportedBook(book, chapters, texts.mapIndexed { i, text -> i to text }.toMap())
        }
        lateinit var pageState: ReaderPageState
        ui.setContent {
            pageState = rememberReaderPageState(book.id, repo)
            Box(Modifier.requiredSize(320.dp, 440.dp).testTag("page-turn-reader")) {
                StablePageReaderContent(
                    bookId = book.id,
                    chapters = chapters,
                    repository = repo,
                    position = position,
                    themePalette = ReaderThemeResolver.resolveActivePalette(ReaderSettings()),
                    fontSize = 18.sp,
                    lineHeight = 27.sp,
                    paragraphSpacing = 12.dp,
                    activeHighlight = null,
                    followTargetCharOffset = null,
                    enableLongPress = true,
                    dismissExpandedChrome = false,
                    onRestartFromLocation = { chapter, offset -> restarts += ReadingAnchor(chapter, offset) },
                    onManualFollowInterruption = {},
                    onCrossChapter = {},
                    onConfirmed = { _, _, _ -> },
                    onToggleChrome = {},
                    pageState = pageState,
                    pageTurnAnimationEnabled = animated,
                )
            }
        }
        ui.waitUntil(8_000) { position.hasConfirmedLayout && pageState.display.window?.next != null }
    }

    private fun xOf(chapter: Int) = ui.onAllNodesWithText(texts[chapter])
        .fetchSemanticsNodes().firstOrNull()?.positionInRoot?.x

    @Test fun animatedTextFollowsTheFingerAndSettlesOnTheNextPage() = checkMotion(true)
    @Test fun instantTextStaysStillAndSwipeAndTapSwitchInOneFrame() = checkMotion(false)

    private fun checkMotion(animated: Boolean) {
        open(animated)
        val origin = requireNotNull(xOf(0))
        ui.mainClock.autoAdvance = false
        fun frame() {
            ui.mainClock.advanceTimeByFrame()
            ui.waitForIdle()
        }
        fun waitForTarget(from: Int, to: Int) {
            for (i in 1..100) {
                frame()
                val before = xOf(from)
                val after = xOf(to)
                if (!animated) assertTrue("瞬切帧必须有一页正文处于原位：$before / $after",
                    listOfNotNull(before, after).any { abs(it - origin) <= 1f })
                if (after != null && abs(after - origin) <= 1f &&
                    position.request == null && position.confirmedAnchor == ReadingAnchor(to, 0)) return
            }
            error("没有显示并确认目标 $to")
        }
        try {
            reader.performTouchInput {
                down(Offset(width * 0.75f, centerY))
                moveTo(Offset(width * 0.74f, centerY + height * 0.08f), 64)
            }
            frame()
            for (fraction in listOf(0.66f, 0.59f, 0.50f)) {
                reader.performTouchInput { moveTo(Offset(width * fraction, centerY + height * 0.08f), 64) }
                frame()
                val x = requireNotNull(xOf(0))
                if (animated && fraction == 0.50f) assertTrue("松手前正文必须跟手", x < origin - 1f)
                if (!animated) assertEquals("拖动中正文保持原位", origin, x, 1f)
            }
            reader.performTouchInput { advanceEventTime(180); up() }
            waitForTarget(0, 1)
            if (!animated) {
                reader.performTouchInput { click(Offset(width * 0.9f, centerY)) }
                waitForTarget(1, 2)
            }
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    @Test fun instantHorizontalDragHeldInsideTextDoesNotTriggerListeningLongPress() {
        open(animated = false)
        val paragraph = ui.onNodeWithText(texts[0])
        paragraph.performTouchInput { longClick(center) }
        ui.runOnIdle {
            assertEquals(1, restarts.size)
            assertEquals(0, restarts.single().chapterIndex)
            assertTrue(restarts.single().charOffset in texts[0].indices)
        }
        paragraph.performTouchInput {
            down(Offset(width * 0.8f, centerY))
            moveTo(Offset(width * 0.7f, centerY), 32)
            moveTo(Offset(width * 0.45f, centerY), 64)
        }
        ui.mainClock.advanceTimeBy(1_000)
        paragraph.performTouchInput { advanceEventTime(1_000); up() }
        ui.waitUntil(8_000) { position.confirmedAnchor == ReadingAnchor(1, 0) }
        ui.runOnIdle { assertEquals("横拖后在同一段内停住不应重读", 1, restarts.size) }
    }

    @Test fun trailingSecondFingerCannotTurnOrTapAgainWhenAnimated() = checkSecondFinger(true)
    @Test fun trailingSecondFingerCannotTurnOrTapAgainWhenInstant() = checkSecondFinger(false)

    @Test fun restingOnBlankSpaceBeforeADragDoesNotClaimAListeningLongPress() {
        open(animated = true)
        reader.performTouchInput {
            val y = height * 0.85f
            down(Offset(width * 0.75f, y))
            advanceEventTime(1_000)
            moveTo(Offset(width * 0.65f, y), 64)
            moveTo(Offset(width * 0.50f, y), 120)
            advanceEventTime(180)
            up()
        }
        ui.waitUntil(4_000) { position.confirmedAnchor == ReadingAnchor(1, 0) }
        ui.runOnIdle { assertTrue(restarts.isEmpty()) }
    }

    private fun checkSecondFinger(animated: Boolean) {
        open(animated)
        for (primaryUpFirst in listOf(true, false)) {
            val startRevision = position.inputRevision
            reader.performTouchInput {
                down(0, Offset(width * 0.8f, centerY))
                moveTo(0, Offset(width * 0.64f, centerY), 48)
                moveTo(0, Offset(width * 0.50f, centerY), 48)
            }
            reader.performTouchInput {
                down(1, Offset(width * 0.06f, centerY))
                if (primaryUpFirst) {
                    up(0)
                } else {
                    up(1)
                    up(0)
                }
            }
            val expected = if (primaryUpFirst) 1 else 2
            ui.waitUntil(8_000) { position.request == null && position.confirmedAnchor == ReadingAnchor(expected, 0) }
            if (primaryUpFirst) {
                // The page must already be confirmed while the palm is still down and stationary.
                reader.performTouchInput {
                    moveTo(1, Offset(width * 0.20f, centerY), 64)
                    up(1)
                }
                ui.waitForIdle()
                assertEquals(ReadingAnchor(expected, 0), position.confirmedAnchor)
            }
            assertEquals(startRevision + 1, position.inputRevision)
        }
    }
}
