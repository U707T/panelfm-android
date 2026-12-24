package com.u707t.panelfm.ui.browser

// ================================================================================================
// BrowserController 拆分（extension）：选择 / 多选 / 搜索与过滤 / 书签 / 排序
// 组织方式：extension 函数（同 package 免 import）；共享状态在 BrowserController.kt（见其头部说明）。
// ================================================================================================

import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.common.MtSelection
import com.u707t.panelfm.core.model.ConflictDecision
import com.u707t.panelfm.core.model.ConflictPolicy
import com.u707t.panelfm.core.model.ConnectionConfig
import com.u707t.panelfm.core.model.ConnectionType
import com.u707t.panelfm.core.model.SortBy
import com.u707t.panelfm.core.model.SortSpec
import com.u707t.panelfm.core.model.TransferOp
import com.u707t.panelfm.core.transfer.FileOperationPlanner
import com.u707t.panelfm.core.transfer.TaskState
import com.u707t.panelfm.core.transfer.TransferRequest
import com.u707t.panelfm.core.transfer.TransferTask
import com.u707t.panelfm.core.transfer.TransferTaskSnapshot
import com.u707t.panelfm.core.transfer.forBrowserBar
import com.u707t.panelfm.core.transfer.isActive
import com.u707t.panelfm.core.transfer.isFinished
import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.ListOptions
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.VfsUris
import com.u707t.panelfm.core.vfs.VirtualFileSystem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

// ------------------------------------------------------------------ 选择 / 多选
//
// 语义全部收敛在 core.common.MtSelection（纯逻辑 + 单测），这里只负责「把当前列表的 key
// 喂进去 / 把结果写回状态」。四类入口：
//   1. 滑动  swipeSelect（MT 0x7f1106f3「左右滑动文件可直接选择」/ 0x7f11062f「滑动选择两个文件连选」）
//   2. 长按  **不动选择**（只弹该项二级菜单，见 PaneView.handleRowLongPress）
//   3. 点击  tapSelect / toggleSelection（MT 0x7f110630；点击会清掉滑动锚点）
//   4. 底栏  全选 / 反选 / 类选（MT 0x7f11062b/632/633）

/** 当前列表的全部 key（键的闭区间运算都基于它） */
private fun BrowserController.keysOf(pane: PaneState): List<String> = pane.items.map { it.uri.toString() }

/** 多选态单击 = 切换单项；同时清掉滑动锚点（点击是「加/减选」，不该让它变成之后的连选端点） */
fun BrowserController.toggleSelection(side: PaneSide, uri: VfsUri) {
    updatePane(side) { pane ->
        pane.copy(
            selection = MtSelection.toggle(pane.selection, uri.toString()),
            selectionAnchor = null,
        )
    }
}

fun BrowserController.selectAll(side: PaneSide) = updatePane(side) { pane ->
    pane.copy(selection = MtSelection.all(keysOf(pane)), selectionAnchor = null)
}

/** MT 的「反选」 */
fun BrowserController.invertSelection(side: PaneSide) = updatePane(side) { pane ->
    pane.copy(selection = MtSelection.invert(pane.selection, keysOf(pane)), selectionAnchor = null)
}

/** MT 的「类选」：与样本项同类型（同扩展名分类）的全部选中 */
fun BrowserController.selectSameType(side: PaneSide, sample: FileMetadata? = null) {
    val pane = pane(side)
    // 🔵6：样本 = 长按菜单按下的那一项（[sample]）；底栏入口没有「按下的项」，退回当前选择集。
    // 旧实现在没有选择集时直接 `return@updatePane pane` —— 点了没有任何反应，也没提示。
    val probe = sample ?: pane.selectedItems.firstOrNull()
    if (probe == null) {
        showStatus("先选中一项再类选（或长按要当样本的那一项 → 工具 → 类选）")
        return
    }
    if (pane.items.isEmpty()) {
        showStatus("当前目录还没有可类选的项")
        return
    }
    val kind = if (probe.isDirectory) "dir" else com.u707t.panelfm.core.common.MimeTypes.kindOf(probe.extension).name
    val same = pane.items.filter {
        if (kind == "dir") it.isDirectory
        else !it.isDirectory && com.u707t.panelfm.core.common.MimeTypes.kindOf(it.extension).name == kind
    }.map { it.uri.toString() }.toSet()
    if (same.isEmpty()) {
        showStatus("当前目录没有与「${probe.name}」同类型的项")
        return
    }
    updatePane(side) { current -> current.copy(selection = current.selection + same, selectionAnchor = null) }
}

