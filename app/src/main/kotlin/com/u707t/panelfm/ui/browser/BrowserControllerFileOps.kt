package com.u707t.panelfm.ui.browser

// ================================================================================================
// BrowserController 拆分（extension）：文件操作（删除/重命名/交换/新建/权限/校验值）
// 组织方式：extension 函数（同 package 免 import）；共享状态在 BrowserController.kt（见其头部说明）。
// ================================================================================================

import com.u707t.panelfm.AppContainer
import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.common.toHex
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
import com.u707t.panelfm.core.transfer.TransferRequest
import com.u707t.panelfm.core.transfer.TransferTask
import com.u707t.panelfm.core.transfer.TransferTaskSnapshot
import com.u707t.panelfm.core.transfer.forBrowserBar
import com.u707t.panelfm.core.transfer.isActive
import com.u707t.panelfm.core.transfer.isFinished
import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.ListOptions
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.VfsUris
import com.u707t.panelfm.core.vfs.VirtualFileSystem
import com.u707t.panelfm.core.vfs.sameFileIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

// ------------------------------------------------------------------ 单窗格内操作

internal fun BrowserController.targetSources(side: PaneSide): List<VfsUri> {
    val pane = pane(side)
    return if (pane.hasSelection) pane.selectedItems.map { it.uri } else pane.items.map { it.uri }
}

/** 统计本地目录内的条目数（用于「极速删除」提示，最多数到 cap 就返回） */
suspend fun BrowserController.countLocalEntries(uri: VfsUri, cap: Int = 1200): Int {
    if (uri.scheme != "local") return 0
    var count = 0
    suspend fun walk(dir: java.io.File) {
        if (count >= cap) return
        val children = dir.listFiles() ?: return
        for (child in children) {
            count++
            if (count >= cap) return
            if (child.isDirectory) walk(child)
        }
    }
    return withContext(container.dispatchers.io) {
        walk(java.io.File(container.localVfs.absolutePath(uri)))
        count
    }
}

/** 交换两个选中项的文件名（MT 的「交换文件名」，本地与网络都支持） */
fun BrowserController.swapSelectedNames(side: PaneSide) {
    val picked = pane(side).selectedItems
    if (picked.size != 2) {
        showStatus("请正好选中 2 个文件再交换文件名")
        return
    }
    val a = picked[0]
    val b = picked[1]
    if (!a.uri.sameMount(b.uri)) {
        showStatus("两个文件不在同一位置，无法交换文件名")
        return
    }
    container.scope.launch {
        try {
            val vfs = container.locator.find(a.uri) ?: throw VfsException.Unsupported("会话不可用")
            val tmpName = ".panelfm.swap.${System.currentTimeMillis()}"
            val tmp = a.uri.parent?.child(tmpName) ?: throw VfsException.ProtocolError("无法交换")
            val targetA = a.uri.parent?.child(b.name) ?: throw VfsException.ProtocolError("无法交换")
            val targetB = b.uri.parent?.child(a.name) ?: throw VfsException.ProtocolError("无法交换")
            withContext(container.dispatchers.vfs) {
                // 三步交换；中途失败则尽力回滚，避免「a 变成临时名、b 丢失」的坏状态
                vfs.rename(a.uri, tmp)
                try {
                    // b 改到 a 的名字（targetB），a 的临时名再改到 b 的名字（targetA）——顺序写反会变成空操作
                    vfs.rename(b.uri, targetB)
                    try {
                        vfs.rename(tmp, targetA)
                    } catch (e: Exception) {
                        // 回滚顺序：b 此刻占着 a 的原名（a.txt），必须**先把它改回 b.txt**
                        // 腾出位置，再把 a 从临时名改回来。
                        //
                        // 旧实现写的是 `rename(targetA, b.uri)` —— targetA 正是刚才失败的目标，
                        // 根本不存在；接着 `rename(tmp, a.uri)` 也必然失败（a.txt 被 b 占着，
                        // LocalVfs / WebDAV 都拒绝覆盖已存在目标）。结果 a 永远留在
                        // `.panelfm.swap.*` 下，用户看到的是「文件消失了」。
                        runCatching { vfs.rename(targetB, b.uri) } // 回滚 b：a.txt → b.txt
                        runCatching { vfs.rename(tmp, a.uri) }     // 回滚 a：.swap → a.txt
                        throw e
                    }
                } catch (e: Exception) {
                    runCatching { vfs.rename(tmp, a.uri) }         // 回滚 a
                    throw e
                }
            }
            showStatus("已交换「${a.name}」与「${b.name}」")
            clearSelection(side)
            refresh(side)
        } catch (e: Exception) {
            showStatus((e as? VfsException)?.userMessage ?: "交换失败：${e.message}（若出现 .panelfm.swap.* 文件，改回原名即可）")
        }
    }
}

