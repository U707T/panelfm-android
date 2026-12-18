package com.u707t.panelfm.ui.tools

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.ui.browser.PaneSide
import com.u707t.panelfm.ui.browser.TextInputDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ================================================================================================
// 「提取安装包 → 选择导出位置」对话框。
//
// 结构对齐 DialogsApkConvert / DialogsInput 的既有写法：AlertDialog + 单选行 + TextInputDialog，
// 自定义目录复用同一个输入框（自动聚焦 / 回车提交都由它负责）。
// 目录是否真实存在放在「导出」按钮里校验：stat 是 suspend，输入框回调是同步的，
// 校验失败就留在本对话框里显示原因，绝不开始写文件。
// ================================================================================================

/**
 * 选择导出目录。
 *
 * @param options [exportDestinations] 的结果（第一项 = 当前窗格，默认选中）
 * @param anchor 自定义路径的锚点（当前窗格所在存储的 URI）
 * @param focusedSide 自定义路径导出的「定位」窗格（锚点存储所属窗格）
 * @param onConfirm 用户确认且目录校验通过后回调；调用方随后才真正开始导出
 */
@Composable
internal fun ExportDestinationDialog(
    container: AppContainer,
    app: InstalledApp,
    options: List<ExportDestination>,
    anchor: VfsUri,
    focusedSide: PaneSide,
    onDismiss: () -> Unit,
    onConfirm: (ExportDestination) -> Unit,
) {
    val scope = rememberCoroutineScope()
    /** 0 = 当前窗格，1 = 另一窗格；2 = 自定义路径（与候选列表分开，候选可能只有一项） */
    var selected by remember { mutableStateOf(0) }
    /** 最近一次确认过的自定义输入（重新打开输入框时回填） */
    var customInput by remember { mutableStateOf("") }
    var customUri by remember { mutableStateOf<VfsUri?>(null) }
    var editingCustom by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    /** 正在 stat 校验自定义目录（期间禁用按钮，避免连点） */
    var checking by remember { mutableStateOf(false) }

    val customDest = customUri?.let { ExportDestination(focusedSide, it, "自定义路径") }

    /** 目标目录的最终展示路径（对话框里必须让用户看到确认后到底写哪儿） */
    fun targetPath(): String = when {
        selected == 2 -> customUri?.displayPath ?: "（尚未填写）"
        else -> options.getOrNull(selected)?.uri?.displayPath ?: "（未选择）"
    }

    fun confirm() {
        if (selected != 2) {
            val dest = options.getOrNull(selected)
            if (dest == null) {
                error = "请选择导出位置"
            } else {
                // 窗格目录一定存在（列表就是从它加载的）；直接导出，不再多一次 stat
                onConfirm(dest)
            }
            return
        }
        val typed = customDest
        if (typed == null) {
            error = "请先填写自定义目录"
            editingCustom = true
            return
        }
        if (checking) return
        checking = true
        error = null
        // 校验在对话框自己的作用域里跑：用户取消 / 关掉对话框就一起取消，不会偷偷开始导出
        scope.launch {
            // find()/stat() 都可能抛异常；必须保证 checking 复位，否则对话框会永远停在
            // 「检查中…」且取消按钮被禁用（用户只能杀进程）。
            val failure = runCatching { exportDirectoryError(container, typed.uri) }
                .getOrElse { "无法校验目标目录：${it.message ?: it::class.java.simpleName}" }
            checking = false
            if (failure == null) onConfirm(typed) else error = failure
        }
    }

    // 自定义路径用 TextInputDialog 单独一层：打开输入框时先收起本对话框，
    // 避免两个 Dialog 同时抢焦点 / 叠加两层遮罩，返回键也不会关错层。
    if (!editingCustom) {
        AlertDialog(
            onDismissRequest = { if (!checking) onDismiss() },
            title = { Text("导出安装包") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        app.label,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "${AppList.exportFileName(app.label, app.versionName, isBundle = app.splitCount > 1)}" +
                            " · ${Fmt.size(app.bytes)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.size(8.dp))

                    options.forEachIndexed { index, option ->
                        DestinationRow(
                            selected = selected == index,
                            title = option.label,
                            path = option.uri.displayPath,
                            onSelect = {
                                selected = index
                                error = null
                            },
                        )
                    }
                    DestinationRow(
                        selected = selected == 2,
                        title = "自定义路径",
                        path = customUri?.displayPath ?: "以当前窗格所在存储为锚点，可输入绝对或相对路径",
                        onSelect = {
                            selected = 2
                            error = null
                            editingCustom = true
                        },
                    )

                    Spacer(Modifier.size(8.dp))
                    Text(
                        "目标目录",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        targetPath(),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (selected == 2 && customUri == null) {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                    )
                    error?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { confirm() }, enabled = !checking) {
                    Text(if (checking) "检查中…" else "导出")
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss, enabled = !checking) { Text("取消") }
            },
        )
    }

    if (editingCustom) {
        TextInputDialog(
            title = "自定义导出目录",
            initial = customInput,
            label = "目录路径",
            hint = "绝对路径以 / 开头；相对路径以 ${anchor.displayPath} 为基准",
            confirmLabel = "确定",
            onConfirm = { typed ->
                val resolved = resolveExportPath(anchor, typed)
                if (resolved == null) {
                    error = "请输入导出目录"
                } else {
                    customInput = typed
                    customUri = resolved
                    selected = 2
                    error = null
                }
            },
            onDismiss = { editingCustom = false },
        )
    }
}

/** 一行单选（与 DialogsApkConvert 的 ABI 单选项同形：RadioButton + 两行文案） */
@Composable
private fun DestinationRow(
    selected: Boolean,
    title: String,
    path: String,
    onSelect: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onSelect)
        Column(Modifier.padding(start = 2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(
                path,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * 自定义目录的校验：必须存在且是目录。
 *
 * 返回 null = 可以使用；否则是给用户看的原因（对话框内展示，不开始导出）。
 */
private suspend fun exportDirectoryError(container: AppContainer, dir: VfsUri): String? =
    withContext(Dispatchers.IO) {
        val vfs = container.locator.find(dir)
            ?: return@withContext "目标存储不可用：${dir.displayPath}"
        runCatching { vfs.stat(dir) }.fold(
            onSuccess = { meta ->
                if (meta.isDirectory) null else "不是目录：${dir.displayPath}"
            },
            onFailure = {
                "目录不存在：${dir.displayPath}"
            },
        )
    }