// ---- 滑动选中（MT `0x7f1106f3` 左右滑动文件可直接选择 / `0x7f11062f` 滑动选择两个文件连选）

/**
 * 左右滑动一项 = 选中它；**再滑动另一项** = 两项之间的闭区间全部追加进选择。
 *
 * 语义在 [MtSelection.swipe]（纯逻辑 + 单测）：
 *  - 没有滑动锚点（或锚点就是这一项）→ 只选它，锚点 = 它；
 *  - 有锚点且是另一项 → 闭区间追加，锚点挪到这一项（第三次滑动可继续延伸）。
 *
 * 滑动是**离散动作**（用户实机确认的 MT 行为）：没有「按住一路刷」的跟手扫选。
 */
fun BrowserController.swipeSelect(side: PaneSide, item: FileMetadata) {
    focus(side)
    updatePane(side) { pane ->
        if (pane.items.none { it.uri == item.uri }) return@updatePane pane
        val key = item.uri.toString()
        val (selection, anchor) = MtSelection.swipe(pane.selection, keysOf(pane), key, pane.selectionAnchor)
        if (selection == pane.selection && anchor == pane.selectionAnchor) pane
        else pane.copy(selection = selection, selectionAnchor = anchor)
    }
}

fun BrowserController.clearSelection(side: PaneSide) {
    updatePane(side) { it.withSelectionCleared() }
}

/**
 * 目录内搜索（客户端过滤，**不重拉目录**）。
 *
 * 旧实现直接 `load(side)`：远端存储要为此付一次完整的目录往返（慢网下白等），
 * 而且调用方（过滤对话框）提交后还会再 `refresh()` 一次 —— 等于连拉两遍。
 * 条件本身只作用于文件名，用 [applyPaneFilter] 在内存里重算即可。
 */
fun BrowserController.setSearch(side: PaneSide, query: String) {
    updatePane(side) { pane ->
        val items = applyPaneFilter(pane.unfilteredItems, query, pane.filterKind)
        // 过滤会把部分已选项藏起来：选择集必须跟着夹到可见集合上，否则「已选 N」与
        // 实际会被操作的文件不是一个数（见 PaneState.withSelectionPruned）。
        pane.copy(items = items, search = query).withSelectionPruned(items)
    }
}

/**
 * MT 的过滤语法（实现在 [com.u707t.panelfm.core.common.FileSearch]，目录过滤与递归搜索共用一个口径）：
 *  - 普通文本：包含匹配（大小写不敏感）
 *  - `*` / `?`：通配符（MT `0x7f11061c`）；`\*` / `\?` / `\\` 转义为字面量
 *  - 以 `!` 开头：否定匹配（不含该文本）
 *  - 以 `/` 开头：正则匹配；以 `!/` 开头：正则否定匹配
 */
fun BrowserController.matchesSearch(name: String, query: String): Boolean =
    com.u707t.panelfm.core.common.FileSearch.matches(name, query)

/** MT 的「过滤」：按类型筛选当前目录（客户端过滤，立即生效，不重拉目录） */
fun BrowserController.setFilter(side: PaneSide, kind: String?) {
    updatePane(side) { pane ->
        val items = applyPaneFilter(pane.unfilteredItems, pane.search, kind)
        pane.copy(items = items, filterKind = kind).withSelectionPruned(items)
    }
}

// ------------------------------------------------------------------ 书签 / 首页

fun BrowserController.bookmarks(): List<com.u707t.panelfm.core.data.Bookmark> =
    runCatching { container.bookmarkDao.all() }.getOrDefault(emptyList())

/**
 * 书签目标：压缩包**内部**不能直接收藏 —— 下次从书签打开时包还没挂载，
 * `archive://` URI 会直接报「未连接：zip」。落到压缩包所在的宿主目录才是能打开的路径。
 * 其余路径原样返回。
 */
internal fun bookmarkTargetOf(uri: VfsUri): VfsUri {
    var target = uri
    var guard = 0
    // 支持「压缩包里再开压缩包」：一路退到最外层宿主目录
    while (target.scheme == "archive" && guard++ < 8) {
        target = PathInput.archiveHostOf(target)?.parent ?: break
    }
    return target
}

