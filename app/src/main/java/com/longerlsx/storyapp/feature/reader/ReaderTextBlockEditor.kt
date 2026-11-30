package com.longerlsx.storyapp.feature.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.longerlsx.storyapp.data.reader.TextBlockPreview
import com.longerlsx.storyapp.data.reader.TextBlockRule
import com.longerlsx.storyapp.data.reader.TextProjection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun ColumnScope.ReaderTextBlockEditor(
    target: ReaderBlockTarget,
    existing: List<TextBlockRule>,
    palette: ReaderThemePalette,
    saving: Boolean,
    onClose: () -> Unit,
    onAdd: (List<TextBlockRule>) -> Unit,
) {
    var picked by remember(target) { mutableStateOf(setOf(target.pressedIndex)) }
    var draft by remember(target) { mutableStateOf<String?>(null) }
    val variants = remember(target) { mutableStateMapOf<String, Pair<Boolean, Boolean>>() }
    val runs = remember(target, picked) { TextProjection.selectedRuns(target.pieces, picked) }
    val candidates = (draft?.let { listOf(it) } ?: runs).map { text ->
        val options = variants[text]
        TextBlockRule(text, varyUrl = options?.first == true, varyNumber = options?.second == true)
    }.distinctBy { it.key }
    val known = remember(existing) { existing.associateBy { it.key } }
    val previews by key(target, candidates) {
        produceState<Map<String, TextBlockPreview>?>(null) {
            value = withContext(Dispatchers.Default) {
                candidates.filter { it.valid }.associate { it.key to target.projection.preview(it) }
            }
        }
    }
    val pending = candidates.filter { it.valid && known[it.key]?.enabled != true }
    val canAdd = pending.isNotEmpty() && candidates.all { it.valid } && previews != null

    ReaderBlockSheetHeader("屏蔽文本", palette, onClose)
    Column(
        Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (draft == null) {
            Text("勾选要屏蔽的片段。相邻片段合为一条，隔开的分别保存。", color = palette.subtleContent,
                style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("原段落", Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                val all = picked.size == target.pieces.size
                TextButton(onClick = { picked = if (all) emptySet() else target.pieces.indices.toSet() }) {
                    Text(if (all) "清空选择" else "选整段", color = palette.accent)
                }
                TextButton(onClick = { draft = runs.single() }, enabled = runs.size == 1) {
                    Text("编辑", color = if (runs.size == 1) palette.accent else palette.subtleContent.copy(alpha = 0.45f))
                }
            }
            val list = rememberLazyListState(initialFirstVisibleItemIndex = (target.pressedIndex - 1).coerceAtLeast(0))
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 180.dp)
                .background(palette.background, RoundedCornerShape(12.dp)), state = list) {
                itemsIndexed(target.pieces, key = { _, piece -> piece.start }) { index, piece ->
                    val checked = index in picked
                    Row(Modifier.fillMaxWidth()
                        .toggleable(checked, role = Role.Checkbox) {
                            picked = if (it) picked + index else picked - index
                        }
                        .semantics { contentDescription = "选择片段：${piece.text}" }
                        .background(if (checked) palette.accent.copy(alpha = 0.12f) else palette.background)
                        .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = checked, onCheckedChange = null, colors = CheckboxDefaults.colors(checkedColor = palette.accent))
                        Text(piece.text, color = palette.content)
                    }
                }
            }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("要屏蔽的文字", Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                TextButton(onClick = { draft = null }) { Text("返回选择", color = palette.accent) }
            }
            val focus = remember { FocusRequester() }
            LaunchedEffect(focus) { focus.requestFocus() }
            OutlinedTextField(
                value = draft.orEmpty(), onValueChange = { draft = it },
                modifier = Modifier.fillMaxWidth().focusRequester(focus).semantics { contentDescription = "要屏蔽的文字" },
                minLines = 2, maxLines = 5,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = palette.content),
            )
        }
        if (runs.size > 1 && draft == null) {
            Text("每条规则都用于所有书籍，单独出现时也会隐藏。", color = palette.subtleContent,
                style = MaterialTheme.typography.bodySmall)
        }
        if (candidates.isEmpty()) Text("尚未选择片段", color = palette.subtleContent)
        candidates.forEach { rule ->
            Column(Modifier.fillMaxWidth().background(palette.background, RoundedCornerShape(12.dp)).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (candidates.size > 1) Text(rule.text, fontWeight = FontWeight.SemiBold)
                if (!rule.valid) {
                    val problem = if ('\n' in rule.text || '\r' in rule.text) "每条规则只能包含一个自然段内的文字。"
                        else "至少需要 2 个文字或数字，请编辑或取消此项。"
                    Text(problem, color = palette.content)
                } else {
                    ReaderBlockMatchPreview(rule, previews?.get(rule.key), candidates.size == 1, palette) { changed ->
                        variants[rule.text] = changed.varyUrl to changed.varyNumber
                    }
                    when (known[rule.key]?.enabled) {
                        true -> Text("已启用，自动略过", style = MaterialTheme.typography.bodySmall, color = palette.subtleContent)
                        false -> Text("已停用，将重新启用", style = MaterialTheme.typography.bodySmall, color = palette.subtleContent)
                        null -> Unit
                    }
                }
            }
        }
    }
    val label = when {
        pending.isEmpty() -> "加入屏蔽"
        pending.size > 1 -> "分别屏蔽 ${pending.size} 条"
        draft != null && previews?.get(pending.single().key)?.count == 0 -> "保存规则"
        else -> "加入屏蔽 1 条"
    }
    Button(onClick = { onAdd(pending) }, enabled = canAdd && !saving, modifier = Modifier.fillMaxWidth(),
        colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = palette.onAccent)) {
        Text(label)
    }
}

