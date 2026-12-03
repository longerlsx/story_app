package com.longerlsx.storyapp.feature.source

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import com.longerlsx.storyapp.LibraryInitializationState
import com.longerlsx.storyapp.StoryApplication
import com.longerlsx.storyapp.app.ReadyStoryApp
import com.longerlsx.storyapp.core.model.ImportSourceType
import com.longerlsx.storyapp.data.online.BookSite
import com.longerlsx.storyapp.data.online.LocalDownload
import com.longerlsx.storyapp.data.online.OnlineBookManager
import com.longerlsx.storyapp.data.online.SearchStatus
import com.longerlsx.storyapp.data.online.SiteHit
import com.longerlsx.storyapp.ui.theme.StoryAppTheme
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class OnlineBookNavigationTest {
    @get:Rule val compose = createComposeRule()
    private val app: StoryApplication = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private val localTitle = "中国小说史略"
    private val missingAuthor = "《本地旧本》\n\n第一章 初遇\n这是一段用来验证返回原书的测试正文。"

    @After fun finishRequests() = scope.cancel()

    @Test
    fun openedLocalBookReturnsToSameWorkAndOffsetAfterLateResults() {
        val late = CompletableDeferred<Unit>()
        val originals = (1..8).map { "一卷$it" } + localTitle + (1..20).map { "随笔$it" }
        val fast = FixtureSite("fast", search = { originals })
        val slow = FixtureSite("slow", search = { late.await(); (1..6).map { "三卷$it" } })
        importLocal(localTitle, "《$localTitle》\n作者：鲁迅\n\n第一章 序言\n这里是打开已有书测试的正文。")
        val manager = launch(fast, slow)
        submit("鲁迅")
        compose.waitUntil(7_000) { manager.state.value.results.size == originals.size }
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(8)
        val opener = compose.onNodeWithContentDescription("打开《$localTitle》")
        val before = opener.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        opener.performClick()
        awaitReader()
        late.complete(Unit)
        compose.waitUntil(6_000) { manager.state.value.status == SearchStatus.Complete }
        device.pressBack()
        compose.onNode(hasSetTextAction()).assertTextContains("鲁迅")
        val after = opener.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        assertEquals("开书行在视口内的像素位置", before, after, 1f)
        device.pressBack()
        compose.onNodeWithText("按最近阅读").assertIsDisplayed()
        compose.onNodeWithText("搜书").performClick()
        assertEmptySearch()
        submit("鲁迅")
        compose.waitUntil(7_000) { manager.state.value.status == SearchStatus.Complete }
        compose.onNodeWithText("「鲁迅」相关作品").assertIsDisplayed()
    }

    @Test
    fun changingQueryAndLeavingSearchPreservesDownloadAndOpensOriginalAfterHashMatch() {
        val release = CompletableDeferred<Unit>()
        val downloaded = "在线书名"
        val site = FixtureSite("fixture", search = { query -> if (query == downloaded) listOf(downloaded) else listOf("另一部作品") },
            write = { _, target -> release.await(); target.writeText(missingAuthor) })
        val old = importLocal("本地旧本", missingAuthor)
        val sizeBefore = runBlocking { app.bookRepository.observeBookshelf().first().size }
        val manager = launch(site)
        submit(downloaded)
        val downloadButton = "下载《$downloaded》"
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription(downloadButton).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription(downloadButton).performClick()
        submit("另一部作品")
        compose.onNode(hasSetTextAction()).performTextReplacement("还没提交的词")
        compose.onNodeWithContentDescription("返回书架").performClick()
        compose.onNodeWithText("下载任务").assertIsDisplayed()
        release.complete(Unit)
        compose.waitUntil(6_000) { manager.state.value.tasks.isEmpty() }
        assertEquals(sizeBefore, runBlocking { app.bookRepository.observeBookshelf().first().size })
        compose.onNodeWithText("搜书").performClick()
        assertEmptySearch()
        submit(downloaded)
        val openButton = "打开《$downloaded》"
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription(openButton).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription(openButton).performClick()
        awaitReader()
        device.pressBack()
        compose.onNode(hasSetTextAction()).assertTextContains(downloaded)
        compose.waitUntil(4_000) { runBlocking { app.anchorStore.getLastOpenedBookId() } == old }
    }

    @Test
    fun clearButtonDropsResultsWhileQueuedBookCanStillUseLateSource() {
        val title = "迟到的书" + System.nanoTime()
        val late = CompletableDeferred<Unit>()
        val fast = FixtureSite("fast", search = { listOf(title) }, write = { _, file -> file.writeText("") })
        val slow = FixtureSite("slow", search = { late.await(); listOf(title) }, write = { _, file ->
            file.writeText("《$title》\n第一章 启程\n迟到的镜像也有完整的正文。")
        })
        val manager = launch(fast, slow)
        submit(title)
        val button = "下载《$title》"
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription(button).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription(button).performClick()
        compose.onNodeWithContentDescription("清空关键词").performClick()
        assertEmptySearch()
        late.complete(Unit)
        compose.waitUntil(6_000) { manager.state.value.tasks.isEmpty() }
        assertEmptySearch()
        assertEquals(1, runBlocking { app.bookRepository.observeBookshelf().first().count { it.title == title } })
    }

    @Test
    fun erasingInputEndsAnUnfinishedSearchAndLeavesTheFieldReadyForANewQuery() {
        val late = CompletableDeferred<Unit>()
        val fast = FixtureSite("fast", search = { listOf(it) })
        val slow = FixtureSite("slow", search = { late.await(); listOf(it + "下卷") })
        val manager = launch(fast, slow)
        submit("待查")
        compose.waitUntil(5_000) { manager.state.value.results.size == 1 }
        compose.onNode(hasSetTextAction()).performTextReplacement("")
        assertEmptySearch()
        late.complete(Unit)
        submit("新查询")
        compose.waitUntil(5_000) { manager.state.value.status == SearchStatus.Complete }
        compose.onNodeWithText("新查询下卷").assertIsDisplayed()
        compose.onNodeWithText("待查下卷").assertDoesNotExist()
    }

    @Test
    fun completedAndFailedDownloadsDoNotOverlayOrReplaceReader() {
        val release = CompletableDeferred<Unit>()
        val offlineTitle = "失效的作品"
        val newTitle = "新书" + System.nanoTime()
        importLocal(localTitle, "《$localTitle》\n作者：鲁迅\n\n第一章 序言\n这里是打开已有书测试的正文。")
        val site = FixtureSite("fixture", search = { listOf(localTitle, newTitle, offlineTitle) }, write = { url, file ->
            release.await()
            if (url.endsWith(offlineTitle)) throw java.io.IOException("作品地址已失效")
            file.writeText("《$newTitle》\n第一章 新书\n这里是后台导入的中文正文。")
        })
        val manager = launch(site)
        submit("鲁迅")
        compose.waitUntil(5_000) { manager.state.value.results.size == 3 }
        compose.onNodeWithContentDescription("下载《$newTitle》").performClick()
        compose.onNodeWithContentDescription("下载《$offlineTitle》").performClick()
        compose.onNodeWithContentDescription("打开《$localTitle》").performClick()
        awaitReader()
        release.complete(Unit)
        compose.waitUntil(6_000) {
            manager.state.value.tasks.singleOrNull()?.phase == com.longerlsx.storyapp.data.online.DownloadPhase.Failed
        }
        compose.onNodeWithContentDescription("返回").assertIsDisplayed()
        compose.onNodeWithText("《$newTitle》已加入书架").assertDoesNotExist()
        compose.onNodeWithText("暂时无法获取完整文件", substring = true).assertDoesNotExist()
        device.pressBack()
        compose.onNodeWithContentDescription("打开《$newTitle》").assertIsDisplayed()
        compose.onNodeWithText("暂时无法获取完整文件", substring = true).assertIsDisplayed()
        compose.onNodeWithText("《$newTitle》已加入书架").assertDoesNotExist()
    }

    private fun importLocal(title: String, text: String): String = runBlocking {
        app.awaitLibraryReady()
        app.importCoordinator.importTxt("$title.txt", text.toByteArray(), ImportSourceType.LOCAL_FILE).book.id
    }

    private fun launch(vararg sources: BookSite): OnlineBookManager {
        val manager = OnlineBookManager(scope, sources.toList(), File(app.cacheDir, "online-navigation"),
            app.bookRepository.observeBookshelf(), isOffline = { false }, save = { file, work ->
                val result = app.importCoordinator.importTxt(file, work.title, work.author)
                LocalDownload(result.book.id, result.duplicate)
            })
        val ready = runBlocking { app.awaitLibraryReady() } as LibraryInitializationState.Ready
        compose.setContent { StoryAppTheme { ReadyStoryApp(app, ready, null, {}, manager) } }
        // A previous normal reading session can be the launch destination.
        compose.waitUntil(8_000) {
            compose.onAllNodesWithText("搜书").fetchSemanticsNodes().isNotEmpty() ||
                compose.onAllNodesWithContentDescription("返回").fetchSemanticsNodes().isNotEmpty()
        }
        if (compose.onAllNodesWithText("搜书").fetchSemanticsNodes().isEmpty()) device.pressBack()
        compose.onNodeWithText("搜书").performClick()
        return manager
    }

    private fun submit(query: String) {
        compose.onNode(hasSetTextAction()).performTextReplacement(query)
        compose.onNodeWithText("搜索").performClick()
    }

    private fun assertEmptySearch() {
        compose.onNodeWithText("想找哪本书？").assertIsDisplayed()
        assertEquals("", compose.onNode(hasSetTextAction()).fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        compose.onNode(hasScrollToIndexAction()).assertDoesNotExist()
    }

    private fun awaitReader() = compose.waitUntil(5_000) {
        compose.onAllNodesWithContentDescription("返回").fetchSemanticsNodes().isNotEmpty()
    }

    private class FixtureSite(
        override val id: String,
        val search: suspend (String) -> List<String>,
        val write: suspend (String, File) -> Unit = { _, _ -> error("不应下载已在书架的书") },
    ) : BookSite {
        override suspend fun search(query: String) = search.invoke(query).map { SiteHit(id, "$id/$it", it, "鲁迅") }
        override suspend fun candidates(hit: SiteHit) = listOf(hit.detailUrl)
        override suspend fun download(url: String, file: File, onBytes: (Long, Long?) -> Unit) = write(url, file)
    }
}
