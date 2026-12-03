package com.longerlsx.storyapp.feature.source

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.longerlsx.storyapp.data.online.BookTask
import com.longerlsx.storyapp.data.online.DownloadPhase

@Composable
internal fun DownloadTaskStrip(
    tasks: List<BookTask>,
    onRetry: (String) -> Unit,
    onCancel: (String) -> Unit,
    onDismiss: (String) -> Unit,
) {
    if (tasks.isEmpty()) return
    var expanded by rememberSaveable { mutableStateOf(true) }
    val colors = MaterialTheme.colorScheme
    val failures = tasks.count { it.phase == DownloadPhase.Failed }
    Surface(
        modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp),
        color = colors.surfaceVariant,
        shape = RoundedCornerShape(12.dp),
    ) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .clickable { expanded = !expanded }
                    .semantics { stateDescription = if (expanded) "已展开" else "已收起" }
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("下载任务", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                val summary = if (failures > 0) "${tasks.size} 项 · $failures 项失败" else "${tasks.size} 项"
                Text(summary, style = MaterialTheme.typography.bodySmall)
                Text(if (expanded) "收起" else "展开", style = MaterialTheme.typography.labelMedium, color = colors.primary)
            }
            if (expanded) {
                tasks.forEach { task ->
                    HorizontalDivider(color = colors.outlineVariant)
                    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(task.work.title, style = MaterialTheme.typography.titleSmall)
                                TaskStatus(task)
                            }
                            TaskAction(task, onRetry, onCancel)
                            if (task.phase == DownloadPhase.Failed) {
                                TextButton(onClick = { onDismiss(task.work.key) }, contentPadding = PaddingValues(4.dp)) {
                                    Text("关闭")
                                }
                            }
                        }
                        TaskProgress(task)
                    }
                }
            } else {
                val current = tasks.firstOrNull { it.phase != DownloadPhase.Failed } ?: tasks.first()
                Text(current.work.title, Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.titleSmall)
                Column(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp)) {
                    TaskStatus(current)
                    TaskProgress(current)
                }
            }
        }
    }
}

@Composable
internal fun TaskStatus(task: BookTask) {
    val label = when (task.phase) {
        DownloadPhase.Queued -> "排队中"
        DownloadPhase.Fetching -> "获取中…"
        DownloadPhase.Downloading -> task.percent?.let { "下载中 $it%" } ?: "下载中…"
        DownloadPhase.Importing -> "正在加入书架…"
        DownloadPhase.Failed -> task.error?.let { "下载失败 · $it" } ?: "下载失败"
    }
    Text(
        label,
        style = MaterialTheme.typography.bodySmall,
        color = if (task.phase == DownloadPhase.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
    )
}

@Composable
internal fun TaskAction(task: BookTask, onRetry: (String) -> Unit, onCancel: (String) -> Unit) {
    if (task.phase == DownloadPhase.Importing) return
    val failed = task.phase == DownloadPhase.Failed
    TextButton(onClick = { if (failed) onRetry(task.work.key) else onCancel(task.work.key) }) {
        Text(if (failed) "重试" else "取消")
    }
}

@Composable
internal fun TaskProgress(task: BookTask) {
    if (task.phase == DownloadPhase.Queued || task.phase == DownloadPhase.Failed) return
    val modifier = Modifier.fillMaxWidth().padding(top = 4.dp).height(3.dp)
    val progress = task.percent
    if (task.phase == DownloadPhase.Downloading && progress != null) {
        LinearProgressIndicator(progress = { progress / 100f }, modifier = modifier)
    } else {
        LinearProgressIndicator(modifier = modifier)
    }
}
