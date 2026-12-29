package com.u707t.panelfm.ui.browser

// ================================================================================================
// 窗格纯逻辑（只吃字符串，无 Android / 无 VFS 实现依赖）——便于纯 JVM 单测（BrowserPureLogicTest）。
//
// 为什么单独一个文件：这些判定以前内联在 controller extension 里，而
//  - `BrowserControllerArchive.kt` 拖着 AppContainer（Android）与 ArchiveVfs（junrar / commons-compress），
//  - `BrowserControllerNav.kt` 拖着 AppContainer，
// 两者都进不了 `.panelfm-tools` 的纯 JVM 编译列表 —— 于是「删错条目 / 清空列表」这类
// 数据级事故只能靠实机肉眼验证。抽成字符串纯函数后可以被真实单测钉住。
// ================================================================================================

/**
 * `archive://<kind>/<encoded host>!/<inner>` → `<inner>`（首尾 `/` 已去掉）。
 *
 * 与 [com.u707t.panelfm.core.vfs.archive.ArchiveVfs.parseInner] **同一规则**（`!/` 是宿主与包内路径的分隔符）；
 * 分隔约定若变化两处要一起改，`BrowserPureLogicTest` 里固定了当前的期望值。
 */
internal fun archiveInnerPathOf(path: String): String {
    val idx = path.indexOf("!/")
    return if (idx < 0) "" else path.substring(idx + 2).trim('/')
}

/**
 * 包内**条目自身**的完整条目名（= ZIP entry name，如 `a/file.txt`）。
 *
 * 关键约定：只依赖条目自己的 URI。旧实现在执行那一刻用「当前窗格路径 + item.name」拼条目名，
 * 而 `archiveEditor()` 里的 `container.openArchive()` 是 suspend（远程包源版本不可靠时会整包重下），
 * 这期间列表仍可点、可导航 —— 用户切到 `/b` 再删屏幕上选中的 `/a/file.txt`，就删成了 `/b/file.txt`。
 */
internal fun archiveEntryPathOf(itemUriPath: String): String = archiveInnerPathOf(itemUriPath)

/** `archive://…!/inner` 里宿主压缩包的编码串；不含 `!/` 的路径 → null */
internal fun archiveEncodedHostOf(path: String): String? {
    val idx = path.indexOf("!/")
    val raw = if (idx < 0) path.trimStart('/') else path.substring(0, idx).trimStart('/')
    return raw.ifEmpty { null }
}

/**
 * 两个窗格是否正在看**同一个目录**（同协议、同主机/桶、同路径、同连接身份）。
 *
 * 删除 / 重命名 / 新建这类直接改文件系统的操作只刷新发起侧时，另一侧会继续显示
 * 已经不存在的条目；调用方据此决定是否把另一侧也重载。连接号一侧未知时按同目录处理，
 * 与 [keepsListingOnLoadFailure] 的口径一致。
 */
internal fun samePaneDirectory(
    schemeA: String,
    authorityA: String,
    pathA: String,
    connectionA: Long?,
    schemeB: String,
    authorityB: String,
    pathB: String,
    connectionB: Long?,
): Boolean {
    if (schemeA != schemeB || authorityA != authorityB) return false
    if (pathA.trimEnd('/') != pathB.trimEnd('/')) return false
    if (connectionA != null && connectionB != null && connectionA != connectionB) return false
    return true
}

/**
 * 压缩包内写操作期间，窗格是否**仍停在发起时那个压缩包**上。
 *
 * 切出压缩包 / 切到另一个包 → false（写操作必须中止：继续按旧索引重写会把改动落到错的包上）。
 * 同一包内换目录 → true（条目路径已按条目自身 URI 推导，换目录不影响正确性）。
 */
internal fun sameArchiveLocation(
    schemeA: String, pathA: String,
    schemeB: String, pathB: String,
): Boolean {
    if (schemeA != "archive" || schemeB != "archive") return false
    val hostA = archiveEncodedHostOf(pathA) ?: return false
    return hostA == archiveEncodedHostOf(pathB)
}

