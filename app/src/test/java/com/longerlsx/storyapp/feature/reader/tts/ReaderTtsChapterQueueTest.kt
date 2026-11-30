package com.longerlsx.storyapp.feature.reader.tts

import com.longerlsx.storyapp.core.model.Chapter
import com.longerlsx.storyapp.data.reader.TextBlockRule
import com.longerlsx.storyapp.data.reader.TextProjection
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderTtsChapterQueueTest {
    @Test
    fun hiddenAdDoesNotChangeTheSourceCoordinatesOrConsumeRestorableFutureSpeech() = runTest {
        val raw = "甲句。广告。墨迹www.bqg.com干了。"
        suspend fun queue(rules: List<TextBlockRule>, start: Int = 0) = ReaderTtsChapterQueue.load(
            chapters(listOf(raw)), ReaderTextStartLocation(0, start),
            loadText = { raw }, rules = rules, segment = { index, text, offset ->
                ReaderTtsSegmenter.segment(index, text, startCharOffset = offset)
            })
        val cleaned = queue(listOf(TextBlockRule("广告。"), TextBlockRule("www.bqg.com"))).segments
        assertEquals(listOf("甲句。", "墨迹干了。"), cleaned.map { it.segment.spokenText })
        val first = cleaned.first().segment
        assertEquals(3, first.endCharOffset)
        assertEquals(ReaderTtsCharacterRange(19, 20), cleaned.last().segment.sourceRangeForSpokenRange(2, 3))
        val restored = queue(listOf(TextBlockRule("www.bqg.com")), first.endCharOffset)
        assertEquals(listOf("广告。", "墨迹干了。"), restored.segments.map { it.segment.spokenText })
    }

    @Test
    fun onlyChangingTheVisibleSourceOfTheCurrentUtteranceRequiresInterruptingIt() {
        val raw = "甲句。墨迹www.bqg.com干了。"
        val original = TextProjection(raw, emptyList())
        val hidden = TextProjection(raw, listOf(TextBlockRule("www.bqg.com")))
        val (first, second) = ReaderTtsSegmenter.segment(0, raw)
        assertTrue(ReaderTtsChapterQueue.retainsCurrent(first, original, hidden))
        assertTrue(ReaderTtsChapterQueue.retainsCurrent(first, hidden, original))
        assertFalse(ReaderTtsChapterQueue.retainsCurrent(second, original, hidden))
    }

    @Test
    fun allEmptyChaptersPreserveTheActualBookEndInsteadOfTheRequestedStart() = runTest {
        val texts = listOf("  ", "\n\t", "【】 -- **")
        val result = ReaderTtsChapterQueue.load(chapters(texts), ReaderTextStartLocation(0, 0),
            loadText = { texts[it] }, segment = { index, text, offset ->
                ReaderTtsSegmenter.segment(index, text, startCharOffset = offset)
            })

        assertTrue(result.segments.isEmpty())
        assertEquals(ReaderTtsScannedPosition(2, 8, "章2"), result.scannedThrough)
    }

    @Test
    fun aPlayableChapterKeepsItsTrailingSilentRangeAndDoesNotScanTheNextChapterEarly() = runTest {
        val texts = listOf("  ", "正文。\n【】", "下一章。")
        val loaded = mutableListOf<Int>()
        val result = ReaderTtsChapterQueue.load(chapters(texts), ReaderTextStartLocation(0, 0),
            loadText = { loaded += it; texts[it] }, segment = { index, text, offset ->
                ReaderTtsSegmenter.segment(index, text, startCharOffset = offset)
            })

        assertEquals(listOf(0, 1), loaded)
        assertEquals("正文。", result.segments.single().segment.spokenText)
        assertEquals(ReaderTtsScannedPosition(1, 6, "章1"), result.scannedThrough)
    }

    private fun chapters(texts: List<String>) = texts.mapIndexed { index, text ->
        Chapter("a", index, "章$index", 0, text.length, text.length)
    }
}