fun BrowserController.addBookmark(side: PaneSide) {
    val pane = pane(side)
    val target = bookmarkTargetOf(pane.uri)
    if (pane.uri.scheme == "archive" && target.scheme == "archive") {
        showStatus("无法确定压缩包所在目录，未添加书签")
        return
    }
    val fromArchive = target != pane.uri
    val name = when {
        // 压缩包内的 uri.name 是编码后的宿主串（形如 %2Fstorage…!），不能当书签名
        fromArchive -> target.name.ifEmpty { "${pane.archiveHostName ?: "压缩包"} 所在目录" }
        else -> pane.uri.name.ifEmpty { pane.tab.label }
    }
    // 普通路径沿用当前标签页的连接号（同主机多账号也不会选错）；
    // 只有「从压缩包退到宿主目录」才需要按宿主 URI 反查连接。
    val connectionId = if (fromArchive) {
        container.connectionForUri(target)?.id ?: pane.tab.connectionId
    } else {
        pane.tab.connectionId
    }
    // v2.7.6（审计 🟡11）：写库失败（磁盘满 / SQLite busy / corrupt）不能报「已添加书签」
    val added = runCatching {
        container.bookmarkDao.add(
            com.u707t.panelfm.core.data.Bookmark(
                id = 0,
                connectionId = connectionId,
                uri = target,
                name = name,
                createdAt = System.currentTimeMillis(),
            )
        )
    }
    if (added.isFailure || (added.getOrNull() ?: -1L) <= 0L) {
        showStatus("书签写入失败：${added.exceptionOrNull()?.message ?: "数据库不可写"}")
        return
    }
    showStatus(
        if (fromArchive) "压缩包内不能直接收藏，已添加所在目录：${target.displayPath}"
        else "已添加书签：${target.displayPath}",
    )
}

fun BrowserController.removeBookmark(id: Long) {
    val removed = runCatching { container.bookmarkDao.delete(id) }
    if (removed.isFailure) {
        showStatus("删除书签失败：${removed.exceptionOrNull()?.message ?: "数据库不可写"}")
    } else if ((removed.getOrNull() ?: 0) <= 0) {
        showStatus("书签已不存在（可能已被删除）")
    } else {
        showStatus("已删除书签")
    }
}

/** 书签拖动排序（MT 0x7f110140「长按后拖动排序」） */
fun BrowserController.reorderBookmarks(orderedIds: List<Long>) {
    val reordered = runCatching { container.bookmarkDao.reorder(orderedIds) }
    if (reordered.isFailure) {
        showStatus("书签排序失败：${reordered.exceptionOrNull()?.message ?: "数据库不可写"}")
    } else {
        showStatus("书签顺序已更新")
    }
}

/** 打开书签：网络路径若未挂载则自动重连 */
fun BrowserController.openBookmark(bookmark: com.u707t.panelfm.core.data.Bookmark) =
    openStoredPath(bookmark.uri, bookmark.connectionId, bookmark.name, "打开书签失败")

/**
 * 打开「最近」里的一条路径（书签抽屉的「最近」页）。
 *
 * 与书签共用 [openStoredPath]：网络挂载未连接时先重连 —— 「最近」里同样会留下上次会话的
 * 网络路径，不重连就只能报「未连接」。
 */
fun BrowserController.openRecentPath(uri: VfsUri) = openStoredPath(
    uri = uri,
    connectionId = null,
    label = uri.name.takeIf { it.isNotBlank() && (uri.scheme == "local" || uri.scheme == "archive") },
    failPrefix = "打开路径失败",
)

/**
 * 书签 / 最近路径的统一打开路径（在**活动窗格**打开）。
 *
 * @param connectionId 落库时的连接号（同主机多账号时用于选对挂载）
 * @param label        标签页显示名（书签用自己的名字，最近路径用连接名；null = 沿用当前标签）
 * @param failPrefix   失败提示前缀
 */
private fun BrowserController.openStoredPath(uri: VfsUri, connectionId: Long?, label: String?, failPrefix: String) {
    val side = _state.value.focused
    container.scope.launch {
        try {
            if (uri.scheme == "local" || uri.scheme == "archive") {
                if (uri.scheme == "archive" && container.locator.find(uri) == null) {
                    throw VfsException.Unsupported("压缩包尚未打开：${uri.authority}")
                }
                open(side, uri, label = label)
                return@launch
            }
            val config = connectionForStoredPath(uri, connectionId)
                ?: throw VfsException.Unsupported("找不到该连接：${uri.authority}")
            val stamped = storedPathWithConnection(uri, config)
            if (container.locator.find(stamped) == null) container.openConnection(config)
            open(side, stamped, config.id, label ?: config.name)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            showStatus((e as? VfsException)?.userMessage ?: "$failPrefix：${e.message}")
        }
    }
}