/**
 * 这一次加载失败，要不要**保留**上一屏列表与选择集？
 *
 * 判据：失败的目录 == 列表里那批内容的目录（`PaneState.loadedUri`，两者都是
 * `VfsUris.stripped(uri).toString()` 口径）。
 *  - true（同一目录的刷新失败）：旧实现一律清空 → 一次网络抖动就把用户正在看的目录清成
 *    「空文件夹」并丢掉选择集；这里改为保留内容 + 一条可重试的非破坏性提示。
 *  - false（换了目录的加载失败）：旧目录的项留在新目录头上会误导操作（点一下删掉的是别处的东西），
 *    必须清空。
 *
 * 另外还要看**连接身份**：`VfsUris.stripped` 会把 `?c=` 一起去掉，同一 host + path 的两个账号
 * （同主机多账号隔离）路径串完全相同 —— 只比路径串就会把 A 账号的列表留在 B 账号的窗格里，
 * 而文件名往往一模一样（`/dav/x.txt`），点下去操作的是别人目录里的同名项。
 * 连接号有一侧未知（null）时按「同目录」处理：宁可保留也不要把正常刷新误判成换目录。
 */
internal fun keepsListingOnLoadFailure(
    loadedUri: String?,
    failedUriKey: String,
    loadedConnId: Long?,
    failedConnId: Long?,
): Boolean {
    if (loadedUri == null || loadedUri != failedUriKey) return false
    if (loadedConnId == null || failedConnId == null) return true
    return loadedConnId == failedConnId
}

/**
 * 库里记录的**原始** `tab_index` → 恢复出来的**紧凑列表**里的下标。
 *
 * 为什么必须映射：`restoreTabs` 会跳过不可达的标签（网络存储没连上 / 目录已删），
 * 恢复出来的列表是紧的，而库里存的是原始下标。旧实现直接 `coerceIn(0, lastIndex)`
 * 当紧凑下标用：3 个标签里第 0 个不可达 → 剩 2 项，库说 `active = 2` → 夹成 1，
 * 实际应停在原 `tab_index = 2` 那一个（= 紧凑下标 1 之外的另一条）。
 *
 * 语义：
 *  - 精确命中 → 该下标；
 *  - 记录的那一条本轮不可达 / 下标越界 → 取**仍存活的、原始下标不大于它的最后一条**
 *    （位置语义尽量贴近；越过末尾则落到最后一条）；
 *  - 全都比它大（记录的是已被删掉的最前面那条）→ 0；
 *  - [activeTabIndex] 为 null（老库 / 只走过不带活动下标的异步写）→ **-1**，
 *    由调用方回落到 DataStore 的值，而不是擅自当成第 0 个。
 */
internal fun resolveActiveIndex(survivingTabIndexes: List<Int>, activeTabIndex: Int?): Int {
    val target = activeTabIndex ?: return -1
    if (survivingTabIndexes.isEmpty()) return -1
    val atOrBefore = survivingTabIndexes.indexOfLast { it <= target }
    return if (atOrBefore >= 0) atOrBefore else 0
}

// ------------------------------------------------------------------------------------------------
// 复制 / 移动 / 粘贴：**先入队、再提示、再清选择**（审计 🟡1）
//
// 旧实现在三个入口（startCrossPane / enqueueWithinPane / pasteFromClipboard）都是
// 「先 showStatus("复制 N 项 → 目标") + clearSelection，再 enqueueChecked（异步）」：
// 引擎门禁（「仅 Wi-Fi 下传输」）或空间预检拒绝时，用户先看到「复制 3 项 → /sdcard/x」，
// 紧接着才看到「仅 Wi-Fi…已拒绝」，而选择集已经没了、任务列表里也没有任务 —— 提示自相矛盾，
// 用户还得重新选一遍。结论不能靠猜：只能等 enqueue 真正返回后再决定提示与清空。
// ------------------------------------------------------------------------------------------------

/** 一次「复制 / 移动 / 粘贴」入队尝试的结论；调用方据此决定提示什么、要不要清空选择集。 */
internal enum class EnqueueUiOutcome {
    /** 新建了任务（正常路径）。 */
    Queued,

    /** 并入正在跑 / 排队中的相同任务；入队层已提示「已合并」，这里不要再补一句。 */
    Merged,

    /** 引擎门禁拒绝（仅 Wi-Fi 策略等）；原因已由入队层给出。 */
    Rejected,

    /** 空间不足，已进「待确认」队列（确认框本身就是提示，任务还没建）。 */
    SpaceWarn,
}

/** 入队返回值 → UI 结论：[accepted] = 是否被接受，[merged] = 是否并入既有任务。 */
internal fun enqueueUiOutcome(accepted: Boolean, merged: Boolean): EnqueueUiOutcome = when {
    !accepted -> EnqueueUiOutcome.Rejected
    merged -> EnqueueUiOutcome.Merged
    else -> EnqueueUiOutcome.Queued
}

