package com.longerlsx.storyapp.feature.reader.tts

import org.junit.Assert.assertEquals
import org.junit.Test

class ReaderTtsChineseFrontendTest {
    @Test
    fun interjectionsUseTheInstalledPronunciationWithoutChangingTheirSourceRange() {
        val reader = frontend("恩母好。,")
        for ((text, expected) in listOf("嗯。" to "恩。", "呣。" to "母。", "嗯，好。" to "恩,好。")) {
            val original = segment(text)
            assertSpeech(expected, reader.prepare(original))
            assertEquals(ReaderTtsCharacterRange(17, 18), original.sourceRangeForSpokenRange(0, 1))
            assertEquals(text, original.spokenText)
        }
    }

    private fun frontend(characters: String) = ReaderTtsChineseFrontend(characters.codePoints().toArray().toSet())
    private fun segment(text: String) = ReaderTtsSegment(2, 17, 17 + text.length, text)
    private fun assertSpeech(expected: String, actual: ReaderTtsPreparedText) {
        assertEquals(expected, (actual as ReaderTtsPreparedText.Speech).text)
    }

    @Test
    fun hashKeyIsReadableWhileMarkdownHeadingMarkersAreSilent() {
        val text = "### 标题\n按#键。"
        assertSpeech("标题 按井号键。", frontend("标题按井号键。").prepare(segment(text)))
    }

    @Test
    fun restartingAtALiteralHashKeepsTheOriginalLinesDecorationClassification() {
        val source = ReaderTtsSegmenter.segment(0, "按 # 键。", startCharOffset = 2).single()
        assertEquals("# 键。", source.spokenText)
        assertEquals(2, source.startCharOffset)
        assertSpeech("井号 键。", frontend("井号键。").prepare(source))
    }

    @Test
    fun unfamiliarTextIsSkippedLocallyWithoutJoiningTheReadableWords() {
        assertSpeech("甲 乙。", frontend("甲乙。").prepare(segment("甲𰻞🙂β乙。")))
    }

    @Test
    fun punctuationAndUnknownContentAloneNeverBecomeSpeech() {
        assertEquals(ReaderTtsPreparedText.NoSpeech, frontend("。？！…").prepare(segment("。？！……🙂𰻞")))
    }

    @Test
    fun formalSegmentationPreparesARealChapterTailWithAStandaloneMiddleDot() {
        val text = "砰砰砰！\n大脑存放处.jpg[可怜]\n·"
        val sources = ReaderTtsSegmenter.segment(1, text, maxChunkChars = 40)
        assertEquals("砰砰砰！ 大脑存放处.j p g 可怜",
            sources.joinToString(" ") {
                (frontend("砰！大脑存放处.jpg可怜").prepare(it) as ReaderTtsPreparedText.Speech).text
            })
        assertEquals(18, sources.last().endCharOffset)
    }

    @Test
    fun asciiWordsAreLowercasedAndSeparatedForNativeSingleLetterLookup() {
        val characters = "abcdefghijklmnopqrstuvwxyz"
        assertSpeech(characters.toList().joinToString(" "), frontend(characters).prepare(segment(characters.uppercase())))
        assertSpeech("使用a i和c p u。", frontend("使用和。aicpu").prepare(segment("使用ai和CPU。")))
    }

    @Test
    fun quotesBracketsAndWhitespaceAreExplicitlyNormalizedWithoutRemovingWords() {
        assertSpeech("他说, a i 可以。", frontend("他说,可以。ai").prepare(segment("他说：“AI”\n（可以）。")))
    }

    @Test
    fun unknownReadableCharacterOnlyRemovesItsOwnSourceContent() {
        val source = segment("山𰻞风。")
        assertSpeech("山 风。", frontend("山。风").prepare(source))
        assertEquals("山𰻞风。", source.spokenText)
        assertEquals(ReaderTtsCharacterRange(18, 20), source.sourceRangeForSpokenRange(1, 3))
    }

    @Test
    fun codePointCoverageSupportsSupplementaryCharactersAndNeverChangesSourceCoordinates() {
        val source = segment("山𠀀风。")
        assertSpeech("山𠀀风。", frontend("山𠀀风。").prepare(source))
        assertEquals(ReaderTtsCharacterRange(18, 20), source.sourceRangeForSpokenRange(1, 3))
        assertEquals("山𠀀风。", source.spokenText)
    }

    @Test
    fun numberExpansionUsesTheSameNonBlockingCoveragePolicy() {
        assertSpeech("温度负五度。", frontend("温度负五。").prepare(segment("温度-5度。")))
        assertSpeech("温度 五度。", frontend("温度五。").prepare(segment("温度-5度。")))
    }

    @Test
    fun knownOperatorsAndUnitsKeepTheirMeaningAfterNumberExpansion() {
        assertSpeech("负三摄氏度,三乘四等于十二。",
            frontend("负三摄氏度乘四等于十二,。").prepare(segment("-3℃，3×4=12。")))
    }

    @Test
    fun attachedMarksKeepReadableBasesAndUnknownEmojiRunsDoNotLeakJoiners() {
        assertSpeech("字a b 乙。", frontend("字ab乙。").prepare(segment("字\uFE0FA\u0301B👩🏽‍💻👨‍👩‍👧‍👦乙。")))
        assertEquals(ReaderTtsPreparedText.NoSpeech, frontend("字").prepare(segment("\uFE0F\u200D\u0301")))
    }

