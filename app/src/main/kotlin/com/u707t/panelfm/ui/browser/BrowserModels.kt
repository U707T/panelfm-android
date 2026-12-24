package com.u707t.panelfm.ui.browser

import com.u707t.panelfm.core.model.ConflictInfo
import com.u707t.panelfm.core.model.ConnectionConfig
import com.u707t.panelfm.core.model.SortSpec
import com.u707t.panelfm.core.transfer.TransferRequest
import com.u707t.panelfm.core.transfer.TransferTaskSnapshot
import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.SpaceInfo
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.VfsUris

enum class PaneSide { LEFT, RIGHT;
    val other: PaneSide get() = if (this == LEFT) RIGHT else LEFT
}

/**
 * 决定一次导航使用哪个连接号。
 *
 * 优先级：
 *  1. `local` / `archive` → null（它们不挂连接）
 *  2. 显式传入的 [requested]，或目标 URI 自带的 `?c=`（同主机多账号的隔离边界）
 *  3. 同 scheme + 同 authority → 沿用当前标签页的连接号（普通目录内导航）
 *  4. 其余 → 按目标 URI 反查（`connectionForUri` 含 S3 bucket 兜底）
 *
 * 旧实现只看 scheme：在 SFTP 窗格里输入另一台主机的 `sftp://…` 会沿用当前连接号，
 * 把 `?c=` 盖到别的存储上，`SessionLocator` 先按连接号命中错误会话。
 */
internal fun pickConnectionId(
    uri: VfsUri,
    tab: PaneTab,
    requested: Long?,
    lookup: (VfsUri) -> Long?,
): Long? {
    if (uri.scheme == "local" || uri.scheme == "archive") return null
    val explicit = requested ?: VfsUris.connectionId(uri)
    if (explicit != null) return explicit
    if (uri.scheme == tab.uri.scheme && uri.authority == tab.uri.authority) return tab.connectionId
    return lookup(uri)
}

/** 一个窗格标签页 = 独立的浏览位置 + 前进/后退历史栈 */
data class PaneTab(
    val uri: VfsUri,
    val connectionId: Long? = null,
    val label: String = "内部存储",
    val back: List<VfsUri> = emptyList(),
    val forward: List<VfsUri> = emptyList(),
)

/** Rebuild the active tab identity from the history target; never inherit the departing account. */
internal fun PaneTab.atHistoricalLocation(target: VfsUri, lookup: (VfsUri) -> ConnectionConfig?): PaneTab {
    val remote = target.scheme != "local" && target.scheme != "archive"
    val config = if (remote) lookup(target) else null
    val connection = when {
        !remote -> null
        target.connectionIdentityCount() == 1 -> VfsUris.connectionId(target)
        else -> config?.id
    }
    val stamped = if (config != null && config.id == connection) storedPathWithConnection(target, config) else target
    val targetLabel = when {
        config != null && config.id == connection -> config.name
        target.sameMount(uri) -> label
        target.scheme == "local" && target.authority == "emulated" -> "内部存储"
        else -> target.authority
    }
    return copy(uri = stamped, connectionId = connection, label = targetLabel)
}