/**
 * 入队成功后要提示的那一句（如 `"复制 3 项 → /sdcard/x"`），**与旧文案同信息量**（数量 + 目标路径）。
 *
 * 其余三种结论一律不给文案：
 *  - [EnqueueUiOutcome.Rejected]：入队层已经弹过拒绝原因，再说「复制 N 项」自相矛盾；
 *  - [EnqueueUiOutcome.Merged]：入队层已经弹过「已合并到进行中的任务」，不能被这句盖掉；
 *  - [EnqueueUiOutcome.SpaceWarn]：空间不足确认框就是提示。
 */
internal fun enqueueStartedMessage(
    outcome: EnqueueUiOutcome,
    opText: String,
    count: Int,
    destPath: String,
): String? = if (outcome == EnqueueUiOutcome.Queued) "$opText $count 项 → $destPath" else null

/**
 * 这次入队之后要不要清空选择集。
 *
 * 只在真的被接受（新建或合并）时清：被拒绝 / 空间告警（用户还没确认、也可能选择取消）时
 * 必须保留 —— 否则用户对着空列表，还得把刚才那批文件重新选一遍。
 */
internal fun clearsSelectionAfterEnqueue(outcome: EnqueueUiOutcome): Boolean =
    outcome == EnqueueUiOutcome.Queued || outcome == EnqueueUiOutcome.Merged

// ------------------------------------------------------------------------------------------------
// 搜索结果的派生过滤（审计 🟡2）
// ------------------------------------------------------------------------------------------------

/**
 * 「在当前结果中搜索」的**派生**过滤：把细化关键字应用到任意一批结果上。
 *
 * 旧实现只对点确认那一刻的 `searchResults` 做一次 `filter`：搜索还没结束时，后续
 * `onPartial` / 最终快照会把结果整体换掉，细化条件当场失效（列表里冒出不符合关键字的条目）。
 * 改成「关键字存状态 + 每次写结果都过一遍这个函数」，条目与条件就永远一致。
 *
 * 语义边界（复核 🟡2）：每次都是对**全量**搜索结果筛一遍，关键字是**替换**而非累积 ——
 * 所以同一关键字重复应用是幂等的（同一批输入永远不会被筛两遍），「二次细化」等于换条件重筛。
 * UI 文案已按这个语义写（见 `BrowserDialogHost` 的 refine 提示）。
 *
 * @param items 原始结果；null = 还没有搜索结果（原样返回 null）
 * @param query 细化关键字；空白 = 不过滤（与目录过滤同口径：空白就是「不筛」）
 */
internal fun <T> refineResults(
    items: List<T>?,
    query: String,
    nameOf: (T) -> String,
    matches: (String, String) -> Boolean,
): List<T>? {
    if (items == null) return null
    if (query.isBlank()) return items
    return items.filter { matches(nameOf(it), query) }
}

// ------------------------------------------------------------------------------------------------
// 菜单文案 / 滚动记忆写回（审计 🔵3、🔵4）
// ------------------------------------------------------------------------------------------------

/**
 * 长按菜单「打开方式…」的文案：多选时这条动作只对**第一项**生效（菜单里是
 * `picked.firstOrNull()`），旧文案让用户以为整批都会问。多选时把限制写进文案
 * （比整条置灰更可用：至少第一项还能按用户意图打开）。
 *
 * ⚠️ **只改文案、不改行为**是刻意的：系统「打开方式」一次只能问一个文件，批量逐个弹
 * 选择器会打断用户，也不符合 MT 的行为。这属于产品口径而非缺陷 —— 复核时不要再把它
 * 当成「多选只对第一项生效」的 bug 反复提；要改就先改产品定义。
 */
internal fun openWithMenuLabel(count: Int): String =
    if (count > 1) "打开方式（仅第一项）…" else "打开方式…"

/**
 * 过滤 / 目录内搜索期间要不要把列表位置写回滚动记忆。
 *
 * 过滤中 `items` 只是 `unfilteredItems` 的一个子集，`LazyListState` 的下标是**过滤后**的下标：
 * 写回去等于把「目录里第 20 行」记成「过滤结果第 0 行」，清掉过滤后再回来就永远停在顶部。
 * 过滤期间暂停写回，保留过滤前那次真实位置。
 */
internal fun shouldWriteScrollMemory(filtered: Boolean): Boolean = !filtered

// ------------------------------------------------------------------------------------------------
// 删除结果文案（回收站 / 直删 / 远端；审计 🟡：空间不足不能只报「已移入回收站 0 项」）
// ------------------------------------------------------------------------------------------------

