package com.u707t.panelfm.ui.browser

// ================================================================================================
// BrowserController 拆分（extension）：跨窗格 / 剪贴板 / 目录对比 / 任务与冲突桥
// 组织方式：extension 函数（同 package 免 import）；共享状态在 BrowserController.kt（见其头部说明）。
// ================================================================================================

import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.common.MtSelection
import com.u707t.panelfm.core.model.ConflictDecision
import com.u707t.panelfm.core.model.ConflictPolicy
import com.u707t.panelfm.core.model.ConnectionConfig
import com.u707t.panelfm.core.model.ConnectionType
import com.u707t.panelfm.core.model.SortBy
import com.u707t.panelfm.core.model.SortSpec
import com.u707t.panelfm.core.model.TransferOp
import com.u707t.panelfm.core.transfer.FileOperationPlanner
import com.u707t.panelfm.core.transfer.TaskState
import com.u707t.panelfm.core.transfer.TransferEngine
import com.u707t.panelfm.core.transfer.TransferRequest
import com.u707t.panelfm.core.transfer.TransferTask
import com.u707t.panelfm.core.transfer.TransferTaskSnapshot
import com.u707t.panelfm.core.transfer.describe
import com.u707t.panelfm.core.transfer.forBrowserBar
import com.u707t.panelfm.core.transfer.isActive
import com.u707t.panelfm.core.transfer.isFinished
import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.ListOptions
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.VfsUris
import com.u707t.panelfm.core.vfs.VirtualFileSystem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/**
 * 入队前的空间预检：只处理「所有源都是已知大小的文件」的情况。
 *
 * - **同卷 MOVE → 跳过**：rename 不占额外空间，预检只会误报（`docs/ROADMAP.md` §1.2 验收条目）；
 * - 任一源是目录 → 不预估（目录大小未知，宁可跳过也不误报）；
 * - 目标 VFS 不提供 `space()`（SFTP / WebDAV / S3 / 压缩包）→ 直接入队；
 * - 空间足够 → 直接入队；不够 → 进「待确认」队列（[SpaceWarning]），由 UI 二选一。
 *
 * 整段串行在一个 Mutex 里：空间检查是异步的，不串行化会让连续两次操作倒序入队。
 *
 * 🔵1（审计 🟡1）：**结论要回传给调用方**。旧签名是 fire-and-forget，调用方只能「先提示、
 * 后入队」，被拒绝时就成了「先说复制 N 项、再说仅 Wi-Fi 拒绝」。现在通过 [onOutcome]
 * 把 [EnqueueUiOutcome] 交回去，由调用方决定提示文案与是否清空选择集。
 */
internal fun BrowserController.enqueueChecked(
    request: TransferRequest,
    clipboardRevision: Long? = null,
    /** 发起侧窗格：只用于「空间不足确认」通过后清掉那一侧的选择集（可空 = 不处理选择集） */
    side: PaneSide? = null,
    onOutcome: ((EnqueueUiOutcome) -> Unit)? = null,
) {
    container.scope.launch {
        val outcome = enqueueCheckedOutcome(request, clipboardRevision, side)
        onOutcome?.invoke(outcome)
    }
}

/**
 * [enqueueChecked] 的同步内核：跑完空间预检 + 入队，返回结论（供调用方决定提示与选择集）。
 *
 * 「先提示、后入队」的根因就在这里：以前这段是孤立的 `launch { }`，调用方拿不到任何结果。
 */
