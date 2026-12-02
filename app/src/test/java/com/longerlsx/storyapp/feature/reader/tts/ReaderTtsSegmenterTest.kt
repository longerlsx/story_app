package com.longerlsx.storyapp.feature.reader.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderTtsSegmenterTest {
    @Test
    fun onlyWholeAdjacentShortReplyParagraphsUseTheShorterEnding() {
        fun flags(text: String, start: Int = 0) = ReaderTtsSegmenter.segment(0, text, startCharOffset = start)
            .map { it.shortReplyPause }
        assertEquals(listOf(true, true, false), flags("“嗯，好。”\n行，走吧。\n真的吗？"))
        assertEquals(listOf(false, false, false), flags("好。\n路上经过的人。\n嗯。"))
        assertEquals(listOf(false, false, false), flags("他说。好。\n走。"))
        assertEquals(listOf(false, false), flags("长段里面最后一句。\n走。", 5))
        for (ineligible in listOf("……", "嗯……", "好—", "A。", "2。")) {
            assertEquals(false, flags("好。\n" + ineligible + "\n走。").first())
        }
    }


    @Test
    fun paragraphBreaksRemainSpeechBoundariesEvenWhenTheTextIsShort() {
        val segments = ReaderTtsSegmenter.segment(0, "甲。\n乙。")
        assertEquals(listOf("甲。", "乙。"), segments.map { it.spokenText })
        assertEquals(listOf(0 to 2, 3 to 5), segments.map { it.startCharOffset to it.endCharOffset })
    }

    @Test
    fun dashesAndEllipsesRemainAvailableToTheSharedPunctuationPolicy() {
        assertEquals("甲——乙……丙。", ReaderTtsSegmenter.segment(0, "甲——乙……丙。").single().spokenText)
    }

    @Test
    fun middleDotSeparatesNamesAndStandaloneMarkersNeverBecomeSpeechUnits() {
        val name = ReaderTtsSegmenter.segment(0, "伊万·彼得。").single()
        assertEquals("伊万 彼得。", name.spokenText)
        assertEquals(ReaderTtsCharacterRange(2, 3), name.sourceRangeForSpokenRange(2, 3))
        val bounded = ReaderTtsSegmenter.segment(0, "甲·乙", maxChunkChars = 1)
        assertEquals(listOf("甲", "乙"), bounded.map { it.spokenText })
        assertEquals(listOf(0 to 1, 2 to 3), bounded.map { it.startCharOffset to it.endCharOffset })
    }

    @Test
    fun splitsTextIntoSentenceChunksWithoutBreakingWords() {
        val segments = ReaderTtsSegmenter.segment(
            chapterIndex = 4,
            text = "Hello world. This is a test. Keep going.",
            maxChunkChars = 30,
        )

        assertEquals(listOf("Hello world.", "This is a test.", "Keep going."), segments.map { it.spokenText })
    }

    @Test
    fun preservesChapterIndexAndCharacterOffsets() {
        val segments = ReaderTtsSegmenter.segment(
            chapterIndex = 7,
            text = "Alpha. Beta.",
            maxChunkChars = 6,
        )

        assertEquals(listOf(7, 7), segments.map { it.chapterIndex })
        assertEquals(listOf(0 to 6, 7 to 12), segments.map { it.startCharOffset to it.endCharOffset })
        assertEquals(listOf("Alpha.", "Beta."), segments.map { it.spokenText })
    }

    @Test
    fun splitsAnUnpunctuatedLongSentenceIntoBoundedChunksWithoutLosingText() {
        val segments = ReaderTtsSegmenter.segment(
            chapterIndex = 9,
            text = "天地玄黄宇宙洪荒日月盈昃辰宿列张",
            maxChunkChars = 6,
        )

        assertEquals(listOf("天地玄黄宇宙", "洪荒日月盈昃", "辰宿列张"), segments.map { it.spokenText })
        assertEquals(listOf(0 to 6, 6 to 12, 12 to 16), segments.map { it.startCharOffset to it.endCharOffset })
    }

    @Test
    fun defaultChunksStayShortEvenWhenTheChapterHasNoSentenceTerminators() {
        val text = "正文".repeat(101)
        val segments = ReaderTtsSegmenter.segment(chapterIndex = 1, text = text)

        assertTrue(segments.all { it.spokenText.codePointCount(0, it.spokenText.length) <= 80 })
        assertEquals(text, segments.joinToString("") { it.spokenText })
    }

    @Test
    fun aOneCharacterLimitKeepsSupplementaryCharactersWholeAndSourceOffsetsInUtf16() {
        val segments = ReaderTtsSegmenter.segment(
            chapterIndex = 2,
            text = "甲😀乙𠀀丙",
            maxChunkChars = 1,
        )

        assertEquals(listOf("甲", "😀", "乙", "𠀀", "丙"), segments.map { it.spokenText })
        assertEquals(listOf(0 to 1, 1 to 3, 3 to 4, 4 to 6, 6 to 7), segments.map { it.startCharOffset to it.endCharOffset })
    }

    @Test
    fun decimalNumbersAreNeitherSplitAtThePointNorRewrittenWithAnInsertedSpace() {
        val segments = ReaderTtsSegmenter.segment(
            chapterIndex = 0,
            text = "价格12.5元，重量3.14千克。",
            maxChunkChars = 10,
        )

        assertEquals(listOf("价格12.5元，", "重量3.14千克。"), segments.map { it.spokenText })
    }

    @Test
    fun anOrdinaryNumberMovesTogetherToTheNextChunkWhenItFits() {
        val segments = ReaderTtsSegmenter.segment(
            chapterIndex = 0,
            text = "共有12345件物品",
            maxChunkChars = 6,
        )

        assertEquals(listOf("共有", "12345件", "物品"), segments.map { it.spokenText })
    }

    @Test
    fun negativeNumbersModelsAndDatesKeepTheirMeaningfulSeparators() {
        val segment = ReaderTtsSegmenter.segment(
            chapterIndex = 0,
            text = "温度-12.5度，型号X-100，日期2026-10-22。",
        ).single()

        assertEquals("温度-12.5度，型号X-100，日期2026-10-22。", segment.spokenText)
        assertEquals(ReaderTtsCharacterRange(2, 7), segment.sourceRangeForSpokenRange(2, 7))
        assertEquals(ReaderTtsCharacterRange(12, 17), segment.sourceRangeForSpokenRange(12, 17))
    }

    @Test
    fun aCompoundCrossingTheEightyCharacterBoundaryMovesTogether() {
        val prefix = "甲".repeat(77)
        val examples = listOf("-12.5", "X-100", "2026-10-22", "09:05", "1,234")

        examples.forEach { token ->
            val segments = ReaderTtsSegmenter.segment(0, prefix + token + "乙")

            assertEquals(token, listOf(prefix, token + "乙"), segments.map { it.spokenText })
            assertEquals(token, listOf(0 to 77, 77 to (78 + token.length)),
                segments.map { it.startCharOffset to it.endCharOffset })
        }
    }

    @Test
    fun aCompoundEndingExactlyAtTheLimitDoesNotForceAnExtraSplit() {
        val text = "甲".repeat(75) + "X-100" + "乙"
        val segments = ReaderTtsSegmenter.segment(0, text)

        assertEquals(listOf("甲".repeat(75) + "X-100", "乙"), segments.map { it.spokenText })
        assertEquals(listOf(0 to 80, 80 to 81), segments.map { it.startCharOffset to it.endCharOffset })
    }

    @Test
    fun aOneCharacterLimitKeepsSignsAndSeparatorsWithoutLosingSourceCharacters() {
        val segments = ReaderTtsSegmenter.segment(0, "-3X-10", maxChunkChars = 1)

        assertEquals(listOf("-", "3", "X", "-", "1", "0"), segments.map { it.spokenText })
        assertEquals(listOf(0 to 1, 1 to 2, 2 to 3, 3 to 4, 4 to 5, 5 to 6),
            segments.map { it.startCharOffset to it.endCharOffset })
    }

    @Test
    fun restartingAtAModelSeparatorDoesNotDropItOrRereadTheModelPrefix() {
        val segment = ReaderTtsSegmenter.segment(0, "前文X-100型", startCharOffset = 3).single()

        assertEquals("-100型", segment.spokenText)
        assertEquals(3, segment.startCharOffset)
        assertEquals(8, segment.endCharOffset)
        assertEquals(ReaderTtsCharacterRange(3, 4), segment.sourceRangeForSpokenRange(0, 1))
    }

    @Test
    fun aLongModelStaysBoundedAndDoesNotLoseItsHyphen() {
        val text = "X-" + "1".repeat(81)
        val segments = ReaderTtsSegmenter.segment(0, text)

        assertEquals(listOf("X-" + "1".repeat(78), "111"), segments.map { it.spokenText })
        assertEquals(listOf(0 to 80, 80 to 83), segments.map { it.startCharOffset to it.endCharOffset })
    }

    @Test
    fun fullWidthModelCharactersFoldWithoutChangingSourcePositions() {
        val segment = ReaderTtsSegmenter.segment(0, "型号Ｘ－１００，温度－１２．５度。").single()

        assertEquals("型号X-100，温度-12.5度。", segment.spokenText)
        assertEquals(ReaderTtsCharacterRange(2, 7), segment.sourceRangeForSpokenRange(2, 7))
        assertEquals(ReaderTtsCharacterRange(10, 15), segment.sourceRangeForSpokenRange(10, 15))
    }

    @Test
    fun aSupplementaryCharacterBeforeAModelKeepsUnicodeLimitAndUtf16Offsets() {
        val prefix = "甲".repeat(76) + "😀"
        val segments = ReaderTtsSegmenter.segment(0, prefix + "X-123乙")

        assertEquals(listOf(prefix, "X-123乙"), segments.map { it.spokenText })
        assertEquals(listOf(0 to 78, 78 to 84), segments.map { it.startCharOffset to it.endCharOffset })
        assertEquals(ReaderTtsCharacterRange(76, 78), segments.first().sourceRangeForSpokenRange(76, 77))
        assertEquals(ReaderTtsCharacterRange(78, 83), segments.last().sourceRangeForSpokenRange(0, 5))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsAnImpossibleChunkLimitInsteadOfLoopingOrProducingUnboundedChunks() {
        ReaderTtsSegmenter.segment(chapterIndex = 0, text = "正文", maxChunkChars = 0)
    }

    @Test
    fun keepsLiteralSymbolsForTheFrontendWithoutChangingOffsets() {
        val text = "【标题】 - 第一段*内容。"
        val segments = ReaderTtsSegmenter.segment(
            chapterIndex = 3,
            text = text,
            maxChunkChars = 80,
        )

        assertEquals(1, segments.size)
        assertEquals("标题 - 第一段*内容。", segments.single().spokenText)
        assertEquals(0, segments.single().startCharOffset)
        assertEquals(text.length, segments.single().endCharOffset)
    }

    @Test
    fun callbackRangesMapToSourceAfterCollapsedWhitespaceAndRemovedSymbols() {
        val segments = ReaderTtsSegmenter.segment(
            chapterIndex = 3,
            text = "【你好】 \t世界。\n 下一句！",
        )
        val segment = segments.first()

        assertEquals(listOf("你好 世界。", "下一句！"), segments.map { it.spokenText })
        assertEquals(ReaderTtsCharacterRange(1, 3), segment.sourceRangeForSpokenRange(0, 2))
        assertEquals(ReaderTtsCharacterRange(3, 6), segment.sourceRangeForSpokenRange(2, 3))
        assertEquals(ReaderTtsCharacterRange(6, 8), segment.sourceRangeForSpokenRange(3, 5))
        assertEquals(ReaderTtsCharacterRange(11, 15), segments.last().sourceRangeForSpokenRange(0, 4))
    }

    @Test
    fun callbackEndingInsideASurrogatePairStillMapsTheWholeSourceCharacter() {
        val segment = ReaderTtsSegmenter.segment(chapterIndex = 3, text = "【😀】乙").single()

        assertEquals("😀 乙", segment.spokenText)
        assertEquals(ReaderTtsCharacterRange(1, 3), segment.sourceRangeForSpokenRange(0, 1))
        assertEquals(ReaderTtsCharacterRange(1, 3), segment.sourceRangeForSpokenRange(1, 2))
        assertEquals(ReaderTtsCharacterRange(4, 5), segment.sourceRangeForSpokenRange(3, 4))
    }

    @Test
    fun manuallyConstructedSegmentsKeepLegacyOffsetMappingAndClampCallbacks() {
        val segment = ReaderTtsSegment(2, 10, 14, "甲乙丙丁")

        assertEquals(ReaderTtsCharacterRange(11, 13), segment.sourceRangeForSpokenRange(1, 3))
        assertEquals(ReaderTtsCharacterRange(10, 14), segment.sourceRangeForSpokenRange(-10, 100))
    }

    @Test
    fun emptyAndDecorationOnlyTextDoesNotCreateSilentPlaybackSegments() {
        assertEquals(emptyList<ReaderTtsSegment>(), ReaderTtsSegmenter.segment(0, " \n\t "))
        assertEquals(emptyList<ReaderTtsSegment>(), ReaderTtsSegmenter.segment(0, "【】 -- **"))
    }

    @Test
    fun restartingInsideAChapterPreservesAbsoluteOffsetsThroughSpeechNormalization() {
        val segments = ReaderTtsSegmenter.segment(
            chapterIndex = 4,
            text = "前文。新的【段落】  \t正文。",
            startCharOffset = 4,
        )

        assertEquals(1, segments.size)
        val segment = segments.single()
        assertEquals("的 段落 正文。", segment.spokenText)
        assertEquals(4, segment.startCharOffset)
        assertEquals(15, segment.endCharOffset)
        assertEquals(ReaderTtsCharacterRange(6, 8), segment.sourceRangeForSpokenRange(2, 4))
        assertEquals(ReaderTtsCharacterRange(12, 14), segment.sourceRangeForSpokenRange(5, 7))
    }

    @Test
    fun restartingAtTheLowSurrogateIncludesTheWholeCharacter() {
        val segments = ReaderTtsSegmenter.segment(
            chapterIndex = 4,
            text = "前😀正文。",
            startCharOffset = 2,
        )

        assertEquals(1, segments.size)
        val segment = segments.single()
        assertEquals("😀正文。", segment.spokenText)
        assertEquals(1, segment.startCharOffset)
        assertEquals(ReaderTtsCharacterRange(1, 3), segment.sourceRangeForSpokenRange(0, 2))
    }

    @Test
    fun restartingAtOrBeyondChapterEndDoesNotRepeatTheChapter() {
        assertEquals(emptyList<ReaderTtsSegment>(), ReaderTtsSegmenter.segment(0, "正文。", startCharOffset = 3))
        assertEquals(emptyList<ReaderTtsSegment>(), ReaderTtsSegmenter.segment(0, "正文。", startCharOffset = 100))
    }

    @Test
    fun aNumericRangeCrossingFortyCharactersMovesTogetherAfterASupplementaryCharacter() {
        val prefix = "甲".repeat(37) + "😀"
        val segments = ReaderTtsSegmenter.segment(0, prefix + "12~34乙", maxChunkChars = 40)

        assertEquals(listOf(prefix, "12~34乙"), segments.map { it.spokenText })
        assertEquals(listOf(0 to 39, 39 to 45),
            segments.map { it.startCharOffset to it.endCharOffset })
        assertEquals(ReaderTtsCharacterRange(41, 42), segments.last().sourceRangeForSpokenRange(2, 3))
    }

    @Test
    fun widthVariantRangesKeepTheirSourceMappingAtAndAcrossTheEightyCharacterLimit() {
        for (separator in listOf("~", "～", "〜")) {
            val crossing = ReaderTtsSegmenter.segment(0, "甲".repeat(78) + "12" + separator + "34乙")
            assertEquals(listOf("甲".repeat(78), "12~34乙"), crossing.map { it.spokenText })
            assertEquals(listOf(0 to 78, 78 to 84),
                crossing.map { it.startCharOffset to it.endCharOffset })
            assertEquals(ReaderTtsCharacterRange(80, 81), crossing.last().sourceRangeForSpokenRange(2, 3))

            val exact = ReaderTtsSegmenter.segment(0, "甲".repeat(75) + "12" + separator + "34乙")
            assertEquals(listOf("甲".repeat(75) + "12~34", "乙"), exact.map { it.spokenText })
            assertEquals(listOf(0 to 80, 80 to 81), exact.map { it.startCharOffset to it.endCharOffset })
        }
    }

    @Test
    fun decorativeTildesSeparateTextAndNeverBecomeStandaloneSpeech() {
        val segment = ReaderTtsSegmenter.segment(0, "~甲～乙〜").single()

        assertEquals("甲 乙", segment.spokenText)
        assertEquals(ReaderTtsCharacterRange(1, 2), segment.sourceRangeForSpokenRange(0, 1))
        assertEquals(ReaderTtsCharacterRange(2, 3), segment.sourceRangeForSpokenRange(1, 2))
        assertEquals(ReaderTtsCharacterRange(3, 4), segment.sourceRangeForSpokenRange(2, 3))
        assertEquals(emptyList<ReaderTtsSegment>(), ReaderTtsSegmenter.segment(0, "~ ～ 〜"))
    }

    @Test
    fun spacesInsideARangeAreNotPreferredSplitPointsAndStillMapToOriginalWhitespace() {
        val prefix = "甲".repeat(36)
        val segments = ReaderTtsSegmenter.segment(0, prefix + "12  ~ \t34乙", maxChunkChars = 40)

        assertEquals(listOf(prefix, "12 ~ 34乙"), segments.map { it.spokenText })
        assertEquals(listOf(0 to 36, 36 to 46),
            segments.map { it.startCharOffset to it.endCharOffset })
        assertEquals(ReaderTtsCharacterRange(38, 40), segments.last().sourceRangeForSpokenRange(2, 3))
        assertEquals(ReaderTtsCharacterRange(40, 41), segments.last().sourceRangeForSpokenRange(3, 4))
        assertEquals(ReaderTtsCharacterRange(41, 43), segments.last().sourceRangeForSpokenRange(4, 5))
    }

    @Test
    fun aNaturalSentenceCrossesTheTargetWithoutCuttingItsFinalChineseWord() {
        val first = "甲".repeat(39) + "阳光。"
        val segments = ReaderTtsSegmenter.segment(0, first + "下句。", maxChunkChars = 80, targetChunkChars = 40)
        assertEquals(listOf(first, "下句。"), segments.map { it.spokenText })
        assertEquals(42, segments.first().endCharOffset)
        assertEquals(ReaderTtsEndBoundary.SENTENCE, segments.first().endBoundary)
    }

    @Test
    fun aLongSentenceUsesChineseWordBoundariesAtTheTargetAndHardLimit() {
        for ((prefixSize, target) in listOf(39 to 40, 79 to 80)) {
            val prefix = "甲".repeat(prefixSize)
            val text = prefix + "阳光" + "乙".repeat(81)
            val boundaries = ReaderTtsTextBoundaries.codePoints(text).copy(
                wordEnds = intArrayOf(prefixSize, prefixSize + 2, text.length),
            )
            val segments = ReaderTtsSegmenter.segment(0, text, maxChunkChars = 80,
                targetChunkChars = target, boundaries = boundaries)
            assertEquals(prefix, segments.first().spokenText)
            assertEquals(text, segments.joinToString("") { it.spokenText })
            assertTrue(segments.none { it.endCharOffset == prefixSize + 1 })
            assertTrue(segments.all { it.spokenText.codePointCount(0, it.spokenText.length) <= 80 })
        }
    }

    @Test
    fun aLongSentenceChoosesANearbyClauseAndKeepsItsBoundaryMeaning() {
        val first = "甲".repeat(35) + "，"
        val segments = ReaderTtsSegmenter.segment(0, first + "乙".repeat(60) + "。",
            maxChunkChars = 80, targetChunkChars = 40)
        assertEquals(first, segments.first().spokenText)
        assertEquals(ReaderTtsEndBoundary.WEAK, segments.first().endBoundary)
    }

    @Test
    fun closingQuotesAndPunctuationRunsStayWithTheirSentenceBeforeTheParagraph() {
        val segments = ReaderTtsSegmenter.segment(0, "他说：“回来？！”\n然后离开。",
            maxChunkChars = 80, targetChunkChars = 40)
        assertEquals(listOf("他说：“回来？！”", "然后离开。"), segments.map { it.spokenText })
        assertEquals(ReaderTtsEndBoundary.PARAGRAPH, segments.first().endBoundary)
        assertEquals(9, segments.first().endCharOffset)
    }

    @Test
    fun headingMarkersAreSilentWithoutDiscardingLiteralHashesOnTheFollowingLine() {
        val segments = ReaderTtsSegmenter.segment(0, "### 标题\n按#键。")
        assertEquals(listOf("标题", "按#键。"), segments.map { it.spokenText })
        assertEquals(ReaderTtsCharacterRange(4, 6), segments.first().sourceRangeForSpokenRange(0, 2))
        assertEquals(ReaderTtsEndBoundary.PARAGRAPH, segments.first().endBoundary)
    }

    @Test
    fun asciiEllipsesAreClausesButASinglePeriodBeforeChineseEndsTheSentence() {
        val segments = ReaderTtsSegmenter.segment(0, "甲...乙.丙。")
        assertEquals(listOf("甲...乙.", "丙。"), segments.map { it.spokenText })
        assertEquals(ReaderTtsEndBoundary.SENTENCE, segments.first().endBoundary)
        val ellipsis = ReaderTtsSegmenter.segment(0, "甲...乙", maxChunkChars = 4).first()
        assertEquals("甲...", ellipsis.spokenText)
        assertEquals(ReaderTtsEndBoundary.CLAUSE, ellipsis.endBoundary)
    }

    @Test
    fun unicodeParagraphSeparatorsKeepParagraphAndHeadingMeanings() {
        val segments = ReaderTtsSegmenter.segment(0, "前文\u2028### 标题\u2029正文。")
        assertEquals(listOf("前文", "标题", "正文。"), segments.map { it.spokenText })
        assertEquals(listOf(ReaderTtsEndBoundary.PARAGRAPH, ReaderTtsEndBoundary.PARAGRAPH,
            ReaderTtsEndBoundary.SENTENCE), segments.map { it.endBoundary })
        assertEquals(ReaderTtsCharacterRange(7, 9), segments[1].sourceRangeForSpokenRange(0, 2))
    }

    @Test
    fun suppliedCharacterClustersAreNeverSplitEvenWhenOneExceedsTheBound() {
        val text = "甲a\u0301乙"
        val boundaries = ReaderTtsTextBoundaries(intArrayOf(1, 3, 4), intArrayOf(1, 3, 4))
        val segments = ReaderTtsSegmenter.segment(0, text, maxChunkChars = 1, boundaries = boundaries)
        assertEquals(listOf("甲", "a\u0301", "乙"), segments.map { it.spokenText })
        assertEquals(listOf(0 to 1, 1 to 3, 3 to 4), segments.map { it.startCharOffset to it.endCharOffset })
        val resumed = ReaderTtsSegmenter.segment(0, text, startCharOffset = 2, boundaries = boundaries).single()
        assertEquals(1, resumed.startCharOffset)
        assertEquals("a\u0301乙", resumed.spokenText)
    }

    @Test
    fun oneVeryLongCombiningSequenceStillConsumesItsWholeSourceExactlyOnce() {
        val text = "a" + "\u0301".repeat(100)
        val segments = ReaderTtsSegmenter.segment(0, text, maxChunkChars = 80, targetChunkChars = 40,
            boundaries = ReaderTtsTextBoundaries(intArrayOf(101), intArrayOf(101)))
        assertEquals(1, segments.size)
        assertEquals(101, segments.single().endCharOffset)
        assertEquals(text, segments.single().spokenText)
    }
}
