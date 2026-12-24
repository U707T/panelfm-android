package com.u707t.panelfm.ui.browser

// ================================================================================================
// BrowserController 拆分（extension）：标签页持久化（v2.7.0）
//
// 旧行为：只把两个窗格的**当前路径**写进 DataStore（`last_left` / `last_right`），
// 多标签页重启即丢 —— 开 5 个标签（本地 + 两个 SFTP + 一个压缩包）回来只剩 1 个。
// `tab_session` 表在 v1 就建好了，但全仓零引用。
//
// 现在：每次「切标签 / 开标签 / 关标签 / 导航后稳定」都把该窗格的**全部标签**落一次库，
// 冷启动按 pane 读回来重建。写入是低频的（不像滚动位置那样每帧变），因此直接写库没问题。
// ================================================================================================

import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.data.TabSession
import kotlinx.coroutines.launch

/** 标签页持久化的 pane 名（与 `tab_session.pane` 列一致）。 */
internal fun PaneSide.persistName(): String = if (this == PaneSide.LEFT) "LEFT" else "RIGHT"

/**
 * 把某个窗格的全部标签页落库（整组覆盖）。
 *
 * 滚动位置取控制器内存里的 [BrowserController.recallScroll]：它已经是「目录 → 列表下标」
 * 的映射，退出时落一次就够，不需要在每次滚动时写库。
 * 读侧见 [restoredTabOf]：冷启动会把它写回同一张表（🟣4 之前只写不读，等于死数据）。
 */
internal fun BrowserController.persistTabs(side: PaneSide) {
    if (!container.settings.value.restoreTabs) return
    // 第 2 项：恢复完成前不写「默认根」会话 —— 冷启动时窗格还停在默认根目录，
    // 这时候落库 = 用默认根整组覆盖用户原来的标签组（慢远端冷启动最容易撞上）。
    // 用户已经自己导航过的那一侧例外（见 canPersistSession）：那是真实操作，应当落下。
    if (!canPersistSession(side)) {
        Logx.d("Browser", "persist tabs skipped: sessions not restored yet")
        return
    }
    val pane = pane(side)
    val sessions = pane.tabs.mapIndexed { index, tab ->
        TabSession(
            pane = side.persistName(),
            tabIndex = index,
            uri = tab.uri,
            connectionId = tab.connectionId,
            // 滚动位置取内存里那张「目录 → 列表下标」的表（ScrollMemory.Entry.index）
            scrollIndex = recallScroll(side, tab.uri)?.index ?: 0,
            updatedAt = System.currentTimeMillis(),
        )
    }
    container.scope.launch {
        // 排队期间恢复段完成、而这一侧从未被导航过：快照是「恢复前的默认根」，作废
        // （能在上面通过门禁、又没导航过的快照不存在，这里只是把代次语义写清楚）
        if (!canPersistSession(side)) return@launch
        runCatching {
            // 🔵4/🔵6 收口：标签组与「哪一个是活动标签」在**同一事务**里落库
            // （旧实现只写标签行，活动下标另存 DataStore，两步之间有窗口 → 冷启动停错标签）
            container.tabSessionDao.savePane(
                pane = side.persistName(),
                tabs = sessions,
                activeIndex = pane.activeTab,
            )
        }.onFailure { Logx.w("Browser", "persist tabs failed: ${it.message}") }
    }
}

/**
 * 同步版本：立刻把某个窗格的标签页写库（v2.7.0）。
 *
 * 为什么需要它：`onStop` 之后进程随时可能被杀，而 [persistTabs] 是
 * `scope.launch { launch { … } }` 两层异步 —— 那两次调度在后台回收前几乎肯定跑不完，
 * 「恢复上次的标签页」在「切后台再被回收」这条最常见路径上会丢最后一次改动。
 *
 * 只写一个窗格一次小事务（几行），主线程开销可接受；其它调用点仍用异步版。
 */
internal fun BrowserController.persistTabsNow(side: PaneSide) {
    if (!container.settings.value.restoreTabs) return
    // 第 2 项：`onStop` 的同步落库同样受恢复门禁约束。
    // 慢远端冷启动时「恢复未完成就切后台」是最常见的一条路径：没有这道门禁时，
    // `savePane` 的整组覆盖会把用户原来的标签组删成默认根目录。
    if (!canPersistSession(side)) {
        Logx.d("Browser", "persist tabs (sync) skipped: sessions not restored yet")
        return
    }
    val pane = pane(side)
    val sessions = pane.tabs.mapIndexed { index, tab ->
        TabSession(
            pane = side.persistName(),
            tabIndex = index,
            uri = tab.uri,
            connectionId = tab.connectionId,
            scrollIndex = recallScroll(side, tab.uri)?.index ?: 0,
            updatedAt = System.currentTimeMillis(),
        )
    }
    runCatching {
        // 同步落库同样带活动下标：`onStop` 之后进程随时被杀，标签组与活动标签必须一次写全
        // （旧实现只写标签行，活动下标留给 DataStore 的另一条异步写入 → 冷启动停错标签）
        container.tabSessionDao.savePane(
            pane = side.persistName(),
            tabs = sessions,
            activeIndex = pane.activeTab,
        )
    }.onFailure { Logx.w("Browser", "persist tabs (sync) failed: ${it.message}") }
}

