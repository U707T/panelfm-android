package com.u707t.panelfm.ui.browser

// ================================================================================================
// 搜索的发起 / 停止 / 清除（应用级作业编排；审计 🟡「搜索作业随页面销毁而中断」）
//
// 这些函数以前内联在 `BrowserDialogHost` 的组合作用域里（`scope.launch { ... }` + Compose state），
// 页面一被移出组合（打开预览 / 编辑器 / 主页）整段就没了。现在：
//  - 作业跑在 `container.scope`，离开页面**不会**取消搜索；
//  - 新旧代次靠 `search.generation` 隔离（旧协程收尾不许覆盖新状态）；
//  - 对话框只负责「发起 / 停止 / 展示」，不再自己做并发控制。
// ================================================================================================

import com.u707t.panelfm.core.common.FileSearch
import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.vfs.VfsException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch

/**
 * 发起一次搜索（树内递归 / 内容搜索都走这里）。
 *
 * 与旧实现一致的两处短路：**非递归 + 无大小条件**时，名字搜索 / 正则搜索等价于目录内过滤
 * （[setSearch]），不启动后台作业。
 *
 * 新搜索会取消旧作业、清空结果；「停止」是另一条路（[stopSearch]），它会保留已有结果。
 *
 * @return **true = 真的起了后台作业**。两条短路（正则写错 / 非递归且无大小 → 目录内过滤）返回 false，
 *   调用方据此决定要不要打开结果对话框 —— 否则会把上一次的结果与 rootPath 当成这次的结果弹出来
 *   （还会盖掉「正则表达式有误」的提示）。
 */
internal fun BrowserController.startSearch(
    side: PaneSide,
    query: String,
    field: SearchField,
    recursive: Boolean,
    minSize: Long,
    maxSize: Long,
): Boolean {
    val hasSizeFilter = minSize >= 0 || maxSize >= 0
    // MT 0x7f110602「正则表达式有误」：写错的正则不再静默（旧实现会全命中 / 全不匹配）
    val regexInvalid = field == SearchField.REGEX && FileSearch.regexError("/$query")
    when {
        regexInvalid -> {
            showStatus("正则表达式有误")
            return false
        }
        !recursive && !hasSizeFilter && field == SearchField.NAME -> {
            setSearch(side, query)
            return false
        }
        !recursive && !hasSizeFilter && field == SearchField.REGEX -> {
            setSearch(side, "/$query")
            return false
        }
    }

    val s = search
    val generation = ++s.generation
    s.query.value = query
    s.error.value = null
    s.searching.value = true
    s.stopped.value = false
    s.results.value = emptyList()
    // 新一轮搜索 = 新的结果集：旧的细化关键字必须一起清掉，
    // 否则用户上次的细化条件会静默作用在新搜索上（审计 🟡2）。
    s.refineQuery.value = ""
    s.failedDirs.value = 0
    s.contentFailures.value = 0
    s.rootPath.value = pane(side).uri.displayPath
    // 上一个搜索正卡在「继续吗？」上：先放它走（它会看到代次变了而退出），避免挂死
    s.ask.value?.gate?.complete(false)
    s.ask.value = null
    s.job?.cancel()

    // ⚠️ container.scope 而不是组合作用域：搜索必须活过页面销毁（这是本次修复的核心）
    s.job = container.scope.launch {
        // 历史写入失败不能连带整次搜索（DataStore 磁盘满时曾经会把按钮卡在「搜索中…」）
        runCatching { container.prefs.addSearchQuery(query) }
        // 注意：**不能用 runCatching 包 `searchTree`** —— 停止时 `job.cancel()` 会让它抛
        // CancellationException，而 runCatching 会把「取消」当成失败：弹一条「搜索失败：Job was cancelled」，
        // 并把「已停止搜索（已找到 N 条）」顶掉。
        val outcome = try {
            searchTree(
                side = side,
                nameQuery = if (field == SearchField.CONTENT) "" else query,
                recursive = recursive,
                contentQuery = if (field == SearchField.CONTENT) query else "",
                minSize = minSize,
                maxSize = maxSize,
                nameRegex = field == SearchField.REGEX,
                // MT 0x7f110430：到 300 条先问「你确定继续搜索？」
                confirmEvery = 300,
                onAskContinue = { n ->
                    // 旧代次可能在被取消前走到询问点：不能让它把新搜索的确认框顶掉
                    if (generation != s.generation) {
                        false
                    } else {
                        val gate = CompletableDeferred<Boolean>()
                        s.ask.value = SearchAsk(n, gate)
                        try {
                            gate.await()
                        } finally {
                            // 只有还是自己那个等待位才清（新搜索可能已经放了新的）
                            if (s.ask.value?.gate === gate) s.ask.value = null
                        }
                    }
                },
                isCancelled = { generation != s.generation || !s.searching.value },
                onPartial = { partial ->
                    // 取消中的旧搜索可能还会回传一次中间结果：代次不符直接丢弃
                    if (searchWriteAllowed(generation, s.generation)) s.results.value = partial
                },
            )
        } catch (e: CancellationException) {
            null // 取消不是错误；「已停止搜索」已由 stopSearch 提示过
        } catch (e: Exception) {
            if (generation == s.generation) {
                val message = (e as? VfsException)?.userMessage ?: "搜索失败：${e.message}"
                s.error.value = message
                showStatus(message)
            }
            null
        }
        // 旧代次的收尾绝不能写新搜索的状态（旧实现就是在这里把 searching 置 false，
        // 导致紧随其后的新搜索在根目录被自己的「已停止」判定掐断）
        // 收尾写回同样要过代次校验：「清除搜索」会推进代次（包括 searching 已 false 的收尾窗口），
        // 否则 IO 线程上的这次写回会把已清除的结果复活（审计 R9）。
        if (!searchWriteAllowed(generation, s.generation)) return@launch
        s.searching.value = false
        if (outcome == null) return@launch
        s.results.value = outcome.items
        s.failedDirs.value = outcome.failedDirs
        s.contentFailures.value = outcome.contentFailures
        s.stopped.value = outcome.stopped || outcome.capped
        s.error.value = null
        // 达到上限 / 数量过多：这两条必须说（结果对话框可能没开着）。
        // 「搜索完成：N 条」交给界面按「对话框是否开着」决定（见 DualPaneScreen），避免重复噪声。
        searchCapNotice(outcome.capped, outcome.stopped, outcome.items.size)?.let { showStatus(it) }
    }
    return true
}

