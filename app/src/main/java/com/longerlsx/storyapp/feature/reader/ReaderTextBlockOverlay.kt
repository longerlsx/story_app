package com.longerlsx.storyapp.feature.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.longerlsx.storyapp.data.reader.TextBlockPiece
import com.longerlsx.storyapp.data.reader.TextBlockRule
import com.longerlsx.storyapp.data.reader.TextBlockRules
import com.longerlsx.storyapp.data.reader.TextBlockUndo
import com.longerlsx.storyapp.data.reader.TextProjection
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ReaderBlockTarget(
    val projection: TextProjection,
    val pieces: List<TextBlockPiece>,
    val pressedIndex: Int,
)

internal class ReaderTextBlockUiState {
    var target by mutableStateOf<ReaderBlockTarget?>(null)
        private set
    var showMenu by mutableStateOf(false)
        private set
    var managing by mutableStateOf(false)
        private set
    val selectionOpen get() = target != null
    val highlightRange: IntRange? get() = target?.let { selection ->
        selection.pieces[selection.pressedIndex].let { it.start until it.end }
    }

    fun openSelection(projection: TextProjection, rawOffset: Int, listening: Boolean) {
        val pieces = projection.piecesAt(rawOffset)
        if (pieces.isEmpty()) return
        val index = pieces.indexOfFirst { rawOffset < it.end }.let { if (it < 0) pieces.lastIndex else it }
        target = ReaderBlockTarget(projection, pieces, index)
        managing = false
        showMenu = listening
    }

    fun openEditor() { showMenu = false }

    fun openManagement() {
        close()
        managing = true
    }

    fun close() {
        target = null
        showMenu = false
        managing = false
    }
}

private data class ReaderBlockMessage(val label: String, val undo: TextBlockUndo)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BoxScope.ReaderTextBlockOverlay(
    state: ReaderTextBlockUiState,
    store: TextBlockRules,
    palette: ReaderThemePalette,
    onReadHere: () -> Unit,
    undoBottomPadding: Dp = 0.dp,
) {
    val rules by store.rules.collectAsState()
    var notice by remember(state) { mutableStateOf<ReaderBlockMessage?>(null) }
    var saving by remember(state) { mutableStateOf(false) }
    var failure by remember(state) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    fun <T> persist(write: () -> T, applied: (T) -> Unit) {
        if (saving) return
        saving = true
        failure = null
        scope.launch {
            try {
                applied(withContext(Dispatchers.IO) { write() })
            } catch (_: IOException) {
                failure = "规则保存失败，请重试。"
            } finally {
                saving = false
            }
        }
    }
    val close = {
        if (!saving) {
            failure = null
            state.close()
        }
    }
    val accessibility = LocalAccessibilityManager.current
    LaunchedEffect(notice) {
        if (notice != null) {
            delay(accessibility?.calculateRecommendedTimeoutMillis(5_000L, containsText = true, containsControls = true) ?: 5_000L)
            notice = null
        }
    }
    val undo: () -> Unit = {
        notice?.let { message ->
            persist({ store.undo(message.undo) }) { notice = null }
        }
    }
    val target = state.target
    if (!state.managing && target == null) {
        notice?.let {
            ReaderBlockUndoBar(failure ?: it.label, palette, undo, Modifier.align(Alignment.BottomCenter)
                .padding(start = 12.dp, end = 12.dp, bottom = undoBottomPadding + 8.dp))
        }
        return
    }

    ModalBottomSheet(
        onDismissRequest = close,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = palette.surface,
        contentColor = palette.content,
    ) {
        Column(
            Modifier.fillMaxWidth().heightIn(max = (LocalConfiguration.current.screenHeightDp * 0.8f).dp)
                .padding(start = 20.dp, end = 20.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            failure?.let { Text(it, color = palette.content) }
            when {
                state.managing -> {
                    ReaderBlockSheetHeader("屏蔽规则管理", palette, close)
                    Text("规则用于所有书籍，停用后可恢复原文。", color = palette.subtleContent)
                    if (rules.isEmpty()) Text("还没有屏蔽规则。长按正文即可添加。", modifier = Modifier.padding(vertical = 20.dp))
                    else LazyColumn(Modifier.weight(1f, fill = false)) {
                        items(rules, key = { it.key }) { rule ->
                            ReaderBlockRuleItem(rule, palette, onToggle = { enabled ->
                                persist({ store.setEnabled(rule, enabled) }) { notice = null }
                            }, onDelete = {
                                persist({ store.delete(rule) }) { token ->
                                    token?.let { notice = ReaderBlockMessage("已删除 1 条规则", it) }
                                }
                            })
                        }
                    }
                    notice?.let { ReaderBlockUndoBar(it.label, palette, undo) }
                }
                target != null && state.showMenu -> {
                    ReaderBlockSheetHeader("正文操作", palette, close)
                    Text(target.pieces[target.pressedIndex].text, maxLines = 3, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth().background(palette.background, RoundedCornerShape(12.dp)).padding(12.dp))
                    ReaderBlockMenuItem("从此处朗读", palette) { onReadHere(); state.close() }
                    HorizontalDivider(color = palette.outline)
                    ReaderBlockMenuItem("屏蔽此文本", palette, state::openEditor)
                }
                target != null -> ReaderTextBlockEditor(target, rules, palette, saving, close) { candidates ->
                    persist({ store.add(candidates) }) { token ->
                        token?.let { notice = ReaderBlockMessage("已加入 ${it.changes.size} 条屏蔽", it) }
                        state.close()
                    }
                }
            }
        }
    }
}

@Composable
internal fun ReaderBlockSheetHeader(title: String, palette: ReaderThemePalette, onClose: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        TextButton(onClick = onClose) { Text("关闭", color = palette.accent) }
    }
}