private suspend fun BrowserController.enqueueCheckedOutcome(
    request: TransferRequest,
    clipboardRevision: Long?,
    side: PaneSide? = null,
): EnqueueUiOutcome {
    var accepted = false
    try {
        return spaceGate.withLock {
            val destVfs = container.locator.find(request.destDir)
            val sameVfsMove = request.op == TransferOp.MOVE && destVfs != null &&
                request.sources.isNotEmpty() && request.sources.all { container.locator.find(it) === destVfs }
            val free = if (skipsSpacePrecheck(request.op, sameVfsMove)) -1L else withContext(container.dispatchers.vfs) {
                runCatching { destVfs?.space(request.destDir) }.getOrNull()?.free ?: -1L
            }
            val need = if (free > 0L) knownFileBytes(request.sources) else -1L
            currentCoroutineContext().ensureActive()
            val outcome = when (spaceCheckOutcome(request.op, sameVfsMove, need, free)) {
                SpaceCheck.Enqueue -> {
                    // 引擎门禁的拒绝由 enqueueDetailed 自己提示（并已 releaseMove）：
                    // 调用方只拿结论，不再补「已开始」。
                    val enqueued = enqueueConfirmedTransfer(request, clipboardRevision)
                    accepted = true
                    enqueueUiOutcome(accepted = enqueued != null, merged = enqueued?.merged == true)
                }
                SpaceCheck.Warn -> {
                    // 进「待确认」队列：任务还没建，剪贴板移动语义继续由确认 / 取消两条路负责释放。
                    pushSpaceWarning(SpaceWarning(request, need, free, clipboardRevision, side))
                    accepted = true
                    EnqueueUiOutcome.SpaceWarn
                }
            }
            outcome
        }
    } finally {
        if (!accepted && clipboardRevision != null) fileClipboard.releaseMove(clipboardRevision)
    }
}

/** 预检结论（纯函数，便于单测）。 */
internal enum class SpaceCheck { Enqueue, Warn }

internal fun skipsSpacePrecheck(op: TransferOp, sameVfsMove: Boolean): Boolean =
    op == TransferOp.MOVE && sameVfsMove

internal fun spaceCheckOutcome(
    op: TransferOp,
    sameVfsMove: Boolean,
    needBytes: Long,
    freeBytes: Long,
): SpaceCheck = when {
    skipsSpacePrecheck(op, sameVfsMove) -> SpaceCheck.Enqueue
    freeBytes <= 0L -> SpaceCheck.Enqueue          // 未知 / 已满但拿不到可信可用空间：不拦
    needBytes < 0L -> SpaceCheck.Enqueue           // 含目录或大小未知：不预估
    needBytes <= freeBytes -> SpaceCheck.Enqueue
    else -> SpaceCheck.Warn
}

/** 已知文件字节和；任一源是目录或大小未知 → -1（表示「不预估」）。最多看 200 项，避免网络狂 stat。 */
private suspend fun BrowserController.knownFileBytes(sources: List<VfsUri>): Long {
    if (sources.size > 200) return -1L
    var total = 0L
    for (uri in sources) {
        val vfs = container.locator.find(uri) ?: return -1L
        val meta = runCatching {
            withContext(container.dispatchers.vfs) { vfs.stat(uri) }
        }.getOrNull() ?: return -1L
        if (meta.isDirectory || meta.size < 0L) return -1L
        total += meta.size
    }
    return total
}

/** 用户选「仍然继续」：原请求入队。 */
fun BrowserController.confirmSpaceWarning() {
    val warn = popSpaceWarning() ?: return
    try {
        // 确认之后任务才真正建立：这里补一条与普通入队路径**同信息量**的提示
        // （旧实现是在请求那一刻就提示 + 清选择，而那时确认框还没弹出来 —— 提示早于事实）。
        val enqueued = enqueueConfirmedTransfer(warn.request, warn.clipboardRevision)
        if (enqueued != null) {
            if (!enqueued.merged) {
                val opText = if (warn.request.op == TransferOp.MOVE) "移动" else "复制"
                enqueueStartedMessage(
                    EnqueueUiOutcome.Queued,
                    opText,
                    warn.request.sources.size,
                    warn.request.destDir.displayPath,
                )?.let { message -> showStatus(message) }
            }
            warn.side?.let { startSide -> clearSelection(startSide) }
        }
    } catch (e: Exception) {
        warn.clipboardRevision?.let(fileClipboard::releaseMove)
        showStatus("传输未入队：${e.message ?: "未知错误"}")
    }
}

/**
 * 入队结果（v2.8.10）：[merged] = 这次操作被并入了**正在跑 / 排队中**的相同任务，
 * 调用方不该再补一句「已开始复制 N 项」（会把引擎的「已合并到进行中的任务」提示盖掉）。
 */
internal data class EnqueueResult(val task: TransferTask, val merged: Boolean)

