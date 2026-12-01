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
 */
internal fun BrowserController.persistTabs(side: PaneSide) {
    if (!container.settings.value.restoreTabs) return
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
        runCatching { container.tabSessionDao.replacePane(side.persistName(), sessions) }
            .onFailure { Logx.w("Browser", "persist tabs failed: ${it.message}") }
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
    runCatching { container.tabSessionDao.replacePane(side.persistName(), sessions) }
        .onFailure { Logx.w("Browser", "persist tabs (sync) failed: ${it.message}") }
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
 */
internal suspend fun BrowserController.restoreTabs(side: PaneSide): List<PaneTab>? {
    if (!container.settings.value.restoreTabs) return null
    val sessions = runCatching { container.tabSessionDao.tabsOf(side.persistName()) }.getOrDefault(emptyList())
    if (sessions.isEmpty()) return null
    val restored = ArrayList<PaneTab>(sessions.size)
    for (session in sessions.sortedBy { it.tabIndex }) {
        val tab = restoredTabOf(session) ?: continue
        restored += tab
    }
    return restored.ifEmpty { null }
}

/**
 * 把一条持久化的记录还原成可用标签（不可达返回 null）。
 *
 * 与 `restoredTab(raw: String?)` 的区别：这里已经有一个 [VfsUri]，
 * 且要保留库里存的 `connectionId` —— 同主机多账号（`?c=` 隔离）的标签
 * 如果在恢复时丢掉连接号，会落到「另一个账号的会话」上，看到的是别人的目录。
 */
private suspend fun BrowserController.restoredTabOf(session: TabSession): PaneTab? = try {
    val reachable = restoreReachableUri(session.uri)
    val vfs = container.locator.find(reachable) ?: return null
    if (!kotlinx.coroutines.withContext(container.dispatchers.vfs) { vfs.stat(reachable).isDirectory }) return null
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
