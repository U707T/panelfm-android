package com.u707t.panelfm.ui.tools

import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.ui.browser.PaneSide
import com.u707t.panelfm.ui.browser.PaneState

// ================================================================================================
// 「已安装应用 → 导出 / 提取安装包」的目标选择纯逻辑。
//
// 为什么单独成文件：候选目录（去重）、自定义路径解析、写前空间预检这三块都是纯字符串 /
// 数字运算，放在 composable 里既不能单测，也没法在「导出前」与「导出中」复用同一套口径。
// 这里**不引用 Android / Compose**，单测直接跑 JVM。
// ================================================================================================

/**
 * 一个可选的导出目录。
 *
 * @param side 导出完成后「定位」要用哪个窗格；自定义路径落在当前窗格所在存储上，同样用它
 * @param uri 目标目录（保留 `?c=` 连接号，远端多账号才能定位到同一会话）
 * @param label 单选行上的短标签（当前窗格 / 另一窗格 / 自定义路径）
 */
internal data class ExportDestination(
    val side: PaneSide,
    val uri: VfsUri,
    val label: String,
)

/**
 * 导出位置候选：当前窗格永远排第一（默认选中），另一窗格**只有路径不同才出现**。
 *
 * 两个窗格停在同一目录时没必要给用户两个看起来一样的选项；保留当前窗格即可。
 * 「相同」按挂载点（scheme / authority / 连接号）+ 规范化路径判断，尾斜杠不算差异。
 */
internal fun exportDestinations(
    focused: PaneState,
    other: PaneState,
    focusedSide: PaneSide,
): List<ExportDestination> = buildList {
    add(ExportDestination(focusedSide, focused.uri, "当前窗格"))
    if (!sameExportDirectory(focused.uri, other.uri)) {
        add(ExportDestination(focusedSide.other, other.uri, "另一窗格"))
    }
}

/** 两个 URI 是否指向同一目录（同挂载 + 同一路径；尾斜杠不算差异） */
internal fun sameExportDirectory(a: VfsUri, b: VfsUri): Boolean {
    if (!a.sameMount(b)) return false
    return normalizeExportPath(a.path) == normalizeExportPath(b.path)
}

private fun normalizeExportPath(path: String): String =
    path.trimEnd('/').ifEmpty { "/" }

/**
 * 把用户输入的自定义目录解析成 VFS URI。
 *
 *  - 空白 → null（调用方提示「请填写目录」，不开始导出）；
 *  - 以 `/` 开头 = **锚点存储内**的绝对路径（`withPath`，scheme / authority / 连接号沿用锚点）；
 *  - 其余 = 相对锚点目录的路径（`child`）。
 *
 * `..` / `.` 按 [VfsUri] 的现有语义**原样保留**（不做段级归一化）：路径解析交给各协议实现，
 * 与历史记录 / 书签里的路径口径一致。单测固定了这几种输入的结果。
 */
internal fun resolveExportPath(anchor: VfsUri, typed: String): VfsUri? {
    val text = typed.trim()
    if (text.isEmpty()) return null
    return if (text.startsWith("/")) anchor.withPath(text) else anchor.child(text)
}

/**
 * 写前剩余空间预检：需要空间超过可用空间的 105% 时返回给用户看的文案，否则 null。
 *
 * 留 5% 余量是因为文件系统元数据 / 块对齐还会额外占用一点；`needed` 按**产物实际字节数**
 * 传入（split 包按缓存里打好的 `.apks` 大小算）。
 *
 * @param free 可用字节数；**负数 = 空间未知**（协议没实现 `space()`），此时不拦
 * @return null = 允许写；非 null = 「空间不足：需要 X / 可用 Y」，此时一个字节都不要写
 */
internal fun exportSpaceError(needed: Long, free: Long): String? {
    if (needed <= 0L || free < 0L) return null
    // 整数比较避免浮点误差（1.05 是二进制无限小数）；极大值退回 Double，总比溢出成负数好
    val insufficient = if (free > Long.MAX_VALUE / 105 || needed > Long.MAX_VALUE / 100) {
        needed.toDouble() > free.toDouble() * 1.05
    } else {
        needed * 100L > free * 105L
    }
    return if (insufficient) "空间不足：需要 ${Fmt.size(needed)} / 可用 ${Fmt.size(free)}" else null
}