fun BrowserController.deleteSelected(
    side: PaneSide,
    fastDelete: Boolean = false,
    moveToTrash: Boolean = true,
    /** 显式目标（长按菜单按「这一项」删除时传入）；null = 当前选择集 / 当前目录 */
    overrideSources: List<VfsUri>? = null,
) {
    val pane = pane(side)
    val sources = overrideSources ?: targetSources(side)
    if (sources.isEmpty()) {
        showStatus("没有可删除的项")
        return
    }
    // 🔵6（audit-browser#2）：删到回收站是**长任务**（大文件要整份搬运），旧实现是裸协程：
    // 没有进度、不能取消、也不与压缩 / 校验等长操作互斥。这里包进 launchBusy —— 底部出现
    // 不可消失的进度条 +「取消」，并且和其它长操作共用一个闸门。
    // 取消点在 [BusyReporter.note]（每次都会 ensureActive）：回收站搬运与远端删除各自开始前一次。
    launchBusy(if (fastDelete) "极速删除 ${sources.size} 项" else "删除 ${sources.size} 项") { report ->
        try {
            // 本地文件优先进回收站（可还原）；网络位置或「极速删除」直接删除
            val localOnly = if (fastDelete || !moveToTrash) emptyList() else sources.filter { it.scheme == "local" }
            val remoteOnly = if (fastDelete || !moveToTrash) sources else sources.filter { it.scheme != "local" }
            var trashed = 0
            var trashCleanupFailed = 0
            // 审计 🟡：跨卷搬入回收站前会做空间预检，被跳过的项数与首个原因要报出来，
            // 否则用户只看到「已移入回收站 0 项（可还原）」—— 既不知原因也不知是哪一项。
            var trashNoSpace = 0
            var trashReason: String? = null
            // v2.8.10（审计 🔴1）：删到回收站自身 / 其祖先 / 其内部时 TrashService 会拒绝搬运，
            // 否则「把回收站目录移进自己」会变成自包含递归复制。这里必须把被拒绝的项数报出来，
            // 否则用户只看到「已删除 0 项」。
            var trashRejected = 0
            if (localOnly.isNotEmpty()) {
                report.note("移入回收站 ${localOnly.size} 项…")
                // 逐条目进度（审计 🟡，audit-browser#2）：回收站搬运几万条目时以前进度条一格不动。
                // 回调里用 report.report（自带 ~10Hz 节流 + ensureActive），于是
                //  ① UI 能看到「已处理 done/total」；total=-1（枚举失败）时退化成转圈 + 已处理 N 项；
                //  ② 用户点「取消」后，下一个条目就会抛 CancellationException（取消点）。
                val result = container.trash.moveToTrashDetailed(localOnly) { done, total, name ->
                    report.report(done.toLong(), total.toLong(), "移入回收站：${name.ifBlank { "…" }}")
                }
                trashed = result.recoverable
                trashCleanupFailed = result.sourceCleanupFailed
                trashRejected = result.rejected
                trashNoSpace = result.skippedNoSpace
                trashReason = result.firstFailureReason
            }
            // 远端删除：逐项容错（v2.7.6，审计 🟡5）。旧实现任意一项失败就抛出，
            // 后面的分组 / 后面的项都不再处理，且只报一句「删除失败」。
            var remoteDeleted = 0
            var remoteFailed = 0
            var firstRemoteError: String? = null
            if (remoteOnly.isNotEmpty()) {
                report.note("删除远端 ${remoteOnly.size} 项…")
                var remoteDone = 0
                // 按 VFS 会话分组删除（选中项可能来自不同会话，旧实现只用第一个的会话 → 其余报错）
                val bySession = remoteOnly.groupBy { uri ->
                    container.locator.find(uri)?.let { System.identityHashCode(it) } ?: -1
                }
                for ((_, group) in bySession) {
                    val vfs = container.locator.find(group.first())
                        ?: throw VfsException.Unsupported("会话不可用：${group.first().authority}")
                    try {
                        // 逐组进度（协议层一次 delete 是最小可取消单元，group 内无法再细分）
                        report.report(remoteDone.toLong(), remoteOnly.size.toLong(), "删除远端：${group.first().name}")
                        withContext(container.dispatchers.vfs) { vfs.delete(group) }
                        remoteDeleted += group.size
                        remoteDone += group.size
                    } catch (e: VfsException.PartialFailure) {
                        remoteDeleted += e.succeeded
                        remoteDone += e.succeeded
                        remoteFailed += e.failed
                        if (firstRemoteError == null) firstRemoteError = e.userMessage
                    } catch (e: Exception) {
                        remoteFailed += group.size
                        if (firstRemoteError == null) {
                            firstRemoteError = (e as? VfsException)?.userMessage ?: e.message ?: "未知错误"
                        }
                    }
                }
            }
            if (remoteFailed > 0) {
                // 部分成功：刷新列表（已删掉的不该继续显示），并给出计数与首个原因
                clearSelection(side)
                refresh(side)
                showStatus("已删除 ${trashed + remoteDeleted} 项，$remoteFailed 项失败：${firstRemoteError.orEmpty()}")
                return@launchBusy
            }
            // 文案抽成纯函数（BrowserPureLogic.trashDeleteSummary）：每种失败原因都有独立分支与用例
            showStatus(
                trashDeleteSummary(
                    trashed = trashed,
                    trashRejected = trashRejected,
                    trashCleanupFailed = trashCleanupFailed,
                    trashNoSpace = trashNoSpace,
                    noSpaceReason = trashReason,
                    fastDelete = fastDelete,
                    remoteOnlyCount = remoteOnly.size,
                    sourceCount = sources.size,
                ),
            )
            clearSelection(side)
            refresh(side)
        } catch (e: CancellationException) {
            // 用户取消不是失败（与 launchBusy 同口径）：已经处理掉的部分要如实反映到列表上
            refresh(side)
            throw e
        } catch (e: Exception) {
            // 部分项可能已删除：失败后也要刷新，避免列表里留着已经不存在的项
            refresh(side)
            showStatus((e as? VfsException)?.userMessage ?: "删除失败：${e.message}")
        }
    }
}

