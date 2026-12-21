package com.u707t.panelfm.ui.browser

import android.app.Activity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.compose.foundation.layout.Spacer
import com.u707t.panelfm.core.transfer.TaskState
import com.u707t.panelfm.core.ui.DividerPx
import com.u707t.panelfm.core.ui.DividerSideShadow
import com.u707t.panelfm.core.ui.LocalPanelDarkTheme
import com.u707t.panelfm.core.ui.LocalTopBarBackground
import com.u707t.panelfm.core.ui.ThinProgressBar
import com.u707t.panelfm.core.ui.VDividerPx
import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.core.model.ConnectionConfig
import com.u707t.panelfm.core.model.ConnectionType
import com.u707t.panelfm.core.vfs.SpaceInfo
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.local.LocalVolume
import com.u707t.panelfm.core.vfs.local.LocalVolumes
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.ui.tasks.TransferCapsule
import com.u707t.panelfm.ui.tasks.TransferTaskDialog
import com.u707t.panelfm.ui.tasks.dialogFocus
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/**
 * 双列主界面（对齐 MT 管理器 · 官方手册 + 截图复刻）：
 *  - **打开即是双列**；顶部 ≡（侧边栏抽屉）+ 面包屑路径 + 统计 + ⋮
 *  - 侧边栏：本地（占用条）/ 网络 / 工具，点击在活动窗口打开；右上 ⋮ = 主题跟随系统 / 添加存储 / 分组 / 设置
 *  - 列表首行 `..`，行高固定；**左右滑动任意项 = 进入多选并选中该行**（再滑动另一项 = 连选闭区间）
 *  - 长按松手 = 动作菜单（跨窗格复制/移动走动作菜单「复制 -> / 移动 ->」或 ⇄；长按拖动已移除）
 *  - 底部 `← → ＋ ⇄ ↑`：＋弹新建菜单；**⇄ 点击 = 交换窗口**（长按 = 过滤）；长按 ↑ = 路径跳转；
 *    **底栏上滑 = 书签底部抽屉**（「最近 / 书签」两个标签页，见 `MtBookmarkDrawer`）
 *  - 长按文件 → MT 动作菜单（`复制 ->` / `移动 ->`，**箭头指向另一窗口**；带 ● 支持长按单窗口操作）
 */
