package com.u707t.panelfm.core.transfer

import com.u707t.panelfm.core.model.ConflictInfo
import com.u707t.panelfm.core.model.ConflictPolicy
import com.u707t.panelfm.core.model.TransferOp
import com.u707t.panelfm.core.model.VerifyMode
import com.u707t.panelfm.core.vfs.VfsUri

/**
 * 这个冲突策略是否需要**询问用户**：只有 [ConflictPolicy.ASK] 才问。
 *
 * 抽成函数是为了让「某条入队路径会不会弹冲突框」变成可断言的事实，而不只是引擎内部细节：
 *  - 引擎侧：[TransferTask.decideConflict] 用它做「显式策略优先」的判定；
 *  - UI 侧：`ui/tasks` 的「再来一次」在跨进程续跑时把 ASK 降级成 SKIP，
 *    单测可以直接断言重建出来的请求 `!conflict.needsConflictPrompt()`
 *    （否则只能是「看代码猜它不弹框」）。
 *
 * 2026-12-22 审计 🔵：进程被杀后重跑同一目录复制，上一轮已完成的每个目标都命中
 * 「目标已存在」，ASK 于是变成 N 次点击 —— 而横幅还写着「从断点接着传」。
 */
fun ConflictPolicy.needsConflictPrompt(): Boolean = this == ConflictPolicy.ASK

/** 一次跨窗格操作请求：源（可多个）+ 目标目录（另一窗格当前目录，实时取值）。 */
data class TransferRequest(
    val sources: List<VfsUri>,
    val destDir: VfsUri,
    val op: TransferOp,
    val conflict: ConflictPolicy = ConflictPolicy.ASK,
    /**
     * 传输后校验档位（默认 NONE = 不校验；UI 从设置注入 SIZE / HASH）。
     *
     * ⚠️ 与快路径的关系：`HASH` / `SIZE` 会让 **`SERVER_COPY` 降级**到逐字节慢路径
     * （不读内容就无法证明一致）；但 **`SERVER_MOVE` 不受影响** —— rename 不搬字节，
     * 目标就是源本身，校验对它没有意义（拦掉只会把「同卷移动」退化成全量复制）。
     */
    val verify: VerifyMode = VerifyMode.NONE,
    /** MT「保留文件时间」：复制/解压/下载完成后把源 mtime 写回目标（默认开，设置可关） */
    val preserveModifiedTime: Boolean = true,
    /**
     * 传输限速（字节/秒；0 = 不限速，v2.7.0）。
     *
     * 语义是「每个任务各自限速」而不是「全局共享一份带宽」：任务本来就是并行跑的，
     * 全局共享需要跨任务共享令牌桶，收益（更准确的总额）远不如代价（并发复杂度）。
     */
    val rateLimitBytesPerSec: Long = 0L,
    /** Explicit original destinations for failed-item retries; preserves nesting and conflict renames. */
    val destinations: Map<VfsUri, VfsUri> = emptyMap(),
)

enum class FastPath { NONE, SERVER_MOVE, SERVER_COPY }

data class PlanItem(
    val source: VfsUri,
    val dest: VfsUri,
    val isDirectory: Boolean,
    val size: Long,
    val depth: Int,
    /** 源文件修改时间（MT「保留文件时间」用；未知 -1） */
    val lastModified: Long = -1L,
)

data class OperationPlan(
    val items: List<PlanItem>,
    val fastPath: FastPath,
    val totalBytes: Long,
    val fileCount: Int,
    val dirCount: Int,
    /**
     * 目录内被跳过的符号链接（v2.7.6，审计 🟡3）。
     *
     * 旧实现遇到任何链接就抛 `Unsupported`，导致整批任务 0 项执行；
     * 现在子项链接记为跳过、任务正常完成（顶层源仍是链接时仍明确拒绝）。
     */
    val skippedSymlinks: List<VfsUri> = emptyList(),
    /**
     * 目录内名字不安全（含 `/`、`..`、空名、NUL）而被跳过的条目名（v2.9.1，审计 16-🟡1）。
     *
     * 这些名字拼进 `VfsUri.child()` 会把写入甩到用户选定目录之外；与压缩包、S3 同口径拒绝。
     * 计入「跳过」并在 `Done.note` 汇报，不再静默丢项。
     */
    val unsafeNames: List<String> = emptyList(),
)

sealed interface TaskState {
    data object Queued : TaskState

