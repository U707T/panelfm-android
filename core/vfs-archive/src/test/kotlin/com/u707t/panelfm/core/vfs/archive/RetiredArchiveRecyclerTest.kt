package com.u707t.panelfm.core.vfs.archive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 第 6 批 🟡3：退役挂载「只进不出」。
 *
 * 纯 JVM 单测（假时钟 + 假 AutoCloseable），锁住 [RetiredArchiveRecycler] 的三条语义：
 *  - 宽限期内**不许**关（后台 reader 可能还在读上一代）；
 *  - 退役数量超过上限时，最旧的立刻关（有界，不能无限增长）；
 *  - 宽限期一到，`sweep` 关掉到期的那一代，`closeAll` 收掉全部（容器退出）。
 */
class RetiredArchiveRecyclerTest {

    private class FakeArchive(val name: String) : AutoCloseable {
        var closed = false
            private set

        override fun close() { closed = true }
    }

    @Test
    fun `宽限期内不关：落后一代仍在读时不能被回收`() {
        val rec = RetiredArchiveRecycler<FakeArchive>(maxRetired = 4, graceMillis = 1_000)
        val a = FakeArchive("a")
        assertEquals(0, rec.retire(a, now = 0))
        assertFalse("刚退役不许立刻关", a.closed)

        assertEquals("宽限期内 sweep 不关任何东西", 0, rec.sweep(now = 999))
        assertFalse(a.closed)
        assertEquals("到点才关", 1, rec.sweep(now = 1_000))
        assertTrue(a.closed)
        assertEquals("关掉后计数归零", 0, rec.size)
    }

    @Test
    fun `有界：退役超过上限就关最旧的`() {
        val rec = RetiredArchiveRecycler<FakeArchive>(maxRetired = 3, graceMillis = 60_000)
        val first = FakeArchive("1")
        val second = FakeArchive("2")
        val third = FakeArchive("3")
        assertEquals("上限内退役不关任何东西", 0, rec.retire(first, now = 0))
        assertEquals(0, rec.retire(second, now = 1))
        assertEquals("刚好到上限仍不关", 0, rec.retire(third, now = 2))
        assertEquals(3, rec.size)
        assertFalse("宽限期内且未超限的一代不该被关", first.closed)

        // 第四代进来后总数仍被压在 3：最旧的那代立刻关掉（宽限期让位于「不无限增长」）
        assertEquals("超限时最旧的一代必须还回去", 1, rec.retire(FakeArchive("4"), now = 3))
        assertTrue("最旧的一代应被关闭", first.closed)
        assertFalse("仍在宽限期内的次旧一代不该被关", second.closed)
        assertEquals(3, rec.size)
    }

    @Test
    fun `closeAll 收掉全部退役实例`() {
        val rec = RetiredArchiveRecycler<FakeArchive>(maxRetired = 8, graceMillis = 60_000)
        val items = (1..3).map { FakeArchive("$it") }
        items.forEachIndexed { i, item -> rec.retire(item, now = i.toLong()) }

        assertEquals(3, rec.closeAll())
        items.forEach { assertTrue("${it.name} 应已关闭", it.closed) }
        assertEquals(0, rec.size)
    }

    @Test
    fun `重复关闭安全：sweep 与 closeAll 叠加不会二次伤害`() {
        val rec = RetiredArchiveRecycler<FakeArchive>(maxRetired = 8, graceMillis = 0)
        val a = FakeArchive("a")
        rec.retire(a, now = 0)
        assertEquals(1, rec.sweep(now = 10))
        assertEquals("已经关过的不再出现", 0, rec.closeAll())
        assertTrue(a.closed)
    }
}
