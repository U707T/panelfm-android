package com.u707t.panelfm.core.transfer

import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.common.Throttle
import com.u707t.panelfm.core.model.ConflictDecision
import com.u707t.panelfm.core.model.ConflictInfo
import com.u707t.panelfm.core.model.ConflictPolicy
import com.u707t.panelfm.core.model.TransferOp
import com.u707t.panelfm.core.model.VerifyMode
import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.Resumability
import com.u707t.panelfm.core.vfs.VfsWriter
import com.u707t.panelfm.core.vfs.BulkProgressSink
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsLocator
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.VfsFileIdentityResolver
import com.u707t.panelfm.core.vfs.sameFileIdentity
import com.u707t.panelfm.core.vfs.partNameOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * 一个传输任务：计划 → 逐项执行（目录 mkdir / 文件泵）+ 冲突策略 + 暂停闸门 + 续传。
 * 同一任务内文件串行（稳定、可预期）；任务之间由引擎控制并发。
 */
class TransferTask internal constructor(
    val request: TransferRequest,
    private val planner: FileOperationPlanner,
    private val locator: VfsLocator,
    private val resumeStore: ResumeStore,
    private val destinationLocks: DestinationDirectoryLocks = DestinationDirectoryLocks(),
    /** Reader close may wait for a protocol round-trip; callers only flip state, close runs on IO. */
    private val interruptScope: CoroutineScope = CoroutineScope(Dispatchers.IO),
    val id: String = UUID.randomUUID().toString(),
) {
    private val _state = MutableStateFlow<TaskState>(TaskState.Queued)
    val state: StateFlow<TaskState> = _state

    /** MT「保留文件时间」：由 request 决定（设置里可关） */
    private val preserveModifiedTime: Boolean get() = request.preserveModifiedTime

    internal val gate = TransferGate()

    /**
     * 限速器（v2.7.0）：**每个任务一个**，跨文件共享。
     *
     * ⚠️ 必须放在任务上而不是 `transferFile` 里：后者是「每文件」的作用域，
     * 复制 100 个小文件时每个文件都从满预算重新开始 —— 实际速率会是设定值的 100 倍，
     * 限速形同虚设（这个 bug 是审计时发现的，注释原来就写着「每任务一个」）。
     *
     * 0 = 不限速时 `consume` 直接返回 0，无额外开销。
     */
    internal val rateLimiter = com.u707t.panelfm.core.common.RateLimiter(request.rateLimitBytesPerSec)

    private var lastRunning: TaskState.Running? = null

    /**
     * 最近一次上报的 `Running` 快照。
     *
     * 暂停时 `state` 会停在 `Paused`，Running 只留在内部（见 [running]）；测试也需要在任务跑完后
     * 断言「刚才报过的进度长什么样」，所以暴露一个只读视图（`internal`，不参与对外 API）。
     */
    internal val lastRunningSnapshot: TaskState.Running? get() = lastRunning
    private var conflictWaiter: CompletableDeferred<ConflictDecision>? = null
    private var appliedPolicy: ConflictPolicy? = null

    /** 引擎注入：因暂停让出槽位后，恢复时需要重新入队。 */
    internal var onRequeue: (() -> Unit)? = null

    /** 本次运行是否因暂停而提前返回（决定 `resume()` 要不要重新入队）。 */
    private var yieldedOnPause = false

    /** 防重入：`resume()` 与 `run()` 收尾可能同时触发重新入队，只能生效一次。 */
    private val requeuePending = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 取消时已完成的部分（进快照文案，避免「已取消」让用户以为什么都没做）。 */
    private var cancelledNote: String? = null

    /** Only sources whose MOVE deletion actually succeeded are excluded on resume. */
    private val movedSources = linkedSetOf<VfsUri>()

    /**
     * 已完整落盘的文件源（v2.7.6，审计 🟡2）。
     *
     * 暂停会让出 worker 槽位；`resume()` 由引擎把**同一个** [TransferTask] 重新入队，
     * `run()` 会重新 `planner.plan(request)` 并从头遍历。没有这个集合时，上一轮已经
     * commit 的文件其断点记录已被清除（`resumeStore.clearFor`），恢复时 `findFor` 返回
     * null → 全部重读源、重写目标（100 GB 目录在 99% 暂停 → 恢复再传 99 GB）。
     *
     * 只记录「源文件完整落盘」：COPY 在 commit+校验成功后加入；MOVE 还要等源删除成功
     * 才加入（删除失败要重试，不能当已完成）。目录项不记录（mkdir 幂等，重执行无害）。
     * 注意：这是**进程内**状态，进程被杀后的冷启动恢复仍依赖单文件 `.part` 断点。
     */
    private val completedItems = linkedSetOf<VfsUri>()
    private val retainedDirectoryMappings = linkedMapOf<VfsUri, VfsUri>()
    private val retainedSkippedRoots = linkedSetOf<VfsUri>()
    private val retainedFileTargets = linkedMapOf<VfsUri, VfsUri?>()

    /**
     * 已整体完成的服务端快路径 COPY 根（v2.7.6，审计 🟡2）。
     *
     * `SERVER_COPY` 按顶层源逐个执行、成功后直接返回；暂停只可能落在两个根之间。
     * 没有这个集合时，恢复会把已复制的根整棵再复制一遍（本地/网络都是整目录量级）。
     * `SERVER_MOVE` 的已完成根由 [movedSources] 承担同样的职责。
     */
    private val completedCopyRoots = linkedSetOf<VfsUri>()

    /**
     * 服务端快路径「**可能已经写过一半**」的根（v2.8.10，审计 🟡2）。
     *
     * `serverSideCopy` / 跨卷 `rename` 的契约只有 true/false，失败可能是「已写一半」
     * （磁盘满、中途断连、部分子项已落盘）。旧实现降级慢路径后对已存在的目标走
     * `resolveDest → decideConflict`，默认 `ConflictPolicy.ASK` —— 移动含受保护文件的目录
     * 到 SD 卡中途失败时，用户要为**引擎自己刚写的每个文件**逐一点「覆盖」。
     *
     * 这些根的目标内容全部出自本次传输（执行快路径前已确认目标不存在），所以降级计划里
     * 对它们的后代项直接按 [ConflictPolicy.OVERWRITE] 处理，不再询问。
     * 跨轮保留：暂停恢复会重新规划，那时目标里同样留着这些半成品。
     */
    private val retainedOverwriteRoots = linkedSetOf<VfsUri>()

    /**
     * 已计入 `Done.ok`、恢复后不会再被遍历的完成项数（QA F1）。
     *
     * 暂停会让出 worker 槽位，恢复时同一个 [TransferTask] 会重新 `run()`：`ok` 每次都从 0
     * 开始，而上一轮已完成的文件要么被 [completedItems] 从计划里过滤掉（慢路径），要么
     * 因为源已搬走而从 `planRequest.sources` 里剔除（MOVE 顶层源）、或整根走服务端快路径
     * 后不再出现。只重置不补偿时，「暂停 → 继续 → 完成」的 `Done.ok`（以及历史 `ok_count`、
     * 取消文案「已完成 N 项」）会少算暂停前完成的项，与 A3 的「已完成 M 项」口径不一致。
     *
     * 因此这里跨轮保存「不会再被重新计数」的项数，新一轮在它的基础上继续累加；目录项与
     * 被跳过项没关系（每轮计划里仍在，最终轮只计一次）。
     */
    private var carriedOk = 0

    /**
     * 校验结果（Wave B · A1）：最终通过校验的文件数，以及**重试后仍未通过**的源集合。
     *
     * 为什么不用「失败次数」：暂停恢复会把失败项重新传一遍，同一个文件第一次校验失败、
     * 第二次通过时，结果里若还留着「失败 1 个」就是谎报。这里通过时把源从失败集合里移除，
     * 最终 `failedVerify` = 集合大小，与结尾的失败明细口径一致。
     */
    private var verifiedCount = 0
    private val verifyFailedSources = linkedSetOf<VfsUri>()

    /** Active stream is closed on user pause/cancel to interrupt blocking protocol reads. */
    private val activeReader = java.util.concurrent.atomic.AtomicReference<com.u707t.panelfm.core.vfs.VfsReader?>(null)

    /**
     * 从 activeReader 原子摘除后才由调用方关闭；close 所有权只有一个。
     * 取消异步 close 与传输 finally 可能并发，不能两边都 close 同一协议 reader。
     */
    private fun takeReaderForClose(reader: com.u707t.panelfm.core.vfs.VfsReader): Boolean =
        activeReader.compareAndSet(reader, null)

    /** 把可能阻塞的协议 close 下沉到 IO；UI 线程只负责同步更新任务状态。 */
    private fun closeActiveReaderAsync() {
        val reader = activeReader.getAndSet(null) ?: return
        interruptScope.launch {
            runCatching { reader.close() }
        }
    }

    /** 传输协程的正常清理：只有它仍持有 activeReader 时才 close。 */
    private fun closeReaderIfOwned(reader: com.u707t.panelfm.core.vfs.VfsReader) {
        if (takeReaderForClose(reader)) runCatching { reader.close() }
    }

    val title: String get() = request.describe()

    // ------------------------------------------------------------------ 控制

    fun pause() {
        // 已取消 / 正在取消的任务不再接受暂停（否则会把 paused 闸门又关回去）。
        //
        // 暂停会让出并发位（v2.2.5）：run() 收到 [PauseSignal] 后收尾返回，worker 释放槽位，
        // 恢复时由引擎重新入队并从断点继续。旧实现挂在闸门里等 —— 并发 2 时暂停两个任务，
        // 后续任务永远「排队中」。
        if (gate.isCancelled) return
        val s = _state.value
        if (s is TaskState.Running || s == TaskState.Queued) {
            gate.pause()
            // Closing the active reader interrupts a stalled socket/read; the resulting exception is
            // converted back to PauseSignal after transferFile performs its normal cleanup.
            closeActiveReaderAsync()
            _state.update { current ->
                if (current is TaskState.Running || current == TaskState.Queued) TaskState.Paused else current
            }
        }
    }

    fun resume() {
        if (gate.isCancelled) return
        gate.resume()
        if (_state.value is TaskState.Paused) {
            // 「排队中就被暂停」的任务还没有 lastRunning —— 恢复回「排队中」，
            // 等 worker 轮到时正常走「正在统计…」，而不是伪造一条假进度。
            //
            // v2.8.10（审计 🔵6）：有 lastRunning 时也不能直接照抄上一帧 ——
            // 那一帧带着暂停瞬间的 speedBps / etaSeconds，而目标目录锁可能还被别的任务持着，
            // 界面会显示「进行中 45% · 2 M/s」却一字节没动。保留进度位置，速度与剩余时间归零/未知。
            _state.value = lastRunning?.copy(speedBps = 0, etaSeconds = -1) ?: TaskState.Queued
            // 已经让出槽位的任务必须重新入队，否则它会永远停在 Paused。
            if (yieldedOnPause) requestRequeue()
        }
    }

    fun cancel() {
        gate.cancel()
        closeActiveReaderAsync()
        // 立即反馈「正在取消操作…」（MT 同款文案）：真正的停止发生在传输循环的下一个
        // checkpoint，路径长时（服务端快路径 / 大目录收尾）可能还要一小会儿。
        _state.update { current ->
            if (!current.isFinished && current !is TaskState.Cancelling) TaskState.Cancelling else current
        }
        conflictWaiter?.cancel()
        // 已经因暂停让出槽位的任务没有 run() 在跑 —— 不会有人把它收尾成 Cancelled，
        // 这里直接落终态。半成品 .part / 断点记录保持不动（与运行中取消同口径）。
        if (yieldedOnPause) {
            yieldedOnPause = false
            requeuePending.set(true)   // 防止 resume 再把它塞回队列
            _state.value = TaskState.Cancelled
        }
    }

    /** 重新入队（幂等）：`resume()` 与 `run()` 收尾都可能触发，只有第一次生效。 */
    private fun requestRequeue() {
        if (gate.isCancelled) return
        if (!requeuePending.compareAndSet(false, true)) return
        yieldedOnPause = false
        onRequeue?.invoke()
    }

    suspend fun resolveConflict(decision: ConflictDecision) {
        if (decision.applyAll) appliedPolicy = decision.policy
        conflictWaiter?.complete(decision)
        // v2.8.10（审计 🔵7）：答复后立刻离开「等待冲突处理」。
        //
        // 旧实现只把答复交给等待者，状态变更全靠下一条**字节回调**；0 字节文件 / 纯目录 /
        // 立刻失败的写都不回调 —— 模态框会滞留在「等待冲突处理」上，而且
        // `answeredConflictToken == token` 会把重复点击静默吞掉，用户点什么都没反应。
        // 退出时的进度沿用最后一帧（进度条不跳回 0），失败 / 目录项随后由收尾状态覆盖。
        if (!gate.isCancelled) {
            _state.update { current ->
                if (current is TaskState.WaitingConflict) lastRunning ?: TaskState.Queued else current
            }
        }
    }

    // ------------------------------------------------------------------ 执行

    /**
     * 每次上报 `Running` 时的观察者（默认 null）。
     *
     * `StateFlow` 会合并中间值，`internal` 测试需要看到「逐条」快照（例如服务端批量进度的
     * 对象级推进）。`internal` + 默认 null ⇒ 生产零开销、不改变对外语义。
     */
    internal var runningObserver: ((TaskState.Running) -> Unit)? = null

    private fun running(state: TaskState.Running) {
        // 取消后不再覆盖「正在取消…」；暂停中只更新快照（lastRunning），状态维持「已暂停」——
        // 否则暂停瞬间最后一批字节回调会把状态又刷回「进行中」。
        if (gate.isCancelled) return
        lastRunning = state
        runningObserver?.invoke(state)
        if (_state.value is TaskState.Paused) return
        _state.value = state
    }

    internal suspend fun run() = destinationLocks.withLock(destinationIdentity(locator, request.destDir)) { runLocked() }

    private suspend fun runLocked() {
        // 每次真正开跑都清一次：上一轮的「待重新入队」标记不能带进来
        requeuePending.set(false)
        val startedAt = System.currentTimeMillis()
        // 恢复时把「上一轮已完成、这一轮不会再遍历」的项先算进来（QA F1，见 [carriedOk]）：
        // 目录项/跳过项每轮都会重新计数，不能预置。
        var ok = carriedOk
        var skipped = 0
        val failed = mutableListOf<FailedItem>()
        // 快照只留 FAILURES_KEPT 条，但**计数**必须是全量：大任务失败几十万项时，
        // 既不能让内存跟着涨，也不能让「失败 N 项」变成「失败 200 项」。
        var failedCount = 0
        fun recordFailure(source: VfsUri, reason: String, sourceCopied: Boolean = false, dest: VfsUri? = null) {
            failedCount++
            if (failed.size < FAILURES_KEPT) failed += FailedItem(source, reason, sourceCopied, dest)
        }
        var doneBytes = 0L
        val progressThrottle = Throttle(200)

        try {
            // 入队后立刻被取消 / 暂停的，在这里就生效：取消直接退出（不再统计），
            // 暂停挂起等待恢复（状态已由 pause() 置为「已暂停」）。
            gate.checkpoint()
            running(TaskState.Running(0, 0, "正在统计…", 0, 0, 0, -1))
            val planRequest = when {
                // MOVE：已搬走（源删除成功）的根不用再规划
                request.op == TransferOp.MOVE && movedSources.isNotEmpty() ->
                    request.copy(sources = request.sources.filterNot { it in movedSources })
                // COPY 快路径：已整体复制完的根不重复复制（v2.7.6，审计 🟡2）
                request.op == TransferOp.COPY && completedCopyRoots.isNotEmpty() ->
                    request.copy(sources = request.sources.filterNot { it in completedCopyRoots })
                else -> request
            }
            val plan = planner.plan(planRequest, checkpoint = gate::checkpoint) { count, bytes ->
                running(TaskState.Running(0, count, "正在统计…", 0, bytes, 0, -1))
            }
            val totalPlannedBytes = plan.totalBytes
            var slowPlan: OperationPlan? = null

            // 有校验要求时必须逐文件读取；否则服务端快路径无法证明内容一致。
            // **唯一例外是 SERVER_MOVE**：rename 不搬字节，目标就是源本身，大小/哈希校验对它
            // 没有意义；把它一起拦掉会让「同卷移动 4 GB」退化成全量复制 + 删源（耗时、双倍
            // 空间、非原子）。快路径返回 false 的含义是「当前协议不支持服务端操作」，必须降级
            // 到统一的流式慢路径（VirtualFileSystem.serverSideCopy 的契约明确要求引擎降级），
            // 不能把一个可传输任务错误地终结为失败。
            val fastPathUsable = when (plan.fastPath) {
                FastPath.NONE -> false
                FastPath.SERVER_MOVE -> true
                FastPath.SERVER_COPY -> request.verify == VerifyMode.NONE
            }
            if (fastPathUsable) {
                val roots = rootItems(planRequest.sources)
                val fallbackRoots = mutableListOf<FallbackRoot>()
                roots.forEachIndexed { i, (src, dst) ->
                    gate.checkpoint()
                    val vfs = locator.find(src) ?: throw VfsException.Unsupported("会话已关闭")
                    val sourceMeta = vfs.stat(src)
                    when (val decision = resolveFastPathTarget(src, dst, vfs, sourceMeta)) {
                        FastPathTarget.Skip -> {
                            skipped += itemCountForRoot(plan, src)
                        }
                        is FastPathTarget.Fallback -> {
                            // 冲突目录采用慢路径的「目录合并」语义；或者服务端能力在运行时
                            // 返回 false，均保留已经解析出的最终目标，避免 KEEP_BOTH 二次改名。
                            fallbackRoots += FallbackRoot(src, decision.target)
                        }
                        is FastPathTarget.Execute -> {
                            // 快路径执行瞬间目标才冒出来（并发创建 / 悬空链接）：不是「写了一半」，
                            // 交给降级慢路径按冲突策略处理，不能把整批任务判失败（v2.8.10 复核 N8）。
                            var conflictedOnTarget = false
                            // 服务端批量操作（S3 目录 rename / copy）没有字节流可报进度：
                            // 接上后端的分块进度（对象数），节流 ~10Hz，避免任务面板几分钟不动。
                            val bulkThrottle = Throttle(BULK_PROGRESS_INTERVAL_MS)
                            // 单根大目录复制时 `doneBytes` 只在结束时跳一次 → 总进度条全程 0%。
                            // 这里按「已复制对象 / 总对象」把该根的计划字节数**插值**进快照
                            // （只影响展示；成功后的真实记账仍是整根加一次）。
                            val rootBytes = bytesForRoot(plan, src)
                            val bulkSink = BulkProgressSink { doneObjects, totalObjects ->
                                if (bulkThrottle.shouldReport(System.currentTimeMillis())) {
                                    val estimate = if (totalObjects > 0) {
                                        rootBytes * doneObjects / totalObjects
                                    } else {
                                        0L
                                    }
                                    running(
                                        TaskState.Running(
                                            index = i + 1,
                                            total = roots.size,
                                            currentName = src.name.ifEmpty { decision.target.name },
                                            doneBytes = doneBytes + estimate,
                                            totalBytes = totalPlannedBytes,
                                            speedBps = 0,
                                            etaSeconds = -1,
                                            itemDoneBytes = doneObjects.toLong(),
                                            itemTotalBytes = if (totalObjects > 0) totalObjects.toLong() else 0L,
                                        )
                                    )
                                }
                            }
                            val bulkHandle = vfs.setBulkProgress(bulkSink)
                            val success = try {
                                when (plan.fastPath) {
                                    FastPath.SERVER_MOVE -> vfs.rename(src, decision.target)
                                    FastPath.SERVER_COPY -> vfs.serverSideCopy(src, decision.target)
                                    FastPath.NONE -> false
                                }
                            } catch (e: VfsException.SourceCleanupFailed) {
                                recordFailure(src, e.userMessage, sourceCopied = true, dest = e.target)
                                return@forEachIndexed
                            } catch (e: VfsException.Conflict) {
                                Logx.w(
                                    "TransferTask",
                                    "fast path hit an existing target: ${decision.target.path}（降级慢路径处理）",
                                    e,
                                )
                                conflictedOnTarget = true
                                false
                            } finally {
                                // 只撤销**自己**这份：会话级共享 VFS 上可能还有别的任务在跑快路径
                                bulkHandle?.close()
                            }
                            if (success) {
                                when (plan.fastPath) {
                                    FastPath.SERVER_MOVE -> movedSources += src
                                    FastPath.SERVER_COPY -> completedCopyRoots += src
                                    FastPath.NONE -> Unit
                                }
                                // 这个根之后不会再被规划（见 planRequest 的过滤），计数要跨轮保留。
                                val rootItemsCount = itemCountForRoot(plan, src)
                                ok += rootItemsCount
                                carriedOk += rootItemsCount
                                doneBytes += bytesForRoot(plan, src)
                                // rename 天然保留 mtime；服务端复制则显式补回文件 mtime（支持时）。
                                if (request.preserveModifiedTime) {
                                    val desiredRoot = request.destDir.child(src.name)
                                    plan.items
                                        .filter { !it.isDirectory && isSameOrDescendant(it.source, src) }
                                        .filter { it.lastModified > 0 }
                                        .forEach { item ->
                                            val targetItem = rebaseDestination(item.dest, desiredRoot, decision.target)
                                            runCatching { vfs.setModified(targetItem, item.lastModified) }
                                        }
                                }
                            } else {
                                // false = 「当前协议不支持服务端操作」，但也可能是「已经写了一半」
                                // （本地 copy / 跨卷 rename 中途失败）。标记出这个根，降级计划里
                                // 对这些后代直接 OVERWRITE，不要再逐个弹 ASK 确认框。
                                // 目标冲突（conflictedOnTarget）不属于「自己写的半成品」，不加标记，
                                // 让慢路径照常按冲突策略走（否则会盖掉用户显式选择的 SKIP）。
                                if (!conflictedOnTarget) retainedOverwriteRoots += src
                                fallbackRoots += FallbackRoot(src, decision.target, mayHaveWritten = !conflictedOnTarget)
                            }
                        }
                    }
                    running(
                        TaskState.Running(
                            i + 1, roots.size, src.name, doneBytes, totalPlannedBytes, 0, -1,
                        )
                    )
                }

                if (fallbackRoots.isNotEmpty()) {
                    val partialRoots = fallbackRoots.filter { it.mayHaveWritten }
                    if (partialRoots.isNotEmpty()) {
                        Logx.w(
                            "TransferTask",
                            "fast path reported failure after writing ${partialRoots.size} root(s); " +
                                "falling back with OVERWRITE semantics",
                        )
                    }
                    val fallbackSources = fallbackRoots.map { it.source }
                    val fallbackRequest = planRequest.copy(sources = fallbackSources)
                    val rawFallbackPlan = planner.plan(fallbackRequest, checkpoint = gate::checkpoint)
                    val rewrittenItems = rawFallbackPlan.items.map { item ->
                        val root = fallbackRoots
                            .filter { isSameOrDescendant(item.source, it.source) }
                            .maxByOrNull { it.source.path.length }
                        if (root == null) {
                            item
                        } else {
                            val originalRootDest = request.destDir.child(root.source.name)
                            item.copy(dest = rebaseDestination(item.dest, originalRootDest, root.target))
                        }
                    }
                    // 强制慢路径，避免「服务端返回 false → 重新规划 → 再次进入同一快路径」循环。
                    slowPlan = rawFallbackPlan.copy(items = rewrittenItems, fastPath = FastPath.NONE)
                }

                if (slowPlan == null) {
                    _state.value = TaskState.Done(
                        ok = ok,
                        skipped = skipped,
                        failed = failedCount,
                        bytes = doneBytes,
                        elapsedMs = System.currentTimeMillis() - startedAt,
                        note = "服务端完成",
                        failures = failed,
                        failureTotal = failedCount,
                        verifiedCount = verifiedCount,
                        failedVerify = verifyFailedSources.size,
                    )
                    return
                }
            }

            val executionPlan = slowPlan ?: plan
            // 即使只有部分根目录降级，进度总量仍应使用整批原始计划的总字节数；
            // 不能只用 fallback plan，否则已完成的服务端部分会让百分比/ETA 失真。
            val totalBytes = totalPlannedBytes
            // 目录内的符号链接在计划阶段被跳过（v2.7.6，审计 🟡3）：计入「跳过」，
            // 任务正常完成，而不是因为树里一个链接就整批失败。
            if (executionPlan.skippedSymlinks.isNotEmpty()) {
                skipped += executionPlan.skippedSymlinks.size
                Logx.w(
                    "TransferTask",
                    "skipped ${executionPlan.skippedSymlinks.size} symlink(s): " +
                        executionPlan.skippedSymlinks.take(5).joinToString { it.path },
                )
            }
            // 远端名字不安全（含 `/`、`..`）的条目在计划阶段被跳过（v2.9.1，审计 16-🟡1）：
            // 它们无法安全拼进目标路径，静默改写路径会写到用户选定目录之外。
            if (executionPlan.unsafeNames.isNotEmpty()) {
                skipped += executionPlan.unsafeNames.size
                Logx.w(
                    "TransferTask",
                    "skipped ${executionPlan.unsafeNames.size} unsafe name(s): " +
                        executionPlan.unsafeNames.take(5).joinToString(),
                )
            }
            // 慢路径：先解决顶层目录冲突并记录 source → target 映射。
            // KEEP_BOTH / SKIP 必须影响整棵子树，不能只改目录项本身。
            val dirResolution = resolveDirectoryRoots(executionPlan)
            val directoryMappings = dirResolution.mappings.toMutableList()
            val skippedRoots = dirResolution.skippedRoots.toMutableSet()
            // 暂停恢复：过滤上一轮已完整落盘的文件（v2.7.6，审计 🟡2）。
            // 目录项保留 —— mkdir 幂等，且目录冲突映射仍要参与本轮。
            val pendingItems = if (completedItems.isEmpty()) {
                executionPlan.items
            } else {
                executionPlan.items.filterNot { !it.isDirectory && it.source in completedItems }
            }
            val completedCount = executionPlan.items.size - pendingItems.size
            if (completedCount > 0) {
                val completedBytes = executionPlan.items
                    .filter { !it.isDirectory && it.source in completedItems }
                    .sumOf { it.size.coerceAtLeast(0) }
                doneBytes += completedBytes
                Logx.i(
                    "TransferTask",
                    "resume: skip $completedCount completed item(s) / $completedBytes bytes",
                )
            }
            var lastSampleAt = System.currentTimeMillis()
            var lastSampleBytes = doneBytes

            pendingItems.forEachIndexed { pendingIndex, item ->
                // 进度里的序号仍按整份计划计（恢复后从「第 K 项」继续，而不是回到 1）
                val index = completedCount + pendingIndex
                if (skippedRoots.any { root -> isSameOrDescendant(item.source, root) }) {
                    skipped++
                    return@forEachIndexed
                }
                gate.checkpoint()
                var attemptedDestination = mappedDestination(item, directoryMappings)
                try {
                    val destination = attemptedDestination
                    if (item.isDirectory) {
                        val vfs = locator.find(destination) ?: throw VfsException.Unsupported("会话已关闭")
                        val existing = existingOrNull(vfs, destination)
                        when {
                            existing == null -> {
                                vfs.mkdir(destination, parents = true)
                                ok++
                            }
                            existing.isDirectory -> {
                                // 目录合并：目录下的文件由 resolveDest 按冲突策略处理。
                                ok++
                            }
                            else -> {
                                when (decideConflict(item.source, destination, existing, item, item.isDirectory)) {
                                    ConflictPolicy.SKIP -> {
                                        skippedRoots += item.source
                                        retainedSkippedRoots += item.source
                                        skipped++
                                    }
                                    ConflictPolicy.KEEP_BOTH -> {
                                        val target = keepBoth(vfs, destination)
                                        directoryMappings += DirectoryMapping(item.source, target)
                                        retainedDirectoryMappings[item.source] = target
                                        vfs.mkdir(target, parents = true)
                                        ok++
                                    }
                                    ConflictPolicy.OVERWRITE -> {
                                        deleteForOverwrite(vfs, destination)
                                        vfs.mkdir(destination, parents = true)
                                        ok++
                                    }
                                    ConflictPolicy.ASK -> error("未解析的冲突策略")
                                }
                            }
                        }
                    } else {
                        val vfsDst = locator.find(destination) ?: throw VfsException.Unsupported("目标会话已关闭")
                        val vfsSrc = locator.find(item.source) ?: throw VfsException.Unsupported("源会话已关闭")
                        val target = if (retainedFileTargets.containsKey(item.source)) retainedFileTargets[item.source]
                            else resolveDest(item, destination, vfsDst).also { retainedFileTargets[item.source] = it }
                        if (target == null) {
                            skipped++
                        } else {
                            attemptedDestination = target
                            if (request.destinations.isNotEmpty()) target.parent?.let {
                                val parent = existingOrNull(vfsDst, it)
                                if (parent == null) vfsDst.mkdir(it, parents = true)
                                else if (!parent.isDirectory) throw VfsException.Conflict(it)
                            }
                            // 「当前文件」进度的基准：字节回调只给增量，记下本文件开始前的全局计数，
                            // 相减即得当前文件已完成字节（含续传起点）。
                            val itemBaseBytes = doneBytes
                            val copied = transferFile(item, target, index, totalBytes) { delta ->
                                doneBytes += delta
                                val now = System.currentTimeMillis()
                                if (progressThrottle.shouldReport(now)) {
                                    val dt = (now - lastSampleAt).coerceAtLeast(1)
                                    val speed = (doneBytes - lastSampleBytes) * 1000 / dt
                                    lastSampleAt = now
                                    lastSampleBytes = doneBytes
                                    val eta = if (speed > 0 && totalBytes > doneBytes) (totalBytes - doneBytes) / speed else -1
                                    running(
                                        TaskState.Running(
                                            index + 1, executionPlan.items.size, target.name,
                                            doneBytes, totalBytes, speed, eta,
                                            itemDoneBytes = (doneBytes - itemBaseBytes).coerceAtLeast(0),
                                            itemTotalBytes = item.size.coerceAtLeast(0),
                                        )
                                    )
                                }
                            }
                            if (copied) {
                                ok++
                                if (request.op == TransferOp.MOVE) {
                                    gate.checkpoint()
                                    try {
                                        vfsSrc.delete(listOf(item.source))
                                        movedSources += item.source
                                        // 源删除成功才算 MOVE 完成；删除失败要继续重试，不能算已完成
                                        completedItems += item.source
                                        // 恢复后它会被 completedItems / movedSources 过滤掉，计数要跨轮保留。
                                        carriedOk++
                                    } catch (c: VfsException.Cancelled) {
                                        throw c
                                    } catch (p: PauseSignal) {
                                        throw p
                                    } catch (e: Exception) {
                                        recordFailure(item.source, "已复制但删除源失败：${e.message}", sourceCopied = true, dest = target)
                                    }
                                }
                                // COPY 的完成标记在 transferFile 里 commit+校验成功后加（见该方法）
                            } else {
                                skipped++
                            }
                        }
                    }
                } catch (e: VfsException.Cancelled) {
                    throw e
                } catch (e: PauseSignal) {
                    // 暂停信号必须穿透单项的「失败继续」处理，交给 run() 收尾并让出槽位
                    throw e
                } catch (e: Exception) {
                    Logx.w("TransferTask", "item failed ${item.source}: ${e.message}", e)
                    recordFailure(item.source, (e as? VfsException)?.userMessage ?: e.message ?: "未知错误", dest = attemptedDestination)
                }
            }

            // MOVE 只清理成功迁移后留下的空目录；被跳过的子树绝不能顺手删掉。
            if (request.op == TransferOp.MOVE) {
                val dirs = executionPlan.items
                    .filter { it.isDirectory && skippedRoots.none { root -> isSameOrDescendant(it.source, root) } }
                    .sortedByDescending { it.depth }
                for (dir in dirs) {
                    gate.checkpoint()
                    try {
                        val vfs = locator.find(dir.source) ?: continue
                        if (vfs.list(dir.source).isEmpty()) {
                            vfs.delete(listOf(dir.source))
                            movedSources += dir.source
                        }
                    } catch (c: VfsException.Cancelled) {
                        throw c
                    } catch (p: PauseSignal) {
                        throw p
                    } catch (_: Exception) {
                        // Empty-directory cleanup is best-effort; file-level failures remain recorded.
                    }
                }
            }

            gate.checkpoint()
            val doneNote = buildList {
                if (failedCount > 0) add("失败 $failedCount 项")
                if (executionPlan.skippedSymlinks.isNotEmpty()) {
                    add("跳过 ${executionPlan.skippedSymlinks.size} 个符号链接")
                }
                if (executionPlan.unsafeNames.isNotEmpty()) {
                    add("跳过 ${executionPlan.unsafeNames.size} 个名字不安全的条目")
                }
            }.joinToString(" · ").ifBlank { null }
            _state.value = TaskState.Done(
                ok = ok,
                skipped = skipped,
                failed = failedCount,
                bytes = doneBytes,
                elapsedMs = System.currentTimeMillis() - startedAt,
                note = doneNote,
                failures = failed,
                failureTotal = failedCount,
                verifiedCount = verifiedCount,
                failedVerify = verifyFailedSources.size,
            )
        } catch (c: VfsException.Cancelled) {
            // 取消时保留可续传目标的 .part 与断点记录。
            // 已在快路径 / 已完成项里搬走的内容要写进文案：否则用户看到「已取消」会以为什么都没做。
            if (ok > 0 || skipped > 0) cancelledNote = "已完成 $ok 项" + if (skipped > 0) "、跳过 $skipped 项" else ""
            _state.value = TaskState.Cancelled
        } catch (p: PauseSignal) {
            // 暂停：让出 worker 槽位（不再挂在闸门里占并发位）。断点已由 transferFile 的
            // 失败路径落盘（可续传目标保留 .part；不可续传目标 abort 半成品）。
            //
            // 顺序很重要：先立标志再写状态 —— cancel() 靠 yieldedOnPause 判断
            // 「这个任务已经不在 run() 里了」，需要自己落终态。
            yieldedOnPause = true
            if (gate.isCancelled) {
                // 暂停与取消擦肩而过：取消优先
                yieldedOnPause = false
                _state.value = TaskState.Cancelled
                return
            }
            _state.value = TaskState.Paused
            if (gate.isCancelled) {
                yieldedOnPause = false
                _state.value = TaskState.Cancelled
                return
            }
            // 暂停与恢复擦肩而过（用户连点）：闸门已经恢复，立即重新入队续跑，
            // 否则任务会永远停在 Paused —— 那次 resume() 已经执行过了。
            if (!gate.paused.value) requestRequeue()
        } catch (e: Exception) {
            Logx.e("TransferTask", "task failed: ${e.message}", e)
            _state.value = TaskState.Failed((e as? VfsException)?.userMessage ?: e.message ?: "传输失败")
        }
    }

    /** UI 用的任务快照（进度 / 冲突 / 完成状态变化时由引擎重新生成） */
    fun toSnapshot(): TransferTaskSnapshot {
        val s = _state.value

        /**
         * 任务行副标题（UI 的第二行；拿不到的字段自动省略）：
         *  - 运行中：`12/156 项 · 1.2 G/2.0 G · 2.1 M/s · 剩 3m`；
         *  - 完成：`成功 x · 跳过 y · 失败 z · 用时 …`；
         *  - 其余状态：一句话说明。
         */
        val subtitle = when (s) {
            is TaskState.Running -> statsLine(s, withSpeed = true)
            is TaskState.Done -> buildString {
                append("成功 ${s.ok}")
                if (s.skipped > 0) append(" · 跳过 ${s.skipped}")
                if (s.failed > 0) append(" · 失败 ${s.failed}")
                append(" · 用时 ${com.u707t.panelfm.core.common.Fmt.duration(s.elapsedMs)}")
                s.note?.takeIf { it.isNotBlank() }?.let { append(" · $it") }
            }
            is TaskState.Failed -> s.message
            is TaskState.Cancelled -> "已取消" + (cancelledNote?.let { "（$it）" } ?: "")
            is TaskState.Paused -> "已暂停"
            is TaskState.WaitingConflict -> "等待冲突处理"
            is TaskState.Cancelling -> "正在取消操作…"
            TaskState.Queued -> "排队中"
        }

        // 暂停 / 取消中：状态本身不带字节数，但进度条不该在按下暂停的瞬间跳回 0。
        // 沿用最后一次 Running 快照（lastRunning 由 running() 维护，暂停期间仍在更新）。
        val retained = if (s is TaskState.Paused || s is TaskState.Cancelling) lastRunning else null

        return TransferTaskSnapshot(
            id = id,
            title = title,
            subtitle = subtitle,
            state = s,
            op = request.op,
            fromLabel = request.sources.firstOrNull()?.let { it.parent?.dirLabel() ?: "/" } ?: "",
            toLabel = request.destDir.dirLabel(),
            retainedProgress = retained?.let {
                if (it.totalBytes > 0) (it.doneBytes.toFloat() / it.totalBytes).coerceIn(0f, 1f) else -1f
            } ?: -1f,
            retainedName = retained?.currentName.orEmpty(),
            retainedStats = retained?.let { statsLine(it, withSpeed = false) }.orEmpty(),
            verify = request.verify,
            destDir = request.destDir,
            completedCount = completedItems.size,
        )
    }

    /**
     * 统计行：`1/3 项 · 282.82 M / 949.47 M · 49.81 M/s · 剩 0:13`。
     *
     * 两处共用（运行中 / 暂停时保留的最后一帧），避免各拼一套格式：
     *  - `总项数未知`（还在统计）时不写 `0/0 项` —— 旧实现在「正在统计…」阶段会显示这个假值；
     *  - [withSpeed] 关闭时不给速度 / 剩余时间：暂停后这两个数都是上一帧的残影，留着会误导。
     */
    private fun statsLine(s: TaskState.Running, withSpeed: Boolean): String = listOfNotNull(
        if (s.total > 0) "${s.index}/${s.total} 项" else null,
        Fmt.transferred(s.doneBytes, s.totalBytes).ifBlank { null },
        if (withSpeed) Fmt.speed(s.speedBps).takeIf { it.isNotBlank() } else null,
        if (withSpeed && s.etaSeconds > 0) "剩 ${Fmt.eta(s.etaSeconds)}" else null,
    ).joinToString(" · ")

    private sealed interface FastPathTarget {
        data object Skip : FastPathTarget
        data class Execute(val target: VfsUri) : FastPathTarget
        data class Fallback(val target: VfsUri) : FastPathTarget
    }

    private data class FallbackRoot(
        val source: VfsUri,
        val target: VfsUri,
        /** true = 服务端快路径返回 false 前可能已经写过一半（见 [retainedOverwriteRoots]）。 */
        val mayHaveWritten: Boolean = false,
    )

    private suspend fun resolveFastPathTarget(
        source: VfsUri,
        desired: VfsUri,
        vfs: com.u707t.panelfm.core.vfs.VirtualFileSystem,
        sourceMeta: FileMetadata,
    ): FastPathTarget {
        val sameAsSource = sameEntity(source, desired, vfs)
        if (sameAsSource) return FastPathTarget.Skip

        val existing = existingOrNull(vfs, desired) ?: return FastPathTarget.Execute(desired)
        // 目标已存在：冲突判断 / 覆盖 / 目录合并统一交给慢路径。快路径在这里先问一次再降级
        // 会让同一个冲突问两遍（appliedPolicy 只对「全部应用」生效），也会为了 rename 先删旧目标。
        // 慢路径对同类型文件覆盖使用临时文件 + commit 原子替换，对目录采用合并语义。
        return FastPathTarget.Fallback(desired)
    }

    private fun itemCountForRoot(plan: OperationPlan, root: VfsUri): Int =
        plan.items.count { isSameOrDescendant(it.source, root) }.coerceAtLeast(1)

    private fun bytesForRoot(plan: OperationPlan, root: VfsUri): Long =
        plan.items
            .filter { !it.isDirectory && isSameOrDescendant(it.source, root) }
            .sumOf { it.size.coerceAtLeast(0) }

    private data class DirectoryMapping(
        val sourceRoot: VfsUri,
        val targetRoot: VfsUri,
    )

    private data class DirectoryResolution(
        val mappings: List<DirectoryMapping>,
        val skippedRoots: Set<VfsUri>,
    )

    /** 顶层条目（服务端快路径按顶层操作，目录内部由协议递归处理） */
    private suspend fun rootItems(sources: List<VfsUri>): List<Pair<VfsUri, VfsUri>> {
        val result = mutableListOf<Pair<VfsUri, VfsUri>>()
        for (src in sources) {
            val vfs = locator.find(src) ?: throw VfsException.Unsupported("源位置不可用：${src.authority}")
            val meta = vfs.stat(src)
            result += src to (request.destinations[src] ?: request.destDir.child(meta.name))
        }
        return result
    }

    /**
     * 解决慢路径下的顶层目录冲突。
     *
     * 目录不能简单当成一个文件处理：KEEP_BOTH 必须重映射整棵子树，
     * SKIP 必须阻止后续子项继续写入，已有目录则采用合并语义。
     */
    private suspend fun resolveDirectoryRoots(plan: OperationPlan): DirectoryResolution {
        val destVfs = locator.find(request.destDir)
            ?: throw VfsException.Unsupported("目标位置不可用（会话已关闭？）")
        val mappings = retainedDirectoryMappings.map { DirectoryMapping(it.key, it.value) }.toMutableList()
        val skipped = retainedSkippedRoots.toMutableSet()

        plan.items
            .filter { it.isDirectory && request.sources.contains(it.source) }
            .forEach { root ->
                gate.checkpoint()
                if (root.source in retainedDirectoryMappings || root.source in retainedSkippedRoots) return@forEach
                val desired = root.dest
                val existing = existingOrNull(destVfs, desired)
                if (existing == null) {
                    mappings += DirectoryMapping(root.source, desired)
                    retainedDirectoryMappings[root.source] = desired
                    return@forEach
                }

                val sameAsSource = sameEntity(root.source, desired, destVfs)
                if (sameAsSource) {
                    skipped += root.source
                    retainedSkippedRoots += root.source
                    return@forEach
                }

                when (decideConflict(root.source, desired, existing, root, root.isDirectory)) {
                    ConflictPolicy.SKIP -> {
                        skipped += root.source
                        retainedSkippedRoots += root.source
                    }
                    ConflictPolicy.KEEP_BOTH -> {
                        val target = keepBoth(destVfs, desired)
                        mappings += DirectoryMapping(root.source, target)
                        retainedDirectoryMappings[root.source] = target
                    }
                    ConflictPolicy.OVERWRITE -> {
                        // 同类型目录按 MT/文件管理器惯例合并，子文件再逐项覆盖/跳过；
                        // 只有「目录 vs 文件」才先删除目标。
                        if (!existing.isDirectory) deleteForOverwrite(destVfs, desired)
                        mappings += DirectoryMapping(root.source, desired)
                        retainedDirectoryMappings[root.source] = desired
                    }
                    ConflictPolicy.ASK -> error("未解析的冲突策略")
                }
            }
        return DirectoryResolution(mappings, skipped)
    }

    private fun mappedDestination(item: PlanItem, mappings: List<DirectoryMapping>): VfsUri {
        val mapping = mappings
            .filter { isSameOrDescendant(item.source, it.sourceRoot) }
            .maxByOrNull { it.sourceRoot.path.length }
            ?: return item.dest
        val sourceRoot = mapping.sourceRoot.path.trimEnd('/').ifEmpty { "/" }
        val suffix = if (sourceRoot == "/") item.source.path else item.source.path.removePrefix(sourceRoot)
        return mapping.targetRoot.withPath(mapping.targetRoot.path.trimEnd('/') + suffix)
    }

    private fun rebaseDestination(original: VfsUri, oldRoot: VfsUri, newRoot: VfsUri): VfsUri {
        val oldPath = oldRoot.path.trimEnd('/').ifEmpty { "/" }
        val suffix = if (oldPath == "/") {
            original.path
        } else {
            original.path.removePrefix(oldPath)
        }
        return newRoot.withPath(newRoot.path.trimEnd('/') + suffix)
    }

    private fun isSameOrDescendant(candidate: VfsUri, root: VfsUri): Boolean {
        if (!candidate.sameMount(root)) return false
        val rootPath = root.path.trimEnd('/').ifEmpty { "/" }
        val candidatePath = candidate.path.trimEnd('/').ifEmpty { "/" }
        return candidatePath == rootPath ||
            (rootPath != "/" && candidatePath.startsWith(rootPath + "/"))
    }

    /** 只把「确实不存在」当成不存在；认证/网络/协议异常必须继续抛出。 */
    private suspend fun existingOrNull(
        vfs: com.u707t.panelfm.core.vfs.VirtualFileSystem,
        uri: VfsUri,
    ): FileMetadata? = try {
        vfs.stat(uri)
    } catch (_: VfsException.NotFound) {
        null
    }

    private fun sameEntity(
        left: VfsUri,
        right: VfsUri,
        vfs: com.u707t.panelfm.core.vfs.VirtualFileSystem,
    ): Boolean = sameFileIdentity(left, right) ||
        (vfs as? VfsFileIdentityResolver)?.sameFileIdentity(left, right) == true

    /**
     * 覆盖前的整目标删除。**只应在这些类型不兼容的路径上使用**；同类型文件覆盖
     * 始终由 openWrite 的临时文件和 commit 替换，不能提前丢掉旧目标。
     *
     *  - 快路径：rename / serverSideCopy 需要一个不存在的目标名腾位；
     *  - 源目类型冲突（文件↔文件夹）：改名语义上无法「替换」异型目标；
     *  - 不可续传目标：没有 `.part` 可回退，替换语义由预删保证。
     * 可续传目标的同名文件覆盖**不预删**（见 [resolveDest]）：交给 commit 原子替换。
     */
    private suspend fun deleteForOverwrite(
        vfs: com.u707t.panelfm.core.vfs.VirtualFileSystem,
        uri: VfsUri,
    ) {
        try {
            vfs.delete(listOf(uri))
        } catch (e: Exception) {
            throw if (e is VfsException) e else VfsException.Io("无法覆盖目标：${uri.name}", e)
        }
        // delete() 成功返回不等于目标已经消失（部分远端实现可能静默失败）。
        if (existingOrNull(vfs, uri) != null) {
            throw VfsException.Io("无法覆盖目标：${uri.name}（删除后仍存在）")
        }
    }

    /** 冲突处理：返回实际写入目标（null = 跳过） */
    private suspend fun resolveDest(
        item: PlanItem,
        desired: VfsUri,
        destVfs: com.u707t.panelfm.core.vfs.VirtualFileSystem,
    ): VfsUri? {
        val source = item.source
        val sameAsSource = sameEntity(source, desired, destVfs)
        // 先判断自身复制，避免对某些 VFS 再 stat 一次后误删源文件。
        if (sameAsSource) return null
        val existing = existingOrNull(destVfs, desired) ?: return desired
        val decided = decideConflict(source, desired, existing, item, item.isDirectory)
        return when (decided) {
            ConflictPolicy.OVERWRITE -> {
                // **不预删文件**：所有协议的 openWrite 都写临时区（本地 `.part` /
                // SFTP 断点文件 / SMB rename(replace) / FTP `.part`+RNTO / WebDAV
                // `.part`+MOVE / S3 multipart），提交时才原子替换正式名。
                //
                // 旧实现在这里对「不可续传目标」预删，等于把「新旧都没了」的窗口重新
                // 打开：传输失败 / 取消后目标目录里既没有旧文件也没有新文件。
                // FtpVfs 的 commit 里明写了「不做先删旧再重试——那会给新旧都没了留窗口」，
                // 引擎不该在上一层把它做掉。
                //
                // 唯一必须预删的是「文件覆盖目录」：commit 的改名无法把文件替换进目录。
                if (existing.isDirectory) deleteForOverwrite(destVfs, desired)
                desired
            }
            ConflictPolicy.SKIP -> null
            ConflictPolicy.KEEP_BOTH -> keepBoth(destVfs, desired)
            ConflictPolicy.ASK -> error("未解析的冲突策略")
        }
    }

    private suspend fun decideConflict(
        source: VfsUri,
        desired: VfsUri,
        existing: FileMetadata,
        sourceItem: PlanItem?,
        sourceIsDirectory: Boolean,
    ): ConflictPolicy {
        // 显式策略优先（v2.8.10 复核 N7）：用户「全部跳过」或调用方指定 SKIP/OVERWRITE/KEEP_BOTH
        // 时不能被执行细节盖掉 —— 只有默认 ASK 才需要替用户做决定。
        val policy = appliedPolicy ?: request.conflict
        if (!policy.needsConflictPrompt()) return policy
        // 快路径可能已写过一半的根：目标内容出自本次传输，直接覆盖，不再问一次
        // （否则「移动失败降级」会为引擎自己写的每个文件弹一次确认框，见 [retainedOverwriteRoots]）。
        if (retainedOverwriteRoots.any { isSameOrDescendant(source, it) }) return ConflictPolicy.OVERWRITE
        return askConflict(source, desired, existing, sourceItem, sourceIsDirectory)
    }

    private suspend fun askConflict(
        source: VfsUri,
        desired: VfsUri,
        existing: FileMetadata,
        sourceItem: PlanItem?,
        sourceIsDirectory: Boolean,
    ): ConflictPolicy {
        val info = ConflictInfo(
            index = 0,
            total = 1,
            sourceName = source.name,
            sourceSize = sourceItem?.size ?: -1,
            sourceModified = sourceItem?.lastModified ?: -1,
            destName = existing.name,
            destSize = existing.size,
            destModified = existing.lastModified,
            isDirectory = existing.isDirectory,
            isMove = request.op == TransferOp.MOVE,
            sourceIsDirectory = sourceIsDirectory,
            token = CONFLICT_SEQ.incrementAndGet(),
        )
        val waiter = CompletableDeferred<ConflictDecision>()
        conflictWaiter = waiter
        _state.value = TaskState.WaitingConflict(info)
        val decision = try {
            waiter.await()
        } catch (_: kotlinx.coroutines.CancellationException) {
            throw VfsException.Cancelled()
        } finally {
            conflictWaiter = null
        }
        return decision.policy
    }

    private suspend fun keepBoth(
        destVfs: com.u707t.panelfm.core.vfs.VirtualFileSystem,
        desired: VfsUri,
    ): VfsUri {
        val name = desired.name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (i < 1000) {
            val candidate = desired.parent?.child("$base ($i)$ext") ?: return desired
            if (existingOrNull(destVfs, candidate) == null) return candidate
            i++
        }
        throw VfsException.Conflict(desired)
    }

    /** VerifyMode 的实际执行：SIZE 校验长度，HASH 再做 SHA-256 流式校验。 */
    private suspend fun verifyFile(item: PlanItem, target: VfsUri) {
        if (request.verify == VerifyMode.NONE) return
        try {
            val srcVfs = locator.find(item.source) ?: throw VfsException.Unsupported("源会话已关闭")
            val dstVfs = locator.find(target) ?: throw VfsException.Unsupported("目标会话已关闭")
            val targetMeta = dstVfs.stat(target)
            gate.checkpoint()
            if (targetMeta.isDirectory || (item.size >= 0 && targetMeta.size != item.size)) {
                throw VfsException.ProtocolError(
                    "传输校验失败：${item.source.name} 大小 ${item.size}，目标大小 ${targetMeta.size}",
                )
            }
            if (request.verify == VerifyMode.HASH) {
                val sourceHash = digest(srcVfs, item.source)
                val targetHash = digest(dstVfs, target)
                gate.checkpoint()
                if (!sourceHash.contentEquals(targetHash)) {
                    throw VfsException.ProtocolError("传输校验失败：${item.source.name} 内容不一致")
                }
            }
            // A1：真正校验通过才计数；重试后通过要把之前的失败标记撤掉（见字段 KDoc）。
            verifiedCount++
            verifyFailedSources.remove(item.source)
        } catch (c: VfsException.Cancelled) {
            throw c
        } catch (p: PauseSignal) {
            throw p
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // 校验本身失败 / 读目标失败：都算「该文件未通过校验」，最终结果如实显示。
            verifyFailedSources += item.source
            throw e
        }
    }

    private suspend fun digest(
        vfs: com.u707t.panelfm.core.vfs.VirtualFileSystem,
        uri: VfsUri,
    ): ByteArray {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val reader = vfs.openRead(uri)
        activeReader.set(reader)
        try {
            val buffer = ByteArray(BUFFER_SIZE)
            var emptyReads = 0
            while (true) {
                gate.checkpoint()
                val n = reader.read(buffer, 0, buffer.size)
                if (n < 0) break
                if (n == 0) {
                    if (++emptyReads >= MAX_EMPTY_READS) {
                        throw VfsException.ProtocolError("读取无进展，源会话可能异常")
                    }
                    continue
                }
                emptyReads = 0
                digest.update(buffer, 0, n)
            }
            gate.checkpoint()
            return digest.digest()
        } catch (e: Exception) {
            if (gate.isCancelled || gate.paused.value) gate.checkpoint()
            throw e
        } finally {
            closeReaderIfOwned(reader)
        }
    }

    /** 单文件泵：offset 续传 → chunk 循环 → commit → 可选校验。 */
    private suspend fun transferFile(
        item: PlanItem,
        target: VfsUri,
        index: Int,
        totalBytes: Long,
        onDelta: suspend (Long) -> Unit,
    ): Boolean {
        val srcVfs = locator.find(item.source) ?: throw VfsException.Unsupported("源会话已关闭")
        val dstVfs = locator.find(target) ?: throw VfsException.Unsupported("目标会话已关闭")

        val srcMeta = srcVfs.stat(item.source)
        val validator = srcMeta.etag?.takeIf { it.isNotBlank() }?.let { "etag:$it" }
            ?: srcMeta.lastModified.takeIf { it > 0 }?.toString()
        val resumable = dstVfs.capabilities.resumable != Resumability.NONE
        var startOffset = 0L
        var staging = if (resumable) com.u707t.panelfm.core.vfs.newResumePart(target) else null
        if (resumable) {
            val entry = resumeStore.findFor(item.source, target)
            if (entry != null &&
                com.u707t.panelfm.core.vfs.isOwnedResumePart(target, entry.tempUri)
            ) {
                val part = checkNotNull(entry.tempUri)
                val partMeta = existingOrNull(dstVfs, part)
                if (partMeta != null && !partMeta.isDirectory && !partMeta.isSymlink) {
                    staging = part
                    // A changed/unknown source restarts in its own file instead of abandoning another UUID.
                    if (item.size > 0 && entry.total == item.size && entry.offset in 1..item.size &&
                        validator != null && entry.validator == validator && partMeta.size >= entry.offset
                    ) startOffset = entry.offset
                }
            }
        }

        val reader = srcVfs.openRead(item.source, offset = startOffset)
        activeReader.set(reader)
        try {
            if (item.size in 1 until startOffset) {
                throw VfsException.ProtocolError("续传偏移异常：$startOffset > ${item.size}")
            }
        } catch (e: Exception) {
            closeReaderIfOwned(reader)
            throw e
        }

        var writer: VfsWriter? = null
        var readerClosed = false
        var committed = false
        var written = startOffset
        // 断点落盘节流：旧实现**每 256 KB** 写一次 SQLite（1 GB 文件 ≈ 4096 次 INSERT，
        // 全部发生在传输关键路径上）。改为 ≥1 s 落一次，并在失败/取消时补记最终偏移。
        val resumeThrottle = Throttle(1000)
        // 限速用任务级的 [rateLimiter]（跨文件共享预算），不能在这里 new —— 见其 KDoc。
        try {
            // openWrite 失败时 writer 仍为 null，但 finally 仍会关闭已经打开的 reader。
            val size = item.size.takeIf { it >= 0 }
            writer = if (staging != null) dstVfs.openWriteStaged(target, size, startOffset, staging)
                else dstVfs.openWrite(target, size, startOffset)
            val out = writer
            var emptyReads = 0
            val buffer = ByteArray(BUFFER_SIZE)
            if (startOffset > 0) onDelta(startOffset)
            while (true) {
                gate.checkpoint()
                val n = reader.read(buffer, 0, buffer.size)
                if (n < 0) break
                if (n == 0) {
                    if (++emptyReads >= MAX_EMPTY_READS) {
                        throw VfsException.ProtocolError("读取无进展，源会话可能异常")
                    }
                    continue
                }
                emptyReads = 0
                out.write(buffer, 0, n)
                written += n
                onDelta(n.toLong())
                // 限速：超预算时 sleep 到预算恢复。sleep 期间不阻塞取消 / 暂停 ——
                // delay 是可中断的挂起点，醒来后下一次 checkpoint 立刻生效。
                val throttleMs = rateLimiter.consume(n.toLong())
                if (throttleMs > 0L) {
                    kotlinx.coroutines.delay(throttleMs)
                    gate.checkpoint()
                }
                if (resumable && resumeThrottle.shouldReport()) {
                    saveResumePoint(item, target, staging, index, written, validator)
                }
            }
            if (item.size >= 0 && written != item.size) {
                throw VfsException.ProtocolError("源文件长度发生变化：预期 ${item.size}，实际 $written")
            }
            gate.checkpoint()
            out.flush()
            out.commit()
            committed = true
            resumeStore.clearFor(item.source, target)
            // 先释放源流再做校验：FTP 等协议的控制/数据通道不能嵌套占用。
            closeReaderIfOwned(reader)
            readerClosed = true

            // MT「保留文件时间」：提交后把源文件的 mtime 写回目标（失败静默）。
            if (preserveModifiedTime && item.lastModified > 0) {
                runCatching { dstVfs.setModified(target, item.lastModified) }
            }
            verifyFile(if (item.size < 0) item.copy(size = written) else item, target)
            // v2.7.6（审计 🟡2）：COPY 已 commit + 校验成功即算完成。标记必须放在下面这次
            // checkpoint 之前 —— 用户在 commit 后瞬间按暂停时，恢复仍不应重传这个文件。
            if (request.op == TransferOp.COPY) {
                completedItems += item.source
                // 恢复后它会被 completedItems 过滤掉，本轮/跨轮的 ok 计数要保留（QA F1）。
                carriedOk++
            }
            gate.checkpoint()
            resumeStore.clearFor(item.source, target)
            return true
        } catch (e: Exception) {
            withContext(NonCancellable) {
                val activeWriter = writer
                if (activeWriter != null) {
                    if (resumable && !committed) {
                        // 可续传目标（本地 / SFTP / SMB）：保留 .part 与断点记录。
                        runCatching { activeWriter.close() }
                        // 节流后可能少记最后不到 1 秒的偏移 → 这里补一次最终进度，
                        // 下次续传从正确位置接上（写失败也不应影响原始异常）。
                        if (written > startOffset) {
                            saveResumePoint(item, target, staging, index, written, validator)
                        } else if (startOffset == 0L) {
                            runCatching { activeWriter.abort() }
                        }
                    } else if (!committed) {
                        // 不可续传目标（FTP / WebDAV / S3 / 压缩包）：清理半成品。
                        runCatching { activeWriter.abort() }
                    }
                }
            }
            if (gate.isCancelled || gate.paused.value) gate.checkpoint()
            throw e
        } finally {
            if (!readerClosed) closeReaderIfOwned(reader)
            runCatching { writer?.close() }
        }
    }

    /**
     * 落盘一条断点记录。
     *
     * 写入失败**不能**中断传输（最坏情况只是下次从头重传），因此在这里吞掉异常并只记日志；
     * 调用方负责节流（见 [transferFile] 里的 `resumeThrottle`）。
     */
    private suspend fun saveResumePoint(
        item: PlanItem,
        target: VfsUri,
        tempUri: VfsUri?,
        index: Int,
        offset: Long,
        validator: String?,
    ) {
        runCatching {
            resumeStore.save(
                ResumeEntry(
                    taskId = id, itemIndex = index, source = item.source, dest = target,
                    tempUri = tempUri, offset = offset, total = item.size,
                    validator = validator, updatedAt = System.currentTimeMillis(),
                )
            )
        }.onFailure { Logx.w("TransferTask", "resume save failed: ${it.message}", it) }
    }

    companion object {
        /** 冲突对话框的全局序号（跨任务唯一；见 [ConflictInfo.token]）。 */
        private val CONFLICT_SEQ = java.util.concurrent.atomic.AtomicLong(0)
        const val BUFFER_SIZE = 256 * 1024
        private const val MAX_EMPTY_READS = 3

        /** 服务端批量操作（S3 目录 rename / copy）的进度上报间隔：~10Hz。 */
        private const val BULK_PROGRESS_INTERVAL_MS = 100L
    }
}

/**
 * 目录短名 —— MT 进度块的「从: / 到:」只显示末级目录名（截图里是 `Vedios` / `一键另存`）。
 * 根目录没有名字，退回 `displayPath`（`/`）。
 */
private fun VfsUri.dirLabel(): String = name.ifBlank { displayPath }