    data class Running(
        val index: Int,
        val total: Int,
        val currentName: String,
        val doneBytes: Long,
        val totalBytes: Long,
        val speedBps: Long,
        val etaSeconds: Long,
        /** 当前文件已传字节（0 = 无信息，UI 隐藏「当前文件」进度条） */
        val itemDoneBytes: Long = 0,
        /** 当前文件总字节（0 = 无信息） */
        val itemTotalBytes: Long = 0,
    ) : TaskState

    data object Paused : TaskState

    data class WaitingConflict(val info: ConflictInfo) : TaskState

    /** 已请求取消、正在等传输循环退出（MT：「正在取消操作…」）；循环收尾后转 [Cancelled]。 */
    data object Cancelling : TaskState

    data class Done(
        val ok: Int,
        val skipped: Int,
        val failed: Int,
        val bytes: Long,
        val elapsedMs: Long,
        val note: String? = null,
        /**
         * 失败明细（最多 [FAILURES_KEPT] 条，避免大任务把快照撑爆）。
         * 任务详情用它列「哪个文件、为什么失败」，也用它做「重试失败项」。
         */
        val failures: List<FailedItem> = emptyList(),
        /** 失败总数（可能大于 [failures].size） */
        val failureTotal: Int = failures.size,
        /**
         * 实际执行并通过校验的文件数（Wave B · A1）。
         *
         * 光看 `verify` 只能知道「配置了 SIZE/HASH」，不能证明真的校验过：
         * 服务端快路径（`SERVER_MOVE`）不搬字节、`VerifyMode.NONE` 不校验，
         * 从前它们在结果里都显示成和「校验通过」一样。这里如实累计，
         * UI 的 `verifyResultText()` 会把它渲染成「已校验 N 个，全部通过」。
         */
        val verifiedCount: Int = 0,
        /** 校验失败的文件数（失败项同时会进 [failures]；这里只用于「校验结果」一行） */
        val failedVerify: Int = 0,
    ) : TaskState

    data class Failed(val message: String) : TaskState

    data object Cancelled : TaskState
}

/**
 * 任务状态分类 —— 任务条 / 任务页 / 前台服务 / 计数统一用这一组判定，避免各处各写一套 when
 * （旧实现里同一个「是否完成」的判断在 4 个文件里抄了 4 遍，新增状态必漏）。
 *
 * - [isActive]：还在进行、需要显示进度或等待用户操作（含排队 / 暂停 / 等待冲突 / 正在取消）；
 * - [isFinished]：已走到终点（不管成功与否）；
 * - [dismissesAutomatically]：无需用户处理，引擎在保留期后自动收走；**失败不算**（错误必须留痕）。
 */
val TaskState.isActive: Boolean
    get() = this is TaskState.Queued || this is TaskState.Running ||
        this is TaskState.Paused || this is TaskState.WaitingConflict || this is TaskState.Cancelling

val TaskState.isFinished: Boolean
    get() = this is TaskState.Done || this is TaskState.Cancelled || this is TaskState.Failed

    val TaskState.dismissesAutomatically: Boolean
    get() = when (this) {
        is TaskState.Done -> !hasFailures
        TaskState.Cancelled -> true
        else -> false
    }

val TaskState.Done.hasFailures: Boolean
    get() = failed > 0 || failureTotal > 0 || failures.isNotEmpty()

/**
 * 总体进度 0..1（未知总大小时为 0；「已完成」视为 1）。
 *
 * 暂停 / 正在取消时**不再归零**：这两个状态本身不携带字节数，但用户看到的进度条
 * 不该在按下暂停的瞬间跳回 0 —— 用快照里保留的最后一帧 [TransferTaskSnapshot.retainedProgress]。
 */
fun TransferTaskSnapshot.overallProgress(): Float = when (val s = state) {
    is TaskState.Running -> if (s.totalBytes > 0) (s.doneBytes.toFloat() / s.totalBytes).coerceIn(0f, 1f) else 0f
    is TaskState.Done -> 1f
    is TaskState.Paused, is TaskState.Cancelling -> retainedProgress.coerceIn(0f, 1f)
    else -> 0f
}

/** 当前文件进度 0..1；返回 -1 表示无信息（UI 应隐藏这一层进度条） */
fun TransferTaskSnapshot.itemProgress(): Float = when (val s = state) {
    is TaskState.Running ->
        if (s.itemTotalBytes > 0) (s.itemDoneBytes.toFloat() / s.itemTotalBytes).coerceIn(0f, 1f) else -1f
    else -> -1f
}