/**
 * 统一入队入口（v2.7.0）：所有 `engine.enqueue` 调用点都应当走这里。
 *
 * 引擎的 `enqueueGate`（「仅 Wi-Fi」）拒绝时**不抛异常**、也不创建任务；裸调 `engine.enqueue`
 * 的调用点会以为入队成功，照样弹「已开始复制」—— 用户看到提示、任务列表里却什么都没有。
 *
 * v2.8.10（审计 🟡1）：拒绝结论改为**返回值**（[TransferEngine.EnqueueOutcome]），
 * 不再读写引擎上的共享字段 `lastRejection` —— 并发入队时 A（放行）会读到 B（被拒）写下的原因，
 * 于是任务其实已入队却返回 null，调用方提前 `releaseMove` 释放了移动占位。
 *
 * 返回 `null` 表示被拒绝（原因已通过 [showStatus] 提示），调用方应直接 return；
 * 命中去重（相同请求已在跑）时返回既有任务 + `merged = true`，并提示「已合并」。
 */
internal fun BrowserController.enqueueDetailed(request: TransferRequest): EnqueueResult? =
    when (val outcome = container.engine.enqueueOrReject(request)) {
        is TransferEngine.EnqueueOutcome.Rejected -> {
            showStatus(outcome.reason)
            null
        }
        is TransferEngine.EnqueueOutcome.Accepted -> EnqueueResult(outcome.task, outcome.merged).also {
            if (outcome.merged) {
                // 连点两次「粘贴 / 复制到对面」不会产生两个任务：给出可见状态，避免用户以为没生效。
                showStatus("已合并到进行中的任务：${request.describe()}")
            }
        }
    }

/** 只关心「是否被接受」的调用点用这个：[enqueueDetailed] 的任务部分，被拒时为 null。 */
internal fun BrowserController.enqueueGuarded(request: TransferRequest): TransferTask? =
    enqueueDetailed(request)?.task

/**
 * 真正入队并把「移动语义」挂到任务终态上；返回入队结论，null = 被引擎门禁拒绝（已提示、
 * 已释放移动占位）。
 */
private fun BrowserController.enqueueConfirmedTransfer(
    request: TransferRequest,
    clipboardRevision: Long?,
): EnqueueResult? {
    // 引擎门禁可能拒绝（「仅 Wi-Fi」）：被拒时不入队、不占用剪贴板移动语义。
    val enqueued = enqueueDetailed(request) ?: run {
        clipboardRevision?.let(fileClipboard::releaseMove)
        return null
    }
    if (clipboardRevision == null) return enqueued
    val task = enqueued.task
    container.scope.launch {
        try {
            // Direct subscription also handles a task finishing before the observer starts.
            // A removed queued task may never reach a terminal state in the engine.
            val end = combine(task.state, container.engine.tasks) { state, tasks ->
                when {
                    state.isFinished -> state
                    task !in tasks -> TaskState.Cancelled
                    else -> null
                }
            }.filterNotNull().first()
            fileClipboard.consumeMoved(clipboardRevision, request.sources, end)
        } finally {
            fileClipboard.releaseMove(clipboardRevision)
        }
    }
    return enqueued
}

/** 用户选「取消」：丢弃请求（源文件与目标都不动）。 */
fun BrowserController.dismissSpaceWarning() {
    val warn = popSpaceWarning() ?: return
    warn.clipboardRevision?.let(fileClipboard::releaseMove)
    showStatus("已取消：目标空间不足（${warn.request.sources.size} 项未传输）")
}

/**
 * 统一构造传输请求：把设置里的「校验档位 / 保留文件时间 / 限速」注入。
 *
 * 过去所有调用点都直接用 `TransferRequest(...)` 的默认值 —— 引擎实现了
 * `VerifyMode.SIZE/HASH` 却永远收到 `NONE`，设置里的「保留文件时间」也没生效。
 * 以后新增调用点一律走这里，别再各写一遍。
 *
 * ⚠️ 「仅 Wi-Fi 下传输」的拦截**不在这里**：这个函数是纯构造、无副作用，
 * 而被它服务的调用点有 6 处（跨窗格 / 解压 / 目录对比 / 预览保存 / 失败重试）。
 * 真正的拦截在 [com.u707t.panelfm.core.transfer.TransferEngine.enqueue] ——
 * 那是所有入队路径的**唯一收口**，改在那一处才不会有漏网的裸 `enqueue`。
 */
