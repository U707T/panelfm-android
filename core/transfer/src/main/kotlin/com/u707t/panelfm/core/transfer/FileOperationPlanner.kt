package com.u707t.panelfm.core.transfer

import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.model.TransferOp
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsLocator
import com.u707t.panelfm.core.vfs.VfsUri

/**
 * 计划器：递归枚举源 → 生成 PlanItem，并判定是否可走服务端快路径。
 * 所有「协议差异」都在这里被抹平，传输执行阶段只看 PlanItem。
 */
class FileOperationPlanner(private val locator: VfsLocator) {

    /**
     * 生成操作计划。
     *
     * [checkpoint] 是传输闸门的可取消点（`TransferGate.checkpoint`）：大目录「正在统计…」
     * 期间也允许取消 / 暂停 —— 旧实现只有传输循环里有 checkpoint，统计 10 万文件的目录时
     * 用户点取消毫无反应。默认为空（测试可直接调用）。
     */
    suspend fun plan(
        request: TransferRequest,
        checkpoint: suspend () -> Unit = {},
        onScan: (Int, Long) -> Unit = { _, _ -> },
    ): OperationPlan {
        val items = mutableListOf<PlanItem>()
        val skippedSymlinks = mutableListOf<VfsUri>()
        val unsafeNames = mutableListOf<String>()
        var bytes = 0L
        var files = 0
        var dirs = 0

        val destVfs = locator.find(request.destDir)
            ?: throw VfsException.Unsupported("目标位置不可用（会话已关闭？）")

        // 自包含检查：不允许把目录复制进它自己内部
        request.sources.forEach { src ->
            if (isInside(src, request.destinations[src]?.parent ?: request.destDir)) {
                throw VfsException.IllegalArgument("目标位于源内部，无法操作：${src.displayPath}")
            }
        }

        for (src in request.sources) {
            checkpoint()
            val vfs = locator.find(src) ?: throw VfsException.Unsupported("源位置不可用：${src.authority}")
            val meta = vfs.stat(src)
            if (meta.isSymlink) {
                // 顶层源是链接：保留明确拒绝，避免用户以为复制的是链接目标。
                // （目录内的链接改为跳过，见 [collectDir] —— 一项不支持不该让整批任务失败。）
                throw VfsException.Unsupported("暂不支持传输符号链接：${meta.name}")
            }
            val destRoot = request.destinations[src] ?: run {
                // 顶层源取的是 `stat` 回来的名字，同样是「远端给的、不可信」的输入（审计 16-🟡1）。
                // 用户明确选了这一项，所以这里**中止并报错**，而不是像目录内子项那样跳过 ——
                // 静默跳过会让「复制我选的文件」变成一次什么都没复制的成功。
                val reason = unsafeChildNameReason(meta.name)
                if (reason != null) {
                    throw VfsException.IllegalArgument("源文件名不安全（$reason），已中止：${meta.name}")
                }
                request.destDir.child(meta.name)
            }
            if (meta.isDirectory) {
                collectDir(vfs = vfs, src = src, dest = destRoot, depth = 0,
                    items = items,
                    skippedSymlinks = skippedSymlinks,
                    unsafeNames = unsafeNames,
                    checkpoint = checkpoint,
                    onFile = { size ->
                        files++
                        bytes += size
                        if (files % 32 == 0) onScan(files, bytes)
                    },
                    onDir = { dirs++ })
            } else {
                items += PlanItem(src, destRoot, isDirectory = false, size = meta.size, depth = 0, lastModified = meta.lastModified)
                files++
                bytes += meta.size.coerceAtLeast(0)
                onScan(files, bytes)
            }
        }

        val fastPath = decideFastPath(request)
        Logx.i(
            "Planner",
            "items=${items.size} files=$files dirs=$dirs bytes=$bytes fastPath=$fastPath" +
                (if (skippedSymlinks.isNotEmpty()) " symlinksSkipped=${skippedSymlinks.size}" else "") +
                (if (unsafeNames.isNotEmpty()) " unsafeNamesSkipped=${unsafeNames.size}" else ""),
        )
        return OperationPlan(
            items,
            fastPath,
            bytes,
            files,
            dirCount = dirs,
            skippedSymlinks = skippedSymlinks,
            unsafeNames = unsafeNames,
        )
    }

