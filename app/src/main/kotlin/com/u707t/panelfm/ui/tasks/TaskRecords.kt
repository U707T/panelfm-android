package com.u707t.panelfm.ui.tasks

import com.u707t.panelfm.core.data.TaskRecord
import com.u707t.panelfm.core.data.TaskRecordStatus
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
 */
internal fun rerunRequestOf(record: TaskRecord): TransferRequest? {
    if (record.sources.isEmpty()) return null
    val dest = record.destDir ?: return null
    if (record.op == TransferOp.MOVE && record.status == TaskRecordStatus.DONE && record.failedCount == 0) {
        return null
    }
    return TransferRequest(
        sources = record.sources,
        destDir = dest,
        op = record.op,
        conflict = record.conflict,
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