/**
 * 显式停止：保留已经找到的结果（用户要能回看），只是不再继续。
 *
 * 代次先自增 —— 旧协程随后的收尾（`searching = false` / 结果覆盖）一律作废。
 */
internal fun BrowserController.stopSearch() {
    val s = search
    s.generation++
    s.job?.cancel()
    s.job = null
    // 正卡在「继续吗？」上：放它走，别让挂起的协程永远等一个不会来的回答
    s.ask.value?.gate?.complete(false)
    s.ask.value = null
    s.searching.value = false
    s.stopped.value = true
    showStatus("已停止搜索（已找到 ${s.visible.value?.size ?: 0} 条）")
}

/**
 * 清除搜索：释放结果与全部搜索状态（⋮ 菜单那一行随之消失）。
 *
 * 还在跑就先真正停下 —— 否则后台的 `onPartial` 会立刻把结果又填回去（旧实现踩过这个坑）。
 */
internal fun BrowserController.clearSearch() {
    val s = search
    // 代次**无条件**推进（与 [stopSearch] 一致）：作业把 searching 置 false、结果还没写回的那段窗口里
    // 点「清除搜索」，也必须让这次作业作废 —— 否则它的收尾会把 outcome.items 写回，结果「复活」（审计 R9）。
    s.generation++
    if (s.searching.value) {
        s.job?.cancel()
        s.job = null
        s.ask.value?.gate?.complete(false)
        s.ask.value = null
        s.searching.value = false
    }
    s.results.value = null
    s.refineQuery.value = ""
    s.stopped.value = false
    s.failedDirs.value = 0
    s.contentFailures.value = 0
    s.rootPath.value = null
    s.query.value = ""
    s.error.value = null
    showStatus("已清除搜索")
}

/** 「在当前结果中搜索」：只改关键字（替换语义），过滤在 [BrowserSearchStore.visible] 派生完成。 */
internal fun BrowserController.refineSearch(keyword: String) {
    search.refineQuery.value = keyword
}

/** 回答「搜索结果较多，继续吗？」。[continueRun] = true 继续，false 停止。 */
internal fun BrowserController.answerSearchAsk(continueRun: Boolean) {
    val current = search.ask.value
    search.ask.value = null
    current?.gate?.complete(continueRun)
    if (!continueRun) {
        Logx.d("Browser", "search ask declined at ${current?.count ?: 0}")
    }
}