data class PaneState(
    val tabs: List<PaneTab> = listOf(PaneTab(VfsUri.of("local", "emulated", "/"), label = "内部存储")),
    val activeTab: Int = 0,
    val items: List<FileMetadata> = emptyList(),
    val loading: Boolean = false,
    /**
     * 加载进度（复刻 MT 的加载遮罩）：0..1 = 已知进度（连接 → 列表 → 过滤 → 完成）；
     * null 且 [loading] = true → 不确定进度（转圈）。
     */
    val loadProgress: Float? = null,
    val error: String? = null,
    /**
     * 选中项（稳定 key = 列表项的 uri 字符串，见 [com.u707t.panelfm.core.common.MtSelection]）。
     *
     * 用 key 而不是下标：排序 / 刷新 / 增删都会让下标漂移，锚点一旦按下标记，
     * 刷新之后连接选都会选错区间。
     */
    val selection: Set<String> = emptySet(),
    /**
     * **滑动锚点**（MT `0x7f11062f`「滑动选择列表中任意两个文件，将会自动选择它们中间所有的文件」）：
     * 上一次「左右滑动选中」落在哪一项。再滑动另一项时，两项之间的闭区间会被追加进选择。
     *
     * 放在 [PaneState] 里而不是控制器字段：旧实现锚点都是控制器上的**全局字段**，
     * 左右窗格共用 —— 在左窗格滑动后去右窗格滑动，会直接连出一个跨窗格的区间。
     */
    val selectionAnchor: String? = null,
    /** 「点击连选」的锚点（MT `0x7f110630`，默认关）；与滑动锚点分开，避免两种手势互相干扰 */
    val tapAnchor: String? = null,
    val sort: SortSpec = SortSpec(),
    val showHidden: Boolean = false,
    /**
     * **当前 `items` 属于哪个目录**（`VfsUris.stripped(uri).toString()`；null = 还没加载过）。
     *
     * 为什么需要单独一个字段：切目录时 `uri` 立刻变、`items` 要等加载完才换，
     * 中间这段窗口里「uri 是新的、内容是旧的」。滚动位置记忆必须按**内容真正的归属**来记，
     * 否则会把旧目录的滚动位置写到新目录头上（表现为「进新目录后莫名停在中间」）。
     */
    val loadedUri: String? = null,
    /**
     * **`items` 属于哪个连接**（`PaneTab.connectionId`），与 [loadedUri]**成对**保存。
     *
     * 为什么必须有：`loadedUri` 用的是 `VfsUris.stripped(uri)` 口径（去掉 `?c=`），同主机两个账号
     * 的同一路径串完全相同。旧实现只比路径串，于是「同主机同路径换连接、加载失败」时会把 A 账号的
     * 列表留在 B 账号的窗格里；而删除 / 移动按**条目自身的 URI**执行（含 A 的连接号），
     * 远端那份文件不可还原。现在连接号与路径一起存、一起比（见 [keepsListingOnLoadFailure]）。
     */
    val loadedConnectionId: Long? = null,
    /**
     * 需要滚动到可见的项（MT：搜索/跳转后定位到目标项；由 PaneView 消费后清空）。
     * 优先级高于「滚动位置记忆」——定位是显式意图，记忆是隐式恢复。
     */
    val scrollToUri: String? = null,
    /**
     * **加载完成后要定位的项**（路径跳转 / 搜索结果点到文件）。
     *
     * 为什么不能只设 [scrollToUri]：`open(parent)` 是异步的 —— 先改 URI，列表还是旧目录的。
     * 旧实现紧接着写 `scrollToUri`，PaneView 拿**旧列表**找不到目标就把请求消费掉了，
     * 新列表回来时已经没有任何定位请求（表现为「跳过去没高亮、也没滚动」）。
     * 现在先把目标记在这里，[load] 成功后才落成 `locatedUri + scrollToUri`。
     */
    val revealUri: String? = null,
    /**
     * 「定位到文件」后的**临时高亮**（列表行淡底色 + 左缘强调条），**不进多选**。
     *
     * 为什么不是 `selection`：把定位目标写进选择集，等于「跳过去看一眼」变成了「已选 1」——
     * 顶栏计数、退出多选悬浮钮、单击变切换、批量动作全部跟着变，与「告诉你文件在哪」
     * 这件事不匹配。定位是**提示**，选中是**操作意图**，两者必须分开：
     *  - 选中：行底色 + 右侧勾选 + 顶栏「已选: N」，可批量操作；
     *  - 定位：更淡的行底色 + 左缘 3dp 强调条，单击仍是「打开」，不留任何操作状态。
     *
     * 生命周期：列表加载完写一次（[applyPendingReveal]）→ PaneView 定时淡出，
     * 用户点任意行 / 长按 / 滑动 / 换目录时立刻清。
     */
    val locatedUri: String? = null,
    val space: com.u707t.panelfm.core.vfs.SpaceInfo? = null,
    /** 目录内搜索关键字（MT 的「搜索」） */
    val search: String = "",
    /** 类型过滤（MT 的「过滤」）：null = 全部 */
    val filterKind: String? = null,
    /**
     * 该目录**未经搜索 / 类型过滤**的完整列表（VFS 返回并已排序）。
     *
     * 为什么要有它：过滤与目录内搜索都是**纯客户端**条件，改条件不需要再向服务器要一次目录。
     * 旧实现 `setSearch` / `setFilter` 直接 `load(side)`（远端 = 一次完整往返，慢网下白等），
     * 而且部分调用点还紧跟一次 `refresh()` —— 等于连拉两遍。
     * 现在条件变化只在内存里重算 [items]（见 [applyPaneFilter]）。
     */
    val unfilteredItems: List<FileMetadata> = emptyList(),
    /** 用户改变过此窗格的位置；后台刷新与启动恢复不置位。 */
    val hasNavigated: Boolean = false,
    /**
     * **非破坏性**加载失败提示（🟡2「同一目录的刷新失败」）。
     *
     * 与 [error] 的分工：[error] = 目录里什么都没加载出来（整屏错误页 + 重试），
     * 这里 = 列表仍是上一次成功的内容，只是这次刷新没成功（顶部一条可重试的提示）。
     * 旧实现不分这两种情况，一律清空 items / selection 并置 [error] —— 一次网络抖动
     * 就把用户正在看的目录清成「空文件夹」，选择集一起消失。
     */
    val errorNotice: String? = null,
) {
    val tab: PaneTab get() = tabs.getOrElse(activeTab) { tabs.first() }
    val uri: VfsUri get() = tab.uri
    val hasSelection: Boolean get() = selection.isNotEmpty()
    val dirCount: Int get() = items.count { it.isDirectory }
    val fileCount: Int get() = items.size - dirCount
    val filtered: Boolean get() = search.isNotBlank() || filterKind != null

    /** 列表返回时使用提交那一刻的过滤条件，而不是请求发出时的条件。 */
    internal fun withLoadedListing(listed: List<FileMetadata>, space: SpaceInfo?): PaneState {
        val visible = applyPaneFilter(listed, search, filterKind)
        return applyPendingReveal(visible).copy(
            items = visible,
            unfilteredItems = listed,
            loading = false,
            loadProgress = null,
            error = null,
            // 这次刷新成功了：上一条「刷新失败」提示必须跟着消失
            errorNotice = null,
            space = space,
            loadedUri = VfsUris.stripped(uri).toString(),
            // 连接号与路径成对写入：换连接后路径串可能一模一样，只有连接号能区分
            loadedConnectionId = tab.connectionId,
            selectionAnchor = null,
            tapAnchor = null,
        ).withSelectionPruned(visible).withLocatedPruned(visible)
    }

    /**
     * 把选择集夹到「当前列表里真实存在的项」上。
     *
     * 为什么必须有：`selection` 是 URI 集合，而 `items` 会因为过滤 / 刷新 / 目录内搜索
     * 整体换一批。两者一旦脱节，顶栏的「已选: N」（读 `selection.size`）与所有动作
     * （读 `selectedItems`，与 `items` 取交集）就不是同一个数 —— 用户看到「已选 5」，
     * 按删除只删 1 个；或者「已选 1」却提示「没有可删除的项」。
     *
     * 锚点一起收：指向已消失项的两个 anchor 只会让下一次连选算出莫名其妙的区间。
     */
    fun withSelectionPruned(items: List<FileMetadata>): PaneState {
        if (selection.isEmpty() && selectionAnchor == null && tapAnchor == null) return this
        val keys = items.mapTo(HashSet(items.size)) { it.uri.toString() }
        val kept = selection.filterTo(LinkedHashSet()) { it in keys }
        val keptAnchor = selectionAnchor?.takeIf { it in kept }
        val keptTap = tapAnchor?.takeIf { it in kept }
        if (kept.size == selection.size && keptAnchor == selectionAnchor && keptTap == tapAnchor) return this
        return copy(selection = kept, selectionAnchor = keptAnchor, tapAnchor = keptTap)
    }

    /**
     * 清除过滤条件（搜索关键字 + 类型过滤）。
     *
     * 单独抽出来是因为**只清关键字会把类型过滤留下**，用户仍然看到「已过滤」、列表也不恢复 ——
     * v1.3.5 起「清除过滤 / 留空确定」都走这里。
     */
    fun clearedFilter(): PaneState = if (filtered) copy(search = "", filterKind = null) else this
    val selectedItems: List<FileMetadata> get() = items.filter { selection.contains(it.uri.toString()) }

    /**
     * 清空选择，并把**两个锚点**一起收掉。
     *
     * 换目录、切标签页、退出多选、动作执行完都走这里：旧实现只在少数几处写 `selection = emptySet()`，
     * 锚点留在原地 —— 于是「清空选择后长按另一项」还会按旧锚点连选出一个莫名其妙的区间。
     */
    fun withSelectionCleared(): PaneState =
        copy(selection = emptySet(), selectionAnchor = null, tapAnchor = null)

    /**
     * 换目录时**立刻**清空两份列表（[items] / [unfilteredItems]）与「内容归属」。
     *
     * 第 1 项修复：旧实现把旧目录的列表留到新列表返回为止。加载期间列表行被 `loading` 禁用了，
     * 但两条路径会让它重新可用：① 用户点了遮罩上的「取消」（`cancelLoad` 只撤遮罩）；
     * ② 「同主机同路径换连接、加载失败」被误判成「同一目录刷新失败」而保留了旧列表。
     * 一旦旧条目可点，删除 / 移动就按**旧条目 URI**（含旧连接号）执行，远端文件不可还原。
     *
     * 只清内容，不动 [revealUri] / [scrollToUri]：`revealIn` 是「先写定位请求再 open」，
     * 在这里清掉会让路径跳转 / 搜索定位永远落空。
     */
    fun withListingCleared(): PaneState =
        if (items.isEmpty() && unfilteredItems.isEmpty() && loadedUri == null) this
        else copy(
            items = emptyList(),
            unfilteredItems = emptyList(),
            loadedUri = null,
            loadedConnectionId = null,
            space = null,
            selection = emptySet(),
            selectionAnchor = null,
            tapAnchor = null,
        )

    /**
     * 列表加载完成后，把 [revealUri] 落成「高亮 + 滚动到该项」。
     *
     * **不写 `selection`**：定位只是给用户指路，不能顺手把他切进多选态
     * （旧实现会，表现为「定位完顶栏显示已选 1、点谁都是加选」）。
     * 已经存在的选择在定位成功时一并清掉：目标已经换了目录，留着旧选择只会挡住点击。
     *
     * 目标不在当前列表（被过滤 / 已被删除）时只清空请求，不动现有选择。
     * 纯函数，单测在 `RevealAfterLoadTest`。
     */
    fun applyPendingReveal(loaded: List<FileMetadata>): PaneState {
        val pending = revealUri ?: return this
        val hit = loaded.any { it.uri.toString() == pending }
        return copy(
            revealUri = null,
            locatedUri = if (hit) pending else null,
            scrollToUri = if (hit) pending else scrollToUri,
            selection = if (hit) emptySet() else selection,
            selectionAnchor = if (hit) null else selectionAnchor,
            tapAnchor = if (hit) null else tapAnchor,
        )
    }

    /** 清掉定位高亮（用户已经动手 / 定时淡出 / 换目录） */
    fun withLocatedCleared(): PaneState = if (locatedUri == null) this else copy(locatedUri = null)

    /**
     * 定位高亮必须仍指向**当前列表里真实存在的项**。
     *
     * 过滤 / 刷新 / 目录内搜索都会整体换掉 `items`：目标被筛掉之后留着这条高亮，
     * 下次列表凑巧出现同名项时会在没人要求的情况下亮一下（与「定位请求」同样的幽灵状态）。
     */
    fun withLocatedPruned(items: List<FileMetadata>): PaneState {
        val target = locatedUri ?: return this
        return if (items.any { it.uri.toString() == target }) this else copy(locatedUri = null)
    }

    /** 处于压缩包内时，压缩包自身的文件名（用于「解压到单独的文件夹」命名）；否则 null */
    val archiveHostName: String?
        get() = if (uri.scheme != "archive") null
        else com.u707t.panelfm.core.vfs.archive.ArchiveVfs.parseEncodedHost(uri.path)
            ?.let { encoded -> runCatching { VfsUri.parse(VfsUri.decodeHost(encoded)).name }.getOrNull() }
            ?.takeIf { it.isNotEmpty() }
}

