package com.longerlsx.storyapp.feature.reader.tts

import com.longerlsx.storyapp.data.book.ChapterParser
import com.longerlsx.storyapp.data.book.TextContentLoader
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Cheap text-only coverage of the same local corpus used by the import regressions. */
class ReaderTtsExternalCorpusTest {
    @Test
    fun importedNovelsAlwaysAdvanceAndOnlySendSupportedSpeechToTheModel() {
        val corpus = File("/Users/longshengxi/Downloads/小说测试集")
        val coverage = listOf(File("../.local-tts/assets/piper-zh-cn-aishell3-v1/supported-codepoints.txt"),
            File(".local-tts/assets/piper-zh-cn-aishell3-v1/supported-codepoints.txt")).firstOrNull { it.isFile }
        assumeTrue("Local novels and bundled lexicon are required", corpus.isDirectory && coverage != null)
        val supported = requireNotNull(coverage).readLines().map { it.toInt(16) }.toSet()
        val frontend = ReaderTtsChineseFrontend(supported)
        val files = corpus.walkTopDown().filter { it.isFile && it.extension.equals("txt", true) }.toList()
        assumeTrue(files.isNotEmpty())
        var segmentCount = 0
        var chapterCount = 0
        for (file in files) {
            val source = TextContentLoader().loadNormalizedText(file).normalizedText
            for ((index, chapter) in ChapterParser.parse(source).withIndex()) {
                chapterCount++
                val segments = ReaderTtsSegmenter.segment(index, chapter.content, maxChunkChars = 80, targetChunkChars = 40)
                var consumed = 0
                for (segment in segments) {
                    assertTrue("${file.name}: overlapping or empty source range", segment.startCharOffset >= consumed &&
                        segment.endCharOffset > segment.startCharOffset && segment.endCharOffset <= chapter.content.length)
                    val gap = chapter.content.substring(consumed, segment.startCharOffset)
                    assertTrue("${file.name}: a readable source range was discarded: $gap",
                        frontend.prepare(ReaderTtsSegment(index, consumed, segment.startCharOffset, gap)) == ReaderTtsPreparedText.NoSpeech)
                    assertTrue("${file.name}: broken UTF-16 source mapping", segment.spokenCharSourceRanges.size == segment.spokenText.length &&
                        segment.spokenCharSourceRanges.all { it.startCharOffset >= segment.startCharOffset &&
                            it.endCharOffset <= segment.endCharOffset && it.endCharOffset > it.startCharOffset })
                    val prepared = frontend.prepare(segment)
                    if (prepared is ReaderTtsPreparedText.Speech) {
                        assertTrue("${file.name}: unsupported model input", prepared.text.codePoints().allMatch {
                            it in supported || Character.isWhitespace(it)
                        })
                        assertTrue("${file.name}: speech disappeared before synthesis", prepared.units.isNotEmpty())
                    }
                    consumed = segment.endCharOffset
                    segmentCount++
                }
                val tail = chapter.content.substring(consumed)
                assertTrue("${file.name}: readable chapter tail was discarded",
                    frontend.prepare(ReaderTtsSegment(index, consumed, chapter.content.length, tail)) == ReaderTtsPreparedText.NoSpeech)
            }
        }
        println("TTS corpus preflight: ${files.size} books, $chapterCount chapters, $segmentCount source units; no synthesis")
    }
}
