package com.longerlsx.storyapp.feature.reader.tts

object ReaderTtsSegmenter {
    private const val DEFAULT_MAX_CHUNK_CHARS = 80
    private val shortReply = Regex("""["'“‘「『]*\p{L}{1,4}(?:[,，]\p{L}{1,3})?(?:[。！？!?]+|[.．])?["'”’」』]*""")

    fun segment(
        chapterIndex: Int,
        text: String,
        maxChunkChars: Int = DEFAULT_MAX_CHUNK_CHARS,
        startCharOffset: Int = 0,
        targetChunkChars: Int = maxChunkChars,
        boundaries: ReaderTtsTextBoundaries = ReaderTtsTextBoundaries.codePoints(text),
    ): List<ReaderTtsSegment> {
        require(maxChunkChars > 0) { "朗读分段长度必须大于零" }
        require(targetChunkChars in 1..maxChunkChars) { "朗读目标长度必须在分段上限之内" }
        val segments = mutableListOf<ReaderTtsSegment>()
        val speechText = ReaderTtsLexicalTokens.foldWidth(text)
        val tokens = ReaderTtsLexicalTokens.scan(speechText)
        val silentRanges = ReaderTtsTextSemantics.silentRanges(speechText)
        var tokenIndex = 0
        var cursor = startCharOffset.coerceIn(0, text.length)
        if (cursor > 0 && cursor < text.length && boundaries.characterEnds.binarySearch(cursor) < 0) {
            cursor = boundaries.characterEnds.lastOrNull { it < cursor } ?: 0
        }
        while (cursor < text.length) {
            while (cursor < text.length && text[cursor].isWhitespace()) cursor++
            if (cursor == text.length) break

            // The bound counts complete Unicode characters; chapter offsets remain UTF-16.
            var limit = cursor
            var characters = 0
            while (limit < text.length && characters < maxChunkChars) {
                limit += Character.charCount(text.codePointAt(limit))
                characters++
            }
            while (tokenIndex < tokens.size && tokens[tokenIndex].end <= cursor) tokenIndex++
            var tokenEnd = tokenIndex
            while (tokenEnd < tokens.size && tokens[tokenEnd].start < limit) tokenEnd++
            val nearbyTokens = tokens.subList(tokenIndex, tokenEnd)
            val chosen = preferredBoundary(speechText, cursor, limit, targetChunkChars, maxChunkChars,
                nearbyTokens, boundaries)
            var end = chosen.end
            while (end > cursor && text[end - 1].isWhitespace()) end--
            // A whitespace-only boundary still has to consume its original span.
            if (end == cursor) {
                cursor = chosen.end
                continue
            }
            val normalized = normalizeForSpeech(speechText, cursor, end, nearbyTokens, silentRanges)
            if (normalized.text.isNotEmpty()) {
                segments += ReaderTtsSegment(
                    chapterIndex = chapterIndex,
                    startCharOffset = cursor,
                    endCharOffset = end,
                    spokenText = normalized.text,
                    spokenCharSourceRanges = normalized.sourceRanges,
                    numberReadingHints = normalized.numberReadingHints,
                    endBoundary = chosen.kind,
                    decorationAlreadyClassified = true,
                )
            }
            cursor = end
        }
        for (index in 0 until segments.lastIndex) {
            val current = segments[index]
            val next = segments[index + 1]
            if (current.endBoundary == ReaderTtsEndBoundary.PARAGRAPH &&
                shortReplyPair(text, current.startCharOffset, current.endCharOffset, next.startCharOffset, next.endCharOffset)) {
                segments[index] = current.copy(shortReplyPause = true)
            }
        }
        return segments
    }