/** Startup may finish after a user navigation; it must not reset that pane. */
internal fun PaneState.restoreStartupTab(restored: PaneTab?): PaneState =
    if (restored == null || hasNavigated) this else copy(tabs = listOf(restored), activeTab = 0)

internal fun PaneState.pathToPersist(unavailableSavedPath: String?): String =
    unavailableSavedPath?.takeUnless { hasNavigated } ?: uri.toString()

/** 搜索结果（MT 的搜索反馈：条数上限 / 主动停止 / 扫描量） */
data class SearchOutcome(
    val items: List<FileMetadata>,
    /** 是否被停止（用户点「停止搜索」/ 达到上限 / 扫描量封顶） */
    val stopped: Boolean,
    /** 实际扫描的条目数（MT 的「搜索结果数量过多，已停止搜索」判断依据） */
    val scanned: Int,
    /** 结果数达到预算且无法继续（调用方没有提供询问回调）；与 [stopped] 分开，便于文案区分 */
    val capped: Boolean = false,
    /** 子目录列举失败的数量（根目录失败会直接抛出，不会走到这里） */
    val failedDirs: Int = 0,
    /** 内容读取失败的文件数（超时 / 权限 / 编码异常），不计入「未命中」 */
    val contentFailures: Int = 0,
)

/** 移动前的二次确认（需求：移动必须确认；跨协议要写明中转语义） */
data class PendingMove(
    val sources: List<VfsUri>,
    val destDir: VfsUri,
    val count: Int,
    val bytes: Long,
    val crossVfs: Boolean,
    val fromLabel: String,
    val toLabel: String,
)

