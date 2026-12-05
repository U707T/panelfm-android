package com.u707t.panelfm.service

import com.u707t.panelfm.core.transfer.TaskState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Paused tasks and dialogs waiting for a user do not consume the dataSync time budget. */
internal fun needsTransferForeground(state: TaskState): Boolean =
    state == TaskState.Queued || state is TaskState.Running || state is TaskState.Cancelling

/**
 * 前台服务的真实生命周期状态。
 *
 * `startForegroundService()` 只是「请求已被系统接受」，不等于已经在前台 ——
 * 调用方必须观察这个状态，不能把 startService 的返回值当成结论。
 */
enum class TransferForegroundStatus { Stopped, Starting, Running, Failed, TimedOut }

/** Service lifecycle is asynchronous; callers must observe this state instead of trusting startService(). */
object TransferForegroundState {
    private val mutableStatus = MutableStateFlow(TransferForegroundStatus.Stopped)
    val status: StateFlow<TransferForegroundStatus> = mutableStatus
    internal fun publish(value: TransferForegroundStatus) { mutableStatus.value = value }
}

/** 调用方（AppContainer）该对服务做什么。 */
internal enum class ForegroundAction {
    /** 什么都不做。 */
    None,

    /** 有任务但没有前台服务：请求启动。 */
    Start,

    /** 任务全结束且服务确实在前台：可以安全停服务。 */
    Stop,

    /** 上一批失败 / 超时留下的终态：复位成 Stopped，让下一批能重新尝试。 */
    Reset,
}

/**
 * 「有没有活动任务」×「服务当前状态」→ 该不该 start / stop 服务。
 *
 * 唯一的硬约束：**Starting 阶段绝不能 Stop**。
 * `startForegroundService()` 之后系统只给 5 秒进前台；此时若 stopService 把服务收走，
 * 服务永远没机会调 `startForeground()`，系统就抛
 * `ForegroundServiceDidNotStartInTimeException` 直接把进程崩掉（v2.7.3 真机崩溃即此）。
 * 这段时间交给服务自己收场：它进入前台、发现「没有活动任务」后再 stopSelf。
 */
internal fun foregroundAction(needed: Boolean, status: TransferForegroundStatus): ForegroundAction = when {
    needed && status == TransferForegroundStatus.Stopped -> ForegroundAction.Start
    !needed && status == TransferForegroundStatus.Running -> ForegroundAction.Stop
    // Starting：服务正在兑现 5 秒承诺，谁都别碰它
    !needed && status == TransferForegroundStatus.Starting -> ForegroundAction.None
    !needed && status != TransferForegroundStatus.Stopped -> ForegroundAction.Reset
    else -> ForegroundAction.None
}
