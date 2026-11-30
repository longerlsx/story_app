package com.longerlsx.storyapp.feature.reader

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.longerlsx.storyapp.StoryApplication
import com.longerlsx.storyapp.feature.reader.tts.AndroidReaderTtsTextBoundaries
import com.longerlsx.storyapp.feature.reader.tts.ReaderTtsChineseFrontend
import com.longerlsx.storyapp.feature.reader.tts.ReaderTtsPreparedText
import com.longerlsx.storyapp.feature.reader.tts.ReaderTtsSegmenter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the same Android ICU adapter and bundled coverage table used by listening. */
@RunWith(AndroidJUnit4::class)
class ReaderTtsTextBoundariesTest {
    @Test
    fun androidWordBoundariesProtectAnOrdinaryChineseWordAtTheFortyCharacterTarget() {
        val text = "甲".repeat(39) + "阳光" + "乙".repeat(81)
        val segments = ReaderTtsSegmenter.segment(0, text, maxChunkChars = 80, targetChunkChars = 40,
            boundaries = AndroidReaderTtsTextBoundaries.analyze(text))
        assertEquals(text, segments.joinToString("") { it.spokenText })
        assertTrue("阳光不能在40字处被切成两段", segments.none { it.endCharOffset == 40 })
        assertTrue(segments.all { it.spokenText.codePointCount(0, it.spokenText.length) <= 80 })
    }

    @Test
    fun androidCharacterBoundariesKeepCombiningLettersAndJoinedEmojiWhole() {
        val text = "甲a\u0301👩‍💻乙"
        val boundaries = AndroidReaderTtsTextBoundaries.analyze(text)
        val segments = ReaderTtsSegmenter.segment(0, text, maxChunkChars = 1, boundaries = boundaries)
        assertEquals(listOf("甲", "a\u0301", "👩‍💻", "乙"), segments.map { it.spokenText })
        assertEquals(listOf(0 to 1, 1 to 3, 3 to 8, 8 to 9), segments.map { it.startCharOffset to it.endCharOffset })
        val resumed = ReaderTtsSegmenter.segment(0, text, startCharOffset = 5, boundaries = boundaries).single()
        assertEquals(3, resumed.startCharOffset)
        assertEquals("👩‍💻乙", resumed.spokenText)
    }

    @Test
    fun shippedCoverageAllowsSymbolsAndSkipsUnknownContentThroughTheFormalTextPath() {
        val context = ApplicationProvider.getApplicationContext<StoryApplication>()
        val supported = context.assets.open("ayato-guetlzy-v1/frontend/supported-codepoints.txt")
            .bufferedReader().useLines { lines -> lines.map { it.toInt(16) }.toSet() }
        val frontend = ReaderTtsChineseFrontend(supported)
        val text = "### 标题\n按#键，温度-3℃。\n👩‍💻𰻞β\n阳光照进房间。"
        val segments = ReaderTtsSegmenter.segment(0, text, maxChunkChars = 80, targetChunkChars = 40,
            boundaries = AndroidReaderTtsTextBoundaries.analyze(text))
        assertEquals(listOf(
            "标题。",
            "按井号键,温度负三摄氏度。",
            null,
            "阳光照进房间。",
        ), segments.map { (frontend.prepare(it) as? ReaderTtsPreparedText.Speech)?.text })
    }
}