fun BrowserController.rename(uri: VfsUri, newName: String, side: PaneSide) {
    if (!isValidChildName(newName)) {
        showStatus("名称不能包含 / 或 .. 等字符")
        return
    }
    container.scope.launch {
        try {
            val vfs = container.locator.find(uri) ?: throw VfsException.Unsupported("会话不可用")
            val target = uri.parent?.child(newName) ?: throw VfsException.ProtocolError("无法重命名根目录")
            if (sameFileIdentity(uri, target)) {
                showStatus(if (uri.name == newName) "名称未更改" else "源与目标指向同一文件，无法安全重命名")
                return@launch
            }
            // MT：目标已存在且都不是文件夹时，弹「交换 / 删除 / 备份」选择
            val exists = runCatching { withContext(container.dispatchers.vfs) { vfs.stat(target) } }.getOrNull()
            if (exists != null && !exists.isDirectory) {
                update { it.copy(renameConflict = RenameConflict(uri, target, uri.name)) }
                return@launch
            }
            if (exists != null) {
                // 目标是同名文件夹：rename 语义不允许覆盖，给出明确提示
                // （旧实现直接尝试 rename → 报「服务器拒绝重命名（可能需要服务端复制）」，误导排查方向）
                showStatus("目标已存在同名文件夹：$newName")
                return@launch
            }
            val ok = withContext(container.dispatchers.vfs) { vfs.rename(uri, target) }
            if (!ok) throw VfsException.ProtocolError("服务器拒绝重命名（可能需要服务端复制）")
            showStatus("已重命名为 $newName")
            refresh(side)
        } catch (e: Exception) {
            showStatus((e as? VfsException)?.userMessage ?: "重命名失败：${e.message}")
        }
    }
}

