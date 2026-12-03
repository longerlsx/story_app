package com.longerlsx.storyapp.data.book

import com.longerlsx.storyapp.core.model.ImportSourceType
import com.longerlsx.storyapp.core.model.ReadingAnchor
import com.longerlsx.storyapp.core.model.ReadingMode
import com.longerlsx.storyapp.core.model.ReadingProgress
import java.io.File
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OnlineFileImportTest {
    @get:Rule val folder = TemporaryFolder()
    private val storage get() = ImportedBookStorage(folder.root)

    @Test fun downloadedFilePreservesRawBytesAndLeavesBothCachedBooksAvailable() = runTest {
        val reads = mutableListOf<String>()
        val repo = InMemoryBookRepository { file, loader ->
            reads += file.parentFile!!.name
            loader.loadNormalizedText(file)
        }
        val coordinator = ImportCoordinator(repo, storage, TextContentLoader())
        val cached = listOf("甲", "乙").map { title ->
            coordinator.importTxt("$title.txt", "第1章 开始\n$title".encodeToByteArray(), ImportSourceType.LOCAL_FILE)
        }
        val file = folder.newFile("173905.txt")
        val bytes = "第1章 开始\r\n正文丙。".toByteArray(charset("GB18030"))
        file.writeBytes(bytes)
        val result = coordinator.importTxt(file, "乱世书", "姬叉")
        assertEquals("乱世书", result.book.title)
        assertEquals("姬叉", result.book.author)
        assertEquals("GB18030", result.book.charset)
        assertArrayEquals(bytes, File(result.book.storedPath).readBytes())
        cached.forEach { assertNotNull(repo.getChapterText(it.book.id, 0)) }
        assertTrue(reads.isEmpty())
        assertEquals("正文丙。", repo.getChapterText(result.book.id, 0))
        assertEquals(listOf(result.book.id), reads)
    }

    @Test fun duplicateOfMissingAuthorBookReturnsOriginalMetadataAndOrder() = runTest {
        val repo = InMemoryBookRepository()
        val coordinator = ImportCoordinator(repo, storage, TextContentLoader())
        val file = folder.newFile("id.txt").apply { writeText("第1章 开始\r\n保留原书。") }
        val old = coordinator.importTxt("原书.txt", file.readBytes(), ImportSourceType.LOCAL_FILE, 123L)
        assertNull(old.book.author)
        val progress = ReadingProgress(old.book.id, ReadingAnchor(0, 3), ReadingMode.PAGE, 456L)
        repo.saveReadingProgress(progress)
        val originalBook = repo.getBook(old.book.id)
        val duplicate = coordinator.importTxt(file, "乱世书", "姬叉")
        assertTrue(duplicate.duplicate)
        assertEquals(originalBook, duplicate.book)
        assertEquals(progress, repo.getReadingProgress(duplicate.book.id))
        assertEquals(listOf(originalBook), repo.observeBookshelf().first())
    }

    @Test fun concurrentLocalAndDownloadedImportsOnlyPublishOneFile() = runTest {
        val repo = InMemoryBookRepository()
        val coordinator = ImportCoordinator(repo, storage, TextContentLoader())
        val file = folder.newFile("id.txt").apply { writeText("第1章 开始\r\n同一文件。") }
        val results = awaitAll(
            async { coordinator.importTxt(file, "书名", "作者") },
            async { coordinator.importTxt("本地.txt", file.readBytes(), ImportSourceType.LOCAL_FILE) },
        )
        assertEquals(1, results.count { it.duplicate })
        assertEquals(1, results.map { it.book.id }.distinct().size)
        assertEquals(1, storage.restoreCatalog().size)
    }

    @Test fun startupCleanupOnlyReclaimsPriorImportStagingDirectories() {
        val store = storage
        val stale = folder.newFolder(".import-123").apply { resolve("original.txt").writeText("半本") }
        val published = folder.newFolder("books", "abc").resolve("original.txt").apply { writeText("原书") }
        val unrelated = folder.newFile(".import-note")
        store.cleanupStaleImports()
        assertFalse(stale.exists())
        assertTrue(published.exists())
        assertTrue(unrelated.exists())
        val active = folder.newFolder(".import-456")
        store.cleanupStaleImports()
        assertTrue(active.exists())
    }
}
