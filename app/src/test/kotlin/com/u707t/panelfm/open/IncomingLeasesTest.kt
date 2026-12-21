package com.u707t.panelfm.open

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 预览 / 编辑器副本的租约（2026-12-22 审计复核 🔵3）。
 *
 * 之前 `AppRoot` 进预览前就 `consume()`，那一份副本立刻退化成普通缓存文件，
 * 下一次容量清理（512 MB）会把正在看的东西删掉。租约是「这一份还在用」的唯一记录，
 * 所以它必须：① 可重入；② 最后一个归还才算解除；③ 快照能直接并进清理的保护集合。
 */
class IncomingLeasesTest {

    @Test
    fun `登记后出现在保护集合里，归还后消失`() {
        val leases = IncomingLeases()
        assertTrue("初始为空", leases.names().isEmpty())

        leases.acquire("a.mp4")
        assertEquals(setOf("a.mp4"), leases.names())

        assertTrue("唯一的租约归还后应解除", leases.release("a.mp4"))
        assertTrue("解除后不再保护", leases.names().isEmpty())
    }

    @Test
    fun `同一份被两处同时打开时先退出的一处不会撤掉租约`() {
        val leases = IncomingLeases()
        leases.acquire("a.pdf")
        assertEquals(2, leases.acquire("a.pdf"))

        assertFalse("还有一处在用，不能解除", leases.release("a.pdf"))
        assertEquals(setOf("a.pdf"), leases.names())

        assertTrue("最后一处退出才解除", leases.release("a.pdf"))
        assertTrue(leases.names().isEmpty())
    }

    @Test
    fun `多还一次不抛异常也不会泄漏计数`() {
        val leases = IncomingLeases()
        leases.acquire("a.txt")
        assertTrue(leases.release("a.txt"))
        // 退出回调被调用两次（例如预览与编辑器都释放同一份）：不能崩，也不能把名字留在集合里。
        assertTrue(leases.release("a.txt"))
        assertTrue(leases.names().isEmpty())

        // 多还之后重新登记仍然从 1 开始计数（计数不能变成负数）。
        leases.acquire("a.txt")
        assertEquals(setOf("a.txt"), leases.names())
        assertTrue(leases.release("a.txt"))
    }

    @Test
    fun `空名字不登记`() {
        val leases = IncomingLeases()
        assertEquals(0, leases.acquire(""))
        assertTrue(leases.names().isEmpty())
    }

    @Test
    fun `快照与内部集合解耦`() {
        val leases = IncomingLeases()
        leases.acquire("a.txt")
        val snapshot = leases.names()
        leases.acquire("b.txt")
        assertEquals("快照不应随后续登记变化", setOf("a.txt"), snapshot)
        assertEquals(setOf("a.txt", "b.txt"), leases.names())
    }
}
