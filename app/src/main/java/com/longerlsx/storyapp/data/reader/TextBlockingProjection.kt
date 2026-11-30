package com.longerlsx.storyapp.data.reader

data class TextBlockPiece(val text: String, val start: Int, val end: Int)
data class TextBlockExcerpt(val text: String, val start: Int, val end: Int)
data class TextBlockPreview(val count: Int, val excerpts: List<TextBlockExcerpt>)

/** Offsets are UTF-16 indices in this chapter. Only merged gaps are retained. */
class TextProjection(val raw: String, rules: List<TextBlockRule>) {
    private data class Gap(val start: Int, val end: Int, val removedBefore: Int) {
        val visibleStart get() = start - removedBefore
        val removedThrough get() = removedBefore + end - start
    }
    private val gaps: List<Gap>
    val text: String

    init {
        val hits = mutableListOf<IntRange>()
        TextBlockRule.forEachHit(raw, rules.filter { it.enabled }) { start, end -> hits += start until end }
        hits.sortBy { it.first }
        gaps = buildList {
            for (hit in hits) {
                val last = lastOrNull()
                val end = hit.last + 1
                if (last != null && hit.first <= last.end) {
                    if (end > last.end) set(lastIndex, last.copy(end = end))
                } else {
                    add(Gap(hit.first, end, last?.removedThrough ?: 0))
                }
            }
        }
        text = if (gaps.isEmpty()) raw else buildString(raw.length - gaps.last().removedThrough) {
            var start = 0
            for (gap in gaps) {
                append(raw, start, gap.start)
                start = gap.end
            }
            append(raw, start, raw.length)
        }
    }

    fun rawOffset(visible: Int): Int {
        val at = visible.coerceIn(0, text.length)
        if (gaps.isEmpty()) return at
        val found = gaps.binarySearchBy(at) { it.visibleStart }
        val preceding = if (found >= 0) found else -found - 2
        return at + (gaps.getOrNull(preceding)?.removedThrough ?: 0)
    }

    /** Exclusive end of a source range; a gap after its last character is excluded. */
    fun rawEnd(visibleEndExclusive: Int): Int =
        if (visibleEndExclusive <= 0 || text.isEmpty()) 0 else rawOffset(visibleEndExclusive.coerceAtMost(text.length) - 1) + 1

    fun visibleOffset(raw: Int): Int {
        val at = raw.coerceIn(0, this.raw.length)
        if (gaps.isEmpty()) return at
        val found = gaps.binarySearchBy(at) { it.start }
        val preceding = if (found >= 0) found else -found - 2
        val gap = gaps.getOrNull(preceding) ?: return at
        return if (at <= gap.end) gap.visibleStart else at - gap.removedThrough
    }

    fun piecesAt(rawOffset: Int): List<TextBlockPiece> {
        if (raw.isEmpty()) return emptyList()
        val at = rawOffset.coerceIn(0, raw.lastIndex)
        val lineStart = raw.lastIndexOf('\n', at - 1) + 1
        val lineEnd = raw.indexOf('\n', at).let { if (it < 0) raw.length else it }
        return buildList {
            var offset = lineStart
            for (gap in gaps) {
                if (gap.start >= lineEnd) break
                if (gap.end <= lineStart) continue
                addPieces(raw, offset, gap.start, this)
                offset = gap.end
            }
            addPieces(raw, offset, lineEnd, this)
        }
    }

    /** Match against raw; count and show only occurrences that would newly hide visible text. */
    fun preview(rule: TextBlockRule): TextBlockPreview {
        val excerpts = mutableListOf<TextBlockExcerpt>()
        var count = 0
        TextBlockRule.forEachHit(raw, listOf(rule)) { start, end ->
            val a = visibleOffset(start)
            val b = visibleOffset(end)
            if (b > a) {
                count++
                if (excerpts.size < 3) {
                    val left = maxOf(text.lastIndexOf('\n', a - 1) + 1, a - 16)
                    val nextLine = text.indexOf('\n', b).let { if (it < 0) text.length else it }
                    val right = minOf(nextLine, b + 16)
                    excerpts += TextBlockExcerpt(text.substring(left, right), a - left, b - left)
                }
            }
        }
        return TextBlockPreview(count, excerpts)
    }

    companion object {
        private val brackets = Regex("""【[^【】\n]+】|（[^（）\n]+）|\([^()\n]+\)""")
        private val sentenceEnd = Regex("""[。！？!?…]+[”’」』]*""")

        private fun addPieces(raw: String, start: Int, end: Int, result: MutableList<TextBlockPiece>) {
            if (start >= end) return
            val part = raw.substring(start, end)
            fun add(a: Int, b: Int) {
                if (a < b) result += TextBlockPiece(part.substring(a, b), start + a, start + b)
            }
            fun addSentences(a: Int, b: Int) {
                if (a >= b) return
                var previous = a
                for (stop in sentenceEnd.findAll(part.substring(a, b))) {
                    val until = a + stop.range.last + 1
                    add(previous, until)
                    previous = until
                }
                add(previous, b)
            }
            val standalone = brackets.findAll(part).map { it.range } + urlRanges(part)
            var previous = 0
            for (range in standalone.sortedBy { it.first }) {
                if (range.first < previous) continue
                addSentences(previous, range.first)
                add(range.first, range.last + 1)
                previous = range.last + 1
            }
            addSentences(previous, part.length)
        }

        fun selectedRuns(pieces: List<TextBlockPiece>, selected: Set<Int>): List<String> = buildList {
            val run = StringBuilder()
            var end = -1
            for ((index, piece) in pieces.withIndex()) {
                if (index !in selected) continue
                if (piece.start != end && run.isNotEmpty()) {
                    add(run.toString())
                    run.clear()
                }
                run.append(piece.text)
                end = piece.end
            }
            if (run.isNotEmpty()) add(run.toString())
        }
    }
}