@Composable
private fun ReaderBlockMatchPreview(
    rule: TextBlockRule, result: TextBlockPreview?, single: Boolean, palette: ReaderThemePalette, onChanged: (TextBlockRule) -> Unit,
) {
    if (rule.hasUrl) ReaderBlockVariant("同时匹配不同网址", rule.varyUrl, rule.varyUrl || rule.canVaryUrl, palette) {
        onChanged(rule.copy(varyUrl = it))
    }
    if (rule.hasNumber) ReaderBlockVariant("同时匹配不同数字", rule.varyNumber, rule.varyNumber || rule.canVaryNumber, palette) {
        onChanged(rule.copy(varyNumber = it))
    }
    if ((rule.hasUrl && !rule.canVaryUrl) || (rule.hasNumber && !rule.canVaryNumber)) {
        Text("启用变体需保留至少 4 个固定汉字或字母。", style = MaterialTheme.typography.bodySmall, color = palette.subtleContent)
    }
    if (result == null) {
        Text("正在核对本章命中…", color = palette.subtleContent)
        return
    }
    Text("本章命中 ${result.count} 处", fontWeight = FontWeight.SemiBold)
    if (result.count == 0) Text("本章未命中。保存后，所有书籍遇到这段文字时都会屏蔽。", color = palette.subtleContent,
        style = MaterialTheme.typography.bodySmall)
    if (result.count >= 10) Text("命中较多，请核对下方预览。", color = palette.accent)
    result.excerpts.take(if (single) 2 else 1).forEach { excerpt ->
        Text(buildAnnotatedString {
            append(excerpt.text)
            addStyle(SpanStyle(background = palette.accent.copy(alpha = 0.18f), fontWeight = FontWeight.SemiBold), excerpt.start, excerpt.end)
        }, style = MaterialTheme.typography.bodyMedium, color = palette.content)
    }
}

@Composable
private fun ReaderBlockVariant(label: String, checked: Boolean, enabled: Boolean, palette: ReaderThemePalette, onChanged: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChanged)
        .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), color = if (enabled) palette.content else palette.subtleContent)
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}