/** 任务行标题用的「当前在传的文件名」：暂停 / 取消中沿用最后一帧，不闪回空串。 */
fun TransferTaskSnapshot.currentNameOrRetained(): String = when (val s = state) {
    is TaskState.Running -> s.currentName
    is TaskState.Paused, is TaskState.Cancelling -> retainedName
    else -> ""
}

/**
 * 任务展示排序：需要用户关注的在前，轻结束的在后 ——
 * 等待冲突 → 正在取消 → 进行中 → 已暂停 → 排队中 → 失败 → 已完成 → 已取消。
 * 同级别保持入队先后（稳定排序），保证列表不因状态变化乱跳。
 */
fun List<TransferTaskSnapshot>.sortedForDisplay(): List<TransferTaskSnapshot> =
    withIndex()
        .sortedWith(compareBy({ it.value.state.displayRank() }, { it.index }))
        .map { it.value }

private fun TaskState.displayRank(): Int = when (this) {
    is TaskState.WaitingConflict -> 0
    is TaskState.Cancelling -> 1
    is TaskState.Running -> 2
    is TaskState.Paused -> 3
    is TaskState.Queued -> 4
    is TaskState.Failed -> 5
    is TaskState.Done -> 6
    is TaskState.Cancelled -> 7
}

/**
 * 浏览器任务条要展示的任务：**全部进行中 + 失败**（失败必须留痕）。
 * 已完成 / 已取消不在任务条停留 —— 这是「任务条不消失」的直接修法；
 * 任务页仍会短暂展示它们的完成结果（引擎保留期过后自动收走）。
 */
fun List<TransferTaskSnapshot>.forBrowserBar(): List<TransferTaskSnapshot> =
    sortedForDisplay().filter { snapshot ->
        snapshot.state.isActive || snapshot.state is TaskState.Failed ||
            (snapshot.state is TaskState.Done && snapshot.state.hasFailures)
    }

data class FailedItem(
    val source: VfsUri,
    val reason: String,
    /**
     * true = 源已经复制成功、只有「删除源」失败（MOVE 专用）。
     * 重试时不能重跑复制（会二次覆盖），只能重试删除。
     */
    val sourceCopied: Boolean = false,
    val dest: VfsUri? = null,
)

/** 任务详情最多保留的失败明细条数（超出只计数，避免快照过大）。 */
const val FAILURES_KEPT = 200

/** UI 用的任务快照 */
data class TransferTaskSnapshot(
    val id: String,
    val title: String,
    val subtitle: String,
    val state: TaskState,
    val op: TransferOp,
    /** 源所在目录的显示名（MT 进度块的「从:」；拿不到时为空串） */
    val fromLabel: String = "",
    /** 目标目录的显示名（「到:」；拿不到时为空串） */
    val toLabel: String = "",
    /** 暂停 / 正在取消时保留的最后一帧总进度（0..1；-1 = 没有可保留的） */
    val retainedProgress: Float = -1f,
    /** 暂停 / 正在取消时保留的当前文件名 */
    val retainedName: String = "",
    /** 暂停 / 正在取消时保留的统计行（`1/3 项 · 282.82 M / 949.47 M`；不带速度 / 剩余时间） */
    val retainedStats: String = "",
    /** 本次传输的校验档位（任务详情「校验」行；旧任务 / 未传时 = NONE） */
    val verify: VerifyMode = VerifyMode.NONE,
    /** 目标目录 —— 「重试失败项」需要它重建请求（拿不到时为 null，重试按钮不出现） */
    val destDir: VfsUri? = null,
    /**
     * 暂停时已经完整落盘、恢复时会被跳过的文件项数（Wave B · A3）。
     *
     * 来自 `TransferTask.completedItems`（审计 🟡2 的修复产物）。**只数文件**：
     * 目录项是 mkdir 幂等、恢复时仍会重走，不能算「已传完」。0 = 没有可跳过的完成项。
     */
    val completedCount: Int = 0,
)

fun TransferRequest.describe(): String {
    val opText = if (op == TransferOp.COPY) "复制" else "移动"
    return "$opText ${sources.size} 项"
}

fun requiresNetwork(request: TransferRequest): Boolean =
    (request.sources + request.destDir + request.destinations.values).any { networkUri(it) }

private fun networkUri(uri: VfsUri, depth: Int = 0): Boolean = when {
    uri.scheme == "local" -> false
    uri.scheme != "archive" || depth >= 16 -> true
    else -> runCatching {
        val host = uri.path.trimStart('/').substringBefore("!/")
        networkUri(VfsUri.parse(VfsUri.decodeHost(host)), depth + 1)
    }.getOrDefault(true)
}