data class RenameConflict(
    val from: VfsUri,
    val target: VfsUri,
    val keepOldName: String,
)

/**
 * 进行中的「长操作」（审计 U4）：压缩 / 完整性测试 / 校验值 / 目录对比 / 远程压缩包下载。
 *
 * 同一时间至多一个（[BrowserController.launchBusy] 闸门），页面底部渲染成一条
 * **不可消失**的状态条：标题 + 进度（可能不确定）+ 详情 + 取消。
 */
data class BusyOp(
    val id: Long,
    /** 动作描述，如「正在压缩 3 项 → xxx.zip」 */
    val title: String,
    /** 0..1；null = 进度未知（转圈） */
    val progress: Float? = null,
    /** 细节行，如「已处理 12.3 MB」/「第 3/120 项」 */
    val detail: String? = null,
    /** 点过取消后置 false（状态条转为「正在取消…」直到作业真正结束） */
    val cancellable: Boolean = true,
)

/** 「输入压缩包口令」对话框状态（第 5 批 🔴1：加密包读侧接线）。 */
data class ArchivePasswordAsk(val name: String, val wrong: Boolean)

data class BrowserUiState(
    val left: PaneState = PaneState(),
    val right: PaneState = PaneState(),
    val focused: PaneSide = PaneSide.LEFT,
    /** 跨窗格操作前：两侧路径栏同时高亮 */
    val highlight: Boolean = false,
    val pendingMove: PendingMove? = null,
    val conflict: ConflictInfo? = null,
    val property: FileMetadata? = null,
    /** 多选属性（2 项以上）；与 [property] 互斥，谁非空就弹哪个 */
    val propertyMulti: List<FileMetadata>? = null,
    /**
     * 「APK 信息」对话框（v2.5.2）：单击 apk / apks / xapk / apkm 就弹它，不再直接进预览页。
     * 与 [property] 一样属于**屏幕级弹层**，由 [BrowserDialogHost] 渲染。
     */
    val apkInfo: FileMetadata? = null,
    val tasks: List<TransferTaskSnapshot> = emptyList(),
    /**
     * 浏览模式三档（MT「单列 / 双列 / 自动切换」）。
     * 旧字段 [singlePane] 保留为派生值，兼容既有调用点。
     */
    val browseMode: BrowseMode = BrowseMode.DUAL,
    /** 是否宽屏（由界面按屏宽写入，供 [BrowseMode.AUTO] 判定） */
    val wideEnough: Boolean = true,
    val diff: DiffResult? = null,
    /** 进行中的长操作（压缩/校验/对比/完整性测试/远程包下载）：页面底部状态条（审计 U4） */
    val busy: BusyOp? = null,
    /** 重命名冲突（MT：交换 / 删除 / 备份） */
    val renameConflict: RenameConflict? = null,
    /**
     * MT「选择当前目录」模式（`0x7f0c0025` 的 `090084`/`090435`/`090085`）：
     * 进入后底栏上方浮出全宽按钮「选择当前目录」，选中后把该路径交给 [pickDirFor] 对应的流程
     * （解压到文件夹… / 单窗格复制到…）。
     */
    val pickDirFor: PickDirPurpose? = null,
    /** 「输入压缩包口令」对话框（加密包读侧接线，第 5 批 🔴1）；null = 未在等待输入 */
    val archivePassword: ArchivePasswordAsk? = null,
    /**
     * 目标空间不足的确认框：**只对「已知大小的文件」预估**，任一源是目录就不猜
     * （目录大小未知，猜小了会误报、猜大了会白等一次扫描）。
     */
    val spaceWarning: SpaceWarning? = null,
) {
    fun pane(side: PaneSide): PaneState = if (side == PaneSide.LEFT) left else right
    val focusedPane: PaneState get() = pane(focused)
    val otherPane: PaneState get() = pane(focused.other)

    /** 实际生效的浏览模式（AUTO 按屏宽展开） */
    val effectiveBrowseMode: BrowseMode
        get() = if (browseMode == BrowseMode.AUTO) BrowseMode.autoFor(wideEnough) else browseMode

    /** 派生值：当前是否单列显示（兼容旧调用点） */
    val singlePane: Boolean get() = effectiveBrowseMode == BrowseMode.SINGLE
}

