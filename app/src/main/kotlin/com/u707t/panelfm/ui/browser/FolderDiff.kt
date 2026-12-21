package com.u707t.panelfm.ui.browser

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 目录差异对比（M9）：比较两个窗格当前目录（名称 + 大小 + 时间） */
enum class DiffState { ONLY_LEFT, ONLY_RIGHT, DIFFERENT, IDENTICAL }

data class DiffEntry(val name: String, val state: DiffState, val left: FileMetadata?, val right: FileMetadata?)

data class DiffResult(
    val leftDir: VfsUri,
    val rightDir: VfsUri,
    val entries: List<DiffEntry>,
    val identical: Int,
    val different: Int,
    val onlyLeft: Int,
    val onlyRight: Int,
) {
    /**
     * 「只复制较新」的候选：**只取文件**，目录一律不参与，且**两侧时间都必须已知（> 0）**。
     *
     * 目录的 lastModified 只在增删改名子项时变化，跟「目录里的文件谁更新」无关；
     * 把它当单项下发会按 OVERWRITE 合并整棵子树，把右侧更新过的同名文件用左侧
     * 旧内容原子替换掉（回收站不覆盖覆盖写，不可恢复）。
     *
     * 时间未知（FTP / 部分 WebDAV 的列表不带时间，[-1]）为什么必须排除：旧实现直接比较
     * `left > right`，于是一侧 [-1] 时另一侧任何正值都算「较新」—— 整批同名文件都会被
     * OVERWRITE 覆盖一遍，而用户以为自己只同步了「真正更新过」的那几个。
     * 排除出去的条数由 [unknownTimes] 显式曝光。
     */
    val newerOnLeft: List<DiffEntry> get() = entries.filter { entry ->
        entry.state == DiffState.DIFFERENT &&
            entry.isFilePair() &&
            entry.hasKnownTimes() &&
            entry.leftTime() > entry.rightTime()
    }

    /** 被排除在「只复制较新」之外的左侧较新目录数量（界面上要说明）。 */
    val newerDirectoriesOnLeft: Int get() = entries.count { entry ->
        entry.state == DiffState.DIFFERENT &&
            !entry.isFilePair() &&
            entry.hasKnownTimes() &&
            entry.leftTime() > entry.rightTime()
    }

    /**
     * 因为「时间未知」而被排除在「只复制较新」之外的同名文件数量（界面上要说明）。
     *
     * 只数文件对：目录本来就不参与自动同步，混进来只会让这条说明变得难以解释
     * （用户会问「那这些目录到底同不同步」）。
     */
    val unknownTimes: Int get() = entries.count { entry ->
        entry.state == DiffState.DIFFERENT && entry.isFilePair() && !entry.hasKnownTimes()
    }

    val onlyLeftEntries: List<DiffEntry> get() = entries.filter { it.state == DiffState.ONLY_LEFT }
}

/** 两侧都是文件（任一侧是目录就不参与「只复制较新」，见 [DiffResult.newerOnLeft]）。 */
private fun DiffEntry.isFilePair(): Boolean = left?.isDirectory != true && right?.isDirectory != true

/** 两侧时间都已知：协议层用 -1 / 0 表示「这个列表项没有时间」，不能当成「最旧」。 */
private fun DiffEntry.hasKnownTimes(): Boolean =
    (left?.lastModified ?: 0) > 0 && (right?.lastModified ?: 0) > 0

private fun DiffEntry.leftTime(): Long = left?.lastModified ?: 0

private fun DiffEntry.rightTime(): Long = right?.lastModified ?: 0

object FolderDiffEngine {

