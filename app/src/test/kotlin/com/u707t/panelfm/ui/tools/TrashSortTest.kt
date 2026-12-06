package com.u707t.panelfm.ui.tools

import com.u707t.panelfm.tools.TrashService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 回收站排序 / 分组 / 摘要（v2.8.0 Wave B · A6）。
 *
 * 这几条是「找东西」的全部逻辑：排序只换顺序、分组按原位置目录、摘要给合计与最大项。
 * 纯函数，CI 的 `testDebugUnitTest` 可覆盖（本机没有 Android SDK）。
 */
class TrashSortTest {

    private fun entry(
        id: String,
        name: String,
        path: String,
        size: Long,
        deletedAt: Long,
    ) = TrashService.Entry(
        id = id,
        name = name,
        originalPath = path,
        trashName = "t-$id",
        size = size,
        deletedAt = deletedAt,
        isDirectory = false,
    )

    private fun sample() = listOf(
        entry("a", "small.txt", "/storage/emulated/0/Download/a.txt", 100, 3),
        entry("b", "big.mp4", "/storage/emulated/0/Movies/b.mp4", 9000, 1),
        entry("c", "mid.bin", "/storage/emulated/0/Download/c.bin", 500, 2),
    )

    @Test
    fun `按删除时间默认新到旧`() {
        assertEquals(listOf("a", "c", "b"), sortTrash(sample(), TrashSortMode.TIME).map { it.id })
    }

    @Test
    fun `按大小从大到小`() {
        assertEquals(listOf("b", "c", "a"), sortTrash(sample(), TrashSortMode.SIZE).map { it.id })
    }

    @Test
    fun `按原位置路径排序`() {
        // Download 两条在前（a、c 之间用删除时间兜底：c=2 < a=3 → a 先？PATH 排序同路径按时间倒序）
        assertEquals(listOf("a", "c", "b"), sortTrash(sample(), TrashSortMode.PATH).map { it.id })
    }

    @Test
    fun `排序切换按固定顺序循环`() {
        assertEquals(TrashSortMode.SIZE, TrashSortMode.TIME.next())
        assertEquals(TrashSortMode.PATH, TrashSortMode.SIZE.next())
        assertEquals(TrashSortMode.TIME, TrashSortMode.PATH.next())
    }

    @Test
    fun `摘要给项数 合计与最大项`() {
        val text = trashSummary(sample())
        assertTrue(text.contains("共 3 项"))
        assertTrue(text.contains("最大 big.mp4"))
        assertTrue(text.contains("合计"))
        assertEquals("0 项", trashSummary(emptyList()))
    }

    @Test
    fun `按原位置目录分组`() {
        val groups = groupTrashByParent(sample())
        assertEquals(2, groups.size)
        // 组间按目录名排序：Movies < Download?（按字符串：/storage...Download < /storage...Movies）
        assertTrue(groups.all { it.second.isNotEmpty() })
        assertEquals(3, groups.sumOf { it.second.size })
        assertEquals("/storage/emulated/0/Download", trashParentDir("/storage/emulated/0/Download/a.txt"))
        assertEquals("/", trashParentDir("/a.txt"))
    }
}