internal fun BrowserController.transferRequest(
    sources: List<VfsUri>,
    destDir: VfsUri,
    op: TransferOp,
    conflict: ConflictPolicy = ConflictPolicy.ASK,
): TransferRequest {
    val s = container.settings.value
    return TransferRequest(
        sources = sources,
        destDir = destDir,
        op = op,
        conflict = conflict,
        verify = s.verifyMode,
        preserveModifiedTime = s.preserveModifiedTime,
        rateLimitBytesPerSec = s.rateLimitBytesPerSec,
    )
}

fun BrowserController.copyToOther(
    side: PaneSide = _state.value.focused,
    /** 显式目标（长按菜单按「这一项」复制时传入）；null = 当前选择集 / 当前目录 */
    overrideSources: List<VfsUri>? = null,
) = startCrossPane(side, TransferOp.COPY, overrideSources = overrideSources)

/**
 * MT「选择当前目录」模式的落地动作：把活动窗格的选中项复制到指定目录（[startCrossPane] 的
 * `overrideDest` 通道，与「复制到对面」共用同一条经过验证的链路）。
 */
fun BrowserController.copyTo(side: PaneSide, dest: VfsUri) = startCrossPane(side, TransferOp.COPY, overrideDest = dest)

/** MT「选择当前目录」模式的落地动作：移动到指定目录 */
fun BrowserController.moveTo(side: PaneSide, dest: VfsUri) = startCrossPane(side, TransferOp.MOVE, overrideDest = dest)

fun BrowserController.moveToOther(
    side: PaneSide = _state.value.focused,
    /** 显式目标（长按菜单按「这一项」移动时传入）；null = 当前选择集 / 当前目录 */
    overrideItems: List<FileMetadata>? = null,
) {
    val st = _state.value
    val srcPane = st.pane(side)
    val dstPane = st.pane(side.other)
    // 目标项：显式传入 > 当前选择集 > 当前目录（与 targetSources 的优先级一致）
    val picked = overrideItems ?: if (srcPane.hasSelection) srcPane.selectedItems else srcPane.items
    val sources = picked.map { it.uri }
    if (sources.isEmpty()) {
        showStatus("当前目录为空")
        return
    }
    val count = picked.size
    val bytes = picked.sumOf { if (it.isDirectory) 0L else it.size.coerceAtLeast(0) }
    val crossVfs = container.locator.find(srcPane.uri) !== container.locator.find(dstPane.uri)
    update {
        it.copy(
            pendingMove = PendingMove(
                sources = sources,
                destDir = dstPane.uri,
                count = count,
                bytes = bytes,
                crossVfs = crossVfs,
                fromLabel = srcPane.uri.displayPath,
                toLabel = dstPane.uri.displayPath,
            )
        )
    }
}

fun BrowserController.confirmMove() {
    val pending = _state.value.pendingMove ?: return
    update { it.copy(pendingMove = null) }
    startCrossPane(
        side = _state.value.focused,
        op = TransferOp.MOVE,
        overrideSources = pending.sources,
        overrideDest = pending.destDir,
    )
}

fun BrowserController.cancelMove() = update { it.copy(pendingMove = null) }

// ------------------------------------------------------------------ 目录对比（M9）

fun BrowserController.compareDirectories() {
    val st = _state.value
    launchBusy("对比两个目录") { report ->
        val result = FolderDiffEngine.compare(container, st.left.uri, st.right.uri, report)
        update { it.copy(diff = result) }
        showStatus("对比完成：相同 ${result.identical} / 不同 ${result.different}")
    }
}

fun BrowserController.dismissDiff() = update { it.copy(diff = null) }

/** 仅把「只在左侧」的项复制到右侧 */
fun BrowserController.copyDiffOnlyLeft() {
    val diff = _state.value.diff ?: return
    val sources = diff.onlyLeftEntries.mapNotNull { it.left?.uri }
    if (sources.isEmpty()) {
        showStatus("没有仅左侧的项")
        return
    }
    // 走 enqueueDetailed：被门禁拒绝时不要弹「已开始」（否则任务列表里什么都没有）；
    // 合并进进行中的任务时同理 —— 否则「已开始复制 N 项」会盖掉「已合并」提示。
    val enqueued = enqueueDetailed(transferRequest(sources, diff.rightDir, TransferOp.COPY)) ?: return
    if (!enqueued.merged) showStatus("已开始复制 ${sources.size} 项到右侧")
}

