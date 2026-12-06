package com.u707t.panelfm.ui.browser

// ================================================================================================
// BrowserController 拆分（extension）：压缩包（挂载/压缩/解压/完整性/包内编辑）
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
import com.u707t.panelfm.core.vfs.archive.ZipEditStage
import com.u707t.panelfm.core.vfs.archive.ZipEditor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/** 把压缩包挂载成只读 VFS 并在当前窗格进入（MT 的「进入压缩包」体验）。远程包先下载：可见进度、可取消（审计 U4）。 */
fun BrowserController.openArchiveInPane(side: PaneSide, item: FileMetadata) =
    openArchiveAt(side, item.uri, inner = "")

/**
 * 挂载压缩包并进入指定内层目录。
 *
 * [host] 是压缩包文件本身的 URI；[inner] 是包内路径（`""` = 包根）。
 * 「跳转到路径」输入 `a.zip!/dir` 时走这里 —— 没挂载过的包会先下载/挂载（带进度与取消），
 * 而不是像旧实现那样直接抛「未连接：zip」。
 */
internal fun BrowserController.openArchiveAt(side: PaneSide, host: VfsUri, inner: String) {
    launchBusy("打开压缩包 ${host.name}") { report ->
        val archive = mountArchiveInteractive(host, host.name) { done, total ->
            report.report(done, total, "下载中 " + Fmt.transferred(done, total))
        } ?: return@launchBusy
        val innerUri = com.u707t.panelfm.core.vfs.archive.ArchiveVfs.uriFor(host, archive.kind, inner)
        val label = "${host.name} · ${archive.kind.label}"
        // 指定的是包内文件（a.zip!/dir/a.txt）→ 打开所在目录并高亮它（不进多选）；
        // 目录 / 找不到 → 照常打开（找不到时 load 会给明确错误）
        val meta = statOrNull(innerUri)
        val parent = innerUri.parent
        if (meta != null && !meta.isDirectory && parent != null) {
            revealIn(side, parent, innerUri, connectionId = null, label = label)
            showStatus("已定位到 ${innerUri.name}")
        } else {
            open(side, innerUri, connectionId = null, label = label)
        }
    }
}

/**
 * 挂载压缩包并处理口令（第 5 批 🔴1 的应用侧接线）：
 *  - 需要口令（ZIP 加密条目 / 7z 内容加密）→ 弹「输入压缩包口令」，重挂载后复检；
 *  - 口令错误 → 带提示重试；
 *  - 用户取消：文件名可见（ZIP / 7z 明文头）就照常返回（可浏览，读取时给可执行文案）；
 *    头加密的 7z 连挂载都不行，取消 = 放弃本次操作。
 * 返回 null = 用户取消了「必须口令才能继续」的路径。
 */
internal suspend fun BrowserController.mountArchiveInteractive(
    host: VfsUri,
    displayName: String,
    onProgress: com.u707t.panelfm.core.vfs.ProgressCallback? = null,
): com.u707t.panelfm.core.vfs.archive.ArchiveVfs? {
    var password: String? = null
    var wrongOnce = false
    while (true) {
        val archive = try {
            container.openArchive(host, onProgress, password)
        } catch (e: VfsException.Auth) {
            // 头加密的 7z（少见）：没口令连挂载都不行，必须输入或放弃
            val entered = promptArchivePassword(displayName, wrongOnce) ?: return null
            password = entered
            wrongOnce = true
            continue
        }
        val check = archive.checkPassword()
        if (check == com.u707t.panelfm.core.vfs.archive.ArchiveVfs.PasswordCheck.OK) return archive
        val entered = promptArchivePassword(
            displayName,
            wrong = wrongOnce || check == com.u707t.panelfm.core.vfs.archive.ArchiveVfs.PasswordCheck.WRONG,
        )
        if (entered == null) {
            // 取消：文件名可见时仍允许进入（读取会再提示口令）
            return archive
        }
        container.forgetArchive(host.toString())
        password = entered
        wrongOnce = true
    }
}

