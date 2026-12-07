package com.u707t.panelfm.ui.browser

/** 关闭回调可能来自旧布局；非法下标和最后一个标签均保持原列表。 */
internal fun <T> tabsAfterClose(tabs: List<T>, index: Int, expectedTabs: List<T> = tabs): List<T> {
    if (tabs !== expectedTabs || tabs.size <= 1 || index !in tabs.indices) return tabs
    return tabs.toMutableList().also { it.removeAt(index) }
}

/** 关闭左侧标签时保留当前项；关闭当前末项时回到左邻居。 */
internal fun closeTabNewActive(activeTab: Int, closeIndex: Int, tabCountAfter: Int): Int {
    val shifted = if (closeIndex < activeTab) activeTab - 1 else activeTab
    return shifted.coerceIn(0, (tabCountAfter - 1).coerceAtLeast(0))
}