@Composable
fun DualPaneScreen(
    container: AppContainer,
    onOpenHome: () -> Unit,
    onOpenTasks: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenBookmarks: () -> Unit,
    onOpenLanScan: () -> Unit,
    /** 网络工具箱（Ping / DNS / HTTP；端口已并入局域网扫描，v2.1.2） */
    onOpenNetToolbox: () -> Unit,
    /** 字符串工具箱（编码 / 摘要 / 文本 / 进制，v2.0.12） */
    onOpenTextToolbox: () -> Unit,
    onOpenTrash: () -> Unit,
    onOpenApps: () -> Unit,
    onOpenRemote: () -> Unit,
    onAddConnection: (ConnectionType?) -> Unit,
    onEditConnection: (Long) -> Unit,
    onOpenPreview: (VfsUri) -> Unit,
    onOpenEditor: (VfsUri) -> Unit,
    onOpenDiff: (VfsUri, VfsUri) -> Unit,
) {
    val ui by container.browser.state.collectAsState()
    val settings by container.settings.collectAsState()
    val controller = container.browser
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val ds = remember { BrowserDialogsState() }
    // ---------------- 搜索的「返回后还能找回」提示（审计 🟡）
    //
    // 搜索作业与结果现在都在应用级控制器里（BrowserSearchStore），打开预览 / 编辑器 / 主页
    // **不会**再取消它。这条效果负责把「回来时该看到什么」说清楚，两件事二选一：
    //  - 还在搜 → 「搜索继续中（已找到 N 条）」，并且不自动弹窗（用户是被打断离开的）；
    //  - 已经搜完 → 「搜索完成：N 条（可从 ⋮ →「搜索结果」查看）」，⋮ 菜单里那一行也能重开。
    // 条数读 controller.search.visible：与结果对话框、⋮ 菜单同源。
    // 只以 searchRunning 为 key：中间结果到达（size 变化）不该反复弹提示。
    val searchRunning by controller.search.searching.collectAsState()
    var searchWasRunning by remember { mutableStateOf(false) }
    LaunchedEffect(searchRunning) {
        val items = controller.search.visible.value ?: return@LaunchedEffect
        // 对话框开着就不打扰（用户已经看得到结果）
        if (ds.searchResultsOpen) {
            searchWasRunning = searchRunning
            return@LaunchedEffect
        }
        if (searchRunning) {
            // 返回时只提示，不自动弹回结果对话框（用户刚才是主动离开的）。
            // 自动弹窗逻辑已随 onPartial 一起删除，这里不需要额外标记。
            controller.showStatus(searchRunningNotice(items.size))
        } else if (searchWasRunning) {
            // 只有「刚在这里看着它结束」才补一句：否则每次从预览返回都弹一次，纯噪音
            // （已完成的结果靠 ⋮ →「搜索结果」重新打开，那是要求里的正路）。
            controller.showStatus(searchFinishedNotice(items.size))
        }
        searchWasRunning = searchRunning
    }
    // 不支持的类型单击 → 控制器请求弹出该项二级菜单（而不是直接进文本查看/编辑器）
    val openMenu by controller.openMenuRequest.collectAsState()
    LaunchedEffect(openMenu) {
        val item = openMenu ?: return@LaunchedEffect
        controller.consumeOpenMenuRequest()
        ds.rowAction = item
    }
    /** 双列区域的总宽度（分隔条拖动换算用；旧实现用分隔条自身宽度 10dp → 拖不动） */

    // ---------------- 侧边栏（MT：≡ 打开抽屉）
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    var browserHeaderHeightPx by remember { mutableIntStateOf(0) }

    // 顶栏和抽屉头部都把同一主题底色铺到状态栏；开关抽屉时沿用其亮度规则。
    // MT 等深色顶栏用浅图标，Linear 浅色顶栏用深图标。
    // 离开本页恢复「跟随主题」的全局规则（MainActivity 的设定）。
    val appDark = LocalPanelDarkTheme.current
    val topBarLight = LocalTopBarBackground.current.luminance() > 0.5f
    val drawerOpen = drawerState.targetValue == DrawerValue.Open
    DisposableEffect(appDark, drawerOpen, topBarLight) {
        val window = (context as? android.app.Activity)?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        controller?.isAppearanceLightStatusBars = topBarLight
        onDispose { controller?.isAppearanceLightStatusBars = !appDark }
    }
    val volumes = remember { LocalVolumes.volumes(context) }
    var spaces by remember { mutableStateOf<Map<String, SpaceInfo>>(emptyMap()) }
    var connecting by remember { mutableStateOf<Long?>(null) }

    LaunchedEffect(Unit) {
        runCatching { container.reloadConnections() }
            .onFailure { error ->
                // 降级安装保留 v5 数据时，旧版 SQLite schema 仍可读（新增列都有 DEFAULT）；
                // 但真实 DB/权限异常不能在组合期裸抛导致闪退。显式提示，不假装空连接。
                controller.showStatus(
                    "读取存储配置失败：${error.message ?: error::class.simpleName ?: "未知错误"}",
                )
            }
    }
    LaunchedEffect(volumes) {
        val map = mutableMapOf<String, SpaceInfo>()
        volumes.forEach { volume ->
            runCatching { container.localVfs.space(LocalVolumes.uri(volume, "/")) }
                .getOrNull()?.let { map[volume.authority] = it }
        }
        spaces = map
    }

    val focused = ui.focusedPane
    val focusSide = ui.focused

    fun closeDrawer() {
        scope.launch { drawerState.close() }
    }


    /** MT：点击侧边栏本地 / 网络节点 → 在**活动窗口**打开 */
    fun openVolumeInActivePane(volume: LocalVolume) {
        controller.open(focusSide, VfsUri.of("local", volume.authority, "/"), null, volume.label)
        closeDrawer()
    }

    fun openConnectionInActivePane(config: ConnectionConfig) {
        if (connecting != null) return
        connecting = config.id
        scope.launch {
            try {
                container.openConnection(config)
                // WebDAV：进入虚拟根（basePath 是挂载点，由协议层拼回）；其余协议进入 basePath / 初始路径。
                // 连接号统一由 AppContainer 注入（避免各处手工拼串漏掉 c=）。
                val uri = container.uriForConnection(config)
                controller.open(ui.focused, uri, config.id, config.name)
                connecting = null
                drawerState.close()
            } catch (e: Exception) {
                connecting = null
                controller.showStatus((e as? VfsException)?.userMessage ?: (e.message ?: "连接失败"))
            }
        }
    }

    // 返回手势：加载中 → 取消加载；多选 → 取消选择；否则返回上一级；已在根目录则交给外层（主页/退出）
    //
    // MT「再按一次」范式（0x7f11055c「再按一次返回上级」/ 0x7f110588「再按一次退出程序」）：
    // 不可逆操作用「连按两次」而不是弹窗，把摩擦降到最低。
    var upArmed by remember { mutableStateOf(false) }
    LaunchedEffect(upArmed) {
        if (upArmed) {
            kotlinx.coroutines.delay(2000)
            upArmed = false
        }
    }
    // 返回键：**只在真有「内部目标」时才拦截**。
    //
    // 旧实现 `enabled = true` 无条件拦截，且 else 分支跳主页 —— 它的组合顺序晚于
    // AppRoot 的退出处理，于是「浏览器 ←→ 主页」来回跳、永远退不出 App，
    // 设置里的「退出前双次确认」也永远轮不到（死设置）。
    // 现在：有内部目标（抽屉开 / 加载中 / 多选 / 能返回上级）才消费；否则把返回键
    // 让给 AppRoot 的退出流程。另外补上 MT 的「已在最上级 → 再按一次返回上级」语义
    // （旧代码里那段是恒 false 的不可达分支，upArmed 也是死状态）。
    val canGoUp = focused.uri.parent != null || focused.uri.scheme == "archive"
    val hasBackTarget = drawerState.isOpen || focused.loading || focused.hasSelection || canGoUp
    androidx.activity.compose.BackHandler(enabled = hasBackTarget) {
        when {
            drawerState.isOpen -> closeDrawer()
            focused.loading -> controller.cancelLoad(focusSide)
            focused.hasSelection -> controller.clearSelection(focusSide)
            canGoUp -> {
                // MT：在目录里直接返回上级（不弹窗）；已在最上级（根目录 / 压缩包顶层）
                // 才需要「再按一次」。注意 canGoUp 对压缩包恒为 true，
                // 所以这里的「最上级」判断要按真实父级来算。
                val atTop = focused.uri.parent == null
                if (atTop) {
                    if (upArmed) controller.up(focusSide) else {
                        upArmed = true
                        controller.showStatus("再按一次返回上级")
                    }
                } else {
                    controller.up(focusSide)
                }
            }
        }
    }
    // v2.1.1 修复：抽屉打开后点右侧遮罩没反应（回不到文件列表）。
    // 根因在库：material3 1.4 的 Scrim 把「点击关闭」和手势开关绑在了一起 ——
    //   NavigationDrawerKt.ModalNavigationDrawer 里 scrim 的 onClose 是
    //   { if (gesturesEnabled && drawerState.confirmStateChange(Closed)) scope.launch { close() } }
    // 而本页为了不让「右滑选中」被抽屉拖拽抢断，必须 gesturesEnabled = false（见下），
    // 两者一绑，遮罩点击就成了死区（只剩 ☰ / 返回键能关）。
    // 修法：不动库手势，实测抽屉宽度，在抽屉右缘之外补一层只负责「点一下关抽屉」的点击区。
    var drawerWidthPx by remember { mutableIntStateOf(0) }
    Box(Modifier.fillMaxSize()) {
        ModalNavigationDrawer(
            drawerState = drawerState,
            // v2.0.13 修复：库（material3 1.4）的抽屉拖拽手势是**全屏区域**生效的 ——
            // 列表上任何一次右滑（滑动选中 / 右滑出菜单）都会先把它当成「拉开抽屉」，
            // 拉出约十几 dp 后被行手势按 24dp 阈值抢断、回弹 —— 实机表现就是
            // 「每次右滑，屏幕最左缘一条竖影抽动」。
            // MT 语义下横向滑动全部属于行手势（滑动选中），抽屉只手按 ☰ 打开；
            // 关闭库手势后：☰ 打开 / 返回键 / 条目点击关闭。
            // ⚠️ 「遮罩点击关闭」也被这个开关一起关掉了（库的 scrim onClose 判 gesturesEnabled），
            // 所以下面另补了一层遮罩点击区 —— 别再把那层当成多余代码删掉。
            gesturesEnabled = false,
            drawerContent = {
                ModalDrawerSheet(
                    Modifier
                        .fillMaxWidth(0.84f)
                        // 实测抽屉宽度：下面「遮罩点击区」要靠它精确贴住抽屉右缘
                        .onSizeChanged { drawerWidthPx = it.width },
                    drawerContainerColor = MaterialTheme.colorScheme.surface,
                    // 顶部安全区交给彩色头部绘制；这里保留左右和底部避让。
                    windowInsets = WindowInsets.safeDrawing.only(
                        WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom,
                    ),
                ) {
                    MtSideDrawer(
                        container = container,
                        headerHeight = browserHeaderHeightPx.takeIf { it > 0 }?.let {
                            with(LocalDensity.current) { it.toDp() }
                        },
                        volumes = volumes,
                        spaces = spaces,
                        connectingId = connecting,
                        onOpenVolume = { openVolumeInActivePane(it) },
                        onOpenConnection = { openConnectionInActivePane(it) },
                        onOpenRecentPath = { uri ->
                            closeDrawer()
                            val conn = container.connectionOf(com.u707t.panelfm.core.vfs.VfsUris.connectionId(uri))
                            controller.open(focusSide, uri, conn?.id, conn?.name)
                        },
                        onEditConnection = { id -> closeDrawer(); onEditConnection(id) },
                        onOpenTrash = { closeDrawer(); onOpenTrash() },
                        onOpenApps = { closeDrawer(); onOpenApps() },
                        onOpenEditor = {
                            closeDrawer()
                            val item = focused.selectedItems.firstOrNull { !it.isDirectory }
                            if (item != null) onOpenEditor(item.uri)
                            else controller.showStatus("在列表中点击文本文件即可用内置编辑器打开（或先选中一个文件）")
                        },
                        onOpenRemote = { closeDrawer(); onOpenRemote() },
                        onOpenBookmarks = { closeDrawer(); onOpenBookmarks() },
                        onOpenTasks = { closeDrawer(); onOpenTasks() },
                        onOpenLanScan = { closeDrawer(); onOpenLanScan() },
                        onOpenNetToolbox = { closeDrawer(); onOpenNetToolbox() },
                        onOpenTextToolbox = { closeDrawer(); onOpenTextToolbox() },
                        onAddConnection = { type -> closeDrawer(); onAddConnection(type) },
                        onOpenSettings = { closeDrawer(); onOpenSettings() },
                        showStatus = { controller.showStatus(it) },
                    )
                }
            },
        ) {
            Column(
                Modifier
                    .fillMaxSize()
                    // 全面屏（v2.0.14）：**顶部不在这里内缩** —— 状态栏区域交给顶栏自己（顶栏底色向上
                    // 铺满到屏幕顶端，见 BrowserTopBar）；其余三边照旧。否则浅色主题下最顶会留一条
                    // 窗口白底（下面是深色顶栏 → 明显断层）。
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom),
                    ),
            ) {
                BrowserTopBar(
                    container, controller, ui, ds,
                    onOpenDrawer = { scope.launch { drawerState.open() } },
                    onOpenSettings = onOpenSettings,
                    onHeaderHeightChanged = { browserHeaderHeightPx = it },
                )

                // MT：顶栏底部分割线 1px（0903F8）
                DividerPx()

                // ---------------- 两个窗格
                // MT「单列 / 双列 / 自动切换」（0x7f1101fb/1fc/1fd/1fe）：
                // 自动切换 = 宽屏（≥600dp）双列、窄屏单列；由 ui.effectiveBrowseMode 展开。
                // v2.0.17：中缝**固定等分**（不再可拖动 —— 误拖之后左右不均且用户不知道去哪复位）。
                val wideEnough = LocalConfiguration.current.screenWidthDp >= 600
                LaunchedEffect(wideEnough) { controller.setWideEnough(wideEnough) }
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    Row(Modifier.fillMaxSize()) {
                        val single = ui.effectiveBrowseMode == BrowseMode.SINGLE
                        val showLeft = !single || ui.focused == PaneSide.LEFT
                        val showRight = !single || ui.focused == PaneSide.RIGHT
                        if (showLeft) {
                            // 中缝阴影 v2.0.12：不再画在窗格边缘（旧版与 10dp 分隔条触摸区之间有空隙，
                            // 实机"阴影悬空、与中心线割裂"），改为贴 1px 中线、画在触摸区内部
                            // → 见下方分隔条里的 DividerSideShadow
                            Box(Modifier.weight(1f)) {
                                PaneView(
                                    container = container,
                                    side = PaneSide.LEFT,
                                    pane = ui.left,
                                    controller = controller,
                                    modifier = Modifier.fillMaxSize(),
                                    onCreateFolder = {
                                        controller.focus(PaneSide.LEFT)
                                        ds.creatingFolder = true
                                    },
                                    onRowAction = { ds.rowAction = it },
                                )
                            }
                        }
                        if (showLeft && showRight) {
                            // 中缝：MT 的分隔线只有 1px（0x7f0c0033 的 090111/090112）；这里的 10dp 盒子
                            // 只用于放「贴线阴影」，不再接手势（v2.0.17：比例固定等分）
                            Box(
                                Modifier
                                    .width(10.dp)
                                    .fillMaxHeight(),
                                contentAlignment = Alignment.Center,
                            ) {
                                // 中缝贴线阴影：锚定 1px 中线、在**活动窗格一侧**；
                                // 整块画在 10dp 触摸区内部（不遮内容），切换焦点时交叉淡化
                                DividerSideShadow(leftActive = ui.focused == PaneSide.LEFT)
                                VDividerPx()
                            }
                        }
                        if (showRight) {
                            Box(Modifier.weight(1f)) {
                                PaneView(
                                    container = container,
                                    side = PaneSide.RIGHT,
                                    pane = ui.right,
                                    controller = controller,
                                    modifier = Modifier.fillMaxSize(),
                                    onCreateFolder = {
                                        controller.focus(PaneSide.RIGHT)
                                        ds.creatingFolder = true
                                    },
                                    onRowAction = { ds.rowAction = it },
                                )
                            }
                        }
                    }

                    // 贴住列表下缘，不依赖底栏、长操作状态条或导航栏的高度。
                    ui.tasks.dialogFocus()?.let { capsule ->
                        TransferCapsule(
                            snapshot = capsule,
                            otherCount = ui.tasks.size - 1,
                            onClick = { ds.transferDialogOpen = true },
                            modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp),
                        )
                    }
                }

                // ---------------- 传输任务：模态对话框（v2.3.2）
                //
                // 按需求改成 MT 那样的「带进度条的自定义模态对话框」，取代 v2.3.0 底部的常驻
                // 内联任务条（两行卡片 + 图标按钮，最多占掉两块屏幕高度，和底栏抢空间）。
                // 对话框关掉后底部只留一行胶囊（[TransferCapsule]）当重开入口。
                //
                // 自动弹出规则：
                //  - 只对**新出现**的在传任务弹（[BrowserController.autoOpenedTaskIds] 记账），
                //    否则用户点「后台运行」之后每 200ms 的快照都会把它重新弹出来；
                //  - 暂停 / 失败 / 等待冲突不主动打断：冲突有专门的冲突框，暂停和失败等用户自己叫；
                //  - 任务列表清空时收起重开入口并清空记账。
                // 记账在控制器上（审计 🔵7）：离开浏览页再回来时不会被清零，点过「后台运行」的
                // 任务不会因为屏幕状态重建又被当成新任务弹一次。
                val newRunning = ui.tasks.firstOrNull {
                    it.state is TaskState.Running && it.id !in controller.autoOpenedTaskIds
                }
                LaunchedEffect(newRunning?.id, ui.tasks.isEmpty()) {
                    if (ui.tasks.isEmpty()) {
                        ds.transferDialogOpen = false
                        controller.autoOpenedTaskIds = emptySet()
                        ds.pendingAutoOpen = false
                    } else if (newRunning != null) {
                        // 记账时顺手裁掉已经不在列表里的 id：失败任务会长期留在列表，
                        // 列表可能很久都不清空，不裁就会无限增长。
                        val live = ui.tasks.mapTo(HashSet()) { it.id }
                        controller.autoOpenedTaskIds = (controller.autoOpenedTaskIds + newRunning.id) intersect live
                        // 冲突框优先：必须让用户先做选择，进度框等它解决后再弹（见下一个 effect）。
                        if (ui.conflict == null) ds.transferDialogOpen = true else ds.pendingAutoOpen = true
                    }
                }
                // 被冲突挡下的那次自动弹出，在冲突解决后补上（只补一次，不打断用户手动关闭）。
                LaunchedEffect(ui.conflict) {
                    if (ui.conflict == null && ds.pendingAutoOpen) {
                        ds.pendingAutoOpen = false
                        if (ui.tasks.isNotEmpty()) ds.transferDialogOpen = true
                    }
                }

                // ---------------- 长操作状态条（审计 U4：压缩 / 校验 / 对比 / 完整性测试 / 远程包下载）
                // 不可消失（没有关闭按钮），一律带「取消」；点过取消后转为「正在取消…」直到作业收尾。
                ui.busy?.let { op ->
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.85f))
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (op.progress == null) {
                                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(8.dp))
                            }
                            Text(
                                op.title,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            op.progress?.let {
                                Text(
                                    "${(it * 100).roundToInt()}%",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                            if (op.cancellable) {
                                TextButton(onClick = { controller.cancelBusy() }) {
                                    Text("取消", style = MaterialTheme.typography.labelSmall)
                                }
                            } else {
                                Text(
                                    "正在取消…",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 6.dp),
                                )
                            }
                        }
                        op.progress?.let { ThinProgressBar(it) }
                        op.detail?.let {
                            Text(
                                it,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                BrowserBottomBar(
                    container, controller, ui, ds,
                    // MT：底栏上滑 = 拉出书签底部抽屉（不再跳独立书签页）
                    onPullUpBookmarks = { closeDrawer(); ds.showBookmarks = true },
                )
            }
        }

        // 遮罩点击区：只在抽屉打开时存在（关闭态不存在这一层，文件列表点击不受影响），
        // 覆盖范围 = 屏幕宽 − 抽屉实测宽（右侧那条被压暗的区域）。
        if (drawerOpen && drawerWidthPx > 0) {
            val drawerWidth = with(LocalDensity.current) { drawerWidthPx.toDp() }
            Box(
                Modifier
                    .fillMaxSize()
                    .padding(start = drawerWidth),
            ) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClickLabel = "关闭侧边栏",
                        ) { closeDrawer() },
                )
            }
        }
    }

    BrowserActionSheets(container, controller, ui, ds)

    BrowserDialogHost(container, controller, ui, ds)

    // ---------------- 书签底部抽屉（MT 0x7f1107ca：底栏上滑拉出「最近 / 书签」）
    //
    // 放在传输胶囊之后、模态对话框之前：抽屉要盖住胶囊，但不能盖住必须做选择的冲突框。
    if (ds.showBookmarks) {
        MtBookmarkDrawer(
            container = container,
            controller = controller,
            tab = ds.bookmarkTab,
            onTabChange = { ds.bookmarkTab = it },
            pathOf = { pathDisplayOf(it, volumes) },
            onClose = { ds.showBookmarks = false },
        )
    }

    // ---------------- 传输进度模态对话框（v2.3.2）
    //
    // 放在对话框宿主之后：它是「模态」的，压在所有浏览页浮层上面。
    // ⚠️ 冲突没解决时不显示 —— 冲突框（BrowserDialogHost 内的 AlertDialog）是另一个窗口，
    // 谁后组合谁在上面；进度框盖住冲突框等于让用户看不见必须做选择的那一项。
    if (ds.transferDialogOpen && ui.conflict == null) {
        val focus = ui.tasks.dialogFocus()
        if (focus == null) {
            // 任务在对话框打开期间被清空：收起，避免留下一个空壳
            LaunchedEffect(Unit) { ds.transferDialogOpen = false }
        } else {
            TransferTaskDialog(
                focus = focus,
                otherCount = ui.tasks.size - 1,
                onPause = { controller.pauseTask(focus.id) },
                onResume = { controller.resumeTask(focus.id) },
                onCancel = { controller.cancelTask(focus.id) },
                onRemove = { controller.removeTask(focus.id) },
                onDismiss = { ds.transferDialogOpen = false },
                onOpenTasks = {
                    ds.transferDialogOpen = false
                    onOpenTasks()
                },
            )
        }
    }
}