/** 压缩到对面窗格（zip） */
fun BrowserController.compressToOther(
    side: PaneSide = _state.value.focused,
    format: com.u707t.panelfm.core.vfs.archive.ArchiveCompressor.Format =
        com.u707t.panelfm.core.vfs.archive.ArchiveCompressor.Format.ZIP,
    fileName: String? = null,
    level: com.u707t.panelfm.core.vfs.archive.ArchiveCompressor.Level =
        com.u707t.panelfm.core.vfs.archive.ArchiveCompressor.Level.NORMAL,
    password: String? = null,
    /** 显式目标（长按菜单按「这一项」压缩时传入）；null = 当前选择集 / 当前目录 */
    overrideSources: List<VfsUri>? = null,
) {
    val st = _state.value
    val dstPane = st.pane(side.other)
    // F7：显式目标必须端到端生效 —— 长按「这一项压缩」时不得退化成选择集 / 整个目录
    val plan = planCompressTargets(overrideSources, targetSources(side), fileName, format.ext)
    if (plan == null) {
        showStatus("当前目录没有可压缩的项")
        return
    }
    val sources = plan.sources
    val name = plan.name
    val dest = dstPane.uri.child(name)
    showStatus("压缩 ${sources.size} 项 → ${dest.displayPath}")
    update { it.copy(highlight = true) }
    container.scope.launch {
        kotlinx.coroutines.delay(1200)
        update { it.copy(highlight = false) }
    }
    launchBusy("压缩 ${sources.size} 项 → $name") { report ->
        compressInto(report, sources, dest, name, format, level, password)
        load(side.other)
    }
}

/** 压缩的公共实现（两个入口共用）：进度映射 + 取消清理（只清本次新建的半成品，绝不碰用户原文件）。 */
private suspend fun BrowserController.compressInto(
    report: BusyReporter,
    sources: List<VfsUri>,
    dest: VfsUri,
    name: String,
    format: com.u707t.panelfm.core.vfs.archive.ArchiveCompressor.Format,
    level: com.u707t.panelfm.core.vfs.archive.ArchiveCompressor.Level,
    password: String?,
) {
    // Creating an archive is always save-as; existing backups must not be replaced implicitly.
    val parent = dest.parent ?: throw VfsException.IllegalArgument("目标目录无效")
    val target = container.uniqueChild(parent, name)
    com.u707t.panelfm.core.vfs.archive.ArchiveCompressor(container.locator)
        .compress(
            sources, target, format,
            onProgress = { done, total ->
                report.report(done, total, "已处理 " + Fmt.transferred(done, total))
            },
            level = level,
            password = password,
        )
    showStatus("已压缩为 ${target.name}")
}

/**
 * MT「解压到单独的文件夹」：在 [parentDir] 下按压缩包名建一个同名目录再解压进去。
 * 名字冲突时自动加 (1)(2)…（MT 的行为：不会直接覆盖已有目录）。
 */
fun BrowserController.extractToOwnFolder(side: PaneSide, parentDir: VfsUri) {
    val pane = pane(side)
    val archiveName = pane.archiveHostName ?: run {
        showStatus("无法确定压缩包名称")
        return
    }
    val folderName = archiveName.substringBeforeLast('.', archiveName)
    container.scope.launch {
        val target = container.uniqueChild(parentDir, folderName)
        // 建目录失败必须在这里说清楚：吞掉之后 extractTo 会把错误延后成「目标不可用」，
        // 用户排查方向从「权限 / 只读挂载」被带偏到「传输引擎」。口径与 extractArchiveTo 一致。
        try {
            container.locator.find(parentDir)?.mkdir(target)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            showStatus("创建目录失败：${(e as? VfsException)?.userMessage ?: e.message}")
            return@launch
        }
        extractTo(side, target)
    }
}

