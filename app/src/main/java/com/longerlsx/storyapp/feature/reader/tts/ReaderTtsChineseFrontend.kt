package com.longerlsx.storyapp.feature.reader.tts

import java.text.Normalizer

/** Speech-only preparation; persisted positions always refer to the original segment. */
internal data class ReaderTtsSpeechUnit(val text: String, val endBoundary: ReaderTtsEndBoundary)

internal sealed interface ReaderTtsPreparedText {
    data class Speech(val text: String, val units: List<ReaderTtsSpeechUnit> = emptyList()) : ReaderTtsPreparedText
    data object NoSpeech : ReaderTtsPreparedText
}

internal fun pronunciationAlias(codePoint: Int): Int = when (codePoint) {
    '嗯'.code -> '恩'.code
    '呣'.code -> '母'.code
    else -> codePoint
}

internal class ReaderTtsChineseFrontend(private val supportedCodePoints: Set<Int>) {
    /** Called only for a structurally eligible, 1–4 character reply. */
    fun canReadShortReply(segment: ReaderTtsSegment): Boolean = segment.spokenText.codePoints()
        .filter { Character.isIdeographic(it) }
        .allMatch { pronunciationAlias(it) in supportedCodePoints }

    fun prepare(segment: ReaderTtsSegment): ReaderTtsPreparedText {
        val normalized = ReaderTtsChineseNumberNormalizer.normalize(segment)
        val silentRanges = if (segment.decorationAlreadyClassified) emptyList()
            else ReaderTtsTextSemantics.silentRanges(normalized)
        val output = StringBuilder()
        val units = mutableListOf<ReaderTtsSpeechUnit>()
        var unitStart = 0
        var unitHasSpeech = false
        var pendingBoundary = ReaderTtsEndBoundary.NONE
        var previousWasLetter = false
        var hasSpeech = false
        fun finishUnit(boundary: ReaderTtsEndBoundary) {
            if (!unitHasSpeech) return
            units += ReaderTtsSpeechUnit(output.substring(unitStart).trim(), boundary)
            unitStart = output.length
            unitHasSpeech = false
            pendingBoundary = ReaderTtsEndBoundary.NONE
        }
        fun separate() {
            if (output.isNotEmpty() && output.last() != ' ') output.append(' ')
            previousWasLetter = false
        }
        fun appendReadable(original: Int) {
            val codePoint = if (original in 'A'.code..'Z'.code) original + 32 else pronunciationAlias(original)
            if (codePoint !in supportedCodePoints) {
                if (codePoint > 0x7f) {
                    val decomposed = Normalizer.normalize(String(Character.toChars(codePoint)), Normalizer.Form.NFKD)
                    val letters = decomposed.codePoints().filter { !ReaderTtsTextSemantics.isAttachedMark(it) }.toArray()
                    if (letters.isNotEmpty() && letters.all { it in 'A'.code..'Z'.code || it in 'a'.code..'z'.code }) {
                        letters.forEach(::appendReadable)
                        return
                    }
                }
                separate()
                return
            }
            val letter = codePoint in 'a'.code..'z'.code
            if (pendingBoundary != ReaderTtsEndBoundary.NONE) finishUnit(pendingBoundary)
            if (letter && previousWasLetter) output.append(' ')
            output.appendCodePoint(codePoint)
            hasSpeech = true
            unitHasSpeech = true
            previousWasLetter = letter
        }
        var index = 0
        while (index < normalized.length) {
            val codePoint = normalized.codePointAt(index)
            val punctuation = ReaderTtsTextSemantics.punctuationAt(normalized, index)
            when {
                ReaderTtsTextSemantics.isSilentAt(silentRanges, index) -> separate()
                ReaderTtsTextSemantics.isAttachedMark(codePoint) -> Unit
                Character.isWhitespace(codePoint) || Character.isISOControl(codePoint) ||
                    Character.getType(codePoint) == Character.FORMAT.toInt() ||
                    ReaderTtsTextSemantics.isDelimiter(codePoint) -> separate()
                punctuation != null -> {
                    // Leading/standalone punctuation has no voice of its own. A run following
                    // speech belongs to that unit, including unknown or quoted gaps in the run.
                    if (!unitHasSpeech) {
                        index += Character.charCount(codePoint)
                        continue
                    }
                    val meaning = ReaderTtsTextSemantics.boundaryAt(normalized, index)
                    if (meaning.ordinal > pendingBoundary.ordinal) pendingBoundary = meaning
                    if (punctuation.code !in supportedCodePoints) {
                        separate()
                        index += Character.charCount(codePoint)
                        continue
                    }
                    while (output.lastOrNull() == ' ') output.setLength(output.length - 1)
                    val previous = output.lastOrNull()?.let { ReaderTtsTextSemantics.punctuation(it.code) }
                    if (previous == null) output.append(punctuation)
                    else if (previous != '？' && (punctuation == '？' || previous == ',' && punctuation != ',')) {
                        output.setCharAt(output.lastIndex, punctuation)
                    }
                    previousWasLetter = false
                }
                else -> {
                    val reading = ReaderTtsTextSemantics.symbolReading(codePoint)
                    if (reading != null) reading.codePoints().forEach(::appendReadable) else appendReadable(codePoint)
                }
            }
            index += Character.charCount(codePoint)
        }
        if (!hasSpeech) return ReaderTtsPreparedText.NoSpeech
        while (output.lastOrNull() == ' ') output.setLength(output.length - 1)
        val last = output.lastOrNull()?.let { ReaderTtsTextSemantics.punctuation(it.code) }
        when (segment.endBoundary) {
            ReaderTtsEndBoundary.PARAGRAPH, ReaderTtsEndBoundary.SENTENCE -> {
                if (last !in listOf('。', '.', '？', '！') && '。'.code in supportedCodePoints) {
                    if (last == ',') output.setCharAt(output.lastIndex, '。') else output.append('。')
                }
            }
            ReaderTtsEndBoundary.WEAK, ReaderTtsEndBoundary.CLAUSE ->
                if (last == null && ','.code in supportedCodePoints) output.append(',')
            ReaderTtsEndBoundary.NONE -> Unit
        }
        val finalBoundary = if (segment.endBoundary.ordinal > pendingBoundary.ordinal) segment.endBoundary else pendingBoundary
        finishUnit(finalBoundary)
        return ReaderTtsPreparedText.Speech(output.toString().trim(), units)
    }
}
