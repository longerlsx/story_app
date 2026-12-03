package com.longerlsx.storyapp.data.online

import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import com.longerlsx.storyapp.data.book.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class OnlineBookManagerTest {
    @get:Rule val folder = TemporaryFolder()

    private class Site(override val id: String, val lookup: suspend (String) -> List<String>) : BookSite {
        var payload = "正文第一章"
        override suspend fun search(query: String) = lookup(query).map {
            SiteHit(id, "https://$id/$it", it, "作者")
        }
        override suspend fun candidates(hit: SiteHit) = listOf(hit.detailUrl + "/download")
        override suspend fun download(url: String, file: File, onBytes: (Long, Long?) -> Unit) {
            file.writeText(payload)
            onBytes(file.length(), file.length())
        }
    }

    private fun TestScope.manager(vararg sites: Site, saved: MutableList<String> = mutableListOf()) =
        OnlineBookManager(backgroundScope, sites.toList(), folder.root, flowOf(emptyList()),
            isOffline = { false }, save = { file, work ->
                saved += work.title + "=" + file.readText()
                LocalDownload("old-local-id", true)
            }, io = StandardTestDispatcher(testScheduler))

    @Test fun verifiedEditionLabelMergesCopiesButKeepsSequelsVolumesAndUnknownAuthorsSeparate() {
        val titles = listOf(
            SiteHit("天天", "1", "《凡人修仙传》(精校版)", "忘语"),
            SiteHit("八零", "2", "凡人修仙传", "忘语"),
            SiteHit("八零", "3", "凡人修仙传（上册）", "忘语"),
            SiteHit("天天", "4", "凡人修仙传仙界篇", "忘语"),
            SiteHit("八零", "5", "凡人修仙传", null),
            SiteHit("天天", "6", "凡人修仙传", null),
        )
        val list = searchResults("凡人修仙传", titles)
        assertEquals(5, list.size)
        val original = list.single { it.hits.size == 2 }
        assertEquals("凡人修仙传", original.title)
        assertEquals("忘语", original.author)
    }

    @Test fun queuedBookRetainsLateCandidateAfterChangingWords() = runTest {
        val slow = CompletableDeferred<Unit>()
        val fastSite = Site("fast") { listOf(it) }.also { it.payload = "" }
        val slowSite = Site("slow") { if (it == "凡人") slow.await(); listOf(it) }
        val saved = mutableListOf<String>()
        val manager = manager(fastSite, slowSite, saved = saved)
        manager.search("凡人")
        runCurrent()
        val work = manager.state.value.results.single()
        manager.enqueue(work)
        manager.enqueue(work)
        runCurrent()
        manager.search("乱世")
        runCurrent()
        assertTrue(saved.isEmpty())
        slow.complete(Unit)
        runCurrent()
        assertEquals(listOf("凡人=正文第一章"), saved)
        assertEquals(listOf("乱世"), manager.state.value.results.map { it.title })
        assertEquals("old-local-id", manager.state.value.notice?.localId)
        assertEquals(true, manager.state.value.notice?.duplicate)
        assertTrue(manager.state.value.tasks.isEmpty())
    }

    @Test fun cancelledQueuedBookIsNeverImportedAndNextBookCanFinish() = runTest {
        val site = Site("one") { listOf("卷一", "卷二") }
        val saved = mutableListOf<String>()
        val manager = manager(site, saved = saved)
        manager.search("卷")
        runCurrent()
        val (first, second) = manager.state.value.results
        manager.enqueue(first)
        manager.enqueue(second)
        manager.cancel(first.key)
        runCurrent()
        assertEquals(listOf(second.title + "=正文第一章"), saved)
        assertTrue(manager.state.value.tasks.isEmpty())
    }

    @Test fun ambiguousZipFallsBackAndOnlyTheNovelBytesArePublished() = runTest {
        val body = "《小说》\n作者：某作者\n第一章 开头\n月色渐明。\n第二章 归来\n结尾。".toByteArray()
        val site = object : BookSite {
            override val id = "镜像"
            override suspend fun search(query: String) = listOf(SiteHit(id, "详情", "小说", "某作者"))
            override suspend fun candidates(hit: SiteHit) = listOf("含两本正文", "说明在前")
            override suspend fun download(url: String, file: File, onBytes: (Long, Long?) -> Unit) {
                ZipOutputStream(file.outputStream()).use { zip ->
                    val first = if (url == "含两本正文") "另一作品.txt" else "下载说明.txt"
                    for ((name, bytes) in listOf(first to "第一章 这里不是小说".toByteArray(), "原著.txt" to body)) {
                        zip.putNextEntry(ZipEntry(name))
                        zip.write(bytes)
                        zip.closeEntry()
                    }
                }
            }
        }
        val storage = ImportedBookStorage(folder.newFolder("library"))
        val repo = InMemoryBookRepository()
        val importer = ImportCoordinator(repo, storage, TextContentLoader())
        val tmp = folder.newFolder("downloads")
        val manager = OnlineBookManager(backgroundScope, listOf(site), tmp, repo.observeBookshelf(), { false },
            save = { file, work ->
                val result = importer.importTxt(file, work.title, work.author)
                LocalDownload(result.book.id, result.duplicate)
            }, io = StandardTestDispatcher(testScheduler))
        manager.search("小说")
        runCurrent()
        manager.enqueue(manager.state.value.results.single())
        manager.state.first { it.notice != null || it.tasks.any { task -> task.phase == DownloadPhase.Failed } }
        val snapshot = storage.restoreCatalog().single()
        val expected = MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
        assertEquals(expected, snapshot.book.fileHash)
        assertArrayEquals(body, snapshot.sourceFile.readBytes())
        assertEquals("某作者", snapshot.book.author)
        assertTrue(tmp.listFiles().isNullOrEmpty())
    }

    @Test fun sizeAndDiskErrorsGiveDifferentAdviceAndOnlyRecoverableErrorsTryMirrors() = runTest {
        val attempted = mutableListOf<String>()
        val site = object : BookSite {
            override val id = "镜像"
            override suspend fun search(query: String) = listOf(SiteHit(id, query, query, "作者"))
            override suspend fun candidates(hit: SiteHit) = listOf(hit.title, "后备" + hit.title)
            override suspend fun download(url: String, file: File, onBytes: (Long, Long?) -> Unit) {
                attempted += url
                when (url) {
                    "空间" -> throw java.io.IOException("No space left on device")
                    "后备混合" -> file.writeText("<html>网站错误</html>")
                    else -> java.io.RandomAccessFile(file, "rw").use { it.setLength(DownloadText.MAX_BODY_BYTES + 1) }
                }
            }
        }
        val tmp = folder.newFolder("downloads")
        val manager = OnlineBookManager(backgroundScope, listOf(site), tmp, flowOf(emptyList()), { false },
            save = { _, _ -> error("无效文件不应入库") }, io = StandardTestDispatcher(testScheduler))
        for ((word, expected) in listOf("过大" to "文件过大，暂不支持导入",
                "混合" to "暂时无法获取完整文件", "空间" to "存储空间不足，请清理后重试")) {
            manager.search(word)
            runCurrent()
            val work = manager.state.value.results.single()
            manager.enqueue(work)
            runCurrent()
            assertEquals(expected, manager.state.value.tasks.single().error)
            assertFalse(attempted.contains("后备空间"))
            assertTrue(tmp.listFiles().isNullOrEmpty())
            manager.dismiss(work.key)
        }
    }

    @Test fun failedStationKeepsPartialResultsAndDoesNotMeanNoMatches() = runTest {
        val healthy = Site("healthy") { if (it == "空") emptyList() else listOf("类似的凡人", "凡人", "推荐") }
        val slow = Site("slow") { delay(20_000); emptyList() }
        val manager = manager(healthy, slow)
        for (word in listOf("凡人", "空")) {
            manager.search(word)
            runCurrent()
            if (word == "凡人") assertEquals(listOf("凡人", "类似的凡人"), manager.state.value.results.map { it.title })
            advanceTimeBy(12_001)
            runCurrent()
            assertEquals(SearchStatus.Incomplete, manager.state.value.status)
        }
        val zero = manager(healthy)
        zero.search("空")
        runCurrent()
        assertEquals(SearchStatus.Complete, zero.state.value.status)
        assertTrue(zero.state.value.results.isEmpty())
    }
}
