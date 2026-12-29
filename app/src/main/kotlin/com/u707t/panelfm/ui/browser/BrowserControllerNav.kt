package com.u707t.panelfm.ui.browser

// ================================================================================================
// BrowserController 拆分（extension）：列表加载 / 导航 / 标签页 / 滚动位置记忆
// 组织方式：extension 函数（同 package 免 import）；共享状态在 BrowserController.kt（见其头部说明）。
// ================================================================================================

import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.data.PrefsStore
import com.u707t.panelfm.core.transfer.FileOperationPlanner
import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.ListOptions
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.VfsUris
import com.u707t.panelfm.core.vfs.archive.ArchiveVfs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ------------------------------------------------------------------ 列表加载

private fun BrowserController.isCurrentLoad(side: PaneSide, generation: Long, uri: VfsUri): Boolean =
    loadGeneration.getValue(side).get() == generation && pane(side).uri == uri

private fun BrowserController.updateLoad(
    side: PaneSide,
    generation: Long,
    uri: VfsUri,
    transform: (PaneState) -> PaneState,
) {
    updatePane(side) { current ->
        if (loadGeneration.getValue(side).get() == generation && current.uri == uri) transform(current)
        else current
    }
}

fun BrowserController.load(side: PaneSide) {
    loadJobs[side]?.cancel()
    // 每次导航（open / 返回 / 上级 / 切标签 / 刷新）都排一次「上次路径」保存
    schedulePersistPaths()
    val generation = loadGeneration.getValue(side).incrementAndGet()
    val pane = pane(side)
    val uri = pane.uri
    // MT「仅应用于此文件夹」：该路径有记忆排序 → 覆盖当前窗格排序
    // 生效排序 = 该目录的专属规则（若有）> 本窗格排序。
    // ⚠️ 不能把规则回写到 pane.sort：否则离开该目录后，规则会「泄漏」到所有无规则目录。
    val effSort = sortSpecFor(side)
    // MT 加载遮罩（0x7f0c0033 的 09020D/09020E）：连接 → 枚举 → 过滤 → 完成 分阶段上报百分比
    updateLoad(side, generation, uri) { it.copy(loading = true, loadProgress = 0.05f, error = null, errorNotice = null) }
    loadJobs[side] = container.scope.launch {
        try {
            val vfs = container.locator.find(uri) ?: throw VfsException.Unsupported("未连接：${uri.authority}（请先在主页添加/打开该存储）")
            vfs.connect()
            updateLoad(side, generation, uri) { it.copy(loadProgress = 0.3f) }
            val options = ListOptions(
                sort = effSort,
                showHidden = pane.showHidden,
                filter = null,      // 关键字过滤统一在客户端做（支持 /regex、!/regex、!text）
            )
            val listed = withContext(container.dispatchers.vfs) { vfs.list(uri, options) }
            updateLoad(side, generation, uri) { it.copy(loadProgress = 0.75f) }
            updateLoad(side, generation, uri) { it.copy(loadProgress = 0.9f) }
            val space = runCatching { withContext(container.dispatchers.vfs) { vfs.space(uri) } }.getOrNull()
            currentCoroutineContext().ensureActive()
            updateLoad(side, generation, uri) { it.withLoadedListing(listed, space) }
            if (isCurrentLoad(side, generation, uri)) {
                runCatching { container.bookmarkDao.recordVisit(uri, pane.tab.connectionId) }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 用户点了遮罩上的「取消」：不是错误，保持当前列表
            throw e
        } catch (e: Exception) {
            Logx.w("Browser", "list failed ${uri}: ${e.message}", e)
            val message = (e as? VfsException)?.userMessage ?: (e.message ?: "加载失败")
            val failedKey = VfsUris.stripped(uri).toString()
            // 连接身份也要比：`VfsUris.stripped` 会去掉 `?c=`，同主机两个账号的路径串完全相同
            val failedConnId = pane.tab.connectionId
            updateLoad(side, generation, uri) {
                // 🟡2：区分「同一目录的刷新失败」与「换了目录的加载失败」。
                // 前者旧实现也清空 —— 一次网络抖动就把用户正在看的目录清成「空文件夹」，
                // 选择集一起没（顶栏「已选 N」归零、批量动作全成空操作）。
                // 第 1 项：连接号取**列表实际所属**的那个（`loadedConnectionId`），不能用当前 tab ——
                // 换连接时 tab 已经是新连接号，两侧都读它等于没比，A 账号的列表会留在 B 账号里。
                if (keepsListingOnLoadFailure(it.loadedUri, failedKey, it.loadedConnectionId, failedConnId)) {
                    it.copy(
                        loading = false,
                        loadProgress = null,
                        // 非破坏性提示：列表仍是上一次成功的内容，顶部给一条可「重试」的条
                        errorNotice = message,
                        error = null,
                    )
                } else {
                    it.copy(
                        loading = false,
                        loadProgress = null,
                        error = message,
                        errorNotice = null,
                        items = emptyList(),
                        unfilteredItems = emptyList(),
                        loadedUri = null,
                        loadedConnectionId = null,
                        selectionAnchor = null,
                        tapAnchor = null,
                        // 目录都没加载成功，定位请求不可能落成；留着会在下次加载时误选同名项
                        revealUri = null,
                        // 高亮同理：列表已经空了，留着就是一条指向空气的提示
                        locatedUri = null,
                        // 列表已经空了：选择集留着就是「已选 N 但一个都点不到」的假状态
                        selection = emptySet(),
                    ).withSelectionPruned(emptyList())
                }
            }
        }
    }
}

/** 关掉「同一目录刷新失败」那条非破坏性提示（用户点了「关闭」） */
fun BrowserController.clearErrorNotice(side: PaneSide) =
    updatePane(side) { if (it.errorNotice == null) it else it.copy(errorNotice = null) }

/** 收掉还没落成的定位请求（早退路径用：否则就是个「幽灵定位」，见 [PaneState.revealUri]） */
internal fun BrowserController.clearPendingReveal(side: PaneSide) =
    updatePane(side) { if (it.revealUri == null) it else it.copy(revealUri = null) }

/** 取消当前加载（MT 加载遮罩的「取消」，0x7f0c0033 09020F/090210） */
fun BrowserController.cancelLoad(side: PaneSide) {
    loadGeneration.getValue(side).incrementAndGet()
    val job = loadJobs.remove(side) ?: return
    job.cancel()
    // 第 1 项：取消只撤遮罩的话，换了地址之后旧目录的条目会重新变成可点、可删除的状态
    // （删除按条目自身 URI 执行，远端不可还原）。所以这里按「列表内容是否属于当前路径」决定：
    //  - 属于（同目录刷新被取消）→ 保留内容，与旧行为一致；
    //  - 不属于（已换地址）→ 清空两份列表，并给一条带「重试」的提示，而不是一屏「空文件夹」。
    //
    // 复核第 1 项：先把当前窗格读出来判断，再用**具体值**写入 —— 不在 updatePane 的转换闭包里
    // 写外部 var：update 是 CAS 重试循环，闭包可能被重复执行（重试时还会拿到过期值），
    // 那里的副作用不可靠，提示条会随机出现 / 不出现。
    val current = pane(side)
    val currentKey = VfsUris.stripped(current.uri).toString()
    // 复核第 4 项：只有「确实加载过旧列表、且与当前路径不符」才算 stale（需要清空 + 提示）；
    // 首次进入某目录就取消（`loadedUri == null`，换址时 openStamped 已清空内容）只撤遮罩，
    // 不再被判成 stale 而弹「还没读到内容」的错误提示（此前这里只是一句状态提示）。
    //
    // 另：连接身份与 [keepsListingOnLoadFailure] 同口径 —— 切标签后同一路径可能属于另一个账号
    // （`VfsUris.stripped` 去掉了 `?c=`），只比路径会把 A 账号的列表留在 B 账号的标签下；
    // 一侧未知（null）时按「同一目录」处理，不误伤正常刷新。
    val stale = current.loadedUri != null && (
        current.loadedUri != currentKey ||
            (current.loadedConnectionId != null && current.tab.connectionId != null &&
                current.loadedConnectionId != current.tab.connectionId)
        )
    updatePane(side) { pane ->
        if (stale) {
            pane.withListingCleared()
                .copy(loading = false, loadProgress = null, error = null, errorNotice = "已取消加载：当前目录还没有读到内容")
        } else {
            pane.copy(loading = false, loadProgress = null)
        }
    }
    // Wave B · B3：旧文案只有「已取消加载」，用户会以为目录打不开 / 数据丢了。
    when {
        stale -> showStatus("已取消加载：当前目录尚未读取，可点提示条上的「重试」")
        // 首次进入即取消：没有「上一个目录的内容」可保持，只说明取消生效
        current.loadedUri == null -> showStatus("已取消加载")
        else -> showStatus("已取消加载：列表保持上一个目录的内容，可下拉 / 刷新重试")
    }
}

/**
 * 刷新当前目录；若另一窗格也停在**同一目录**，一起刷新。
 *
 * 删除 / 重命名 / 新建 / 压缩等直接操作以前只 `load(side)`：两侧同步到同一目录时，
 * 另一侧会一直保留已被删掉的条目，直到用户手动刷新或切目录。这里统一把同目录的另一侧
 * 带上；两侧目录不同则仍然只刷新发起侧，避免慢远端上多一次无意义的目录往返。
 *
 * **保持滚动位置**（与「列表别跳回顶部重新加载」一致）：刷新只换内容，
 * 位置由 PaneView 的恢复逻辑按记忆位置还原；若目录变短了会自动夹到有效范围。
 */
fun BrowserController.refresh(side: PaneSide) {
    load(side)
    val other = side.other
    val mine = pane(side).uri
    val sibling = pane(other).uri
    if (samePaneDirectory(
            mine.scheme, mine.authority, mine.path, VfsUris.connectionId(mine),
            sibling.scheme, sibling.authority, sibling.path, VfsUris.connectionId(sibling),
        )
    ) {
        load(other)
    }
}

fun BrowserController.refreshAll() {
    load(PaneSide.LEFT)
    load(PaneSide.RIGHT)
}
// ------------------------------------------------------------------ 导航

fun BrowserController.open(side: PaneSide, uri: VfsUri, connectionId: Long? = null, label: String? = null, pushHistory: Boolean = true) {
    val pane = pane(side)
    val tab = pane.tab
    // 连接号必须落在 URI 上（`?c=`），否则同主机多账号会被 VfsUri.sameMount 判成同一挂载点：
    // `FileOperationPlanner.isInside` 会误报「目标在源内部」直接拒绝操作，
    // `isSameOrDescendant` 会让 KEEP_BOTH / SKIP 的子树映射判错。
    // 旧实现只在「从主页/抽屉打开连接」时手工拼 c=，书签、最近路径、同步、返回上级都漏了；
    // 这里统一补上，让所有入口一致（已经是同一个连接的 URI 则原样保留）。
    //
    // 连接号选择见 [pickConnectionId]：跨协议 / 跨主机 / URI 自带 c= 都不能沿用当前 tab 的连接号。
    val identities = uri.connectionIdentityCount()
    if (uri.scheme != "local" && uri.scheme != "archive" &&
        (identities > 1 || (identities == 1 && VfsUris.connectionId(uri) == null))
    ) {
        // 🔵5：早退必须把「定位请求」一起收掉 —— [revealIn] 是**先写 revealUri 再 open**，
        // 请求留在状态里，之后任何一次刷新命中同名目标就会莫名高亮滚动，并（见
        // [PaneState.applyPendingReveal]）顺手清空用户当前的选择集。
        clearPendingReveal(side)
        showStatus("路径包含无效的连接标识")
        return
    }
    val effectiveConnId = pickConnectionId(uri, tab, connectionId) { container.connectionForUri(it)?.id }
    val config = container.connectionOf(effectiveConnId)?.takeIf { it.scheme == uri.scheme }
    val stamped = when {
        config != null -> storedPathWithConnection(uri, config)
        effectiveConnId != null -> VfsUris.withConnection(uri, effectiveConnId)
        else -> uri
    }
    if (tab.uri == stamped) {
        load(side)
        return
    }
    return openStamped(side, stamped, effectiveConnId, label, pushHistory)
}

private fun BrowserController.openStamped(
    side: PaneSide,
    uri: VfsUri,
    connectionId: Long?,
    label: String?,
    pushHistory: Boolean,
) {
    val pane = pane(side)
    val tab = pane.tab
    // 离开当前目录前先把滚动位置存下来（返回时才能停在原地）
    flushScroll(side)
    val newBack = if (pushHistory) (tab.back + tab.uri).takeLast(BrowserController.HISTORY_LIMIT) else tab.back
    val newTab = tab.copy(
        uri = uri,
        connectionId = connectionId,
        label = label ?: tab.label,
        back = newBack,
        forward = if (pushHistory) emptyList() else tab.forward,
    )
    // 换目录 = 新的一屏：过滤条件必须一起清掉。旧实现只清选择 ——「在本地过滤 jpg →
    // 切到 FTP」时新目录被旧条件静默裁剪，用户看到的是「这个存储是空的」。
    val hadFilter = pane.filtered
    updatePane(side) {
        it.copy(tabs = it.tabs.toMutableList().also { list -> list[it.activeTab] = newTab }, hasNavigated = true)
            .clearedFilter()
            .withSelectionCleared()
            .withLocatedCleared()
            // 第 1 项：换址立刻清空两份列表与「内容归属」。留着旧目录的条目，只要遮罩被取消
            // （或「同路径换连接」的失败被误判成刷新失败），它们就会在新路径下重新可点 ——
            // 而删除 / 移动按条目自身 URI 执行，操作的是换址前那个连接里的文件。
            .withListingCleared()
    }
    if (hadFilter) showStatus("已清除过滤")
    load(side)
    // 导航后标签内容变了 → 落一次库（低频：每次换目录一次，不是每帧）
    persistTabs(side)
}

/**
 * 「跳转到路径」：解析输入框（绝对 / 相对 / `~` / 系统路径 / 协议 URI / `a.zip!/目录`）后打开。
 *
 * 解析规则集中在 [PathInput]（纯函数，单测覆盖）；这里只负责：
 *  1. 记一条路径历史（记解析后的完整路径，换个目录再用历史不会跑偏）；
 *  2. 目标是目录 → 直接进入；是文件 → 打开所在目录并高亮（见 [openResolvingFile]）；
 *  3. 压缩包目标先确保挂载（复用「打开压缩包」的长操作通道），再进入指定内层目录。
 */
fun BrowserController.jumpToPath(side: PaneSide, input: String) {
    val volumes = com.u707t.panelfm.core.vfs.local.LocalVolumes.volumes(container.app)
    when (val parsed = PathInput.resolve(input, pane(side).uri, volumes)) {
        is PathInput.Result.Bad -> showStatus(parsed.message)
        is PathInput.Result.Ok -> {
            val history = pathTextOf(parsed.uri, volumes)
            container.scope.launch {
                runCatching { container.prefs.addInputHistory(PrefsStore.RecordKeys.PATH, history) }
            }
            val host = parsed.archiveHost
            if (host != null) {
                openArchiveAt(side, host, ArchiveVfs.parseInner(parsed.uri.path))
            } else {
                // 跨协议跳转（例如在 SFTP 里输入 dav://…）要把标签页名换成目标连接名，
                // 否则标签还挂着上一个存储的名字；同协议跳转保持原标签（label = null）。
                val currentTab = pane(side).tab
                val crossScheme = parsed.uri.scheme != currentTab.uri.scheme
                val label = parsed.label
                    ?: if (crossScheme) container.connectionForUri(parsed.uri)?.name else null
                openResolvingFile(side, parsed.uri, label, currentTab)
            }
        }
    }
}

/**
 * 跳转目标可能是目录，也可能是文件：
 *  - 目录 → 直接打开；
 *  - 文件 → 打开所在目录并**高亮它**（MT / NP 的「定位到文件」行为；高亮不进多选）。
 *
 * 只在显式路径跳转上做一次 `stat`（远端 = 一次往返），换来「把文件路径粘进来也能落到正确位置」。
 * `stat` 失败（不存在 / 无权限 / 会话未连）时仍按目录打开，让 `load` 给出原本的错误文案。
 */
private fun BrowserController.openResolvingFile(
    side: PaneSide,
    target: VfsUri,
    label: String?,
    tabAtRequest: PaneTab,
) {
    container.scope.launch {
        val meta = statOrNull(target)
        // stat 期间用户切走了：不要把人家拽回来
        if (pane(side).tab.uri != tabAtRequest.uri) return@launch
        val parent = target.parent
        if (meta != null && !meta.isDirectory && parent != null) {
            revealIn(side, parent, target, connectionId = null, label = label ?: tabAtRequest.label)
            showStatus("已定位到 ${target.name}")
        } else {
            open(side, target, connectionId = null, label = label)
        }
    }
}

/**
 * 显式跳转用的 `stat`：会话不可用 / 不存在 / 协议不支持都返回 null（交给后续 open 报原本的错误）。
 *
 * 用 `AppContainer.resolveSession` 而不是 `locator.find`：网络存储空闲回收后，
 * 从路径栏跳过去仍能自动重连一次（与「打开书签」同口径），而不是直接报「未连接」。
 *
 * ⚠️ `runCatching` 会把 [CancellationException] 一起吞掉 —— 取消后还继续导航。
 * 这里只兜普通异常，取消原样上抛。
 */
internal suspend fun BrowserController.statOrNull(uri: VfsUri): FileMetadata? = try {
    val vfs = container.resolveSession(uri) ?: return null
    // resolveSession 内部的 runCatching 会吞掉取消；这里补一次检查，避免取消后继续导航
    currentCoroutineContext().ensureActive()
    vfs.connect()
    withContext(container.dispatchers.vfs) { vfs.stat(uri) }
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    null
}

/**
 * 点击列表项（对齐 MT 的「打开方式」逻辑）：
 *  - 目录 → 进入
 *  - 该扩展名设置了默认打开方式 → 直接用它
 *  - 压缩包（未设置默认）→ 进入压缩包内部浏览
 *  - 其它 → 预览（自动识别）
 *
 * 注意：查「默认打开方式」要读数据库。这是**每次点击**都会走的路径，
 * 绝不能在主线程做（旧实现在点击回调里同步查 SQLite → 列表点起来发涩）。
 */
fun BrowserController.openItem(side: PaneSide, item: FileMetadata) {
    if (item.isDirectory) {
        open(side, item.uri)
        return
    }
    container.scope.launch {
        val pref = runCatching { container.previewPrefDao.get(item.extension) }.getOrNull()
        val mode = com.u707t.panelfm.ui.preview.PreviewMode.ofHandler(pref)
        when {
            mode == com.u707t.panelfm.ui.preview.PreviewMode.ARCHIVE -> openArchiveInPane(side, item)
            mode != null -> openWith(item, mode)
            // APK 家族（apk / apks / xapk / apkm）：弹 MT 那张信息卡片，**不直接进包内浏览**
            // （旧行为是 .apk 进预览页、.apks 直接挂载成压缩包 —— 想看包内文件用卡片里的「查看」）
            TypeActions.isApkFamily(item.name) -> showApkInfo(item)
            else -> {
                val isArchive = com.u707t.panelfm.core.vfs.archive.ArchiveVfs.ArchiveKind
                    .ofFileName(item.name) != null
                when {
                    isArchive -> openArchiveInPane(side, item)
                    // 未识别类型：弹二级菜单（文本方式打开 / 打开方式），不直接进编辑器
                    TypeActions.preferMenuOnOpen(item.extension) -> {
                        focus(side)
                        _openMenuRequest.value = item
                    }
                    else -> _previewRequest.value = com.u707t.panelfm.ui.preview.PreviewRequest(
                        item.uri, com.u707t.panelfm.ui.preview.PreviewMode.AUTO,
                    )
                }
            }
        }
    }
}

/** 用指定方式打开（打开方式对话框 / 默认值都走这里） */
fun BrowserController.openWith(item: FileMetadata, mode: com.u707t.panelfm.ui.preview.PreviewMode) {
    when (mode) {
        com.u707t.panelfm.ui.preview.PreviewMode.ARCHIVE -> openArchiveInPane(_state.value.focused, item)
        else -> _previewRequest.value = com.u707t.panelfm.ui.preview.PreviewRequest(item.uri, mode)
    }
}

fun BrowserController.setDefaultOpenMode(item: FileMetadata, mode: com.u707t.panelfm.ui.preview.PreviewMode) {
    if (item.extension.isBlank()) {
        showStatus("没有后缀的文件不能设置默认打开方式")
        return
    }
    container.scope.launch {
        container.previewPrefDao.set(item.extension, mode.handlerId)
        showStatus(".${item.extension} 的默认打开方式已设为「${mode.label}」")
    }
}

fun BrowserController.clearOpenMode(ext: String) {
    container.scope.launch {
        container.previewPrefDao.clear(ext)
        showStatus("已删除 .$ext 的默认打开方式")
    }
}

/** 默认打开方式清单（明确跑在 IO 上：供 Compose 用，避免组合期查库卡帧）。 */
suspend fun BrowserController.openModesSuspend(): List<Pair<String, String>> = withContext(container.dispatchers.io) {
    runCatching { container.previewPrefDao.all() }.getOrDefault(emptyList())
}

suspend fun BrowserController.defaultOpenModeSuspend(item: FileMetadata): com.u707t.panelfm.ui.preview.PreviewMode? =
    withContext(container.dispatchers.io) {
        com.u707t.panelfm.ui.preview.PreviewMode.ofHandler(
            runCatching { container.previewPrefDao.get(item.extension) }.getOrNull(),
        )
    }

/** 文件对比（对齐 MT：两个文件才能在长按菜单里对比） */
fun BrowserController.startFileDiff(side: PaneSide) {
    val st = _state.value
    val mine = st.pane(side).selectedItems
    val other = st.pane(side.other).selectedItems
    // 去重：两窗格同步到同一目录时「左右各选中同一个文件」也会凑出 2 个候选，
    // 结果打开的是「自己和自己对比」——用户只会以为对比功能坏了。
    val candidates = (mine + other).distinctBy { it.uri.toString() }
    if (candidates.size != 2) {
        showStatus("请分别在两个窗格各选中 1 个文件（或同一窗格选中恰好 2 个不同文件）")
        return
    }
    _diffRequest.value = candidates[0].uri to candidates[1].uri
}

fun BrowserController.back(side: PaneSide) = stepHistory(side, backwards = true)

fun BrowserController.forward(side: PaneSide) = stepHistory(side, backwards = false)

private fun BrowserController.stepHistory(side: PaneSide, backwards: Boolean) {
    val tab = pane(side).tab
    val target = (if (backwards) tab.back else tab.forward).lastOrNull() ?: return
    flushScroll(side)
    val restored = tab.atHistoricalLocation(target, container::connectionForUri)
    val newTab = if (backwards) {
        restored.copy(back = tab.back.dropLast(1), forward = (tab.forward + tab.uri).takeLast(BrowserController.HISTORY_LIMIT))
    } else {
        restored.copy(forward = tab.forward.dropLast(1), back = (tab.back + tab.uri).takeLast(BrowserController.HISTORY_LIMIT))
    }
    updatePane(side) {
        it.copy(tabs = it.tabs.toMutableList().also { list -> list[it.activeTab] = newTab }, hasNavigated = true)
            .clearedFilter().withSelectionCleared()
    }
    load(side)
}

internal fun archiveUpLeavesToHost(innerPath: String): Boolean = innerPath.isEmpty()

fun BrowserController.up(side: PaneSide) {
    val uri = pane(side).uri
    flushScroll(side)
    // 压缩包内部：回到压缩包所在目录
    if (uri.scheme == "archive") {
        val inner = com.u707t.panelfm.core.vfs.archive.ArchiveVfs.parseInner(uri.path)
        if (archiveUpLeavesToHost(inner)) {
            val encoded = com.u707t.panelfm.core.vfs.archive.ArchiveVfs.parseEncodedHost(uri.path)
            val host = encoded?.let { runCatching { VfsUri.parse(VfsUri.decodeHost(it)) }.getOrNull() }
            val parent = host?.parent
            if (parent != null) {
                // 退出压缩包后标签页要恢复成宿主存储名；本地宿主没有 ConnectionConfig，
                // 旧实现传 null 导致标签一直停在「a.zip · ZIP」，看起来还像在压缩包里。
                open(side, parent, label = locationLabel(parent))
                return
            }
        }
    }
    val parent = uri.parent ?: return
    open(side, parent)
}

// ------------------------------------------------------------------ 标签页

fun BrowserController.newTab(side: PaneSide) {
    val pane = pane(side)
    val tab = pane.tab
    val tabs = pane.tabs + PaneTab(uri = tab.uri, connectionId = tab.connectionId, label = tab.label)
    updatePane(side) { it.copy(tabs = tabs, activeTab = tabs.lastIndex).withSelectionCleared().withLocatedCleared() }
    persistTabs(side)
}

fun BrowserController.switchTab(side: PaneSide, index: Int, expectedTabs: List<PaneTab>? = null) {
    val pane = pane(side)
    if (expectedTabs != null && pane.tabs !== expectedTabs) return
    if (index !in pane.tabs.indices || index == pane.activeTab) return
    // 每个标签是独立的一屏：过滤条件不带过去（否则 A 标签的过滤会把 B 标签的目录裁掉）
    val hadFilter = pane.filtered
    updatePane(side) {
        if (it.tabs !== pane.tabs) return@updatePane it
        it.copy(activeTab = index, hasNavigated = it.hasNavigated || it.tabs.getOrNull(index)?.uri != it.uri)
            .clearedFilter().withSelectionCleared().withLocatedCleared()
    }
    if (hadFilter) showStatus("已清除过滤")
    load(side)
    persistTabs(side)
}

fun BrowserController.closeTab(side: PaneSide, index: Int, expectedTabs: List<PaneTab>? = null) {
    val pane = pane(side)
    val tabs = tabsAfterClose(pane.tabs, index, expectedTabs ?: pane.tabs)
    if (tabs === pane.tabs) return
    val newActive = closeTabNewActive(pane.activeTab, index, tabs.size)
    // 与 switchTab 同口径：落到另一个标签 = 另一屏，过滤条件不带过去
    val hadFilter = pane.filtered
    updatePane(side) {
        if (it.tabs !== pane.tabs) return@updatePane it
        it.copy(tabs = tabs, activeTab = newActive, hasNavigated = it.hasNavigated || tabs[newActive].uri != it.uri)
            .clearedFilter().withSelectionCleared().withLocatedCleared()
    }
    if (hadFilter) showStatus("已清除过滤")
    load(side)
    persistTabs(side)
}

/** 跳到该项所在目录并高亮它（MT：搜索结果点击 = 定位到文件；只提示、不进多选） */
fun BrowserController.reveal(side: PaneSide, uri: VfsUri) {
    val parent = uri.parent ?: return
    val tab = pane(side).tab
    revealIn(side, parent, uri, tab.connectionId, tab.label)
}

/**
 * 打开 [parent] 并在列表加载完成后**高亮** / 滚动到 [target]（不写选择集，见 [PaneState.locatedUri]）。
 *
 * 顺序不能反：`open()` 里的 `load()` 是异步的，旧实现先 open 再写 `selection/scrollToUri`，
 * PaneView 会拿着**旧目录的列表**去找目标 —— 找不到就把请求消费掉，新列表回来时已经没人要求定位了。
 * 现在先把目标写进 `revealUri`，[load] 成功后才落成高亮与滚动请求（见 [PaneState.applyPendingReveal]）。
 */
internal fun BrowserController.revealIn(
    side: PaneSide,
    parent: VfsUri,
    target: VfsUri,
    connectionId: Long?,
    label: String?,
) {
    updatePane(side) { it.copy(revealUri = target.toString()) }
    open(side, parent, connectionId, label)
}

/** PaneView 消费完滚动请求后清空（避免重复滚动） */
fun BrowserController.consumeScrollTo(side: PaneSide) = updatePane(side) { if (it.scrollToUri == null) it else it.copy(scrollToUri = null) }

/**
 * 清掉「定位到文件」的临时高亮（PaneView 定时器 / 用户点了任一行都会调）。
 *
 * [uri] 非空时**只在还是同一个目标时**才清：定时器与用户操作可能几乎同时到达，
 * 晚到的那一次不能把刚亮起来的新目标抹掉（例如定位 A 后立刻又从预览定位 B）。
 */
fun BrowserController.clearLocated(side: PaneSide, uri: String? = null) = updatePane(side) { pane ->
    when {
        pane.locatedUri == null -> pane
        uri != null && pane.locatedUri != uri -> pane
        else -> pane.copy(locatedUri = null)
    }
}

/** PaneView 进入组合时注册（DisposableEffect 里注销） */
fun BrowserController.registerScrollSaver(side: PaneSide, saver: () -> Unit) {
    scrollSavers[side] = saver
}

fun BrowserController.unregisterScrollSaver(side: PaneSide) {
    scrollSavers.remove(side)
}

/** 切目录前把所有窗格的滚动位置落盘（导航方法统一调用） */
private fun BrowserController.flushScroll(side: PaneSide) {
    runCatching { scrollSavers[side]?.invoke() }
}

/** 滚动位置的 key：用「去连接参数的 uri 字符串」，避免 query 抖动、并隔离不同连接 */
private fun BrowserController.scrollKey(uri: VfsUri): String = VfsUris.stripped(uri).toString()

/**
 * 界面在列表滚动 / 离开目录时调用，记下该目录的滚动位置。
 *
 * @param listIndex 含 `..` 行的列表下标（调用方用 [ScrollMemory.toListIndex] 换算）
 */
@Synchronized
fun BrowserController.rememberScroll(side: PaneSide, uri: VfsUri, listIndex: Int, offset: Int) {
    scrollMemory[side]?.remember(scrollKey(uri), listIndex, offset)
}

/** 取某个目录上次的滚动位置；没有则 null（= 停在顶部） */
@Synchronized
fun BrowserController.recallScroll(side: PaneSide, uri: VfsUri): com.u707t.panelfm.core.common.ScrollMemory.Entry? =
    scrollMemory[side]?.recall(scrollKey(uri))

@Synchronized
fun BrowserController.swapPanes() {
    // v2.7.6（审计 🟡9）：加载中交换必须先把两侧加载收干净。
    // 旧实现直接交换两个 PaneState：左窗格的 loading=true 搬到右窗格，而左窗格原加载
    // 协程收尾时 updateLoad(LEFT, …) 因 pane(LEFT).uri 已变而被丢弃 —— 右窗格的 loading
    // 没人清，遮罩 + 转圈永久留在那里，那次加载结果也丢了。
    // 这里取消两侧作业、推进 generation（旧协程的结果一律作废）、清掉加载态，再交换。
    // 被取消的加载不会再有结果：交换后对其内容已换到对面的那一侧重新 load()，
    // 避免用户看到「交换瞬间的旧列表」还以为目录是空的（审计 🟡9 残留的一半）。
    val leftWasLoading = pane(PaneSide.LEFT).loading
    val rightWasLoading = pane(PaneSide.RIGHT).loading
    loadJobs[PaneSide.LEFT]?.cancel()
    loadJobs[PaneSide.RIGHT]?.cancel()
    loadJobs.clear()
    loadGeneration.getValue(PaneSide.LEFT).incrementAndGet()
    loadGeneration.getValue(PaneSide.RIGHT).incrementAndGet()
    updatePane(PaneSide.LEFT) { it.copy(loading = false, loadProgress = 0f) }
    updatePane(PaneSide.RIGHT) { it.copy(loading = false, loadProgress = 0f) }
    // 先落盘两侧位置，再把记忆跟着内容一起换边（否则交换后位置记忆留在原侧 = 丢失）
    flushScroll(PaneSide.LEFT)
    flushScroll(PaneSide.RIGHT)
    scrollMemory = mapOf(
        PaneSide.LEFT to scrollMemory.getValue(PaneSide.RIGHT),
        PaneSide.RIGHT to scrollMemory.getValue(PaneSide.LEFT),
    )
    update {
        val moved = it.left.uri != it.right.uri
        it.copy(
            left = it.right.copy(hasNavigated = it.left.hasNavigated || moved),
            right = it.left.copy(hasNavigated = it.right.hasNavigated || moved),
        )
    }
    schedulePersistPaths()
    // 交换前正在加载的那一侧，其目录内容现在在对面：重新加载一次拿正确列表。
    // 两侧都没在加载时不额外发请求（普通交换只换显示位置，内容本来就是对的）。
    if (leftWasLoading) load(PaneSide.RIGHT)
    if (rightWasLoading) load(PaneSide.LEFT)
}

/** 同步按钮：把非激活窗格跳到激活窗格相同路径（压缩包内部则定位到压缩包所在目录） */
fun BrowserController.syncPath() {
    // Wave B · B3：加载中同步会让两侧的列举互相覆盖 / 结果被丢弃，先给出明确反馈。
    // （交换窗口没有这道拦截：v2.7.6 的 swapPanes 已经会取消两侧作业并重载，行为是安全的。）
    if (pane(PaneSide.LEFT).loading || pane(PaneSide.RIGHT).loading) {
        showStatus("正在加载目录：请等加载完成（或点遮罩取消）后再同步")
        return
    }
    val st = _state.value
    val from = st.focusedPane
    val toSide = st.focused.other
    val archiveHost = parseArchiveHost(from.uri)
    val target = when {
        archiveHost != null -> archiveHost.parent ?: archiveHost
        from.uri.isRoot -> from.uri
        else -> from.uri
    }
    val connId = if (target.scheme == "local") null else from.tab.connectionId
    if (target.scheme == "local") {
        open(toSide, target, null, locationLabel(target))
        showStatus("已同步路径 → ${target.displayPath}")
        return
    }
    // 🔵5：不能用 `locator.find` 判可达 —— 它**不会重连**，网络存储会话被空闲回收后
    // 这里会误报「对侧没有相同协议的存储」（实际只是还没连上）。改走 resolveSession
    // （与路径栏跳转 / 书签同口径：必要时自动重连一次）；仍不可用就让 open/load 报真实错误。
    container.scope.launch {
        if (container.resolveSession(target) == null) {
            showStatus("对侧没有相同协议的存储，无法同步到 ${target.displayPath}")
            return@launch
        }
        open(toSide, target, connId, locationLabel(target))
        showStatus("已同步路径 → ${target.displayPath}")
    }
}

/** 本地取卷名（内部存储 / 外置卡 / 根目录…），网络取连接名；用于跨存储导航后恢复标签页标题。 */
private fun BrowserController.locationLabel(uri: VfsUri): String = if (uri.scheme == "local") {
    val volumes = com.u707t.panelfm.core.vfs.local.LocalVolumes.volumes(container.app)
    PathInput.localLabel(uri.authority, volumes) ?: "本地存储"
} else {
    container.connectionForUri(uri)?.name ?: uri.authority
}

private fun BrowserController.parseArchiveHost(uri: VfsUri): VfsUri? {
    if (uri.scheme != "archive") return null
    val raw = uri.path.trimStart('/').substringBefore("!/")
    if (raw.isEmpty()) return null
    return runCatching { VfsUri.parse(VfsUri.decodeHost(raw)) }.getOrNull()
}