/** 只把左侧较新的项覆盖到右侧 */
fun BrowserController.copyDiffNewer() {
    val diff = _state.value.diff ?: return
    val sources = diff.newerOnLeft.mapNotNull { it.left?.uri }
    // 「没有较新的项」有两种原因：真的都同步了，或者时间未知被排除（FTP / 部分 WebDAV 不返回
    // 修改时间 → FolderDiff 不再把 -1 当最旧）。只说「没有较新的项」会让用户以为已经同步完成，
    // 于是再也不去手动处理那几项 —— 因此把未参与的条数直接拼进提示。
    //
    // 2026-12-22 审计 🔵：这段文案与 `FolderDiff.kt` 面板那句曾经不一致（状态条写「未参与」，
    // 面板写「需手动确认哪边更新」）。**以面板为准**，这里逐字对齐；计数本身只有 FolderDiff 一处
    // （`DiffResult.unknownTimes`），没有重复实现。将来若把面板文案抽成共享常量，两处一起换。
    val unknownNote = if (diff.unknownTimes > 0) {
        "另有 ${diff.unknownTimes} 项时间未知，未参与「只复制较新」" +
            "（FTP / 部分 WebDAV 不返回修改时间，需手动确认哪边更新）。"
    } else {
        ""
    }
    if (sources.isEmpty()) {
        showStatus(if (unknownNote.isEmpty()) "没有较新的项" else "没有较新的项。$unknownNote")
        return
    }
    val enqueued = enqueueDetailed(
        transferRequest(sources, diff.rightDir, TransferOp.COPY, ConflictPolicy.OVERWRITE),
    ) ?: return
    if (!enqueued.merged) {
        showStatus(
            "已开始同步 ${sources.size} 个较新项" + if (unknownNote.isEmpty()) "" else "。$unknownNote",
        )
    }
}

// ------------------------------------------------------------------ 剪贴板（MT 每窗格 FAB）

/**
 * 把选中项「复制到剪贴板」：记录源 URI 列表（应用内剪贴板，跨窗格 / 跨会话可用）。
 * MT 的剪贴板图标 FAB 是「粘贴」，对应的复制入口在动作菜单。
 *
 * F15：没有选择时**不再静默把整个目录放进剪贴板**（旧实现经 `targetSources()` 回退），
 * 与菜单文案保持一致 —— 提示用户先选中。
 */
fun BrowserController.copySelectionToClipboard(side: PaneSide, overrideSources: List<VfsUri>? = null) {
    val pane = _state.value.pane(side)
    val sources = overrideSources ?: if (pane.hasSelection) pane.selectedItems.map { it.uri } else emptyList()
    if (sources.isEmpty()) {
        showStatus("请先选中要复制到剪贴板的项（无选择时不取整个目录）")
        return
    }
    setClipboard(sources)
    showStatus("已复制 ${sources.size} 项到剪贴板（可到其他目录粘贴）")
}

/**
 * 从剪贴板粘贴到当前窗格目录（MT 的剪贴板 FAB）。
 * 移动语义：成功完成后才移除对应来源，失败、跳过或取消保留以便重试。
 *
 * 复制没有 `reserveMove` 那样的占位守卫（移动有），所以连点两次会各入队一次；
 * 去重下沉到 [TransferEngine.enqueueOrReject]：相同 `(op, sources, destDir)` 的**排队中 / 进行中**
 * 任务直接合并，[enqueueDetailed] 会提示「已合并到进行中的任务」——用户能看到可见状态，
 * 而不是对着一个什么都不发生的按钮乱点（v2.8.10，审计 🟡4）。
 */