/** 处理重命名冲突（MT 的三种处理） */
fun BrowserController.resolveRenameConflict(action: String) {
    val conflict = _state.value.renameConflict ?: return
    update { it.copy(renameConflict = null) }
    container.scope.launch {
        try {
            val vfs = container.locator.find(conflict.from) ?: throw VfsException.Unsupported("会话不可用")
            if (sameFileIdentity(conflict.from, conflict.target)) {
                showStatus("源与目标指向同一文件，已取消冲突操作")
                return@launch
            }
            val side = _state.value.focused
            when (action) {
                "swap" -> {
                    // 交换文件名：目标先改到临时名，源改到目标名，临时名再改成源名（失败则尽力回滚）
                    val tmp = conflict.target.parent?.child(".panelfm.swap.${System.currentTimeMillis()}")
                    if (tmp == null) throw VfsException.ProtocolError("无法交换")
                    withContext(container.dispatchers.vfs) {
                        vfs.rename(conflict.target, tmp)
                        try {
                            vfs.rename(conflict.from, conflict.target)
                            try {
                                vfs.rename(tmp, conflict.from)
                            } catch (e: Exception) {
                                runCatching { vfs.rename(conflict.target, conflict.from) }
                                runCatching { vfs.rename(tmp, conflict.target) }
                                throw e
                            }
                        } catch (e: Exception) {
                            runCatching { vfs.rename(tmp, conflict.target) }
                            throw e
                        }
                    }
                    showStatus("已交换文件名")
                }
                "delete" -> {
                    // 「删除目标」是本函数唯一**主动销毁一份现存文件**的分支（审计 15-🟡2）。
                    // 旧实现先 `delete(target)` 再 `rename(from→target)`：第二步失败（远端掉线、
                    // WebDAV/SMB 拒绝覆盖、rename 需服务端复制）时目标已被永久删除 —— 没进回收站、
                    // 没有副本、源还停在原名，用户只看到「重命名失败」。
                    //
                    // 改成与 "swap" 同口径的三步法：目标先改成临时名，源成功落到目标名之后
                    // 才真正删除临时名。逐步失败都不会「两份都没了」：
                    //  ① rename target→tmp 失败：一个文件都没动（target 原名、from 原名）；
                    //  ② rename from→target 失败：把 tmp 改回原名；连改回都失败时如实告知临时名；
                    //  ③ 删除 tmp 失败：改名已生效，只是多留一份副本（隐藏文件，可手动删）。
                    //
                    // ⚠️ `rename` 的 Boolean **必须当失败处理**：WebDavVfs（409 → false）、
                    // SmbVfs（跨 share → false）、S3Vfs（跨 bucket / 无 key → false）都是
                    // 「返回 false 而不抛异常」。旧写法忽略它 → 目标没改名却继续下一步，
                    // 最后还会谎报「已删除同名文件并完成重命名」。
                    val tmp = uniqueTempTarget(vfs, conflict.target, ".panelfm.delete")
                        ?: throw VfsException.ProtocolError("无法重命名：目标目录不可用，或临时名已被占用")
                    withContext(container.dispatchers.vfs) {
                        // ① 目标 → 临时名（false = 服务器不支持/拒绝，此时一个文件都没动）
                        if (!vfs.rename(conflict.target, tmp)) {
                            throw VfsException.ProtocolError(
                                "无法重命名：服务器不允许把「${conflict.target.name}」先改为临时名（未改动任何文件）"
                            )
                        }
                        try {
                            // ② 源 → 目标名
                            if (!vfs.rename(conflict.from, conflict.target)) {
                                throw VfsException.ProtocolError("服务器拒绝重命名（可能需要服务端复制，或跨目录 / 跨共享）")
                            }
                        } catch (e: Exception) {
                            // 回滚也要看返回值：false = 没改回去，不能当成功
                            val restored = runCatching { vfs.rename(tmp, conflict.target) }.getOrDefault(false)
                            if (!restored) {
                                Logx.w("Browser", "rename delete-branch rollback failed: ${conflict.target.path} -> ${tmp.path}", e)
                                throw VfsException.ProtocolError(
                                    "重命名失败（${(e as? VfsException)?.userMessage ?: e.message}）；" +
                                        "原同名文件仍在，已保留为隐藏文件「${tmp.name}」，请手动改回原名"
                                )
                            }
                            throw e
                        }
                    }
                    // ③ 改名已经生效，这一步只是清理旧目标；失败也不能谎报成功或把源改回去。
                    // 取消要原样上抛（与事务语义无关），其余异常降级成「副本残留」的提示。
                    val removed = try {
                        withContext(container.dispatchers.vfs) { vfs.delete(listOf(tmp)) }
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Logx.w("Browser", "delete of superseded target failed: ${tmp.path}", e)
                        false
                    }
                    showStatus(
                        // 残留的是 `.` 开头的隐藏文件：默认「不显示隐藏文件」时列表里看不到，
                        // 所以提示必须写清要打开该设置（否则「可手动删除」是一句空指引）
                        if (removed) "已删除同名文件并完成重命名"
                        else "已重命名为「${conflict.target.name}」；原同名文件未删除，保留为隐藏文件「${tmp.name}」（打开「显示隐藏文件」后可见，可手动删除）"
                    )
                }
                "backup" -> {
                    withContext(container.dispatchers.vfs) {
                        vfs.rename(conflict.target, conflict.target.parent?.child(conflict.target.name + ".bak") ?: conflict.target)
                        vfs.rename(conflict.from, conflict.target)
                    }
                    showStatus("原文件已备份为 .bak")
                }
            }
            refresh(side)
        } catch (e: Exception) {
            showStatus((e as? VfsException)?.userMessage ?: "重命名失败：${e.message}")
        }
    }
}