    /** Use visible paragraph boundaries, including the text before a resumed source offset. */
    internal fun shortReplyPair(text: String, start: Int, end: Int, nextStart: Int, nextEnd: Int): Boolean {
        fun matches(from: Int, to: Int): Boolean {
            val part = text.substring(from, to)
            if (!shortReply.matches(part)) return false
            val letters = part.codePoints().filter(Character::isLetter).toArray()
            return letters.size in 1..4 && letters.all(Character::isIdeographic)
        }
        if (!matches(start, end) || !matches(nextStart, nextEnd)) return false
        var before = start - 1
        while (before >= 0 && text[before].isWhitespace() && !ReaderTtsTextSemantics.isParagraphSeparator(text[before])) before--
        if (before >= 0 && !ReaderTtsTextSemantics.isParagraphSeparator(text[before])) return false
        var after = nextEnd
        while (after < text.length && text[after].isWhitespace() && !ReaderTtsTextSemantics.isParagraphSeparator(text[after])) after++
        return (after == text.length || ReaderTtsTextSemantics.isParagraphSeparator(text[after])) &&
            (end until nextStart).all { text[it].isWhitespace() } &&
            (end until nextStart).any { ReaderTtsTextSemantics.isParagraphSeparator(text[it]) }
    }

    private data class Boundary(val end: Int, val kind: ReaderTtsEndBoundary)

    private fun preferredBoundary(
        text: String,
        start: Int,
        limit: Int,
        targetChunkChars: Int,
        maxChunkChars: Int,
        tokens: List<ReaderTtsLexicalTokens.Token>,
        boundaries: ReaderTtsTextBoundaries,
    ): Boundary {
        fun protected(offset: Int) = tokens.any { offset > it.start && offset < it.end }
        fun characterBoundary(offset: Int) = offset == 0 || boundaries.characterEnds.binarySearch(offset) >= 0
        val candidates = mutableListOf<Boundary>()
        var index = start
        while (index < limit) {
            if (tokens.any { index in it.start until it.end }) {
                index++
                continue
            }
            var kind = ReaderTtsTextSemantics.boundaryAt(text, index)
            val next = text.getOrNull(index + 1)
            if (text[index] == '.' && next != null && (next in 'a'..'z' || next in 'A'..'Z')) {
                kind = ReaderTtsEndBoundary.NONE
            }
            if (kind == ReaderTtsEndBoundary.NONE) {
                index += Character.charCount(text.codePointAt(index))
                continue
            }
            if (kind == ReaderTtsEndBoundary.PARAGRAPH) {
                if (index > start) candidates += Boundary(index, kind)
                index++
                continue
            }
            var end = index + 1
            while (end < text.length && ReaderTtsTextSemantics.boundaryAt(text, end) in
                listOf(ReaderTtsEndBoundary.WEAK, ReaderTtsEndBoundary.CLAUSE, ReaderTtsEndBoundary.SENTENCE) && !protected(end)) {
                val following = ReaderTtsTextSemantics.boundaryAt(text, end)
                if (following.ordinal > kind.ordinal) kind = following
                end += Character.charCount(text.codePointAt(end))
            }
            while (end < text.length && text[end] in ReaderTtsTextSemantics.closingDelimiters) end++
            var after = end
            while (after < text.length && text[after].isWhitespace() && !ReaderTtsTextSemantics.isParagraphSeparator(text[after])) after++
            if (ReaderTtsTextSemantics.isParagraphSeparator(text.getOrNull(after))) kind = ReaderTtsEndBoundary.PARAGRAPH
            if (end <= limit && characterBoundary(end)) candidates += Boundary(end, kind)
            index = end
        }
        // A complete natural sentence up to the hard bound is more valuable than hitting the target.
        candidates.firstOrNull { it.kind == ReaderTtsEndBoundary.SENTENCE || it.kind == ReaderTtsEndBoundary.PARAGRAPH }
            ?.let { return it }
        if (limit == text.length) return Boundary(limit, candidates.lastOrNull { it.end == limit }?.kind ?: ReaderTtsEndBoundary.NONE)
        val target = text.offsetByCodePoints(start, minOf(targetChunkChars, text.codePointCount(start, limit)))
        candidates.minByOrNull { kotlin.math.abs(it.end - target) }?.let { return it }
        val words = boundaries.wordEnds.filter { it > start && it <= limit && characterBoundary(it) && !protected(it) }
        words.lastOrNull { it <= target }?.let { return Boundary(it, ReaderTtsEndBoundary.NONE) }
        words.firstOrNull()?.let { return Boundary(it, ReaderTtsEndBoundary.NONE) }

        // Oversized numeric compounds keep their existing per-fragment reading hints.
        val crossing = tokens.firstOrNull { it.start < target && it.end > target }
        if (crossing != null && text.codePointCount(crossing.start, crossing.end) <= maxChunkChars) {
            if (crossing.start > start) return Boundary(crossing.start, ReaderTtsEndBoundary.NONE)
            if (crossing.end <= limit) return Boundary(crossing.end, ReaderTtsEndBoundary.NONE)
        }
        val end = boundaries.characterEnds.lastOrNull { it > start && it <= target }
            ?: boundaries.characterEnds.firstOrNull { it > start } ?: text.length
        return Boundary(end, ReaderTtsEndBoundary.NONE)
    }