fun BrowserController.pasteFromClipboard(side: PaneSide, move: Boolean = false) {
    val st = _state.value
    val snapshot = fileClipboard.snapshot()
    val sources = snapshot.sources
    if (sources.isEmpty()) {
        showStatus("剪贴板为空")
        return
    }
    val dest = st.pane(side).uri
    // 剪贴板里的源可能来自已断开的会话；逐个校验可达性
    val reachable = sources.filter { container.locator.find(it) != null }
    if (reachable.isEmpty()) {
        showStatus("剪贴板中的位置已不可用（会话可能已断开）")
        return
    }
    if (move && !fileClipboard.reserveMove(snapshot.revision)) {
        showStatus("剪贴板刚更新或已有移动任务，请稍后重试")
        return
    }
    val op = if (move) TransferOp.MOVE else TransferOp.COPY
    val opText = if (move) "移动" else "复制"
    // 先入队 → 再提示 → 再清选择（审计 🟡1）：被拒绝时 enqueueDetailed 已给出原因，
    // 空间不足时确认框本身就是提示 —— 两种情况下都不该先说「复制 N 项」、也不该清掉选择集。
    enqueueChecked(
        transferRequest(reachable, dest, op),
        clipboardRevision = snapshot.revision.takeIf { move },
        side = side,
    ) { outcome ->
        finishEnqueueUi(side, outcome, opText, reachable.size, dest.displayPath, highlight = true)
    }
}

fun BrowserController.copyWithinPane(side: PaneSide, destDir: VfsUri, overrideSources: List<VfsUri>? = null) =
    enqueueWithinPane(side, TransferOp.COPY, destDir, overrideSources)

fun BrowserController.moveWithinPane(side: PaneSide, destDir: VfsUri, overrideSources: List<VfsUri>? = null) =
    enqueueWithinPane(side, TransferOp.MOVE, destDir, overrideSources)

/**
 * 单窗口复制 / 移动。
 *
 * [overrideSources] = 长按菜单「长按复制/移动 ->」传入的显式目标（F8 修复：旧入口不带目标，
 * `targetSources()` 在没有选择时回退成**整个目录**，会把整个目录搬走）。
 */
private fun BrowserController.enqueueWithinPane(side: PaneSide, op: TransferOp, destDir: VfsUri, overrideSources: List<VfsUri>? = null) {
    val sources = explicitTargets(overrideSources) { targetSources(side) }
    if (sources.isEmpty()) {
        showStatus("当前目录没有可操作的项")
        return
    }
    val opText = if (op == TransferOp.COPY) "复制" else "移动"
    enqueueChecked(transferRequest(sources, destDir, op), side = side) { outcome ->
        finishEnqueueUi(side, outcome, opText, sources.size, destDir.displayPath, highlight = false)
    }
}

private fun BrowserController.startCrossPane(
    side: PaneSide,
    op: TransferOp,
    overrideSources: List<VfsUri>? = null,
    overrideDest: VfsUri? = null,
) {
    val st = _state.value
    val srcPane = st.pane(side)
    val dstPane = st.pane(side.other)
    val sources = overrideSources ?: targetSources(side)
    if (sources.isEmpty()) {
        showStatus("当前目录没有可操作的项")
        return
    }
    val destDir = overrideDest ?: dstPane.uri
    val opText = if (op == TransferOp.COPY) "复制" else "移动"
    // MT：另一窗口未打开有效路径时，提示无法操作
    if (overrideDest == null && destDir.scheme != "local" && destDir.scheme != "archive" &&
        container.locator.find(destDir) == null
    ) {
        showStatus("另一窗口未打开有效路径（${destDir.authority} 未连接），无法$opText")
        return
    }

    // ① 入队 → ② 按结论提示 + 两侧高亮 + 清选择（审计 🟡1）。
    //    旧实现是「先提示 / 先高亮 / 先清选择，最后入队」：引擎门禁拒绝时提示自相矛盾、
    //    选择集已经丢了，任务列表里却什么都没有。
    enqueueChecked(transferRequest(sources, destDir, op), side = side) { outcome ->
        finishEnqueueUi(side, outcome, opText, sources.size, destDir.displayPath, highlight = true)
    }
}

/**
 * 入队后的收尾（审计 🟡1）：**只按入队结论**决定提示、高亮与选择集。
 *
 * - [EnqueueUiOutcome.Queued]：提示 `"复制 N 项 → 目标"`（与旧文案同信息量）+ 闪高亮 + 清选择；
 * - [EnqueueUiOutcome.Merged]：入队层已提示「已合并」，这里不再补文案，但任务确实存在 → 清选择；
 * - [EnqueueUiOutcome.Rejected] / [EnqueueUiOutcome.SpaceWarn]：不动提示、不动高亮、
 *   **保留选择集**（用户可能要换个目标重试，重新选一遍很烦）。
 */
