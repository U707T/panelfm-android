package com.u707t.panelfm.ui.preview

import com.u707t.panelfm.core.vfs.FileMetadata

/** 同一轮分页的数量、key 和内容共用这份快照，不能在回调中重新读取可变列表状态。 */
internal class ImagePreviewSnapshot(items: List<FileMetadata>) {
    private val items = items.toList()

    val size: Int get() = items.size

    fun itemAt(page: Int): FileMetadata? = items.getOrNull(page)

    // Pager 更新期间仍可能查询旧范围。缺页用 Int 作临时 key，与真实 URI String 不冲突，
    // 不把多个越界页都映射到首图，也不向内容回调提供错误的图片。
    fun keyAt(page: Int): Any = itemAt(page)?.uri?.toString() ?: page
}
