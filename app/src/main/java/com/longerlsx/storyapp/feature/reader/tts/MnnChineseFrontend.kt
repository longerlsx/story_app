package com.longerlsx.storyapp.feature.reader.tts

import java.io.Closeable
import java.io.File
import java.io.Reader
import java.util.TreeMap

internal data class MnnChineseInput(
    val text: String,
    val phones: IntArray,
    val tones: IntArray,
    val languages: IntArray,
    val bertTokens: IntArray,
    val word2ph: IntArray,
)

internal interface MnnChineseSegmenter : Closeable {
    fun tag(text: String): List<Pair<String, String>>
    fun cutForSearch(text: String): List<String>
}

internal data class MnnChineseSyllable(val phones: IntArray, val tone: Int)

/** BV2 1.1.1 text inputs, including its Chinese language ID (0) and blank layout. */
internal class MnnChineseFrontend internal constructor(
    lexicon: Reader,
    vocabulary: Reader,
    private val segmenter: MnnChineseSegmenter,
) : Closeable {
    constructor(modelDirectory: File) : this(
        File(modelDirectory, "frontend/lexicon.tsv").readText(Charsets.UTF_8).reader(),
        File(modelDirectory, "frontend/vocab.txt").readText(Charsets.UTF_8).reader(),
        MnnChineseJieba(File(modelDirectory, "frontend/dict")),
    )

    private val entries = TreeMap<String, String>()
    private val neutralWords = mutableSetOf<String>()
    private val nonNeutralWords = mutableSetOf<String>()
    private val vocabularyIds: Map<String, Int>
    private val sandhi: MnnChineseToneSandhi

    init {
        try {
            vocabularyIds = vocabulary.buffered().useLines { lines ->
                lines.withIndex().associate { (index, word) -> word to index }
            }
            lexicon.buffered().useLines { lines ->
                lines.forEach { line ->
                    val split = line.indexOf('\t')
                    require(split > 0) { "Invalid Chinese pronunciation asset" }
                    val key = line.substring(0, split)
                    val value = line.substring(split + 1)
                    when (key) {
                        "@neutral" -> neutralWords.addAll(value.split(' '))
                        "@nonneutral" -> nonNeutralWords.addAll(value.split(' '))
                        else -> entries[key] = value
                    }
                }
            }
            require(entries.isNotEmpty() && listOf("[CLS]", "[SEP]", "[UNK]").all { it in vocabularyIds })
            sandhi = MnnChineseToneSandhi(::pronounce, segmenter::cutForSearch, neutralWords, nonNeutralWords)
        } catch (failure: Throwable) {
            segmenter.close()
            throw failure
        }
    }

    fun prepare(text: String): MnnChineseInput? {
        val normalized = normalize(text)
        if (normalized.none { it.toString() in entries }) return null
        val phones = mutableListOf(0)
        val tones = mutableListOf(0)
        val counts = mutableListOf(1)
        for (sentence in normalized.split(AFTER_PUNCTUATION).filter(String::isNotEmpty)) {
            val words = segmenter.tag(sentence)
            require(words.joinToString("") { it.first } == sentence) { "Chinese segmentation lost text" }
            for ((word, pos) in sandhi.preMerge(words)) {
                val syllables = pronounce(word)
                val adjusted = sandhi.modify(word, pos, syllables.map { it.tone })
                syllables.forEachIndexed { index, syllable ->
                    phones.addAll(syllable.phones.toList())
                    tones.addAll(List(syllable.phones.size) { adjusted[index] })
                    counts += syllable.phones.size
                }
            }
        }
        phones += 0
        tones += 0
        counts += 1
        require(counts.size == normalized.length + 2)
        val word2ph = counts.map { it * 2 }.toIntArray().also { it[0]++ }
        val bertTokens = intArrayOf(vocabularyIds.getValue("[CLS]")) + normalized.map {
            vocabularyIds[it.toString()] ?: vocabularyIds.getValue("[UNK]")
        }.toIntArray() + vocabularyIds.getValue("[SEP]")
        val blankPhones = addBlank(phones)
        require(word2ph.sum() == blankPhones.size && bertTokens.size == word2ph.size)
        return MnnChineseInput(normalized, blankPhones, addBlank(tones), IntArray(blankPhones.size), bertTokens, word2ph)
    }

    /** Bound decoder work after letter expansion without losing a punctuation-only tail. */
    fun prepareBounded(
        text: String,
        maxChars: Int = 40,
        boundaries: (String) -> ReaderTtsTextBoundaries,
    ): List<MnnChineseInput> {
        require(maxChars > 0)
        val input = prepare(text) ?: return emptyList()
        if (input.text.length <= maxChars) return listOf(input)
        val ends = (ReaderTtsSegmenter.segment(
            chapterIndex = 0,
            text = input.text,
            maxChunkChars = maxChars,
            boundaries = boundaries(input.text),
        ).map { it.endCharOffset } + input.text.length).distinct()
        val result = mutableListOf<MnnChineseInput>()
        var start = 0
        var pending = ""
        for (end in ends) {
            // Use original normalized spans: segmenter may omit a decoration-only
            // span, but acoustic punctuation still belongs to its preceding speech.
            val part = pending + input.text.substring(start, end)
            start = end
            val next = prepare(part)
            when {
                next != null -> { result += next; pending = "" }
                result.isNotEmpty() -> {
                    val previous = result.removeAt(result.lastIndex)
                    result += checkNotNull(prepare(previous.text + part))
                    pending = ""
                }
                else -> pending = part
            }
        }
        return result
    }

    /** pypinyin's forward maximum-prefix segmentation, then dictionary/character readings. */
    private fun pronounce(word: String): List<MnnChineseSyllable> {
        val result = mutableListOf<MnnChineseSyllable>()
        var offset = 0
        while (offset < word.length) {
            val character = word[offset].toString()
            if (word[offset] in PUNCTUATION) {
                result += MnnChineseSyllable(intArrayOf(SYMBOL_IDS.getValue(character)), 0)
                offset++
                continue
            }
            var end = offset + 1
            while (end < word.length) {
                val candidate = word.substring(offset, end + 1)
                if (entries.ceilingKey(candidate)?.startsWith(candidate) != true) break
                end++
            }
            val matched = word.substring(offset, end)
            val reading = entries[matched]
            if (reading != null) result.addAll(decodeReading(reading))
            else matched.forEach { result.addAll(decodeReading(entries.getValue(it.toString()))) }
            offset = end
        }
        check(result.size == word.length)
        return result
    }

    private fun decodeReading(value: String) = value.split(' ').map { syllable ->
        val split = syllable.lastIndexOf(':')
        MnnChineseSyllable(
            syllable.substring(0, split).split(',').map { SYMBOL_IDS.getValue(it) }.toIntArray(),
            syllable.substring(split + 1).toInt(),
        )
    }

    private fun normalize(source: String): String {
        val result = StringBuilder()
        val text = source.replace("...", "…").replace('嗯', '恩').replace('呣', '母')
        fun appendCharacter(char: Char) {
            if (char.toString() in entries) result.append(char)
            else if (result.isNotEmpty() && result.last() !in PUNCTUATION) result.append(',')
        }
        var offset = 0
        while (offset < text.length) {
            val codepoint = text.codePointAt(offset)
            val char = if (codepoint <= Char.MAX_VALUE.code) codepoint.toChar() else '\u0000'
            when {
                char in 'A'..'Z' || char in 'a'..'z' -> LETTER_NAMES[char.uppercaseChar() - 'A'].forEach(::appendCharacter)
                char in PUNCTUATION -> result.append(char)
                char in "：；，·、" -> result.append(',')
                char == '。' || char == '\n' || char == '$' -> result.append('.')
                char == '！' -> result.append('!')
                char == '？' -> result.append('?')
                char in "“”‘’（）()《》【】[]「」" -> result.append('\'')
                char in "—～~" -> result.append('-')
                Character.isWhitespace(codepoint) || Character.getType(codepoint) == Character.FORMAT.toInt() -> Unit
                else -> appendCharacter(char)
            }
            offset += Character.charCount(codepoint)
        }
        return result.toString()
    }

    override fun close() = segmenter.close()

    companion object {
        private const val PUNCTUATION = "!?…,.'-"
        private val AFTER_PUNCTUATION = Regex("(?<=[!?…,.'-])")
        // Chinese letter names, kept in the same BERT/phone language as prose.
        private val LETTER_NAMES = listOf("诶", "比", "西", "迪", "伊", "艾弗", "吉", "艾尺", "爱", "杰", "开", "艾勒", "艾姆", "恩", "欧", "披", "丘", "阿尔", "艾丝", "提", "优", "维", "达不溜", "艾克斯", "歪", "贼德")
        private val SYMBOL_IDS = ("_ AA E EE En N OO V a a: aa ae ah ai an ang ao aw ay b by c ch d dh dy e e: eh ei en eng er ey f g gy h hh hy i i0 i: ia ian iang iao ie ih in ing iong ir iu iy j jh k ky l m my n ng ny o o: ong ou ow oy p py q r ry s sh t th ts ty u u: ua uai uan uang uh ui un uo uw v van ve vn w x y z zh zy ! ? … , . ' - SP UNK")
            .split(' ').withIndex().associate { (index, symbol) -> symbol to index }
        private fun addBlank(values: List<Int>) = IntArray(values.size * 2 + 1).also { output ->
            values.forEachIndexed { index, value -> output[index * 2 + 1] = value }
        }
    }
}

/** Called only under the engine's native mutex, including close. */
internal class MnnChineseJieba(directory: File) : MnnChineseSegmenter {
    private var handle = nativeCreate(directory.absolutePath).also { check(it != 0L) }
    override fun tag(text: String): List<Pair<String, String>> = nativeTag(handle, text).map {
        val split = it.lastIndexOf('\t')
        check(split > 0)
        it.substring(0, split) to it.substring(split + 1)
    }
    override fun cutForSearch(text: String) = nativeCutForSearch(handle, text).toList()
    override fun close() {
        if (handle != 0L) {
            nativeRelease(handle)
            handle = 0
        }
    }
    private external fun nativeCreate(directory: String): Long
    private external fun nativeTag(handle: Long, text: String): Array<String>
    private external fun nativeCutForSearch(handle: Long, text: String): Array<String>
    private external fun nativeRelease(handle: Long)

    companion object { init { System.loadLibrary("story_mnn") } }
}