    fun sanitizeForSpeech(text: String): String {
        val folded = ReaderTtsLexicalTokens.foldWidth(text)
        return normalizeForSpeech(folded, 0, folded.length, ReaderTtsLexicalTokens.scan(folded),
            ReaderTtsTextSemantics.silentRanges(folded)).text
    }

    private fun normalizeForSpeech(
        text: String,
        start: Int,
        end: Int,
        tokens: List<ReaderTtsLexicalTokens.Token>,
        silentRanges: List<IntRange>,
    ): NormalizedSpeech {
        val spoken = StringBuilder()
        val sourceRanges = mutableListOf<ReaderTtsCharacterRange>()
        var cursor = start
        var tokenIndex = 0
        var pendingSpaceStart = -1
        while (cursor < end) {
            val next = cursor + Character.charCount(text.codePointAt(cursor))
            while (tokenIndex < tokens.size && tokens[tokenIndex].end <= cursor) tokenIndex++
            val token = tokens.getOrNull(tokenIndex)
            val meaningfulSymbol = token != null && cursor >= token.start && token.kind != ReaderTtsLexicalTokens.Kind.WORD
            if (text[cursor].isWhitespace() || ReaderTtsTextSemantics.isSilentAt(silentRanges, cursor) ||
                isNoisySymbol(text[cursor]) && !meaningfulSymbol) {
                if (pendingSpaceStart == -1) pendingSpaceStart = cursor
            } else {
                if (pendingSpaceStart != -1 && spoken.isNotEmpty()) {
                    spoken.append(' ')
                    sourceRanges += ReaderTtsCharacterRange(pendingSpaceStart, cursor)
                }
                pendingSpaceStart = -1
                spoken.append(text, cursor, next)
                // Each UTF-16 half of a supplementary character maps to the whole source character.
                repeat(next - cursor) {
                    sourceRanges += ReaderTtsCharacterRange(cursor, next)
                }
            }
            cursor = next
        }
        val hints = tokens.filter { ReaderTtsLexicalTokens.needsContext(it, start, end) }.flatMap { token ->
            ReaderTtsLexicalTokens.readings(text, token, start, end).mapNotNull { reading ->
                val first = sourceRanges.indexOfFirst { it.startCharOffset >= reading.start && it.endCharOffset <= reading.end }
                val last = sourceRanges.indexOfLast { it.startCharOffset >= reading.start && it.endCharOffset <= reading.end }
                if (first < 0 || last < first) null else ReaderTtsNumberReadingHint(
                    first, last + 1, reading.kind, reading.suffix,
                )
            }
        }
        return NormalizedSpeech(spoken.toString(), sourceRanges.toList(), hints)
    }

    private fun isNoisySymbol(ch: Char): Boolean {
        return ch == '·' ||
            ch == '~' ||
            ch == '【' ||
            ch == '】' ||
            ch == '[' ||
            ch == ']'
    }

    private data class NormalizedSpeech(
        val text: String,
        val sourceRanges: List<ReaderTtsCharacterRange>,
        val numberReadingHints: List<ReaderTtsNumberReadingHint>,
    )
}
