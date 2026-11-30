package com.longerlsx.storyapp.feature.reader.tts

import com.longerlsx.storyapp.core.model.Chapter
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderTtsChapterQueueTest {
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