/** 解压：把当前（压缩包内）选中项复制到指定目录 */
fun BrowserController.extractTo(side: PaneSide, destDir: VfsUri, overrideSources: List<VfsUri>? = null) {
    val sources = overrideSources ?: targetSources(side)
    if (sources.isEmpty()) {
        showStatus("当前目录没有可解压的项")
        return
    }
    // 先入队再提示：被门禁拒绝（仅 Wi-Fi）时 enqueueGuarded 自己会给出原因，
    // 旧顺序会先弹一句「解压 N 项 → …」，然后什么都没有。
    if (enqueueGuarded(transferRequest(sources, destDir, TransferOp.COPY)) == null) return
    showStatus("解压 ${sources.size} 项 → ${destDir.displayPath}")
    clearSelection(side)
}

/**
 * 解压**文件列表里的压缩包文件**（MT 长按菜单的「解压到当前目录 / 解压到单独的文件夹」）。
 *
 * 与 [extractTo] 的区别：那个是在**压缩包内部**选中若干条目再解压；
 * 这里是在文件列表里直接对 `.zip` 文件本身解压 —— 整包展开到目标目录。
 *
 * @param ownFolder true = 先在 [destDir] 下建一个与压缩包同名的目录再解压进去
 *                  （MT `0x7f110252`「解压到单独的文件夹」，重名自动加 (1)）
 */
