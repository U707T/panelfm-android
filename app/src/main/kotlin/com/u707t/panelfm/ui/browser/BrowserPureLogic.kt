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