internal fun BrowserController.finishEnqueueUi(
    side: PaneSide,
    outcome: EnqueueUiOutcome,
    opText: String,
    count: Int,
    destPath: String,
    /** 是否闪一下两侧路径高亮（跨窗格 / 粘贴为 true，单窗格操作没有「两侧」） */
    highlight: Boolean = false,
) {
    enqueueStartedMessage(outcome, opText, count, destPath)?.let { message -> showStatus(message) }
    if (!clearsSelectionAfterEnqueue(outcome)) return
    if (highlight) {
        update { it.copy(highlight = true) }
        container.scope.launch {
            kotlinx.coroutines.delay(1600)
            update { it.copy(highlight = false) }
        }
    }
    clearSelection(side)
}

// ------------------------------------------------------------------ 任务 / 冲突

internal fun BrowserController.observeTasks() {
    container.scope.launch {
        // 关键：必须观察 taskEvents（任务状态变化也会发射），否则进度 / 冲突 / 完成都到不了 UI。
        // 旧实现用 engine.tasks（StateFlow<List>）——列表不增删时永远不发射，
        // 导致冲突弹窗永不出现（ASK 任务卡死）、进度不更新、任务完成后不刷新。
        var previousActive = emptySet<String>()
        var knownIds = emptySet<String>()
        container.engine.taskEvents.collect { tasks ->
            val activeIds = tasks.filter { it.state.value.isActive }.map { it.id }.toSet()
            val waitingConflict = tasks.firstOrNull { it.state.value is TaskState.WaitingConflict }
            val conflict = (waitingConflict?.state?.value as? TaskState.WaitingConflict)?.info
            // 任务条只收「进行中 + 失败」：完成 / 已取消立即从任务条消失（引擎会在保留期后
            // 连列表一起收走）。旧实现把完成的任务也塞进来、还只取最早 8 条再显示前 2 条 ——
            // 任务条常驻不消失、真正在跑的任务反而被挤到「还有 N 个任务…」后面。
            val snapshots = tasks.map { it.toSnapshot() }.forBrowserBar()
            update { it.copy(tasks = snapshots, conflict = conflict) }

            // 一批任务全部结束（或第一次就被看到已结束，如极快的完成在两次发射之间）→
            // 刷新两个窗格：外部改动（复制进来的文件等）可能改变两侧列表。
            val finishedNow = previousActive.isNotEmpty() && activeIds.isEmpty()
            val sawNewFinished = tasks.any { it.id !in knownIds && it.state.value.isFinished }
            previousActive = activeIds
            knownIds = tasks.map { it.id }.toSet()
            if (finishedNow || sawNewFinished) {
                load(PaneSide.LEFT)
                load(PaneSide.RIGHT)
            }
        }
    }
}

fun BrowserController.resolveConflict(token: Long, policy: ConflictPolicy, applyAll: Boolean) {
    container.scope.launch {
        conflictDecisionLock.withLock {
            if (_state.value.conflict?.token != token || answeredConflictToken == token) return@withLock
            val task = conflictWithToken(container.engine.tasks.value, token) { it.state.value } ?: return@withLock
            answeredConflictToken = token
            // Do not clear a newer dialog here; the engine's state emission advances the queue.
            task.resolveConflict(ConflictDecision(policy, applyAll))
        }
    }
}

fun BrowserController.pauseTask(id: String) {
    container.engine.findTask(id)?.pause()
}

fun BrowserController.resumeTask(id: String) {
    container.engine.findTask(id)?.resume()
}

fun BrowserController.cancelTask(id: String) {
    container.engine.findTask(id)?.cancel()
}

/** 从列表移除任务（未结束的先取消）：任务页 / 任务条的「移除」。 */
fun BrowserController.removeTask(id: String) {
    container.engine.findTask(id)?.let { container.engine.remove(it) }
}

fun BrowserController.clearFinishedTasks() = container.engine.clearFinished()


