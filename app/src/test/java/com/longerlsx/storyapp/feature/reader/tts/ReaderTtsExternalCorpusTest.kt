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
        val requestedCorpus = System.getenv("STORY_TTS_CORPUS")
        val corpus = File(requestedCorpus ?: "/Users/longshengxi/Downloads/小说测试集")
        val coverage = listOf(File("../.local-tts/ayato/assets/ayato-guetlzy-v1/frontend/supported-codepoints.txt"),
            File(".local-tts/ayato/assets/ayato-guetlzy-v1/frontend/supported-codepoints.txt")).firstOrNull { it.isFile }
        if (requestedCorpus != null) assertTrue("Requested corpus does not exist: $corpus", corpus.exists())
        assumeTrue("Local novels and bundled lexicon are required", corpus.exists() && coverage != null)
        val supported = requireNotNull(coverage).readLines().map { it.toInt(16) }.toSet()
        val frontend = ReaderTtsChineseFrontend(supported)
        val files = if (corpus.isFile) listOf(corpus) else
            corpus.walkTopDown().filter { it.isFile && it.extension.equals("txt", true) }.toList()
        assumeTrue(files.isNotEmpty())
        var segmentCount = 0
        var chapterCount = 0
        var longestSource = 0
        var longestPreparedUnit = 0
        var noSpeechCount = 0
        val report = System.getenv("STORY_TTS_REPORT")?.let(::File)
        val candidates = mutableMapOf<String, Pair<Int, String>>()
        fun candidate(kind: String, score: Int, description: String) {
            if (score > (candidates[kind]?.first ?: -1)) candidates[kind] = score to description
        }
        for (file in files) {
            val loaded = TextContentLoader().loadNormalizedText(file)
            val source = loaded.normalizedText
            println("TTS input: ${file.name}; charset=${loaded.charsetName}; normalizedUtf16=${source.length}")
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
                    longestSource = maxOf(longestSource, segment.spokenText.codePointCount(0, segment.spokenText.length))
                    if (prepared is ReaderTtsPreparedText.Speech) {
                        assertTrue("${file.name}: unsupported model input", prepared.text.codePoints().allMatch {
                            it in supported || Character.isWhitespace(it)
                        })
                        assertTrue("${file.name}: speech disappeared before synthesis", prepared.units.isNotEmpty())
                        val unitLength = prepared.units.maxOf { it.text.codePointCount(0, it.text.length) }
                        longestPreparedUnit = maxOf(longestPreparedUnit, unitLength)
                        if (report != null) {
                            val location = "file=${file.name}; chapterIndex=$index; title=${chapter.title}; " +
                                "sourceRange=${segment.startCharOffset}..${segment.endCharOffset}; boundary=${segment.endBoundary}"
                            val details = "$location\nsource=${chapter.content.substring(segment.startCharOffset, segment.endCharOffset)}" +
                                "\nprepared=${prepared.text}\nunits=${prepared.units}\n"
                            candidate("longestPreparedUnit", unitLength, details)
                            candidate("mostLetters", segment.spokenText.count { it in 'a'..'z' || it in 'A'..'Z' }, details)
                            candidate("mostDigits", segment.spokenText.count(Char::isDigit), details)
                            candidate("mostSemanticUnits", prepared.units.size, details)
                            if ('→' in segment.spokenText) candidate("arrow", 1, details)
                            if ('%' in segment.spokenText || '％' in segment.spokenText) candidate("percentage", 1, details)
                        }
                    } else {
                        noSpeechCount++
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
        println("TTS bounds: longestSource=$longestSource; longestPreparedUnit=$longestPreparedUnit; noSpeech=$noSpeechCount")
        report?.apply {
            parentFile?.mkdirs()
            writeText(candidates.entries.joinToString("\n") { (kind, item) -> "$kind score=${item.first}\n${item.second}" })
        }
    }
}
