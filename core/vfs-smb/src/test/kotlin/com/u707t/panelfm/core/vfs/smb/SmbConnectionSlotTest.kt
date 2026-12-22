package com.u707t.panelfm.core.vfs.smb

import com.hierynomus.mserref.NtStatus
import com.u707t.panelfm.core.vfs.VfsException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 第 5 批 🟡4 + 🔵2：连接槽（假 client 上的生命周期）。
 *
 * 旧实现的两个洞：
 *  - `connectIfNeeded` 只看 TCP `isConnected`，而「会话 / 共享已删除」这类状态**不会关 socket**
 *    → 失效后永不重连，每个操作都失败到进程重启；
 *  - `close()` 与首开没有同步 → close() 期间建好的连接没人再关（孤儿连接 + 泄漏句柄）。
 *
 * 这里用假连接（字符串）验证「一次失效状态后连接被丢弃、下一次调用重新 connect」。
 */
class SmbConnectionSlotTest {

    private class FakeClient {
        val opened = mutableListOf<String>()
        val closed = mutableListOf<String>()
        var healthy = true
        /** `open()` 执行期间发生的「外部变化」（模拟并发首开竞态）。 */
        var duringOpen: (() -> Unit)? = null

        fun slot() = SmbConnectionSlot(
            open = {
                val name = "conn-${opened.size + 1}"
                opened += name
                duringOpen?.invoke()
                name
            },
            healthy = { healthy },
            close = { closed += it },
        )
    }

    @Test
    fun `复用健康连接，不重复建`() {
        val client = FakeClient()
        val slot = client.slot()
        assertEquals("conn-1", slot.obtain())
        assertEquals("conn-1", slot.obtain())
        assertEquals(listOf("conn-1"), client.opened)
        assertEquals(1, slot.openCount)
    }

    @Test
    fun `不健康时自动重建并关掉旧连接`() {
        val client = FakeClient()
        val slot = client.slot()
        val first = slot.obtain()
        client.healthy = false
        val second = slot.obtain()
        assertEquals("conn-1", first)
        assertEquals("conn-2", second)
        assertEquals(listOf("conn-1"), client.closed)
    }

    @Test
    fun `一次失效状态后连接被丢弃，下一次调用重新 connect`() {
        val client = FakeClient()
        val slot = client.slot()
        val before = slot.obtain()
        assertEquals(1, slot.openCount)

        // 真机上就是这一条：STATUS_NETWORK_NAME_DELETED（共享被删 / 会话过期）
        if (smbSessionInvalidation(NtStatus.STATUS_NETWORK_NAME_DELETED)) slot.drop()

        assertTrue("旧连接必须真的被关掉（否则泄漏会话）", before in client.closed)
        assertEquals(1, slot.openCount)

        val after = slot.obtain()
        assertEquals("失效后必须重新 connect", 2, slot.openCount)
        assertEquals("conn-2", after)
        assertTrue(after != before)
    }

    @Test
    fun `close 之后不再发布新连接且立刻关掉刚建好的`() {
        val client = FakeClient()
        val slot = client.slot()
        val first = slot.obtain()
        slot.closeAll()
        assertEquals(listOf(first), client.closed)
        assertTrue(slot.isClosed)

        var thrown: Throwable? = null
        try {
            slot.obtain()
        } catch (e: Throwable) {
            thrown = e
        }
        assertTrue("已关闭的槽不能再建连接：$thrown", thrown is VfsException.Network)
        assertEquals(
            "关闭后新建的连接必须立刻关掉，不能成为孤儿",
            listOf(first, "conn-2"),
            client.closed,
        )
        assertEquals("关闭后不保留任何连接", null, slot.current())
    }

    @Test
    fun `drop 可以重复调用且没有连接时是空操作`() {
        val client = FakeClient()
        val slot = client.slot()
        slot.drop()
        assertEquals(emptyList<String>(), client.closed)

        slot.obtain()
        slot.drop()
        slot.drop()
        assertEquals(1, client.closed.size)
        assertEquals(1, slot.openCount)
    }

    @Test
    fun `并发首开只保留一条连接，多出来的立刻关闭`() {
        val client = FakeClient()
        val slot = client.slot()
        val published = slot.obtain()
        assertEquals("conn-1", published)

        // 竞态：预检时连接已不健康 → 进入 open()；等 open() 期间另一个并发首开
        // 已经发布了健康连接（这里用回调模拟）→ 自己这份必须立刻关掉、复用对方那份。
        client.healthy = false
        client.duringOpen = { client.healthy = true }
        val reused = slot.obtain()

        assertEquals("应复用已发布的健康连接", "conn-1", reused)
        assertEquals("多出来的连接必须立刻关闭（否则泄漏会话）", listOf("conn-2"), client.closed)
        assertEquals(2, slot.openCount)
        assertEquals("conn-1", slot.current())
    }
}