/** 「选择当前目录」模式被哪个流程唤起（决定选中后做什么） */
enum class PickDirPurpose(val label: String) {
    EXTRACT("解压到所选目录"),
    COPY_TO("复制到所选目录"),
    MOVE_TO("移动到所选目录"),
}

/** 启动目录选择时冻结的源窗格与源 URI；导航到目标目录后仍保留原始操作源。 */
internal data class PickDirSourceSnapshot(
    val sourceSide: PaneSide,
    val sources: List<VfsUri>,
)

internal fun capturePickDirSources(sourceSide: PaneSide, sources: List<VfsUri>): PickDirSourceSnapshot =
    PickDirSourceSnapshot(sourceSide, sources.toList())

/** 目录选择确认结果：目标目录取确认时当前窗格，源快照取操作发起时。 */
internal data class PickDirSelection(
    val purpose: PickDirPurpose,
    val sourceSide: PaneSide,
    val sources: List<VfsUri>,
    val destDir: VfsUri,
)

/** 纯函数用于锁定“浏览后仍保留原源”的快照语义。 */
internal fun pickDirSelection(
    purpose: PickDirPurpose,
    sourceSide: PaneSide,
    sources: List<VfsUri>,
    destDir: VfsUri,
): PickDirSelection = PickDirSelection(purpose, sourceSide, sources.toList(), destDir)