/**
 * `deleteSelected` 的收尾文案（纯函数，单测钉住「每种失败原因都要能被看见」）。
 *
 * 优先级从「用户必须知道的拒绝」到「日常成功」：
 *  1. 归属守卫拒绝（删了回收站目录本身 / 祖先 / 内部项）—— 最危险，必须解释；
 *  2. 源清理不完整（副本可还原，但原处仍有残留）；
 *  3. **空间不足**（跨卷搬入回收站前的预检把这条跳过了）—— 旧实现落到
 *     「已移入回收站 0 项（可还原）」，用户既不知道原因、也不知道是哪一项；
 *  4. 极速删除 / 全部进回收站 / 远端直删 / 混合。
 */
internal fun trashDeleteSummary(
    trashed: Int,
    trashRejected: Int,
    trashCleanupFailed: Int,
    trashNoSpace: Int,
    noSpaceReason: String?,
    fastDelete: Boolean,
    remoteOnlyCount: Int,
    sourceCount: Int,
): String = when {
    trashRejected > 0 ->
        "已移入回收站 $trashed 项；$trashRejected 项没有移动：它们包含回收站目录（或位于回收站里），请在回收站页里还原或彻底删除"
    trashCleanupFailed > 0 ->
        "回收站已保留 $trashed 项完整副本；另有 $trashCleanupFailed 项源清理不完整（原处可能仍有剩余内容）"
    trashNoSpace > 0 ->
        "已移入回收站 $trashed 项（$trashNoSpace 项未能移动：${noSpaceReason ?: "回收站所在卷空间不足"}）"
    fastDelete -> "已极速删除 $sourceCount 项"
    remoteOnlyCount == 0 -> "已移入回收站 $trashed 项（可还原）"
    trashed == 0 -> "已删除 $remoteOnlyCount 项"
    else -> "已删除 $sourceCount 项（其中 $trashed 项移入回收站）"
}

// ------------------------------------------------------------------------------------------------
// 搜索的可见性 / 提示文案（审计 🟡「搜索随页面销毁而中断」的配套判定）
//
// 这些函数只吃「有没有结果 / 还在搜吗 / 对话框开着吗」，把「返回浏览页后该看到什么」钉死：
//  - 还在搜 → 提示「搜索继续中（已找到 N 条）」，并且**不再自动弹窗**（用户是被打断离开的）；
//  - 已完成 → ⋮ 菜单里「搜索结果」必须能重新打开（旧实现返回后结果已丢，那一行根本不出现）。
// ------------------------------------------------------------------------------------------------

/**
 * ⋮ 菜单里「搜索结果」这一行要不要出现。
 *
 * 有结果就该能重开（不管是不是刚被收起）；结果对话框正开着时不用再给入口。
 */
internal fun searchMenuVisible(hasResults: Boolean, dialogOpen: Boolean): Boolean =
    hasResults && !dialogOpen

/** ⋮ 菜单里那一行的文案：条数与结果对话框 / 提示文案**同源**（都来自细化后的显示列表）。 */
internal fun searchMenuLabel(count: Int, searching: Boolean): String =
    "搜索结果（$count）" + if (searching) " · 搜索中" else ""

/** 返回浏览页时提示「还在搜」；条数与菜单 / 对话框同源。 */
internal fun searchRunningNotice(count: Int): String =
    "搜索继续中（已找到 $count 条）：可从 ⋮ →「搜索结果」重新打开"

/** 搜索结束（或返回时发现已经结束）且结果对话框没开着时的提示。 */
internal fun searchFinishedNotice(count: Int): String =
    "搜索完成：$count 条（可从 ⋮ →「搜索结果」查看）"

/**
 * 达到上限 / 数量过多时的强制提示；null = 不用提示。
 *
 * [count] 用**原始**命中数（这条说的就是「撞到引擎上限」，与「当前显示多少行」无关）。
 */
internal fun searchCapNotice(capped: Boolean, stopped: Boolean, count: Int): String? = when {
    capped -> "搜索结果达到上限（$count 条），请缩小搜索范围"
    stopped && count >= 300 -> "搜索结果数量过多，已停止搜索"
    else -> null
}


/**
 * 搜索作业收尾时能否把结果写回状态。
 *
 * [captured] = 作业启动时捕获的代次，[current] = 此刻的代次。
 *
 * 每一次「新搜索 / 停止 / 清除搜索」都必须推进代次 —— **清除也要无条件推进**：
 * 存在一个收尾窗口（作业已把 `searching` 置 false、但结果还没写回），此时点「清除搜索」
 * 若只在 `searching == true` 时推进代次，这次写回就会把已清除的结果**复活**（审计 R9）。
 */
internal fun searchWriteAllowed(captured: Int, current: Int): Boolean = captured == current
