package com.u707t.panelfm

import com.u707t.panelfm.core.data.TaskRecordStatus
import com.u707t.panelfm.core.model.ConflictInfo
import com.u707t.panelfm.core.transfer.TaskState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 任务持久化的状态映射（v2.7.0）。
 *
 * 这一层是「冷启动能不能正确提示可继续」的唯一判定点：
 * `TaskRecordStatus.UNFINISHED` 里的状态才会被 `unfinished()` 选中并提示用户，
 * 所以映射写错一个分支 = 要么漏提示（用户的现场白丢），要么误提示（每次启动都报「有未完成任务」）。
 */
class TaskRecordBridgeTest {

    @Test
    fun `进行中的状态映射为非终态`() {
        assertEquals(TaskRecordStatus.QUEUED, TaskRecordBridge.statusOf(TaskState.Queued))
        assertEquals(TaskRecordStatus.PAUSED, TaskRecordBridge.statusOf(TaskState.Paused))
        assertEquals(
            TaskRecordStatus.RUNNING,
            TaskRecordBridge.statusOf(
                TaskState.Running(1, 10, "a.txt", 100, 1000, 0, -1),
            ),
        )
        // 等待冲突也是「还在路上」：用户关掉对话框前任务没结束
        assertEquals(
            TaskRecordStatus.WAITING,
            TaskRecordBridge.statusOf(TaskState.WaitingConflict(conflict())),
        )
        // 正在取消 = 还没落终态（收尾前进程被杀仍应提示）
        assertEquals(TaskRecordStatus.RUNNING, TaskRecordBridge.statusOf(TaskState.Cancelling))
    }

    @Test
    fun `终态映射为终态`() {
        assertEquals(
            TaskRecordStatus.DONE,
            TaskRecordBridge.statusOf(
                TaskState.Done(ok = 3, skipped = 0, failed = 0, bytes = 100, elapsedMs = 5),
            ),
        )
        assertEquals(TaskRecordStatus.FAILED, TaskRecordBridge.statusOf(TaskState.Failed("boom")))
        assertEquals(TaskRecordStatus.CANCELLED, TaskRecordBridge.statusOf(TaskState.Cancelled))
    }

    @Test
    fun `非终态都在 UNFINISHED 集合里，终态都不在`() {
        val states = listOf(
            TaskState.Queued,
            TaskState.Running(0, 0, "", 0, 0, 0, -1),
            TaskState.Paused,
            TaskState.WaitingConflict(conflict()),
            TaskState.Cancelling,
        )
        states.forEach {
            val status = TaskRecordBridge.statusOf(it)
            assertEquals("$it 应算未完成", true, status in TaskRecordStatus.UNFINISHED)
        }
        listOf(
            TaskState.Done(1, 0, 0, 1, 1),
            TaskState.Failed("x"),
            TaskState.Cancelled,
        ).forEach {
            val status = TaskRecordBridge.statusOf(it)
            assertEquals("$it 应算已完成", true, status in TaskRecordStatus.FINISHED)
        }
    }

    @Test
    fun `错误文案只对失败与部分失败有值`() {
        assertEquals("disk full", TaskRecordBridge.errorOf(TaskState.Failed("disk full")))
        assertEquals(
            "失败 2 项",
            TaskRecordBridge.errorOf(TaskState.Done(1, 0, 2, 10, 3, note = "失败 2 项")),
        )
        // 正常完成（note = null）不写错误列
        assertNull(TaskRecordBridge.errorOf(TaskState.Done(1, 0, 0, 10, 3)))
        assertNull(TaskRecordBridge.errorOf(TaskState.Cancelled))
        assertNull(TaskRecordBridge.errorOf(TaskState.Paused))
    }

    private fun conflict() = ConflictInfo(
        index = 0,
        total = 1,
        sourceName = "a.txt",
        sourceSize = 10,
        sourceModified = 0,
        destName = "a.txt",
        destSize = 20,
        destModified = 0,
        isDirectory = false,
        isMove = false,
        sourceIsDirectory = false,
        token = 1,
    )
}