/**
 * 浏览模式（复刻 MT 的「单列 / 双列 / 自动切换」，文案 `0x7f1101fb/1fc/1fd/1fe`）。
 *  - [AUTO]：窄屏单列、宽屏双列（由界面按屏宽判定，见 `DualPaneScreen`）
 *  - [SINGLE] / [DUAL]：强制单列 / 强制双列
 */
enum class BrowseMode(val label: String) {
    AUTO("自动切换"),
    SINGLE("单列"),
    DUAL("双列"),
    ;

    companion object {
        /** 自动切换：≥ 600dp 认为宽屏（MT 的平板/横屏阈值） */
        fun autoFor(wideEnough: Boolean): BrowseMode = if (wideEnough) DUAL else SINGLE
    }
}

/**
 * MT 动作菜单的跨窗格标签：**箭头始终指向另一窗格**（源在左窗格 → `复制 ->`；源在右窗格 → `<- 复制`）。
 * 对应 MT 截图：两个箭头在左侧选中时向右，在右侧选中时向左。
 */
fun crossPaneLabel(base: String, from: PaneSide): String =
    if (from == PaneSide.LEFT) "$base ->" else "<- $base"

/**
 * 「长按动作菜单」的目标项（见 v1.9.1 的回归说明）。
 *
 * MT 语义：长按 = 弹**这一项**的二级菜单（不改选择）。于是：
 *  - 按下的项在当前选择集里 → 动作作用于**整个选择集**（与顶栏动作条同一套语义）；
 *  - 按下的项不在选择集里（或根本没有选择）→ 动作只作用于**这一项**。
 *
 * ⚠️ 必须显式把「目标项」传给下游，不能让它们退化成 `BrowserController.targetSources()`：
 * 后者在**没有选择**时会返回**整个目录**的内容 —— v1.9.0 把「长按不再设选择」改掉之后，
 * 「长按 A → 删除 / 复制 / 移动 / 压缩 / 加入剪贴板」一度变成对整个目录操作（v1.9.1 修复）。
 */
internal fun menuTargets(selection: List<FileMetadata>, pressed: FileMetadata): List<FileMetadata> =
    if (selection.any { it.uri == pressed.uri }) selection else listOf(pressed)

