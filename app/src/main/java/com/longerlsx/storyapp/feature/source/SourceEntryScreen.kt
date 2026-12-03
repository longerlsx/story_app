package com.longerlsx.storyapp.feature.source

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.longerlsx.storyapp.core.model.Book
import com.longerlsx.storyapp.data.online.BookTask
import com.longerlsx.storyapp.data.online.OnlineBookState
import com.longerlsx.storyapp.data.online.OnlineWork
import com.longerlsx.storyapp.data.online.SearchStatus
import com.longerlsx.storyapp.feature.bookshelf.LibrarySystemBars
import com.longerlsx.storyapp.feature.bookshelf.SearchIcon

@Composable
internal fun SourceEntryScreen(
    state: OnlineBookState,
    books: List<Book>,
    onSearch: (String) -> Unit,
    onDownload: (OnlineWork) -> Unit,
    onRetry: (String) -> Unit,
    onCancel: (String) -> Unit,
    onOpen: (String) -> Unit,
    onBack: () -> Unit,
) {
    LibrarySystemBars()
    BackHandler(onBack = onBack)
    var input by rememberSaveable { mutableStateOf(state.query) }
    val focus = LocalFocusManager.current
    val scroll = rememberResultScroll(state.query)
    val tasks = remember(state.tasks) { state.tasks.associateBy { it.work.key } }
    fun editQuery(value: String) {
        input = value.ifBlank { "" }
        if (input.isEmpty()) onSearch("")
    }

    fun submit(value: String) {
        if (value.isBlank()) return
        input = value.trim()
        focus.clearFocus()
        onSearch(input)
    }
    Scaffold(containerColor = MaterialTheme.colorScheme.background) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).imePadding().padding(horizontal = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack, modifier = Modifier.semantics { contentDescription = "返回书架" }) {
                    Text("←", style = MaterialTheme.typography.headlineSmall)
                }
                Text("搜书", Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = input,
                    onValueChange = ::editQuery,
                    modifier = Modifier.weight(1f).semantics { contentDescription = "书名或作者" },
                    placeholder = { Text("输入书名或作者") },
                    singleLine = true,
                    leadingIcon = { SearchIcon() },
                    trailingIcon = if (input.isEmpty()) null else {
                        { IconButton(onClick = { editQuery("") }, modifier = Modifier.semantics { contentDescription = "清空关键词" }) { Text("×") } }
                    },
                    shape = RoundedCornerShape(12.dp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { submit(input) }),
                )
                Button(onClick = { submit(input) }, enabled = input.isNotBlank(), contentPadding = PaddingValues(horizontal = 16.dp)) {
                    Text("搜索")
                }
            }
            if (state.results.isEmpty()) {
                EmptySearchState(state.status, onRetry = { submit(state.query) })
            } else {
                LazyColumn(state = scroll.list, modifier = Modifier.fillMaxWidth().weight(1f)) {
                    item { SearchResultSummary(state, onRetry = { submit(state.query) }) }
                    items(state.results, key = OnlineWork::key) { work ->
                        val localId = state.localId(work, books)
                        SearchResultRow(work, tasks[work.key], localId != null, onDownload = { onDownload(work) }, onOpen = {
                            if (localId != null) {
                                scroll.openingKey = work.key
                                onOpen(localId)
                            }
                        }, onRetry = onRetry, onCancel = onCancel)
                    }
                }
                // A late site may have reordered the list while the reader was covering it.
                LaunchedEffect(scroll) {
                    scroll.restore(state.results)
                }
            }
        }
    }
}

@Composable
private fun SearchResultSummary(state: OnlineBookState, onRetry: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("「${state.query}」相关作品", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        Text("${state.results.size} 部", style = MaterialTheme.typography.bodySmall)
    }
    when (state.status) {
        SearchStatus.Searching -> Text("正在查找更多结果…", style = MaterialTheme.typography.bodySmall)
        SearchStatus.Incomplete, SearchStatus.Offline -> Row(verticalAlignment = Alignment.CenterVertically) {
            val message = if (state.status == SearchStatus.Offline) "当前无网络" else "部分查询未完成，已有结果可下载。"
            Text(message, Modifier.weight(1f), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = onRetry) { Text("重试") }
        }
        else -> Unit
    }
}

