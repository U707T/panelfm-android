package com.u707t.panelfm.ui.browser

import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.VfsUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「跳转到文件」/「搜索结果定位」的加载后定位：
 * 目标必须等**新目录的列表**回来才落成「高亮 + 滚动」，不能在旧列表上就把请求消费掉；
 * 而且要**只高亮、不进多选**（v2.5.13：定位是提示，不是操作意图）。
 */
class RevealAfterLoadTest {

    private fun file(path: String) = FileMetadata(
        uri = VfsUri.parse("local://emulated/$path"),
        name = path.substringAfterLast('/'),
        isDirectory = false,
    )

    @Test
    fun `目标在新列表里时高亮并滚动，不进多选`() {
        val target = file("Download/a.txt").uri.toString()
        val state = PaneState(revealUri = target)
        val loaded = listOf(file("Download/b.txt"), file("Download/a.txt"))

        val after = state.applyPendingReveal(loaded)

        assertEquals(target, after.locatedUri)
        // 关键：定位不能写选择集 —— 否则顶栏「已选 1」、单击变切换、批量动作全部跟着变
        assertTrue(after.selection.isEmpty())
        assertFalse(after.hasSelection)
        assertEquals(target, after.scrollToUri)
        assertNull(after.revealUri)
    }

    @Test
    fun `定位成功时清掉旧的多选与锚点`() {
        val target = file("Download/a.txt").uri.toString()
        val old = file("Download/b.txt").uri.toString()
        val state = PaneState(revealUri = target, selection = setOf(old), selectionAnchor = old, tapAnchor = old)
        val after = state.applyPendingReveal(listOf(file("Download/a.txt"), file("Download/b.txt")))

        assertEquals(target, after.locatedUri)
        assertTrue(after.selection.isEmpty())
        assertNull(after.selectionAnchor)
        assertNull(after.tapAnchor)
    }

    @Test
    fun `目标不在新列表里时只清请求不动已有选择`() {
        val keep = file("Download/keep.txt").uri.toString()
        val state = PaneState(revealUri = file("Download/gone.txt").uri.toString(), selection = setOf(keep))
        val after = state.applyPendingReveal(listOf(file("Download/other.txt")))

        assertNull(after.revealUri)
        assertEquals(setOf(keep), after.selection)
        assertNull(after.locatedUri)
        assertNull(after.scrollToUri)
    }

    @Test
    fun `没有待定位请求时原样返回`() {
        val state = PaneState()
        assertSame(state, state.applyPendingReveal(listOf(file("x.txt"))))
    }

    @Test
    fun `目录同样可以定位`() {
        val dir = FileMetadata.dir(VfsUri.parse("local://emulated/Download/Sub"), "Sub")
        val state = PaneState(revealUri = dir.uri.toString())
        val after = state.applyPendingReveal(listOf(dir))
        assertEquals(dir.uri.toString(), after.locatedUri)
        assertTrue(after.selection.isEmpty())
        assertEquals(dir.uri.toString(), after.scrollToUri)
    }

    @Test
    fun `目标被过滤掉后高亮跟着消失`() {
        val target = file("Download/a.txt")
        val state = PaneState(locatedUri = target.uri.toString())

        // 刷新后目标不在列表里（被删 / 被过滤）：留着就是一条指向空气的高亮
        assertNull(state.withLocatedPruned(listOf(file("Download/b.txt"))).locatedUri)
        // 目标还在：高亮保留（普通刷新不该把提示掐掉）
        assertEquals(target.uri.toString(), state.withLocatedPruned(listOf(target)).locatedUri)
    }

    @Test
    fun `高亮可以单独清掉，不碰选择集`() {
        val target = file("Download/a.txt").uri.toString()
        val keep = file("Download/b.txt").uri.toString()
        val state = PaneState(locatedUri = target, selection = setOf(keep))

        val after = state.withLocatedCleared()

        assertNull(after.locatedUri)
        assertEquals(setOf(keep), after.selection)
        // 没有高亮时返回同一实例（避免无意义的状态写入 / 重组）
        assertSame(after, after.withLocatedCleared())
    }
}
