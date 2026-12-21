package com.u707t.panelfm.ui.tasks

import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.data.TaskRecord
import com.u707t.panelfm.core.data.TaskRecordStatus
import com.u707t.panelfm.core.model.ConflictPolicy
import com.u707t.panelfm.core.model.TransferOp
import com.u707t.panelfm.core.transfer.FailedItem
import com.u707t.panelfm.core.transfer.FAILURES_KEPT
import com.u707t.panelfm.core.transfer.TransferRequest

/**
 * 任务历史（`task_record`）在 UI 层的两个纯函数（Wave B · A2 / B1）。
 *
 * 放纯函数的理由与 `taskDetailRows` 相同：重建请求与「复制失败原因」的文本口径
 * 是两条容易在重排 UI 时改错的逻辑，独立出来可以在 CI 的 `testDebugUnitTest` 里钉住
 * （本机没有 Android SDK，Compose 里那段跑不了）。
 */

/**
 * 这条记录是不是「上次没跑完」—— 即跨进程/跨轮续跑场景（2026-12-22 审计 🔵）。
 *
 * 两种形态都算：
 *  - [TaskRecord.resumable]（RUNNING / QUEUED / PAUSED / WAITING）：进程里还没结束；
 *  - [TaskRecordStatus.INTERRUPTED]：上次进程被杀后被冷启动收敛出来的终态 —— 语义上仍是
 *    「没跑完」，只是不再重复弹横幅（见 `TaskRecordStatus.INTERRUPTED` 的 KDoc）。
 *
 * 为什么重要：这种记录重跑时，**上一轮已经复制完成的目标文件全都存在**，而进程内的
 * `completedItems` / `retainedFileTargets` 已随进程消失、`.part` 只覆盖「当前那个文件」。
 * 于是每个已完成的文件都会命中「目标已存在」，默认 ASK 就变成 N 次冲突框点击 ——
 * 而横幅还写着「从断点接着传」。所以这条路径的默认策略要降级成 SKIP（见 [rerunRequestOf]）。
 */
internal fun TaskRecord.isResumeRerun(): Boolean =
    resumable || status == TaskRecordStatus.INTERRUPTED

/**
 * 用一条历史记录重建「再来一次」的入队请求（Wave B · A2）。
 *
 * 只复用**这次入队真正需要**的字段：源列表 / 目标目录与逐项目标 / 操作 / 冲突策略 / 校验档位；
 * 限速与「保留修改时间」由调用方按**当前设置**注入（历史记录里没有这两个字段，
 * 用旧值反而会让用户改了设置后重跑不生效）。
 *
 * 返回 null = 不可重跑：
 *  - 记录缺源或目标未知（v4 之前的老行 / 数据损坏）；
 *  - **已完整成功的移动**：源已经被搬走，原样重跑只会得到一排「源不存在」失败，
 *    没有重跑价值（有失败项的移动仍允许，未搬成功的源还在）。
 *
 * ⚠️ 永远只由用户显式点击触发，不做自动重跑：自动重跑会在用户不知道的情况下
 * 覆盖目标（冲突策略是 ASK 时还会卡在无人处理的对话框上）。
 *
 * 冲突策略（2026-12-22 审计 🔵）：**续跑**（[isResumeRerun]）且记录里存的是「逐项询问」
 * （[ConflictPolicy.ASK]，也就是默认值）时，改成 [ConflictPolicy.SKIP] —— 已存在的目标直接跳过，
 * 不再逐个弹框；横幅/历史文案会写明「已存在的目标将跳过」。
 * 只降级 ASK：用户当初**显式选过**覆盖 / 保留两者的任务仍照原样执行（不替用户改决定）。
 */
internal fun rerunRequestOf(record: TaskRecord): TransferRequest? {
    if (record.sources.isEmpty()) return null
    val dest = record.destDir ?: return null
    if (record.op == TransferOp.MOVE && record.status == TaskRecordStatus.DONE && record.failedCount == 0) {
        return null
    }
    // 跨进程续跑：上个进程写好的目标都已经存在，ASK 会退化成 N 次点击（横幅却承诺「接着传」）。
    val conflict = if (record.isResumeRerun() && record.conflict == ConflictPolicy.ASK) {
        ConflictPolicy.SKIP
    } else {
        record.conflict
    }
    return TransferRequest(
        sources = record.sources,
        destDir = dest,
        op = record.op,
        conflict = conflict,
        verify = record.verify,
        destinations = record.destinations,
    )
}

/**
 * 失败明细的可复制全文（Wave B · B1）。
 *
 * 任务详情只展示前 3 条、每条还被 `maxLines = 2` 截断；用户排查时需要把
 * 「源 + 原因」整段贴到别处。这里给出完整可读文本，超过 [FAILURES_KEPT] 的只计总数。
 */
