package com.longerlsx.storyapp.feature.reader

import com.longerlsx.storyapp.core.model.Chapter
import com.longerlsx.storyapp.core.model.ReadingAnchor
import com.longerlsx.storyapp.data.book.BookRepository
import com.longerlsx.storyapp.data.reader.TextBlockRule
import com.longerlsx.storyapp.data.reader.TextProjection
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Layout offsets belong to this snapshot. Persistence and listening always use original offsets. */
internal class ReaderFilteredBook(
    val source: BookRepository,
    private val bookId: String,
    val chapters: List<Chapter>,
    val allHidden: Boolean = false,
    private val originals: Map<Int, String> = emptyMap(),
    private val rules: List<TextBlockRule> = emptyList(),
) : BookRepository by source {
    private val projections = ConcurrentHashMap<Int, TextProjection>()

    private fun projection(chapter: Int): TextProjection? {
        projections[chapter]?.let { return it }
        val raw = originals[chapter] ?: return null
        return projections.computeIfAbsent(chapter) { TextProjection(raw, rules) }
    }

    override suspend fun getChapterText(bookId: String, chapterIndex: Int): String? {
        if (this.bookId == bookId && chapterIndex in originals) {
            return withContext(Dispatchers.Default) { projection(chapterIndex)?.text }
        }
        return source.getChapterText(bookId, chapterIndex)
    }

    fun containsSourceChapter(index: Int): Boolean = index in originals || chapters.any { it.chapterIndex == index }

    fun selection(chapter: Int, displayedText: String): TextProjection =
        projection(chapter) ?: TextProjection(displayedText, emptyList())

    fun visibleOffset(chapter: Int, raw: Int): Int = projection(chapter)?.visibleOffset(raw) ?: raw

    fun rawOffset(chapter: Int, visible: Int): Int = projection(chapter)?.rawOffset(visible) ?: visible

    fun locate(anchor: ReadingAnchor): ReadingAnchor {
        val index = anchor.chapterIndex
        val projection = projection(index)
        if (chapters.any { it.chapterIndex == index }) {
            if (projection == null) return anchor
            val visible = projection.visibleOffset(anchor.charOffset)
            if ((visible until projection.text.length).any { !projection.text[it].isWhitespace() }) {
                return ReadingAnchor(index, visible)
            }
        }
        val next = chapters.firstOrNull { it.chapterIndex > index }
        if (next != null) return ReadingAnchor(next.chapterIndex, 0)
        val last = chapters.lastOrNull() ?: return anchor
        val lastText = projection(last.chapterIndex)?.text
        val length = lastText?.length ?: (last.endOffset - last.startOffset)
        return ReadingAnchor(last.chapterIndex, (length - 1).coerceAtLeast(0))
    }

    companion object {
        suspend fun prepare(
            source: BookRepository, bookId: String, chapters: List<Chapter>, rules: List<TextBlockRule>,
            rawAnchor: ReadingAnchor,
        ): ReaderFilteredBook = withContext(Dispatchers.Default) {
            if (rules.isEmpty()) return@withContext ReaderFilteredBook(source, bookId, chapters)
            // Navigation needs to know which chapters disappeared. One surviving paragraph
            // is enough to keep a chapter. Paginate and map its full text only on first use.
            val originals = HashMap<Int, String>()
            val hidden = HashSet<Int>()
            var hasReadableText = false
            for (chapter in chapters) {
                currentCoroutineContext().ensureActive()
                val raw = source.getChapterText(bookId, chapter.chapterIndex)
                    ?: error("无法读取第 ${chapter.chapterIndex + 1} 章正文。")
                originals[chapter.chapterIndex] = raw
                if (raw.isBlank()) continue
                if (raw.lineSequence().any { it.isNotBlank() && TextProjection(it, rules).text.isNotBlank() }) {
                    hasReadableText = true
                } else hidden += chapter.chapterIndex
            }
            val visible = chapters.filter { it.chapterIndex !in hidden }
            ReaderFilteredBook(source, bookId, visible, allHidden = !hasReadableText && hidden.isNotEmpty(),
                originals = originals, rules = rules).also { it.locate(rawAnchor) }
        }
    }
}
