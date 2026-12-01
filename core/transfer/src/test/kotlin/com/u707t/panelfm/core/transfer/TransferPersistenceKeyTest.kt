package com.u707t.panelfm.core.transfer

import com.u707t.panelfm.core.model.ConflictInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * 持久化状态去重键（v2.7.0）。
 *
 * 为什么必须钉住：[TransferEngine.taskEvents] 在**进度更新时也会发射**（`Running` 是
 * data class，每 200ms 换一个值）。状态观察器拿这个键去重，键写错就有两种后果：
 *  - 键里混进进度字段 → 传输大文件时每秒对全部任务各写一次 SQLite（纯浪费，还跟传输抢 IO）；
 *  - 键太粗（例如所有终态都映射成同一个）→ 终态的 ok/failed 摘要写不进去。
 */
class TransferPersistenceKeyTest {

    @Test
    fun `同一任务两次进度更新产生相同键`() {
        val a = TaskState.Running(1, 10, "a.txt", 100, 1000, 50, 10)
        val b = TaskState.Running(2, 10, "b.txt", 200, 1000, 60, 8)
        assertEquals("进度字段不应参与去重", key(a), key(b))
    }

    @Test
    fun `状态种类变化时键变化`() {
        val running = TaskState.Running(1, 10, "a", 100, 1000, 0, -1)
        assertNotEquals(key(running), key(TaskState.Queued))
        assertNotEquals(key(running), key(TaskState.Paused))
        assertNotEquals(key(TaskState.Queued), key(TaskState.Paused))
    }

    @Test
    fun `终态摘要参与去重`() {
        val ok = TaskState.Done(ok = 3, skipped = 0, failed = 0, bytes = 100, elapsedMs = 5)
        val partial = TaskState.Done(ok = 1, skipped = 0, failed = 2, bytes = 100, elapsedMs = 5, note = "失败 2 项")
        assertNotEquals("不同结果的终态必须各自落库", key(ok), key(partial))
        // 同一个终态重复上报只写一次
        assertEquals(key(ok), key(ok.copy(elapsedMs = 999)))
    }

    @Test
    fun `失败原因参与去重`() {
        assertNotEquals(key(TaskState.Failed("disk full")), key(TaskState.Failed("permission denied")))
        assertEquals(key(TaskState.Failed("x")), key(TaskState.Failed("x")))
    }

    @Test
    fun `正在取消与进行中视为同一状态`() {
        // 与 TaskRecordBridge.statusOf 的口径一致：取消收尾前仍算「还在路上」
        assertEquals(key(TaskState.Running(1, 1, "", 0, 0, 0, -1)), key(TaskState.Cancelling))
    }

    @Test
    fun `等待冲突与已暂停各自独立`() {
        val waiting = TaskState.WaitingConflict(conflict())
        assertNotEquals(key(waiting), key(TaskState.Paused))
        assertNotEquals(key(waiting), key(TaskState.Queued))
    }

    // 直接调用生产代码里的真实映射（internal，同模块可见）——
    // 复制一份到测试里等于没测：改了实现测试照样绿。
    private fun key(state: TaskState): String = persistenceKeyOf(state)

    private fun conflict() = ConflictInfo(
        index = 0, total = 1, sourceName = "a", sourceSize = 1, sourceModified = 0,
        destName = "a", destSize = 1, destModified = 0, isDirectory = false,
        isMove = false, sourceIsDirectory = false, token = 1,
    )
}