    @Test
    fun unknownSeparatorsDoNotJoinDigitsIntoANewQuantityOrLettersIntoAWord() {
        assertSpeech("十二 三十四,a b", frontend("十二三十四ab,").prepare(segment("12♜34，A♜B")))
    }

    @Test
    fun repeatedPunctuationUsesOneNativeBoundaryAndKeepsQuestionIntonation() {
        assertSpeech("回来？真的。", frontend("回来真的？。！,").prepare(segment("回来？！……真的。")))
    }

    @Test
    fun compatibleLatinLettersUseExplicitLetterNamesWithoutGuessingOtherScripts() {
        val source = segment("ＡⒷ𝐂éﬂβА。")
        assertSpeech("a b c e f l。", frontend("abcefl。").prepare(source))
        assertEquals("ＡⒷ𝐂éﬂβА。", source.spokenText)
        assertEquals(ReaderTtsCharacterRange(19, 21), source.sourceRangeForSpokenRange(2, 4))
    }

    @Test
    fun theSameTextKeepsItsParagraphClauseAndForcedBoundaryMeanings() {
        val frontend = frontend("前句。？！,")
        val source = segment("前句")
        assertSpeech("前句", frontend.prepare(source))
        assertSpeech("前句,", frontend.prepare(source.copy(endBoundary = ReaderTtsEndBoundary.CLAUSE)))
        assertSpeech("前句。", frontend.prepare(source.copy(endBoundary = ReaderTtsEndBoundary.PARAGRAPH)))
        assertSpeech("前句？", frontend.prepare(segment("前句？！……").copy(endBoundary = ReaderTtsEndBoundary.PARAGRAPH)))
        assertSpeech("前句,", frontend.prepare(segment("前句——").copy(endBoundary = ReaderTtsEndBoundary.CLAUSE)))
    }

    @Test
    fun everyOutputCharacterStillBelongsToTheFinalModelCoverageOrWhitespace() {
        val supported = "正文ab井号。,".codePoints().toArray().toSet()
        val result = ReaderTtsChineseFrontend(supported).prepare(segment("正文#ＡⒷ℃♜：……")) as ReaderTtsPreparedText.Speech
        assertEquals("正文井号a b,", result.text)
        org.junit.Assert.assertTrue(result.text.codePoints().allMatch { it in supported || Character.isWhitespace(it) })
    }

    @Test
    fun modelUnitsKeepWeakClauseAndSentenceMeaningsBeforePunctuationFolding() {
        val result = frontend("甲乙丙丁戊,。？！").prepare(segment("甲，乙；丙……丁——戊？！")) as ReaderTtsPreparedText.Speech
        assertEquals(listOf(
            ReaderTtsSpeechUnit("甲,", ReaderTtsEndBoundary.WEAK),
            ReaderTtsSpeechUnit("乙,", ReaderTtsEndBoundary.CLAUSE),
            ReaderTtsSpeechUnit("丙,", ReaderTtsEndBoundary.CLAUSE),
            ReaderTtsSpeechUnit("丁,", ReaderTtsEndBoundary.CLAUSE),
            ReaderTtsSpeechUnit("戊？", ReaderTtsEndBoundary.SENTENCE),
        ), result.units)
    }

    @Test
    fun punctuationOnlyRunsNeverCreateUnitsAndTheLastSpeechReceivesTheParagraphBoundary() {
        val result = frontend("甲乙,。？！").prepare(segment("……甲，🙂；乙？！……")
            .copy(endBoundary = ReaderTtsEndBoundary.PARAGRAPH)) as ReaderTtsPreparedText.Speech
        assertEquals(listOf(
            ReaderTtsSpeechUnit("甲,", ReaderTtsEndBoundary.CLAUSE),
            ReaderTtsSpeechUnit("乙？", ReaderTtsEndBoundary.PARAGRAPH),
        ), result.units)
    }

    @Test
    fun asciiEllipsesRetainClauseMeaningWhileDecimalsExpandBeforeUnitSplitting() {
        val result = frontend("甲乙三点一四,。").prepare(segment("甲...3.14。乙")) as ReaderTtsPreparedText.Speech
        assertEquals(listOf(
            ReaderTtsSpeechUnit("甲,", ReaderTtsEndBoundary.CLAUSE),
            ReaderTtsSpeechUnit("三点一四。", ReaderTtsEndBoundary.SENTENCE),
            ReaderTtsSpeechUnit("乙", ReaderTtsEndBoundary.NONE),
        ), result.units)
    }

    @Test
    fun asciiEllipsesBetweenQuantitiesDoNotTurnIntoADecimalCompound() {
        val result = frontend("三十四,").prepare(segment("3...14")) as ReaderTtsPreparedText.Speech
        assertEquals(listOf(
            ReaderTtsSpeechUnit("三,", ReaderTtsEndBoundary.CLAUSE),
            ReaderTtsSpeechUnit("十四", ReaderTtsEndBoundary.NONE),
        ), result.units)
    }
}