@Composable
private fun ReaderBlockMenuItem(text: String, palette: ReaderThemePalette, action: () -> Unit) {
    Text(text, Modifier.fillMaxWidth().clickable(onClick = action).padding(vertical = 16.dp),
        color = palette.content, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun ReaderBlockRuleItem(rule: TextBlockRule, palette: ReaderThemePalette, onToggle: (Boolean) -> Unit, onDelete: () -> Unit) {
    var expanded by remember(rule.key) { mutableStateOf(false) }
    var overflows by remember(rule.key) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).clickable(enabled = expanded || overflows) { expanded = !expanded }.padding(vertical = 4.dp)) {
            Text(rule.text, maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis,
                onTextLayout = { if (!expanded) overflows = it.hasVisualOverflow })
            val status = if (rule.enabled) "已启用" else "已停用"
            val kind = listOfNotNull(if (rule.varyUrl) "不同网址" else null, if (rule.varyNumber) "不同数字" else null)
                .joinToString("、").ifEmpty { "固定文本" }
            Text("$status · $kind", style = MaterialTheme.typography.bodySmall, color = palette.subtleContent)
        }
        Switch(checked = rule.enabled, onCheckedChange = onToggle,
            modifier = Modifier.semantics { contentDescription = "启用规则：${rule.text}" })
        TextButton(onClick = onDelete, modifier = Modifier.semantics { contentDescription = "删除规则：${rule.text}" }) {
            Text("删除", color = palette.accent)
        }
    }
    HorizontalDivider(color = palette.outline)
}

@Composable
private fun ReaderBlockUndoBar(label: String, palette: ReaderThemePalette, onUndo: () -> Unit, modifier: Modifier = Modifier) {
    // Only the action owns pointer input. Taps and page swipes can pass through the message body.
    Row(modifier.fillMaxWidth().background(palette.content, RoundedCornerShape(12.dp))
        .padding(start = 16.dp, end = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), color = palette.surface)
        TextButton(onClick = onUndo) { Text("撤销", color = palette.surface, fontWeight = FontWeight.Bold) }
    }
}