fun BrowserController.extractArchiveTo(item: FileMetadata, destDir: VfsUri, ownFolder: Boolean = false) {
    val archiveName = item.name.substringBeforeLast('.', item.name)
    val kind = com.u707t.panelfm.core.vfs.archive.ArchiveVfs.ArchiveKind.ofFileName(item.name)
    if (kind == null) {
        showStatus("不支持的压缩格式：${item.name}")
        return
    }
    // 整段包在 launchBusy 里（有兜底 catch）——这条链路以前有「未挂载 + 未捕获异常 → 直接闪退」
    // 的问题；远程包下载期间状态条可见、可取消（审计 U4）。
    launchBusy("打开压缩包 ${item.name}") { report ->
        try {
            val target = if (ownFolder) {
                val dir = container.uniqueChild(destDir, archiveName)
                try {
                    container.locator.find(destDir)?.mkdir(dir)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    showStatus("创建目录失败：${e.message}")
                    return@launchBusy
                }
                dir
            } else {
                destDir
            }
            // ⚠️ 必须先**挂载**压缩包：引擎按 URI 找会话（SessionLocator 对 archive:// 只查已挂载的
            // `archiveOf`），旧实现直接构造 archive:// 根 URI 就入队 → 计划阶段报
            // 「源位置不可用」/在某些路径上直接抛异常（用户报的「解压闪退/报错」）。
            val mounted = try {
                mountArchiveInteractive(item.uri, item.name) { done, total ->
                    report.report(done, total, "下载中 " + Fmt.transferred(done, total))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showStatus("打开压缩包失败：${e.message ?: "未知错误"}")
                return@launchBusy
            }
            if (mounted == null) return@launchBusy
            val vfs = mounted
            if (vfs.kind != kind) {
                // 挂载出来的类型与后缀推断不一致（少见：改名 / 伪装），以实际挂载结果为准继续
                Logx.w("Browser", "extract: kind mismatch ${item.name} ${vfs.kind} != $kind")
            }
            // 压缩包挂载的**根 URI**（整包内容都在它下面）
            val root = com.u707t.panelfm.core.vfs.archive.ArchiveVfs.uriFor(item.uri, vfs.kind)
            if (enqueueGuarded(transferRequest(listOf(root), target, TransferOp.COPY)) == null) {
                return@launchBusy
            }
            showStatus("解压 ${item.name} → ${target.displayPath}")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Logx.e("Browser", "extract failed ${item.name}: ${e.message}", e)
            showStatus("解压失败：${e.message ?: e::class.simpleName}")
        }
    }
}

/** 「解压到文件夹…」：进入选择目录模式，确认后解压该压缩包（供 [extractArchiveTo] 用） */
fun BrowserController.startPickArchiveExtract(item: FileMetadata) {
    pendingArchiveExtract = item
    startPickDir(PickDirPurpose.EXTRACT)
}

/** 清除待解压的压缩包（选择目录流程结束后调用，避免串到下一次解压） */
fun BrowserController.clearPendingArchiveExtract() {
    pendingArchiveExtract = null
}

/** 压缩包完整性测试（ZIP：逐条读取校验 CRC）—— 状态条显示进度、可取消（审计 U4） */
fun BrowserController.testArchive(side: PaneSide) {
    val pane = pane(side)
    launchBusy("测试压缩包完整性") { report ->
        val encoded = com.u707t.panelfm.core.vfs.archive.ArchiveVfs.parseEncodedHost(pane.uri.path)
        val host = encoded?.let { runCatching { VfsUri.parse(VfsUri.decodeHost(it)) }.getOrNull() }
        if (host == null) {
            showStatus("当前不在压缩包内")
            return@launchBusy
        }
        report.note("正在列出压缩包内容…")
        val vfs = mountArchiveInteractive(host, host.name) ?: return@launchBusy
        val all = withContext(container.dispatchers.vfs) { vfs.integrityEntries() }
        val files = all.filter { !it.isDirectory }
        val totalBytes = files.sumOf { it.size.coerceAtLeast(0) }
        var doneBytes = 0L
        var ok = 0
        var bad = 0
        var needPassword = 0
        files.forEachIndexed { index, item ->
            val label = "第 ${index + 1}/${files.size} 项 · " + Fmt.transferred(doneBytes, totalBytes)
            report.report(doneBytes, totalBytes, label)
            try {
                val reader = vfs.openRead(item.uri)
                val buf = ByteArray(64 * 1024)
                try {
                    while (true) {
                        val n = reader.read(buf, 0, buf.size)
                        if (n < 0) break
                        doneBytes += n.coerceAtLeast(0)
                        // 逐块上报：单条大文件中途也能取消
                        report.report(doneBytes, totalBytes, label)
                    }
                } finally {
                    runCatching { reader.close() }
                }
                ok++
            } catch (e: CancellationException) {
                throw e
            } catch (e: VfsException.Auth) {
                // 需要口令 / 口令不正确：不是「损坏」（第 5 批 🔴1 ③）
                needPassword++
            } catch (e: Exception) {
                bad++
            }
        }
        showStatus(
            when {
                needPassword > 0 -> "压缩包部分内容需要口令（未提供或口令不正确），未能完成检查"
                bad == 0 -> "压缩包完整性检查通过（$ok 个文件）"
                else -> "压缩包有 $bad 个文件损坏（共 $ok 正常）"
            }
        )
    }
}

// ------------------------------------------------------------------ 压缩包内写操作（MT：添加/删除/重命名）

private suspend fun BrowserController.archiveEditor(side: PaneSide): com.u707t.panelfm.core.vfs.archive.ZipEditor? {
    val pane = pane(side)
    if (pane.uri.scheme != "archive") return null
    val encoded = com.u707t.panelfm.core.vfs.archive.ArchiveVfs.parseEncodedHost(pane.uri.path) ?: return null
    val host = runCatching { VfsUri.parse(VfsUri.decodeHost(encoded)) }.getOrNull() ?: return null
    val vfs = container.openArchive(host)
    if (vfs.kind != com.u707t.panelfm.core.vfs.archive.ArchiveVfs.ArchiveKind.ZIP) {
        showStatus("只有 ZIP 支持内部修改（7z/tar 为只读）")
        return null
    }
    return com.u707t.panelfm.core.vfs.archive.ZipEditor(vfs, container.locator)
}

/**
 * 压缩包内部改写的统一执行器（Wave B · A4）。
 *
 * 把 [ZipEditor] 的两段如实映射到长操作状态条：
 *  - ① 本地重写临时副本：进度总量未知（转圈 + 已处理字节），并明示**原包未动**；
 *  - ② 回传并 commit：显示真实的 0..100%，失败/取消时原包保持不变。
 *
 * 本地阶段完成时**不会**把进度条推到 100%（那是「整体完成」的谎报），而是切到第二段从 0 开始。
 */
private suspend fun BrowserController.rewriteArchive(
    report: BusyReporter,
    editor: ZipEditor,
    what: String,
    remove: Set<String> = emptySet(),
    additions: List<Pair<String, VfsUri>> = emptyList(),
    rename: Map<String, String> = emptyMap(),
) {
    report.note("① 本地重写临时副本（$what）…（原包未动，失败/取消不影响原包）")
    editor.rewrite(
        remove = remove,
        additions = additions,
        rename = rename,
        onStage = { stage ->
            when (stage) {
                ZipEditStage.LOCAL_REWRITE ->
                    report.note("① 本地重写临时副本（$what）…（原包未动）")
                ZipEditStage.UPLOAD ->
                    report.note("② 回传并原子替换（$what）…（失败/取消时原包保持不变）")
            }
        },
    ) { done, total ->
        if (total > 0) {
            report.report(done, total, "② 回传 " + Fmt.transferred(done, total))
        } else {
            // 本地阶段总量未知：保持不确定进度，只更新已处理字节。
            report.report(0L, -1L, "① 本地重写已处理 " + Fmt.size(done))
        }
    }
}

internal suspend fun BrowserController.refreshArchive(side: PaneSide) {
    val pane = pane(side)
    val encoded = com.u707t.panelfm.core.vfs.archive.ArchiveVfs.parseEncodedHost(pane.uri.path)
    if (encoded != null) {
        val host = runCatching { VfsUri.parse(VfsUri.decodeHost(encoded)) }.getOrNull()
        if (host != null) {
            // 先丢弃旧挂载（旧索引），再**重新挂载**——否则 load() 里 locator.find(archive://…)
            // 找不到会话，面板会变成「未连接」（旧实现漏了重挂载这一步）。
            // 已输入过的口令要保留（第 5 批 🔴1）：不然重写后刷新会把加密包退回「未输入口令」。
            val password = container.archiveOf(host.toString())?.password
            container.forgetArchive(host.toString())
            runCatching { container.openArchive(host, password = password) }
                .onFailure { showStatus("重新打开压缩包失败：${it.message}") }
        }
    }
    load(side)
}

/** 删除压缩包内条目（整包重写）。第 5 批 🟡5：U4 接法 —— 进度 + 取消（取消不 commit 半成品）。 */
fun BrowserController.deleteInsideArchive(side: PaneSide, items: List<FileMetadata>) {
    launchBusy("修改压缩包（删除 ${items.size} 项）") { report ->
        val editor = archiveEditor(side) ?: return@launchBusy
        val remove = items.map { entryPathOf(side, it) }.toSet()
        rewriteArchive(report, editor, what = "删除 ${items.size} 项", remove = remove)
        showStatus("已从压缩包删除 ${items.size} 项")
        clearSelection(side)
        refreshArchive(side)
    }
}

/** 重命名压缩包内条目（完整路径，可改父目录 = 移动）。第 5 批 🟡5：U4 接法 —— 进度 + 取消。 */
fun BrowserController.renameInsideArchive(side: PaneSide, item: FileMetadata, newFullPath: String) {
    launchBusy("修改压缩包（重命名）") { report ->
        val editor = archiveEditor(side) ?: return@launchBusy
        val from = entryPathOf(side, item)
        rewriteArchive(report, editor, what = "重命名", rename = mapOf(from to newFullPath.trimStart('/')))
        showStatus("已更新压缩包")
        refreshArchive(side)
    }
}

/**
 * 压缩包内批量重命名：整包**一次重写**（[com.u707t.panelfm.core.vfs.archive.ZipEditor.rewrite] 的 rename 表）。
 *
 * 为什么不走普通 VFS 的两步法：[com.u707t.panelfm.core.vfs.archive.ArchiveVfs] 的每次 rename
 * 都要重写整个压缩包 —— N 项 = N 次整包重写（大包等于把手机烤热），中途失败还会留下半套。
 * 这里一次 rewrite 完成全部改名，进度与取消沿用长操作。
 */
internal fun BrowserController.renameBatchInsideArchive(side: PaneSide, entries: List<BatchRename.Entry>) {
    if (entries.isEmpty()) {
        showStatus("批量重命名：没有需要改名的项")
        return
    }
    launchBusy("修改压缩包（重命名 ${entries.size} 项）") { report ->
        val editor = archiveEditor(side) ?: return@launchBusy
        val base = com.u707t.panelfm.core.vfs.archive.ArchiveVfs.parseInner(pane(side).uri.path)
        val prefix = if (base.isEmpty()) "" else base.trimEnd('/') + "/"
        val renames = LinkedHashMap<String, String>(entries.size * 2)
        entries.forEach { entry ->
            // 条目名是「包内相对路径」：rename 表用完整条目名，才能连目录带子项一起移动
            renames["$prefix${entry.source.name}".trimStart('/')] = "$prefix${entry.newName}".trimStart('/')
        }
        report.note("正在重写压缩包（重命名 ${renames.size} 项）…")
        rewriteArchive(report, editor, what = "重命名 ${renames.size} 项", rename = renames)
        showStatus("已更新压缩包（重命名 ${renames.size} 项）")
        clearSelection(side)
        refreshArchive(side)
    }
}

/** 把对面窗格选中的项添加到当前压缩包（MT：和复制文件一样） */
fun BrowserController.addToArchive(side: PaneSide) {
    val st = _state.value
    val other = st.pane(side.other)
    // F14：旧实现在对面**没有选中项**时静默改成「对面整个目录」，与菜单文案「添加对面选中项」不符。
    // 现在语义与文案一致：没有选中项就提示先选（要整目录请先「全选」）。
    val sources = other.selectedItems.map { it.uri }
    if (sources.isEmpty()) {
        showStatus(
            if (other.items.isEmpty()) "对面窗格为空"
            else "请先在对面窗格选中要添加的项（把整个目录加进压缩包请先「全选」）"
        )
        return
    }
    launchBusy("修改压缩包（添加 ${sources.size} 项）") { report ->
        val editor = archiveEditor(side) ?: return@launchBusy
        val inner = com.u707t.panelfm.core.vfs.archive.ArchiveVfs.parseInner(pane(side).uri.path)
        report.note("正在添加 ${sources.size} 项到压缩包…")
        val additions = sources.map { uri ->
            val name = (if (inner.isEmpty()) "" else "$inner/") + uri.name
            name to uri
        }
        rewriteArchive(report, editor, what = "添加 ${sources.size} 项", additions = additions)
        showStatus("已添加 ${sources.size} 项到压缩包")
        refreshArchive(side)
    }
}

private fun BrowserController.entryPathOf(side: PaneSide, item: FileMetadata): String {
    val base = com.u707t.panelfm.core.vfs.archive.ArchiveVfs.parseInner(pane(side).uri.path)
    val rel = item.name
    return (if (base.isEmpty()) rel else "$base/$rel").trimStart('/')
}

/** 压缩到当前目录（MT 的「压缩」）：支持 zip / 7z / tar / tar.gz / tar.bz2 */
fun BrowserController.compressHere(
    side: PaneSide,
    format: com.u707t.panelfm.core.vfs.archive.ArchiveCompressor.Format =
        com.u707t.panelfm.core.vfs.archive.ArchiveCompressor.Format.ZIP,
    fileName: String? = null,
    level: com.u707t.panelfm.core.vfs.archive.ArchiveCompressor.Level =
        com.u707t.panelfm.core.vfs.archive.ArchiveCompressor.Level.NORMAL,
    password: String? = null,
    /** 显式目标（长按菜单按「这一项」压缩时传入）；null = 当前选择集 / 当前目录 */
    overrideSources: List<VfsUri>? = null,
) {
    val st = _state.value
    val pane = st.pane(side)
    // F7：显式目标必须端到端生效（长按「这一项」压缩时不能退化成选择集/整个目录）
    val plan = planCompressTargets(overrideSources, targetSources(side), fileName, format.ext)
    if (plan == null) {
        showStatus("当前目录没有可压缩的项")
        return
    }
    val sources = plan.sources
    val name = plan.name
    val dest = pane.uri.child(name)
    launchBusy("压缩 ${sources.size} 项 → $name") { report ->
        compressInto(report, sources, dest, name, format, level, password)
        clearSelection(side)
        load(side)
    }
}


