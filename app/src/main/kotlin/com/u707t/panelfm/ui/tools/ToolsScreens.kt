package com.u707t.panelfm.ui.tools

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.u707t.panelfm.core.ui.safeAreaPadding
import com.u707t.panelfm.core.ui.MtScreenTopBar
import com.u707t.panelfm.core.ui.MtSpec
import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.ui.EmptyState
import com.u707t.panelfm.core.ui.FileIcon
import com.u707t.panelfm.core.ui.MtIcon
import com.u707t.panelfm.core.ui.MtListRow
import com.u707t.panelfm.tools.TrashRestoreOutcome
import com.u707t.panelfm.tools.TrashService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
    // 审计 🔵：行点击曾**直接还原**（列表里最容易被误触的位置），而同页「彻底删除」反而有确认框。
    // 现在点击只打开确认框，真正的还原入口在行内按钮上，两处破坏性/不可逆操作的确认语义对齐。
    var restoreTarget by remember { mutableStateOf<TrashService.Entry?>(null) }

    /** 执行还原并按真实结果提示（结果分支与 [TrashRestoreOutcome] 一一对应）。 */
    fun performRestore(entry: TrashService.Entry) {
        scope.launch {
            // v2.8.10（审计 🟡4）：区分「副本没了」与「原位置不可写」，
            // 旧实现一律显示后者，用户会一直重试一个永远不会成功的还原。
            val outcome = container.trash.restoreResult(entry)
            container.browser.refreshAll()
            version++
            container.browser.showStatus(
                when (outcome) {
                    TrashRestoreOutcome.RESTORED ->
                        "已还原「${entry.name}」（原位置重名时自动改为「名称 (1)」）"
                    // 审计 🟡：文件确实回来了，只是回收站里那份副本没删掉 —— 不能报成「还原失败」，
                    // 否则用户会反复点击并在原位置堆出「名称 (1)」。
                    TrashRestoreOutcome.RESTORED_SOURCE_REMAINS ->
                        "已还原「${entry.name}」，但回收站里的副本未能清理（可稍后彻底删除）"
                    TrashRestoreOutcome.PAYLOAD_MISSING ->
                        "还原失败：回收站里的副本已不存在，请彻底删除该条目"
                    TrashRestoreOutcome.INDEX_FAILED ->
                        "还原失败：回收站索引写入失败，请重试"
                    TrashRestoreOutcome.TARGET_UNWRITABLE ->
                        "还原失败：原位置不可写（已清理未完成的副本，可修复后重试）"
                },
            )
        }
    }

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
            EmptyState("回收站是空的", icon = MtIcon.DELETE)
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
                            onRestore = { restoreTarget = entry },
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
    // 还原确认（审计 🔵）：与「彻底删除」同一套二次确认节奏 —— 行点击不再直接搬到原位置。
    restoreTarget?.let { entry ->
        AlertDialog(
            onDismissRequest = { restoreTarget = null },
            title = { Text("还原这一项？") },
            text = {
                Text(
                    "还原到：${entry.originalPath}\n" +
                        "原位置已有同名文件时不会覆盖，会改成「名称 (1)」。",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    restoreTarget = null
                    performRestore(entry)
                }) { Text("还原") }
            },
            dismissButton = { TextButton(onClick = { restoreTarget = null }) { Text("取消") } },
        )
    }
}

