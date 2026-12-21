package com.u707t.panelfm.ui.browser

import com.u707t.panelfm.core.common.FileSearch
import com.u707t.panelfm.core.vfs.FileMetadata
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

// ================================================================================================
// 搜索状态（应用级，随 [BrowserController] 存活；审计 🟡「搜索作业随页面销毁而中断」）
//
// 旧实现把搜索作业与结果挂在 DualPaneScreen 的组合作用域上：
//  - `ds = remember { BrowserDialogsState() }` 里的 `searchJob` 用 `rememberCoroutineScope()` 启动；
//  - 打开预览 / 编辑器 / 主页会把 DualPaneScreen 移出组合 → 协程被取消、结果随 `remember` 丢失；
//  - 于是「搜索继续中，可从 ⋮ → 搜索结果 重新打开」是句空承诺：返回后 `searchResults` 已经是 null，
//    菜单里那一行根本不出现。
// 现在：作业跑在 `container.scope`（进程级），结果与进度放在本类里，对话框只负责「发起 / 停止 / 展示」。
//
// ⚠️ 本文件刻意不 import Compose：它只持有 StateFlow，方便纯 JVM 单测与人工核对状态机。
// ================================================================================================

/**
 * 「搜索结果到达上限，继续吗？」的等待位。
 *
 * [gate] 由搜索协程 await：对话框点「继续搜索」→ complete(true)；点「停止」/ 关闭 / 被新搜索顶掉 →
 * complete(false)。放在控制器里而不是 Compose state，是因为这个挂起可能横跨页面的销毁与重建。
 */
internal class SearchAsk(val count: Int, internal val gate: CompletableDeferred<Boolean>)

/**
 * 搜索的**应用级**状态容器。
 *
 * 三处显示条数（结果对话框 / ⋮ 菜单 / 提示文案）统一读 [visible]，避免「菜单说 120 条、点开只有 3 行」
 * （细化关键字只影响显示，不影响原始结果 [results]）。
 */
internal class BrowserSearchStore(private val scope: CoroutineScope) {

    /** 原始结果（未细化）。null = 没有搜索结果（也用于「清除搜索」后释放内存）。 */
    val results = MutableStateFlow<List<FileMetadata>?>(null)

    /** 「在当前结果中搜索」的细化关键字（**替换**语义，与旧实现一致）。 */
    val refineQuery = MutableStateFlow("")

    /** 搜索是否还在跑（决定对话框按钮文案 / 停止按钮 / 返回浏览页时的提示）。 */
    val searching = MutableStateFlow(false)

    /** 是否被用户「停止」（含达到数量上限自动停）：结果对话框据此显示「已停止」。 */
    val stopped = MutableStateFlow(false)

    val failedDirs = MutableStateFlow(0)
    val contentFailures = MutableStateFlow(0)

    /** 本次搜索的起点路径（结果行显示相对路径用）。 */
    val rootPath = MutableStateFlow<String?>(null)

    /** 最近一次发起的查询词（历史回填 / 重新发起用）。 */
    val query = MutableStateFlow("")

    /** 搜索失败的原因（界面可据此提示；成功收尾时清空）。 */
    val error = MutableStateFlow<String?>(null)

    /** 等待用户回答「到达上限，继续吗？」；null = 没有在等。 */
    val ask = MutableStateFlow<SearchAsk?>(null)

    /** 当前搜索作业；新搜索 / 停止会从主线程取消它。 */
    @Volatile
    var job: Job? = null

    /**
     * 代次：旧协程被取消后仍会跑完 catch 块的几行，只有当前代次允许写状态。
     *
     * `@Volatile`：`isCancelled` 在内容搜索的 IO 线程上读它，「停止」必须立刻可见。
     */
    @Volatile
    var generation: Int = 0

    /**
     * **显示用**结果（= 原始结果按 [refineQuery] 派生过滤后的列表）。
     *
     * 三处计数（结果对话框、⋮ 菜单、提示文案）都读它 —— 同源，不会互相打架。
     * 用 Eagerly 常驻：搜索结果要在页面销毁/重建后继续可读，不能被 collect 生命周期影响。
     */
    val visible: StateFlow<List<FileMetadata>?> =
        combine(results, refineQuery) { items, refine ->
            refineResults(
                items = items,
                query = refine,
                nameOf = { item -> item.name },
                matches = { name, q -> FileSearch.matches(name, q) },
            )
        }.stateIn(scope, SharingStarted.Eagerly, null)
}
