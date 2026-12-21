package com.u707t.panelfm.ui.browser

import android.app.Activity
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Text
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.core.graphics.drawable.toBitmap
import androidx.compose.foundation.layout.Spacer
import com.u707t.panelfm.core.ui.DividerPx
import com.u707t.panelfm.core.ui.HSeparator
import com.u707t.panelfm.core.ui.IconTextButton
import com.u707t.panelfm.core.ui.MtActionButton
import com.u707t.panelfm.core.ui.MtBottomIconButton
import com.u707t.panelfm.core.ui.MtGesture
import com.u707t.panelfm.core.ui.MtIcon
import com.u707t.panelfm.core.ui.MtMenuRow
import com.u707t.panelfm.core.ui.LocalPanelDarkTheme
import com.u707t.panelfm.core.ui.MtSpec
import com.u707t.panelfm.core.ui.MtVectorIcon
import com.u707t.panelfm.core.ui.PaneEdgeShadow
import com.u707t.panelfm.core.ui.VDividerPx
import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.common.MimeTypes
import com.u707t.panelfm.core.data.PrefsStore
import com.u707t.panelfm.core.model.ConnectionConfig
import com.u707t.panelfm.core.model.ConnectionType
import com.u707t.panelfm.core.model.SortBy
import com.u707t.panelfm.core.model.SortSpec
import com.u707t.panelfm.core.model.TransferOp
import com.u707t.panelfm.core.transfer.TaskState
import com.u707t.panelfm.core.transfer.TransferTaskSnapshot
import com.u707t.panelfm.core.transfer.overallProgress
import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.SpaceInfo
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.local.LocalVolume
import com.u707t.panelfm.core.vfs.local.LocalVolumes
import com.u707t.panelfm.ui.preview.OpenWithDialog
import com.u707t.panelfm.ui.preview.OpenWithManageDialog
import com.u707t.panelfm.ui.preview.OpenWithOption
import com.u707t.panelfm.ui.preview.PreviewMode
import com.u707t.panelfm.core.vfs.VfsUri
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import com.u707t.panelfm.core.ui.ClaudeDropdownMenu

// ================================================================================================
// 从 DualPaneScreen 拆出（重审 🔴1b）：⋮ 菜单 + 长按动作菜单（共享 BrowserDialogsState）。
// ================================================================================================