/** 回收站列表的一行（A6 重构出来：排序 / 分组只是换数据顺序，不改行内动作）。 */
@Composable
private fun TrashRow(
    entry: TrashService.Entry,
    /** 请求还原（打开确认框）；真正的还原在确认后执行。 */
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
                // 行点击只打开确认框；真正的还原入口在这里（与右侧「彻底删除」并列）
                TextButton(onClick = onRestore) {
                    Text("还原", style = MaterialTheme.typography.labelSmall)
                }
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

/**
 * 远程管理页（精细化布局）。
 *
 * 自上而下：状态卡（是否运行 / 服务目录 / 授权链接）→ 主动作（启动 / 停止）
 * → 次级动作（复制链接 / 在浏览器打开）→ 即时反馈 → 分享边界说明卡。
 *
 * 业务行为与旧版一致：启停在 IO 线程执行、链接是本次启动的一次性能力 URL、
 * 停止后旧链接失效、复制走系统剪贴板。
 */
@Composable
fun RemoteScreen(container: AppContainer, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val remote = container.remote

    // 第 8 批 🔵4：状态从服务真实值初始化 —— 服务不随本页销毁（启动后切走再回来），
    // 旧实现每次进页都显示「启动服务」+空 URL，与「服务仍在跑」的事实脱节。
    var running by remember { mutableStateOf(remote.running) }
    var url by remember { mutableStateOf(remote.url) }
    var servedRoot by remember { mutableStateOf(remote.servedRoot?.displayPath) }
    // 启动失败原因留在状态卡里用 error 色展示；复制 / 停止 / 打不开浏览器这类即时反馈走底部一行。
    var startError by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf("") }
    var noticeIsError by remember { mutableStateOf(false) }
    // 启停要切 IO 线程，期间禁用按钮；旧实现连点会并发 start/stop，界面状态容易前后矛盾。
    var busy by remember { mutableStateOf(false) }
    // 绑定地址已与设备当前地址不一致（换网络）：链接失效，提示用户重启。
    var networkChanged by remember { mutableStateOf(false) }
    // 服务被 accept 连续失败停掉的原因。必须是可观测状态而不是普通 getter：
    // 旧实现只在按钮回调里 syncState() 更新 running，轮询只写 networkChanged，
    // 于是服务死掉后页面继续显示「运行中 + 授权链接」，失败原因永远不出现。
    var failureReason by remember { mutableStateOf(remote.failureReason) }

    fun syncState() {
        running = remote.running
        url = remote.url
        servedRoot = remote.servedRoot?.displayPath
        networkChanged = remote.networkChanged
        failureReason = remote.failureReason
    }

    // v2.8.10（审计 🟡25）：换 Wi-Fi / DHCP 换 IP / 关热点后 socket 仍绑在旧地址上，
    // 旧界面照旧显示「运行中 + 一条链接」，浏览器却是 connection refused。
    // 运行中每 2 秒比对一次设备当前地址，不一致就提示重启（不自动重启，避免打断正在传输的会话）。
    // 同一轮询也同步「服务是否还活着」与失败原因：accept 连续失败会让服务自己停下来，
    // 只靠按钮回调里的 syncState() 的话，页面会一直显示「运行中」。
    LaunchedEffect(Unit) {
        while (true) {
            networkChanged = remote.networkChanged
            failureReason = remote.failureReason
            // 运行状态一变就把整组状态（链接 / 服务目录 / 失败原因）对齐到服务真实值：
            // 服务自己停下来时页面必须从「运行中 + 授权链接」切回「未运行 + 停止原因」。
            if (remote.running != running) syncState()
            delay(2_000)
        }
    }

    Column(Modifier.fillMaxSize().safeAreaPadding()) {
        MtScreenTopBar(title = "远程管理", onBack = onBack)

        // 内容整体可滚：窄屏 + 大字体 + 超长链接时，底部的说明卡不会被顶出屏幕。
        Column(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            RemoteStatusCard(
                running = running,
                url = url,
                servedRoot = servedRoot,
                startError = startError,
                networkChanged = networkChanged,
                failureReason = failureReason,
            )

            // 主动作：未运行时用填充按钮（本页唯一主操作）；运行中降为文字按钮并标错误色 ——
            // 停止只是撤销本次分享、可随时重启，不做二次确认，旧链接失效的后果已写在卡片和说明里。
            if (running) {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) { remote.stop() }
                                syncState()
                                startError = null
                                noticeIsError = false
                                notice = "已停止，旧授权链接已失效"
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) {
                    Text(
                        if (busy) "停止中…" else "停止服务",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            } else {
                Button(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        scope.launch {
                            try {
                                val started = withContext(Dispatchers.IO) {
                                    remote.start(container.browser.state.value.focusedPane.uri)
                                }
                                syncState()
                                startError = if (started == null) {
                                    "启动失败：请检查目录权限；应用私有目录与无法验证符号链接边界的存储不可分享。"
                                } else null
                                noticeIsError = false
                                notice = ""
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) {
                    Text(if (busy) "启动中…" else "启动服务")
                }
            }

            // 次级动作只在运行中出现：FlowRow 在窄屏 / 大字体下自动换行，不把按钮挤出屏幕。
            if (running && url.isNotBlank()) {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    // U11：地址可一键复制（旧实现只能肉眼抄）
                    TextButton(onClick = {
                        clipboard.setText(AnnotatedString(url))
                        noticeIsError = false
                        notice = "已复制授权链接"
                    }) { Text("复制链接") }
                    TextButton(onClick = {
                        // 打不开浏览器时给一句 error 提示，不静默失败。
                        val opened = runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                        }.isSuccess
                        noticeIsError = !opened
                        notice = if (opened) "" else "无法打开浏览器：本机没有可处理 http 链接的应用"
                    }) { Text("在浏览器打开") }
                }
            }

            if (notice.isNotEmpty()) {
                Text(
                    notice,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (noticeIsError) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }

            RemoteShareBoundaryCard()
        }
    }
}

/**
 * 状态卡：状态点 + 「运行中 / 未运行」；运行中给出服务目录、完整授权链接与仅本机提示，
 * 未运行时给一句说明，启动失败原因用 error 色展示。颜色全部取自 [MaterialTheme.colorScheme]。
 */
@Composable
private fun RemoteStatusCard(
    running: Boolean,
    url: String,
    servedRoot: String?,
    startError: String?,
    networkChanged: Boolean = false,
    failureReason: String? = null,
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(MtSpec.CornerLarge),
        color = cs.surfaceVariant.copy(alpha = 0.32f),
        border = BorderStroke(1.dp, cs.outlineVariant),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(if (running) cs.primary else cs.onSurfaceVariant.copy(alpha = 0.4f)),
                )
                Text(
                    if (running) "运行中" else "未运行",
                    style = MaterialTheme.typography.titleSmall,
                    color = if (running) cs.primary else cs.onSurfaceVariant,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }

            if (running) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp),
                ) {
                    Text(
                        "服务目录",
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                    )
                    Text(
                        servedRoot ?: "?",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f)
                            .padding(start = 10.dp),
                    )
                }
                if (url.isNotBlank()) {
                    Text(
                        "授权链接",
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.padding(top = 10.dp),
                    )
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                        shape = RoundedCornerShape(MtSpec.CornerSmall),
                        color = cs.surface,
                        border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.5f)),
                    ) {
                        Box(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                            // 完整授权链接：等宽 + 可选中；整段是无空格长串，允许折行且始终受卡片宽度约束。
                            SelectionContainer(Modifier.fillMaxWidth()) {
                                Text(
                                    url,
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    color = cs.onSurface,
                                )
                            }
                        }
                    }
                }
                // 服务找不到局域网地址时只绑回环地址（见 RemoteHttpServer.lanAddress），提示只在本机可用。
                if (isLocalOnlyRemoteUrl(url)) {
                    Text(
                        "仅本机可访问：未发现可用的局域网地址。",
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
                // 网络切换后旧 socket 仍绑在失效地址：链接已作废，让用户明确知道要重启。
                if (networkChanged) {
                    Text(
                        "网络已变化：这条链接已失效。请点下方「停止」再重新启动远程管理。",
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.error,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            } else {
                Text(
                    "启动后会把当前窗格目录以只读网页分享到网络，并生成一次性授权链接。",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
                startError?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.error,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }

            // 失败原因在**两种**状态下都要显示（阻塞 2）：服务可能在本页显示期间因 accept 连续
            // 失败自己停下来，用户在「运行中」分支里看不到任何信号；而状态刚翻成「未运行」时
            // 也最容易以为是网络问题而不是服务已死。这里统一在状态卡底部说明。
            failureReason?.let {
                Text(
                    if (running) "最近一次 accept 失败：$it（分享仍在运行）"
                    else "分享已停止：$it。请重新启动远程管理。",
                    style = MaterialTheme.typography.labelSmall,
                    // 仍能提供服务时只提示（红字留给「真的停了」，避免一次瞬时失败就报警）。
                    color = if (running) cs.onSurfaceVariant else cs.error,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }
    }
}

/** 分享边界说明卡：弱化底色 + 要点列表，替代旧版两段叠在一起的小字说明。 */
@Composable
private fun RemoteShareBoundaryCard() {
    val cs = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(MtSpec.CornerMedium),
        color = cs.surfaceVariant.copy(alpha = 0.28f),
        border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.6f)),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(
                "分享边界",
                style = MaterialTheme.typography.titleSmall,
                color = cs.onSurfaceVariant,
            )
            Column(
                Modifier.padding(top = 6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                RemoteShareBoundaryPoints.forEach { point ->
                    Text(
                        "· $point",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/**
 * 授权链接是否只绑回环地址：此时只有本机浏览器能打开。
 *
 * 只做字符串判断，不解析 InetAddress（避免在主线程做地址解析）；
 * 服务端找不到局域网地址时会退回 `InetAddress.getLoopbackAddress()`，IPv4 下即 127.0.0.1。
 */
private fun isLocalOnlyRemoteUrl(url: String): Boolean {
    if (!url.startsWith("http://")) return false
    val authority = url.removePrefix("http://").substringBefore('/')
    val host = if (authority.startsWith("[")) {
        authority.substringAfter('[', "").substringBefore(']')
    } else {
        authority.substringBefore(':')
    }
    return host == "localhost" || host == "::1" || host.startsWith("127.")
}

/** 分享边界要点（只讲能分享什么 / 谁能访问 / 何时失效 / 哪些目录不行）。 */
private val RemoteShareBoundaryPoints = listOf(
    "只读访问：可浏览、下载当前目录，不能修改。",
    "链接即授权：拿到完整链接的人都能访问，请勿转发，只在可信网络中使用。",
    "旧链接会失效：停止或重启服务后需重新生成；一次只绑定一个本地接口。",
    "不支持的目录：应用私有目录、系统根目录，以及无法验证符号链接边界的存储。",
)
