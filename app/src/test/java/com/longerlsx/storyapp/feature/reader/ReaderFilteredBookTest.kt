package com.longerlsx.storyapp.feature.reader

import com.longerlsx.storyapp.core.model.Book
import com.longerlsx.storyapp.core.model.ImportSourceType
import com.longerlsx.storyapp.core.model.Chapter
import com.longerlsx.storyapp.core.model.ReadingAnchor
import com.longerlsx.storyapp.data.book.InMemoryBookRepository
import com.longerlsx.storyapp.data.reader.TextBlockRule
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class ReaderFilteredBookTest {
    @Test fun hiddenEndOfChapterRestoresToNextReadableChapterOrLastVisibleCharacter() = runTest {
        val rules = listOf(TextBlockRule("广告。"))
        val chapters = (0..2).map { Chapter("one", it, "正文", 0, 10, 10) }
        val contents = mapOf(0 to "渡口。广告。", 1 to "广告。", 2 to "来信。广告。")
        val source = InMemoryBookRepository()
        source.saveImportedBook(Book("one", "渡口", null, ImportSourceType.LOCAL_FILE, "one.txt",
            "unused", "UTF-8", "hash", 15, chapters.size, 0, 0), chapters, contents)
        val book = ReaderFilteredBook.prepare(source, "one", chapters, rules, ReadingAnchor(0, 4))
        assertEquals(listOf(0, 2), book.chapters.map { it.chapterIndex })
        assertEquals("渡口。", book.getChapterText("one", 0))
        assertEquals("渡口。广告。", source.getChapterText("one", 0))
        assertEquals(ReadingAnchor(2, 0), book.locate(ReadingAnchor(0, 4)))
        assertEquals(ReadingAnchor(2, 0), book.locate(ReadingAnchor(1, 0)))
        assertEquals(ReadingAnchor(2, 2), book.locate(ReadingAnchor(2, 4)))
    }
}
