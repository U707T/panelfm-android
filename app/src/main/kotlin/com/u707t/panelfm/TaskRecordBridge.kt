package com.u707t.panelfm

import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.data.TaskRecord
import com.u707t.panelfm.core.data.TaskRecordDao
import com.u707t.panelfm.core.data.TaskRecordStatus
import com.u707t.panelfm.core.transfer.TaskState
import com.u707t.panelfm.core.transfer.TransferTask

/**
 * 传输任务 ↔ `task_record` 表的桥（v2.7.0「任务持久化 + 冷启动恢复」）。
 *
 * 为什么单独一层而不是直接写进 [AppContainer]：
 *  - 引擎在 `core:transfer`（纯 JVM，不依赖 Android），持久化必须留在 app 层；
 *  - 状态映射（`TaskState` → 字符串）与「什么时候落盘」是两个独立决定，
 *    放一起便于单测（映射是纯函数，见 [statusOf]）。
 *
 * 落盘时机（刻意很少）：
 *  - 入队：写一行 `QUEUED`（含 sources / destDir / destinations / 校验 / 冲突策略）；
 *  - 状态变化：只 UPDATE `status`，**不跟进度**（进度每秒几十次，写库纯属浪费）；
 *  - 终态：补 `ok/skipped/failed/bytes` 与 `ended_at`；
 *  - 移除：删行（用户已经处理过的任务不必留痕，避免表无限增长）。
 */
class TaskRecordBridge(private val dao: TaskRecordDao) {

    /** 入队：落一行。任何异常都不能影响入队本身（持久化是尽力而为）。 */
    fun onEnqueued(task: TransferTask) {
        runCatching {
            val request = task.request
            dao.insert(
                TaskRecord(
                    id = 0,
                    taskId = task.id,
                    op = request.op,
                    title = task.title,
                    status = TaskRecordStatus.QUEUED,
                    bytes = 0,
                    fileCount = request.sources.size,
                    startedAt = System.currentTimeMillis(),
                    endedAt = 0,
                    error = null,
                    sources = request.sources,
                    destDir = request.destDir,
                    verify = request.verify,
                    conflict = request.conflict,
                    okCount = 0,
                    skippedCount = 0,
                    failedCount = 0,
                    destinations = request.destinations,
                ),
            )
        }.onFailure { Logx.w("TaskRecord", "persist enqueue failed: ${it.message}") }
    }

    /** 状态变化：只推进 status（终态时补摘要）。 */
    fun onStateChanged(task: TransferTask, state: TaskState) {
        runCatching {
            val status = statusOf(state)
            if (state.isTerminal()) {
                val done = state as? TaskState.Done
                dao.updateOutcome(
                    taskId = task.id,
                    ok = done?.ok ?: 0,
                    skipped = done?.skipped ?: 0,
                    failed = done?.failureTotal ?: done?.failed ?: 0,
                    bytes = done?.bytes ?: 0,
                    // Wave B · A1：校验配置与实际结果一起落盘，任务从列表收走后历史仍可回看。
                    verifiedCount = done?.verifiedCount ?: 0,
                    failedVerify = done?.failedVerify ?: 0,
                )
                dao.updateStatus(task.id, status, error = errorOf(state), endedAt = System.currentTimeMillis())
            } else {
                dao.updateStatus(task.id, status)
            }
        }.onFailure { Logx.w("TaskRecord", "persist state failed: ${it.message}") }
    }

    /**
     * 任务从列表移除。
     *
     * ## 为什么只有「用户主动移除」才删行
     *
     * 引擎的移除有两条路：用户点「移除 / 清空」，以及**自动收场**（完成 / 取消后 8 秒）。
     * 两者语义完全不同：
     *  - 用户主动移除 = 「这条我不要了」→ 删行；
     *  - 自动收场 = 「UI 上不用再占位置」→ **不能删行**。删了就丢掉终态摘要
     *    （成功几项 / 失败几项 / 多久），历史与排障都靠它。
     *
     * 更关键的是**非终态**：任务跑到一半进程被杀时，行状态停在 RUNNING，
     * 冷启动靠它提示「有未完成的任务」。如果这时恰好被自动收场删掉，现场就没了。
     *
     * 因此这里按状态分流：终态只保留（由 `purgeFinishedBefore` 按 30 天清理），
     * 非终态也保留（等下次启动提示），只有「用户明确移除且已终态」才真删。
     */
    fun onRemoved(task: TransferTask) {
        val state = task.state.value
        if (!state.isTerminal()) {
            // 非终态被移除（用户取消后移除 / 清空）：保留行，冷启动仍能提示断点可续。
            runCatching { dao.updateStatus(task.id, TaskRecordStatus.CANCELLED) }
                .onFailure { Logx.w("TaskRecord", "persist cancel-on-remove failed: ${it.message}") }
            return
        }
        // 终态：**不删行**，等 30 天清理或用户清空任务列表时由上层决定。
        runCatching { dao.updateStatus(task.id, TaskRecordBridge.statusOf(state)) }
            .onFailure { Logx.w("TaskRecord", "persist remove failed: ${it.message}") }
    }

    /** 用户「清空任务列表」时**才**真正删行（明确表示不要这些历史了）。 */
    fun onCleared(task: TransferTask) {
        runCatching { dao.delete(task.id) }
            .onFailure { Logx.w("TaskRecord", "persist clear failed: ${it.message}") }
    }

    companion object {
        /** `TaskState` → `task_record.status`（纯函数，单测在 `TaskRecordBridgeTest`）。 */
        fun statusOf(state: TaskState): String = when (state) {
            TaskState.Queued -> TaskRecordStatus.QUEUED
            is TaskState.Running -> TaskRecordStatus.RUNNING
            TaskState.Paused -> TaskRecordStatus.PAUSED
            is TaskState.WaitingConflict -> TaskRecordStatus.WAITING
            TaskState.Cancelling -> TaskRecordStatus.RUNNING
            is TaskState.Done -> TaskRecordStatus.DONE
            is TaskState.Failed -> TaskRecordStatus.FAILED
            TaskState.Cancelled -> TaskRecordStatus.CANCELLED
        }

        fun errorOf(state: TaskState): String? = when (state) {
            is TaskState.Failed -> state.message
            is TaskState.Done -> state.note
            else -> null
        }
    }
}

private fun TaskState.isTerminal(): Boolean =
    this is TaskState.Done || this is TaskState.Failed || this is TaskState.Cancelled
