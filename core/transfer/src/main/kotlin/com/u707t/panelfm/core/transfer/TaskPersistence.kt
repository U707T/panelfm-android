package com.u707t.panelfm.core.transfer

/**
 * 状态去重键：只取「会影响 `task_record` 的内容」，进度字段一律忽略。
 *
 * ## 为什么单独一个文件
 *
 * 它是**纯函数**（只依赖 [TaskState]），而 `TransferEngine` 拖着一整套协程 / 调度器依赖 ——
 * 放在引擎里就没法在隔离 JVM 里单独测（`run-v27-tests.ps1` 只编译纯逻辑层）。
 *
 * ## 为什么需要去重
 *
 * `TransferEngine.taskEvents` 在**进度更新时也会发射**（`Running` 是 data class，
 * 每 200ms 换一个值）。状态观察器若把每个事件都转给持久化回调，传输大文件期间
 * 就会每秒对全部任务各写一次 SQLite —— 写的还是同一行同样的 status，纯浪费，
 * 还会跟传输抢 IO。
 *
 * 这就是「进度不落库」这条设计在代码里的落点：
 * `Running(1,10,"a",100,1000,…)` 与 `Running(2,10,"b",200,1000,…)` 的键相同 → 第二次不写库。
 */
internal fun persistenceKeyOf(state: TaskState): String = when (state) {
    TaskState.Queued -> "QUEUED"
    is TaskState.Running -> "RUNNING"
    TaskState.Paused -> "PAUSED"
    is TaskState.WaitingConflict -> "WAITING"
    // 与 TaskRecordBridge.statusOf 一致：取消收尾前仍算「还在路上」
    TaskState.Cancelling -> "RUNNING"
    is TaskState.Done ->
        "DONE|${state.ok}|${state.skipped}|${state.failureTotal}|${state.bytes}|${state.note}"
    is TaskState.Failed -> "FAILED|${state.message}"
    TaskState.Cancelled -> "CANCELLED"
}