/**
 * 「重命名」入口的分流结果。
 *
 * 三个入口（顶栏动作条 / 长按菜单 / 多选底栏）必须走同一套判定，否则很快就会出现
 * 「顶栏能批量、长按只改一个」「压缩包内多选只改第一项」这类行为漂移。
 */
internal sealed interface RenameDispatch {
    /** 多选 → 批量重命名（表达式对话框） */
    data class Batch(val items: List<FileMetadata>) : RenameDispatch
    /** 压缩包内单选 → 包内重命名（改完整路径 = 可移动） */
    data class InsideArchive(val item: FileMetadata) : RenameDispatch
    /** 普通单选 → 单项重命名 */
    data class Single(val item: FileMetadata) : RenameDispatch
    /** 没有任何目标（选择集与列表脱节的极端情况）→ 什么都不做，绝不 `first()` */
    data object None : RenameDispatch
}

/**
 * 重命名入口分流（纯函数）。
 *
 * 顺序有意为之：**多选优先于压缩包判断**。旧实现先判 `scheme == "archive"`，
 * 于是在压缩包里多选后点「重命名」只改了长按的那一项，其余静默不动 —— 用户观感就是
 * 「批量重命名用不了」。多选时压缩包走整包一次重写（见 `renameBatchInsideArchive`）。
 */
internal fun renameDispatchFor(items: List<FileMetadata>, inArchive: Boolean): RenameDispatch = when {
    items.size > 1 -> RenameDispatch.Batch(items)
    items.isEmpty() -> RenameDispatch.None
    inArchive -> RenameDispatch.InsideArchive(items.first())
    else -> RenameDispatch.Single(items.first())
}

/**
 * 「显式目标优先」的取源（F7/F8 的口径固化）。
 *
 * 长按菜单等入口传入的显式目标**必须端到端生效**：[override] 非 null（即使是空列表）一律以它为准，
 * 绝不回退；只有 null 才用 [fallback]（选择集 / 当前目录）。
 * v1.9.1 的教训：`overrideSources` 参数加了、函数体忘了用 → 静默对整个目录操作。
 */
internal fun explicitTargets(override: List<VfsUri>?, fallback: () -> List<VfsUri>): List<VfsUri> =
    override ?: fallback()

/** 压缩入口的目标解析结果（见 [planCompressTargets]）。 */
internal data class CompressPlan(val sources: List<VfsUri>, val name: String)

/**
 * 压缩入口的取源与命名（纯函数 → 可直接回归 F7）：
 *  - 显式目标优先（同 [explicitTargets]）——「长按这一项 → 压缩」必须只压这一项；
 *  - 命名：用户填的名字优先；否则按源自动命名（单文件 = 主名、多项 = archive），并补格式后缀。
 * 返回 null = 没有任何可压缩的项（调用方给出提示，而不是静默改压整个目录）。
 */
internal fun planCompressTargets(
    overrideSources: List<VfsUri>?,
    fallbackSources: List<VfsUri>,
    fileName: String?,
    formatExt: String,
): CompressPlan? {
    val sources = overrideSources ?: fallbackSources
    if (sources.isEmpty()) return null
    // 文件名输入框是「文件名」不是「路径」：用户误贴 / 输入 `../../x` 时不能让它穿出当前目录
    val base = sanitizeArchiveFileName(fileName)
        ?: com.u707t.panelfm.core.vfs.archive.ArchiveCompressor.zipNameFor(sources).removeSuffix(".zip")
    val name = if (base.endsWith(".$formatExt")) base else "$base.$formatExt"
    return CompressPlan(sources, name)
}

/**
 * 压缩文件名只保留单段叶子名：
 *  - `a/b.zip` / `a\\b.zip` → `b.zip`（误贴路径不会把文件写到别的目录）
 *  - `.` / `..` / 空 → null（调用方回退自动命名）
 */
internal fun sanitizeArchiveFileName(raw: String?): String? {
    val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val leaf = text.substringAfterLast('/').substringAfterLast('\\').trim()
    if (leaf.isEmpty() || leaf == "." || leaf == "..") return null
    return leaf
}

/**
 * 「解压到文件夹…」输入框的路径解析（F10）。
 *
 *  - 留空 / 与当前目录相同 → null（保持原「选择当前目录」模式：默认值不改行为）；
 *  - 否则返回规范化的绝对路径（不以 / 开头自动补 /，末尾多余 / 去掉）。
 *
 * 解析结果由调用方转换 VfsUri（相对锚点 = 当前存储 / 压缩包宿主存储）。
 */
