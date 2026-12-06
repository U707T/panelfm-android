package com.u707t.panelfm.ui.tools

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.u707t.panelfm.core.ui.safeAreaPadding
import com.u707t.panelfm.core.ui.MtScreenTopBar
import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.ui.EmptyState
import com.u707t.panelfm.core.ui.FileIcon
import com.u707t.panelfm.core.ui.MtListRow
import com.u707t.panelfm.tools.TrashService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import com.u707t.panelfm.ui.browser.refresh
import com.u707t.panelfm.ui.browser.refreshAll

// ---------------------------------------------------------------------------
// 回收站（本地文件：删除 → 回收站，可还原 / 彻底删除）
// ---------------------------------------------------------------------------

@Composable
fun TrashScreen(container: AppContainer, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var version by remember { mutableStateOf(0) }
    // 索引读盘要放在 IO 上：list() 是「读 index.json + 解析 JSON」，条目多时是几十毫秒级；
    // 旧实现直接在组合期同步读（remember { container.trash.list() }），
    // 点进回收站会白卡一帧，条目越多越明显。
    val items by produceState(initialValue = emptyList<TrashService.Entry>(), version) {
        value = withContext(Dispatchers.IO) { container.trash.list() }
    }
    // Wave B · A6：长期使用后回收站会有几百项，只有删除时间一列很难找。
    // 排序 / 分组都是**纯 UI 状态**，不改索引格式（TrashService.Entry 已有 originalPath/size/deletedAt）。
    var sortMode by remember { mutableStateOf(TrashSortMode.TIME) }
    var groupByDir by remember { mutableStateOf(false) }
    // 破坏性操作二次确认：旧实现「清空 / 彻底删除」单击即执行，
    // 比普通删除（有确认框）还少一道确认，而这两处恰恰不可逆。
    var confirmPurgeAll by remember { mutableStateOf(false) }
    var purgeTarget by remember { mutableStateOf<TrashService.Entry?>(null) }

    Column(Modifier.fillMaxSize().safeAreaPadding()) {
        MtScreenTopBar(
            title = "回收站",
            subtitle = trashSummary(items),
            onBack = onBack,
        ) {
            TextButton(
                enabled = items.isNotEmpty(),
                onClick = { confirmPurgeAll = true },
            ) { Text("清空") }
        }

        if (items.isNotEmpty()) {
            // 排序 / 分组放在标题下的次级行：三个按钮塞进顶栏会在窄屏上与副标题互相挤。
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { sortMode = sortMode.next() }) {
                    Text("排序：${sortMode.label}", style = MaterialTheme.typography.labelSmall)
                }
                TextButton(onClick = { groupByDir = !groupByDir }) {
                    Text(if (groupByDir) "分组：按目录" else "分组：关", style = MaterialTheme.typography.labelSmall)
                }
            }
        }

        if (items.isEmpty()) {
            EmptyState("回收站是空的", "删除本地文件会先进这里，可随时还原")
        } else {
            val sorted = sortTrash(items, sortMode)
            val groups: List<Pair<String?, List<TrashService.Entry>>> =
                if (groupByDir) groupTrashByParent(sorted).map { it.first to it.second } else listOf(null to sorted)
            LazyColumn(Modifier.fillMaxSize()) {
                groups.forEach { (dir, entries) ->
                    if (dir != null) {
                        item(key = "trash-group-$dir") {
                            Text(
                                dir,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 2.dp),
                            )
                        }
                    }
                    items(entries, key = { it.id }) { entry ->
                        TrashRow(
                            entry = entry,
                            onRestore = {
                                scope.launch {
                                    val ok = container.trash.restore(entry)
                                    container.browser.refreshAll()
                                    version++
                                    container.browser.showStatus(
                                        if (ok) "已还原「${entry.name}」（原位置重名时自动改为「名称 (1)」）"
                                        else "还原失败：原位置不可写"
                                    )
                                }
                            },
                            onPurge = { purgeTarget = entry },
                        )
                    }
                }
            }
        }
    }

    if (confirmPurgeAll) {
        AlertDialog(
            onDismissRequest = { confirmPurgeAll = false },
            title = { Text("清空回收站？") },
            text = { Text("将永久删除回收站里的 ${items.size} 项，无法恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmPurgeAll = false
                    scope.launch {
                        // v2.7.6（审计 🟡11）：按真实结果提示，删不掉时不能假装已清空
                        val left = runCatching { container.trash.purgeAll() }.getOrElse { -1 }
                        version++
                        container.browser.showStatus(
                            when {
                                left == 0 -> "已清空回收站"
                                left > 0 -> "有 $left 项未能删除（权限 / 占用），仍留在回收站"
                                else -> "清空回收站失败：回收站索引写入失败，请重试"
                            },
                        )
                    }
                }) { Text("清空", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmPurgeAll = false }) { Text("取消") } },
        )
    }
    purgeTarget?.let { entry ->
        AlertDialog(
            onDismissRequest = { purgeTarget = null },
            title = { Text("彻底删除？") },
            text = { Text("「${entry.name}」将被永久删除，无法恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    purgeTarget = null
                    scope.launch {
                        // v2.7.6（审计 🟡11）：删除失败（权限 / 占用）要如实提示
                        val ok = runCatching { container.trash.purge(entry) }.getOrDefault(false)
                        version++
                        container.browser.showStatus(
                            if (ok) "已彻底删除「${entry.name}」"
                            else "未能彻底删除「${entry.name}」：文件可能仍被占用或索引写入失败，请刷新后重试",
                        )
                    }
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { purgeTarget = null }) { Text("取消") } },
        )
    }
}