/** Legacy S3 paths use a bucket authority; use the same lookup as other navigation. */
internal fun BrowserController.connectionForStoredPath(uri: VfsUri, savedId: Long? = null): ConnectionConfig? =
    container.connectionForUri(storedPathLookupUri(uri, savedId))

/** 清空全部书签（书签抽屉 ⋮ →「清空书签」） */
fun BrowserController.clearBookmarks() {
    val cleared = runCatching { container.bookmarkDao.clear() }
    if (cleared.isFailure) {
        showStatus("清空书签失败：${cleared.exceptionOrNull()?.message ?: "数据库不可写"}")
    } else {
        showStatus("已清空书签")
    }
}

/** 从「最近」里移除一条记录（书签抽屉长按行 →「从最近中移除」） */
fun BrowserController.forgetRecentPath(uri: VfsUri) {
    val removed = runCatching { container.bookmarkDao.forgetPath(uri) }
    when {
        removed.isFailure -> showStatus("从最近移除失败：${removed.exceptionOrNull()?.message ?: "数据库不可写"}")
        (removed.getOrNull() ?: 0) <= 0 -> showStatus("最近记录已不存在")
        else -> showStatus("已从最近中移除")
    }
}

/** 清空「最近」记录（书签抽屉「最近」页 ⋮ →「清空最近记录」） */
fun BrowserController.clearRecentPaths() {
    val cleared = runCatching { container.bookmarkDao.clearHistory() }
    if (cleared.isFailure) {
        showStatus("清空最近记录失败：${cleared.exceptionOrNull()?.message ?: "数据库不可写"}")
    } else {
        showStatus("已清空最近记录")
    }
}

/**
 * MT 的「设为首页」。
 *
 * 🟡3：只写 `homePath` 不生效 —— 启动恢复读的是 `settings.startAtHome` 这个**独立开关**
 * （默认 false，见 [com.u707t.panelfm.core.data.PrefsStore] 的 `startAtHome` 与
 * `BrowserController` 启动段），旧实现只提示「已设为首页」，重启后还是老路径。
 * 所以这里连开关一起打开；两个 DataStore 写入都包在 runCatching 里（写失败不该崩，
 * 也不该在提示里谎报成功）。
 *
 * 第 3 项：两个 `set*` 都返回「是否真的写进磁盘」。旧实现忽略返回值，磁盘满 / 数据目录不可写时
 * 照样提示「已设为首页」—— 重启后还是老路径，用户没有任何线索。现在只按成功值提示，
 * 且第一笔成功、第二笔失败时把 `homePath` 回滚（否则「首页」和「启动进入首页」两个键会各说各话）。
 */
fun BrowserController.setAsHome(side: PaneSide) {
    val uri = pane(side).uri.toString()
    val shown = pane(side).uri.displayPath
    // 回滚要用的旧值：settings 已经是从 DataStore 读出来的（冷启动前这里是默认值，可接受）
    val previousHome = container.settings.value.homePath
    container.scope.launch {
        // 两笔只是一个「键值对」：要么两个都成立，要么回滚，绝不留下半套
        val homeWritten = runCatching { container.prefs.setHomePath(uri) }.getOrDefault(false)
        if (!homeWritten) {
            showStatus("设为首页失败：设置未保存（存储不可写？）")
            return@launch
        }
        val switchWritten = runCatching { container.prefs.setStartAtHome(true) }.getOrDefault(false)
        if (!switchWritten) {
            // 回滚第一笔：否则首页改了、开关没开，重启后仍然不生效，也没有提示
            runCatching { container.prefs.setHomePath(previousHome) }
            showStatus("设为首页失败：设置未保存，已恢复原来的首页")
            return@launch
        }
        showStatus("已设为首页并启用「启动时进入首页」：$shown")
    }
}

/**
 * MT「已设置为该网络存储的初始路径」（0x7f1104ab）：把**当前窗格路径**写回该连接的「初始路径」，
 * 下次从侧栏/主页打开该存储时直达这里。
 *
 * 初始路径的语义与 [ConnectionConfig.openPath] 相反（见 Connection.kt）：
 *  - WebDAV：basePath 是服务挂载点，初始路径是**虚拟根下**的相对子路径；
 *  - 其余协议：初始路径相对 basePath 追加。
 */