internal fun typedExtractPath(customPath: String?, currentPath: String): String? {
    val raw = customPath?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    // 段级归一化：`.` 丢弃、`..` 回退上一段（到根为止）。不能让 `../x` 拼成 `/../x` 后由
    // 文件系统解析到目标目录之外（解压目标同样必须留在存储根内）。
    val segments = ArrayDeque<String>()
    raw.replace('\\', '/').split('/').forEach { seg ->
        when (seg) {
            "", "." -> Unit
            ".." -> if (segments.isNotEmpty()) segments.removeLast()
            else -> segments.addLast(seg)
        }
    }
    val norm = "/" + segments.joinToString("/")
    val current = currentPath.trimEnd('/').ifEmpty { "/" }
    return if (norm == current) null else norm
}

/** 状态提示里像"出错"的措辞：这类消息显示更久（审计 U9）。 */
private val STATUS_ERROR_HINTS = listOf("失败", "错误", "异常", "无法", "⚠️")

/**
 * 把「搜索关键字 + 类型过滤」应用到一份目录列表上（纯函数，便于单测）。
 *
 * 抽成纯函数的原因：条件变化时**只重算内存里的列表**，不再向服务器重拉目录
 * （见 [PaneState.unfilteredItems]）。规则与 load() 里的完全一致，不允许两处各写一份。
 */
internal fun applyPaneFilter(
    source: List<FileMetadata>,
    search: String,
    filterKind: String?,
): List<FileMetadata> {
    // 规则只编译一次：旧实现逐条调用 matches()，通配 / 正则条件下每个文件名都现编译一次正则
    val bySearch = if (search.isBlank()) source else {
        val matcher = com.u707t.panelfm.core.common.FileSearch.compile(search)
        source.filter { matcher.matches(it.name) }
    }
    if (filterKind == null) return bySearch
    return bySearch.filter {
        it.isDirectory || it.extension.isEmpty() ||
            com.u707t.panelfm.core.common.MimeTypes.kindOf(it.extension).name == filterKind
    }
}

/** 一条状态提示该显示多久（纯函数，便于单测）：错误类 6s、普通 2.6s。 */
internal fun statusDurationMs(message: String): Long =
    if (STATUS_ERROR_HINTS.any { message.contains(it) }) 6_000L else 2_600L

/**
 * 状态提示队列里的一条消息。
 *
 * [id] 是**唯一身份**，不是文案：界面按它判断「是不是换了一条」。
 * 用文案当 key 会漏掉「连续两条一模一样的消息」——第一条消费掉之后第二条文案没变，
 * 计时用的 effect 不会重启，于是永远停在屏幕上，只能手点「知道了」。
 */
data class StatusMessage(val id: Long, val text: String)

/** 状态提示最多堆积多少条（长时间操作刷屏时丢最老的，保留最新的错误）。 */
internal const val STATUS_QUEUE_LIMIT = 8

/** 追加一条状态提示（纯函数，便于单测）。 */
internal fun statusQueuePush(
    queue: List<StatusMessage>,
    message: StatusMessage,
    capacity: Int = STATUS_QUEUE_LIMIT,
): List<StatusMessage> = (queue + message).takeLast(capacity)

/**
 * 消费队首（纯函数，便于单测）。
 *
 * [id] 必须匹配当前队首：内置计时器与用户点击「知道了」几乎同时到达时，
 * 晚到的那一次不能把**下一条**也一起吃掉（旧实现无条件 `drop(1)` 就会）。
 */
internal fun statusQueueConsume(queue: List<StatusMessage>, id: Long): List<StatusMessage> =
    if (queue.firstOrNull()?.id == id) queue.drop(1) else queue

/**
 * 目标空间不足时的待确认请求。
 *
 * [needBytes] 是**已知文件大小之和**（不含目录）；[freeBytes] 是 `Vfs.space()` 的可用空间。
 * 确认后原样入队 —— 这里不改请求本身，只是把「必失败」提前成一次选择。
 */
data class SpaceWarning(
    val request: TransferRequest,
    val needBytes: Long,
    val freeBytes: Long,
    val clipboardRevision: Long? = null,
    /** 发起侧窗格：用户选「仍然继续」时据此清掉那一侧的选择集（null = 不处理选择集）。 */
    val side: PaneSide? = null,
)
