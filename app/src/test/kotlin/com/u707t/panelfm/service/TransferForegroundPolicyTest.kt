package com.u707t.panelfm.service

import com.u707t.panelfm.core.transfer.TaskState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 前台服务启停决策（v2.7.4）。
 *
 * 回归点：真机崩溃
 * `ForegroundServiceDidNotStartInTimeException: Context.startForegroundService() did not then
 * call Service.startForeground()`。
 *
 * 根因是「任务在服务进前台之前就结束」时，调用方直接 `stopService` —— 服务被收走，
 * 永远没机会兑现系统给的 5 秒承诺。这组用例把「Starting 阶段不许 Stop」钉死。
 */
class TransferForegroundPolicyTest {

    @Test
    fun `有任务且服务未启动时请求启动`() {
        assertEquals(ForegroundAction.Start, foregroundAction(needed = true, status = TransferForegroundStatus.Stopped))
    }

    @Test
    fun `启动中不得停止服务`() {
        // 这一条就是崩溃根因：任务已结束，但服务还在兑现 5 秒承诺
        assertEquals(ForegroundAction.None, foregroundAction(needed = false, status = TransferForegroundStatus.Starting))
    }

    @Test
    fun `服务确实在前台且任务结束才停止`() {
        assertEquals(ForegroundAction.Stop, foregroundAction(needed = false, status = TransferForegroundStatus.Running))
    }

    @Test
    fun `失败与超时复位以便下一批重试`() {
        assertEquals(ForegroundAction.Reset, foregroundAction(needed = false, status = TransferForegroundStatus.Failed))
        assertEquals(ForegroundAction.Reset, foregroundAction(needed = false, status = TransferForegroundStatus.TimedOut))
    }

    @Test
    fun `已停止且无任务时什么都不做`() {
        assertEquals(ForegroundAction.None, foregroundAction(needed = false, status = TransferForegroundStatus.Stopped))
    }

    @Test
    fun `运行中再次需要前台时不重复启动`() {
        assertEquals(ForegroundAction.None, foregroundAction(needed = true, status = TransferForegroundStatus.Running))
        assertEquals(ForegroundAction.None, foregroundAction(needed = true, status = TransferForegroundStatus.Starting))
    }

    @Test
    fun `排队与取消中的任务占用前台，暂停与等冲突不占用`() {
        assertTrue(needsTransferForeground(TaskState.Queued))
        assertTrue(needsTransferForeground(running()))
        assertTrue(needsTransferForeground(TaskState.Cancelling))

        // 暂停 / 等待用户处理不消耗 dataSync 时间预算（系统限制按累计前台时长算）
        assertFalse(needsTransferForeground(TaskState.Paused))
        assertFalse(needsTransferForeground(TaskState.Done(ok = 1, skipped = 0, failed = 0, bytes = 1, elapsedMs = 1)))
    }

    private fun running() = TaskState.Running(
        index = 1,
        total = 1,
        currentName = "a.bin",
        doneBytes = 0,
        totalBytes = 1,
        speedBps = 0,
        etaSeconds = 0,
    )
}