    private suspend fun collectDir(
        vfs: com.u707t.panelfm.core.vfs.VirtualFileSystem,
        src: VfsUri,
        dest: VfsUri,
        depth: Int,
        items: MutableList<PlanItem>,
        skippedSymlinks: MutableList<VfsUri>,
        unsafeNames: MutableList<String>,
        checkpoint: suspend () -> Unit,
        onFile: (Long) -> Unit,
        onDir: () -> Unit,
    ) {
        if (depth > MAX_DEPTH) throw VfsException.ProtocolError("目录层级过深（> $MAX_DEPTH），疑似软链接环")
        checkpoint()
        onDir()
        items += PlanItem(src, dest, isDirectory = true, size = -1, depth = depth)
        val children = vfs.list(src)
        var pendingLimitCheck = 0
        for (child in children) {
            checkpoint()
            // v2.8.10（审计 🔵5）：上限必须在**枚举过程中**检查。旧实现放在整轮 for 之后，
            // 单个扁平大目录（20 万条）会先把全部子项塞进 items 才抛 —— 峰值内存完全不受约束。
            if (++pendingLimitCheck >= ITEM_LIMIT_CHECK_INTERVAL) {
                pendingLimitCheck = 0
                if (items.size > MAX_ITEMS) throw VfsException.ProtocolError("文件数超过 $MAX_ITEMS，建议分批操作")
            }
            if (child.isSymlink) {
                // v2.7.6（审计 🟡3）：链接语义有取舍（复制链接本身 vs 复制目标），但
                // 「一项不支持」不该升级成「整批任务失败」——跳过并在任务收尾时汇报数量。
                skippedSymlinks += child.uri
                Logx.i("Planner", "skip symlink: ${child.uri.path}")
                continue
            }
            // v2.9.1（审计 16-🟡1）：`vfs.list()` 回来的名字是**不可信输入**。
            // `VfsUri.child()` 只做 `path + "/" + name` 的字符串拼接，不拒绝 `..` / `/`；
            // 一个返回 `../../Download/x` 的服务器（或中间人、配置错误的网关）会让
            // 「复制 / 移动到我选的目录」实际写到目标目录之外（`.part` 也落在那里）。
            // 压缩包链路（ArchiveVfs.normalize）与 S3（丢弃含 `/` 的 key）各自设过防，
            // 这里是所有协议共用的收口，必须同口径：不安全的条目**跳过并汇报**，不生成 PlanItem。
            val unsafeReason = unsafeChildNameReason(child.name)
            if (unsafeReason != null) {
                unsafeNames += child.name
                Logx.w("Planner", "skip unsafe name ($unsafeReason): ${child.uri.path}")
                continue
            }
            val childDest = dest.child(child.name)
            if (child.isDirectory) {
                collectDir(vfs, child.uri, childDest, depth + 1, items, skippedSymlinks, unsafeNames, checkpoint, onFile, onDir)
            } else if (!child.isDirectory) {
                items += PlanItem(child.uri, childDest, isDirectory = false, size = child.size, depth = depth + 1, lastModified = child.lastModified)
                onFile(child.size.coerceAtLeast(0))
            }
        }
        if (items.size > MAX_ITEMS) throw VfsException.ProtocolError("文件数超过 $MAX_ITEMS，建议分批操作")
    }

    /** 同协议同服务端 → 服务端直连（零中转）；否则本地中转 */
    private suspend fun decideFastPath(request: TransferRequest): FastPath {
        if (request.destinations.isNotEmpty()) return FastPath.NONE
        val destVfs = locator.find(request.destDir) ?: return FastPath.NONE
        val sameVfs = request.sources.all { locator.find(it) === destVfs }
        if (!sameVfs) return FastPath.NONE
        return when {
            request.op == TransferOp.MOVE && destVfs.capabilities.rename -> FastPath.SERVER_MOVE
            request.op == TransferOp.COPY && destVfs.capabilities.serverSideCopy -> FastPath.SERVER_COPY
            else -> FastPath.NONE
        }
    }

    private fun isInside(src: VfsUri, dest: VfsUri): Boolean {
        if (!src.sameMount(dest)) return false
        val s = src.path.trimEnd('/')
        val d = dest.path.trimEnd('/')
        return d.isNotEmpty() && d != s && (d + "/").startsWith(s + "/")
    }

    companion object {
        const val MAX_DEPTH = 64
        const val MAX_ITEMS = 200_000

        /** 子项循环里「每 N 项检查一次上限」的间隔（[MAX_ITEMS] 的粒度折中：够细，又不至于每项都比一次）。 */
        const val ITEM_LIMIT_CHECK_INTERVAL = 200
    }
}

/**
 * 判断「远端列目录 / stat 得来的条目名」能否安全地拼进目标路径；返回 null = 安全，否则是拒绝原因。
 *
 * 口径与压缩包、S3 一致（审计 16-🟡1）：绝对路径、`..`、两个路径分隔符一律不放行 ——
 * 这些名字拼进 `VfsUri.child()` 后会让写入落到用户选定目录之外，而 `LocalVfs.absolutePath`
 * 的字符串拼接最终交给内核按真实语义解析 `..`。
 *
 * 关于 `\`：**必须一起拒绝**。目标侧可能是 SMB，SMBJ 用 `\` 当分隔符
 * （见 `SmbVfs.deleteRecursive` 的 `"$rel\\${child.fileName}"`），而 `\` 在 SMB 写侧
 * （`mkdir` / `SmbWriter`）并没有任何校验 —— 只有删除递归用了 `isSmbChildName`。
 * 所以 `..\..\x` 这样的名字如果放过，会在 SMB 目标上写出所选目录之外。名字里带 `\`
 * 的合法 Linux 文件（SFTP/WebDAV 上偶见）会因此被跳过并计入 `unsafeNames`，这个代价
 * 换的是「任何目标协议都不会越界」。
 */
internal fun unsafeChildNameReason(name: String): String? = when {
    name.isEmpty() -> "名字为空"
    name == "." || name == ".." -> "名字是 $name"
    name.contains('/') -> "名字含路径分隔符"
    name.contains('\\') -> "名字含反斜杠（SMB 目标会把 \\ 当路径分隔符）"
    name.any { it == '\u0000' } -> "名字含 NUL 字符"
    else -> null
}