/**
 * 冷启动读回某个窗格的标签页。
 *
 * 返回 null = 没有可恢复的（首次安装 / 用户关掉了「恢复上次的标签页」/ 数据被清），
 * 调用方按旧逻辑回落到「上次路径」或默认根目录。
 *
 * 每个标签都要**确认目录可达**（与 [BrowserController.restoredTab] 同口径）：
 * 直接信任库里的 URI 会在网络存储没连上时把窗格卡在一个永远报错的目录上。
 * 可达性检查放在 IO 上（远端 = 一次往返），全部失败时返回 null。
 *
 * 活动标签下标的口径（v8 · 审计 🔵6）：**库里优先**（`is_active`），
 * 老库 / 只走了异步 `replacePane` 时 `activeIndexOf` 返回 null → 回落 [savedActive]
 * （调用方给的 DataStore 值；传 -1 则这里自己读 `PrefsStore.activeTabs()`）。
 *
 * ⚠️ 库里的值是**原始 `tab_index`**，而这里返回的列表是「跳过不可达标签后的紧凑列表」，
 * 两者必须用 [resolveActiveIndex] 映射，不能直接 `coerceIn`（会停到错的标签上）。
 */
internal suspend fun BrowserController.restoreTabsDetailed(side: PaneSide, savedActive: Int = -1): RestoredTabs? {
    if (!container.settings.value.restoreTabs) return null
    val sessions = runCatching { container.tabSessionDao.tabsOf(side.persistName()) }.getOrDefault(emptyList())
    if (sessions.isEmpty()) return null
    val restored = ArrayList<PaneTab>(sessions.size)
    // 与 `restored` 平行：每个存活标签在库里的原始 tab_index（映射活动下标用）
    val survivingIndexes = ArrayList<Int>(sessions.size)
    for (session in sessions.sortedBy { it.tabIndex }) {
        val tab = restoredTabOf(side, session) ?: continue
        restored += tab
        survivingIndexes += session.tabIndex
    }
    if (restored.isEmpty()) return null
    val fromDb = runCatching { container.tabSessionDao.activeIndexOf(side.persistName()) }.getOrNull()
    val mapped = resolveActiveIndex(survivingIndexes, fromDb)
    val fallback = if (savedActive >= 0) savedActive else activeTabFromPrefs(side)
    val active = if (mapped >= 0) mapped else fallback.coerceIn(0, restored.lastIndex)
    return RestoredTabs(restored, active)
}

/** 兼容只关心标签列表的调用点（活动下标见 [restoreTabsDetailed]） */
internal suspend fun BrowserController.restoreTabs(side: PaneSide): List<PaneTab>? =
    restoreTabsDetailed(side)?.tabs

/** DataStore 里存的活动标签下标（老库的回退来源；读失败按第 0 个） */
private suspend fun BrowserController.activeTabFromPrefs(side: PaneSide): Int = runCatching {
    val (left, right) = container.prefs.activeTabs()
    if (side == PaneSide.LEFT) left else right
}.getOrDefault(0)

/** 一组恢复出来的标签 + 冷启动应停在哪个下标上（🔵4/🔵6 收口） */
internal data class RestoredTabs(val tabs: List<PaneTab>, val activeIndex: Int)

/**
 * 把一条持久化的记录还原成可用标签（不可达返回 null）。
 *
 * 与 `restoredTab(raw: String?)` 的区别：这里已经有一个 [VfsUri]，
 * 且要保留库里存的 `connectionId` —— 同主机多账号（`?c=` 隔离）的标签
 * 如果在恢复时丢掉连接号，会落到「另一个账号的会话」上，看到的是别人的目录。
 *
 * 🟣4：[scrollIndex] 以前只写不读（`PaneView` 只查内存里的 `ScrollMemory`）——
 * 冷启动恢复出来的标签永远停在顶部，库里那一列等于死数据。确认目录可达后把它写回
 * 内存表（key 口径与 `rememberScroll` 一致：去连接参数的 uri 字符串），
 * 首次加载时 `PaneView` 的恢复逻辑就会把它当成「上次停在这里」。
 */
private suspend fun BrowserController.restoredTabOf(side: PaneSide, session: TabSession): PaneTab? = try {
    val reachable = restoreReachableUri(session.uri)
    val vfs = container.locator.find(reachable) ?: return null
    if (!kotlinx.coroutines.withContext(container.dispatchers.vfs) { vfs.stat(reachable).isDirectory }) return null
    // 目录确认可达之后才记位置（不可达的标签会被跳过，别把它的位置留给同名路径）
    rememberScroll(side, reachable, session.scrollIndex, 0)
    val label = if (reachable.scheme == "local" && reachable.authority == "emulated") "内部存储"
    else container.connectionForUri(reachable)?.name ?: reachable.authority
    // atHistoricalLocation 会按 URI 反查连接；库里存了连接号时以库为准（同主机多账号的边界）
    PaneTab(reachable, connectionId = session.connectionId, label = label)
        .atHistoricalLocation(reachable, container::connectionForUri)
        .let { if (session.connectionId != null) it.copy(connectionId = session.connectionId) else it }
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (e: Exception) {
    Logx.w("Browser", "restore tab unavailable: ${e.message}")
    null
}