fun BrowserController.setAsConnectionInitialPath(side: PaneSide) {
    val pane = pane(side)
    val uri = pane.uri
    if (uri.scheme == "local" || uri.scheme == "archive") {
        showStatus("当前窗口不是网络存储，无法设置初始路径")
        return
    }
    val config = container.connectionOf(pane.tab.connectionId)
        ?: container.connectionOf(com.u707t.panelfm.core.vfs.VfsUris.connectionId(uri))
        ?: container.connectionByAuthority(uri.scheme, uri.authority)
    if (config == null) {
        showStatus("找不到该网络存储的连接配置（可先在侧栏重新打开一次）")
        return
    }
    // 初始路径是「相对连接根」的，路径必须落在连接根之内；上溯到根之外无法用相对路径表达（MT 同限制）
    val initial = initialPathFor(config, uri.path)
    if (initial == null) {
        showStatus("当前路径不在该连接的根目录下，无法设置为初始路径")
        return
    }
    val options = config.options.toMutableMap().apply {
        if (initial.isEmpty()) remove(ConnectionConfig.OPT_INITIAL_PATH)
        else put(ConnectionConfig.OPT_INITIAL_PATH, initial)
    }
    container.scope.launch {
        runCatching {
            withContext(kotlinx.coroutines.Dispatchers.IO) {
                container.connectionDao.update(config.copy(options = options))
            }
            container.reloadConnections()
        }.onFailure {
            showStatus("写入初始路径失败：${it.message}")
            return@launch
        }
        showStatus("已设置为该网络存储的初始路径")
    }
}

fun BrowserController.setSort(side: PaneSide, sort: SortSpec) {
    updatePane(side) { it.copy(sort = sort) }
    load(side)
}

/** 当前目录实际生效的排序：目录专属规则优先，否则用本窗格排序（不回写 pane.sort，见 [applySort]）。 */
fun BrowserController.sortSpecFor(side: PaneSide): SortSpec {
    val pane = pane(side)
    val rule = container.settings.value.folderSorts[VfsUris.stripped(pane.uri).toString()]
    return rule?.let { decodeSortSpec(it) } ?: pane.sort
}

/**
 * MT 排序对话框「确定」：
 *  - folderOnly = 「仅应用于此文件夹」→ 只给当前路径记一条规则；
 *  - 否则写全局默认排序，并清掉该文件夹的专属规则。
 */
fun BrowserController.applySort(side: PaneSide, spec: SortSpec, folderOnly: Boolean) {
    val key = VfsUris.stripped(pane(side).uri).toString()
    // 「仅应用于此文件夹」只写规则、不回写 pane.sort（避免泄漏到其它目录）；
    // 其余情况写全局默认排序并清掉该目录的专属规则。
    if (!folderOnly) updatePane(side) { it.copy(sort = spec) }
    load(side)
    container.scope.launch {
        if (folderOnly) {
            container.prefs.setFolderSort(key, encodeSortSpec(spec))
        } else {
            container.prefs.setFolderSort(key, null)
            container.prefs.setSort(spec.by, spec.ascending)
            container.prefs.setDirsFirst(spec.dirsFirst)
        }
    }
}

/** 当前目录是否已有「仅应用于此文件夹」的排序规则 */
fun BrowserController.hasFolderSortRule(uri: VfsUri): Boolean =
    container.settings.value.folderSorts.containsKey(VfsUris.stripped(uri).toString())

/** 已记忆的全部文件夹排序（排序管理对话框用） */
fun BrowserController.folderSortRules(): Map<String, String> = container.settings.value.folderSorts

fun BrowserController.clearFolderSorts() = container.scope.launch { container.prefs.clearFolderSorts() }

/**
 * 切换「显示隐藏文件」（⋮ →「隐藏文件」子菜单 / 设置页开关）。
 *
 * ⚠️ 必须同时写设置（v2.7.0 修）：旧实现只改 `pane.showHidden`，而启动时
 * [BrowserController] 会用 `settings.showHidden` 覆盖两个窗格 —— 于是从 ⋮ 菜单
 * 切一次「显示隐藏文件」，**重启就失效**，且设置页那一项还显示「关」。
 * 现在两边同源：写设置后由 settings 收集器统一落到两个窗格。
 */
