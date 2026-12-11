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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.data.TaskRecord
import com.u707t.panelfm.core.data.TaskRecordStatus
import com.u707t.panelfm.core.transfer.TaskState
import com.u707t.panelfm.core.transfer.TransferTaskSnapshot
import com.u707t.panelfm.core.transfer.hasFailures
import com.u707t.panelfm.core.transfer.isActive
import com.u707t.panelfm.core.transfer.isFinished
import com.u707t.panelfm.core.transfer.itemProgress
import com.u707t.panelfm.core.transfer.overallProgress
import com.u707t.panelfm.core.transfer.sortedForDisplay
import com.u707t.panelfm.core.ui.FileIcon
import com.u707t.panelfm.core.ui.MtListRow
import com.u707t.panelfm.core.ui.MtScreenTopBar
import com.u707t.panelfm.core.ui.MtSpec
import com.u707t.panelfm.core.ui.safeAreaPadding
import com.u707t.panelfm.core.ui.ThinProgressBar
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.ui.browser.enqueueChecked
import com.u707t.panelfm.ui.browser.enqueueDetailed
import com.u707t.panelfm.ui.browser.transferRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 传输任务页（v2.3.0：明细按 MT 进度块的键值结构重排）：
 *
 * ```
 * [进行中]  复制 1 项                        23%
 * 名称    ez122814.mp4
 * 从      Vedios
 * 到      一键另存
 * 进度    221.18 M / 950.58 M
 * 速度    66.05 M/s · 剩 0:11
 * ▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬
 * 暂停   取消
 * ```
 *
 * 旧卡片把「当前文件名 / 统计行」写成两行自由文本、进度条夹在标题与文件名之间，
 * 与 MT 的「名称: / 从: / 到: / 剩余项: / 速度:」逐行键值对不上。现在标签固定 40dp
 * 对齐，值左缘成一条竖线；进度条统一贴到卡片底边（MT `0x7f0c00b8` 也是贴底）。
 *
 * 行为不变：完成 / 取消在保留期（引擎默认 8 秒）后自动收走；失败刻意保留到用户处理。
 */