@Composable
internal fun BrowserMoreMenu(
    controller: BrowserController,
    ui: BrowserUiState,
    ds: BrowserDialogsState,
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current
    val focused = ui.focusedPane
    val focusSide = ui.focused
    // Wave B · B3：加载中禁用「交换窗口 / 同步」并显示原因。swapPanes() 本身在 v2.7.6
    // 已能安全取消两侧加载，但用户在加载中点它多半是误触；同步则会互相覆盖列举结果。
    val anyLoading = ui.left.loading || ui.right.loading
    // 订阅剪贴板：复制后「粘贴」两项要立刻出现在菜单里，移动粘贴后要立刻消失
    val clipboardItems by controller.clipboard.collectAsState()
    with(ds) {
        // ---------------- ⋮ 菜单
        //   顺序**逐条对照 MT 截图**（右半屏的菜单）：
        //     刷新 / 搜索 / 全选 / 过滤 / 排序方式 / 隐藏文件 ▶ / 添加书签 / 设为首页 /
        //     交换窗口 / 设置 / 退出
        //   PanelFM 的扩展项（粘贴 / 类型过滤 / 浏览模式 / 比较目录 / 网络初始路径 /
        //   压缩包专属）插在同语义位置，不改变 MT 的前几项顺序。
        ClaudeDropdownMenu(expanded = showMoreMenu, onDismissRequest = { showMoreMenu = false }) {
            if (!hiddenSub) {
                MtMenuRow(MtIcon.SYNC, "刷新") { showMoreMenu = false; controller.refresh(focusSide) }
                MtMenuRow(MtIcon.SEARCH, "搜索") { showMoreMenu = false; showSearch = true }
                // F13 + 审计 🟡：结果被用户收起、或页面被预览/编辑器顶掉再回来时，都从这里重开。
                // 结果与「还在不在搜」都在应用级控制器里，所以离开页面后这一行依然出现（旧实现返回后结果已丢，
                // 这里永远是空的）。计数与结果对话框 / 提示文案同源：controller.search.visible。
                val searchRows by controller.search.visible.collectAsState()
                val searchRunning by controller.search.searching.collectAsState()
                if (searchMenuVisible(hasResults = searchRows != null, dialogOpen = searchResultsOpen)) {
                    MtMenuRow(MtIcon.SEARCH, searchMenuLabel(searchRows?.size ?: 0, searchRunning)) {
                        showMoreMenu = false
                        searchResultsOpen = true
                    }
                }
                MtMenuRow(MtIcon.SELECT_ALL, "全选") { showMoreMenu = false; controller.selectAll(focusSide) }
                MtMenuRow(MtIcon.LOW_PRIORITY, "过滤") { showMoreMenu = false; filterInput = true }
                // 已过滤时给一个显式出口（不必再打开对话框清空）
                if (focused.filtered) {
                    MtMenuRow(MtIcon.CLOSE, "清除过滤") {
                        showMoreMenu = false
                        controller.setSearch(focusSide, "")
                        controller.setFilter(focusSide, null)
                        controller.showStatus("已清除过滤")
                    }
                }
                MtMenuRow(MtIcon.SORT, "排序方式") { showMoreMenu = false; showSortDialog = true }
                // 隐藏文件 ▶（MT：带勾选态的子菜单）
                MtMenuRow(MtIcon.EYE_OFF, "隐藏文件", trailing = MtIcon.CHEVRON_R) { hiddenSub = true }
                MtMenuRow(MtIcon.BOOKMARK, "添加书签") { showMoreMenu = false; controller.addBookmark(focusSide) }
                MtMenuRow(MtIcon.HOME, "设为首页") { showMoreMenu = false; controller.setAsHome(focusSide) }
                MtMenuRow(
                    MtIcon.SWAP,
                    "交换窗口",
                    trailingText = if (anyLoading) "加载中" else null,
                    enabled = !anyLoading,
                ) {
                    showMoreMenu = false
                    controller.swapPanes()
                    controller.showStatus("已交换窗口")
                }
                // ---- 以下是 PanelFM 的扩展项（MT 的 ⋮ 里没有，但语义上属于同一层）----
                MtMenuRow(MtIcon.KEYBOARD, "跳转到路径…") { showMoreMenu = false; gotoPath = true }
                MtMenuRow(MtIcon.COPY, "复制到剪贴板") { showMoreMenu = false; controller.copySelectionToClipboard(focusSide) }
                if (clipboardItems.isNotEmpty()) {
                    MtMenuRow(MtIcon.PASTE, "粘贴到当前目录") { showMoreMenu = false; controller.pasteFromClipboard(focusSide) }
                    MtMenuRow(MtIcon.CUT, "移动粘贴到当前目录") { showMoreMenu = false; controller.pasteFromClipboard(focusSide, move = true) }
                }
                // MT 0x7f1104ab「已设置为该网络存储的初始路径」：把当前路径写回连接的初始路径
                if (focused.uri.scheme != "local" && focused.uri.scheme != "archive") {
                    MtMenuRow(MtIcon.LOCATE, "设为该网络存储的初始路径") {
                        showMoreMenu = false
                        controller.setAsConnectionInitialPath(focusSide)
                    }
                }
                MtMenuRow(
                    MtIcon.SYNC,
                    "同步（另一窗格跟随本窗格）",
                    trailingText = if (anyLoading) "加载中" else null,
                    enabled = !anyLoading,
                ) { showMoreMenu = false; controller.syncPath() }
                MtMenuRow(MtIcon.VIEW_SIDEBAR, "新建标签页") { showMoreMenu = false; controller.newTab(focusSide) }
                if (focused.uri.scheme == "archive") {
                    // MT：压缩包内时，右上角菜单提供「测试压缩包完整性」与解压
                    MtMenuRow(MtIcon.VERIFIED, "测试压缩包完整性") { showMoreMenu = false; controller.testArchive(focusSide) }
                    MtMenuRow(MtIcon.ARCHIVE, "解压到对面窗格") {
                        showMoreMenu = false
                        controller.extractTo(focusSide, ui.pane(focusSide.other).uri)
                    }
                    MtMenuRow(MtIcon.FOLDER, "解压到压缩包所在目录") {
                        showMoreMenu = false
                        val encoded = com.u707t.panelfm.core.vfs.archive.ArchiveVfs.parseEncodedHost(focused.uri.path)
                        val host = encoded?.let { VfsUri.decodeHost(it) }?.let { runCatching { VfsUri.parse(it) }.getOrNull() }
                        val dir = host?.parent
                        if (dir != null) controller.extractTo(focusSide, dir)
                        else controller.showStatus("无法确定压缩包所在目录")
                    }
                    // MT 0x7f0c00ce「解压」对话框：三个单选（单独的文件夹 / 当前目录 / 文件夹…）+ 基于另一窗口路径
                    MtMenuRow(MtIcon.ARCHIVE, "解压…") {
                        showMoreMenu = false
                        extractDirPicker = true
                    }
                    MtMenuRow(MtIcon.UPLOAD, "添加对面选中项到压缩包") { showMoreMenu = false; controller.addToArchive(focusSide) }
                }
                MtMenuRow(MtIcon.COMPARE, "比较两个目录") { showMoreMenu = false; controller.compareDirectories() }
                // 浏览模式（MT 0x7f1101fb/1fc/1fd/1fe：单列 / 双列 / 自动切换）
                Box {
                    MtMenuRow(MtIcon.LAYERS, "浏览模式（${ui.effectiveBrowseMode.label}）", trailing = MtIcon.CHEVRON_R) { browseSub = true }
                    ClaudeDropdownMenu(expanded = browseSub, onDismissRequest = { browseSub = false }) {
                        BrowseMode.entries.forEach { mode ->
                            MtMenuRow(
                                icon = MtIcon.LAYERS,
                                label = mode.label,
                                checked = mode == ui.browseMode,
                            ) { showMoreMenu = false; browseSub = false; controller.setBrowseMode(mode) }
                        }
                    }
                }
                // 类型过滤（MT 的「过滤」下拉：文件夹 / 图片 / 视频 …）
                MtMenuRow(
                    MtIcon.FILE,
                    "类型过滤" + (focused.filterKind?.let { "（已过滤）" } ?: ""),
                ) { showMoreMenu = false; showTypeFilter = true }
                MtMenuRow(MtIcon.SETTINGS, "设置") { showMoreMenu = false; onOpenSettings() }
                MtMenuRow(MtIcon.EXIT, "退出") {
                    showMoreMenu = false
                    (context as? Activity)?.finishAffinity()
                }
            } else {
                // 隐藏文件 ▶ 子菜单（MT：带勾选态）
                MtMenuRow(MtIcon.CHEVRON_L, "隐藏文件") { hiddenSub = false }
                MtMenuRow(MtIcon.CHECK, "显示隐藏文件", checked = focused.showHidden) {
                    showMoreMenu = false
                    if (!focused.showHidden) controller.toggleHidden(focusSide)
                }
                MtMenuRow(MtIcon.CLOSE, "不显示隐藏文件", checked = !focused.showHidden) {
                    showMoreMenu = false
                    if (focused.showHidden) controller.toggleHidden(focusSide)
                }
            }
        }
    }
}

