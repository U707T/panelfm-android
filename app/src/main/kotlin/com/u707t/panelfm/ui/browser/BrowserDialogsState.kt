package com.u707t.panelfm.ui.browser

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.u707t.panelfm.core.model.TransferOp
import com.u707t.panelfm.core.vfs.FileMetadata
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job

/**
 * DualPaneScreen 的屏幕局部 UI 状态（重审 🔴1b 拆分产物）。
 *
 * 原本是主 Composable 里 36 个 `remember { mutableStateOf(...) }`；拆出顶栏 / 底栏 / 菜单 /
 * 对话框四个组件时集中到这里，组件用 `with(ds) { ... }` 共享同一份状态与读写。
 *
 * 注意：这里只放**屏幕局部**状态；持久业务状态（窗格、选择、任务…）仍在 BrowserController。
 */
internal class BrowserDialogsState {

    // 长按动作菜单 / 工具子菜单
    var rowAction by mutableStateOf<FileMetadata?>(null)
    var toolsFor by mutableStateOf<FileMetadata?>(null)

    // 重命名 / 删除 / 压缩 / 新建
    var renaming by mutableStateOf<FileMetadata?>(null)
    var deleting by mutableStateOf<List<FileMetadata>?>(null)
    var compressTargets by mutableStateOf<List<FileMetadata>?>(null)
    var creatingFolder by mutableStateOf(false)
    var creatingFile by mutableStateOf(false)
    var showCreateMenu by mutableStateOf(false)

    // 顶栏 ⋮ 菜单（含两级子菜单）
    var showMoreMenu by mutableStateOf(false)
    var hiddenSub by mutableStateOf(false)
    var browseSub by mutableStateOf(false)
    var showSortDialog by mutableStateOf(false)
    var sortManage by mutableStateOf(false)

    // 输入框 / 过滤 / 类型过滤
    var gotoPath by mutableStateOf(false)
    var filterInput by mutableStateOf(false)
    var showTypeFilter by mutableStateOf(false)

    // 搜索（对话框 + 结果 + 二次确认）
    var showSearch by mutableStateOf(false)
    var searchResults by mutableStateOf<List<FileMetadata>?>(null)
    var searchResultsOpen by mutableStateOf(false)
    var searchResultsDismissed by mutableStateOf(false)
    var searching by mutableStateOf(false)
    var searchStopped by mutableStateOf(false)
    /** 不参与重组：只在「停止 / 新搜索」时取消用；放 state 里会让每次搜索都多一次全屏重组 */
    var searchJob: Job? = null
    /**
     * 搜索代次：旧协程被取消后仍会跑完 catch 块的几行，只有当前代次允许写 UI 状态。
     * 旧实现没有这层隔离，重搜时旧协程会把 `searching` 置 false，新搜索在根目录就被掐断。
     *
     * `@Volatile`：`isCancelled` 在内容搜索的 IO 线程上读它，「停止」必须立刻可见。
     */
    @Volatile
    var searchGeneration: Int = 0
    var searchFailedDirs by mutableStateOf(0)
    var searchContentFailures by mutableStateOf(0)
    var refineInput by mutableStateOf(false)
    /**
     * 「在当前结果中搜索」的细化关键字（审计 🟡2）。
     *
     * 为什么必须是状态、而不是点确认时 filter 一次：[searchResults] 会被后续 `onPartial`
     * 与最终快照整体换掉，一次性 filter 的结果随即被覆盖，列表里又冒出不符合关键字的条目。
     * 现在只在渲染/派生处过滤（见 [refinedSearchResults]），新到的批次同样受约束。
     */
    var refineQuery by mutableStateOf("")
    var searchAsk by mutableStateOf<Pair<Int, CompletableDeferred<Boolean>>?>(null)
    /** 本次搜索的起点路径（结果行显示相对路径用） */
    var searchRootPath by mutableStateOf<String?>(null)

    // 单窗口操作（长按「复制/移动 ->」）
    var singleWindowOp by mutableStateOf<TransferOp?>(null)
    var singleWindowTargets by mutableStateOf<List<FileMetadata>>(emptyList())

    // 权限 / 校验值消息 / 打开方式
    var permissionFor by mutableStateOf<FileMetadata?>(null)
    var message by mutableStateOf<Pair<String, String>?>(null)
    var openWithFor by mutableStateOf<FileMetadata?>(null)
    var openWithManage by mutableStateOf(false)

    // 批量重命名 / 压缩 / 解压 / 压缩包内重命名
    var batchRenameFor by mutableStateOf<List<FileMetadata>?>(null)
    var compressFormatPicker by mutableStateOf(false)
    var extractDirPicker by mutableStateOf(false)
    var extractDialogFor by mutableStateOf<FileMetadata?>(null)

    /** 「转为 APK」（.apks / .xapk / .apkm）对话框 */
    var apkConvertFor by mutableStateOf<FileMetadata?>(null)
    var archiveRename by mutableStateOf<FileMetadata?>(null)

    /**
     * 传输进度模态对话框是否打开（v2.3.2）。
     *
     * 传输入队 / 有任务在跑时自动置 true，用户点「后台运行」或按返回置 false；
     * 底部胶囊点回来再置 true。任务列表清空时由 [DualPaneScreen] 重置。
     */
    var transferDialogOpen by mutableStateOf(false)

    /** 新任务被冲突框挡下的那次自动弹出（冲突解决后补弹一次，见 DualPaneScreen）。 */
    var pendingAutoOpen by mutableStateOf(false)

    // ---------------- 书签底部抽屉（MT：底栏上滑拉出的「最近 / 书签」抽屉，0x7f1107ca）
    /** 抽屉是否打开（底栏上滑置 true；独立书签页走 AppRoot 的路由，不经过这里） */
    var showBookmarks by mutableStateOf(false)
    /** 上次停在哪个标签页：关掉再拉起来还停在原页（MT 的 TabLayout 同样记忆选中项） */
    var bookmarkTab by mutableStateOf(BookmarkTab.BOOKMARK)
}

/**
 * 「重命名」入口：顶栏动作条 / 长按菜单 / 多选底栏**共用同一套分流**
 * （多选 → 批量；压缩包内单选 → 包内改名；普通单选 → 单项改名）。
 *
 * 分流规则本身是纯函数 [renameDispatchFor]，单测在 `RenameDispatchTest`。
 */
internal fun BrowserDialogsState.startRename(items: List<FileMetadata>, inArchive: Boolean) {
    when (val dispatch = renameDispatchFor(items, inArchive)) {
        is RenameDispatch.Batch -> batchRenameFor = dispatch.items
        is RenameDispatch.InsideArchive -> archiveRename = dispatch.item
        is RenameDispatch.Single -> renaming = dispatch.item
        RenameDispatch.None -> Unit
    }
}

/**
 * 搜索结果**当前实际要显示的那批**：原始结果 + 细化关键字派生过滤（审计 🟡2）。
 *
 * 每次重组都重新算（列表本身不大，且 [refineQuery] 是 Compose 状态 → 关键字一变就重算），
 * 所以「边搜边细化」时新到的批次也自动受关键字约束，不会出现「条件失效」的结果混进列表。
 * 纯逻辑在 [refineResults]，单测在 `BrowserPureLogicTest`。
 */
internal fun BrowserDialogsState.refinedSearchResults(
    controller: BrowserController,
    items: List<FileMetadata>? = searchResults,
): List<FileMetadata>? = refineResults(
    items = items,
    query = refineQuery,
    nameOf = { item -> item.name },
    matches = { name, query -> controller.matchesSearch(name, query) },
)
