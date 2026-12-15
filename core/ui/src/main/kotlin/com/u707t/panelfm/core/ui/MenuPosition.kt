package com.u707t.panelfm.core.ui

internal data class MenuPosition(val x: Int, val y: Int)

/** 用实际窗口坐标居中。分屏过窄时先压缩留白，再让菜单贴边。 */
internal fun menuAboveAnchor(
    anchorLeft: Int,
    anchorRight: Int,
    anchorTop: Int,
    windowWidth: Int,
    windowHeight: Int,
    menuWidth: Int,
    menuHeight: Int,
    gap: Int,
): MenuPosition {
    val freeX = (windowWidth - menuWidth).coerceAtLeast(0)
    val freeY = (windowHeight - menuHeight).coerceAtLeast(0)
    val margin = minOf(gap, freeX / 2)
    return MenuPosition(
        x = ((anchorLeft + anchorRight - menuWidth) / 2).coerceIn(margin, freeX - margin),
        y = (anchorTop - gap - menuHeight).coerceIn(0, freeY),
    )
}
