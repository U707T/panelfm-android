package com.u707t.panelfm.ui.browser

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.u707t.panelfm.core.model.TransferOp
import com.u707t.panelfm.core.vfs.FileMetadata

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

    // 搜索：这里只留**对话框开关**（屏幕级 UI 状态）。
    // 搜索作业 / 结果 / 代次 / 细化关键字全部搬到应用级的 BrowserController.search
    // （见 BrowserSearchStore.kt）—— 挂在这里会随页面销毁一起丢失（审计 🟡）。
    var showSearch by mutableStateOf(false)
    /** 结果对话框是否打开（屏幕级；返回浏览页后默认关着，由 ⋮ 菜单重新打开）。 */
    var searchResultsOpen by mutableStateOf(false)
    /** 「在当前结果中搜索」输入框是否打开（屏幕级）。 */
    var refineInput by mutableStateOf(false)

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