fun BrowserController.toggleHidden(side: PaneSide) {
    val next = !pane(side).showHidden
    updatePane(side) { it.copy(showHidden = next) }
    // 另一窗格跟着走：MT 的「显示隐藏文件」是全局观感，不是每窗格独立开关
    updatePane(side.other) { it.copy(showHidden = next) }
    container.scope.launch { container.prefs.setShowHidden(next) }
    // 两个窗格都要重载：只改标志不重载，另一窗格会「标志已变、列表还是旧的」，
    // 直到下次导航才对齐（审计发现的不一致）。
    load(side)
    load(side.other)
}

/**
 * MT 0x7f110630「开启后点击列表中任意两个项，将会自动选择它们中间所有的项。」
 *
 * 多选态下点击（不是长按）第二项 = 区间选择（追加）；未开启该设置时退回普通的加/减选。
 * 返回 true 表示已按「点击连选」处理（调用方不需要再走 toggle 分支）。
 */
fun BrowserController.tapSelect(side: PaneSide, item: FileMetadata): Boolean {
    if (!container.settings.value.tapRangeSelect) return false
    val pane = pane(side)
    if (pane.items.none { it.uri == item.uri }) return false
    val key = item.uri.toString()
    val anchor = pane.tapAnchor
    if (anchor != null && anchor != key) {
        // 第二击：从锚点连到这一项，并把锚点挪过来（可继续延伸：点 3 项 = 连选这 3 项之间）
        updatePane(side) {
            it.copy(
                selection = MtSelection.unionRange(it.selection, keysOf(it), anchor, key),
                tapAnchor = key,
                // 点击连选是「点击」这一路：清掉滑动锚点，避免之后一次滑动把区间接到滑动那一路去
                selectionAnchor = null,
            )
        }
        return true
    }
    updatePane(side) {
        val next = MtSelection.toggle(it.selection, key)
        // 取消选中时不再留锚点：从一项「没被选中」的项开始连选没有意义
        it.copy(
            selection = next,
            tapAnchor = if (next.contains(key)) key else null,
            selectionAnchor = null,
        )
    }
    return true
}

/**
 * MT 的「搜索」：文件名匹配（沿用过滤语法：普通文本 / `!否定` / `/正则` / `!/正则`），
 * 可递归子目录；高级条件：按内容（文本类且 ≤2MB，读前 512K）与文件大小范围。
 *
 * **MT 的三条反馈文案（0x7f110430 / 0x7f110620 / 0x7f110686）**：
 *  - 到达结果预算（初始 [limit]）先回调 [onAskContinue]：确认后预算按 [confirmEvery] 递增，
 *    返回 false 才停止；没有询问回调时截断并标记 [SearchOutcome.capped]
 *  - [isCancelled] 每个条目、每次内容读取块都检查 →「停止搜索」立即生效
 *  - 搜索会实时把中间结果交给 [onPartial]（界面可边搜边显示，与 MT 的「搜索结果(%d)」一致）
 *
 * 失败语义：根目录列举失败直接抛给调用方（不能显示成「没搜到」）；子目录失败计入
 * [SearchOutcome.failedDirs]，内容读取失败单独计数，不污染「未命中」。
 */
internal fun searchItemEligible(
    isDirectory: Boolean,
    nameMatches: Boolean,
    sizeMatches: Boolean,
    contentSearch: Boolean,
): Boolean = nameMatches && if (isDirectory) !contentSearch else sizeMatches

private class SearchHit(val item: FileMetadata, val rank: Int, val lowerName: String)

