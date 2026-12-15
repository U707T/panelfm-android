package com.u707t.panelfm.ui.browser

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.ui.DividerPx
import com.u707t.panelfm.core.ui.LocalTopBarBackground
import com.u707t.panelfm.core.ui.LocalTopBarForeground
import com.u707t.panelfm.core.ui.LocalTopBarForegroundMuted
import com.u707t.panelfm.core.ui.MtIcon
import com.u707t.panelfm.core.ui.MtIconButton
import com.u707t.panelfm.core.ui.MtSpec
import com.u707t.panelfm.core.vfs.FileMetadata

@Composable
internal fun BrowserTopBar(
    container: AppContainer,
    controller: BrowserController,
    ui: BrowserUiState,
    ds: BrowserDialogsState,
    onOpenDrawer: () -> Unit,
    onOpenSettings: () -> Unit,
    onHeaderHeightChanged: (Int) -> Unit = {},
) {
    val context = LocalContext.current
    val focused = ui.focusedPane
    val focusSide = ui.focused
    val foreground = LocalTopBarForeground.current
    val muted = LocalTopBarForegroundMuted.current
    with(ds) {
        Column(
            Modifier
                .fillMaxWidth()
                .background(LocalTopBarBackground.current),
        ) {
            // 将彩色区的实际高度交给抽屉：状态栏、大字体和标签页都计入，
            // 下方使用白色/表面色的多选操作栏不计入。
            Column(
                Modifier.fillMaxWidth()
                    .onSizeChanged { onHeaderHeightChanged(it.height) }
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)),
            ) {
            // 路径始终享有完整中间列；标签和操作不再挤占它的宽度。
            CompositionLocalProvider(LocalContentColor provides foreground) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = MtSpec.TopBarHeight).padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MtIconButton(
                        icon = if (focused.hasSelection) MtIcon.CLOSE else MtIcon.MENU,
                        contentDescription = if (focused.hasSelection) "退出多选" else "打开侧边栏",
                        tint = foreground,
                        onClick = {
                            if (focused.hasSelection) controller.clearSelection(focusSide) else onOpenDrawer()
                        },
                    )
                    Column(
                        Modifier.weight(1f).padding(horizontal = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        BrowserPathBar(focused, focusSide, controller, ds)
                        Text(
                            buildString {
                                append(if (focusSide == PaneSide.LEFT) "左窗格" else "右窗格")
                                when {
                                    focused.hasSelection -> append(" · 已选 ${focused.selection.size} 项")
                                    focused.loading -> append(" · 正在加载…")
                                    focused.error != null -> append(" · 加载失败")
                                    else -> {
                                        append(" · ${focused.dirCount} 文件夹 · ${focused.fileCount} 文件")
                                        focused.space?.let { append(" · ${Fmt.sizeCompact(it.free)} 可用") }
                                    }
                                }
                            },
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (focused.hasSelection) FontWeight.Medium else FontWeight.Normal,
                            color = if (focused.hasSelection) foreground else muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Box {
                        MtIconButton(
                            icon = MtIcon.MORE,
                            contentDescription = "更多菜单",
                            tint = foreground,
                            onClick = {
                                hiddenSub = false
                                browseSub = false
                                showMoreMenu = true
                            },
                        )
                        BrowserMoreMenu(controller, ui, ds, onOpenSettings = onOpenSettings)
                    }
                }
            }
            if (focused.tabs.size > 1) {
                key(focusSide) {
                    CompositionLocalProvider(LocalContentColor provides foreground) {
                        BrowserTabStrip(
                            pane = focused,
                            onSwitch = { controller.switchTab(focusSide, it, expectedTabs = focused.tabs) },
                            onClose = { controller.closeTab(focusSide, it, expectedTabs = focused.tabs) },
                            onNew = { controller.newTab(focusSide) },
                        )
                    }
                }
            }
            }
            if (focused.hasSelection) {
                DividerPx(color = MaterialTheme.colorScheme.outlineVariant)
                key(focusSide) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surface)
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TopActionItems(
                            focused = focused,
                            focusSide = focusSide,
                            controller = controller,
                            onDelete = { picked -> deleting = picked },
                            onRename = { item: FileMetadata ->
                                // 三个入口共用同一套分流（多选 → 批量；压缩包内多选同样走批量）。
                                // 选择集与列表取交集后可能为空 —— 退回「按下的这一项」，绝不 first() 崩掉。
                                val picked = focused.selectedItems.ifEmpty { listOf(item) }
                                startRename(picked, focused.uri.scheme == "archive")
                            },
                            onCompress = {
                                compressTargets = focused.selectedItems
                                compressFormatPicker = true
                            },
                            onCopyTo = { controller.startPickDir(PickDirPurpose.COPY_TO) },
                            onMoveTo = { controller.startPickDir(PickDirPurpose.MOVE_TO) },
                            onProperties = { items: List<FileMetadata> -> controller.showProperties(items) },
                            onShare = { items: List<FileMetadata> ->
                                // F9：顶栏「分享」与长按菜单共用多选实现（旧入口只取第一个文件）
                                shareItems(container, context, items) { msg -> controller.showStatus(msg) }
                            },
                            onTypedAction = { id, it ->
                                // 与长按菜单同一套处理（复用同一份实现，避免两处行为漂移）
                                when (id) {
                                    TypeActions.ACTION_EXTRACT_HERE ->
                                        if (it.uri.scheme == "archive") controller.extractTo(focusSide, focused.uri)
                                        else controller.extractArchiveTo(it, focused.uri)
                                    TypeActions.ACTION_INSTALL -> installApk(container, context, it) { msg ->
                                        controller.showStatus(msg)
                                    }
                                    TypeActions.ACTION_APK_INFO -> controller.showApkInfo(it)
                                    TypeActions.ACTION_CONVERT_APK -> {
                                        if (it.uri.scheme != "local") {
                                            controller.showStatus("网络 / 压缩包内的安装包请先复制到本地再转换")
                                        } else {
                                            apkConvertFor = it
                                        }
                                    }
                                    TypeActions.ACTION_OPEN_INTERNAL -> controller.openWith(
                                        it, com.u707t.panelfm.ui.preview.PreviewMode.AUTO,
                                    )
                                    TypeActions.ACTION_EDIT_TEXT -> controller.openWith(
                                        it, com.u707t.panelfm.ui.preview.PreviewMode.EDITOR,
                                    )
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BrowserTabStrip(
    pane: PaneState,
    onSwitch: (Int) -> Unit,
    onClose: (Int) -> Unit,
    onNew: () -> Unit,
) {
    val foreground = LocalTopBarForeground.current
    val muted = LocalTopBarForegroundMuted.current
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = pane.activeTab)
    // 关闭/新建/恢复标签后，让活动标签保持可见；左右窗格的滚动状态隔离。
    LaunchedEffect(pane.activeTab, pane.tabs.size) {
        listState.animateScrollToItem(pane.activeTab.coerceIn(0, pane.tabs.lastIndex))
    }
    Row(
        Modifier.fillMaxWidth().padding(start = 8.dp, end = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LazyRow(
            state = listState,
            modifier = Modifier.weight(1f).selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            contentPadding = PaddingValues(end = 4.dp),
        ) {
            itemsIndexed(pane.tabs) { index, tab ->
                val active = index == pane.activeTab
                val label = tab.uri.name.ifBlank { tab.label.ifBlank { "/" } }
                Row(
                    Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (active) foreground.copy(alpha = 0.12f) else Color.Transparent),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // 切换与关闭使用相邻的独立触控区，避免点关闭时误切换。
                    Row(
                        Modifier
                            .width(112.dp)
                            .height(48.dp)
                            .selectable(selected = active, role = Role.Tab, onClick = { onSwitch(index) })
                            .semantics { contentDescription = "标签页 $label，${tab.uri.displayPath}" }
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            label,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (active) foreground else muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    MtIconButton(
                        icon = MtIcon.CLOSE,
                        contentDescription = "关闭标签页 $label",
                        iconSize = 16.dp,
                        tint = muted,
                        onClick = { onClose(index) },
                    )
                }
            }
        }
        MtIconButton(
            icon = MtIcon.PLUS,
            contentDescription = "新建标签页",
            tint = foreground,
            onClick = onNew,
        )
    }
}