@Composable
fun TasksScreen(container: AppContainer, onBack: () -> Unit, onOpenResume: (() -> Unit)? = null) {
    val tasks by container.engine.snapshots.collectAsState(initial = emptyList())
    val ordered = tasks.sortedForDisplay()
    val activeCount = ordered.count { it.state.isActive }
    // 「进行中」只数真正在传的：isActive 还含排队 / 暂停 / 等待冲突 / 正在取消，
    // 全算进去会让「暂停全部」之后标题仍写着「2 个进行中」。
    val runningCount = ordered.count { it.state is TaskState.Running }
    val finishedCount = ordered.count { it.state.isFinished }
    val failedCount = ordered.count { snapshot ->
        val done = snapshot.state as? TaskState.Done
        snapshot.state is TaskState.Failed || done?.hasFailures == true
    }
    var confirmClear by remember { mutableStateOf(false) }
    // 冷启动横幅的数据源：容器上读一次，用户关掉后本地清空
    var unfinishedAtStartup by remember {
        mutableStateOf(container.unfinishedTasksAtStartup)
    }
    // Wave B · A2：任务历史（`task_record`）。引擎只保留进行中/失败的任务，完成的任务
    // 8 秒后从列表收走；没有这个区块，「再来一次」和「校验结果回看」都只能在那 8 秒里用。
    val clipboard = LocalClipboardManager.current
    var history by remember { mutableStateOf(emptyList<TaskRecord>()) }
    var historyRefresh by remember { mutableStateOf(0) }
    // 任务数变化（新入队 / 收走）时也重读：重跑是异步入队的，只靠点击后立刻刷新会读到旧表。
    LaunchedEffect(historyRefresh, ordered.size) {
        history = withContext(Dispatchers.IO) { container.taskRecordDao.all(limit = 30) }
    }
    // 仍在当前任务列表里的记录不再重复出现在历史区（同一个任务不该出现两次）。
    val activeTaskIds = ordered.map { it.id }.toSet()
    val visibleHistory = history.filterNot { it.taskId in activeTaskIds }
    val showEmpty = ordered.isEmpty() && visibleHistory.isEmpty()
    // QA F2：「再来一次」按历史记录 id 的入队中集合。入队本身是异步的（空间预检在协程里），
    // 连点会为同一条记录并发创建多个任务、向同一目标重复写入；点一下后按钮至少禁用 1 秒。
    val rerunInFlight = remember { mutableStateListOf<Long>() }

    Column(Modifier.fillMaxSize().safeAreaPadding()) {
        MtScreenTopBar(
            title = "传输任务",
            subtitle = when {
                ordered.isEmpty() -> "暂无任务"
                runningCount > 0 -> "${ordered.size} 个任务 · $runningCount 个进行中"
                activeCount > 0 -> "${ordered.size} 个任务 · 已暂停 / 等待中"
                else -> "${ordered.size} 个任务 · 已全部结束"
            },
            onBack = onBack,
        ) {
            TextButton(
                onClick = { container.engine.pauseAll() },
                enabled = ordered.any { it.state is TaskState.Running || it.state == TaskState.Queued },
            ) { Text("暂停") }
            TextButton(
                onClick = { container.engine.resumeAll() },
                enabled = ordered.any { it.state is TaskState.Paused },
            ) { Text("继续") }
            TextButton(
                onClick = {
                    // 第 9 批 🔵5：列表里有失败任务时先确认——「失败必须留痕」是引擎侧的设计
                    //（失败不自动收走），一键抹掉与它矛盾；无误删风险时才直接清。
                    if (failedCount > 0) confirmClear = true else {
                        container.engine.clearFinished()
                        com.u707t.panelfm.service.TransferDoneNotifier.clear(container.app)
                    }
                },
                enabled = finishedCount > 0,
            ) { Text("清空") }
            if (onOpenResume != null) {
                TextButton(onClick = onOpenResume) { Text("断点") }
            }
        }

        // 冷启动「上次有未完成任务」的持久横幅（v2.7.0）。
        // 不能走 snackbar：会自动消失、会被同时刻的其它状态挤掉，
        // 而这是进程被杀后用户唯一的现场线索。
        UnfinishedTasksBanner(
            tasks = unfinishedAtStartup,
            onDismiss = {
                container.unfinishedTasksAtStartup = emptyList()
                unfinishedAtStartup = emptyList()
            },
        )

        if (showEmpty) {
            Text(
                "暂无任务。\n在双列页选中文件 → 复制 / 移动到对面窗格。\n完成的传输会自动消失，失败的会留下等待处理。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp),
            )
        } else {
            LazyColumn(
                Modifier.fillMaxSize().padding(horizontal = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(vertical = 4.dp),
            ) {
                items(ordered, key = { it.id }) { snapshot ->
                    TaskCard(
                        snapshot = snapshot,
                        onPause = { container.engine.findTask(snapshot.id)?.pause() },
                        onResume = { container.engine.findTask(snapshot.id)?.resume() },
                        onCancel = { container.engine.findTask(snapshot.id)?.cancel() },
                        onRemove = { container.engine.findTask(snapshot.id)?.let { container.engine.remove(it) } },
                        onRetry = {
                            val done = snapshot.state as? TaskState.Done
                            val dest = snapshot.destDir
                            // MOVE 的失败分两种：没搬的可以重投；「已复制但删源失败」的只能补删源
                            // （重跑复制会二次覆盖目标）。
                            val redoItems = done?.failures?.filterNot { it.sourceCopied }.orEmpty()
                            val redo = redoItems.map { it.source }
                            val deleteOnly = done?.failures?.filter { it.sourceCopied }?.map { it.source }.orEmpty()
                            // 重投入队是否真的新建了任务：被「仅 Wi-Fi」门禁拒绝（返回 null）或
                            // 合并进进行中的任务（v2.8.10：拒绝/合并结论都是返回值，不再是引擎共享字段）
                            // 时都不能补一句「已重试 N 项」——前一种任务列表里什么都没有，
                            // 后一种已经提示过「已合并到进行中的任务」。
                            var redoAccepted = false
                            when {
                                done == null || (redo.isEmpty() && deleteOnly.isEmpty()) ->
                                    container.browser.showStatus("没有可重试的项")
                                else -> {
                                    if (redo.isNotEmpty()) {
                                        if (dest == null) {
                                            container.browser.showStatus("无法重试复制：目标目录未知（仍会补删源）")
                                        } else {
                                            // 走 enqueueDetailed：被「仅 Wi-Fi」门禁拒绝时不弹「已重试」；
                                            // 合并进进行中的任务时也不弹（「已合并」提示已给过）。
                                            redoAccepted = container.browser.enqueueDetailed(
                                                container.browser.transferRequest(redo, dest, snapshot.op).copy(
                                                    destinations = redoItems.mapNotNull { failed ->
                                                        failed.dest?.let { failed.source to it }
                                                    }.toMap(),
                                                ),
                                            )?.merged == false
                                        }
                                    }
                                    if (deleteOnly.isNotEmpty()) {
                                        container.scope.launch {
                                            val stillFailed = retryDeleteSources(container, deleteOnly)
                                            container.browser.showStatus(
                                                "已重试删除 ${deleteOnly.size - stillFailed} 项" +
                                                    if (stillFailed > 0) "，$stillFailed 项仍失败" else "",
                                            )
                                        }
                                    }
                                    if (redoAccepted && dest != null) {
                                        container.browser.showStatus(
                                            buildString {
                                                append("已重试 ${redo.size} 项")
                                                if (deleteOnly.isNotEmpty()) append("，补删源 ${deleteOnly.size} 项")
                                            },
                                        )
                                    }
                                }
                            }
                        },
                        onCopyFailure = {
                            // Wave B · B1：任务详情只显示截断的 3 条，这里给完整可复制文本。
                            val text = when (val st = snapshot.state) {
                                is TaskState.Done -> failureReportText(snapshot.title, st.failures, st.failureTotal)
                                is TaskState.Failed -> failureReportText(snapshot.title, st.message)
                                else -> null
                            }
                            if (text == null) {
                                container.browser.showStatus("没有可复制的失败原因")
                            } else {
                                clipboard.setText(AnnotatedString(text))
                                container.browser.showStatus("失败原因已复制")
                            }
                        },
                    )
                }
                // Wave B · A2：历史记录区块。完成的任务 8 秒后从上面的列表收走，
                // 没有它，「再来一次」与 A1 的校验结果回看就只有那 8 秒的窗口。
                if (visibleHistory.isNotEmpty()) {
                    item(key = "history-header") {
                        Column(Modifier.padding(start = 4.dp, top = 10.dp, bottom = 2.dp)) {
                            Text(
                                "历史记录",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                "最近 ${visibleHistory.size} 条（保留 30 天）：从列表收走的任务仍可在这里重跑、回看结果",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    items(visibleHistory, key = { "history-${it.id}" }) { record ->
                        TaskHistoryRow(
                            record = record,
                            rerunning = record.id in rerunInFlight,
                            onRerun = {
                                // 同一条记录只允许一个在途重跑（QA F2）：连点不产生第二个任务。
                                if (record.id !in rerunInFlight) {
                                    rerunInFlight.add(record.id)
                                    historyRefresh++
                                    container.scope.launch(container.dispatchers.main) {
                                        try {
                                            rerunTaskRecord(container, record)
                                        } finally {
                                            // 入队是异步的（空间预检）：禁用至少 1 秒再放开。
                                            delay(RERUN_DEDUPE_MS)
                                            rerunInFlight.remove(record.id)
                                        }
                                    }
                                }
                            },
                            onCopyFailure = {
                                val reason = record.error
                                if (reason.isNullOrBlank()) {
                                    container.browser.showStatus("这条记录没有保存失败原因")
                                } else {
                                    clipboard.setText(AnnotatedString(failureReportText(record.title, reason)))
                                    container.browser.showStatus("失败原因已复制")
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清空任务列表？") },
            text = { Text("其中 $failedCount 个任务有失败项，也会被一并移除，错误信息不再保留。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    container.engine.clearFinished()
                    com.u707t.panelfm.service.TransferDoneNotifier.clear(container.app)
                }) { Text("清空") }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } },
        )
    }
}

/**
 * 冷启动「上次有未完成任务」的横幅（v2.7.0）。
 *
 * 数据来自 `task_record` 里非终态的行（进程被杀时任务停在 RUNNING/QUEUED…）。
 * 刻意做成**持久、可关闭**的横幅而不是 snackbar：
 *  - snackbar 会自动消失（2.6s），用户还没看到就没了；
 *  - 它在 AppContainer.init 的协程里发出，可能早于浏览器 UI 首次组合、或被挤掉；
 *  - 而这是「进程被杀」之后用户唯一的现场线索。
 *
 * 不提供「一键继续」：重建请求需要源仍在、目标仍可写，那条链路已有「重试失败项」在管；
 * 这里只如实告诉用户「有哪些没跑完、断点还在」。
 */
@Composable
private fun UnfinishedTasksBanner(
    tasks: List<com.u707t.panelfm.core.data.TaskRecord>,
    onDismiss: () -> Unit,
) {
    if (tasks.isEmpty()) return
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(MtSpec.CornerMedium))
            .background(MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            "上次有 ${tasks.size} 个任务没有跑完",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
        Text(
            // Wave B · B6：不止数量 —— 带上「开始于」与保存下来的失败原因，
            // 用户才能判断是重跑还是先看断点。
            tasks.take(3).joinToString("\n") { task ->
                buildString {
                    append("· ")
                    append(task.summary())
                    if (task.startedAt > 0) append("（开始于 ${Fmt.fullTime(task.startedAt)}）")
                    task.error?.takeIf { it.isNotBlank() }?.let { append("\n  上次失败：$it") }
                }
            } + if (tasks.size > 3) "\n· …等 ${tasks.size} 项" else "",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
        Text(
            "断点已保留：重新发起同一个复制 / 移动会从断点接着传。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f),
        )
        Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
            TextButton(onClick = onDismiss) { Text("知道了") }
        }
    }
}

@Composable
private fun TaskCard(
    snapshot: TransferTaskSnapshot,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
    onRemove: () -> Unit,
    onRetry: () -> Unit = {},
    onCopyFailure: () -> Unit = {},
) {
    val state = snapshot.state
    val overall = snapshot.overallProgress()
    val item = snapshot.itemProgress()
    val accent = state.accentColor()

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(MtSpec.CornerMedium))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // 标题行：状态徽标 + 任务名 + 一眼进度
        Row(verticalAlignment = Alignment.CenterVertically) {
            TaskStatusBadge(state)
            Spacer(Modifier.width(8.dp))
            Text(
                snapshot.title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                snapshot.trailingLabel(),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = accent,
            )
        }

        // MT 进度块的键值明细（与传输对话框共用同一份组件，避免两处各写一套）
        TaskDetailBlock(snapshot, Modifier.padding(top = 2.dp))

        // 进度条贴底：批量传输 = 当前文件（细）+ 总进度（粗），单文件只留一条
        if (state is TaskState.Running && state.total > 1 && item >= 0f) {
            ThinProgressBar(
                progress = item,
                modifier = Modifier.padding(top = 4.dp),
                color = accent.copy(alpha = 0.55f),
                height = 2.dp,
                trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f),
            )
        }
        if (state is TaskState.Running || state is TaskState.Done ||
            ((state is TaskState.Paused || state is TaskState.Cancelling) && snapshot.retainedProgress >= 0f)
        ) {
            ThinProgressBar(
                progress = overall,
                modifier = Modifier.padding(top = if (state is TaskState.Running && item >= 0f) 2.dp else 4.dp),
                color = accent,
                height = 4.dp,
                trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
            )
        }

        // 操作行
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            when (state) {
                is TaskState.Running, TaskState.Queued -> TextButton(onClick = onPause) { Text("暂停") }
                is TaskState.Paused -> TextButton(onClick = onResume) { Text("继续") }
                else -> {}
            }
            // 有任何失败明细就显示重试：全是「已复制但删源失败」时也要能补删源。
            if (state is TaskState.Done && state.failures.isNotEmpty()) {
                TextButton(onClick = onRetry) { Text("重试失败项") }
            }
            // Wave B · B1：完整「源 + 原因」可复制（详情只显示截断的 3 条）。
            if ((state is TaskState.Done && state.hasFailures) || state is TaskState.Failed) {
                TextButton(onClick = onCopyFailure) { Text("复制失败原因") }
            }
            when (state) {
                is TaskState.Failed, is TaskState.Done, is TaskState.Cancelled ->
                    TextButton(onClick = onRemove) { Text("移除") }
                is TaskState.Cancelling -> {} // 已在收尾，不再提供操作
                else -> TextButton(onClick = onCancel) { Text("取消") }
            }
        }
    }
}

/**
 * 历史记录的一行（Wave B · A2）：状态 / 计数 / 时间 / 校验实际结果 + 「再来一次」。
 *
 * 数据来自 `task_record`（30 天保留）。历史里没有失败明细（只存了 error 摘要），
 * 所以「复制原因」只在这条记录保存了 error 时出现 —— 不给假按钮。
 */
@Composable
private fun TaskHistoryRow(
    record: TaskRecord,
    rerunning: Boolean,
    onRerun: () -> Unit,
    onCopyFailure: () -> Unit,
) {
    MtListRow(
        title = record.title,
        subtitle = historySubtitle(record),
        icon = { FileIcon(name = record.title, isDirectory = false, size = 38.dp) },
        // 行点击不做动作：重跑会覆盖目标，必须是显式点「再来一次」，不能是误触。
        onClick = {},
        trailing = {
            Row {
                // 不可重跑时干脆不出现按钮（例如已完整成功的移动：源已不在原处）。
                if (rerunRequestOf(record) != null) {
                    // 在途重跑期间禁用（QA F2：同一记录不能并发重复入队）。
                    TextButton(onClick = onRerun, enabled = !rerunning) {
                        Text(
                            if (rerunning) "正在入队…" else "再来一次",
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
                if (!record.error.isNullOrBlank()) {
                    TextButton(onClick = onCopyFailure) {
                        Text("复制原因", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        },
    )
}

/** 历史行的副标题（纯函数，任务页与将来其它入口共用同一口径）。 */
internal fun historySubtitle(record: TaskRecord): String {
    val status = when (record.status) {
        TaskRecordStatus.DONE -> "已完成"
        TaskRecordStatus.FAILED -> "失败"
        TaskRecordStatus.CANCELLED -> "已取消"
        TaskRecordStatus.RUNNING -> "上次中断（传输中）"
        TaskRecordStatus.PAUSED -> "上次中断（已暂停）"
        TaskRecordStatus.QUEUED -> "上次中断（排队中）"
        TaskRecordStatus.WAITING -> "上次中断（等待冲突）"
        else -> record.status
    }
    val result = buildList {
        add(status)
        if (record.okCount > 0) add("成功 ${record.okCount}")
        if (record.failedCount > 0) add("失败 ${record.failedCount}")
        if (record.skippedCount > 0) add("跳过 ${record.skippedCount}")
        record.destDir?.let { add("→ ${it.displayPath}") }
    }.joinToString(" · ")
    val time = if (record.endedAt > 0) Fmt.fullTime(record.endedAt) else "开始于 ${Fmt.fullTime(record.startedAt)}"
    return buildString {
        append(result)
        append("\n$time")
        // A1：历史里同样回看「实际校验结果」，不是只显示配置档位。
        append("\n校验：${record.verifyResultText()}")
        record.error?.takeIf { it.isNotBlank() }?.let { append("\n上次失败：$it") }
    }
}

/**
 * 「再来一次」：按记录重建请求，并用**当前设置**注入限速 / 保留修改时间。
 *
 * QA F2b：有失败项的 MOVE 重跑时，上次已经搬走的源会被重新入队，随后一排「源不存在」
 * 失败把真正的失败原因淹掉。这里在入队前对**顶层源**做一次存在性预检：
 * 不存在的源直接剔除并明确提示；一个都不剩时干脆不创建任务。
 * 只预检顶层（目录内部交给引擎，与手动复制同口径）；stat 的其它异常（网络抖动 / 协议错误）
 * 不当作「源丢失」，仍交给引擎如实报告。
 */
private suspend fun rerunTaskRecord(container: AppContainer, record: TaskRecord) {
    val request = rerunRequestOf(record)
    if (request == null) {
        container.browser.showStatus("无法重跑：记录缺少源或目标目录")
        return
    }
    val missing = withContext(Dispatchers.IO) { missingRerunSources(container, request.sources) }
    val remaining = request.sources.filterNot { it in missing }
    if (remaining.isEmpty()) {
        container.browser.showStatus(
            "无法重跑：${missing.size} 项源已不存在或连接不可用（已搬走的源不会再搬一次）",
        )
        return
    }
    if (missing.isNotEmpty()) {
        container.browser.showStatus("已跳过 ${missing.size} 项不存在的源，重跑剩余 ${remaining.size} 项")
    }
    val settings = container.settings.value
    // 走 enqueueChecked：与手动复制共用「仅 Wi-Fi 门禁 + 空间预检 + 冲突策略」，
    // 空间不足时会先让用户确认，不会闷头覆盖/塞满目标。
    container.browser.enqueueChecked(
        request.copy(
            sources = remaining,
            preserveModifiedTime = settings.preserveModifiedTime,
            rateLimitBytesPerSec = settings.rateLimitBytesPerSec,
        ),
    )
    // 结果反馈由任务列表（新任务出现）与门禁 / 空间提示承担；这里不提前宣布「已开始」。
}

/** 顶层源存在性预检：只把「确认不存在 / 连接不可用」算作丢失（QA F2b）。 */
private suspend fun missingRerunSources(container: AppContainer, sources: List<VfsUri>): Set<VfsUri> {
    val missing = linkedSetOf<VfsUri>()
    for (uri in sources) {
        val vfs = container.locator.find(uri)
        if (vfs == null) {
            missing += uri
            continue
        }
        try {
            vfs.stat(uri)
        } catch (_: VfsException.NotFound) {
            missing += uri
        } catch (_: Exception) {
            // 网络 / 协议异常不当作源丢失：入队后由引擎如实报错，避免把抖动误判成数据没了。
        }
    }
    return missing
}

/** 「再来一次」按钮的最短禁用时长（QA F2 防连点：入队是异步的，不能点完立刻放开）。 */
private const val RERUN_DEDUPE_MS = 1_000L

/**
 * 只补「已复制但删源失败」的删除（MOVE 专用）。
 *
 * 直接删、不进回收站 —— 源内容已经搬到目标了，进回收站等于白占一份空间。
 * 返回仍然失败的项数（逐项容错，不整批中止）。
 */
private suspend fun retryDeleteSources(container: AppContainer, sources: List<VfsUri>): Int =
    withContext(Dispatchers.IO) {
        var failed = 0
        for (uri in sources) {
            val vfs = container.locator.find(uri)
            if (vfs == null) {
                failed++
                continue
            }
            runCatching { vfs.delete(listOf(uri)) }
                .onFailure {
                    Logx.w("Tasks", "retry delete failed: $uri: ${it.message}", it)
                    failed++
                }
        }
        failed
    }