@Composable
internal fun BrowserActionSheets(
    container: AppContainer,
    controller: BrowserController,
    ui: BrowserUiState,
    ds: BrowserDialogsState,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val focused = ui.focusedPane
    val focusSide = ui.focused
    with(ds) {
        // ---------------- MT 动作菜单（长按文件，截图2 布局）
        rowAction?.let { item ->
            // 长按弹的是「这一项」的菜单：它若在当前选择集里 → 作用于整个选择集，否则只作用于这一项。
            // （不能让下游退化成 targetSources()：没有选择时那会指向**整个目录**，见 menuTargets 注释）
            val picked = menuTargets(focused.selectedItems, item)
            val pickedUris = picked.map { it.uri }
            // MT 置灰规则：选中项含文件夹时，分享 / 打开方式 不可用（系统不支持分享文件夹）
            val anyDirectory = picked.any { it.isDirectory }
            // MT：同时选中两个文件时长按出现「文件对比」
            val twoFiles = picked.size == 2 && picked.none { it.isDirectory }
            MtActionSheet(
                actions = buildList {
                    // MT：箭头跟随目标窗口方向 —— 选中项在左窗格 → `复制 ->`；在右窗格 → `<- 复制`
                    add(MtAction("copy_to", crossPaneLabel("复制", focusSide), MtIcon.COPY, singleWindow = true))
                    add(MtAction("move_to", crossPaneLabel("移动", focusSide), MtIcon.CUT, singleWindow = true))
                    add(MtAction("delete", "删除", MtIcon.DELETE))
                    add(MtAction("rename", if (picked.size > 1) "批量重命名" else "重命名", MtIcon.EDIT))
                    add(MtAction("tools", "工具", MtIcon.BUILD))
                    add(MtAction("compress", "压缩", MtIcon.ARCHIVE))
                    if (twoFiles) add(MtAction("diff", "文件对比", MtIcon.COMPARE))
                    add(MtAction("properties", "属性", MtIcon.INFO))
                    add(MtAction("share", "分享", MtIcon.SHARE, enabled = !anyDirectory))
                    // 多选时这条动作只处理第一项（下方 `picked.firstOrNull()`）：把限制写进文案，
                    // 否则用户以为整批都会被问一次（审计 🔵3）。
                    //
                    // ⚠️ 这是**产品口径**，不是待修 bug：系统「打开方式」每次只能问一个文件，
                    // 批量问一轮既打断用户也不符合 MT 的行为，因此保留 `firstOrNull()`，
                    // 只把「仅第一项」写进文案。请勿再把它当缺陷改回批量 / 改成置灰。
                    add(MtAction("open_with", openWithMenuLabel(picked.size), MtIcon.CHECK, enabled = !anyDirectory))
                    add(MtAction("clipboard", "复制到剪贴板", MtIcon.PASTE))
                    add(MtAction("bookmark", "添加书签", MtIcon.BOOKMARK))
    
                    // ---- 按文件类型的二级菜单（MT 语义）：压缩包解压 / APK 安装等
                    val inArchive = focused.uri.scheme == "archive"
                    val single = picked.singleOrNull()
                    if (single != null && !single.isDirectory) {
                        val kind = TypeActions.kindOf(single.extension)
                        val installable = single.uri.scheme == "local"
                        val ids = TypeActions.typedActionIds(
                            extension = single.extension,
                            isDirectory = false,
                            inArchive = inArchive,
                            apkInstallable = installable,
                        )
                        if (ids.isNotEmpty()) {
                            val section = "对「${single.name}」"
                            ids.forEach { id ->
                                val icon = when (id) {
                                    TypeActions.ACTION_EXTRACT_HERE -> MtIcon.ARCHIVE
                                    TypeActions.ACTION_EXTRACT_OWN_FOLDER -> MtIcon.FOLDER
                                    TypeActions.ACTION_EXTRACT_PICK -> MtIcon.FOLDER
                                    TypeActions.ACTION_BROWSE_ARCHIVE -> MtIcon.EXPLORE
                                    TypeActions.ACTION_INSTALL -> MtIcon.GET_APP
                                    TypeActions.ACTION_APK_INFO -> MtIcon.ANDROID
                                    TypeActions.ACTION_EXTRACT_APK_ICON -> MtIcon.IMAGE
                                    TypeActions.ACTION_CONVERT_APK -> MtIcon.SAVE_ALT
                                    TypeActions.ACTION_OPEN_INTERNAL -> MtIcon.EYE
                                    TypeActions.ACTION_EDIT_TEXT -> MtIcon.EDIT
                                    TypeActions.ACTION_RENDER -> MtIcon.DESC
                                    TypeActions.ACTION_SQLITE_BROWSE -> MtIcon.LAYERS
                                    TypeActions.ACTION_READ_EPUB -> MtIcon.DESC
                                    else -> MtIcon.CHECK
                                }
                                add(MtAction(id, TypeActions.labelOf(id, kind), icon, section = section))
                            }
                        }
                    }
                },
                onAction = { id ->
                    rowAction = null
                    when (id) {
                        "copy_to" -> controller.copyToOther(focusSide, overrideSources = pickedUris)
                        "move_to" -> controller.moveToOther(focusSide, overrideItems = picked)
                        "delete" -> {
                            // 压缩包内删除同样要确认：它会重写整个压缩包且不进回收站，
                            // 之前长按菜单直达 deleteInsideArchive，点错一次即永久丢内容。
                            deleting = picked
                        }
                        "rename" -> startRename(picked, focused.uri.scheme == "archive")
                        "diff" -> controller.startFileDiff(focusSide)
                        "tools" -> toolsFor = item
                        "compress" -> {
                            compressTargets = picked
                            compressFormatPicker = true
                        }
                        "properties" -> controller.showProperties(picked)
                        "share" -> shareItems(container, context, picked) { msg -> controller.showStatus(msg) }
                        // 只打开第一项：与上方文案「打开方式（仅第一项）…」一致（产品口径，见上）。
                        "open_with" -> picked.firstOrNull()?.let { openWithFor = it }
                        "clipboard" -> controller.copySelectionToClipboard(focusSide, overrideSources = pickedUris)
    
                        "bookmark" -> {
                            controller.addBookmark(focusSide)
                        }
    
                        // ---- 按类型的二级菜单（MT 语义）
                        // ⚠️ 文件列表里的压缩包 → extractArchiveTo（整包展开）；
                        //    旧接线误用了「压缩包内部解压」的 extractTo → 「解压到当前目录」实际是**复制**压缩包自身。
                        TypeActions.ACTION_EXTRACT_HERE ->
                            if (item.uri.scheme == "archive") controller.extractTo(focusSide, focused.uri)
                            else controller.extractArchiveTo(item, focused.uri)
                        TypeActions.ACTION_EXTRACT_OWN_FOLDER -> {
                            val parent = item.uri.parent
                            when {
                                parent == null -> controller.showStatus("无法确定压缩包所在目录")
                                item.uri.scheme == "archive" -> controller.extractToOwnFolder(focusSide, parent)
                                else -> controller.extractArchiveTo(item, parent, ownFolder = true)
                            }
                        }
                        TypeActions.ACTION_EXTRACT_PICK -> {
                            extractDialogFor = item
                        }
                        TypeActions.ACTION_BROWSE_ARCHIVE -> {
                            controller.openWith(item, com.u707t.panelfm.ui.preview.PreviewMode.ARCHIVE)
                        }
                        TypeActions.ACTION_INSTALL -> installApk(container, context, item) { msg ->
                            controller.showStatus(msg)
                        }
                        TypeActions.ACTION_APK_INFO -> {
                            // v2.5.2：长按「APK 信息」与单击同一个入口（MT 那张卡片），
                            // 整页详情走卡片里的「功能 → APK 详细信息」
                            controller.showApkInfo(item)
                        }
                        TypeActions.ACTION_EXTRACT_APK_ICON -> extractApkIcon(container, context, item) { msg ->
                            controller.showStatus(msg)
                        }
                        TypeActions.ACTION_CONVERT_APK -> {
                            if (item.uri.scheme != "local") {
                                controller.showStatus("网络 / 压缩包内的安装包请先复制到本地再转换")
                            } else {
                                apkConvertFor = item
                            }
                        }
                        TypeActions.ACTION_OPEN_INTERNAL -> controller.openWith(item, com.u707t.panelfm.ui.preview.PreviewMode.AUTO)
                        TypeActions.ACTION_EDIT_TEXT -> controller.openWith(item, com.u707t.panelfm.ui.preview.PreviewMode.EDITOR)
                        TypeActions.ACTION_RENDER -> controller.openWith(item, com.u707t.panelfm.ui.preview.PreviewMode.RENDER)
                        TypeActions.ACTION_SQLITE_BROWSE -> controller.openWith(item, com.u707t.panelfm.ui.preview.PreviewMode.SQLITE)
                        TypeActions.ACTION_READ_EPUB -> controller.openWith(item, com.u707t.panelfm.ui.preview.PreviewMode.EPUB)
                        TypeActions.ACTION_OPEN_WITH -> openWithFor = item
                    }
                },
                onLongAction = { id ->
                    rowAction = null
                    when (id) {
                        // F8：把本次菜单的显式目标一起记下来（菜单长按 = 单窗口操作，目标不能丢）
                        "copy_to" -> {
                            singleWindowTargets = picked
                            singleWindowOp = TransferOp.COPY
                        }
                        "move_to" -> {
                            singleWindowTargets = picked
                            singleWindowOp = TransferOp.MOVE
                        }
                    }
                },
                onDismiss = { rowAction = null },
            )
        }
    
        // ---------------- 工具子菜单（MT 的「工具」）
        toolsFor?.let { item ->
            MtActionSheet(
                title = "工具 · ${item.name}",
                actions = listOf(
                    MtAction("copy_path", "复制路径", MtIcon.COPY),
                    MtAction("crc32", "校验值 CRC32", MtIcon.TAG),
                    MtAction("md5", "校验值 MD5", MtIcon.TAG),
                    MtAction("sha1", "校验值 SHA-1", MtIcon.TAG),
                    MtAction("sha256", "校验值 SHA-256", MtIcon.TAG),
                    MtAction("chmod", "修改权限", MtIcon.LOCK),
                    MtAction(
                        "swap_name",
                        "交换文件名",
                        MtIcon.SWAP,
                        enabled = focused.selection.size == 2,
                    ),
                    MtAction("select_all", "全选", MtIcon.SELECT_ALL),
                    MtAction("invert", "反选", MtIcon.SELECT_ALL),
                    MtAction("same_type", "类选", MtIcon.LAYERS),
                    MtAction("exit", "退出多选", MtIcon.CLOSE),
                ),
                onAction = { id ->
                    toolsFor = null
                    when (id) {
                        "copy_path" -> {
                            clipboard.setText(AnnotatedString(item.uri.toString()))
                            controller.showStatus("路径已复制：${item.uri.displayPath}")
                        }
                        "crc32" -> controller.checksum(item.uri, "CRC32") { r ->
                            message = "CRC32" to (r ?: "计算失败")
                        }
                        "sha1" -> controller.checksum(item.uri, "SHA-1") { r ->
                            message = "SHA-1" to (r ?: "计算失败")
                        }
                        "md5" -> controller.checksum(item.uri, "MD5") { r ->
                            message = "MD5" to (r ?: "计算失败")
                        }
                        "sha256" -> controller.checksum(item.uri, "SHA-256") { r ->
                            message = "SHA-256" to (r ?: "计算失败")
                        }
                        "chmod" -> permissionFor = item
                        "swap_name" -> controller.swapSelectedNames(focusSide)
                        "select_all" -> controller.selectAll(focusSide)
                        "invert" -> controller.invertSelection(focusSide)
                        // 🔵6：长按菜单里的「类选」以**按下的这一项**为样本（此前没有选择集时静默无动作）
                        "same_type" -> controller.selectSameType(focusSide, item)
                        "exit" -> controller.clearSelection(focusSide)
                    }
                },
                onLongAction = {},
                onDismiss = { toolsFor = null },
            )
        }
    }
}
