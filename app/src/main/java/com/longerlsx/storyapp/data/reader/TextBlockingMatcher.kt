package com.longerlsx.storyapp.data.reader

import java.text.Normalizer
import java.util.Locale

// Read tokens on the original paragraph. Normalizing first would erase URL boundaries.
private val url = Regex(
    """(?<![A-Za-z0-9_.-])(?:(?i:https?)://)?(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\.)+[A-Za-z]{2,63}(?![A-Za-z0-9_-])(?::[0-9]+)?(?:[/?#][A-Za-z0-9%/_~?#=@&+.:'!$()*;,\[\]-]*)?""",
)
private val digits = Regex("[0-9０-９]+")
private const val URL = -1
private const val NUMBER = -2
private const val MAX_URL_LENGTH = 256
private const val MAX_NUMBER_LENGTH = 12

internal fun urlRanges(text: String): Sequence<IntRange> = url.findAll(text).map { hit ->
    var end = hit.range.last
    while (end > hit.range.first && text[end] in ".!?") end--
    hit.range.first..end
}

private data class Slot(val range: IntRange, val type: Int) {
    val eligible: Boolean get() = range.last - range.first + 1 <= if (type == URL) MAX_URL_LENGTH else MAX_NUMBER_LENGTH
}

private fun slots(text: String): List<Slot> = buildList {
    var start = 0
    fun addNumbers(end: Int) {
        if (start >= end) return
        for (match in digits.findAll(text.substring(start, end))) {
            add(Slot(start + match.range.first..start + match.range.last, NUMBER))
        }
    }
    for (range in urlRanges(text)) {
        addNumbers(range.first)
        add(Slot(range, URL))
        start = range.last + 1
    }
    addNumbers(text.length)
}

private data class Variants(val url: Boolean, val number: Boolean) {
    fun accepts(slot: Slot) = slot.eligible && (if (slot.type == URL) url else number)
}

// Nonnegative values are normalized Unicode code points; negative values are complete typed tokens.
// Start/end map back to the unmodified paragraph, including full-width and expanding characters.
private class MatchText(text: String, slots: List<Slot>, variants: Variants) {
    var values = IntArray(text.length)
        private set
    var starts = IntArray(text.length)
        private set
    var ends = IntArray(text.length)
        private set
    var size = 0
        private set

    init {
        var at = 0
        for (slot in slots) {
            if (!variants.accepts(slot)) continue
            appendLiteral(text, at, slot.range.first)
            at = slot.range.last + 1
            append(slot.type, slot.range.first, at)
        }
        appendLiteral(text, at, text.length)
    }

    private fun appendLiteral(text: String, start: Int, end: Int) {
        var at = start
        while (at < end) {
            val cp = text.codePointAt(at)
            val next = at + Character.charCount(cp)
            // ASCII and common Han characters make up most imported book text.
            if (cp < 128 || cp in 0x4e00..0x9fff) {
                append(Character.toLowerCase(cp), at, next)
            } else {
                val normalized = Normalizer.normalize(text.substring(at, next), Normalizer.Form.NFKC).lowercase(Locale.ROOT)
                var index = 0
                while (index < normalized.length) {
                    val value = normalized.codePointAt(index)
                    append(value, at, next)
                    index += Character.charCount(value)
                }
            }
            at = next
        }
    }

    private fun append(value: Int, start: Int, end: Int) {
        if (Character.isWhitespace(value) || Character.isSpaceChar(value) || value == 0x200b || value == 0xfeff) return
        if (size == values.size) {
            val capacity = (size * 2).coerceAtLeast(8)
            values = values.copyOf(capacity)
            starts = starts.copyOf(capacity)
            ends = ends.copyOf(capacity)
        }
        values[size] = value
        starts[size] = start
        ends[size++] = end
    }

    fun count(predicate: (Int) -> Boolean) = (0 until size).count { predicate(values[it]) }
}

data class TextBlockRule(
    val text: String,
    val varyUrl: Boolean = false,
    val varyNumber: Boolean = false,
    val enabled: Boolean = true,
) {
    private val slots by lazy { slots(text) }
    val hasUrl: Boolean get() = slots.any { it.type == URL && it.eligible }
    val hasNumber: Boolean get() = slots.any { it.type == NUMBER && it.eligible }
    private val variants = Variants(varyUrl, varyNumber)
    private fun normalized(modes: Variants) = MatchText(text, slots, modes)
    private val pattern by lazy { normalized(variants) }
    private fun hasFixedCore(modes: Variants) = normalized(modes).count(Character::isLetter) >= 4
    val canVaryUrl by lazy { hasUrl && hasFixedCore(variants.copy(url = true)) }
    val canVaryNumber by lazy { hasNumber && hasFixedCore(variants.copy(number = true)) }
    val valid by lazy {
        '\n' !in text && '\r' !in text && when {
            varyUrl || varyNumber -> (!varyUrl || canVaryUrl) && (!varyNumber || canVaryNumber)
            else -> pattern.count(Character::isLetterOrDigit) >= 2
        }
    }
    val key: String by lazy { (0 until pattern.size).joinToString(",") { pattern.values[it].toString() } }

    // Prefix fallback lets overlapping occurrences be hidden in one scan (e.g. 哈哈 in 哈哈哈).
    private val prefix by lazy {
        val result = IntArray(pattern.size)
        var matched = 0
        for (i in 1 until result.size) {
            while (matched > 0 && pattern.values[matched] != pattern.values[i]) matched = result[matched - 1]
            if (pattern.values[matched] == pattern.values[i]) matched++
            result[i] = matched
        }
        result
    }

    private fun findIn(subject: MatchText, base: Int, hit: (Int, Int) -> Unit) {
        var matched = 0
        for (i in 0 until subject.size) {
            while (matched > 0 && pattern.values[matched] != subject.values[i]) matched = prefix[matched - 1]
            if (pattern.values[matched] == subject.values[i]) matched++
            if (matched == pattern.size) {
                hit(base + subject.starts[i - matched + 1], base + subject.ends[i])
                matched = prefix[matched - 1]
            }
        }
    }

    companion object {
        internal fun forEachHit(raw: String, rules: List<TextBlockRule>, hit: (Int, Int) -> Unit) {
            val groups = rules.filter { it.valid }.groupBy { it.variants }
            if (groups.isEmpty()) return
            var begin = 0
            while (begin < raw.length) {
                val end = raw.indexOf('\n', begin).let { if (it < 0) raw.length else it }
                if (end > begin) {
                    val paragraph = raw.substring(begin, end)
                    val tokens = if (groups.keys.any { it.url || it.number }) slots(paragraph) else emptyList()
                    for ((modes, candidates) in groups) {
                        val normalized = MatchText(paragraph, tokens, modes)
                        candidates.forEach { it.findIn(normalized, begin, hit) }
                    }
                }
                begin = end + 1
            }
        }
    }
}