@Composable
private fun EmptySearchState(status: SearchStatus, onRetry: () -> Unit) {
    val (title, hint) = when (status) {
        SearchStatus.Idle -> "想找哪本书？" to "输入书名或作者，找到后即可下载到书架。"
        SearchStatus.Searching -> "正在搜索…" to "找到的作品会陆续显示。"
        SearchStatus.Complete -> "没找到相关书籍" to "试试简短的书名，或输入作者名。"
        SearchStatus.Incomplete -> "搜索未完成" to "部分查询暂时没有响应，可以再试一次。"
        SearchStatus.Offline -> "当前无网络" to "恢复网络后可以重试。书架中的书仍可离线阅读。"
    }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(hint, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (status == SearchStatus.Searching) LinearProgressIndicator()
        if (status == SearchStatus.Incomplete || status == SearchStatus.Offline) {
            TextButton(onClick = onRetry) { Text("重新搜索") }
        }
    }
}

@Composable
private fun SearchResultRow(
    work: OnlineWork,
    task: BookTask?,
    local: Boolean,
    onDownload: () -> Unit,
    onOpen: () -> Unit,
    onRetry: (String) -> Unit,
    onCancel: (String) -> Unit,
) {
    Column {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(work.title, style = MaterialTheme.typography.titleMedium)
                    work.author?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                    val meta = listOfNotNull(work.complete?.let { if (it) "完结" else "连载" }, work.sizeLabel, "已在书架".takeIf { local })
                    if (meta.isNotEmpty()) Text(meta.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (!local && task != null) TaskStatus(task)
                }
                when {
                    local -> OutlinedButton(onClick = onOpen, modifier = Modifier.semantics { contentDescription = "打开《${work.title}》" }) { Text("打开") }
                    task != null -> TaskAction(task, onRetry, onCancel)
                    else -> Button(onClick = onDownload, modifier = Modifier.semantics { contentDescription = "下载《${work.title}》" }) { Text("下载") }
                }
            }
            if (!local && task != null) TaskProgress(task)
        }
    }
}

private data class ResultAnchor(val key: String, val offset: Int)

private class ResultScroll(
    val list: LazyListState = LazyListState(),
    var pending: ResultAnchor? = null,
) {
    var openingKey: String? = null

    fun anchor(): ResultAnchor? {
        val visible = list.layoutInfo.visibleItemsInfo
        val item = visible.firstOrNull { it.key == openingKey } ?: visible.firstOrNull() ?: return pending
        val key = item.key as? String ?: return null
        return ResultAnchor(key, item.offset)
    }

    suspend fun restore(results: List<OnlineWork>) {
        val anchor = pending ?: return
        val index = results.indexOfFirst { it.key == anchor.key }
        // The result summary occupies the first list item.
        if (index >= 0) list.scrollToItem(index + 1, -anchor.offset)
        pending = null
    }
}

@Composable
private fun rememberResultScroll(query: String): ResultScroll {
    val saver = remember(query) {
        listSaver<ResultScroll, Any>(
            save = { scroll ->
                val anchor = scroll.anchor()
                listOf(query, scroll.list.firstVisibleItemIndex, scroll.list.firstVisibleItemScrollOffset, anchor?.key.orEmpty(), anchor?.offset ?: 0)
            },
            restore = { values ->
                if (values[0] != query) ResultScroll() else ResultScroll(
                    LazyListState(values[1] as Int, values[2] as Int),
                    (values[3] as String).takeIf { it.isNotEmpty() }?.let { ResultAnchor(it, values[4] as Int) },
                )
            },
        )
    }
    return rememberSaveable(query, saver = saver) { ResultScroll() }
}
