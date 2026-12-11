package com.u707t.panelfm.core.transfer

import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.common.PanelDispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 传输引擎：任务队列 + 并发控制。
 *  - 默认 2 个任务并行（可在设置里改 1–4）
 *  - 任务内部单文件串行；服务端可直连时零中转
 *  - [tasks] 只反映「列表增删」；任务自身的进度 / 冲突 / 完成状态在 [taskEvents] / [snapshots] 里，
 *    UI 必须观察后者，否则进度与冲突对话框永远不会刷新。
 *  - 任务结束后自动收场：完成 / 已取消保留 [finishedRetentionMs] 供用户确认结果后自动移除
 *    （「任务条/列表不消失」的修法）；**失败不自动移除** —— 错误必须留痕，由用户手动处理。
 */
class TransferEngine(
    private val planner: FileOperationPlanner,
    private val locator: com.u707t.panelfm.core.vfs.VfsLocator,
    private val resumeStore: ResumeStore,
    private val dispatchers: PanelDispatchers,
    private val scope: CoroutineScope,
    /** Reader.close() 可能进行阻塞协议往返；复用引擎 Job，调度切到 IO，避免独立 scope 泄漏。 */
    private val interruptScope: CoroutineScope =
        CoroutineScope(scope.coroutineContext + kotlinx.coroutines.Dispatchers.IO),
    maxConcurrent: Int = 2,
    /** 完成 / 已取消的任务在列表里的保留时长（毫秒）；测试可调小。 */
    private val finishedRetentionMs: Long = DEFAULT_FINISHED_RETENTION_MS,
) {

    private val _tasks = MutableStateFlow<List<TransferTask>>(emptyList())
    val tasks: StateFlow<List<TransferTask>> = _tasks

    /**
     * 任务事件流：任务增删、以及**任一任务的状态变化**（进度 / 等待冲突 / 完成 / 取消…）时都会发射。
     * 注意：不能用 StateFlow（去重会吞掉「同一个任务对象状态变了」的发射），UI 侧只 collect。
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val taskEvents: Flow<List<TransferTask>> = _tasks.flatMapLatest { list ->
        if (list.isEmpty()) flowOf(list)
        else combine(list.map { it.state }) { _ -> list }
    }

    /** 任务状态快照流（内容随状态变化，可直接 collectAsState 渲染）。 */
    val snapshots: Flow<List<TransferTaskSnapshot>> =
        taskEvents.map { list -> list.map { it.toSnapshot() } }

    /** 按 id 找任务（UI 操作暂停 / 继续 / 取消 / 冲突处理用） */
    fun findTask(id: String): TransferTask? = _tasks.value.firstOrNull { it.id == id }

    private val queue = Channel<TransferTask>(Channel.UNLIMITED)
    private val workers = java.util.concurrent.atomic.AtomicInteger(0)

    /** 每个任务的自动收场协程句柄：任务被移除时必须能取消，否则会一直等一个不会发生的终态。 */
    private val watchers = java.util.concurrent.ConcurrentHashMap<String, Job>()

    /** Per-engine destination entity locks (never process-global; see [DestinationDirectoryLocks]). */
    private val destinationLocks = DestinationDirectoryLocks()

    suspend fun <T> withDestinationLock(uri: com.u707t.panelfm.core.vfs.VfsUri, action: suspend () -> T): T =
        destinationLocks.withLock(destinationIdentity(locator, uri), action)

    /** 正在运行的任务数（严格按 [maxConcurrent] 限流，支持运行中调整） */
    private val runningCount = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile
    var maxConcurrent: Int = maxConcurrent.coerceIn(1, 4)

    /**
     * MT「保留文件时间」全局默认：设置页写入，enqueue 时补进 request。
     * 放在引擎上而不是每个调用点，避免漏掉新增的入队路径。
     */
    @Volatile
    var preserveModifiedTime: Boolean = true

    /**
     * MT「传输限速」（字节/秒；0 = 不限，v2.7.0）：设置页写入，enqueue 时补进 request。
     *
     * 与 [preserveModifiedTime] 同理放在引擎上 —— 所有入队路径（跨窗格、解压、
     * 目录对比复制、失败重试）都经过 [enqueue]，一处接线就全覆盖。
     */
    @Volatile
    var rateLimitBytesPerSec: Long = 0L

    init {
        repeat(this.maxConcurrent) { startWorker() }
    }

    private fun startWorker() {
        workers.incrementAndGet()
        scope.launch {
            for (task in queue) {
                // 并发限流：原子占额度（支持运行中下调；避免 4→1 时旧 worker 仍并发跑 4 个任务）
                while (true) {
                    val cur = runningCount.get()
                    if (cur < maxConcurrent) {
                        if (runningCount.compareAndSet(cur, cur + 1)) break
                    } else {
                        kotlinx.coroutines.delay(25)
                    }
                }
                try {
                    // 槽位在 `run()` 返回后释放。v2.2.5 起暂停**不再挂闸门**：checkpoint()
                    // 抛 PauseSignal → run() 收尾返回 → 槽位立刻空出来，恢复时由 onRequeue 重新入队。
                    // 唯一会长期占位的状态是「等待冲突」—— 那是等用户做选择，不是空转。
                    runCatching { task.run() }
                        .onFailure { Logx.e("TransferEngine", "worker crashed: ${it.message}", it) }
                } finally {
                    runningCount.decrementAndGet()
                }
                // Claim a retirement slot atomically; concurrent workers must never all retire
                // based on the same stale workers/maxConcurrent observation.
                if (retireWorkerIfAboveLimit()) return@launch
            }
        }
    }

    private fun retireWorkerIfAboveLimit(): Boolean {
        while (true) {
            val current = workers.get()
            if (current <= maxConcurrent) return false
            if (workers.compareAndSet(current, current - 1)) return true
        }
    }

    /** 调整并发：通过增减 worker 实现（运行中亦可；下调时多余 worker 空闲后退出） */
    fun updateConcurrency(n: Int) {
        val target = n.coerceIn(1, 4)
        maxConcurrent = target
        while (workers.get() < target) startWorker()
    }

    /**
     * 入队前的门禁（v2.7.0「仅 Wi-Fi」）：返回非 null 表示拒绝，字符串是给用户的原因。
     *
     * 放在**引擎**而不是某个调用点：入队路径有 6 处（跨窗格 / 解压 / 目录对比 /
     * 预览保存 / 失败重试 / 批量），改在调用点必然漏掉裸 `enqueue`。
     * 由 app 层注入（`core:transfer` 不认识 Android 的网络 API）。
     */
    @Volatile
    var enqueueGate: ((TransferRequest) -> String?)? = null

    /**
     * 入队结论（v2.8.10，审计 🟡1）。
     *
     * 旧实现用引擎上的**共享可变字段** `lastRejection` 把「被拒原因」传给调用方：
     * `enqueue()` 内部要建任务并同步落库（毫秒级窗口），A（放行）与 B（被拒）并发时
     * B 写下的原因会被 A 读到 —— 任务其实已经入队，调用方却拿到「被拒」并
     * `fileClipboard.releaseMove(revision)` 提前释放移动占位（同一批源可以被再粘一次）；
     * 反向交错则丢掉拒绝原因，`extractArchiveTo` 打出「解压 N 项」却没有任务。
     * 现在拒绝原因**只作为本次调用的返回值**传递，引擎不再保存跨调用状态。
     */
    sealed interface EnqueueOutcome {
        /**
         * 已接受。[merged] = true 表示命中「相同 (op, sources, destDir) 的未完成任务」，
         * 没有新建任务（连点两次粘贴不会传两遍）。
         */
        data class Accepted(val task: TransferTask, val merged: Boolean = false) : EnqueueOutcome

        /** 被门禁拒绝（「仅 Wi-Fi」等）；[reason] 是给用户的原因，任务不建、不落库。 */
        data class Rejected(val reason: String) : EnqueueOutcome
    }

    /** 入队串行化：查重 + 落库 + 进列表必须是一个原子段（并发入队不能各建一个任务）。 */
    private val enqueueLock = Any()

    /**
     * 入队（兼容入口，30+ 处调用与测试依赖「非空返回」）。
     *
     * 被门禁拒绝时仍是旧语义：返回一个**已取消的占位任务**（不进队列、不落库）。
     * 拒绝原因只有 [enqueueOrReject] 会交出来，需要区分「接受 / 拒绝 / 合并」的调用方应直接用那个。
     */
    fun enqueue(request: TransferRequest): TransferTask =
        when (val outcome = enqueueOrReject(request)) {
            is EnqueueOutcome.Accepted -> outcome.task
            is EnqueueOutcome.Rejected -> TransferTask(
                request = request,
                planner = planner,
                locator = locator,
                resumeStore = resumeStore,
                destinationLocks = destinationLocks,
                interruptScope = interruptScope,
            ).also { it.cancel() }
        }

    /**
     * 入队并返回结论（唯一收口）：相同请求合并 / 门禁 / 新建任务都在这里判定。
     *
     * 顺序是**先查重、后门禁**：已经在跑的任务不可能再被「仅 Wi-Fi」拦一次，
     * 用户连点两次拿到的必须是同一个任务，而不是「第二次被拒」。
     */
    fun enqueueOrReject(request: TransferRequest): EnqueueOutcome = synchronized(enqueueLock) {
        findActiveDuplicate(request)?.let { existing ->
            Logx.i("TransferEngine", "enqueue merged into ${existing.id.take(8)} (${existing.title})")
            return@synchronized EnqueueOutcome.Accepted(existing, merged = true)
        }
        enqueueGate?.invoke(request)?.let { reason ->
            Logx.w("TransferEngine", "enqueue rejected: $reason")
            return@synchronized EnqueueOutcome.Rejected(reason)
        }
        val task = TransferTask(
            request = request
                .let { if (it.preserveModifiedTime == preserveModifiedTime) it else it.copy(preserveModifiedTime = preserveModifiedTime) }
                // 限速只补「调用方没显式指定」的情况：显式传了值就尊重（测试 / 单次覆盖）
                .let { if (it.rateLimitBytesPerSec != 0L || rateLimitBytesPerSec == 0L) it else it.copy(rateLimitBytesPerSec = rateLimitBytesPerSec) },
            planner = planner,
            locator = locator,
            resumeStore = resumeStore,
            destinationLocks = destinationLocks,
            interruptScope = interruptScope,
        )
        // ⚠️ 顺序不能反：先落库再进列表。
        // 进了列表之后 [taskEvents] 立刻会发射一次，状态观察器可能**先**跑到
        // `onTaskStateChanged` —— 那时行还不存在，UPDATE 会静默命中 0 行，
        // 随后才 INSERT 一条 status=QUEUED 的僵尸记录（任务明明跑完了，冷启动却提示「未完成」）。
        onTaskEnqueued?.invoke(task)
        _tasks.update { it + task }
        // 暂停让出槽位后，恢复要能重新入队（并发限流由 worker 自己控）
        task.onRequeue = { queue.trySend(task) }
        queue.trySend(task)
        val watcher = scope.launch { watchAutoDismiss(task) }
        watchers[task.id] = watcher
        watcher.invokeOnCompletion { watchers.remove(task.id) }
        Logx.i("TransferEngine", "enqueue ${task.title} (${task.id.take(8)})")
        EnqueueOutcome.Accepted(task)
    }

    /**
     * 相同请求的**仍在推进中**的任务（入队去重，v2.8.10 审计 🟡4）。
     *
     * 只比较 `op + sources + destDir + destinations + conflict + verify`：这些字段决定
     * 「同一批源、同样的策略搬到同一个目录」，连点两次「粘贴」/ 双击「复制到对面」产生的正是
     * 完全相同的请求。移动本来有 `fileClipboard.reserveMove` 守门，复制没有任何守卫，
     * 旧实现会把同一批源传两遍（网络翻倍、目标互相覆盖）。
     *
     * 只合并 `Queued` / `Running`（v2.8.10 复核 N2）：`isActive` 还包含 `Paused` 与 `Cancelling`，
     * 合并进 `Paused` 的任务等于「提示已合并、实际什么都不发生」（用户得手动继续），
     * 合并进 `Cancelling` 的任务则是请求被彻底吞掉（终态 Cancelled，一个文件都不传）。
     * 已结束的请求同样不拦截：用户可能就是想再传一次。
     */
    private fun findActiveDuplicate(request: TransferRequest): TransferTask? =
        _tasks.value.firstOrNull { existing ->
            val state = existing.state.value
            (state is TaskState.Queued || state is TaskState.Running) && sameRequest(existing.request, request)
        }

    private fun sameRequest(left: TransferRequest, right: TransferRequest): Boolean =
        left.op == right.op &&
            left.destDir == right.destDir &&
            left.sources == right.sources &&
            left.destinations == right.destinations &&
            // 冲突策略 / 校验档位不同的请求不是一个请求：合并会让后者静默沿用前者的策略。
            left.conflict == right.conflict &&
            left.verify == right.verify

    // ------------------------------------------------------------------ 任务持久化钩子（v2.7.0）
    //
    // 引擎本身不碰数据库（core:transfer 不依赖 core:data）。持久化由 app 层注入：
    // 入队 / 状态变化 / 被移除 三个时机回调，实现方自己决定落不落盘、落什么。
    //
    // 为什么用回调而不是让引擎持有 DAO：`core:transfer` 的测试全部是纯 JVM（无 Android），
    // 引入 SQLite 会让这批测试没法跑；回调也让「不装数据库」的用法（测试 / 未来 CLI）成立。

    /** 任务入队后回调（落一行 `task_record`）。 */
    @Volatile
    var onTaskEnqueued: ((TransferTask) -> Unit)? = null

    /** 任务状态变化后回调（含终态）。由 [watchStates] 起的一个协程驱动。 */
    @Volatile
    var onTaskStateChanged: ((TransferTask, TaskState) -> Unit)? = null

    /** 任务从列表移除（用户移除 / 自动收场 / 清空）后回调。 */
    @Volatile
    var onTaskRemoved: ((TransferTask) -> Unit)? = null

    /**
     * 用户「清空任务列表」时回调（v2.7.0）。
     *
     * 与 [onTaskRemoved] 分开：自动收场只是「UI 不再占位」，**不该删持久化记录**；
     * 清空是用户明确表示「这些历史我不要了」，才真删。
     */
    @Volatile
    var onTaskCleared: ((TransferTask) -> Unit)? = null

    /**
     * 状态观察协程：把所有任务的状态变化转给 [onTaskStateChanged]。
     *
     * 用 [taskEvents] 而不是逐任务 collect：任务集合本身会增删，逐任务订阅要自己管
     * 订阅/退订与泄漏；这里复用的是 UI 已经在用的同一条流。
     * 由调用方（app 层）在注入回调后调用一次。
     */
    fun startStateObserver() {
        if (stateObserver != null) return
        stateObserver = scope.launch {
            // ⚠️ [taskEvents] 在**进度更新时也会发射**（`Running` 是 data class，每 200ms 换一个值）。
            // 直接把每个事件转发给回调 = 传输大文件期间每秒对全部任务各写一次 SQLite，
            // 而且写的还是同一行同样的 status —— 纯浪费，还会跟传输抢 IO。
            //
            // 因此这里按「每个任务上一次上报的状态」去重：只有**状态种类或关键内容变了**才回调。
            // 进度字段（doneBytes / speed / eta / index）刻意不参与比较 —— 持久化层不存进度。
            taskEvents.collect { list ->
                val cb = onTaskStateChanged ?: return@collect
                list.forEach { task ->
                    val state = task.state.value
                    val key = persistenceKeyOf(state)
                    if (lastPersistedState.put(task.id, key) != key) cb(task, state)
                }
                // 任务被移除后把去重表也收掉，避免长时间运行后无限增长
                val alive = list.mapTo(HashSet()) { it.id }
                lastPersistedState.keys.retainAll(alive)
            }
        }
    }

    /**
     * 状态去重键见 `TaskPersistence.kt` 的 [persistenceKeyOf]（纯函数，单独成文件便于隔离单测）。
     */
    private val lastPersistedState = java.util.concurrent.ConcurrentHashMap<String, String>()

    @Volatile
    private var stateObserver: Job? = null

    fun pauseAll() { _tasks.value.forEach { it.pause() } }

    fun resumeAll() { _tasks.value.forEach { it.resume() } }

    /** 清空所有已结束的任务（含失败）——用户手动确认过才走这里。 */
    fun clearFinished() {
        val finished = _tasks.value.filter { it.state.value.isFinished }
        _tasks.update { list -> list.filter { !it.state.value.isFinished } }
        finished.forEach {
            watchers.remove(it.id)?.cancel()
            // 清空是「用户明确不要这些历史」：删持久化记录（与自动收场区分，见 onTaskCleared）
            onTaskCleared?.invoke(it)
        }
    }

    /**
     * 从列表移除任务；未结束的先取消（取消的传输会保留 .part 与断点记录，下次可续传）。
     *
     * 列表一律用 [update] 做 CAS 更新：worker、自动收场协程与 UI 线程都可能并发改列表，
     * 旧的 `_tasks.value = _tasks.value ± task` 是读-改-写，会丢更新。
     */
    fun remove(task: TransferTask) {
        task.cancel()
        _tasks.update { it - task }
        // 排队中被移除的任务可能永远走不到终态（例如所有 worker 都卡在暂停任务上）：
        // 收场协程必须一起取消，否则每个被移除的任务都会留下一个永久挂起的协程。
        watchers.remove(task.id)?.cancel()
        onTaskRemoved?.invoke(task)
    }

    /**
     * 任务结束后的自动收场：
     *  - 完成 / 已取消：保留 [finishedRetentionMs] 让用户看到结果，然后自动移除 ——
     *    这是「传输任务 ui 不消失」问题的根治点；
     *  - 失败：**不自动移除**（错误必须留痕），由用户「移除 / 清空」处理。
     * 只移除「仍是同一个终态」的任务：保留期内被手动移除 / 清空过的不会重复处理。
     */
    private suspend fun watchAutoDismiss(task: TransferTask) {
        val finished = task.state.first { it.isFinished }
        if (!finished.dismissesAutomatically) return
        delay(finishedRetentionMs)
        if (task.state.value == finished) {
            _tasks.update { it - task }
            onTaskRemoved?.invoke(task)
            Logx.i("TransferEngine", "auto-dismiss ${task.id.take(8)} (${finished.javaClass.simpleName})")
        }
    }

    companion object {
        /** 完成 / 已取消的默认保留时长：8 秒——够看完一行结果摘要，又不至于常驻。 */
        const val DEFAULT_FINISHED_RETENTION_MS = 8_000L
    }
}
