package com.longerlsx.storyapp.feature.reader.tts

data class ReaderTtsSegment(
    val chapterIndex: Int,
    val startCharOffset: Int,
    val endCharOffset: Int,
    val spokenText: String,
    val spokenCharSourceRanges: List<ReaderTtsCharacterRange> = emptyList(),
    val numberReadingHints: List<ReaderTtsNumberReadingHint> = emptyList(),
    val endBoundary: ReaderTtsEndBoundary = ReaderTtsEndBoundary.NONE,
    /** Full-chapter decoration decisions survive resumed and chunked speech. */
    val decorationAlreadyClassified: Boolean = false,
    /** The next visible paragraph is another short reply. This affects playback, not synthesis. */
    val shortReplyPause: Boolean = false,
) {
    /** Callback offsets are UTF-16 indices, just like Android and the source chapter. */
    fun sourceRangeForSpokenRange(start: Int, end: Int): ReaderTtsCharacterRange {
        val safeStart = start.coerceIn(0, spokenText.length)
        val safeEnd = end.coerceIn(safeStart, spokenText.length)
        if (spokenCharSourceRanges.size == spokenText.length && spokenCharSourceRanges.isNotEmpty()) {
            val sourceStart = spokenCharSourceRanges.getOrNull(safeStart)?.startCharOffset
                ?: spokenCharSourceRanges.last().endCharOffset
            val sourceEnd = if (safeEnd == safeStart) sourceStart
            else spokenCharSourceRanges[safeEnd - 1].endCharOffset
            return ReaderTtsCharacterRange(sourceStart, sourceEnd)
        }
        return ReaderTtsCharacterRange(
            (startCharOffset + safeStart).coerceIn(startCharOffset, endCharOffset),
            (startCharOffset + safeEnd).coerceIn(startCharOffset, endCharOffset),
        )
    }
}

enum class ReaderTtsEndBoundary { NONE, WEAK, CLAUSE, SENTENCE, PARAGRAPH }

/** A bounded reading instruction for a visible fragment, never a copy of the surrounding chapter. */
data class ReaderTtsNumberReadingHint(
    val startSpokenOffset: Int,
    val endSpokenOffset: Int,
    val reading: ReaderTtsNumberReading,
    val suffix: ReaderTtsNumberSuffix = ReaderTtsNumberSuffix.NONE,
)

enum class ReaderTtsNumberReading {
    DIGITS,
    NEGATIVE_DIGITS,
    QUANTITY,
    RANGE_ENDPOINT,
    RANGE_SEPARATOR,
    CLOCK_MINUTES,
    YEAR_SEPARATOR,
    MONTH_SEPARATOR,
    HOUR_SEPARATOR,
}

enum class ReaderTtsNumberSuffix { NONE, DAY, MINUTE }