suspend fun BrowserController.searchTree(
    side: PaneSide,
    nameQuery: String,
    recursive: Boolean,
    contentQuery: String = "",
    minSize: Long = -1L,
    maxSize: Long = -1L,
    nameRegex: Boolean = false,
    limit: Int = 300,
    scanCap: Int = 8000,
    /** 达到该条数时询问是否继续（返回 false = 停止）；null = 不询问 */
    confirmEvery: Int? = null,
    onAskContinue: (suspend (Int) -> Boolean)? = null,
    isCancelled: () -> Boolean = { false },
    onPartial: ((List<FileMetadata>) -> Unit)? = null,
    /** 内容搜索总读取预算；用尽即停止（避免 8000 × 512KB 的串行读取） */
    maxContentBytes: Long = CONTENT_SCAN_MAX_TOTAL,
): SearchOutcome {
    val root = pane(side).uri
    val vfs = container.locator.find(root) ?: throw VfsException.Unsupported("会话不可用")
    val budget = SearchBudget(limit, confirmEvery ?: 0)
    val out = ArrayList<SearchHit>()
    var scanned = 0
    var stopped = false
    var failedDirs = 0
    var contentFailures = 0
    var contentBytes = 0L

    // 规则只编译一次：逐条匹配与结果排序共用同一个匹配器
    val matcher = if (nameQuery.isBlank()) null else com.u707t.panelfm.core.common.FileSearch.compile(nameQuery)
    val regexMatcher = if (nameRegex) runCatching { Regex(nameQuery) }.getOrNull() else null
    val ranked = matcher != null && !nameRegex

    // MT 搜索类型：文件名（包含 / 通配符 / 正则，语法在 FileSearch）
    fun nameOk(item: FileMetadata): Boolean = when {
        nameQuery.isBlank() -> true
        nameRegex -> regexMatcher?.containsMatchIn(item.name) ?: false
        else -> matcher!!.matches(item.name)
    }

    fun sizeOk(item: FileMetadata): Boolean =
        (minSize < 0 || item.size >= minSize) && (maxSize < 0 || item.size <= maxSize)

    fun contentCandidate(item: FileMetadata): Boolean =
        !item.isDirectory && contentScanWorthReading(item.size, item.extension)

    suspend fun contentOk(item: FileMetadata): Boolean {
        if (contentQuery.isBlank()) return true
        if (!contentCandidate(item)) return false
        if (contentBytes >= maxContentBytes) {
            // 总读取预算用尽属于「截断」，不是用户点停止：用 capped 让文案说清是上限
            stopped = true
            budget.markCapped()
            return false
        }
        return try {
            // null = 中途被取消 / 总预算用尽（由调用方统一置 stopped，避免在 IO 线程改状态）
            val found: Boolean? = withContext(container.dispatchers.vfs) {
                val reader = vfs.openRead(item.uri, 0, CONTENT_SCAN_BYTES)
                try {
                    // 先整体读字节再按编码识别解码（逐块 String(buf) 会用平台默认字符集：
                    // UTF-8 中文在块边界被截断、GBK 文件整段乱码，中文内容搜索几乎不可用）
                    val bytes = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(64 * 1024)
                    var total = 0
                    var emptyReads = 0
                    while (total < CONTENT_SCAN_BYTES) {
                        // 逐块检查：远端读一个 512KB 可能要几秒，不能等整个目录读完才响应「停止」
                        if (isCancelled() || contentBytes >= maxContentBytes) return@withContext null
                        val n = reader.read(buf, 0, buf.size)
                        if (n < 0) break
                        if (n == 0) {
                            if (++emptyReads >= 3) break
                            continue
                        }
                        emptyReads = 0
                        contentBytes += n
                        bytes.write(buf, 0, n)
                        total += n
                    }
                    val text = com.u707t.panelfm.core.common.TextEncodings.decode(bytes.toByteArray()).text
                    text.contains(contentQuery, ignoreCase = true)
                } finally {
                    runCatching { reader.close() }
                }
            }
            if (found == null) {
                stopped = true
                false
            } else {
                found
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            contentFailures++
            false
        }
    }

    /** 结果快照：rank 在命中时就算好，排序不再重复匹配（旧实现每次比较都重算 rank + 编译正则）。 */
    fun snapshot(): List<FileMetadata> =
        if (!ranked) {
            out.sortedWith { x, y -> com.u707t.panelfm.core.common.NaturalOrder.compare(x.item.name, y.item.name) }
                .map { it.item }
        } else {
            out.sortedWith(
                compareBy<SearchHit> { it.rank }.thenComparator { x, y ->
                    com.u707t.panelfm.core.common.NaturalOrder.compare(x.item.name, y.item.name)
                },
            ).map { it.item }
        }

    /**
     * 结果预算控制：预算未到放行；到了就先问，确认后按步长扩容。
     * 没有询问通道时标记 capped 并停止（不能像旧实现那样静默截断）。
     */
    suspend fun allowMore(): Boolean {
        if (!budget.reached(out.size)) return true
        if (confirmEvery == null || onAskContinue == null) {
            budget.markCapped()
            return false
        }
        onPartial?.invoke(snapshot())
        val go = try {
            onAskContinue(out.size)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        if (!go) {
            stopped = true
            return false
        }
        budget.continueAfterAsk(out.size)
        return true
    }

    suspend fun walk(dir: VfsUri, depth: Int) {
        if (stopped || scanned >= scanCap || depth > 12) return
        if (isCancelled()) { stopped = true; return }
        if (!allowMore()) return
        val items = try {
            withContext(container.dispatchers.vfs) { vfs.list(dir) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 根目录失败 = 会话不可用 / 无权限：交给上层提示，不能伪装成「没有匹配项」
            if (depth == 0) throw e
            failedDirs++
            emptyList()
        }
        scanned += items.size
        for (item in items) {
            if (stopped) return
            if (isCancelled()) { stopped = true; return }
            if (!allowMore()) return
            val nameMatches = nameOk(item)
            val sizeMatches = sizeOk(item)
            if (!searchItemEligible(item.isDirectory, nameMatches, sizeMatches, contentSearch = contentQuery.isNotBlank())) continue
            if (item.isDirectory) {
                // 目录没有可搜索内容，且大小元数据口径不统一；内容搜索排除目录，大小范围仅约束文件。
                val rank = if (ranked) matcher.rank(item.name) ?: 2 else 2
                out.add(SearchHit(item, rank, item.name.lowercase()))
                if (out.size % 20 == 0) onPartial?.invoke(snapshot())
                continue
            }
            if (!contentOk(item)) {
                if (stopped) return
                continue
            }
            val rank = if (ranked) matcher.rank(item.name) ?: 2 else 2
            out.add(SearchHit(item, rank, item.name.lowercase()))
            // 边搜边显示（MT 的「搜索结果(%d)」实时更新）
            if (out.size % 20 == 0) onPartial?.invoke(snapshot())
        }
        if (recursive) {
            for (item in items) {
                if (stopped || scanned >= scanCap) return
                if (isCancelled()) { stopped = true; return }
                if (item.isDirectory && !item.isHidden) walk(item.uri, depth + 1)
            }
        }
    }
    walk(root, 0)
    val finalItems = snapshot()
    onPartial?.invoke(finalItems)
    return SearchOutcome(
        items = finalItems,
        stopped = stopped || scanned >= scanCap,
        scanned = scanned,
        capped = budget.capped,
        failedDirs = failedDirs,
        contentFailures = contentFailures,
    )
}

// --------------------------------------------------------------------------- MT 排序规则编解码

/** "By|asc|dirs" ⇄ SortSpec（用于「仅应用于此文件夹」的记忆规则） */
internal fun encodeSortSpec(spec: com.u707t.panelfm.core.model.SortSpec): String =
"${spec.by.name}|${spec.ascending}|${spec.dirsFirst}"

internal fun decodeSortSpec(line: String): com.u707t.panelfm.core.model.SortSpec? {
val parts = line.split('|')
if (parts.size != 3) return null
val by = runCatching { com.u707t.panelfm.core.model.SortBy.valueOf(parts[0]) }.getOrNull() ?: return null
return com.u707t.panelfm.core.model.SortSpec(
    by = by,
    ascending = parts[1].toBooleanStrictOrNull() ?: true,
    dirsFirst = parts[2].toBooleanStrictOrNull() ?: true,
)
}

// --------------------------------------------------------------------------- 网络存储「初始路径」

/**
 * 把当前路径换算成连接的「初始路径」选项值（MT 0x7f1104ab 的写入逻辑）。
 *
 * 语义（与 [ConnectionConfig.openPath] 互为逆运算）：
 *  - WebDAV：basePath 是服务挂载点，初始路径相对**虚拟根**（去前导 `/`）；
 *  - 其余协议：初始路径相对 basePath（根目录 → 空串 = 清除选项）。
 *
 * @return 相对初始路径（可为空串 = 连接根）；**null = 当前路径不在连接根内**（无法表达）。
 */
internal fun initialPathFor(config: ConnectionConfig, currentPath: String): String? {
val p = currentPath.trimEnd('/')
return if (config.type == ConnectionType.WEBDAV) {
    p.trim('/')
} else {
    val base = config.basePath.ifBlank { "/" }.trimEnd('/')
    when {
        base.isEmpty() -> p.trim('/')
        p == base -> ""
        p.startsWith("$base/") -> p.removePrefix(base).trim('/')
        else -> null
    }
}
}

