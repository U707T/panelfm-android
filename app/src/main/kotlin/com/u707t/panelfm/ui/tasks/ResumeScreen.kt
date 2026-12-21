package com.u707t.panelfm.ui.tasks

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.transfer.ResumeEntry
import com.u707t.panelfm.core.transfer.isActive
import com.u707t.panelfm.core.ui.MtScreenTopBar
import com.u707t.panelfm.core.ui.MtSpec
import com.u707t.panelfm.core.ui.safeAreaPadding
import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 断点续传管理页（v2.7.0「断点续传可见化」）。
 *
 * ## 为什么要这一页
 *
 * 断点续传引擎（`.part` + `resume_entry` 表）一直好用，但**用户完全看不见**：
 * 取消 / 失败 / 进程被杀之后留下的半截文件只存在于数据库里，
 * 既不知道占了多少空间，也没有任何入口清掉 —— 只能等 7 天的 `purgeStale` 自动过期。
 *
 * 这里给三件事：
 *  1. **看得见**：每条断点 = 源文件名 + 进度（`已传 / 总大小`）+ 上次时间；
 *  2. **清得掉**：单条删除 / 全部清空（v2.7.6 起同时尽力清理目标目录里的 `.part`，
 *     见审计 🟡4；清理失败时保留半截文件）；
 *  3. **不误导**：明确写出「记录只是坐标，删记录会顺带清半截文件（失败时保留）」。
 *
 * ⚠️ 刻意**不提供「一键续传」**：续传的入口是「重新发起同一个复制 / 移动」，
 * 引擎会自动按 (source → dest) 命中记录接着写。做一个「从这里继续」按钮等于
 * 在 UI 层重建一遍 `TransferRequest`（源可能已经变了、目标目录可能不可写），
 * 那条链路已经有 `TasksScreen` 的「重试失败项」在管，重复实现只会多一条不一致的路径。
 */
@Composable
fun ResumeScreen(container: AppContainer, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf<List<ResumeEntry>?>(null) }
    var confirmClearAll by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    // 活跃任务（含状态变化：taskEvents 会在任一任务状态变化时发射）。
    // 用它把「正在传的断点」标出来 —— 这类记录的 .part 正被引擎握着锁写，
    // 删记录会卡在目标目录锁上（审计 🟡，见 ResumeActivity.kt 的说明）。
    // 首帧用空列表：`tasks.value` 在组合期读取会触发 lint 的 StateFlowValueCalledInComposition 错误
    // （v2.10.1 CI 抓到）。`taskEvents` 是 StateFlow，订阅后立刻发射当前值，所以这一帧的差异只有
    // 「刚进入页面时短暂不显示『传输中』角标」，不影响任何写入判定。
    val engineTasks by container.engine.taskEvents.collectAsState(initial = emptyList())
    val inFlight = remember(engineTasks) {
        inFlightCoordinates(
            engineTasks.filter { it.state.value.isActive }
                .map { task ->
                    InFlightTransfer(
                        sources = task.request.sources.map { it.toString() },
                        destDir = task.request.destDir.toString(),
                    )
                },
        )
    }

    suspend fun reload() {
        // 先清错误：旧实现只在失败时置位、成功后不清，用户删完记录仍停在错误页。
        error = null
        try {
            entries = withContext(Dispatchers.IO) { container.resumeDao.list() }
        } catch (e: Exception) {
            Logx.w("Resume", "list failed: ${e.message}", e)
            error = e.message ?: "读取断点记录失败"
        }
    }

    LaunchedEffect(Unit) { reload() }

    val list = entries
    val totalBytes = list?.sumOf { it.offset.coerceAtLeast(0) } ?: 0L

    Column(Modifier.fillMaxSize().safeAreaPadding()) {
        MtScreenTopBar(
            title = "断点续传",
            subtitle = when {
                list == null -> "读取中…"
                list.isEmpty() -> "没有断点记录"
                else -> "${list.size} 条 · 已传 ${Fmt.size(totalBytes)}"
            },
            onBack = onBack,
        ) {
            if (!list.isNullOrEmpty()) {
                TextButton(onClick = { confirmClearAll = true }) { Text("清空") }
            }
        }

        when {
            error != null -> Text(
                error!!,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(16.dp),
            )
            list == null -> Text(
                "正在读取…",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp),
            )
            list.isEmpty() -> Text(
                "没有断点记录。\n\n" +
                    "复制 / 移动大文件时取消、失败或应用被杀，会留下半截文件与一条断点记录；" +
                    "下次对同一个文件发起同样的复制时，会自动从断点接着传，不用从头再来。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp),
            )
            else -> {
                Text(
                    "记录只保存「传到哪了」这个坐标；删除记录会同时清理目标目录里的半截文件" +
                        "（清理失败时保留，可手动删除）。重新发起同一个复制即可继续传输。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
                LazyColumn(
                    Modifier.fillMaxSize().padding(horizontal = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(vertical = 4.dp),
                ) {
                    items(list, key = { "${it.source}→${it.dest}" }) { entry ->
                        // 目标目录坐标与引擎里的 request.destDir 对齐（.part 就在这个目录里）
                        val busy = isResumeInFlight(resumeCoordinateOf(entry), inFlight)
                        ResumeRow(
                            entry = entry,
                            inFlight = busy,
                            onDelete = {
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        runCatching { container.resumeDao.clear(entry) }
                                    }
                                    reload()
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    if (confirmClearAll) {
        AlertDialog(
            onDismissRequest = { confirmClearAll = false },
            title = { Text("清空断点记录？") },
            text = {
                Text(
                    "将删除 ${list?.size ?: 0} 条记录，并尝试清理对应的半截文件（失败时保留）。\n" +
                        "正在传输中的记录会保留；清空后再次复制同一个文件会从头开始传。",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmClearAll = false
                    // 清空同样跳过「传输中」的记录：它们的 .part 正在被写，删记录只会让
                    // 正在跑的任务在收尾时找不到续传坐标，还得多等一次目标目录锁（审计 🟡）。
                    val targets = list.orEmpty().filterNot { entry ->
                        isResumeInFlight(resumeCoordinateOf(entry), inFlight)
                    }
                    val skipped = (list?.size ?: 0) - targets.size
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            runCatching { targets.forEach { container.resumeDao.clear(it) } }
                        }
                        reload()
                        if (skipped > 0) {
                            container.browser.showStatus("已清空可清理的记录（$skipped 条传输中的记录已保留）")
                        }
                    }
                }) { Text("清空") }
            },
            dismissButton = { TextButton(onClick = { confirmClearAll = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun ResumeRow(entry: ResumeEntry, inFlight: Boolean, onDelete: () -> Unit) {
    val fraction = if (entry.total > 0) {
        (entry.offset.toFloat() / entry.total).coerceIn(0f, 1f)
    } else 0f

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(MtSpec.CornerMedium))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                entry.source.name,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (inFlight) {
                // 正在传：`.part` 与目标目录锁都在引擎手里，删记录会卡住界面（审计 🟡）
                Text(
                    "传输中",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.padding(end = 8.dp),
                )
            }
            Text(
                "${(fraction * 100).toInt()}%",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Text(
            "已传 ${Fmt.size(entry.offset)} / ${if (entry.total > 0) Fmt.size(entry.total) else "未知"}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            "目标 ${entry.dest.displayPath}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "上次 ${Fmt.time(entry.updatedAt)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            // 传输中禁用删除：不是权限问题，而是这条记录此刻正被引擎使用
            TextButton(onClick = onDelete, enabled = !inFlight) { Text("删除记录") }
        }
    }
}
