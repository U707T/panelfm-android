package com.u707t.panelfm.ui.browser

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.RadioButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.common.MimeTypes
import com.u707t.panelfm.core.data.PrefsStore
import com.u707t.panelfm.core.model.TransferOp
import com.u707t.panelfm.ui.preview.OpenWithDialog
import com.u707t.panelfm.ui.preview.OpenWithManageDialog
import com.u707t.panelfm.ui.preview.OpenWithOption
import com.u707t.panelfm.ui.preview.PreviewMode
import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.coroutines.launch

// ================================================================================================
// 从 DualPaneScreen 拆出（重审 🔴1b）：全部对话框/输入框/搜索结果/状态提示/冲突与移动确认。
// ================================================================================================

@Composable
internal fun BrowserDialogHost(
    container: AppContainer,
    controller: BrowserController,
    ui: BrowserUiState,
    ds: BrowserDialogsState,
) {
    val focused = ui.focusedPane
    val focusSide = ui.focused
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val settings by container.settings.collectAsState()
    with(ds) {
        // ---------------- 各种输入框
        if (gotoPath) {
            // 路径输入框里给「真实路径」而不是 displayPath（本地是 /storage/emulated/0/…，
            // 网络是协议 URI）；配合 PathInput 的解析，粘贴回来能落在同一位置。
            val volumes = remember(context) { com.u707t.panelfm.core.vfs.local.LocalVolumes.volumes(context) }
            TextInputDialog(
                title = "跳转到路径",
                initial = pathTextOf(focused.uri, volumes),
                label = "路径",
                hint = "绝对路径 /storage/emulated/0/Download、相对路径 ../Music、~ 为存储根；" +
                    "也可写 sftp://… / s3://…；压缩包内写 a.zip!/目录",
                history = settings.inputHistory[PrefsStore.RecordKeys.PATH].orEmpty(),
                onConfirm = { input -> controller.jumpToPath(focusSide, input) },
                onDismiss = { gotoPath = false },
            )
        }
        if (filterInput) {
            // MT `app:recordKey="filter_record"`：过滤词带历史
            TextInputDialog(
                title = "过滤",
                initial = focused.search,
                label = "关键字",
                hint = "普通文本=包含；!文本=不包含；/正则；!/正则=正则否定。留空清除。",
                history = settings.inputHistory[PrefsStore.RecordKeys.FILTER].orEmpty(),
                // 允许留空提交 = 清除过滤（旧实现空文本不提交 → 过滤设上就取消不了）
                allowEmpty = true,
                onConfirm = { q ->
                    controller.setSearch(focusSide, q)
                    // 「清除」时把类型过滤也一并取消，否则列表仍被类型条件卡住
                    if (q.isBlank() && focused.filterKind != null) controller.setFilter(focusSide, null)
                    if (q.isNotBlank()) scope.launch { container.prefs.addInputHistory(PrefsStore.RecordKeys.FILTER, q) }
                    // 不再 refresh：过滤是纯客户端条件，setSearch/setFilter 已在内存里重算列表
                    // （旧实现这里会再拉一遍目录 —— 远端存储上是白等一次完整往返）
                },
                onDismiss = { filterInput = false },
            )
        }
        // MT 的「过滤」类型下拉（文件夹 / 图片 / 视频 / 音频 / 压缩包 / 文档…）：
        // 控制器与状态（PaneState.filterKind）早已支持，此前 UI 没有任何入口 → 补齐
        if (showTypeFilter) {
            val kinds = listOf(
                null to "全部类型",
                "dir" to "文件夹",
                com.u707t.panelfm.core.common.MimeTypes.Kind.IMAGE.name to "图片",
                com.u707t.panelfm.core.common.MimeTypes.Kind.VIDEO.name to "视频",
                com.u707t.panelfm.core.common.MimeTypes.Kind.AUDIO.name to "音频",
                com.u707t.panelfm.core.common.MimeTypes.Kind.ARCHIVE.name to "压缩包",
                com.u707t.panelfm.core.common.MimeTypes.Kind.APK.name to "APK",
                com.u707t.panelfm.core.common.MimeTypes.Kind.PDF.name to "PDF",
                com.u707t.panelfm.core.common.MimeTypes.Kind.FONT.name to "字体",
                com.u707t.panelfm.core.common.MimeTypes.Kind.CODE.name to "代码",
                com.u707t.panelfm.core.common.MimeTypes.Kind.TEXT.name to "文本",
            )
            AlertDialog(
                onDismissRequest = { showTypeFilter = false },
                title = { Text("类型过滤") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        kinds.forEach { (kind, label) ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickableNoRipple {
                                        showTypeFilter = false
                                        controller.setFilter(focusSide, kind)
                                    }
                                    .padding(vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = focused.filterKind == kind, onClick = null)
                                Text(label, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { showTypeFilter = false }) { Text("关闭") } },
            )
        }
        // MT 的搜索：文件名 + 搜索子目录 + 高级搜索（内容 / 大小范围）
        // v1.0 补：搜索结果上限询问（0x7f110430）、停止搜索（0x7f110686）、在当前结果中搜索（0x7f110619）
        //
        // 审计 🟡：这里**只负责发起 / 展示**。搜索作业与结果都在应用级的
        // `controller.search`（BrowserSearchStore）里 —— 打开预览 / 编辑器 / 主页会把本页移出组合，
        // 旧实现连搜索协程一起被取消、结果随 remember 丢失，返回后 ⋮ 菜单里根本没有「搜索结果」。
        val searchResults by controller.search.visible.collectAsState()
        val searching by controller.search.searching.collectAsState()
        val searchStopped by controller.search.stopped.collectAsState()
        val searchFailedDirs by controller.search.failedDirs.collectAsState()
        val searchContentFailures by controller.search.contentFailures.collectAsState()
        val searchRootPath by controller.search.rootPath.collectAsState()
        val searchAsk by controller.search.ask.collectAsState()

        if (showSearch) {
            MtSearchDialog(
                initialQuery = focused.search,
                history = settings.searchHistory,
                // 决策（正则校验 / 目录内过滤短路 / 起后台作业）全在控制器里，对话框只发起
                onSearch = { q, field, recursive, minSize, maxSize ->
                    // 只有**真的起了后台作业**才打开结果对话框（审计 R2）：两条短路（正则写错 /
                    // 非递归且无大小 → 目录内过滤）不产生新结果，无条件打开会把上一次的结果连同
                    // 旧 rootPath 一起弹出来，还盖掉「正则表达式有误」。
                    if (controller.startSearch(focusSide, q, field, recursive, minSize, maxSize)) {
                        searchResultsOpen = true
                    }
                },
                onDismiss = { showSearch = false },
            )
        }
        // 细化关键字参与派生过滤（controller.search.visible）：搜索还在跑（onPartial 不断换结果）时，
        // 显示出来的条目仍然只包含符合关键字的那些；三处计数（这里 / ⋮ 菜单 / 提示）都读同一份。
        val visibleResults = searchResults
        if (searchResultsOpen && visibleResults != null) {
            MtSearchResultsDialog(
                results = visibleResults,
                searching = searching,
                stopped = searchStopped,
                failedDirs = searchFailedDirs,
                contentFailures = searchContentFailures,
                rootPath = searchRootPath,
                onStop = { controller.stopSearch() },
                onRefine = {
                    // MT 0x7f110619「在当前结果中搜索」：按关键字筛选**全量**搜索结果
                    // （复用目录内过滤语法）。关键字存状态、在渲染处派生，替换而非累积（审计 🟡2）。
                    refineInput = true
                },
                onClear = {
                    // 控制器负责真正停下 + 释放结果（否则后台 onPartial 会立刻把结果填回来）
                    controller.clearSearch()
                    searchResultsOpen = false
                },
                onPick = { item ->
                    // F13：收起但保留结果数据（结果在应用级控制器里，⋮ →「搜索结果」可重开）
                    searchResultsOpen = false
                    controller.reveal(focusSide, item.uri)
                },
                onDismiss = {
                    searchResultsOpen = false
                    if (searching) {
                        // 这句话现在是真的：搜索跑在 container.scope 上，离开页面也不会被取消
                        controller.showStatus(searchRunningNotice(visibleResults.size))
                    }
                },
            )
        }
        if (refineInput) {
            TextInputDialog(
                title = "在当前结果中搜索",
                initial = "",
                label = "关键字",
                // 文案与语义一致（审计 🟡2）：筛选的是**全量搜索结果**，不是「当前这几条里再筛」；
                // 再次输入会**替换**上一次的关键字（不是累积）。
                hint = "按关键字筛选当前 ${visibleResults?.size ?: 0} 条搜索结果（支持 /正则、!否定；再次输入会替换上次的关键字）",
                onConfirm = { keyword ->
                    controller.refineSearch(keyword)
                    refineInput = false
                },
                onDismiss = { refineInput = false },
            )
        }
        // MT 0x7f110430「已搜索到 %s 个结果，你确定继续搜索？」（暂停搜索等回答）
        // 等待位在控制器里：对话框被页面销毁/重建也不会让搜索协程永远挂着
        searchAsk?.let { ask ->
            AlertDialog(
                onDismissRequest = { controller.answerSearchAsk(false) },
                title = { Text("搜索结果较多") },
                text = { Text("已搜索到 ${ask.count} 个结果，你确定继续搜索？") },
                confirmButton = {
                    TextButton(onClick = { controller.answerSearchAsk(true) }) { Text("继续搜索") }
                },
                dismissButton = {
                    TextButton(onClick = { controller.answerSearchAsk(false) }) { Text("停止搜索") }
                },
            )
        }
        val op = singleWindowOp
        if (op != null) {
            TextInputDialog(
                title = if (op == TransferOp.COPY) "复制到（本窗格内）" else "移动到（本窗格内）",
                initial = focused.uri.displayPath,
                label = "目标目录",
                hint = "单窗口操作：目标仍在当前窗格内，输入目录后立即执行",
                onConfirm = { path ->
                    val dest = focused.uri.withPath(if (path.startsWith("/")) path else "/$path")
                    // F8：显式目标必须跟着菜单长按的那次操作走（onDismiss 会在提交后被调用，先取出来）
                    val targets = singleWindowTargets.map { it.uri }
                    if (op == TransferOp.COPY) controller.copyWithinPane(focusSide, dest, targets)
                    else controller.moveWithinPane(focusSide, dest, targets)
                },
                onDismiss = {
                    singleWindowOp = null
                    singleWindowTargets = emptyList()
                },
            )
        }
        permissionFor?.let { item ->
            MtPermissionDialog(
                fileName = item.name,
                isDirectory = item.isDirectory,
                initialMode = item.permissions,
                canRecurse = item.isDirectory,
                onDismiss = { permissionFor = null },
                onConfirm = { mode, recurseFiles, recurseDirs ->
                    permissionFor = null
                    controller.changePermissions(item.uri, mode, recurseFiles, recurseDirs)
                },
            )
        }
        // 解压（复刻 MT 0x7f0c00ce「解压」）
        //  · extractDirPicker = 在压缩包**内部**时打开（目标默认本目录）
        //  · extractDialogFor = 在文件列表里长按**压缩包本身**时打开（MT 的三项：当前目录 / 单独文件夹 / 文件夹…）
        if (extractDirPicker || extractDialogFor != null) {
            val pickedArchive = extractDialogFor
            val encoded = com.u707t.panelfm.core.vfs.archive.ArchiveVfs.parseEncodedHost(focused.uri.path)
            val host = encoded?.let { VfsUri.decodeHost(it) }?.let { runCatching { VfsUri.parse(it) }.getOrNull() }
            val archiveParent = pickedArchive?.uri?.parent ?: host?.parent
            val archiveName = pickedArchive?.name ?: host?.name ?: "压缩包"
            val otherPaneUri = ui.pane(focusSide.other).uri.takeIf { it.scheme != "archive" }
            // F10：路径输入的解析锚点（压缩包内 = 压缩包宿主存储；否则 = 当前目录所在存储）
            val pathAnchor = host ?: focused.uri
            // F10：路径输入的对照基准（与它相同 = 未自定义 → 保持原「选择当前目录」模式）
            val basePath = if (pickedArchive != null) focused.uri.displayPath
            else archiveParent?.displayPath ?: focused.uri.displayPath
            MtExtractDialog(
                archiveName = archiveName.substringBeforeLast('.', archiveName),
                currentDirPath = basePath,
                otherPanePath = otherPaneUri?.displayPath,
                onDismiss = { extractDirPicker = false; extractDialogFor = null },
                onConfirm = { target, customPath, useOtherPane ->
                    val archiveItem = pickedArchive
                    extractDirPicker = false
                    extractDialogFor = null
                    // 把「目标路径 / 另一窗口路径」解析成真实目标；解析不出来 = null（走选择目录模式）
                    val typed = typedExtractPath(customPath, basePath)
                    val direct: VfsUri? = if (target == ExtractTarget.PICK_FOLDER) {
                        when {
                            useOtherPane && otherPaneUri != null -> otherPaneUri
                            typed != null -> runCatching { pathAnchor.withPath(typed) }.getOrNull()
                            else -> null
                        }
                    } else null
                    if (archiveItem != null) {
                        // 长按文件列表里的压缩包：按三项语义解压该压缩包
                        when (target) {
                            ExtractTarget.OWN_FOLDER -> archiveItem.uri.parent?.let {
                                controller.extractArchiveTo(archiveItem, it, ownFolder = true)
                            } ?: controller.showStatus("无法确定压缩包所在目录")
                            ExtractTarget.HERE -> controller.extractArchiveTo(archiveItem, focused.uri)
                            ExtractTarget.PICK_FOLDER ->
                                if (direct == null) {
                                    controller.startPickArchiveExtract(archiveItem)
                                } else {
                                    // F10：先校验目标目录真实存在（输入框里的路径不再被忽略）
                                    container.scope.launch {
                                        val ok = runCatching { container.locator.find(direct)?.stat(direct)?.isDirectory == true }
                                            .getOrDefault(false)
                                        if (ok) controller.extractArchiveTo(archiveItem, direct)
                                        else controller.showStatus("目标目录不存在或不是文件夹：${direct.displayPath}")
                                    }
                                }
                        }
                    } else {
                        when (target) {
                            ExtractTarget.OWN_FOLDER ->
                                if (archiveParent != null) controller.extractToOwnFolder(focusSide, archiveParent)
                                else controller.showStatus("无法确定压缩包所在目录")
                            ExtractTarget.HERE -> controller.extractTo(focusSide, focused.uri)
                            ExtractTarget.PICK_FOLDER ->
                                if (direct == null) {
                                    // MT 0x7f0c0025：进入「选择当前目录」模式，用户浏览到目标后点底栏的确认按钮
                                    controller.startPickDir(PickDirPurpose.EXTRACT)
                                } else {
                                    container.scope.launch {
                                        val ok = runCatching { container.locator.find(direct)?.stat(direct)?.isDirectory == true }
                                            .getOrDefault(false)
                                        if (ok) controller.extractTo(focusSide, direct)
                                        else controller.showStatus("目标目录不存在或不是文件夹：${direct.displayPath}")
                                    }
                                }
                        }
                    }
                },
            )
        }
    
        // 压缩（复刻 MT 0x7f0c0080「创建压缩文件」：文件名 / 格式 / 压缩级别 / 密码 / 同时加密文件名）
        if (compressFormatPicker) {
            val targets = compressTargets ?: focused.selectedItems
            val targetUris = targets.map { it.uri }
            MtCompressDialog(
                itemCount = targets.size,
                onDismiss = { compressFormatPicker = false; compressTargets = null },
                onConfirm = { toOther, fmt, fileName, level, pwd ->
                    compressFormatPicker = false
                    if (toOther) {
                        controller.compressToOther(focusSide, fmt, fileName, level, pwd, overrideSources = targetUris)
                    } else {
                        controller.compressHere(focusSide, fmt, fileName, level, pwd, overrideSources = targetUris)
                    }
                    compressTargets = null
                },
            )
        }
        // 压缩包口令（第 5 批 🔴1：加密包读侧接线 —— 进入 / 解压 / 完整性测试前的输入框）
        ui.archivePassword?.let { ask ->
            ArchivePasswordDialog(
                archiveName = ask.name,
                wrong = ask.wrong,
                onConfirm = { controller.submitArchivePassword(it) },
                onDismiss = { controller.submitArchivePassword(null) },
            )
        }
        // 压缩包内重命名（完整路径，可改父目录 = 移动）
        archiveRename?.let { item ->
            TextInputDialog(
                title = "重命名（压缩包内）",
                initial = item.name,
                label = "完整路径（可含目录）",
                hint = "MT 语义：重命名的是完整路径，改父目录即为移动",
                onConfirm = { newPath -> controller.renameInsideArchive(focusSide, item, newPath) },
                onDismiss = { archiveRename = null },
            )
        }
        // 「转为 APK」（.apks / .xapk / .apkm）：合并 + 重签，见 core:apk
        apkConvertFor?.let { target ->
            ApkConvertDialog(
                container = container,
                controller = controller,
                item = target,
                onDismiss = { apkConvertFor = null },
            )
        }
        // APK 信息卡片（v2.5.2）：单击 apk / 分包安装包弹出，不占路由栈
        ui.apkInfo?.let { target ->
            ApkInfoDialog(
                container = container,
                controller = controller,
                item = target,
                onDismiss = { controller.dismissApkInfo() },
                onConvertApk = { apkConvertFor = target },
                onChecksum = { algorithm ->
                    controller.checksum(target.uri, algorithm) { r -> message = algorithm to (r ?: "计算失败") }
                },
                onProperties = { controller.showProperties(target) },
            )
        }
        message?.let { (title, body) ->
            MessageDialog(title, body) { message = null }
        }
        // 打开方式（MT：内置打开方式列表 + 长按设为默认 + 管理）
        openWithFor?.let { item ->
            // 组合期不查库（旧实现直接在参数里调 controller.defaultOpenMode → 每次重组查一次 SQLite）
            val openWithDefaultMode by produceState<com.u707t.panelfm.ui.preview.PreviewMode?>(
                initialValue = null,
                item.uri,
            ) {
                value = controller.defaultOpenModeSuspend(item)
            }
            val kind = MimeTypes.kindOf(item.extension)
            OpenWithDialog(
                fileName = item.name,
                mimeType = item.mimeType,
                localFile = item.uri.scheme == "local",
                options = listOf(
                    OpenWithOption(PreviewMode.EDITOR, available = kind != MimeTypes.Kind.IMAGE && kind != MimeTypes.Kind.AUDIO && kind != MimeTypes.Kind.VIDEO),
                    OpenWithOption(PreviewMode.RENDER, available = com.u707t.panelfm.core.common.RenderFormats.isRenderable(item.extension)),
                    OpenWithOption(PreviewMode.SQLITE, available = com.u707t.panelfm.core.common.SqliteFormats.isSqlite(item.extension)),
                    OpenWithOption(PreviewMode.EPUB, available = item.extension.equals("epub", ignoreCase = true)),
                    OpenWithOption(PreviewMode.IMAGE, available = kind == MimeTypes.Kind.IMAGE),
                    OpenWithOption(PreviewMode.MEDIA, available = kind == MimeTypes.Kind.AUDIO || kind == MimeTypes.Kind.VIDEO),
                    OpenWithOption(
                        PreviewMode.ARCHIVE,
                        available = com.u707t.panelfm.core.vfs.archive.ArchiveVfs.ArchiveKind.ofFileName(item.name) != null,
                    ),
                    OpenWithOption(PreviewMode.FONT, available = kind == MimeTypes.Kind.FONT),
                    OpenWithOption(PreviewMode.PDF, available = kind == MimeTypes.Kind.PDF),
                    OpenWithOption(PreviewMode.APK_INFO, available = kind == MimeTypes.Kind.APK),
                    OpenWithOption(PreviewMode.OFFICE, available = kind == MimeTypes.Kind.DOCUMENT),
                    OpenWithOption(PreviewMode.SYSTEM, available = item.uri.scheme == "local"),
                ),
                defaultMode = openWithDefaultMode,
                onPick = { mode ->
                    openWithFor = null
                    if (mode == PreviewMode.SYSTEM) {
                        openWithSystem(container, context, item) { msg -> controller.showStatus(msg) }
                    } else {
                        controller.openWith(item, mode)
                    }
                },
                onPickSystem = { app ->
                    openWithFor = null
                    openWithSystemApp(container, context, item, app) { msg -> controller.showStatus(msg) }
                },
                onSetDefault = { mode ->
                    controller.setDefaultOpenMode(item, mode)
                },
                onManage = { openWithManage = true },
                onDismiss = { openWithFor = null },
            )
        }
        if (openWithManage) {
            // 组合期不查库：进入对话框时异步读一次，增删后再刷新
            var entries by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
            var reloadAt by remember { mutableStateOf(0) }
            LaunchedEffect(reloadAt) { entries = controller.openModesSuspend() }
            OpenWithManageDialog(
                entries = entries,
                onDelete = { ext -> controller.clearOpenMode(ext); reloadAt++ },
                onDismiss = { openWithManage = false },
            )
        }
        // 批量重命名（MT 表达式 + 查找替换；表达式/查找/替换三处都带 `recordKey` 历史）
        batchRenameFor?.let { items ->
            BatchRenameDialog(
                items = items,
                patternHistory = settings.inputHistory[PrefsStore.RecordKeys.RENAME_PATTERN].orEmpty(),
                findHistory = settings.inputHistory[PrefsStore.RecordKeys.RENAME_SEARCH].orEmpty(),
                replaceHistory = settings.inputHistory[PrefsStore.RecordKeys.RENAME_REPLACE].orEmpty(),
                onConfirm = { expression, find, replace, useRegex, plan ->
                    // 最后一道兜底：这一步在**点击回调**里跑，任何未捕获异常都会直接结束进程
                    // （界面协程 / 主线程没有应用级 handler）。失败也要变成一句可读的提示。
                    runCatching {
                        // 历史是「顺手记一下」，DataStore 写失败不能连累改名（与搜索历史的处置一致）。
                        scope.launch {
                            runCatching { container.prefs.addInputHistory(PrefsStore.RecordKeys.RENAME_PATTERN, expression) }
                            if (find.isNotBlank()) {
                                runCatching { container.prefs.addInputHistory(PrefsStore.RecordKeys.RENAME_SEARCH, find) }
                            }
                            if (replace.isNotBlank()) {
                                runCatching { container.prefs.addInputHistory(PrefsStore.RecordKeys.RENAME_REPLACE, replace) }
                            }
                        }
                        // 计划已由对话框算好（异步、非组合期）：这里不再重算第二遍。
                        // 真正落盘交给控制器：长操作（进度 / 取消 / 异常兜底）+ 两步法。
                        controller.renameBatch(focusSide, plan)
                    }.onFailure {
                        controller.showStatus("批量重命名失败：${it.message ?: it::class.simpleName}")
                    }
                },
                onDismiss = { batchRenameFor = null },
            )
        }
        renaming?.let { item ->
            TextInputDialog(
                title = "重命名",
                initial = item.name,
                initialSelectionEnd = renameSelectionEnd(item.name, item.isDirectory),
                confirmLabel = "重命名",
                onConfirm = { newName -> controller.rename(item.uri, newName, focusSide) },
                onDismiss = { renaming = null },
            )
        }
        deleting?.let { targets ->
            val first = targets.firstOrNull()
            // 压缩包内删除走的是「整包重写 + 原子替换」：旧包随即消失，没有回收站、
            // 也没有留痕。这里必须与列表删除共用同一个确认框，文案讲清楚不可还原。
            val inArchiveDelete = focused.uri.scheme == "archive"
            // Wave B · B2：本地删除进回收站，远端 / 网络位置直接删且不可恢复 ——
            // 旧文案两边共用，让用户以为远端也有回收站兜底。网络位置数量用于提示与按钮文案。
            val localCount = targets.count { it.uri.scheme == "local" }
            val remoteCount = targets.count { it.uri.scheme != "local" && it.uri.scheme != "archive" }
            var bigCount by remember(first?.uri) { mutableStateOf(-1) }
            LaunchedEffect(first?.uri) {
                bigCount = if (first != null && first.isDirectory && first.uri.scheme == "local") controller.countLocalEntries(first.uri) else -1
            }
            // 目标列表由调用方给定：顶栏动作条 = 当前选择集；长按菜单 = 「这一项」（或包含它时=选择集）
            val delCount = targets.size
            val delSources = targets.map { it.uri }
            var moveToTrash by remember(targets.map { it.uri }) { mutableStateOf(true) }
            AlertDialog(
                onDismissRequest = { deleting = null },
                title = { Text(if (inArchiveDelete) "从压缩包删除" else "删除") },
                text = {
                    Column {
                        Text(
                            if (delCount > 1) "确定删除已选中的 $delCount 项？"
                            else "确定删除「${first?.name ?: ""}」？" + if (first?.isDirectory == true) "（含目录内容）" else ""
                        )
                        if (inArchiveDelete) {
                            Text(
                                // Wave B · A4：明示「临时副本 + commit」的保护语义。
                                "压缩包内删除会重写整个压缩包（先在本地临时副本完成，失败或取消不会改动原包），" +
                                    "且不进回收站、无法还原。",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                        } else if (remoteCount > 0) {
                            Text(
                                if (localCount > 0) {
                                    "所选含 $localCount 个本地项和 $remoteCount 个网络项；网络项直接删除、无法还原。"
                                } else {
                                    "这是网络位置：删除不进回收站、无法还原。"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                            if (localCount > 0) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Checkbox(checked = moveToTrash, onCheckedChange = { moveToTrash = it })
                                    TextButton(onClick = { moveToTrash = !moveToTrash }) {
                                        Text("移动本地项到回收站")
                                    }
                                }
                            }
                        } else {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(checked = moveToTrash, onCheckedChange = { moveToTrash = it })
                                TextButton(onClick = { moveToTrash = !moveToTrash }) {
                                    Text("移动到回收站")
                                }
                            }
                        }
                        if (first?.isDirectory == true && first.uri.scheme == "local" && bigCount < 0) {
                            Text(
                                "正在统计目录内容；确认删除会按当前回收站选项处理。",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                        }
                        if (bigCount > 1000) {
                            Text(
                                // QA F9：默认「删除」走回收站，只有「极速删除」不进回收站 ——
                                // 旧文案与上一行的「可随时还原」同屏时像是自相矛盾，这里把两个按钮分开说清。
                                "该目录含 $bigCount+ 个文件：点「极速删除」可直接清理（不进回收站，秒级完成）；" +
                                    "点「删除」仍按上面说明处理。",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                        }
                    }
                },
                confirmButton = {
                    Row {
                        if (bigCount > 1000 && !inArchiveDelete) {
                            TextButton(onClick = {
                                controller.deleteSelected(focusSide, fastDelete = true, overrideSources = delSources)
                                deleting = null
                            }) { Text("极速删除") }
                        }
                        TextButton(onClick = {
                            if (inArchiveDelete) {
                                controller.deleteInsideArchive(focusSide, targets)
                            } else {
                                controller.deleteSelected(focusSide, moveToTrash = moveToTrash, overrideSources = delSources)
                            }
                            deleting = null
                        }) {
                            Text(
                                when {
                                    inArchiveDelete -> "删除（不可还原）"
                                    remoteCount > 0 -> "删除（远端不可还原）"
                                    else -> "删除"
                                }
                            )
                        }
                    }
                },
                dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } },
            )
        }
        if (creatingFolder) {
            TextInputDialog(
                title = "新建文件夹",
                label = "文件夹名称",
                confirmLabel = "创建",
                onConfirm = { name -> controller.createFolder(focusSide, name) },
                onDismiss = { creatingFolder = false },
            )
        }
        if (creatingFile) {
            TextInputDialog(
                title = "新建文件",
                label = "文件名",
                confirmLabel = "创建",
                onConfirm = { name -> controller.createFile(focusSide, name) },
                onDismiss = { creatingFile = false },
            )
        }
    
        // ---------------- 排序对话框（复刻 MT：单选项 + 仅应用于此文件夹 / 逆向排序 + 管理/取消/确定）
        if (showSortDialog) {
            MtSortDialog(
                paneLabel = if (focusSide == PaneSide.LEFT) "左窗口" else "右窗口",
                initial = controller.sortSpecFor(focusSide),
                folderRuleExists = controller.hasFolderSortRule(focused.uri),
                onManage = { showSortDialog = false; sortManage = true },
                onConfirm = { spec, folderOnly ->
                    showSortDialog = false
                    controller.applySort(focusSide, spec, folderOnly)
                },
                onDismiss = { showSortDialog = false },
            )
        }
        if (sortManage) {
            MtSortManageDialog(
                rules = controller.folderSortRules(),
                onClear = { controller.clearFolderSorts(); sortManage = false },
                onDismiss = { sortManage = false },
            )
        }
    
        // ---------------- 状态提示已上移到 AppRoot 的全局宿主（v2.0.19）：
        // 回收站 / 文本对比 / 编辑器 / 设置等页面里的 showStatus 也能看到，
        // 且浏览页移出组合时队列仍有人消费。这里不再渲染。
    
        // ---------------- 冲突 / 移动确认 / 属性
        ui.renameConflict?.let { conflict ->
            AlertDialog(
                onDismissRequest = { controller.dismissRenameConflict() },
                title = { Text("目标名称已存在") },
                text = { Text("「${conflict.target.name}」已存在，与源文件同名（都不是文件夹）。请选择处理方式：") },
                confirmButton = { TextButton(onClick = { controller.resolveRenameConflict("swap") }) { Text("交换") } },
                dismissButton = {
                    Row {
                        TextButton(onClick = { controller.resolveRenameConflict("delete") }) { Text("删除目标") }
                        TextButton(onClick = { controller.resolveRenameConflict("backup") }) { Text("备份(.bak)") }
                        TextButton(onClick = { controller.dismissRenameConflict() }) { Text("取消") }
                    }
                },
            )
        }
        ui.pendingMove?.let { pending ->
            MoveConfirmDialog(pending, onConfirm = { controller.confirmMove() }, onCancel = { controller.cancelMove() })
        }
        ui.conflict?.let { info ->
            ConflictDialog(
                info = info,
            ) { policy, applyAll -> controller.resolveConflict(info.token, policy, applyAll) }
        }
        ui.diff?.let { diff ->
            FolderDiffDialog(
                result = diff,
                onCopyOnlyLeft = { controller.copyDiffOnlyLeft() },
                onCopyNewer = { controller.copyDiffNewer() },
                onDismiss = { controller.dismissDiff() },
            )
        }
        ui.property?.let { item ->
            PropertiesDialog(container, item) {
                controller.dismissProperties()
            }
        }
        ui.propertyMulti?.let { items ->
            MultiPropertiesDialog(items) {
                controller.dismissProperties()
            }
        }
        ui.spaceWarning?.let { warn ->
            AlertDialog(
                onDismissRequest = { controller.dismissSpaceWarning() },
                title = { Text("目标空间不足") },
                text = {
                    Text(
                        "需要 ${Fmt.size(warn.needBytes)}，目标可用 ${Fmt.size(warn.freeBytes)}。\n" +
                            "继续可能在中途失败，并留下未完成的临时文件。",
                    )
                },
                confirmButton = {
                    TextButton(onClick = { controller.dismissSpaceWarning() }) { Text("取消") }
                },
                dismissButton = {
                    TextButton(onClick = { controller.confirmSpaceWarning() }) { Text("仍然继续") }
                },
            )
        }
    }
}