internal fun failureReportText(title: String, failures: List<FailedItem>, failureTotal: Int): String {
    val kept = failures.size
    return buildString {
        appendLine("任务：$title")
        appendLine("失败 $failureTotal 项" + if (failureTotal > kept) "（仅保留前 $kept 条明细，上限 $FAILURES_KEPT 条）" else "")
        if (failures.isEmpty()) {
            append("（没有可用的失败明细）")
        } else {
            failures.forEachIndexed { index, item ->
                if (index > 0) appendLine()
                append("${index + 1}. ${item.source.displayPath}")
                if (item.sourceCopied) append("（源已复制，仅删源失败）")
                appendLine()
                append("   原因：${item.reason}")
            }
        }
    }.trimEnd()
}

/** 整个任务失败（`TaskState.Failed`）时的可复制全文。 */
internal fun failureReportText(title: String, message: String): String =
    "任务：$title\n失败原因：$message"

/**
 * 历史行的副标题（纯函数，任务页与将来其它入口共用同一口径）。
 *
 * 放在这里而不是 `TasksScreen.kt`：它是纯字符串逻辑，必须能在隔离纯 JVM runner 里跑
 * （本机没有 Android SDK，Compose 文件编译不了），而状态文案与
 * [TaskRecordStatus] 的集合划分是同一件事 —— 2026-12-22 审计新增
 * [TaskRecordStatus.INTERRUPTED] 时，正需要这个映射跟着一起变。
 */
internal fun historySubtitle(record: TaskRecord): String {
    val status = when (record.status) {
        TaskRecordStatus.DONE -> "已完成"
        TaskRecordStatus.FAILED -> "失败"
        TaskRecordStatus.CANCELLED -> "已取消"
        TaskRecordStatus.RUNNING -> "上次中断（传输中）"
        TaskRecordStatus.PAUSED -> "上次中断（已暂停）"
        TaskRecordStatus.QUEUED -> "上次中断（排队中）"
        TaskRecordStatus.WAITING -> "上次中断（等待冲突）"
        // 冷启动收敛后的终态：进程被杀，不是用户取消 —— 文案必须与「已取消」区分开，
        // 同时写清「断点还在」，否则用户会以为必须从头重传（可续传靠 .part + 断点记录，与状态无关）。
        TaskRecordStatus.INTERRUPTED -> "上次中断（进程被结束后未跑完，断点已保留）"
        else -> record.status
    }
    val result = buildList {
        add(status)
        if (record.okCount > 0) add("成功 ${record.okCount}")
        if (record.failedCount > 0) add("失败 ${record.failedCount}")
        if (record.skippedCount > 0) add("跳过 ${record.skippedCount}")
        record.destDir?.let { add("→ ${it.displayPath}") }
    }.joinToString(" · ")
    val time = if (record.endedAt > 0) Fmt.fullTime(record.endedAt) else "开始于 ${Fmt.fullTime(record.startedAt)}"
    return buildString {
        append(result)
        append("\n$time")
        // A1：历史里同样回看「实际校验结果」，不是只显示配置档位。
        append("\n校验：${record.verifyResultText()}")
        // 2026-12-22 审计 🔵 + 复核 R3：「再来一次」对**没跑完**的记录怎么处理已存在的目标，
        // 必须按这条记录存的策略分叉 —— 只写「将跳过」会对旧记录说谎（用户当初选过覆盖时实际会覆盖）。
        resumeConflictNote(record)?.let { append("\n$it") }
        record.error?.takeIf { it.isNotBlank() }?.let { append("\n上次失败：$it") }
    }
}

/**
 * 续跑重跑时「已存在的目标怎么处理」的脚注（纯函数，单测钉住四种策略）。
 *
 * 为什么必须分叉（2026-12-22 复核 R3）：`rerunRequestOf` 只把**默认的 ASK** 降级成 SKIP，
 * 用户当初显式选过的 OVERWRITE / KEEP_BOTH 会照原样执行。脚注若一律写「将跳过」，
 * 对一条 OVERWRITE 记录就是反向说谎（实际会覆盖）。
 *
 * 返回 null = 不需要脚注（不是续跑记录，或状态本身已经说明一切）。
 */
internal fun resumeConflictNote(record: TaskRecord): String? {
    if (!record.isResumeRerun()) return null
    return when (record.conflict) {
        // 默认策略：重跑时被降级成 SKIP（见 rerunRequestOf），所以连「不弹框」一起说清。
        ConflictPolicy.ASK -> "重跑时已存在的目标将跳过（不弹冲突框）"
        ConflictPolicy.SKIP -> "重跑时已存在的目标将跳过"
        ConflictPolicy.OVERWRITE -> "重跑时已存在的目标将被覆盖"
        ConflictPolicy.KEEP_BOTH -> "重跑时已存在的目标会保留两份"
    }
}