    /**
     * 对比两个目录。
     *
     * [report] = 长操作进度（审计 U4）：读取两侧目录、逐项比较都会上报，同时获得协作式取消
     * （取消后不再出结果框，只留「已取消」提示）。
     */
    suspend fun compare(
        container: AppContainer,
        left: VfsUri,
        right: VfsUri,
        report: BusyReporter? = null,
    ): DiffResult =
        withContext(Dispatchers.IO) {
            report?.note("读取左侧目录…")
            // 会话不可用必须报错：按「空目录」静默对比会得出整片「仅左侧/仅右侧」的错误结论，
            // 两个操作按钮还会据此真的发任务（见审查记录 §1-🟡6）。
            val leftVfs = container.locator.find(left)
                ?: throw VfsException.Unsupported("左侧目录不可用（会话未连接）")
            val rightVfs = container.locator.find(right)
                ?: throw VfsException.Unsupported("右侧目录不可用（会话未连接）")
            val leftItems = leftVfs.list(left).associateBy { it.name }
            report?.note("读取右侧目录…")
            val rightItems = rightVfs.list(right).associateBy { it.name }
            val names = (leftItems.keys + rightItems.keys).sorted()
            val entries = names.mapIndexed { index, name ->
                report?.report((index + 1).toLong(), names.size.toLong(), "比较 ${index + 1}/${names.size}")
                val l = leftItems[name]
                val r = rightItems[name]
                val state = when {
                    l != null && r == null -> DiffState.ONLY_LEFT
                    l == null && r != null -> DiffState.ONLY_RIGHT
                    l != null && r != null && (l.isDirectory != r.isDirectory || l.size != r.size) -> DiffState.DIFFERENT
                    l != null && r != null && l.lastModified != r.lastModified -> DiffState.DIFFERENT
                    else -> DiffState.IDENTICAL
                }
                DiffEntry(name, state, l, r)
            }
            DiffResult(
                leftDir = left,
                rightDir = right,
                entries = entries,
                identical = entries.count { it.state == DiffState.IDENTICAL },
                different = entries.count { it.state == DiffState.DIFFERENT },
                onlyLeft = entries.count { it.state == DiffState.ONLY_LEFT },
                onlyRight = entries.count { it.state == DiffState.ONLY_RIGHT },
            )
        }
}

/** 对比结果面板：统计 + 常用动作（MT 的「文件夹差异对比」） */
@Composable
fun FolderDiffDialog(
    result: DiffResult,
    onCopyOnlyLeft: () -> Unit,
    onCopyNewer: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("目录对比") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("左：${result.leftDir.displayPath}", style = MaterialTheme.typography.labelSmall)
                Text("右：${result.rightDir.displayPath}", style = MaterialTheme.typography.labelSmall)
                Text(
                    "相同 ${result.identical} · 不同 ${result.different} · 仅左侧 ${result.onlyLeft} · 仅右侧 ${result.onlyRight}",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
                // 「只复制较新」只处理文件：目录按整棵子树覆盖会把右侧更新过的文件抹掉，
                // 所以这里明确告诉用户有多少左侧较新的目录没有参与自动同步。
                if (result.newerDirectoriesOnLeft > 0) {
                    Text(
                        "另有 ${result.newerDirectoriesOnLeft} 个左侧较新的目录未参与「只复制较新」（避免整目录覆盖）；需要时请单独复制该目录。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                // 时间未知的项以前会被当成「最旧」，于是右侧任何值都算「较新」→ 整批 OVERWRITE。
                // 现在它们不参与自动同步，但必须在这里说清楚，否则用户会以为「只复制较新」什么都没漏。
                if (result.unknownTimes > 0) {
                    Text(
                        "另有 ${result.unknownTimes} 项时间未知，未参与「只复制较新」（FTP / 部分 WebDAV 不返回修改时间，需手动确认哪边更新）。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val preview = result.entries.filter { it.state != DiffState.IDENTICAL }.take(40)
                preview.forEach { entry ->
                    val mark = when (entry.state) {
                        DiffState.ONLY_LEFT -> "← 仅左"
                        DiffState.ONLY_RIGHT -> "→ 仅右"
                        DiffState.DIFFERENT -> "≠ 不同"
                        DiffState.IDENTICAL -> "= 相同"
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(mark, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
                        Text(
                            entry.name + ((entry.left ?: entry.right)?.let { m -> if (m.isDirectory) "/" else "  ${Fmt.size(m.size)}" } ?: ""),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
                if (result.entries.size > preview.size + result.identical) {
                    Text("…（只列出差异项前 40 条）", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = { onCopyOnlyLeft(); onDismiss() }) { Text("仅复制左侧") }
                TextButton(onClick = { onCopyNewer(); onDismiss() }) { Text("只复制较新") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}