fun BrowserController.dismissRenameConflict() = update { it.copy(renameConflict = null) }

/** 临时名最多尝试几个后缀（`<prefix>.<millis>`、`<prefix>.<millis>-1`、`-2`）。 */
private const val TEMP_NAME_ATTEMPTS = 3

/**
 * 在 [siblingOf] 所在目录里挑一个**当前不存在**的临时名（「删除目标」与「交换」这类多步改名用）。
 *
 * 为什么不用固定 `<prefix>.<millis>`：上次失败留下的同名残留、或同一毫秒内重复触发，
 * 会让第一步 `rename(target → tmp)` 直接失败（WebDAV 用 `Overwrite: F`、SMB 也不覆盖），
 * 于是一个本可成功的「删除目标 + 改名」被一个残留名挡住。这里先探测、被占用就换后缀。
 *
 * @return null = 没有父目录（目标是根）或三个候选名都被占用 —— 调用方按「无法重命名」处理。
 */
private suspend fun BrowserController.uniqueTempTarget(
    vfs: VirtualFileSystem,
    siblingOf: VfsUri,
    prefix: String,
): VfsUri? {
    val parent = siblingOf.parent ?: return null
    val base = "$prefix.${System.currentTimeMillis()}"
    for (attempt in 0 until TEMP_NAME_ATTEMPTS) {
        val candidate = parent.child(if (attempt == 0) base else "$base-$attempt")
        // stat 成功 = 名字被占用，换下一个；NotFound（以及连 stat 都失败）按「可用」继续，
        // 真正的错误交给后面的 rename / delete 报出来。
        val taken = runCatching { withContext(container.dispatchers.vfs) { vfs.stat(candidate) } }.isSuccess
        if (!taken) return candidate
    }
    return null
}

/**
 * 批量重命名（执行段）：**两步法** + 长操作（进度 / 取消 / 异常兜底）。
 *
 * 为什么不复用单条 [rename]：
 *  - 单条遇到同名目标要弹「交换 / 删除 / 备份」；批量没有交互空间，只能整批预检；
 *  - 「A→B、B→C」这种**轮转**是批量命名最常见的用法（序号重排、给两首歌换顺序）。
 *    旧实现逐个直接改、且要求「目标不存在」—— 只要目标撞上本批里的另一个源就整批拒绝，
 *    用户看到的就是「无法批量重命名」。这里先把本批所有源挪到唯一临时名、再落到目标名；
 *  - 多步写操作必须跑在长操作里：任何异常都变成一句状态提示，而不是把整个 App 带走
 *    （旧实现跑在界面协程 `rememberCoroutineScope().launch` 里，抛出来就是闪退）。
 */
