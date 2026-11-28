package com.u707t.panelfm.ui.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 状态提示队列的**身份语义**（v2.6.0）：
 *
 * 旧实现拿文案本身当界面计时 key —— 连着来两条一模一样的消息时，第一条消费掉之后
 * 文案没变，计时 effect 不会重启，第二条就永远停在屏幕上，只能手点「知道了」。
 * 现在每条消息带唯一 id，界面按 id 计时；消费也带 id，晚到的一次不会吃掉下一条。
 */
class StatusQueueTest {

    @Test
    fun `连续两条相同文案是两条独立消息`() {
        val first = StatusMessage(1, "已复制 2 项")
        val second = StatusMessage(2, "已复制 2 项")
        assertNotEquals("相同文案必须是不同条目（id 才是身份）", first, second)

        var queue = statusQueuePush(emptyList(), first)
        queue = statusQueuePush(queue, second)
        assertEquals(listOf(first, second), queue)

        // 第一条消费后队首换成第二条的 id —— 界面据此重启计时（旧实现此处文案不变 → 卡死）
        queue = statusQueueConsume(queue, first.id)
        assertEquals(second, queue.firstOrNull())
    }

    @Test
    fun `消费必须匹配队首 id，晚到的计时器或点击不会吃掉下一条`() {
        val a = StatusMessage(1, "A")
        val b = StatusMessage(2, "B")
        val queue = listOf(a, b)

        val afterA = statusQueueConsume(queue, a.id)
        assertEquals(listOf(b), afterA)

        // A 已经被正常消费过一次：用户点击与计时器同时到达时，第二次必须空操作
        assertSame(afterA, statusQueueConsume(afterA, a.id))
        // 不存在的 id 同样不动队列
        assertSame(afterA, statusQueueConsume(afterA, 999))
        // 队首自己的 id 才消费
        assertTrue(statusQueueConsume(afterA, b.id).isEmpty())
    }

    @Test
    fun `空队列消费是空操作`() {
        val empty = emptyList<StatusMessage>()
        assertSame(empty, statusQueueConsume(empty, 1))
    }

    @Test
    fun `超过上限丢最老的，最新消息一定保留`() {
        var queue = emptyList<StatusMessage>()
        repeat(STATUS_QUEUE_LIMIT + 4) { queue = statusQueuePush(queue, StatusMessage(it.toLong(), "消息$it")) }
        assertEquals(STATUS_QUEUE_LIMIT, queue.size)
        assertEquals((STATUS_QUEUE_LIMIT + 3).toLong(), queue.last().id)
        assertTrue(queue.none { it.id < 4 })
    }
}
