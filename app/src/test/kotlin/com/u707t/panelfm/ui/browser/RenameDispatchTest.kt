package com.u707t.panelfm.ui.browser

import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.VfsUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「重命名」入口分流（顶栏 / 长按菜单 / 多选底栏共用）。
 *
 * 回归点：旧实现**先判压缩包**，于是压缩包里多选后点「重命名」只改了长按的那一项，
 * 其余静默不动 —— 用户观感就是「批量重命名用不了」。
 */
class RenameDispatchTest {

    private fun file(name: String) = FileMetadata(
        uri = VfsUri.of("local", "emulated", "/tmp/$name"),
        name = name,
        isDirectory = false,
    )

    @Test
    fun `多选走批量`() {
        val items = listOf(file("a.txt"), file("b.txt"), file("c.txt"))
        val dispatch = renameDispatchFor(items, inArchive = false)
        assertTrue(dispatch is RenameDispatch.Batch)
        assertEquals(3, (dispatch as RenameDispatch.Batch).items.size)
    }

    @Test
    fun `压缩包内多选同样走批量`() {
        val items = listOf(file("a.txt"), file("b.txt"))
        val dispatch = renameDispatchFor(items, inArchive = true)
        assertTrue("压缩包内多选必须走批量，不能只改第一项", dispatch is RenameDispatch.Batch)
    }

    @Test
    fun `压缩包内单选走包内重命名`() {
        val dispatch = renameDispatchFor(listOf(file("a.txt")), inArchive = true)
        assertTrue(dispatch is RenameDispatch.InsideArchive)
        assertEquals("a.txt", (dispatch as RenameDispatch.InsideArchive).item.name)
    }

    @Test
    fun `普通单选走单项重命名`() {
        val dispatch = renameDispatchFor(listOf(file("a.txt")), inArchive = false)
        assertTrue(dispatch is RenameDispatch.Single)
    }

    @Test
    fun `没有目标时什么都不做而不是崩掉`() {
        // 旧实现在「选择集与列表取交集后为空」时走 `picked.first()` → NoSuchElementException
        assertEquals(RenameDispatch.None, renameDispatchFor(emptyList(), inArchive = false))
        assertEquals(RenameDispatch.None, renameDispatchFor(emptyList(), inArchive = true))
    }
}