internal fun BrowserController.renameBatch(side: PaneSide, plan: BatchRename.Plan) {
    if (plan.entries.isEmpty()) {
        showStatus(
            when {
                plan.invalid.isNotEmpty() ->
                    "批量重命名：${plan.invalid.size} 项名字不合法（${plan.invalid.first().reason}）"
                else -> "批量重命名：没有需要改名的项"
            }
        )
        return
    }
    // 执行入口也检查非法名与重名 —— 不能只依赖对话框的按钮状态（v2.6.0 之前的教训：
    // 按钮禁用了但别的入口仍能走到这里；两项改成同一个名字时后一项会覆盖前一项的文件）。
    if (plan.invalid.isNotEmpty()) {
        showStatus("未执行：${plan.invalid.size} 项名字不合法（${plan.invalid.first().source.name}：${plan.invalid.first().reason}）")
        return
    }
    val duplicates = BatchRename.duplicateTargets(plan.entries)
    if (duplicates.isNotEmpty()) {
        showStatus(
            buildString {
                append("未执行：${duplicates.size} 个重复目标（")
                append(duplicates.take(3).joinToString("、") { it.name })
                if (duplicates.size > 3) append(" 等")
                append("）")
            }
        )
        return
    }
    // 压缩包内：整包一次重写（ArchiveVfs 每次 rename 都要重写整个包，逐个改名等于重写 N 次）
    if (pane(side).uri.scheme == "archive") {
        renameBatchInsideArchive(side, plan.entries)
        return
    }
    val total = plan.entries.size
    launchBusy("批量重命名 $total 项") { report ->
        // 1) 找会话 + 目标占用预检（本批自己的源不算占用：两步法会先把它们挪到临时名）
        val vfsOf = LinkedHashMap<BatchRename.Entry, VirtualFileSystem>(total * 2)
        plan.entries.forEach { entry ->
            vfsOf[entry] = container.locator.find(entry.source.uri)
                ?: throw VfsException.Unsupported("会话不可用：${entry.source.uri.authority}")
        }
        val conflicts = withContext(container.dispatchers.vfs) {
            BatchRename.occupiedTargets(plan.entries) { entry ->
                runCatching { vfsOf.getValue(entry).stat(entry.target) }.getOrNull() != null
            }
        }
        val located = plan.entries.map { vfsOf.getValue(it) to it }
        if (conflicts.isNotEmpty()) {
            showStatus(
                buildString {
                    append("未执行：${conflicts.size} 个目标已存在（")
                    append(conflicts.take(3).joinToString("、"))
                    if (conflicts.size > 3) append(" 等")
                    append("）")
                }
            )
            return@launchBusy
        }
        val stamp = System.currentTimeMillis()
        val nonce = java.util.UUID.randomUUID().toString()
        val temps = located.mapIndexed { index, (_, entry) ->
            entry.source.uri.parent?.child("${BatchRename.tempName(index, stamp)}-$nonce")
                ?: throw VfsException.ProtocolError("无法确定「${entry.source.name}」所在目录")
        }
        // 临时名 → (会话, 临时 URI, 原名)：中途失败 / 取消时按它回滚
        val parked = LinkedHashMap<String, ParkedTemp>(total * 2)
        try {
            // 2) 源 → 临时名
            located.forEachIndexed { index, (vfs, entry) ->
                report.report(index.toLong(), total.toLong() * 2, "准备中 ${index + 1}/$total（${entry.source.name}）")
                val temp = temps[index]
                withContext(NonCancellable + container.dispatchers.vfs) {
                    try {
                        vfs.stat(temp)
                        throw VfsException.Conflict(temp)
                    } catch (_: VfsException.NotFound) { }
                    if (!vfs.rename(entry.source.uri, temp)) {
                        throw VfsException.ProtocolError("「${entry.source.name}」无法改名（可能已被移动 / 无权限）")
                    }
                    parked[temp.toString()] = ParkedTemp(vfs, temp, entry.source.uri)
                }
            }
            // 3) 临时名 → 目标名
            var ok = 0
            val failed = ArrayList<String>(0)
            val retained = ArrayList<VfsUri>()
            located.forEachIndexed { index, (vfs, entry) ->
                val temp = temps[index]
                val done = withContext(container.dispatchers.vfs) {
                    try {
                        try {
                            vfs.stat(entry.target)
                            throw VfsException.Conflict(entry.target)
                        } catch (_: VfsException.NotFound) { }
                        vfs.rename(temp, entry.target)
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { false }
                }
                if (done) {
                    ok++
                } else {
                    // 落不下目标名就把这一项还原成原名，别在列表里留下 `.panelfm-rename-*` 幽灵
                    val restored = withContext(NonCancellable + container.dispatchers.vfs) {
                        restoreParkedName(vfs, temp, entry.source.uri)
                    }
                    if (!restored) retained += temp
                    failed += entry.newName
                }
                parked.remove(temp.toString())
                report.report((total + index + 1).toLong(), total.toLong() * 2, "改名中 ${index + 1}/$total")
            }
            // 「未改变」和「跳过（名字不合法）」是两件事（审计 🟡）：
            // 前者是用户自己没改名字，后者是名字非法被跳过 —— 混成一句「另有 N 项未改变」会让人以为
            // 这些项本来就不需要改，于是不去修名字（BatchRename.Plan 已把它们分开计数）。
            val unchangedNote = if (plan.unchanged > 0) "；另有 ${plan.unchanged} 项未改变" else ""
            val invalidNote = if (plan.skippedInvalid > 0) "；跳过（名字不合法）${plan.skippedInvalid} 项" else ""
            showStatus(
                buildString {
                    append("批量重命名完成：$ok / $total")
                    if (failed.isNotEmpty()) {
                        append("；失败：")
                        append(failed.take(3).joinToString("、"))
                        if (failed.size > 3) append(" 等")
                    }
                    append(unchangedNote)
                    append(invalidNote)
                    if (retained.isNotEmpty()) append("；未覆盖已完成文件，待恢复内容保留在：${retained.joinToString { it.displayPath }}")
                }
            )
        } catch (e: Exception) {
            // 中途失败 / 用户取消：把还停在临时名上的项尽力还原（取消也要能跑完这段）。
            // ⚠️ 只接 Exception：OutOfMemoryError / StackOverflowError 这类 Error 继续上抛，
            // 交回应用级 crashGuard 记日志 —— 把它们包成业务异常再继续跑只会引出二次崩溃。
            val pending = parked.size
            val retained = ArrayList<VfsUri>()
            if (pending > 0) {
                withContext(NonCancellable + container.dispatchers.vfs) {
                    parked.values.toList().asReversed().forEach { p ->
                        if (!restoreParkedName(p.vfs, p.temp, p.original)) retained += p.temp
                    }
                }
            }
            if (retained.isNotEmpty()) showStatus("部分内容保留在临时名，未覆盖任何已完成项：${retained.joinToString { it.displayPath }}")
            refresh(side)
            if (e is CancellationException) throw e
            // 回滚也失败时如实说明：用户至少知道哪些项还挂在临时名上
            throw if (pending > 0) {
                VfsException.ProtocolError("${e.message ?: "改名失败"}；${pending - retained.size} 项已还原，${retained.size} 项保留临时名")
            } else {
                e
            }
        }
        clearSelection(side)
        refresh(side)
    }
}

/**
 * 一步「源 → 临时名」的记录：中途失败 / 取消时用它把临时名还原成原名。
 *
 * 存临时 URI 而不是「按前缀去列目录找」：列目录既慢又可能撞上上一批残留的同前缀文件，
 * 直接拿 URI 改回去是唯一确定的做法。
 */
private data class ParkedTemp(val vfs: VirtualFileSystem, val temp: VfsUri, val original: VfsUri)


fun BrowserController.createFolder(side: PaneSide, name: String) {
    val dir = pane(side).uri
    if (!isValidChildName(name)) {
        showStatus("名称不能包含 / 或 .. 等字符")
        return
    }
    container.scope.launch {
        try {
            val vfs = container.locator.find(dir) ?: throw VfsException.Unsupported("会话不可用")
            withContext(container.dispatchers.vfs) { vfs.mkdir(dir.child(name), parents = true) }
            showStatus("已创建文件夹 $name")
            refresh(side)
        } catch (e: Exception) {
            showStatus((e as? VfsException)?.userMessage ?: "创建失败：${e.message}")
        }
    }
}

fun BrowserController.createFile(side: PaneSide, name: String) {
    val dir = pane(side).uri
    if (!isValidChildName(name)) {
        showStatus("名称不能包含 / 或 .. 等字符")
        return
    }
    container.scope.launch {
        try {
            val vfs = container.locator.find(dir) ?: throw VfsException.Unsupported("会话不可用")
            withContext(container.dispatchers.vfs) {
                val target = dir.child(name)
                try {
                    vfs.stat(target)
                    throw VfsException.Conflict(target)
                } catch (_: VfsException.NotFound) { }
                vfs.touch(target)
            }
            showStatus("已创建文件 $name")
            refresh(side)
        } catch (e: Exception) {
            showStatus((e as? VfsException)?.userMessage ?: "创建失败：${e.message}")
        }
    }
}

/** 新建 / 重命名用的名称校验：拒绝路径分隔符与穿越，避免写到目录之外 */
private fun BrowserController.isValidChildName(name: String): Boolean {
    val n = name.trim()
    if (n.isEmpty() || n == "." || n == "..") return false
    return !n.contains('/') && !n.contains('\\') && !n.contains('\u0000')
}

/**
 * 修改权限（MT 0x7f0c0096）：可选递归应用到子文件 / 子文件夹。
 * 递归时用 BFS 遍历（有深度与数量上限，避免超大目录卡死）。
 */
fun BrowserController.changePermissions(
    uri: VfsUri,
    mode: Int,
    recurseFiles: Boolean,
    recurseDirs: Boolean,
) {
    container.scope.launch {
        val vfs = container.locator.find(uri)
        if (vfs == null) {
            showStatus("会话不可用")
            return@launch
        }
        if (!vfs.capabilities.permissions) {
            showStatus("该位置不支持修改权限")
            return@launch
        }
        var ok = 0
        var failed = 0
        runCatching { vfs.setPermissions(uri, mode) }
            .onSuccess { ok++ }
            .onFailure { failed++ }

        if (recurseFiles || recurseDirs) {
            showStatus("正在递归修改权限…")
            val queue = ArrayDeque<Pair<VfsUri, Int>>()
            queue += uri to 0
            var visited = 0
            while (queue.isNotEmpty() && visited < MAX_CHMOD_ITEMS) {
                val (dir, depth) = queue.removeFirst()
                if (depth > MAX_CHMOD_DEPTH) continue
                val children = runCatching { vfs.list(dir) }.getOrNull() ?: continue
                for (child in children) {
                    visited++
                    if (visited > MAX_CHMOD_ITEMS) break
                    if (child.isDirectory) {
                        if (recurseDirs) {
                            runCatching { vfs.setPermissions(child.uri, mode) }
                                .onSuccess { ok++ }
                                .onFailure { failed++ }
                        }
                        queue += child.uri to (depth + 1)
                    } else if (recurseFiles) {
                        runCatching { vfs.setPermissions(child.uri, mode) }
                            .onSuccess { ok++ }
                            .onFailure { failed++ }
                    }
                }
            }
        }
        // 文案与语义抽在 DialogsPermission（纯函数 + 单测）：**已提交 ≠ 已生效** ——
        // SUID/SGID/粘滞这类特殊位能否落地由服务器返回决定（SFTP 读回与 FTP 写各有取舍），
        // 旧文案「权限已修改为 4755」在服务器悄悄丢掉特殊位时是假承诺。
        showStatus(permissionSubmittedText(permissionOctal(mode), ok, failed))
        refreshAll()
    }
}

/** 校验值（MD5/SHA-256）：本地与网络都能算；状态条显示读取进度、可取消（审计 U4） */
fun BrowserController.checksum(uri: VfsUri, algorithm: String, onResult: (String?) -> Unit) {
    launchBusy("计算 $algorithm") { report ->
        val vfs = container.locator.find(uri)
        if (vfs == null) {
            onResult(null)
            return@launchBusy
        }
        val total = runCatching { withContext(container.dispatchers.vfs) { vfs.stat(uri).size } }.getOrDefault(-1L)
        onResult(
            checksumNow(uri, algorithm, total) { done, effectiveTotal ->
                report.report(done, effectiveTotal, "已读取 " + Fmt.transferred(done, effectiveTotal))
            }
        )
    }
}

/**
 * 校验值的挂起实现（APK 信息页等复用；算法：CRC32 / MD5 / SHA-1 / SHA-256）。
 *
 * @param totalHint 总字节数（-1 = 未知，只报已读量）
 * @param onProgress 按块上报（本地/网络逐块回调；调用方负责节流）
 */
suspend fun BrowserController.checksumNow(
    uri: VfsUri,
    algorithm: String,
    totalHint: Long = -1L,
    onProgress: ((done: Long, total: Long) -> Unit)? = null,
): String? {
    val vfs = container.locator.find(uri) ?: return null
    return withContext(container.dispatchers.vfs) {
        val reader = vfs.openRead(uri)
        try {
            // MT 的校验值清单（0x7f030009）：CRC32 / MD5 / SHA1 / SHA256
            // CRC32 不是 MessageDigest，单独走 java.util.zip.CRC32
            val crc = if (algorithm == "CRC32") java.util.zip.CRC32() else null
            val digest = if (crc == null) java.security.MessageDigest.getInstance(algorithm) else null
            var done = 0L
            // 空读上限统一在 [readVfsChunks] 里：旧实现的 while(true) 在远端返回 0 时不计数地
            // 继续 → CPU 空转、进度条不动，只能靠用户点「取消」
            readVfsChunks(reader, buffer = ByteArray(256 * 1024)) { chunk, n ->
                crc?.update(chunk, 0, n)
                digest?.update(chunk, 0, n)
                done += n
                onProgress?.invoke(done, totalHint)
            }
            // Locale.ROOT：校验值必须是固定 ASCII 十六进制（本地化数字会让「比对校验值」失去意义）
            crc?.let { "%08x".format(java.util.Locale.ROOT, it.value) }
                ?: digest!!.digest().toHex()
        } finally {
            runCatching { reader.close() }
        }
    }
}

/** 递归 chmod 的安全上限（防超大目录把界面拖死） */
private const val MAX_CHMOD_ITEMS = 20_000
private const val MAX_CHMOD_DEPTH = 32
