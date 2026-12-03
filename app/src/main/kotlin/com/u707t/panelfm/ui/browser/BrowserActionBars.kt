package com.u707t.panelfm.ui.browser

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.u707t.panelfm.core.ui.MtActionButton
import com.u707t.panelfm.core.ui.MtIcon
import com.u707t.panelfm.core.vfs.FileMetadata

// ================================================================================================
// 从 DualPaneScreen 拆出（重审 🔴1b）：顶栏动作条项 / 底栏文字按钮 / 任务条行。
// ================================================================================================

/**
 * MT 顶栏动作条（复刻 `0x7f0c0034` 的 `09022F` HorizontalScrollView）：
 * 前三项硬编码为 **复制 / 移动 / 删除**（MT 原文），其余为 PanelFM 的扩展动作。
 * 源在左窗格 → `复制 ->`；源在右窗格 → `<- 复制`（箭头始终指向目标窗口）。
 */
@Composable
internal fun TopActionItems(
    focused: PaneState,
    focusSide: PaneSide,
    controller: BrowserController,
    onDelete: (List<FileMetadata>) -> Unit,
    onRename: (FileMetadata) -> Unit,
    onCompress: () -> Unit,
    onCopyTo: () -> Unit,
    onMoveTo: () -> Unit,
    onProperties: (List<FileMetadata>) -> Unit,
    onShare: (List<FileMetadata>) -> Unit,
    /** 按类型的二级动作（压缩包解压 / APK 安装 / APK 信息 / 内置查看） */
    onTypedAction: (String, FileMetadata) -> Unit = { _, _ -> },
) {
    val picked = focused.selectedItems
    val twoFiles = picked.size == 2 && picked.none { it.isDirectory }
    val anyDirectory = picked.any { it.isDirectory }
    val inArchive = focused.uri.scheme == "archive"
    // 单选时的类型化动作（与长按菜单同一套判定）
    val typedSingle = picked.singleOrNull()?.takeIf { !it.isDirectory }
    val typedIds = typedSingle?.let {
        TypeActions.typedActionIds(
            extension = it.extension,
            isDirectory = false,
            inArchive = inArchive,
            apkInstallable = it.uri.scheme == "local",
        )
    }.orEmpty()

    // MT 0x7f0c0034：前三项 = 复制 / 移动 / 删除（图标 22dp + 文字 14sp + 左右 padding 15dp）
    MtActionButton(MtIcon.COPY, crossPaneLabel("复制", focusSide)) { controller.copyToOther(focusSide) }
    MtActionButton(MtIcon.CUT, crossPaneLabel("移动", focusSide)) { controller.moveToOther(focusSide) }
    MtActionButton(MtIcon.DELETE, "删除", enabled = picked.isNotEmpty()) {
        // 压缩包内与列表删除走同一个确认框（BrowserDialogHost 里按 scheme 分支）：
        // 档案内删除是整包重写、不进回收站，不能一键直达。
        if (picked.isNotEmpty()) onDelete(picked)
    }
    MtActionButton(MtIcon.EDIT, "重命名", enabled = picked.isNotEmpty()) {
        picked.firstOrNull()?.let(onRename)
    }
    MtActionButton(MtIcon.ARCHIVE, "压缩", enabled = picked.isNotEmpty() && !inArchive) {
        if (picked.isNotEmpty()) onCompress()
    }
    // ---- 按类型的动作（MT：选中的是压缩包就给「解压」，是 APK 就给「安装 / APK 信息」）
    if (typedSingle != null && typedIds.isNotEmpty()) {
        if (typedIds.contains(TypeActions.ACTION_EXTRACT_HERE)) {
            MtActionButton(MtIcon.ARCHIVE, "解压") { onTypedAction(TypeActions.ACTION_EXTRACT_HERE, typedSingle) }
        }
        if (typedIds.contains(TypeActions.ACTION_INSTALL)) {
            MtActionButton(MtIcon.GET_APP, "安装") { onTypedAction(TypeActions.ACTION_INSTALL, typedSingle) }
        }
        if (typedIds.contains(TypeActions.ACTION_CONVERT_APK)) {
            MtActionButton(MtIcon.SAVE_ALT, "转为 APK") { onTypedAction(TypeActions.ACTION_CONVERT_APK, typedSingle) }
        }
        if (typedIds.contains(TypeActions.ACTION_APK_INFO)) {
            MtActionButton(MtIcon.ANDROID, "APK 信息") { onTypedAction(TypeActions.ACTION_APK_INFO, typedSingle) }
        }
        if (typedIds.contains(TypeActions.ACTION_OPEN_INTERNAL)) {
            MtActionButton(MtIcon.EYE, "查看") { onTypedAction(TypeActions.ACTION_OPEN_INTERNAL, typedSingle) }
        }
        // 文本 / 代码：唯一入口就是编辑器（v2.0.17 起没有单独的文本查看器）
        if (typedIds.contains(TypeActions.ACTION_EDIT_TEXT)) {
            MtActionButton(MtIcon.EDIT, "编辑") { onTypedAction(TypeActions.ACTION_EDIT_TEXT, typedSingle) }
        }
    }
    MtActionButton(MtIcon.COMPARE, "文件对比", enabled = twoFiles) { controller.startFileDiff(focusSide) }
    // MT 0x7f0c0025「选择当前目录」：复制 / 移动的目标改成「浏览后确认」
    MtActionButton(MtIcon.FOLDER, "复制到…", enabled = !inArchive, onClick = onCopyTo)
    MtActionButton(MtIcon.FOLDER, "移动到…", enabled = !inArchive, onClick = onMoveTo)
    MtActionButton(MtIcon.PASTE, "复制到剪贴板") { controller.copySelectionToClipboard(focusSide) }
    MtActionButton(MtIcon.BOOKMARK, "添加书签") { controller.addBookmark(focusSide) }
    // 多选也能看属性：已有的 MultiPropertiesDialog 只挂在长按菜单里，顶栏这里直接复用，
    // 不再把「选了 3 个文件想看合计大小」逼回长按路径。
    MtActionButton(MtIcon.INFO, "属性", enabled = picked.isNotEmpty()) {
        if (picked.isNotEmpty()) onProperties(picked)
    }
    MtActionButton(MtIcon.SHARE, "分享", enabled = !anyDirectory && !inArchive && picked.isNotEmpty()) {
        onShare(picked)
    }
}



/** 底栏文字按钮（多选工具栏用） */
@Composable
internal fun BottomTextCommand(label: String, onLongClick: (() -> Unit)? = null, onClick: () -> Unit) {
    val tapAction = onClick
    val longAction = onLongClick
    // v2.0.14：长按触发补震动（MT 的长按反馈）；长按超时由根部 ViewConfiguration 统一为 400ms
    val haptic = LocalHapticFeedback.current
    Box(
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .then(
                if (longAction != null) {
                    Modifier
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onLongPress = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    longAction()
                                },
                                onTap = { tapAction() },
                            )
                        }
                        .semantics {
                            role = Role.Button
                            onClick { tapAction(); true }
                            onLongClick { longAction(); true }
                        }
                } else Modifier.clickableNoRipple(onClick = tapAction),
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}