/** 回收站列表的一行（A6 重构出来：排序 / 分组只是换数据顺序，不改行内动作）。 */
@Composable
private fun TrashRow(
    entry: TrashService.Entry,
    onRestore: () -> Unit,
    onPurge: () -> Unit,
) {
    MtListRow(
        title = entry.name,
        subtitle = "原位置：${entry.originalPath} · ${Fmt.fullTime(entry.deletedAt)}" +
            if (entry.size > 0) " · ${Fmt.size(entry.size)}" else "",
        icon = { FileIcon(name = entry.name, isDirectory = entry.isDirectory, size = 38.dp) },
        onClick = onRestore,
        trailing = {
            Row {
                TextButton(onClick = onPurge) {
                    Text("彻底删除", style = MaterialTheme.typography.labelSmall)
                }
            }
        },
    )
}

/** 回收站排序方式（Wave B · A6；纯 UI 状态，本地生效、不落盘）。 */
internal enum class TrashSortMode(val label: String) {
    TIME("删除时间"),
    SIZE("大小"),
    PATH("原位置");

    fun next(): TrashSortMode = TrashSortMode.entries[(ordinal + 1) % TrashSortMode.entries.size]
}

/** 排序：时间默认新→旧；大小大→小；原位置按目录路径。同值时用 id 兜底保证稳定。 */
internal fun sortTrash(items: List<TrashService.Entry>, mode: TrashSortMode): List<TrashService.Entry> = when (mode) {
    TrashSortMode.TIME -> items.sortedWith(
        compareByDescending<TrashService.Entry> { it.deletedAt }.thenByDescending { it.id },
    )
    TrashSortMode.SIZE -> items.sortedWith(
        compareByDescending<TrashService.Entry> { it.size }.thenBy { it.name },
    )
    TrashSortMode.PATH -> items.sortedWith(
        compareBy<TrashService.Entry> { it.originalPath }.thenByDescending { it.deletedAt },
    )
}

/** 顶部摘要：「共 N 项 · 合计 X · 最大 Y」（大小未知的项只计数，不参与合计）。 */
internal fun trashSummary(items: List<TrashService.Entry>): String {
    if (items.isEmpty()) return "0 项"
    val total = items.sumOf { it.size.coerceAtLeast(0) }
    val largest = items.maxByOrNull { it.size.coerceAtLeast(0) }
    return buildString {
        append("共 ${items.size} 项")
        if (total > 0) append(" · 合计 ${Fmt.size(total)}")
        if (largest != null && largest.size > 0) append(" · 最大 ${largest.name} ${Fmt.size(largest.size)}")
    }
}

/** 原位置所在目录（分组用）：`/a/b/c.txt` → `/a/b`；路径异常时归到根。 */
internal fun trashParentDir(originalPath: String): String {
    val trimmed = originalPath.trimEnd('/')
    val idx = trimmed.lastIndexOf('/')
    return if (idx <= 0) "/" else trimmed.substring(0, idx)
}

/** 按原位置目录分组（组内保持传入顺序，组间按目录名排序）。 */
internal fun groupTrashByParent(
    items: List<TrashService.Entry>,
): List<Pair<String, List<TrashService.Entry>>> =
    items.groupBy { trashParentDir(it.originalPath) }
        .toList()
        .sortedBy { it.first }

// ---------------------------------------------------------------------------
// 远程管理（内置只读 HTTP 服务：电脑浏览器直接浏览/下载当前窗格目录）
// ---------------------------------------------------------------------------

@Composable
fun RemoteScreen(container: AppContainer, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    // 第 8 批 🔵4：状态从服务真实值初始化 —— 服务不随本页销毁（启动后切走再回来），
    // 旧实现每次进页都显示「启动服务」+空 URL，与「服务仍在跑」的事实脱节。
    val remote = container.remote
    var running by remember { mutableStateOf(remote.running) }
    var url by remember { mutableStateOf(remote.url) }
    var log by remember {
        mutableStateOf(
            if (remote.running) {
                "服务运行中：${remote.url}（目录：${remote.servedRoot?.displayPath ?: "?"}）"
            } else ""
        )
    }

    Column(Modifier.fillMaxSize().safeAreaPadding()) {
        MtScreenTopBar(title = "远程管理", onBack = onBack)
        Text(
            "使用下方完整授权链接浏览/下载当前目录（只读）。链接持有人均可访问；请勿转发，只在可信网络使用。应用私有目录及无法验证链接边界的存储不支持分享。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        Row(
            Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = {
                scope.launch {
                    if (running) {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { remote.stop() }
                        running = false
                        url = ""
                        log = "已停止，旧授权链接已失效"
                    } else {
                        val started = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            remote.start(container.browser.state.value.focusedPane.uri)
                        }
                        running = started != null
                        url = started ?: ""
                        log = if (started == null) "启动失败：请检查目录权限；私有目录和无法验证符号链接边界的存储不支持分享"
                        else "已启动（目录：${remote.servedRoot?.displayPath ?: "?"}）"
                    }
                }
            }) { Text(if (running) "停止服务" else "启动服务") }
            Text(
                url,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f),
            )
            // U11：地址可一键复制（旧实现只能肉眼抄）
            if (url.isNotBlank()) {
                TextButton(onClick = {
                    clipboard.setText(androidx.compose.ui.text.AnnotatedString(url))
                    log = "已复制到剪贴板：$url"
                }) { Text("复制") }
            }
        }
        Text(log, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 16.dp))
        Text(
            "提示：完整链接包含本次授权。停止或重启服务后旧链接失效；仅绑定一个本地接口，未找到局域网地址时只允许本机访问。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = FontWeight.Normal,
            modifier = Modifier.padding(16.dp),
        )
    }
}
