package com.longerlsx.storyapp.feature.reader.tts

/** Text meaning shared by segmentation and the final, speech-only frontend. */
internal object ReaderTtsTextSemantics {
    private val heading = Regex("^[ \\t]*[＃#]+(?:[ \\t]+|$)")
    private const val decoration = "#＃*＊-－_＿=＝~～〜·•※★☆─━═"
    private const val delimiters = "\"'“”‘’「」『』（）()【】[]《》〈〉{}｛｝"
    const val closingDelimiters = "\"'”’」』）)】]》〉}｝"

    fun silentRanges(text: String): List<IntRange> = buildList {
        var start = 0
        while (start < text.length) {
            var end = start
            while (end < text.length && !isParagraphSeparator(text[end])) end++
            val line = text.substring(start, end)
            val trimmed = line.filterNot { it.isWhitespace() || it in delimiters }
            when {
                trimmed.length >= 2 && trimmed.all { it in decoration } -> add(start until end)
                else -> heading.find(line)?.let { add(start until start + it.value.length) }
            }
            start = end + 1
        }
    }

    fun isDelimiter(codePoint: Int): Boolean = codePoint <= Char.MAX_VALUE.code && codePoint.toChar() in delimiters

    fun isAttachedMark(codePoint: Int): Boolean =
        codePoint == 0x200c || codePoint == 0x200d || codePoint in 0xfe00..0xfe0f ||
            codePoint in 0xe0100..0xe01ef || when (Character.getType(codePoint)) {
                Character.NON_SPACING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt(),
                Character.ENCLOSING_MARK.toInt() -> true
                else -> false
            }

    fun punctuation(codePoint: Int): Char? = when (codePoint) {
        '。'.code, '．'.code -> '。'
        '.'.code -> '.'
        '？'.code, '?'.code -> '？'
        '！'.code, '!'.code -> '！'
        '，'.code, ','.code, '；'.code, ';'.code, '：'.code, ':'.code, '、'.code,
        '…'.code, '—'.code, '–'.code -> ','
        else -> null
    }

    fun punctuationAt(text: String, offset: Int): Char? =
        if (text[offset] == '.' && (text.getOrNull(offset - 1) == '.' || text.getOrNull(offset + 1) == '.')) ','
        else punctuation(text.codePointAt(offset))

    fun isParagraphSeparator(ch: Char?): Boolean = ch == '\r' || ch == '\n' || ch == '\u2028' || ch == '\u2029'

    fun boundaryAt(text: String, offset: Int): ReaderTtsEndBoundary =
        if (text[offset] == '.' && punctuationAt(text, offset) == ',') ReaderTtsEndBoundary.CLAUSE
        else boundary(text.codePointAt(offset))

    fun boundary(codePoint: Int): ReaderTtsEndBoundary = when (codePoint) {
        '\n'.code, '\r'.code, 0x2028, 0x2029 -> ReaderTtsEndBoundary.PARAGRAPH
        '，'.code, ','.code, '、'.code -> ReaderTtsEndBoundary.WEAK
        else -> when (punctuation(codePoint)) {
            '。', '.', '？', '！' -> ReaderTtsEndBoundary.SENTENCE
            ',' -> ReaderTtsEndBoundary.CLAUSE
            else -> ReaderTtsEndBoundary.NONE
        }
    }

    fun isSilentAt(ranges: List<IntRange>, offset: Int): Boolean {
        var low = 0
        var high = ranges.lastIndex
        while (low <= high) {
            val middle = (low + high).ushr(1)
            val range = ranges[middle]
            when {
                offset < range.first -> high = middle - 1
                offset > range.last -> low = middle + 1
                else -> return true
            }
        }
        return false
    }

    fun symbolReading(codePoint: Int): String? = when (codePoint) {
        '#'.code, '＃'.code -> "井号"
        '*'.code, '＊'.code -> "星号"
        '@'.code, '＠'.code -> "艾特"
        '&'.code, '＆'.code -> "与"
        '='.code, '＝'.code -> "等于"
        '+'.code, '＋'.code -> "加号"
        '-'.code, '−'.code, '－'.code -> "杠"
        '/'.code, '／'.code -> "斜杠"
        '\\'.code -> "反斜杠"
        '_'.code, '＿'.code -> "下划线"
        '%'.code, '％'.code -> "百分号"
        '~'.code, '～'.code, '〜'.code -> "波浪号"
        '×'.code -> "乘"
        '÷'.code -> "除以"
        '±'.code -> "正负"
        '<'.code, '＜'.code -> "小于"
        '>'.code, '＞'.code -> "大于"
        '≤'.code -> "小于等于"
        '≥'.code -> "大于等于"
        '≠'.code -> "不等于"
        '℃'.code -> "摄氏度"
        '℉'.code -> "华氏度"
        '°'.code -> "度"
        else -> null
    }
}
